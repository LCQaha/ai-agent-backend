package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.kb.files.DocumentRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Shares the product metadata snapshot while its published document versions stay current. */
@Component
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
final class PublishedProductCatalog {
    static final String LIVE = """
            FROM public.kb_document d
            JOIN public.kb_import_task t ON t.task_id = d.current_task_id AND t.document_id = d.document_id
            JOIN public.kb_etl_job j ON j.task_id = t.task_id AND j.document_id = d.document_id
            """;
    static final String PUBLISHED = """
            WHERE d.kb_id = ? AND t.state = 'READY' AND j.state = 'INDEXED' AND j.model = ?
            """;
    private static final String VERSIONS = "SELECT t.task_id " + LIVE + PUBLISHED + " ORDER BY t.task_id";
    private static final String HEADERS = """
            SELECT t.task_id, header.text_content, body.title
            """ + LIVE + """
            JOIN public.kb_etl_chunk first ON first.task_id = t.task_id AND first.ordinal = 0
                                             AND first.section = '文档元数据'
            LEFT JOIN LATERAL (
                SELECT c.ordinal, split_part(c.section, ' / ', 1) AS title
                FROM public.kb_etl_chunk c WHERE c.task_id = t.task_id AND c.section <> '文档元数据'
                ORDER BY c.ordinal LIMIT 1
            ) body ON true
            JOIN LATERAL (
                SELECT string_agg(CASE WHEN line_start > previous_end THEN chr(10) ELSE '' END || text_content,
                                  '' ORDER BY ordinal) AS text_content
                FROM (
                    SELECT c.ordinal, c.line_start, c.text_content, lag(c.line_end) OVER (ORDER BY ordinal) AS previous_end
                    FROM public.kb_etl_chunk c
                    WHERE c.task_id = t.task_id AND (body.ordinal IS NULL OR c.ordinal < body.ordinal)
                ) parts
            ) header ON true
            """ + PUBLISHED + " ORDER BY d.relative_path COLLATE \"C\"";

    private static final String CHAPTERS = "SELECT DISTINCT c.task_id, c.section " + LIVE
            + " JOIN public.kb_etl_chunk c ON c.task_id = j.task_id " + PUBLISHED + """
              AND c.task_id = ANY (?::uuid[]) AND c.section <> '文档元数据' ORDER BY c.task_id, c.section
            """;

    private record CatalogVersion(List<UUID> versions, ProductCatalog catalog) {}
    private volatile CatalogVersion cached;

    private final JdbcTemplate jdbc;
    private final String model;

    PublishedProductCatalog(JdbcTemplate jdbc, @Value("${spring.ai.openai.embedding.model}") String model) {
        this.jdbc = jdbc;
        this.model = model;
    }

    ProductCatalog current() {
        var versions = jdbc.queryForList(VERSIONS, UUID.class, DocumentRepository.LIBRARY, model);
        var snapshot = cached;
        if (snapshot != null && snapshot.versions().equals(versions)) return snapshot.catalog();
        var headers = jdbc.query(HEADERS, (rs, row) -> new ProductCatalog.Header(rs.getObject("task_id", UUID.class),
                rs.getString("text_content"), rs.getString("title")), DocumentRepository.LIBRARY, model);
        var catalog = new ProductCatalog(headers, tasks -> jdbc.query(CHAPTERS,
                (rs, row) -> new ProductCatalog.Chapter(rs.getObject("task_id", UUID.class), rs.getString("section")),
                DocumentRepository.LIBRARY, model,
                uuidArray(tasks)));
        cached = new CatalogVersion(versions, catalog);
        return catalog;
    }

    static String uuidArray(Set<UUID> tasks) {
        return tasks.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }
}
