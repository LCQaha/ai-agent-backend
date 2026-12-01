package com.lcq.aiagent.kb.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.rag.Query;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowledgeRetrieverTest {
    private final EmbeddingModel embeddings = mock(EmbeddingModel.class);
    private final String model = "query-test-" + UUID.randomUUID();
    private final Query query = new Query("这款产品有哪几种规格？");
    private JdbcTemplate jdbc;

    @Test
    void rejectsInvalidQueryEmbeddingsBeforeCallingTheDatabase() {
        var db = mock(JdbcTemplate.class);
        var retriever = new KnowledgeRetriever(db, embeddings, model, 5);
        when(embeddings.embed(query.text())).thenReturn(null, new float[0], new float[]{0, 0}, new float[]{Float.NaN});
        for (int i = 0; i < 4; i++) assertThrows(IllegalStateException.class, () -> retriever.retrieve(query));
        verifyNoInteractions(db);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void retrievesRankedCurrentChunksAndExcludesUnusableCandidates() {
        var data = new DriverManagerDataSource(System.getenv("KB_ETL_TEST_JDBC_URL"));
        jdbc = new JdbcTemplate(data);
        String database = jdbc.queryForObject("SELECT current_database()", String.class);
        assertTrue(List.of("kb_etl_test", "etlworker").contains(database), "请使用独立的 ETL 测试库");
        new TransactionTemplate(new DataSourceTransactionManager(data)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.execute("SELECT pg_advisory_xact_lock(610244, 1)");
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-upload.sql")).execute(data);
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('public.kb_document') IS NULL", Boolean.class))) {
                new ResourceDatabasePopulator(new ClassPathResource("db/kb-documents.sql")).execute(data);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-etl.sql")).execute(data);

            UUID doc = document("cosmetics", "products/a.md");
            UUID current = version(doc, "READY", "INDEXED", model, true);
            chunk(current, 0, "50 ml", "[0.8,0.6]");
            chunk(current, 1, "30 ml", "[1,0]");
            chunk(current, 2, "无方向", "[0,0]");
            chunk(current, 3, "其他维数", "[1,0,0]");
            chunk(current, 4, "较远的候选", "[0,1]");
            UUID second = version(document("cosmetics", "products/b.md"), "READY", "INDEXED", model, true);
            chunk(second, 0, "另一产品", "[1,0]");
            chunk(version(doc, "READY", "INDEXED", model, false), 0, "历史版本", "[1,0]");
            chunk(version(document("cosmetics", "wrong-model"), "READY", "INDEXED", "other", true), 0, "其他模型", "[1,0]");
            chunk(version(document("cosmetics", "partial"), "READY", "PROCESSING", model, true), 0, "半成品", "[1,0]");
            chunk(version(document("cosmetics", "failed"), "READY", "FAILED", model, true), 0, "失败索引", "[1,0]");
            chunk(version(document("cosmetics", "unverified"), "VERIFYING", "INDEXED", model, true), 0, "待核验", "[1,0]");
            chunk(version(document("another-library", "a.md"), "READY", "INDEXED", model, true), 0, "其他知识库", "[1,0]");

            when(embeddings.embed(query.text())).thenReturn(new float[]{1, 0});
            var hits = new KnowledgeRetriever(jdbc, embeddings, model, 3).retrieve(query);
            assertEquals(List.of("30 ml", "另一产品", "50 ml"), hits.stream().map(Document::getText).toList());
            assertEquals(current + ":1", hits.get(0).getId());
            assertEquals(Map.of("path", model + "/products/a.md", "section", "规格", "lineStart", 8, "lineEnd", 10,
                    "ordinal", 1, "score", 1.0), hits.get(0).getMetadata());
            assertEquals(0.8, hits.get(2).getScore(), 0.0001);
            assertEquals(4, new KnowledgeRetriever(jdbc, embeddings, model, 50).retrieve(query).size());
            assertTrue(new KnowledgeRetriever(jdbc, embeddings, "absent-" + model, 5).retrieve(query).isEmpty());
        });
    }

    private UUID document(String library, String path) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO public.kb_document(document_id,kb_id,relative_path) VALUES (?,?,?)",
                id, library, model + "/" + path);
        return id;
    }

    private UUID version(UUID document, String uploadState, String indexState, String embeddingModel, boolean current) {
        UUID task = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO public.kb_import_task(task_id,document_id,task_token_hash,original_name,bucket,object_key,
                    content_type,expected_size,state,upload_mode,part_size)
                VALUES (?,?,'test','a.md','test',?,'text/markdown',10,?,'single',0)
                """, task, document, task.toString(), uploadState);
        if (current) jdbc.update("UPDATE public.kb_document SET current_task_id=? WHERE document_id=?", task, document);
        jdbc.update("INSERT INTO public.kb_etl_job(task_id,document_id,state,model) VALUES (?,?,?,?)",
                task, document, indexState, embeddingModel);
        return task;
    }

    private void chunk(UUID task, int ordinal, String text, String vector) {
        jdbc.update("""
                INSERT INTO public.kb_etl_chunk(task_id,ordinal,text_content,section,line_start,line_end,embedding)
                VALUES (?,?,?,'规格',8,10,?::vector)
                """, task, ordinal, text, vector);
    }
}
