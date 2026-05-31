package com.example.smtpproxy.storage;

import com.example.smtpproxy.config.SmtpProxyProperties;
import com.example.smtpproxy.exception.StorageException;
import com.example.smtpproxy.storage.model.StoredAttachment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/**
 * S3 / MinIO / 阿里云 OSS 附件存储实现。
 *
 * 启用方式：
 *   smtp-proxy.attachment.storage.type: s3
 *
 * 额外配置项（在 SmtpProxyProperties.Attachment.Storage 中扩展）：
 *   smtp-proxy.attachment.storage.s3.bucket: my-attachments
 *   smtp-proxy.attachment.storage.s3.region: cn-hangzhou
 *   smtp-proxy.attachment.storage.s3.endpoint: https://oss-cn-hangzhou.aliyuncs.com  # MinIO/OSS 自定义端点
 *   smtp-proxy.attachment.storage.s3.base-url: https://my-attachments.oss-cn-hangzhou.aliyuncs.com
 *
 * AWS 凭据通过标准 AWS SDK 链加载（环境变量 / ~/.aws/credentials / IAM Role）。
 *
 * 依赖（pom.xml 中添加）：
 *   <dependency>
 *     <groupId>software.amazon.awssdk</groupId>
 *     <artifactId>s3</artifactId>
 *     <version>2.25.0</version>
 *   </dependency>
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "smtp-proxy.attachment.storage.type", havingValue = "s3")
@RequiredArgsConstructor
public class S3AttachmentStorage implements AttachmentStorageService {

    private final S3Client s3Client;
    private final SmtpProxyProperties properties;

    @Override
    public StoredAttachment store(String sessionId, String filename, String contentType, byte[] content) {
        long startMs = System.currentTimeMillis();
        try {
            String sha256 = sha256Hex(content);
            String dateDir = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
            String safeFilename = sanitizeFilename(filename) + "_" + sha256.substring(0, 8) + getExtension(filename);
            String objectKey = dateDir + "/" + sessionId + "/" + safeFilename;

            SmtpProxyProperties.Attachment.Storage.S3 s3Config =
                properties.getAttachment().getStorage().getS3();

            PutObjectRequest request = PutObjectRequest.builder()
                .bucket(s3Config.getBucket())
                .key(objectKey)
                .contentType(contentType.split(";")[0].trim())
                .contentLength((long) content.length)
                .build();

            s3Client.putObject(request, RequestBody.fromBytes(content));

            String downloadUrl = s3Config.getBaseUrl() + "/" + objectKey;
            long elapsedMs = System.currentTimeMillis() - startMs;

            log.info("Stored attachment to S3 sessionId={} key={} size={} elapsed={}ms",
                sessionId, objectKey, content.length, elapsedMs);

            return new StoredAttachment(filename, contentType, content.length,
                sha256, objectKey, downloadUrl);

        } catch (Exception e) {
            throw new StorageException("Failed to store attachment to S3: " + filename, e);
        }
    }

    @Override
    public void delete(StoredAttachment attachment) {
        try {
            SmtpProxyProperties.Attachment.Storage.S3 s3Config =
                properties.getAttachment().getStorage().getS3();

            s3Client.deleteObject(DeleteObjectRequest.builder()
                .bucket(s3Config.getBucket())
                .key(attachment.getStoragePath())
                .build());

            log.info("Deleted attachment from S3 key={}", attachment.getStoragePath());
        } catch (Exception e) {
            log.warn("Failed to delete attachment from S3 key={}", attachment.getStoragePath(), e);
        }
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
        String base = filename.contains(".") ? filename.substring(0, filename.lastIndexOf('.')) : filename;
        return base.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    }

    private String getExtension(String filename) {
        if (filename == null || !filename.contains(".")) return "";
        return "." + filename.substring(filename.lastIndexOf('.') + 1);
    }
}
