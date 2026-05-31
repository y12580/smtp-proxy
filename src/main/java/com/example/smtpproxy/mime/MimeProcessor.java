package com.example.smtpproxy.mime;

import com.example.smtpproxy.alias.AliasResolver;
import com.example.smtpproxy.audit.AuditEvent;
import com.example.smtpproxy.audit.AuditEventType;
import com.example.smtpproxy.audit.AuditService;
import com.example.smtpproxy.audit.MailSnapshot;
import com.example.smtpproxy.config.SmtpProxyProperties;
import com.example.smtpproxy.session.SmtpSession;
import com.example.smtpproxy.storage.AttachmentStorageService;
import com.example.smtpproxy.storage.model.StoredAttachment;
import com.example.smtpproxy.exception.StorageException;
import jakarta.mail.Address;
import jakarta.mail.BodyPart;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Collectors;
import com.example.smtpproxy.storage.model.PendingAttachment;

@Slf4j
@Component
@RequiredArgsConstructor
public class MimeProcessor {

    private final AttachmentStorageService storageService;
    private final AliasResolver aliasResolver;
    private final SmtpProxyProperties properties;
    private final AuditService auditService;

    private static final String TEMPLATE_PATH = "templates/attachment-card.html";
    private static final String ITEM_START = "<!--item-template";
    private static final String ITEM_END   = "item-template-->";

    /** Outer HTML template with {{ATTACHMENT_ITEMS}} placeholder. Loaded once at startup. */
    private String cardTemplate;
    /** Inject-only fragment: <style>...</style><div class="attachment-card">...</div> — no html/head/body wrapper. */
    private String cardFragment;
    /** Per-attachment item fragment with {{FILENAME}}, {{SIZE}}, etc. placeholders. */
    private String itemTemplate;

    @PostConstruct
    void loadTemplates() throws IOException {
        String raw = new ClassPathResource(TEMPLATE_PATH)
            .getContentAsString(StandardCharsets.UTF_8);

        int start = raw.indexOf(ITEM_START);
        int end   = raw.indexOf(ITEM_END);
        if (start < 0 || end < 0 || end <= start) {
            throw new IllegalStateException("attachment-card.html is missing <!--item-template ... item-template--> markers");
        }

        itemTemplate = raw.substring(start + ITEM_START.length(), end).strip();
        // Remove the item-template comment block from the outer template
        cardTemplate = raw.substring(0, start) + raw.substring(end + ITEM_END.length());

        // Extract inject-only fragment: <style>...</style> + body content, no html/head/body wrapper.
        // Used when injecting into an existing HTML body or wrapping plain text.
        int styleStart  = cardTemplate.indexOf("<style>");
        int styleEnd    = cardTemplate.indexOf("</style>") + "</style>".length();
        int bodyStart   = cardTemplate.indexOf("<body>") + "<body>".length();
        int bodyEnd     = cardTemplate.indexOf("</body>");
        String styleBlock   = (styleStart >= 0 && styleEnd > styleStart) ? cardTemplate.substring(styleStart, styleEnd) : "";
        String bodyContent  = (bodyStart >= 0 && bodyEnd > bodyStart)    ? cardTemplate.substring(bodyStart, bodyEnd).strip() : "";
        cardFragment = styleBlock + bodyContent;

        log.info("Loaded attachment card template ({} chars, fragment {} chars, item {} chars)",
            cardTemplate.length(), cardFragment.length(), itemTemplate.length());
    }

