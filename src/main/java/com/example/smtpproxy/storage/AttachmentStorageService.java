package com.example.smtpproxy.storage;

import com.example.smtpproxy.storage.model.PendingAttachment;
import com.example.smtpproxy.storage.model.StoredAttachment;

import java.util.List;

public interface AttachmentStorageService {

    /**
     * Store a single attachment. Throws StorageException on failure.
     */
    StoredAttachment store(String sessionId, String filename, String contentType, byte[] content);

    /**
     * Store all pending attachments in parallel.
     * All uploads run concurrently; if any one fails the entire batch is rolled back
     * (already-stored attachments are deleted) and StorageException is rethrown.
     * Returns the stored results in the same order as the input list.
     */
    List<StoredAttachment> storeAll(String sessionId, List<PendingAttachment> attachments);

    /**
     * Delete a stored attachment. Failures are logged but never thrown —
     * used for rollback where a partial failure must not mask the original error.
     */
    void delete(StoredAttachment attachment);
}
