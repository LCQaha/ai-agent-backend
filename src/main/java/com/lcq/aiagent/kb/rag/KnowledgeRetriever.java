package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.kb.files.DocumentRepository;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.lcq.aiagent.kb.rag.PublishedProductCatalog.LIVE;
import static com.lcq.aiagent.kb.rag.PublishedProductCatalog.PUBLISHED;
import static com.lcq.aiagent.kb.rag.PublishedProductCatalog.uuidArray;

@Component
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
public class KnowledgeRetriever implements DocumentRetriever {
    // CASE protects the distance operator on mixed dimensions. Zero-norm vectors have NaN cosine distance.
    private static final String DISTANCES = """
            SELECT d.relative_path, c.task_id, c.ordinal, c.text_content, c.section, c.line_start, c.line_end,
                   CASE WHEN vector_dims(c.embedding) = ? THEN c.embedding <=> ?::vector END AS distance
            """ + LIVE + " JOIN public.kb_etl_chunk c ON c.task_id = j.task_id " + PUBLISHED;
    private static final String NEAREST = "WITH candidates AS (" + DISTANCES + """
            ) SELECT * FROM candidates WHERE distance BETWEEN 0 AND 2
            ORDER BY distance, relative_path COLLATE "C", ordinal LIMIT ?
            """;
    private static final String NAMED = "WITH candidates AS (" + DISTANCES + """
                AND c.task_id = ANY (?::uuid[]) AND c.section <> '文档元数据'
            ), ranked AS (
                SELECT *, row_number() OVER (PARTITION BY task_id ORDER BY distance, ordinal) AS position
                FROM candidates WHERE distance BETWEEN 0 AND 2
            )
            SELECT * FROM ranked WHERE position <= ? ORDER BY distance, relative_path COLLATE "C", ordinal
            """;

    // Only the bounded result crosses JDBC. The independent search considers all published chunks.
    // Strip URLs before matching so digits in tracking ids cannot qualify as evidence.
    private static final String IDENTIFIERS = "WITH candidates AS NOT MATERIALIZED (" + DISTANCES + """
                AND c.section <> '文档元数据'
            ), evidence AS (
                SELECT candidates.*, lower(normalize(regexp_replace(section || chr(10) || text_content,
                         'https?://[^[:space:])]+', ' ', 'gi'), NFKC)) AS words
                FROM candidates WHERE task_id <> ALL (?::uuid[])
            ), matches AS MATERIALIZED (
                SELECT evidence.*, task_id = ANY (?::uuid[]) AS in_scope,
                       ARRAY(SELECT code FROM unnest(string_to_array(?, chr(31))) code WHERE words ~ code) AS codes,
                       ARRAY(SELECT term FROM unnest(string_to_array(?, chr(31))) term WHERE strpos(words,term)>0) AS terms
                FROM evidence WHERE words ~ ? AND distance BETWEEN 0 AND 2
            ), freq AS (
                SELECT term, count(*) AS df FROM matches CROSS JOIN LATERAL unnest(terms) term GROUP BY term
            ), counts AS (
                SELECT (SELECT count(*) FROM candidates) AS corpus, (SELECT count(*) FROM matches) AS matched
            ), scored AS (
                SELECT m.*, counts.*,
                    coalesce((SELECT sum(ln(1.0+(matched-df+0.5)/(df+0.5))) FROM freq WHERE term=ANY(m.terms)),0) AS support,
                    (in_scope OR (? <> '' AND words ~ ?)) AS brand_match
                FROM matches m CROSS JOIN counts
            )
            SELECT *, least(1.0, CASE WHEN brand_match THEN 1.0 ELSE support END)
                      * ln((1.0+corpus)/(1.0+matched))/ln(1.0+corpus) AS reliability
            FROM scored WHERE (brand_match OR support>0) AND (? = '' OR brand_match)
            ORDER BY cardinality(codes) DESC, support DESC, distance, relative_path COLLATE "C", ordinal LIMIT ?
            """;

    private record IdentifierHit(Document document, double vote) {}

    private final PublishedProductCatalog publishedCatalog;