    public MimeProcessingResult process(byte[] rawData, SmtpSession session) {
        try {
            Session mailSession = Session.getDefaultInstance(new Properties());
            MimeMessage message = new MimeMessage(mailSession, new ByteArrayInputStream(rawData));

            rewriteFromHeader(message, session);

            long totalSize = rawData.length;
            int thresholdBytes = properties.getAttachment().getSizeThresholdMb() * 1024 * 1024;

            // Collect attachment metadata for audit (all attachments, not just extracted ones)
            List<MailSnapshot.AttachmentInfo> allAttachmentInfos = new ArrayList<>();
            List<StoredAttachment> extracted = new ArrayList<>();
            boolean attachmentsExtracted = false;

            if (totalSize > thresholdBytes) {
                log.info("Message size {} exceeds threshold {}, extracting attachments for session={}",
                    totalSize, thresholdBytes, session.getSessionId());
                extracted = extractAttachments(message, session, allAttachmentInfos);
                attachmentsExtracted = !extracted.isEmpty();
                if (attachmentsExtracted) {
                    // Force Jakarta Mail to re-serialize the modified multipart tree.
                    // Without this, writeTo() emits the cached raw bytes from the original parse.
                    message.saveChanges();
                }
            } else {
                // Below threshold: scan for attachment metadata only, don't extract
                collectAttachmentInfos(message, allAttachmentInfos);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            message.writeTo(out);
            byte[] processedData = out.toByteArray();

            int contentMaxBytes = properties.getAudit().getLocal().getContentMaxSizeKb() * 1024;
            MailSnapshot snapshot = buildSnapshot(message, allAttachmentInfos,
                attachmentsExtracted, rawData.length, processedData.length, contentMaxBytes);

            return new MimeProcessingResult(processedData, snapshot,
                rawData.length, processedData.length, extracted, attachmentsExtracted);

        } catch (StorageException e) {
            throw e; // let SmtpSessionHandler return 452 to the client
        } catch (Exception e) {
            log.error("MIME processing failed for session={}", session.getSessionId(), e);
            auditService.publish(new AuditEvent(session.getSessionId(), AuditEventType.MIME_ERROR)
                .with("error", e.getMessage())
                .with("errorType", e.getClass().getSimpleName()));
            return new MimeProcessingResult(rawData, null,
                rawData.length, rawData.length, List.of(), false);
        }
    }

    private MailSnapshot buildSnapshot(MimeMessage message,
            List<MailSnapshot.AttachmentInfo> attachments,
            boolean attachmentsExtracted, long originalSize, long processedSize,
            int contentMaxBytes) throws MessagingException, IOException {

        MailSnapshot.MailSnapshotBuilder b = MailSnapshot.builder()
            .subject(message.getSubject())
            .messageId(message.getMessageID())
            .attachments(attachments)
            .attachmentsExtracted(attachmentsExtracted)
            .originalSizeBytes(originalSize)
            .processedSizeBytes(processedSize);

        // From
        Address[] from = message.getFrom();
        if (from != null && from.length > 0) b.from(from[0].toString());

        // To / CC / BCC
        b.to(addressList(message.getRecipients(MimeMessage.RecipientType.TO)));
        b.cc(addressList(message.getRecipients(MimeMessage.RecipientType.CC)));
        b.bcc(addressList(message.getRecipients(MimeMessage.RecipientType.BCC)));

        // Body
        BodyContent body = extractBody(message, contentMaxBytes);
        b.bodyType(body.type);
        b.textBody(body.text);
        b.htmlBody(body.html);

        return b.build();
    }

    private List<String> addressList(Address[] addrs) {
        if (addrs == null) return List.of();
        return Arrays.stream(addrs).map(Address::toString).collect(Collectors.toList());
    }

    private void rewriteFromHeader(MimeMessage message, SmtpSession session) throws MessagingException {
        if (session.getClientUsername() == null) return;

        // Use clientUsername as the alias key — it's the identity the user logged in with.
        // upstreamUsername may be a full email address (rewrite mode) and won't match config keys.
        Optional<String> displayName = aliasResolver.resolveDisplayName(session.getClientUsername());
        if (displayName.isEmpty()) return;

        jakarta.mail.Address[] fromAddresses = message.getFrom();
        if (fromAddresses == null || fromAddresses.length == 0) return;

        InternetAddress from = (InternetAddress) fromAddresses[0];
        if (from.getPersonal() != null && !from.getPersonal().isBlank()) return;

        InternetAddress newFrom;
        try {
            newFrom = new InternetAddress(from.getAddress(), displayName.get(), "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            log.warn("Failed to encode display name for session={}", session.getSessionId());
            return;
        }
        message.setFrom(newFrom);
        log.debug("Rewrote From header: {} -> {} for session={}", from, newFrom, session.getSessionId());
    }

    // ── Body extraction ──────────────────────────────────────────────────────

    private record BodyContent(String type, String text, String html) {}

    private BodyContent extractBody(Part part, int maxBytes) throws MessagingException, IOException {
        String ct = part.getContentType().toLowerCase();
        if (ct.startsWith("text/plain")) {
            return new BodyContent("text", truncate((String) part.getContent(), maxBytes), null);
        }
        if (ct.startsWith("text/html")) {
            return new BodyContent("html", null, truncate((String) part.getContent(), maxBytes));
        }
        if (part.getContent() instanceof MimeMultipart mp) {
            // multipart/alternative: same content in different formats — pick the best one,
            // prefer html over plain (richer), but record both for audit completeness.
            if (ct.startsWith("multipart/alternative")) {
                String text = null, html = null;
                for (int i = 0; i < mp.getCount(); i++) {
                    BodyPart bp = mp.getBodyPart(i);
                    String bct = bp.getContentType().toLowerCase();
                    if (bct.startsWith("text/plain") && text == null)
                        text = truncate((String) bp.getContent(), maxBytes);
                    else if (bct.startsWith("text/html") && html == null)
                        html = truncate((String) bp.getContent(), maxBytes);
                }
                // bodyType = "html" when only html exists, "text" when only plain,
                // "alternative" when both (client would normally show only one).
                String type = (html != null && text != null) ? "alternative" : (html != null ? "html" : "text");
                return new BodyContent(type, text, html);
            }
            // multipart/mixed (or related, etc.): find the body part(s) by recursing;
            // stop at the first part that yields a body — attachments are handled separately.
            String text = null, html = null;
            for (int i = 0; i < mp.getCount(); i++) {
                BodyPart bp = mp.getBodyPart(i);
                if (Part.ATTACHMENT.equalsIgnoreCase(bp.getDisposition())) continue;
                BodyContent nested = extractBody(bp, maxBytes);
                if (text == null) text = nested.text();
                if (html == null) html = nested.html();
                if (text != null || html != null) break;
            }
            String type = (html != null && text != null) ? "alternative" : (html != null ? "html" : "text");
            return new BodyContent(type, text, html);
        }
        return new BodyContent("unknown", null, null);
    }

    private String truncate(String s, int maxBytes) {
        if (s == null) return null;
        byte[] bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return s;
        return new String(bytes, 0, maxBytes, java.nio.charset.StandardCharsets.UTF_8) + "\n[TRUNCATED]";
    }

    // ── Attachment extraction (large messages) ────────────────────────────────

    private List<StoredAttachment> extractAttachments(MimeMessage message, SmtpSession session,
            List<MailSnapshot.AttachmentInfo> infos) throws MessagingException, IOException {
        List<StoredAttachment> stored = new ArrayList<>();
        Object content = message.getContent();
        if (!(content instanceof MimeMultipart multipart)) return stored;

        try {
            processMultipart(multipart, session, stored, infos);
        } catch (StorageException e) {
            stored.forEach(sa -> {
                try { storageService.delete(sa); }
                catch (Exception ex) { log.warn("Rollback delete failed for {}", sa.getFilename(), ex); }
            });
            throw e;
        }

        if (!stored.isEmpty()) {
            String fragment = buildCardFragment(stored);
            injectCard(multipart, fragment);
        }
        return stored;
    }

    /**
     * Inject the download card into the multipart body.
     *
     * HTML body found  → append card before </body> in the existing text/html part (single part, always visible).
     * Plain text only  → wrap the text in <pre> + append card, replace the text/plain part with text/html
     *                    (single part, both original text and card visible).
     */
    private void injectCard(MimeMultipart multipart, String card) throws MessagingException, IOException {
        // Find the first text/html or text/plain body part (non-attachment)
        for (int i = 0; i < multipart.getCount(); i++) {
            BodyPart part = multipart.getBodyPart(i);
            if (Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) continue;
            String ct = part.getContentType().toLowerCase();

            if (ct.startsWith("text/html")) {
                String existing = (String) part.getContent();
                String injected = existing.contains("</body>")
                    ? existing.replace("</body>", card + "</body>")
                    : existing + card;
                jakarta.mail.internet.MimeBodyPart replacement = new jakarta.mail.internet.MimeBodyPart();
                replacement.setContent(injected, "text/html; charset=UTF-8");
                replacement.setDisposition(Part.INLINE);
                multipart.removeBodyPart(i);
                multipart.addBodyPart(replacement, i);
                return;
            }

            if (ct.startsWith("text/plain")) {
                String text = (String) part.getContent();
                String html = "<html><body><pre style=\"font-family:inherit;white-space:pre-wrap\">"
                    + escapeHtml(text) + "</pre>" + card + "</body></html>";
                jakarta.mail.internet.MimeBodyPart replacement = new jakarta.mail.internet.MimeBodyPart();
                replacement.setContent(html, "text/html; charset=UTF-8");
                replacement.setDisposition(Part.INLINE);
                multipart.removeBodyPart(i);
                multipart.addBodyPart(replacement, i);
                return;
            }

            if (ct.startsWith("multipart/")) {
                if (part.getContent() instanceof MimeMultipart nested) {
                    injectCard(nested, card);
                    return;
                }
            }
        }
    }

    /**
     * Single-pass traversal: collects attachment parts and removes them from the multipart.
     * Attachments are uploaded in parallel via storeAll() after the traversal completes.
     * Never calls getContent() on non-text parts to avoid decoding large payloads inline.
     */
    private void processMultipart(MimeMultipart multipart, SmtpSession session,
            List<StoredAttachment> stored, List<MailSnapshot.AttachmentInfo> infos)
            throws MessagingException, IOException {

        // ── Phase 1: collect attachment data ─────────────────────────────────
        // Traverse backwards so index-based removal in phase 3 doesn't shift indices.
        record RawAttachment(int index, String filename, String contentType, byte[] bytes) {}
        List<RawAttachment> pending = new ArrayList<>();

        for (int i = multipart.getCount() - 1; i >= 0; i--) {
            BodyPart part = multipart.getBodyPart(i);
            String disposition = part.getDisposition();
            String ct = part.getContentType().toLowerCase();

            if (Part.ATTACHMENT.equalsIgnoreCase(disposition)) {
                String filename = part.getFileName();
                if (filename == null) filename = "attachment_" + i;
                pending.add(new RawAttachment(i, filename, part.getContentType(),
                    part.getInputStream().readAllBytes()));

            } else if (ct.startsWith("multipart/")) {
                if (part.getContent() instanceof MimeMultipart nested) {
                    processMultipart(nested, session, stored, infos);
                }
            }
        }

        if (pending.isEmpty()) return;

        // ── Phase 2: upload all attachments in parallel ───────────────────────
        // storeAll() runs uploads concurrently and rolls back everything on any failure.
        List<PendingAttachment> batch = pending.stream()
            .map(r -> new PendingAttachment(r.filename(), r.contentType(), r.bytes()))
            .toList();

        List<StoredAttachment> results = storageService.storeAll(session.getSessionId(), batch);

        // ── Phase 3: remove attachment parts and build audit infos ────────────
        // results are in the same order as batch / pending.
        for (int j = 0; j < pending.size(); j++) {
            RawAttachment raw = pending.get(j);
            StoredAttachment sa = results.get(j);

            multipart.removeBodyPart(raw.index());
            stored.add(0, sa);
            infos.add(0, MailSnapshot.AttachmentInfo.builder()
                .filename(raw.filename())
                .contentType(raw.contentType())
                .sizeBytes(raw.bytes().length)
                .md5(md5Hex(raw.bytes()))
                .sha256(sa.getSha256())
                .downloadUrl(sa.getDownloadUrl())
                .extracted(true)
                .build());

            log.info("Extracted attachment={} size={} url={} session={}",
                raw.filename(), raw.bytes().length, sa.getDownloadUrl(), session.getSessionId());
        }
    }

    private String buildHtmlCard(List<StoredAttachment> attachments) {
        StringBuilder items = new StringBuilder();
        for (StoredAttachment att : attachments) {
            String item = itemTemplate
                .replace("{{FILENAME}}", escapeHtml(att.getFilename()))
                .replace("{{SIZE}}", formatSize(att.getSizeBytes()))
                .replace("{{CONTENT_TYPE}}", escapeHtml(att.getContentType().split(";")[0].trim()))
                .replace("{{DOWNLOAD_URL}}", escapeHtml(att.getDownloadUrl()))
                .replace("{{ICON}}", fileIcon(att.getFilename()));
            items.append(item).append("\n");
        }
        return cardTemplate.replace("{{ATTACHMENT_ITEMS}}", items.toString());
    }

    /** Returns only the injectable fragment (style + div), no html/head/body wrapper. */
    private String buildCardFragment(List<StoredAttachment> attachments) {
        StringBuilder items = new StringBuilder();
        for (StoredAttachment att : attachments) {
            String item = itemTemplate
                .replace("{{FILENAME}}", escapeHtml(att.getFilename()))
                .replace("{{SIZE}}", formatSize(att.getSizeBytes()))
                .replace("{{CONTENT_TYPE}}", escapeHtml(att.getContentType().split(";")[0].trim()))
                .replace("{{DOWNLOAD_URL}}", escapeHtml(att.getDownloadUrl()))
                .replace("{{ICON}}", fileIcon(att.getFilename()));
            items.append(item).append("\n");
        }
        return cardFragment.replace("{{ATTACHMENT_ITEMS}}", items.toString());
    }

    private String fileIcon(String filename) {
        if (filename == null) return "📄";
        String lower = filename.toLowerCase();
        if (lower.endsWith(".pdf"))                          return "📕";
        if (lower.endsWith(".doc") || lower.endsWith(".docx")) return "📝";
        if (lower.endsWith(".xls") || lower.endsWith(".xlsx")) return "📊";
        if (lower.endsWith(".ppt") || lower.endsWith(".pptx")) return "📋";
        if (lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z")) return "🗜";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".gif")) return "🖼";
        if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".avi")) return "🎬";
        if (lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".flac")) return "🎵";
        return "📄";
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / (1024.0 * 1024));
    }

    private String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    // ── Attachment scan (small messages — metadata only, no extraction) ───────

    private void collectAttachmentInfos(MimeMessage message, List<MailSnapshot.AttachmentInfo> infos)
            throws MessagingException, IOException {
        Object content = message.getContent();
        if (content instanceof MimeMultipart mp) {
            scanMultipart(mp, infos);
        }
    }

    private void scanMultipart(MimeMultipart multipart, List<MailSnapshot.AttachmentInfo> infos)
            throws MessagingException, IOException {
        for (int i = 0; i < multipart.getCount(); i++) {
            BodyPart part = multipart.getBodyPart(i);
            String disposition = part.getDisposition();
            if (Part.ATTACHMENT.equalsIgnoreCase(disposition)) {
                String filename = part.getFileName();
                if (filename == null) filename = "attachment_" + i;
                byte[] bytes = part.getInputStream().readAllBytes();
                infos.add(MailSnapshot.AttachmentInfo.builder()
                    .filename(filename)
                    .contentType(part.getContentType())
                    .sizeBytes(bytes.length)
                    .md5(md5Hex(bytes))
                    .sha256(sha256Hex(bytes))
                    .extracted(false)
                    .build());
            } else if (part.getContent() instanceof MimeMultipart nested) {
                scanMultipart(nested, infos);
            }
        }
    }

    // ── Digest helpers ────────────────────────────────────────────────────────

    private String md5Hex(byte[] data) {
        return digestHex("MD5", data);
    }

    private String sha256Hex(byte[] data) {
        return digestHex("SHA-256", data);
    }

    private String digestHex(String algorithm, byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(data));
        } catch (NoSuchAlgorithmException e) {
            return "unavailable";
        }
    }
}
