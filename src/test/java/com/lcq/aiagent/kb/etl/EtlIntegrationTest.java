package com.lcq.aiagent.kb.etl;

import com.lcq.aiagent.kb.files.DocumentDeletionService;
import com.lcq.aiagent.kb.files.DocumentRepository;
import com.lcq.aiagent.kb.storage.UploadStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "KB_ETL_TEST_JDBC_URL", matches = ".+")
class EtlIntegrationTest {
    final UUID document = UUID.randomUUID();
    final String path = document + "/products.md";
    final String model = "test-" + document;
    JdbcTemplate jdbc;
    TransactionTemplate tx;
    EtlService jobs;

    @BeforeEach
    void setUp() {
        var data = new DriverManagerDataSource(System.getenv("KB_ETL_TEST_JDBC_URL"));
        jdbc = new JdbcTemplate(data);
        var name = jdbc.queryForObject("select current_database()", String.class);
        assertTrue("kb_etl_test".equals(name) || "etlworker".equals(name), "请使用独立的 ETL 测试库");
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        tx.executeWithoutResult(s -> {
            jdbc.execute("SELECT pg_advisory_xact_lock(610244, 1)");
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-upload.sql")).execute(data);
            if (jdbc.queryForObject("select to_regclass('public.kb_document') is null", Boolean.class)) {
                new ResourceDatabasePopulator(new ClassPathResource("db/kb-documents.sql")).execute(data);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-etl.sql")).execute(data);
        });
        jobs = new EtlService(jdbc, tx, model);
        jdbc.update("INSERT INTO public.kb_document(document_id,kb_id,relative_path) VALUES (?,'cosmetics',?)", document, path);
    }

    @AfterEach
    void removeOwnData() {
        if (jobs != null) retire();
    }

    void retire() {
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE public.kb_document SET current_task_id=NULL WHERE document_id=?", document);
            jdbc.update("DELETE FROM public.kb_import_task WHERE document_id=?", document);
            jdbc.update("DELETE FROM public.kb_document WHERE document_id=?", document);
        });
    }

    UUID revision(boolean notify) {
        UUID task = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO public.kb_import_task(task_id,document_id,task_token_hash,original_name,bucket,object_key,
                    content_type,expected_size,upload_mode,part_size,base_task_id)
                SELECT ?,document_id,repeat('a',64),'products.md','test-bucket',?,'text/markdown',10,'single',0,current_task_id
                FROM public.kb_document WHERE document_id=?
                """, task, task.toString(), document);
        var documents = new DocumentRepository(jdbc, tx, event -> {
            if (notify) jobs.onPublished((DocumentRepository.PublishedRevision) event);
        });
        documents.publish(task, 10, "etag", "version-1", "1".repeat(64));
        return task;
    }

    @Test
    void publishAndManualEnqueueAreIdempotentAndWorkersReadOnlyVerifiedVersion() {
        UUID task = revision(false); // An upload made before ETL was enabled.
        assertEquals("NOT_INDEXED", jobs.status(document).state());
        assertNull(jobs.claim());
        assertEquals("QUEUED", jobs.enqueue(document).state());
        assertEquals("QUEUED", jobs.enqueue(document).state());
        var storage = mock(UploadStorage.class);
        when(storage.openVersion("test-bucket", task.toString(), "version-1")).thenReturn(bytes("# 防晒\n用量建议\n# 色号\nB10"));
        var modelStub = mock(EmbeddingModel.class);
        when(modelStub.embed(anyList())).thenAnswer(invocation -> {
            assertEquals("PROCESSING", jobs.status(document).state());
            List<String> input = invocation.getArgument(0);
            assertTrue(input.get(0).contains(path));
            return List.of(new float[]{1, 2});
        });
        new EtlWorker(jobs, storage, new KnowledgeFileReader(), modelStub, 1, Duration.ofSeconds(2)).processOne();
        assertEquals(new EtlService.Status("INDEXED", 2, null), jobs.enqueue(document));
        assertNull(jobs.claim());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM public.kb_etl_chunk WHERE task_id=? AND vector_dims(embedding)=2", Integer.class, task));
        verify(storage).openVersion("test-bucket", task.toString(), "version-1");
    }

    @Test
    void directoryIndexSummaryIncludesDescendantsAndOnlyTheCurrentModelAcrossPages() {
        var documents = new DocumentRepository(jdbc, tx, event -> {});
        String dir = document.toString();
        revision(true);
        var work = jobs.claim();
        assertTrue(jobs.append(work, 0, List.of(new KnowledgeFileReader.Chunk("body", "", 1, 1)),
                List.of(new float[]{1, 2})));
        jobs.finish(work);
        tx.executeWithoutResult(transaction -> {
            transaction.setRollbackOnly();
            documents.lockPath(dir + "/nested/new.md");
            documents.lockPath(dir + "-other/unused.md");
            var page = documents.list(dir, 0, 1, model);
            assertEquals(List.of("nested"), page.entries().stream().map(DocumentRepository.Entry::name).toList());
            assertNull(page.entries().get(0).indexState());
            assertEquals(1, page.nextOffset());
            assertEquals(new DocumentRepository.IndexSummary(true, 2, Map.of("INDEXED", 1L, "SOURCE_PENDING", 1L)),
                    page.indexSummary());
            var second = documents.list(dir, 1, 1, model);
            assertNull(second.nextOffset());
            assertEquals(page.indexSummary(), second.indexSummary());
            assertEquals("READY", second.entries().get(0).latestState());
            assertEquals("INDEXED", second.entries().get(0).indexState());
            assertEquals(1, second.entries().get(0).chunkCount());
            assertEquals(page.indexSummary(), documents.list(dir, 10, 1, model).indexSummary());
            assertEquals("NOT_INDEXED", documents.list(dir, 1, 1, "another-model").entries().get(0).indexState());
            assertEquals(new DocumentRepository.IndexSummary(false, 2, Map.of("DISABLED", 2L)),
                    documents.list(dir, 0, 10, null).indexSummary());
            assertEquals(0, documents.list(dir + "/missing", 0, 10, model).indexSummary().total());
            jdbc.update("UPDATE public.kb_document SET relative_path=? WHERE document_id=?", dir + "/asset.jpg", document);
            assertEquals("UNSUPPORTED", documents.list(dir, 1, 1, model).entries().get(0).indexState());
        });
    }

    @Test
    void staleLeaseAndRetiredVersionsCannotPublish() {
        UUID old = revision(true);
        var stalled = jobs.claim();
        var chunks = List.of(new KnowledgeFileReader.Chunk("body", "section", 1, 2));
        var vectors = List.of(new float[]{1, 2});
        assertTrue(jobs.append(stalled, 0, chunks, vectors));
        jdbc.update("UPDATE public.kb_etl_job SET lease_until=now()-interval '1 minute' WHERE task_id=?", old);
        var recovered = new EtlService(jdbc, tx, model).claim();
        assertFalse(jobs.append(stalled, 1, chunks, vectors));
        assertTrue(jobs.append(recovered, 0, chunks, vectors));
        revision(false); // The index still retires when this upload runs with ETL disabled.
        jobs.finish(recovered);
        assertFalse(jobs.append(recovered, 1, chunks, vectors));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_etl_chunk WHERE task_id=?", Integer.class, old));
        assertEquals("NOT_INDEXED", jobs.status(document).state());
        jobs.enqueue(document);
        var latest = jobs.claim();
        assertTrue(jobs.append(latest, 0, chunks, vectors));
        retire();
        assertFalse(jobs.append(latest, 1, chunks, vectors));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_etl_chunk WHERE task_id=?", Integer.class, latest.taskId()));
    }

    @Test
    void deletingIndexedDirectoryRetiresExistingChunksAndPreventsWorkerFromWritingMore() {
        UUID task = revision(true);
        var run = jobs.claim();
        var chunks = List.of(new KnowledgeFileReader.Chunk("防晒", "产品", 1, 1));
        var vectors = List.of(new float[]{1, 2});
        assertTrue(jobs.append(run, 0, chunks, vectors));

        var objectKey = "imports/" + task + "/source.md";
        jdbc.update("UPDATE public.kb_import_task SET object_key=? WHERE task_id=?", objectKey, task);
        new ResourceDatabasePopulator(new ClassPathResource("db/kb-file-deletions.sql")).execute(jdbc.getDataSource());
        var storage = mock(UploadStorage.class);
        var deletion = new DocumentDeletionService(jdbc, tx, storage, "test-bucket");
        assertTrue(deletion.deleteDirectory(document.toString()));

        verify(storage).purgeObject(objectKey);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_etl_job WHERE task_id=?", Integer.class, task));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_etl_chunk WHERE task_id=?", Integer.class, task));
        assertFalse(jobs.append(run, 1, chunks, vectors));
    }

    @Test
    void failedPartialBatchesAreRemovedAndRetryCanPublish() {
        var task = revision(true);
        var storage = mock(UploadStorage.class);
        when(storage.openVersion(anyString(), anyString(), anyString())).thenAnswer(call -> bytes("# 甲\nA\n# 乙\nB"));
        var modelStub = mock(EmbeddingModel.class);
        when(modelStub.embed(anyList())).thenReturn(List.of(new float[]{1})).thenReturn(List.of(new float[]{0}))
                .thenReturn(List.of(new float[]{1}));
        var worker = new EtlWorker(jobs, storage, new KnowledgeFileReader(), modelStub, 1, Duration.ofSeconds(2));
        worker.processOne();
        assertEquals("FAILED", jobs.status(document).state());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_etl_chunk WHERE task_id=?", Integer.class, task));
        jobs.enqueue(document);
        worker.processOne();
        assertEquals("INDEXED", jobs.status(document).state());
    }

    @Test
    void malformedJsonlReportsTheLineAndDiscardsEarlierChunks() {
        jdbc.update("UPDATE public.kb_document SET relative_path=? WHERE document_id=?", document + ".jsonl", document);
        UUID task = revision(true);
        var storage = mock(UploadStorage.class);
        when(storage.openVersion(anyString(), anyString(), anyString()))
                .thenReturn(bytes("{\"text\":\"有效行\"}\ninvalid private content"));
        var modelStub = mock(EmbeddingModel.class);
        when(modelStub.embed(anyList())).thenReturn(List.of(new float[]{1}));
        new EtlWorker(jobs, storage, new KnowledgeFileReader(), modelStub, 1, Duration.ofSeconds(2)).processOne();
        var result = jobs.status(document);
        assertEquals("FAILED", result.state());
        assertTrue(result.error().contains("第 2 行"));
        assertFalse(result.error().contains("private content"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_etl_chunk WHERE task_id=?", Integer.class, task));
    }

    private ByteArrayInputStream bytes(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }
}
