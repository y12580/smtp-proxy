package com.example.smtpproxy.audit.model;

import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;

@Data
@Entity
@Table(name = "mail_audit")
public class MailAuditRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, length = 36)
    private String sessionId;

    @Column(name = "mail_from", nullable = false, length = 255)
    private String mailFrom;

    @Column(name = "rcpt_to", nullable = false, length = 2000)
    private String rcptTo;

    @Column(name = "subject", length = 1000)
    private String subject;

    @Column(name = "message_id", length = 255)
    private String messageId;

    @Column(name = "original_size")
    private Long originalSize;

    @Column(name = "processed_size")
    private Long processedSize;

    @Column(name = "attachment_count")
    private int attachmentCount;

    @Column(name = "attachments_extracted")
    private boolean attachmentsExtracted;

    @Column(name = "mail_content", columnDefinition = "CLOB")
    private String mailContent;

    @Column(name = "upstream_response", length = 255)
    private String upstreamResponse;

    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(name = "created_at")
    private Instant createdAt = Instant.now();
}
