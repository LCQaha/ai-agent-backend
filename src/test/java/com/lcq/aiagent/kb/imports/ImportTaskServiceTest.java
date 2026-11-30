package com.lcq.aiagent.kb.imports;

import com.lcq.aiagent.kb.auth.UploadAuthorization;
import com.lcq.aiagent.kb.files.DocumentRepository;
import com.lcq.aiagent.kb.imports.ImportTaskRepository.Task;
import org.springframework.transaction.support.TransactionTemplate;
import com.lcq.aiagent.kb.storage.UploadStorage;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.transaction.support.TransactionCallback;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ImportTaskServiceTest {
    private final ImportTaskRepository tasks = mock(ImportTaskRepository.class);
    private final UploadStorage storage = mock(UploadStorage.class);
    private final UploadAuthorization auth = mock(UploadAuthorization.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final ImportTaskService service = new ImportTaskService(tasks, documents, transactions, storage, auth, "kb", 5L << 20, 5L << 20);
    private final UUID id = UUID.randomUUID();

    private Task task(String state) {
        return new Task(id, "sample.md", "kb", "imports/" + id + "/source.md", "text/markdown", 24L << 20,
                state, "multipart", 5L << 20, "upload-id", null, null, null, null, Instant.EPOCH, UUID.randomUUID(), "0".repeat(64), "NEW");
    }

    @Test
    void reconcileRecoversAnObjectWithoutBrowserConfirmation() {
        Task task = task("PENDING_UPLOAD");
        when(tasks.due("kb")).thenReturn(List.of(task));
        when(storage.stat(task.key())).thenReturn(Optional.of(new UploadStorage.StoredObject(task.size(), "etag", "version")));
        when(tasks.startVerification(id, task.size(), "etag", "version")).thenReturn(true);
        String digest = "4".repeat(64);
        when(storage.sha256(task.key(), "version")).thenReturn(digest);
        service.reconcile();
        verify(documents).publish(id, task.size(), "etag", "version", digest);
        verify(tasks, never()).expireIfDue(id);
    }

    @Test
    void storageErrorDoesNotExpireOrAbortAnUpload() {
        Task task = task("PENDING_UPLOAD");
        when(tasks.due("kb")).thenReturn(List.of(task));
        when(storage.stat(task.key())).thenThrow(new IllegalStateException("storage unavailable"));
        service.reconcile();
        verify(tasks, never()).expireIfDue(id);
        verify(storage, never()).abortMultipart(any(), any());
    }

    @Test
    void expiredIncompleteMultipartAbortsAfterDurableTransition() {
        Task task = task("PENDING_UPLOAD");
        when(tasks.due("kb")).thenReturn(List.of(task));
        when(storage.stat(task.key())).thenReturn(Optional.empty());
        when(tasks.expireIfDue(id)).thenReturn(true);
        service.reconcile();
        verify(storage).abortMultipart(task.key(), "upload-id");
        verify(tasks).clearAbortedUpload(id);
        verify(tasks, never()).startVerification(any(), anyLong(), any(), any());
    }

    @Test
    void sizeMismatchSkipsReadingAndSuppliesNoVerifiedHash() {
        Task task = task("PENDING_UPLOAD");
        when(tasks.due("kb")).thenReturn(List.of(task));
        when(storage.stat(task.key())).thenReturn(Optional.of(new UploadStorage.StoredObject(12L, "etag", "v")));
        when(tasks.startVerification(id, 12L, "etag", "v")).thenReturn(true);
        service.reconcile();
        verify(documents).publish(id, 12L, "etag", "v", null);
        verify(storage, never()).sha256(any(), any());
    }

    @Test
    void unchangedUsesThePreviouslyVerifiedObjectVersionWithoutPresigning() {
        String hash = "4".repeat(64);
        var current = new DocumentRepository.Revision(id, "READY", "sample.md", "kb", "imports/a/source.md",
                "v1", 10L, hash, null, Instant.EPOCH);
        var detail = new DocumentRepository.Detail(UUID.randomUUID(), "docs/sample.md", current, current);
        when(documents.find("docs/sample.md")).thenReturn(detail);
        when(documents.lockPath("docs/sample.md")).thenReturn(detail);
        when(storage.stat(current.objectKey(), "v1")).thenReturn(Optional.of(new UploadStorage.StoredObject(10L, "e", "v1")));
        when(transactions.execute(any())).thenAnswer(inv -> inv.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        var request = new ImportTaskController.CreateRequest("sample.md", 10, "text/markdown", "docs/sample.md", hash, null);
        var result = service.create("grant", request, null);
        assertEquals("UNCHANGED", result.state());
        assertEquals(detail.documentId(), result.documentId());
        verify(storage, never()).signPut(any(), any(), any());
        verify(storage, never()).sha256(any(), any());
    }

    private Task multipartRegistration(String uploadId) {
        return new Task(id, "sample.md", "kb", "imports/" + id + "/source.md", "text/markdown", 24L << 20,
                "PENDING_UPLOAD", "multipart", 5L << 20, uploadId, null, null, null, null,
                Instant.now().plusSeconds(3600), id, null, "NEW");
    }

    private static ImportTaskController.CreateRequest registrationRequest() {
        return new ImportTaskController.CreateRequest("sample.md", 24L << 20, "text/markdown", null, null, null);
    }

    @Test
    void lostBindAcknowledgementPreservesTheCommittedMultipartUpload() {
        Task pending = multipartRegistration(null);
        Task committed = multipartRegistration("winner");
        when(transactions.execute(any())).thenReturn(pending);
        when(storage.createMultipart(pending.key(), pending.contentType())).thenReturn("winner");
        when(tasks.bindUploadId(id, "winner")).thenThrow(new IllegalStateException("connection dropped"));
        when(tasks.get(id)).thenReturn(committed);
        assertEquals(id, service.create("grant", registrationRequest(), null).taskId());
        verify(storage, never()).abortMultipart(any(), any());
    }

    @Test
    void lostBindAcknowledgementAbortsOnlyTheConfirmedLosingMultipartUpload() {
        Task pending = multipartRegistration(null);
        var lostReply = new IllegalStateException("connection dropped");
        when(transactions.execute(any())).thenReturn(pending);
        when(storage.createMultipart(pending.key(), pending.contentType())).thenReturn("loser");
        when(tasks.bindUploadId(id, "loser")).thenThrow(lostReply);
        when(tasks.get(id)).thenReturn(multipartRegistration("other-winner"));
        assertEquals(lostReply, assertThrows(IllegalStateException.class,
                () -> service.create("grant", registrationRequest(), null)));
        verify(storage).abortMultipart(pending.key(), "loser");
    }

    @Test
    void lostBindAcknowledgementAndUnavailableDatabaseKeepOriginalFailure() {
        Task pending = multipartRegistration(null);
        var ambiguous = new IllegalStateException("connection dropped");
        var unavailable = new IllegalStateException("database unavailable");
        when(transactions.execute(any())).thenReturn(pending);
        when(storage.createMultipart(pending.key(), pending.contentType())).thenReturn("unknown");
        when(tasks.bindUploadId(id, "unknown")).thenThrow(ambiguous);
        when(tasks.get(id)).thenThrow(unavailable);
        assertEquals(ambiguous, assertThrows(IllegalStateException.class,
                () -> service.create("grant", registrationRequest(), null)));
        assertEquals(unavailable, ambiguous.getSuppressed()[0]);
        verify(storage, never()).abortMultipart(any(), any());
    }

    @Test
    void alreadyReadyCompletionDoesNotCallStorageOrRequireFreshGrant() {
        when(tasks.findAuthorized(eq(id), any())).thenReturn(Optional.of(task("READY")));
        assertEquals("READY", service.complete(id, "a".repeat(43), List.of()).state());
        verifyNoInteractions(storage, auth);
    }

    @Test
    void invalidCapabilityCannotInspectOrCompleteAnObject() {
        assertThrows(ResponseStatusException.class, () -> service.complete(id, "wrong-token", List.of()));
        verifyNoInteractions(tasks, storage);
    }
}
