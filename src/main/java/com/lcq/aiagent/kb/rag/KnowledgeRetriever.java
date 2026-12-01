package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.kb.files.DocumentRepository;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

import java.util.Arrays;
import java.util.List;

@Component
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
public class KnowledgeRetriever implements DocumentRetriever {
    // CASE protects the distance operator on mixed dimensions. Zero-norm vectors have NaN cosine distance.
    private static final String NEAREST = """
            SELECT * FROM (
                SELECT d.relative_path, c.task_id, c.ordinal, c.text_content, c.section, c.line_start, c.line_end,
                       CASE WHEN vector_dims(c.embedding) = ? THEN c.embedding <=> ?::vector END AS distance
                FROM public.kb_document d
                JOIN public.kb_import_task t ON t.task_id = d.current_task_id AND t.document_id = d.document_id
                JOIN public.kb_etl_job j ON j.task_id = t.task_id AND j.document_id = d.document_id
                JOIN public.kb_etl_chunk c ON c.task_id = j.task_id
                WHERE d.kb_id = ? AND t.state = 'READY' AND j.state = 'INDEXED' AND j.model = ?
            ) candidates
            WHERE distance BETWEEN 0 AND 2
            ORDER BY distance, relative_path COLLATE "C", ordinal
            LIMIT ?
            """;

    private final JdbcTemplate jdbc;
    private final EmbeddingModel embeddings;
    private final String model;
    private final int topK;

    public KnowledgeRetriever(JdbcTemplate jdbc, EmbeddingModel embeddings,
                              @Value("${spring.ai.openai.embedding.model}") String model,
                              @Value("${app.kb.rag.top-k:5}") int topK) {
        Assert.isTrue(topK > 0, "RAG 检索片段数必须大于零");
        this.jdbc = jdbc;
        this.embeddings = embeddings;
        this.model = model;
        this.topK = topK;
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
        return jdbc.query(NEAREST, (rs, row) -> {
            int ordinal = rs.getInt("ordinal");
            double score = 1.0 - rs.getDouble("distance");
            return Document.builder().id(rs.getString("task_id") + ":" + ordinal)
                    .text(rs.getString("text_content")).score(score)
                    .metadata("path", rs.getString("relative_path"))
                    .metadata("section", rs.getString("section"))
                    .metadata("lineStart", rs.getInt("line_start"))
                    .metadata("lineEnd", rs.getInt("line_end"))
                    .metadata("ordinal", ordinal)
                    .metadata("score", score)
                    .build();
        }, vector.length, Arrays.toString(vector), DocumentRepository.LIBRARY, model, topK);
    }
}
