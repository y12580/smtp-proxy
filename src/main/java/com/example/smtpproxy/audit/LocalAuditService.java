package com.example.smtpproxy.audit;

import com.example.smtpproxy.audit.model.MailAuditRecord;
import com.example.smtpproxy.audit.model.SessionAuditRecord;
import com.example.smtpproxy.audit.model.StoredAttachmentRecord;
import com.example.smtpproxy.audit.payload.DeliveryAuditPayload;
import com.example.smtpproxy.config.SmtpProxyProperties;
import com.example.smtpproxy.repository.MailAuditRepository;
import com.example.smtpproxy.repository.SessionAuditRepository;
import com.example.smtpproxy.repository.StoredAttachmentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@Slf4j
@Service
public class LocalAuditService implements AuditService {

    private final SessionAuditRepository sessionRepo;
    private final MailAuditRepository mailRepo;
    private final StoredAttachmentRepository attachmentRepo;
    private final SmtpProxyProperties properties;
    private final ObjectMapper objectMapper;
    private final Executor auditExecutor;
    private final HttpClient httpClient;

    public LocalAuditService(SessionAuditRepository sessionRepo,
                              MailAuditRepository mailRepo,
                              StoredAttachmentRepository attachmentRepo,
                              SmtpProxyProperties properties,
                              ObjectMapper objectMapper,
                              @Qualifier("auditExecutor") Executor auditExecutor) {
        this.sessionRepo = sessionRepo;
        this.mailRepo = mailRepo;
        this.attachmentRepo = attachmentRepo;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.auditExecutor = auditExecutor;

        SmtpProxyProperties.Audit.Webhook wh = properties.getAudit().getWebhook();
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(wh.getConnectTimeoutMs()))
            .build();
    }

    @Override
    @Async("auditExecutor")
    public void publish(AuditEvent event) {
        try {
            Map<String, Object> logPayload = new java.util.LinkedHashMap<>(event.getPayload());
            logPayload.remove("mailContent");
            log.info("AUDIT sessionId={} type={} payload={}",
                event.getSessionId(), event.getType(), logPayload);

            switch (event.getType()) {
                case CONNECT              -> handleConnect(event);
                case AUTH_SUCCESS         -> handleAuthSuccess(event);
                case AUTH_FAILURE         -> handleAuthFailure(event);
                case DATA_COMPLETE        -> handleDataComplete(event);
                case FORWARDED            -> handleForwarded(event);
                case FORWARD_FAILED       -> handleForwardFailed(event);
                case ATTACHMENT_STORED    -> handleAttachmentStored(event);
                case ATTACHMENT_STORE_FAILED -> handleAttachmentStoreFailed(event);
                case QUIT, ERROR, TIMEOUT -> handleSessionEnd(event);
                case DISCONNECT           -> handleDisconnect(event);
                default -> {}
            }
        } catch (Exception e) {
            log.error("Audit publish failed for session={} type={}", event.getSessionId(), event.getType(), e);
        }
    }

    private void handleConnect(AuditEvent event) {
        SessionAuditRecord record = new SessionAuditRecord();
        record.setSessionId(event.getSessionId());
        record.setClientIp((String) event.getPayload().getOrDefault("clientIp", "unknown"));
        record.setClientPort((int) event.getPayload().getOrDefault("clientPort", 0));
        record.setConnectedAt(event.getTimestamp());
        sessionRepo.save(record);
    }

    private void handleAuthSuccess(AuditEvent event) {
        sessionRepo.findBySessionId(event.getSessionId()).ifPresent(record -> {
            record.setClientUser((String) event.getPayload().get("clientUser"));
            record.setUpstreamUser((String) event.getPayload().get("upstreamUser"));
            record.setAuthMode((String) event.getPayload().get("authMode"));
            sessionRepo.save(record);
        });
    }

    private void handleDataComplete(AuditEvent event) {
        MailAuditRecord record = new MailAuditRecord();
        record.setSessionId(event.getSessionId());
        record.setMailFrom((String) event.getPayload().getOrDefault("mailFrom", ""));
        record.setSentAt(Instant.now());

        try {
            Object rcptTo = event.getPayload().get("rcptTo");
            record.setRcptTo(objectMapper.writeValueAsString(rcptTo));
        } catch (Exception e) {
            record.setRcptTo("[]");
        }

        MailSnapshot snapshot = (MailSnapshot) event.getPayload().get("snapshot");
        if (snapshot != null) {
            record.setSubject(snapshot.getSubject());
            record.setMessageId(snapshot.getMessageId());
            record.setOriginalSize(snapshot.getOriginalSizeBytes());
            record.setProcessedSize(snapshot.getProcessedSizeBytes());
            record.setAttachmentCount(snapshot.getAttachments() != null ? snapshot.getAttachments().size() : 0);
            record.setAttachmentsExtracted(snapshot.isAttachmentsExtracted());

            if (properties.getAudit().getLocal().isLogMailContent()) {
                try {
                    int maxBytes = properties.getAudit().getLocal().getContentMaxSizeKb() * 1024;
                    String serialized = objectMapper.writeValueAsString(snapshot);
                    record.setMailContent(serialized.length() > maxBytes
                        ? serialized.substring(0, maxBytes)
                        : serialized);
                } catch (Exception e) {
                    log.warn("Failed to serialize MailSnapshot for session={}", event.getSessionId());
                }
            }
        }

        record.setUpstreamResponse((String) event.getPayload().get("upstreamResponse"));
        mailRepo.save(record);

        // Back-fill mail_audit_id on stored_attachment rows for this session.
        // auditExecutor is single-threaded, so ATTACHMENT_STORED events for this session
        // are guaranteed to have already been processed before DATA_COMPLETE arrives.
        if (record.getId() != null && snapshot != null && snapshot.isAttachmentsExtracted()) {
            List<StoredAttachmentRecord> attachments = attachmentRepo.findBySessionId(event.getSessionId());
            if (!attachments.isEmpty()) {
                Long mailAuditId = record.getId();
                attachments.forEach(a -> a.setMailAuditId(mailAuditId));
                attachmentRepo.saveAll(attachments);
                log.debug("Back-filled mail_audit_id={} for {} attachments sessionId={}",
                    mailAuditId, attachments.size(), event.getSessionId());
            }
        }
    }

    private void handleForwarded(AuditEvent event) {
        // Store upstream response on the session record — avoids a race with handleDataComplete
        // which creates the mail_audit row on the same executor but in a separate task.
        sessionRepo.findBySessionId(event.getSessionId()).ifPresent(record -> {
            record.setFinalState("FORWARDED");
            sessionRepo.save(record);
        });
        // Best-effort update of mail_audit; if DATA_COMPLETE hasn't landed yet, skip silently.
        List<MailAuditRecord> records = mailRepo.findBySessionId(event.getSessionId());
        if (!records.isEmpty()) {
            MailAuditRecord record = records.get(records.size() - 1);
            record.setUpstreamResponse((String) event.getPayload().get("upstreamResponse"));
            mailRepo.save(record);
        }
    }

    private void handleAuthFailure(AuditEvent event) {
        sessionRepo.findBySessionId(event.getSessionId()).ifPresent(record -> {
            record.setAuthFailureCount(record.getAuthFailureCount() + 1);
            sessionRepo.save(record);
        });
    }

    private void handleForwardFailed(AuditEvent event) {
        sessionRepo.findBySessionId(event.getSessionId()).ifPresent(record -> {
            record.setFinalState("FORWARD_FAILED");
            record.setDisconnectedAt(event.getTimestamp());
            sessionRepo.save(record);
        });
    }

    private void handleAttachmentStored(AuditEvent event) {
        Map<String, Object> p = event.getPayload();
        StoredAttachmentRecord record = new StoredAttachmentRecord();
        record.setSessionId(event.getSessionId());
        record.setFilename((String) p.getOrDefault("filename", ""));
        record.setContentType((String) p.get("contentType"));
        record.setSizeBytes(toLong(p.get("sizeBytes")));
        record.setSha256((String) p.get("sha256"));
        record.setStoragePath((String) p.get("storagePath"));
        record.setDownloadUrl((String) p.get("downloadUrl"));
        record.setElapsedMs(toLong(p.get("elapsedMs")));
        record.setResponseStatus("success");
        record.setResponseBody((String) p.getOrDefault("responseBody", "written to local filesystem"));
        attachmentRepo.save(record);
    }

    private void handleAttachmentStoreFailed(AuditEvent event) {
        Map<String, Object> p = event.getPayload();
        StoredAttachmentRecord record = new StoredAttachmentRecord();
        record.setSessionId(event.getSessionId());
        record.setFilename((String) p.getOrDefault("filename", ""));
        record.setContentType((String) p.get("contentType"));
        record.setSizeBytes(toLong(p.get("sizeBytes")));
        record.setElapsedMs(toLong(p.get("elapsedMs")));
        record.setResponseStatus("failed");
        record.setResponseBody((String) p.get("error"));
        attachmentRepo.save(record);
    }

    private Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Long l) return l;
        if (v instanceof Integer i) return i.longValue();
        if (v instanceof Number n) return n.longValue();
        return null;
    }

    private void handleDisconnect(AuditEvent event) {
        sessionRepo.findBySessionId(event.getSessionId()).ifPresent(record -> {
            record.setDisconnectedAt(event.getTimestamp());
            record.setFinalState("DISCONNECT");
            sessionRepo.save(record);
        });
    }

    private void handleSessionEnd(AuditEvent event) {
        sessionRepo.findBySessionId(event.getSessionId()).ifPresent(record -> {
            record.setDisconnectedAt(event.getTimestamp());
            record.setFinalState(event.getType().name());
            sessionRepo.save(record);
        });
    }

    @Override
    public CompletableFuture<Void> flush(String sessionId) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        auditExecutor.execute(() -> {
            try {
                DeliveryAuditPayload payload = buildPayload(sessionId);
                pushWebhook(sessionId, payload);
            } catch (Exception e) {
                log.error("Failed to build delivery audit payload for session={}", sessionId, e);
            }
            future.complete(null);
        });
        return future;
    }

    private void pushWebhook(String sessionId, DeliveryAuditPayload payload) {
        String url = properties.getAudit().getWebhook().getUrl();
        if (url == null || url.isBlank()) {
            log.debug("Webhook URL not configured, skipping push for session={}", sessionId);
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMillis(properties.getAudit().getWebhook().getReadTimeoutMs()))
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                log.info("Webhook push ok sessionId={} status={}", sessionId, response.statusCode());
            } else {
                log.warn("Webhook push failed sessionId={} status={} body={}",
                    sessionId, response.statusCode(), response.body());
            }
        } catch (Exception e) {
            log.error("Webhook push error sessionId={} url={}", sessionId, url, e);
        }
    }

    private DeliveryAuditPayload buildPayload(String sessionId) {
        SessionAuditRecord session = sessionRepo.findBySessionId(sessionId)
            .orElse(new SessionAuditRecord());

        List<MailAuditRecord> mailRecords = mailRepo.findBySessionId(sessionId);
        MailAuditRecord mail = mailRecords.isEmpty() ? null : mailRecords.get(mailRecords.size() - 1);

        List<StoredAttachmentRecord> storedAttachments = attachmentRepo.findBySessionId(sessionId);
        // Index stored attachments by filename for quick lookup when merging with MailSnapshot
        Map<String, StoredAttachmentRecord> storedByFilename = storedAttachments.stream()
            .collect(java.util.stream.Collectors.toMap(
                StoredAttachmentRecord::getFilename,
                a -> a,
                (a, b) -> a));  // keep first on duplicate filename

        // Build attachment list from MailSnapshot (all attachments) merged with stored records
        List<DeliveryAuditPayload.Attachment> attachments = new ArrayList<>();
        if (mail != null && mail.getMailContent() != null) {
            try {
                MailSnapshot snapshot = objectMapper.readValue(mail.getMailContent(), MailSnapshot.class);
                if (snapshot.getAttachments() != null) {
                    for (MailSnapshot.AttachmentInfo info : snapshot.getAttachments()) {
                        StoredAttachmentRecord stored = storedByFilename.get(info.getFilename());
                        attachments.add(DeliveryAuditPayload.Attachment.builder()
                            .filename(nvl(info.getFilename()))
                            .contentType(nvl(info.getContentType()))
                            .sizeBytes(info.getSizeBytes())
                            .md5(nvl(info.getMd5()))
                            .sha256(nvl(stored != null ? stored.getSha256() : info.getSha256()))
                            .extracted(info.isExtracted())
                            .storagePath(nvl(stored != null ? stored.getStoragePath() : null))
                            .downloadUrl(nvl(stored != null ? stored.getDownloadUrl() : null))
                            .elapsedMs(stored != null && stored.getElapsedMs() != null ? stored.getElapsedMs() : 0L)
                            .status(nvl(stored != null ? stored.getResponseStatus() : null))
                            .build());
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to parse MailSnapshot for session={}", sessionId, e);
            }
        }

        DeliveryAuditPayload.Mail mailPayload = DeliveryAuditPayload.Mail.builder()
            .subject(mail != null ? nvl(mail.getSubject()) : "")
            .messageId(mail != null ? nvl(mail.getMessageId()) : "")
            .mailFrom(mail != null ? nvl(mail.getMailFrom()) : "")
            .rcptTo(mail != null ? parseRcptTo(mail.getRcptTo()) : List.of())
            .originalSize(mail != null && mail.getOriginalSize() != null ? mail.getOriginalSize() : 0L)
            .processedSize(mail != null && mail.getProcessedSize() != null ? mail.getProcessedSize() : 0L)
            .upstreamResponse(mail != null ? nvl(mail.getUpstreamResponse()) : "")
            .sentAt(mail != null && mail.getSentAt() != null ? mail.getSentAt() : Instant.EPOCH)
            .build();

        return DeliveryAuditPayload.builder()
            .sessionId(nvl(session.getSessionId()))
            .clientIp(nvl(session.getClientIp()))
            .clientPort(session.getClientPort())
            .clientUser(nvl(session.getClientUser()))
            .upstreamUser(nvl(session.getUpstreamUser()))
            .authMode(nvl(session.getAuthMode()))
            .authFailureCount(session.getAuthFailureCount())
            .connectedAt(session.getConnectedAt())
            .disconnectedAt(session.getDisconnectedAt())
            .finalState(nvl(session.getFinalState()))
            .mail(mailPayload)
            .attachments(attachments)
            .build();
    }

    @SuppressWarnings("unchecked")
    private List<String> parseRcptTo(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, List.class);
        } catch (Exception e) {
            return List.of();
        }
    }

    private String nvl(String s) {
        return s != null ? s : "";
    }
}
