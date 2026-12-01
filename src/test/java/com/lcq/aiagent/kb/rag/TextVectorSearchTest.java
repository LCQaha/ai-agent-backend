package com.lcq.aiagent.kb.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.rag.Query;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TextVectorSearchTest {
    private JdbcTemplate jdbc;
    private final String model = "lexical-test-" + UUID.randomUUID();
    private final float[] query = {1, 0};

    @Test
    @EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
    void onlyCosineSortsInsideTheValidLexicalShortlist() {
        var data = new DriverManagerDataSource(System.getenv("KB_ETL_TEST_JDBC_URL"));
        jdbc = new JdbcTemplate(data);
        assertTrue(List.of("kb_etl_test", "etlworker").contains(jdbc.queryForObject("SELECT current_database()", String.class)));
        new TransactionTemplate(new DataSourceTransactionManager(data)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.execute("SELECT pg_advisory_xact_lock(610244, 1)");
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-upload.sql")).execute(data);
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('public.kb_document') IS NULL", Boolean.class))) {
                new ResourceDatabasePopulator(new ClassPathResource("db/kb-documents.sql")).execute(data);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-etl.sql")).execute(data);

            UUID active = version("READY", "INDEXED", model, true);
            chunk(active, 0, "青铜月轮 青铜月轮 青铜月轮", "[0,1]");
            chunk(active, 1, "青铜月轮", "[0.8,0.6]");
            chunk(active, 2, "青铜", "[1,0]");
            chunk(active, 3, "未命中文本的最近向量", "[1,0]");
            chunk(active, 4, "青铜月轮 青铜月轮 青铜月轮", "[0,0]");
            chunk(active, 5, "青铜月轮 青铜月轮 青铜月轮", "[1,0,0]");
            for (UUID task : List.of(version("READY", "INDEXED", model, false),
                    version("VERIFYING", "INDEXED", model, true), version("READY", "PROCESSING", model, true),
                    version("READY", "INDEXED", "old-model", true))) {
                chunk(task, 0, "青铜月轮 青铜月轮 青铜月轮 青铜月轮", "[1,0]");
            }

            var question = new Query("青铜月轮");
            var embeddings = mock(EmbeddingModel.class);
            when(embeddings.embed(question.text())).thenReturn(query);
            var retriever = new KnowledgeRetriever(jdbc, embeddings, model, 2, RetrievalStrategy.TEXT_VECTOR, 2);
            var hits = retriever.retrieve(question);
            assertEquals(List.of(active + ":1", active + ":0"), hits.stream().map(Document::getId).toList());
            assertEquals(0.8, hits.get(0).getScore(), 0.0001);
            var postProcessor = new KnowledgeContextExpander(JdbcClient.create(jdbc), model, 12000, RetrievalStrategy.TEXT_VECTOR, null);
            assertEquals(hits, postProcessor.process(question, hits));
            assertTrue(TextVectorSearch.search(jdbc, "丝绒", query, model, 32, 5).isEmpty());
            assertTrue(TextVectorSearch.search(jdbc, "%_?", query, model, 32, 5).isEmpty());
        });
    }

    private UUID version(String uploaded, String indexed, String embeddingModel, boolean published) {
        UUID document = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        jdbc.update("INSERT INTO public.kb_document(document_id,kb_id,relative_path) VALUES (?,'cosmetics',?)",
                document, document + ".md");
        jdbc.update("""
                INSERT INTO public.kb_import_task(task_id,document_id,task_token_hash,original_name,bucket,object_key,
                    content_type,expected_size,state,upload_mode,part_size)
                VALUES (?,?,'test','fixture.md','test',?,'text/markdown',10,?,'single',0)
                """, task, document, task.toString(), uploaded);
        if (published) jdbc.update("UPDATE public.kb_document SET current_task_id=? WHERE document_id=?", task, document);
        jdbc.update("INSERT INTO public.kb_etl_job(task_id,document_id,state,model) VALUES (?,?,?,?)",
                task, document, indexed, embeddingModel);
        return task;
    }

    private void chunk(UUID task, int ordinal, String text, String vector) {
        jdbc.update("""
                INSERT INTO public.kb_etl_chunk(task_id,ordinal,text_content,section,line_start,line_end,embedding)
                VALUES (?,?,?,'章节',1,1,?::vector)
                """, task, ordinal, text, vector);
    }
}
