package com.example.smtpproxy.audit;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * Structured snapshot of a mail message for audit purposes.
 * Never contains attachment binary content — only metadata.
 */
@Data
@Builder
public class MailSnapshot {

    private String from;
    private List<String> to;
    private List<String> cc;
    private List<String> bcc;
    private String subject;
    private String messageId;

    /** "text", "html", or "multipart" */
    private String bodyType;

    /** Plain-text body, truncated to contentMaxSizeKb if configured */
    private String textBody;

    /** HTML body, truncated to contentMaxSizeKb if configured */
    private String htmlBody;

    private List<AttachmentInfo> attachments;

    /** True when at least one attachment was extracted to storage */
    private boolean attachmentsExtracted;

    private long originalSizeBytes;
    private long processedSizeBytes;

    @Data
    @Builder
    public static class AttachmentInfo {
        private String filename;
        private String contentType;
        private long sizeBytes;
        /** MD5 hex of the raw attachment bytes */
        private String md5;
        /** SHA-256 hex of the raw attachment bytes */
        private String sha256;
        /** Download URL if the attachment was extracted to storage, null otherwise */
        private String downloadUrl;
        /** True when this attachment was extracted (size exceeded threshold) */
        private boolean extracted;
    }
}
