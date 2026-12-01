package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.kb.files.DocumentRepository;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Lexical shortlist first, then exact cosine ranking within that shortlist. */
final class TextVectorSearch {
    private TextVectorSearch() {}

    private static final String SEARCH = """
            WITH corpus AS MATERIALIZED (
                SELECT c.task_id, c.ordinal, d.relative_path,
                       lower(normalize(regexp_replace(c.section || chr(10) || c.text_content,
                             'https?://[^[:space:])]+', ' ', 'gi'), NFKC)) AS words
                FROM public.kb_document d
                JOIN public.kb_import_task t ON t.task_id = d.current_task_id AND t.document_id = d.document_id
                JOIN public.kb_etl_job j ON j.task_id = t.task_id AND j.document_id = d.document_id
                JOIN public.kb_etl_chunk c ON c.task_id = j.task_id
                WHERE d.kb_id = ? AND t.state = 'READY' AND j.state = 'INDEXED' AND j.model = ?
                  AND vector_dims(c.embedding) = ? AND vector_norm(c.embedding) > 0
            ), stats AS (
                SELECT count(*) AS n, avg(length(words)) AS avg_length FROM corpus
            ), terms AS (
                SELECT term FROM unnest(string_to_array(?, chr(31))) AS term
            ), hits AS MATERIALIZED (
                SELECT task_id, ordinal, relative_path, length(words) AS chars, term,
                       CASE WHEN term ~ '^[a-z]+$' THEN regexp_count(words, '(?<![a-z])' || term || '(?![a-z])')
                            WHEN term ~ '^[0-9]+$' THEN regexp_count(words, '(?<![0-9])' || term || '(?![0-9])')
                            ELSE (length(words) - length(replace(words, term, ''))) / length(term)
                       END AS tf
                FROM corpus CROSS JOIN terms WHERE strpos(words, term) > 0
            ), term_weights AS (
                SELECT *, count(*) OVER (PARTITION BY term) AS df FROM hits WHERE tf > 0
            ), shortlist AS MATERIALIZED (
                SELECT task_id, ordinal, relative_path,
                       sum(ln(1 + (n - df + 0.5) / (df + 0.5))
                           * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * chars / avg_length))) AS lexical_score
                FROM term_weights CROSS JOIN stats
                GROUP BY task_id, ordinal, relative_path
                ORDER BY lexical_score DESC, relative_path COLLATE "C", ordinal LIMIT ?
            )
            SELECT s.relative_path, c.task_id, c.ordinal, c.text_content, c.section, c.line_start, c.line_end,
                   c.embedding <=> ?::vector AS distance
            FROM shortlist s JOIN public.kb_etl_chunk c USING (task_id, ordinal)
            ORDER BY distance, s.relative_path COLLATE "C", c.ordinal LIMIT ?
            """;

    static List<Document> search(JdbcTemplate jdbc, String question, float[] vector, String model,
                                 int candidateLimit, int topK) {
        var terms = EvidenceRanking.frequencies(question).keySet().stream()
                .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()))
                .limit(64).toList();
        if (terms.isEmpty()) return List.of();
        return jdbc.query(SEARCH, (rs, row) -> KnowledgeRetriever.document(rs), DocumentRepository.LIBRARY,
                model, vector.length, String.join("\u001f", terms), candidateLimit, Arrays.toString(vector), topK);
    }
}
