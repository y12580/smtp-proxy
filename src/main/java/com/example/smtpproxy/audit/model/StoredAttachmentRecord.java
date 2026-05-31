package com.example.smtpproxy.audit.model;

import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;

@Data
@Entity
@Table(name = "stored_attachment")
public class StoredAttachmentRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, length = 36)
    private String sessionId;

    @Column(name = "mail_audit_id")
    private Long mailAuditId;

    @Column(name = "filename", nullable = false, length = 500)
    private String filename;

    @Column(name = "content_type", length = 255)
    private String contentType;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(name = "sha256", length = 64)
    private String sha256;

    @Column(name = "storage_path", length = 1000)
    private String storagePath;

    @Column(name = "download_url", length = 1000)
    private String downloadUrl;

    /** 上传耗时（毫秒） */
    @Column(name = "elapsed_ms")
    private Long elapsedMs;

    /** 上传结果状态：success / failed */
    @Column(name = "response_status", length = 20)
    private String responseStatus;

    /** 上传接口响应内容（本地存储为写盘结果，OSS/S3 为接口返回信息） */
    @Column(name = "response_body", length = 2000)
    private String responseBody;

    @Column(name = "created_at")
    private Instant createdAt = Instant.now();
}
