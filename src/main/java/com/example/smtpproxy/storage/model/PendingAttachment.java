package com.example.smtpproxy.storage.model;

import lombok.Data;

/**
 * A single attachment pending upload — filename, MIME type, and raw bytes.
 * Passed as a batch to AttachmentStorageService.storeAll().
 */
@Data
public class PendingAttachment {
    private final String filename;
    private final String contentType;
    private final byte[] content;
}
