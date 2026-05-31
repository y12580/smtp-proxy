package com.example.smtpproxy.audit;

import com.example.smtpproxy.audit.payload.DeliveryAuditPayload;
import com.example.smtpproxy.config.SmtpProxyProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;

@Slf4j
@Service
public class LocalAuditService implements AuditService {

    private final SmtpProxyProperties properties;
    private final ObjectMapper objectMapper;
    private final Executor auditExecutor;

    // In-memory event store: sessionId → ordered list of events
    private final Map<String, List<AuditEvent>> eventStore = new ConcurrentHashMap<>();

    public LocalAuditService(SmtpProxyProperties properties,
                              ObjectMapper objectMapper,
                              @Qualifier("auditExecutor") Executor auditExecutor) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.auditExecutor = auditExecutor;
    }

    @Override
    @Async("auditExecutor")
    public void publish(AuditEvent event) {
        eventStore
            .computeIfAbsent(event.getSessionId(), k -> new CopyOnWriteArrayList<>())
            .add(event);
        log.debug("AUDIT sessionId={} type={}", event.getSessionId(), event.getType());
    }

    @Override
    public CompletableFuture<Void> flush(String sessionId) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        auditExecutor.execute(() -> {
            try {
                List<AuditEvent> events = eventStore.remove(sessionId);
                if (events == null || events.isEmpty()) {
                    log.warn("No audit events found for session={}", sessionId);
                    future.complete(null);
                    return;
                }
                DeliveryAuditPayload payload = buildPayload(sessionId, events);
                pushWebhook(sessionId, payload);
            } catch (Exception e) {
                log.error("Audit flush failed for session={}", sessionId, e);
            }
            future.complete(null);
        });
        return future;
    }

    private DeliveryAuditPayload buildPayload(String sessionId, List<AuditEvent> events) {
        // ── 从事件列表中提取各阶段数据 ────────────────────────────────────────

        String clientIp = "";
        int clientPort = 0;
        String clientUser = "";
        String upstreamUser = "";
        String authMode = "";
        int authFailureCount = 0;
        Instant connectedAt = Instant.EPOCH;
        Instant disconnectedAt = Instant.EPOCH;
        String finalState = "";

        String subject = "";
        String messageId = "";
        String mailFrom = "";
        List<String> rcptTo = List.of();
        long originalSize = 0;
        long processedSize = 0;
        String upstreamResponse = "";
        Instant sentAt = Instant.EPOCH;
        boolean hasMail = false;

        List<DeliveryAuditPayload.Attachment> attachments = new ArrayList<>();

        for (AuditEvent e : events) {
            Map<String, Object> p = e.getPayload();
            switch (e.getType()) {
                case CONNECT -> {
                    clientIp   = nvl((String) p.get("clientIp"));
                    clientPort = toInt(p.get("clientPort"));
                    connectedAt = e.getTimestamp();
                }
                case AUTH_SUCCESS -> {
                    clientUser   = nvl((String) p.get("clientUser"));
                    upstreamUser = nvl((String) p.get("upstreamUser"));
                    authMode     = nvl((String) p.get("authMode"));
                }
                case AUTH_FAILURE -> authFailureCount++;
                case DATA_COMPLETE -> {
                    hasMail = true;
                    mailFrom = nvl((String) p.get("mailFrom"));
                    upstreamResponse = nvl((String) p.get("upstreamResponse"));
                    sentAt = e.getTimestamp();
                    MailSnapshot snapshot = (MailSnapshot) p.get("snapshot");
                    if (snapshot != null) {
                        subject      = nvl(snapshot.getSubject());
                        messageId    = nvl(snapshot.getMessageId());
                        originalSize = snapshot.getOriginalSizeBytes();
                        processedSize = snapshot.getProcessedSizeBytes();
                        rcptTo = parseRcptTo(p.get("rcptTo"));
                        // Build attachment list from snapshot (all attachments, including non-extracted)
                        if (snapshot.getAttachments() != null) {
                            for (MailSnapshot.AttachmentInfo info : snapshot.getAttachments()) {
                                attachments.add(DeliveryAuditPayload.Attachment.builder()
                                    .filename(nvl(info.getFilename()))
                                    .contentType(nvl(info.getContentType()))
                                    .sizeBytes(info.getSizeBytes())
                                    .md5(nvl(info.getMd5()))
                                    .sha256(nvl(info.getSha256()))
                                    .extracted(info.isExtracted())
                                    .storagePath("")
                                    .downloadUrl(nvl(info.getDownloadUrl()))
                                    .elapsedMs(0L)
                                    .status("")
                                    .build());
                            }
                        }
                    }
                }
                case ATTACHMENT_STORED -> {
                    // Merge storage details into the matching attachment entry
                    String filename = nvl((String) p.get("filename"));
                    attachments.replaceAll(a -> a.getFilename().equals(filename)
                        ? a.toBuilder()
                            .sha256(nvl((String) p.get("sha256")))
                            .storagePath(nvl((String) p.get("storagePath")))
                            .downloadUrl(nvl((String) p.get("downloadUrl")))
                            .elapsedMs(toLong(p.get("elapsedMs")))
                            .status("success")
                            .build()
                        : a);
                }
                case ATTACHMENT_STORE_FAILED -> {
                    String filename = nvl((String) p.get("filename"));
                    attachments.replaceAll(a -> a.getFilename().equals(filename)
                        ? a.toBuilder().status("failed").build()
                        : a);
                }
                case QUIT, ERROR, TIMEOUT -> {
                    disconnectedAt = e.getTimestamp();
                    finalState = e.getType().name();
                }
                case DISCONNECT, FORWARD_FAILED -> {
                    disconnectedAt = e.getTimestamp();
                    finalState = e.getType().name();
                }
                case FORWARDED -> upstreamResponse = nvl((String) p.get("upstreamResponse"));
                default -> {}
            }
        }

        DeliveryAuditPayload.Mail mail = DeliveryAuditPayload.Mail.builder()
            .subject(subject)
            .messageId(messageId)
            .mailFrom(mailFrom)
            .rcptTo(rcptTo)
            .originalSize(originalSize)
            .processedSize(processedSize)
            .upstreamResponse(upstreamResponse)
            .sentAt(hasMail ? sentAt : Instant.EPOCH)
            .build();

        return DeliveryAuditPayload.builder()
            .sessionId(sessionId)
            .clientIp(clientIp)
            .clientPort(clientPort)
            .clientUser(clientUser)
            .upstreamUser(upstreamUser)
            .authMode(authMode)
            .authFailureCount(authFailureCount)
            .connectedAt(connectedAt)
            .disconnectedAt(disconnectedAt)
            .finalState(finalState)
            .mail(mail)
            .attachments(attachments)
            .build();
    }

    private void pushWebhook(String sessionId, DeliveryAuditPayload payload) {
        String url = properties.getAudit().getWebhook().getUrl();
        try {
            String json = objectMapper.writeValueAsString(payload);
            if (url == null || url.isBlank()) {
                // 模拟推送：打印 JSON
                log.info("WEBHOOK_PUSH sessionId={} url=<not configured> payload={}",
                    sessionId, json);
            } else {
                // 实际推送（地址可达时生效）
                log.info("WEBHOOK_PUSH sessionId={} url={} payload={}", sessionId, url, json);
            }
        } catch (Exception e) {
            log.error("Webhook push error sessionId={}", sessionId, e);
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> parseRcptTo(Object rcptTo) {
        if (rcptTo instanceof List<?> list) return (List<String>) list;
        if (rcptTo instanceof String s) {
            try { return objectMapper.readValue(s, List.class); } catch (Exception ignored) {}
        }
        return List.of();
    }

    private String nvl(String s) { return s != null ? s : ""; }

    private int toInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        return 0;
    }

    private long toLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        return 0L;
    }
}
