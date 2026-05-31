package com.example.smtpproxy.storage;

import com.example.smtpproxy.audit.AuditEvent;
import com.example.smtpproxy.audit.AuditEventType;
import com.example.smtpproxy.audit.AuditService;
import com.example.smtpproxy.config.SmtpProxyProperties;
import com.example.smtpproxy.exception.StorageException;
import com.example.smtpproxy.storage.model.PendingAttachment;
import com.example.smtpproxy.storage.model.StoredAttachment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Slf4j
@Service
@RequiredArgsConstructor
public class LocalFileAttachmentStorage implements AttachmentStorageService {

    private final SmtpProxyProperties properties;
    private final AuditService auditService;

    // 附件上传专用线程池，大小与 mimeProcessorExecutor.maxPoolSize 对齐
    private final Executor uploadExecutor = Executors.newFixedThreadPool(8,
        r -> { Thread t = new Thread(r, "attachment-upload"); t.setDaemon(true); return t; });

    // ── 并行批量上传 ──────────────────────────────────────────────────────────

    @Override
    public List<StoredAttachment> storeAll(String sessionId, List<PendingAttachment> attachments) {
        if (attachments.isEmpty()) return List.of();

        long batchStart = System.currentTimeMillis();

        // 每个附件提交到 uploadExecutor 并行执行
        List<CompletableFuture<StoredAttachment>> futures = attachments.stream()
            .map(att -> CompletableFuture.supplyAsync(
                () -> store(sessionId, att.getFilename(), att.getContentType(), att.getContent()),
                uploadExecutor))
            .toList();

        // 等待全部完成，收集结果；任一失败记录第一个异常
        StoredAttachment[] results = new StoredAttachment[futures.size()];
        StorageException firstFailure = null;

        for (int i = 0; i < futures.size(); i++) {
            try {
                results[i] = futures.get(i).join();
            } catch (CompletionException e) {
                Throwable cause = e.getCause();
                if (firstFailure == null) {
                    firstFailure = cause instanceof StorageException se
                        ? se
                        : new StorageException("Unexpected upload error: " + cause.getMessage(), cause);
                }
            }
        }

        if (firstFailure != null) {
            // 全部回滚：删除已成功上传的附件
            long rolledBack = Arrays.stream(results).filter(r -> r != null).count();
            Arrays.stream(results).filter(r -> r != null).forEach(this::delete);
            log.error("Batch upload failed sessionId={} rolledBack={}", sessionId, rolledBack);
            auditService.publish(new AuditEvent(sessionId, AuditEventType.ATTACHMENT_STORE_FAILED)
                .with("error", firstFailure.getMessage())
                .with("totalCount", (long) attachments.size())
                .with("rolledBack", rolledBack)
                .with("elapsedMs", System.currentTimeMillis() - batchStart));
            throw firstFailure;
        }

        long elapsed = System.currentTimeMillis() - batchStart;
        log.info("Batch upload complete sessionId={} count={} elapsed={}ms",
            sessionId, results.length, elapsed);

        return List.of(results);
    }

    // ── 单个附件上传 ──────────────────────────────────────────────────────────

    @Override
    public StoredAttachment store(String sessionId, String filename, String contentType, byte[] content) {
        long startMs = System.currentTimeMillis();
        try {
            String sha256 = sha256Hex(content);
            String dateDir = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
            String safeFilename = sanitizeFilename(filename) + "_" + sha256.substring(0, 8)
                + getExtension(filename);

            SmtpProxyProperties.Attachment.Storage.Local localConfig =
                properties.getAttachment().getStorage().getLocal();

            Path dir = Paths.get(localConfig.getBasePath(), dateDir, sessionId);
            Files.createDirectories(dir);

            Path filePath = dir.resolve(safeFilename);
            Files.write(filePath, content);

            String relativePath = dateDir + "/" + sessionId + "/" + safeFilename;
            String downloadUrl = localConfig.getBaseUrl() + "/" + relativePath;

            long elapsedMs = System.currentTimeMillis() - startMs;
            String responseBody = String.format("written to %s, size=%d bytes, elapsed=%dms",
                filePath, content.length, elapsedMs);

            log.info("Stored attachment sessionId={} filename={} size={} elapsed={}ms url={}",
                sessionId, filename, content.length, elapsedMs, downloadUrl);

            auditService.publish(new AuditEvent(sessionId, AuditEventType.ATTACHMENT_STORED)
                .with("filename", filename)
                .with("contentType", contentType)
                .with("sizeBytes", (long) content.length)
                .with("sha256", sha256)
                .with("storagePath", filePath.toString())
                .with("downloadUrl", downloadUrl)
                .with("elapsedMs", elapsedMs)
                .with("responseBody", responseBody));

            return new StoredAttachment(filename, contentType, content.length,
                sha256, filePath.toString(), downloadUrl);

        } catch (IOException e) {
            long elapsedMs = System.currentTimeMillis() - startMs;
            auditService.publish(new AuditEvent(sessionId, AuditEventType.ATTACHMENT_STORE_FAILED)
                .with("filename", filename)
                .with("contentType", contentType)
                .with("sizeBytes", (long) content.length)
                .with("elapsedMs", elapsedMs)
                .with("error", e.getMessage()));
            throw new StorageException("Failed to store attachment: " + filename, e);
        }
    }

    // ── 删除（回滚用）────────────────────────────────────────────────────────

    @Override
    public void delete(StoredAttachment attachment) {
        try {
            Files.deleteIfExists(Path.of(attachment.getStoragePath()));
            log.info("Deleted attachment filename={} path={}",
                attachment.getFilename(), attachment.getStoragePath());
        } catch (IOException e) {
            log.warn("Failed to delete attachment filename={} path={}",
                attachment.getFilename(), attachment.getStoragePath(), e);
        }
    }

    // ── 工具方法 ──────────────────────────────────────────────────────────────

    private String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            return "unknown";
        }
    }

    private String sanitizeFilename(String filename) {
        if (filename == null) return "attachment";
        String base = filename.contains(".") ? filename.substring(0, filename.lastIndexOf('.')) : filename;
        return base.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    }

    private String getExtension(String filename) {
        if (filename == null || !filename.contains(".")) return "";
        return "." + filename.substring(filename.lastIndexOf('.') + 1);
    }
}