    private final JdbcTemplate jdbc;
    private final EmbeddingModel embeddings;
    private final String model;
    private final int topK;
    private final RetrievalStrategy strategy;
    private final int textCandidates;

    public KnowledgeRetriever(JdbcTemplate jdbc, EmbeddingModel embeddings,
                              String model, int topK) {
        this(jdbc, embeddings, model, topK, RetrievalStrategy.ENHANCED, 32);
    }

    KnowledgeRetriever(JdbcTemplate jdbc, EmbeddingModel embeddings, String model, int topK,
                       RetrievalStrategy strategy, int textCandidates) {
        this(jdbc, embeddings, model, topK, strategy, textCandidates, new PublishedProductCatalog(jdbc, model));
    }

    @Autowired
    KnowledgeRetriever(JdbcTemplate jdbc, EmbeddingModel embeddings,
                              @Value("${spring.ai.openai.embedding.model}") String model,
                              @Value("${app.kb.rag.top-k:5}") int topK,
                              @Value("${app.kb.rag.strategy:AUTO}") RetrievalStrategy strategy,
                              @Value("${app.kb.rag.text-candidates:32}") int textCandidates,
                              PublishedProductCatalog publishedCatalog) {
        Assert.isTrue(topK > 0, "RAG 检索片段数必须大于零");
        Assert.isTrue(textCandidates > 0, "文本候选数必须大于零");
        this.publishedCatalog = publishedCatalog;
        this.jdbc = jdbc;
        this.embeddings = embeddings;
        this.model = model;
        this.topK = topK;
        this.strategy = strategy;
        this.textCandidates = Math.max(topK, textCandidates);
    }

    static final class EmbeddingFailure extends IllegalStateException {
        EmbeddingFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private float[] embedQuestion(String text) {
        float[] vector;
        try {
            vector = embeddings.embed(text);
        } catch (RuntimeException cause) {
            throw new EmbeddingFailure("问题向量化失败", cause);
        }
        if (vector == null || vector.length == 0) throw new EmbeddingFailure("问题向量为空", null);
        boolean nonZero = false;
        for (float value : vector) {
            if (!Float.isFinite(value)) throw new EmbeddingFailure("问题向量包含无效数值", null);
            if (value != 0) nonZero = true;
        }
        if (!nonZero) throw new EmbeddingFailure("无法计算全零问题向量的余弦相似度", null);
        return vector;
    }

