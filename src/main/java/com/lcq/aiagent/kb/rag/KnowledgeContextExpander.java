package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.kb.files.DocumentRepository;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Read the surrounding source of a hit and the dossiers explicitly associated with a named product. */
@Component
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
class KnowledgeContextExpander implements DocumentPostProcessor {
    // Keep neighboring paragraphs together, then cover sections breadth-first in linked dossiers.
    // Recheck publication here too: deletion or replacement may have happened since retrieval.
    private static final String CONTEXT = """
            WITH requested(task, ordinal, dossier, section) AS (VALUES %s),
            targets AS (
                SELECT task, bool_or(dossier) AS dossier,
                       array_remove(array_agg(ordinal), NULL) AS anchors,
                       array_remove(array_agg(section), NULL) AS sections
                FROM requested GROUP BY task
            ), candidates AS (
                SELECT c.task_id, c.ordinal, c.section, c.text_content, c.line_start, c.line_end,
                       d.relative_path, n.gap
                FROM targets x
                JOIN public.kb_document d ON d.current_task_id = x.task
                JOIN public.kb_import_task t ON t.document_id = d.document_id AND t.task_id = x.task
                JOIN public.kb_etl_job j ON j.task_id = t.task_id AND j.document_id = d.document_id
                JOIN public.kb_etl_chunk c ON c.task_id = j.task_id
                CROSS JOIN LATERAL (SELECT min(abs(c.ordinal - a)) AS gap FROM unnest(x.anchors) AS a) n
                WHERE d.kb_id = ? AND t.state = 'READY' AND j.state = 'INDEXED' AND j.model = ?
                  AND (x.dossier OR c.section = ANY(x.sections) OR n.gap <= 2) AND n.gap IS DISTINCT FROM 0
            ), sections AS (
                SELECT *, row_number() OVER (PARTITION BY task_id, section ORDER BY ordinal) AS section_position
                FROM candidates
            ), budgeted AS (
                SELECT *, sum(length(text_content) + length(section) + length(relative_path) + 4)
                          OVER (PARTITION BY task_id ORDER BY CASE WHEN gap <= 2 THEN gap ELSE 3 END,
                                                              section_position, ordinal) AS chars
                FROM sections
            )
            SELECT * FROM budgeted WHERE chars <= ? ORDER BY relative_path COLLATE "C", ordinal
            """;

    private static final class Target {
        boolean dossier;
        final List<Integer> anchors = new ArrayList<>();
        final Set<String> sections = new LinkedHashSet<>();
    }

    private final JdbcClient jdbc;
    private final String model;
    private final int contextChars;
    private final RetrievalStrategy strategy;
    private final PublishedProductCatalog catalogs;

    KnowledgeContextExpander(JdbcClient jdbc, String model, int contextChars) {
        this(jdbc, model, contextChars, RetrievalStrategy.ENHANCED, null);
    }

    @Autowired
    KnowledgeContextExpander(JdbcClient jdbc, @Value("${spring.ai.openai.embedding.model}") String model,
                             @Value("${app.kb.rag.parent-context-chars:12000}") int contextChars,
                             @Value("${app.kb.rag.strategy:AUTO}") RetrievalStrategy strategy,
                             PublishedProductCatalog catalogs) {
        Assert.isTrue(contextChars >= 0, "检索上下文字数不能为负");
        this.jdbc = jdbc;
        this.model = model;
        this.contextChars = contextChars;
        this.strategy = strategy;
        this.catalogs = catalogs;
    }

    @Override
    public List<Document> process(Query query, List<Document> hits) {
        if (hits.isEmpty() || contextChars == 0 || strategy == RetrievalStrategy.TEXT_VECTOR) return hits;
        var targets = new LinkedHashMap<UUID, Target>();
        for (var hit : hits) {
            var metadata = hit.getMetadata();
            if (!(metadata.get("ordinal") instanceof Number ordinal)) continue;
            int split = hit.getId().lastIndexOf(':');
            if (split < 0) continue;
            UUID source = UUID.fromString(hit.getId().substring(0, split));
            targets.computeIfAbsent(source, ignored -> new Target()).anchors.add(ordinal.intValue());
            if (metadata.get("productTaskId") instanceof String parent) {
                targets.computeIfAbsent(UUID.fromString(parent), ignored -> new Target()).dossier = true;
                if (metadata.get("relatedTaskIds") instanceof Collection<?> related) {
                    for (var id : related) {
                        targets.computeIfAbsent(UUID.fromString(id.toString()), ignored -> new Target()).dossier = true;
                    }
                }
                if (metadata.get("relatedSections") instanceof Map<?, ?> sections) {
                    sections.forEach((task, names) -> {
                        if (names instanceof Collection<?> headings) {
                            var target = targets.computeIfAbsent(UUID.fromString(task.toString()), ignored -> new Target());
                            headings.forEach(name -> target.sections.add(name.toString()));
                        }
                    });
                }
            }
        }
        // The enhanced retriever has already attached any resolved product context to its hits.
        if ((strategy == RetrievalStrategy.TEXT_VECTOR_CONTEXT || strategy == RetrievalStrategy.AUTO)
                && hits.stream().noneMatch(hit -> hit.getMetadata().containsKey("productTaskId"))) {
            var catalog = catalogs.current();
            var match = catalog.match(query.text());
            if (!match.tasks().isEmpty()) {
                for (UUID task : match.tasks().keySet()) {
                    targets.computeIfAbsent(task, ignored -> new Target()).dossier = true;
                }
                for (var product : match.products()) {
                    catalog.relatedSections(product.id()).forEach((task, headings) ->
                            targets.computeIfAbsent(UUID.fromString(task), ignored -> new Target()).sections.addAll(headings));
                }
                // Original hits retain their ranks. Spend the extra budget on sources linked to the named products.
                targets.values().removeIf(target -> !target.dossier && target.sections.isEmpty());
            }
        }
        if (targets.isEmpty()) return hits;

        var params = new ArrayList<Object>();
        targets.forEach((id, target) -> {
            for (var anchor : target.anchors) Collections.addAll(params, id, anchor, target.dossier, null);
            for (var section : target.sections) Collections.addAll(params, id, null, target.dossier, section);
            if (target.anchors.isEmpty() && target.sections.isEmpty())
                Collections.addAll(params, id, null, target.dossier, null);
        });
        String rows = String.join(",", Collections.nCopies(params.size() / 4, "(?::uuid, ?::int, ?::boolean, ?::text)"));
        params.add(DocumentRepository.LIBRARY);
        params.add(model);
        params.add(contextChars / targets.size());
        var context = jdbc.sql(CONTEXT.formatted(rows)).params(params).query((rs, row) ->
                Document.builder().id(rs.getString("task_id") + ":" + rs.getInt("ordinal"))
                        .text(rs.getString("text_content")).metadata("path", rs.getString("relative_path"))
                        .metadata("section", rs.getString("section")).metadata("ordinal", rs.getInt("ordinal"))
                        .metadata("lineStart", rs.getInt("line_start")).metadata("lineEnd", rs.getInt("line_end"))
                        .build()).list();
        var result = new ArrayList<>(hits);
        result.addAll(context);
        return result;
    }
}
