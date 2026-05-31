package com.example.smtpproxy.audit.payload;

import lombok.Builder;
import lombok.Value;

import java.time.Instant;
import java.util.List;

/**
 * 一次完整投递过程的审计快照，在 session 结束时组装并推送。
 * 所有字段均有值，不含 null，保证写入 MongoDB 后文档结构一致。
 *
 * 结构：
 *   session     — 连接层：谁、从哪里、认证方式、会话时长
 *   mail        — 邮件层：发给谁、主题、大小变化、上游响应
 *   attachments — 附件层：所有附件（含未提取的），extracted 字段区分是否已存储
 */
@Value
@Builder
public class DeliveryAuditPayload {

    // ── 会话层 ────────────────────────────────────────────────────────────────

    /** 会话唯一标识，UUID */
    String sessionId;

    /** 客户端 IP */
    String clientIp;

    /** 客户端端口 */
    int clientPort;

    /** 客户端登录用户名，认证失败时为空字符串 */
    String clientUser;

    /** 实际转发使用的上游用户名，rewrite 模式下与 clientUser 不同，认证失败时为空字符串 */
    String upstreamUser;

    /** 认证模式：passthrough / rewrite，认证失败时为空字符串 */
    String authMode;

    /** 认证失败次数，正常投递时为 0 */
    int authFailureCount;

    /** 连接建立时间 */
    Instant connectedAt;

    /** 连接断开时间 */
    Instant disconnectedAt;

    /** 会话终态：QUIT / FORWARDED / FORWARD_FAILED / ERROR / TIMEOUT / DISCONNECT */
    String finalState;

    // ── 邮件层 ────────────────────────────────────────────────────────────────

    /** 邮件信息，认证失败等未完成投递的 session 中各字段为空值 */
    Mail mail;

    // ── 附件层 ────────────────────────────────────────────────────────────────

    /**
     * 所有附件列表（含未提取的），无附件时为空列表。
     * extracted=true  → 已提取到存储，storagePath / downloadUrl / elapsedMs / status 有值
     * extracted=false → 原样随邮件转发，storagePath / downloadUrl / elapsedMs / status 为空值
     */
    List<Attachment> attachments;

    // ── 内嵌类 ────────────────────────────────────────────────────────────────

    @Value
    @Builder
    public static class Mail {

        /** 邮件主题 */
        String subject;

        /** Message-ID 头 */
        String messageId;

        /** 发件人地址 */
        String mailFrom;

        /** 收件人地址列表，无收件人时为空列表 */
        List<String> rcptTo;

        /** 原始邮件字节数（含附件） */
        long originalSize;

        /**
         * 处理后字节数。
         * 有附件被提取时远小于 originalSize；无提取时与 originalSize 相近（仅 From 头改写）。
         */
        long processedSize;

        /** 上游 SMTP 响应，如 "250 2.0.0 Ok: queued as XYZ"，投递失败时为空字符串 */
        String upstreamResponse;

        /**
         * 投递时间。
         * 未完成投递（认证失败、超时等）时为 Instant.EPOCH（1970-01-01T00:00:00Z）。
         */
        Instant sentAt;
    }

    @Value
    @Builder
    public static class Attachment {

        /** 原始文件名 */
        String filename;

        /** MIME 类型 */
        String contentType;

        /** 文件字节数 */
        long sizeBytes;

        /** MD5 校验值（十六进制，32位），未提取时为空字符串 */
        String md5;

        /** SHA-256 校验值（十六进制，64位），未提取时为空字符串 */
        String sha256;

        /**
         * true  = 已提取到存储（超过阈值），storagePath / downloadUrl / elapsedMs / status 有值
         * false = 原样随邮件转发（未超过阈值），以下四个字段为空值
         */
        boolean extracted;

        /** 存储路径（本地绝对路径 或 对象存储 key），未提取时为空字符串 */
        String storagePath;

        /** HTTP 下载地址，未提取时为空字符串 */
        String downloadUrl;

        /** 上传耗时（毫秒），未提取时为 0 */
        long elapsedMs;

        /** 存储结果：success / failed，未提取时为空字符串 */
        String status;
    }
}
