package com.example.smtpproxy.storage;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.model.ObjectMetadata;
import com.example.smtpproxy.config.SmtpProxyProperties;
import com.example.smtpproxy.exception.StorageException;
import com.example.smtpproxy.storage.model.StoredAttachment;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.UUID;

/**
 * 阿里云 OSS 附件存储实现。
 *
 * 启用方式：
 *   smtp-proxy.attachment.storage.type: oss
 *
 * 配置项（SmtpProxyProperties.Attachment.Storage.Oss）：
 *   smtp-proxy.attachment.storage.oss.endpoint:         oss-cn-hangzhou.aliyuncs.com
 *   smtp-proxy.attachment.storage.oss.access-key-id:    your-access-key-id
 *   smtp-proxy.attachment.storage.oss.access-key-secret: your-access-key-secret
 *   smtp-proxy.attachment.storage.oss.bucket:           my-smtp-attachments
 *   smtp-proxy.attachment.storage.oss.base-url:         https://my-smtp-attachments.oss-cn-hangzhou.aliyuncs.com
 *
 * 依赖（pom.xml 中添加）：
 *   <dependency>
 *     <groupId>com.aliyun.oss</groupId>
 *     <artifactId>aliyun-sdk-oss</artifactId>
 *     <version>3.17.4</version>
 *   </dependency>
 *
 * ── 文件名唯一性策略 ──────────────────────────────────────────────────────────
 *
 * OSS 开启版本控制后，同一 object key 被覆盖会叠加版本，GetObject 默认返回最新版本，
 * 导致历史邮件中的下载链接指向错误内容。
 *
 * 解决方案：object key 中嵌入 sessionId 前 8 位 + UUID 前 8 位，保证全局唯一，
 * 彻底避免 key 碰撞，与版本控制是否开启无关。
 *
 * object key 格式：
 *   {yyyy-MM-dd}/{sessionId前8位}_{uuid前8位}_{sanitizedFilename}.{ext}
 *
 * 示例：
 *   2024-01-15/abc12345_f7e3d291_report.pdf
 *
 * ── 真实文件名透传 ────────────────────────────────────────────────────────────
 *
 * 上传时在 ObjectMetadata 中设置：
 *   Content-Disposition: attachment; filename*=UTF-8''<URL编码的原始文件名>
 *
 * 浏览器点击下载链接时，OSS 会将此 header 透传给浏览器，浏览器用原始文件名保存文件，
 * 而不是 object key 中的 sanitized 名称。
 *
 * RFC 5987 编码（filename*=UTF-8''...）支持中文、空格等特殊字符，兼容主流浏览器。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "smtp-proxy.attachment.storage.type", havingValue = "oss")
@RequiredArgsConstructor
public class OssAttachmentStorage implements AttachmentStorageService {

    private final SmtpProxyProperties properties;

    private OSS ossClient;

    @PostConstruct
    void init() {
        SmtpProxyProperties.Attachment.Storage.Oss cfg = ossConfig();
        ossClient = new OSSClientBuilder()
            .build(cfg.getEndpoint(), cfg.getAccessKeyId(), cfg.getAccessKeySecret());
        log.info("OSS client initialized endpoint={} bucket={}", cfg.getEndpoint(), cfg.getBucket());
    }

    @PreDestroy
    void destroy() {
        if (ossClient != null) {
            ossClient.shutdown();
        }
    }

    @Override
    public StoredAttachment store(String sessionId, String filename, String contentType, byte[] content) {
        long startMs = System.currentTimeMillis();
        try {
            SmtpProxyProperties.Attachment.Storage.Oss cfg = ossConfig();

            String sha256    = sha256Hex(content);
            String dateDir   = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
            // sessionId 前 8 位 + UUID 前 8 位，保证 object key 全局唯一
            String uniqueTag = sessionId.replace("-", "").substring(0, 8)
                             + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            String objectKey = dateDir + "/" + uniqueTag + "_" + sanitizeFilename(filename) + getExtension(filename);

            ObjectMetadata meta = new ObjectMetadata();
            meta.setContentType(contentType.split(";")[0].trim());
            meta.setContentLength(content.length);
            // RFC 5987：filename*=UTF-8''<encoded>，浏览器下载时显示原始文件名
            meta.setContentDisposition(
                "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8)
                    .replace("+", "%20")
            );
            // 自定义 header 存原始文件名，方便后续审计或迁移
            meta.addUserMetadata("original-filename", filename);
            meta.addUserMetadata("session-id", sessionId);
            meta.addUserMetadata("sha256", sha256);

            ossClient.putObject(cfg.getBucket(), objectKey, new ByteArrayInputStream(content), meta);

            String downloadUrl = cfg.getBaseUrl() + "/" + objectKey;
            long elapsedMs = System.currentTimeMillis() - startMs;

            log.info("Stored attachment to OSS sessionId={} key={} size={} elapsed={}ms url={}",
                sessionId, objectKey, content.length, elapsedMs, downloadUrl);

            return new StoredAttachment(filename, contentType, content.length,
                sha256, objectKey, downloadUrl);

        } catch (Exception e) {
            throw new StorageException("Failed to store attachment to OSS: " + filename, e);
        }
    }

    @Override
    public void delete(StoredAttachment attachment) {
        try {
            SmtpProxyProperties.Attachment.Storage.Oss cfg = ossConfig();
            ossClient.deleteObject(cfg.getBucket(), attachment.getStoragePath());
            log.info("Deleted attachment from OSS key={}", attachment.getStoragePath());
        } catch (Exception e) {
            log.warn("Failed to delete attachment from OSS key={}", attachment.getStoragePath(), e);
        }
    }

    private SmtpProxyProperties.Attachment.Storage.Oss ossConfig() {
        return properties.getAttachment().getStorage().getOss();
    }

    private String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            return "unknown";
        }
    }

    private String sanitizeFilename(String filename) {
        if (filename == null) return "attachment";
        String base = filename.contains(".")
            ? filename.substring(0, filename.lastIndexOf('.'))
            : filename;
        return base.replaceAll("[^a-zA-Z0-9_\\-\\u4e00-\\u9fa5]", "_");
    }

    private String getExtension(String filename) {
        if (filename == null || !filename.contains(".")) return "";
        return "." + filename.substring(filename.lastIndexOf('.') + 1);
    }
}
