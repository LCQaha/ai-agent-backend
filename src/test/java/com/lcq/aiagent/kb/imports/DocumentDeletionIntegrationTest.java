package com.lcq.aiagent.kb.imports;

import com.lcq.aiagent.kb.auth.UploadAuthorization;
import com.lcq.aiagent.kb.files.DocumentDeletionService;
import com.lcq.aiagent.kb.files.DocumentRepository;
import com.lcq.aiagent.kb.storage.UploadStorage;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.s3.model.S3Exception;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "KB_DELETE_TEST_JDBC_URL", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DocumentDeletionIntegrationTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private DocumentRepository documents;
    private ImportTaskRepository tasks;
    private ImportTaskService uploads;
    private UploadStorage storage;
    private DocumentDeletionService deletion;
    private String bucket;
    private String path;
    private static final String TOKEN = "A".repeat(43);

    @BeforeAll
    void createSchema() {
        var source = new DriverManagerDataSource(System.getenv("KB_DELETE_TEST_JDBC_URL"));
        jdbc = new JdbcTemplate(source);
        assertEquals("kb_delete_test", jdbc.queryForObject("select current_database()", String.class));
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        transactions.executeWithoutResult(tx -> {
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-upload.sql")).execute(source);
            if (Boolean.TRUE.equals(jdbc.queryForObject("select to_regclass('public.kb_document') is null", Boolean.class))) {
                new ResourceDatabasePopulator(new ClassPathResource("db/kb-documents.sql")).execute(source);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/kb-file-deletions.sql")).execute(source);
        });
    }

    @BeforeEach
    void wireServices() {
        storage = mock(UploadStorage.class);
        bucket = "delete-test-" + UUID.randomUUID();
        path = UUID.randomUUID() + "/README.md";
        tasks = new ImportTaskRepository(jdbc);
        documents = new DocumentRepository(jdbc, transactions, event -> {});
        var authorization = mock(UploadAuthorization.class);
        when(authorization.requireGrant("grant")).thenReturn(Instant.now().plusSeconds(600));
        uploads = new ImportTaskService(tasks, documents, transactions, storage, authorization, bucket, 5L << 20, 5L << 20);
        deletion = new DocumentDeletionService(jdbc, transactions, storage, bucket);
    }

    private ImportTaskController.CreateRequest request(String target, String hashDigit) {
        return new ImportTaskController.CreateRequest("README.md", 4, "text/markdown", target, hashDigit.repeat(64), UUID.randomUUID());
    }

    private void publish(ImportTaskService.Created task, String hash) {
        assertTrue(tasks.startVerification(task.taskId(), 4, "etag", "v1"));
        documents.publish(task.taskId(), 4, "etag", "v1", hash);
    }

    private ImportTaskService.Created upload(String path, String hashDigit) {
        var request = request(path, hashDigit);
        var task = uploads.create("grant", request, TOKEN);
        publish(task, request.sha256());
        return task;
    }

    @Test
    void directoryDeletionFollowsExactPathSegmentsAcrossAllDescendantsAndRevisions() {
        String base = UUID.randomUUID().toString();
        String directory = base + "/草本%_";
        var first = upload(directory + "/README.md", "a");
        var updated = upload(directory + "/README.md", "b");
        var nested = upload(directory + "/产品/防晒/README.md", "c");
        var prefixNeighbor = upload(directory + "-副本/README.md", "d");
        var likeNeighbor = upload(base + "/草本ABC/README.md", "e");

        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> deletion.deleteDirectory("")).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> deletion.deleteDirectory("/")).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> deletion.deleteDirectory(directory + "/README.md")).getStatusCode());
        assertTrue(deletion.deleteDirectory(directory));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> deletion.deleteDirectory(directory)).getStatusCode());

        assertNull(documents.find(directory + "/README.md"));
        assertNull(documents.find(directory + "/产品/防晒/README.md"));
        verify(storage).purgeObject(first.objectKey());
        verify(storage).purgeObject(updated.objectKey());
        verify(storage).purgeObject(nested.objectKey());
        verify(storage, never()).purgeObject(prefixNeighbor.objectKey());
        verify(storage, never()).purgeObject(likeNeighbor.objectKey());
        assertEquals(prefixNeighbor.taskId(), documents.find(directory + "-副本/README.md").current().taskId());
        assertEquals(likeNeighbor.taskId(), documents.find(base + "/草本ABC/README.md").current().taskId());
    }

    @Test
    void activeDescendantBlocksWholeDirectoryEvenIfItArrivesDuringStorageCheck() {
        String directory = UUID.randomUUID().toString();
        var ready = upload(directory + "/README.md", "a");
        String pendingPath = directory + "/新建/README.md";
        doAnswer(call -> {
            uploads.create("grant", request(pendingPath, "b"), TOKEN);
            return null;
        }).when(storage).checkVersionListing(ready.objectKey());

        // The first deletion races the new upload; the second already sees its PENDING_UPLOAD task.
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> deletion.deleteDirectory(directory)).getStatusCode());
        }
        assertEquals(ready.taskId(), documents.find(directory + "/README.md").current().taskId());
        assertEquals("PENDING_UPLOAD", documents.find(pendingPath).latest().state());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_deleted_object WHERE bucket=?", Integer.class, bucket));
        verify(storage, never()).purgeObject(anyString());
    }

    @Test
    void wholeDirectoryRetiresBeyondListingPageAndCompletesRemainingObjectCleanup() {
        String directory = UUID.randomUUID().toString();
        int count = 201; // One more than the default HTTP directory page.
        jdbc.update("""
                WITH documents AS (
                    INSERT INTO public.kb_document(document_id, kb_id, relative_path)
                    SELECT gen_random_uuid(), ?, ? || '/' || n || '.md' FROM generate_series(1, ?) n
                    RETURNING document_id, relative_path
                )
                INSERT INTO public.kb_import_task(task_id,document_id,task_token_hash,original_name,bucket,
                    object_key,content_type,expected_size,upload_mode,part_size,state)
                SELECT document_id, document_id, repeat('a',64), split_part(relative_path,'/',2), ?,
                    'imports/' || document_id || '/source.md', 'text/markdown', 4, 'single', 0, 'READY' FROM documents
                """, DocumentRepository.LIBRARY, directory, count, bucket);
        jdbc.update("""
                UPDATE public.kb_document d SET current_task_id=t.task_id FROM public.kb_import_task t
                WHERE d.document_id=t.document_id AND t.bucket=?
                """, bucket);
        assertEquals(200, documents.list(directory, 0, 200, null).nextOffset());

        assertFalse(deletion.deleteDirectory(directory)); // Directory is gone, physical cleanup continues.
        assertTrue(documents.list(directory, 0, 200, null).entries().isEmpty());
        assertEquals(count, jdbc.queryForObject("SELECT count(*) FROM public.kb_deleted_object WHERE bucket=?", Integer.class, bucket));
        for (int run = 0; run < 10; run++) deletion.reconcile();
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM public.kb_deleted_object WHERE bucket=? AND cleaned_at IS NULL
                """, Integer.class, bucket));
        verify(storage, times(count)).purgeObject(anyString());
    }

    @Test
    void storageFailurePreservesCleanupAndRetryCannotTouchReplacementOrNeighbor() {
        var oldRequest = request(path, "a");
        var original = uploads.create("grant", oldRequest, TOKEN);
        publish(original, oldRequest.sha256());
        var newerRequest = request(path, "b");
        var newer = uploads.create("grant", newerRequest, TOKEN);
        publish(newer, newerRequest.sha256());
        var neighborRequest = request("elsewhere/" + path, "c");
        var neighbor = uploads.create("grant", neighborRequest, TOKEN);
        publish(neighbor, neighborRequest.sha256());

        doThrow(new IllegalStateException("storage offline")).when(storage).purgeObject(original.objectKey());
        assertFalse(deletion.delete(original.documentId()));
        assertNull(documents.find(path));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_import_task WHERE document_id=?", Integer.class, original.documentId()));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM public.kb_deleted_object WHERE document_id=?", Integer.class, original.documentId()));

        var replay = assertThrows(ResponseStatusException.class, () -> uploads.create("grant", oldRequest, TOKEN));
        assertEquals(HttpStatus.CONFLICT, replay.getStatusCode());
        var replacement = uploads.create("grant", request(path, "c"), TOKEN);
        assertNotEquals(original.documentId(), replacement.documentId());
        doNothing().when(storage).purgeObject(original.objectKey());
        jdbc.update("UPDATE public.kb_deleted_object SET next_check_at=now() WHERE document_id=?", original.documentId());
        deletion.reconcile();
        assertTrue(deletion.delete(original.documentId()));
        assertTrue(deletion.delete(UUID.randomUUID()));
        verify(storage, atLeast(2)).purgeObject(original.objectKey());
        verify(storage, atLeastOnce()).purgeObject(newer.objectKey());
        verify(storage, never()).purgeObject(neighbor.objectKey());
        verify(storage, never()).purgeObject(replacement.objectKey());
        assertEquals(replacement.documentId(), documents.find(path).documentId());
        assertEquals(neighbor.documentId(), documents.find(neighborRequest.relativePath()).documentId());
    }

    @Test
    void refusesActiveOrVerifyingRevisionWithoutRemovingPublishedOriginal() {
        var baseRequest = request(path, "1");
        var base = uploads.create("grant", baseRequest, TOKEN);
        publish(base, baseRequest.sha256());
        var updating = uploads.create("grant", request(path, "2"), TOKEN);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> deletion.delete(base.documentId())).getStatusCode());
        assertTrue(tasks.startVerification(updating.taskId(), 4, "etag", "v2"));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> deletion.delete(base.documentId())).getStatusCode());
        assertEquals(base.taskId(), documents.find(path).current().taskId());
        verify(storage, never()).purgeObject(anyString());
    }

    @Test
    void failedMultipartAbortIsRetriedFromDurableCleanup() {
        var large = new ImportTaskController.CreateRequest("README.md", 7L << 20, "text/markdown",
                path, "a".repeat(64), UUID.randomUUID());
        when(storage.createMultipart(anyString(), anyString())).thenReturn("incomplete-multipart");
        var multipart = uploads.create("grant", large, TOKEN);
        jdbc.update("UPDATE public.kb_import_task SET expires_at=now() WHERE task_id=?", multipart.taskId());
        assertTrue(tasks.expireIfDue(multipart.taskId()));
        doThrow(new IllegalStateException("abort unavailable")).doNothing()
                .when(storage).abortMultipart(multipart.objectKey(), "incomplete-multipart");

        assertFalse(deletion.delete(multipart.documentId()));
        assertNull(documents.find(path));
        assertTrue(deletion.delete(multipart.documentId()));
        verify(storage, times(2)).abortMultipart(multipart.objectKey(), "incomplete-multipart");
        verify(storage, atLeastOnce()).purgeObject(multipart.objectKey());
    }

    @Test
    void aNewUploadCanUseThePathWhileOldObjectDeletionIsInFlight() throws Exception {
        var former = request(path, "4");
        var previous = uploads.create("grant", former, TOKEN);
        publish(previous, former.sha256());

        var purgeStarted = new CountDownLatch(1);
        var releasePurge = new CountDownLatch(1);
        doAnswer(invocation -> {
            purgeStarted.countDown();
            assertTrue(releasePurge.await(10, TimeUnit.SECONDS));
            return null;
        }).when(storage).purgeObject(previous.objectKey());

        var executor = Executors.newSingleThreadExecutor();
        try {
            var inFlight = executor.submit(() -> deletion.delete(previous.documentId()));
            assertTrue(purgeStarted.await(10, TimeUnit.SECONDS));
            var newFile = uploads.create("grant", request(path, "5"), TOKEN);
            releasePurge.countDown();
            assertTrue(inFlight.get(10, TimeUnit.SECONDS));
            assertTrue(deletion.delete(previous.documentId()));
            assertNotEquals(previous.objectKey(), newFile.objectKey());
            assertEquals(newFile.documentId(), documents.find(path).documentId());
            verify(storage, never()).purgeObject(newFile.objectKey());
        } finally {
            releasePurge.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deniedVersionListingLeavesBothRevisionsAvailableAndQueuesNothing() {
        var first = request(path, "1");
        var original = uploads.create("grant", first, TOKEN);
        publish(original, first.sha256());
        var second = request(path, "2");
        var latest = uploads.create("grant", second, TOKEN);
        publish(latest, second.sha256());

        var denied = S3Exception.builder().statusCode(403)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied").build()).build();
        doThrow(denied).when(storage).checkVersionListing(anyString());

        var failure = assertThrows(ResponseStatusException.class, () -> deletion.delete(original.documentId()));
        assertEquals(HttpStatus.FORBIDDEN, failure.getStatusCode());
        assertTrue(failure.getReason().contains("ListBucketVersions"));
        assertEquals(latest.taskId(), documents.find(path).current().taskId());
        assertEquals("READY", tasks.get(original.taskId()).state());
        assertEquals("READY", tasks.get(latest.taskId()).state());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM public.kb_deleted_object WHERE document_id=?", Integer.class, original.documentId()));
        verify(storage, never()).purgeObject(anyString());
    }
}