    @Override
    public List<Document> retrieve(Query query) {
        float[] vector = embedQuestion(query.text());
        if (strategy == RetrievalStrategy.TEXT_VECTOR || strategy == RetrievalStrategy.TEXT_VECTOR_CONTEXT) {
            return textSearch(query, vector);
        }
        var identifier = IdentifierQuery.parse(query.text());
        boolean hasIdentifier = !identifier.patterns().isEmpty();
        if (strategy == RetrievalStrategy.AUTO && !hasIdentifier) return textSearch(query, vector);

        var catalog = publishedCatalog.current();
        var match = catalog.match(query.text());
        var scope = catalog.brandScope(query.text());
        if (strategy == RetrievalStrategy.AUTO && match.tasks().isEmpty() && scope.included().isEmpty()) {
            return textSearch(query, vector);
        }
        String literal = Arrays.toString(vector);
        // Oversample before lexical reranking. For comparisons each document gets its own candidate pool.
        int candidates = (int) Math.min(Integer.MAX_VALUE, Math.max(32L, 4L * topK));
        var global = jdbc.query(NEAREST, (rs, row) -> document(rs),
                vector.length, literal, DocumentRepository.LIBRARY, model, candidates);
        var votes = new HashMap<String, Double>();
        if (hasIdentifier) {
            var combined = new LinkedHashMap<String, Document>();
            for (var hit : global) {
                if (!scope.excluded().contains(taskOf(hit))) combined.put(hit.getId(), hit);
            }
            var related = new HashSet<>(scope.included());
            related.addAll(match.tasks().keySet());
            for (var hit : identifierSearch(identifier, scope, related, vector.length, literal, candidates)) {
                combined.putIfAbsent(hit.document().getId(), hit.document());
                votes.put(hit.document().getId(), hit.vote());
            }
            global = new ArrayList<>(combined.values());
            global.sort(Comparator.comparingDouble((Document hit) -> hit.getScore()).reversed());
        }
        if (match.tasks().isEmpty()) {
            return EvidenceRanking.fuse(query.text(), global, votes).stream().limit(topK).toList();
        }
        String tasks = uuidArray(match.allTasks());
        var scoped = jdbc.query(NAMED, (rs, row) -> document(rs),
                vector.length, literal, DocumentRepository.LIBRARY, model, tasks, candidates);
        var union = new LinkedHashMap<String, Document>();
        for (var hit : scoped) union.put(hit.getId(), hit);
        for (var hit : global) {
            if (!"文档元数据".equals(hit.getMetadata().get("section"))) union.putIfAbsent(hit.getId(), hit);
        }
        var groups = new HashMap<String, List<Document>>();
        var dense = new ArrayList<>(union.values());
        dense.sort(Comparator.comparingDouble((Document hit) -> hit.getScore()).reversed());
        for (var hit : dense) {
            UUID task = taskOf(hit);
            var owner = match.tasks().get(task);
            var assigned = owner == null
                    ? catalog.mentionedIn(task, hit.getMetadata().get("section") + "\n" + hit.getText(), match)
                    : List.of(owner);
            for (var product : assigned) {
                var bound = hit.mutate().metadata("productId", product.id())
                        .metadata("productTaskId", product.task().toString())
                        .metadata("relatedTaskIds", match.relatedTasks().get(product.id()))
                        .metadata("relatedSections", catalog.relatedSections(product.id()))
                        .metadata("sharedEvidence", owner == null).build();
                groups.computeIfAbsent(product.id(), ignored -> new ArrayList<>()).add(bound);
            }
        }
        var ordered = match.products().stream()
                .map(product -> EvidenceRanking.fuse(match.remainder(), groups.getOrDefault(product.id(), List.of()), votes))
                .toList();
        var result = new ArrayList<Document>();
        var seen = new HashSet<String>();
        int rounds = ordered.stream().mapToInt(List::size).max().orElse(0);
        for (int i = 0; i < rounds && result.size() < topK; i++) {
            for (var group : ordered) {
                if (i < group.size() && seen.add(group.get(i).getId())) result.add(group.get(i));
                if (result.size() == topK) break;
            }
        }
        return result;
    }

    private List<Document> textSearch(Query query, float[] vector) {
        return TextVectorSearch.search(jdbc, query.text(), vector, model, textCandidates, topK);
    }

    private List<IdentifierHit> identifierSearch(IdentifierQuery query, ProductCatalog.BrandScope scope,
                                                  Set<UUID> related, int dimension, String vector, int limit) {
        String brands = scope.labels().stream().map(label -> "(?<![a-z0-9])" + label.replace(" ", "[[:space:][:punct:]]+")
                + "(?![a-z0-9])").collect(Collectors.joining("|"));
        return jdbc.query(IDENTIFIERS, (rs, row) -> new IdentifierHit(document(rs),
                        EvidenceRanking.rankVote(row + 1, rs.getDouble("reliability"))),
                dimension, vector, DocumentRepository.LIBRARY, model, uuidArray(scope.excluded()), uuidArray(related),
                String.join(IdentifierQuery.SEPARATOR, query.patterns()), String.join(IdentifierQuery.SEPARATOR, query.contextTerms()),
                String.join("|", query.patterns()), brands, brands, brands, limit);
    }

    private static UUID taskOf(Document document) {
        return UUID.fromString(document.getId().substring(0, document.getId().indexOf(':')));
    }

    static Document document(ResultSet rs) throws SQLException {
        int ordinal = rs.getInt("ordinal");
        double score = 1.0 - rs.getDouble("distance");
        return Document.builder().id(rs.getString("task_id") + ":" + ordinal)
                .text(rs.getString("text_content")).score(score)
                .metadata("path", rs.getString("relative_path")).metadata("section", rs.getString("section"))
                .metadata("lineStart", rs.getInt("line_start")).metadata("lineEnd", rs.getInt("line_end"))
                .metadata("ordinal", ordinal).metadata("score", score).build();
    }
}
