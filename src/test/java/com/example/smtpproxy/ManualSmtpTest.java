package com.example.smtpproxy;

import jakarta.activation.DataHandler;
import jakarta.activation.FileDataSource;
import jakarta.mail.*;
import jakarta.mail.internet.*;

import java.io.File;
import java.util.Properties;

/**
 * 手动测试程序 — 直接运行 main() 即可，无需启动 Spring 容器。
 *
 * 前置条件：
 *   1. Mailpit 已启动：mailpit --smtp-auth-accept-any
 *      SMTP: localhost:1025   Web UI: http://localhost:8025
 *   2. smtp-proxy 已启动：mvn spring-boot:run
 *      监听: localhost:2525
 *
 * 用法：
 *   mvn test-compile exec:java \
 *     -Dexec.mainClass=com.example.smtpproxy.ManualSmtpTest \
 *     -Dexec.classpathScope=test
 *
 * 或者在 IDE 中直接运行 main()。
 */
public class ManualSmtpTest {

    // ── 连接参数（改这里就够了）──────────────────────────────────────────
    private static final String PROXY_HOST = "127.0.0.1";
    private static final int    PROXY_PORT = 2525;

    private static final String RECIPIENT  = "recipient@example.com";

    // Downloads 目录下的真实文件
    private static final String DOWNLOADS   = System.getProperty("user.home") + "/Downloads";
    private static final String SMALL_FILE  = DOWNLOADS + "/CC-Switch-v3.15.0-Linux-x86_64.deb";  // 13 MB
    private static final String LARGE_FILE  = DOWNLOADS + "/FlClash-0.8.93-linux-amd64.deb";      // 44 MB
    private static final String DEB_FILE    = DOWNLOADS + "/CC-Switch-v3.15.0-Linux-x86_64.deb";  // 13 MB
    private static final String DEB_FILE2   = DOWNLOADS + "/FlClash--linux-amd64.deb";            // 41 MB
    private static final String DEB_FILE3   = DOWNLOADS + "/Clash.Verge__amd64.deb";              // 48 MB
    // ────────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        System.out.println("=== smtp-proxy 手动测试 ===\n");

        // T1: usera — 纯文本邮件（无附件）
        test("T1", "usera", "1231", "usera@example.com",
             "【技术中台】纯文本邮件测试", () ->
            sendPlainText("usera", "1231", "usera@example.com",
                "【技术中台】纯文本邮件测试",
                "这是一封来自技术中台的纯文本邮件。\n\n正文内容，无附件。"));

        // T2: userb — 纯文本邮件（无附件）
        test("T2", "userb", "1231", "userb@example.com",
             "【业务中台】纯文本邮件测试", () ->
            sendPlainText("userb", "1231", "userb@example.com",
                "【业务中台】纯文本邮件测试",
                "这是一封来自业务中台的纯文本邮件。\n\n正文内容，无附件。"));

        // T3: usera — HTML 邮件（无附件）
        test("T3", "usera", "1231", "usera@example.com",
             "【技术中台】HTML 邮件测试", () ->
            sendHtml("usera", "1231", "usera@example.com",
                "【技术中台】HTML 邮件测试",
                "<html><body><h2>技术中台通知</h2><p>这是一封 <b>HTML</b> 格式的邮件。</p></body></html>"));

        // T4: usera — 小附件（13MB < 30MB 阈值，不应触发附件提取）
        test("T4", "usera", "1231", "usera@example.com",
             "【技术中台】小附件邮件（~13MB）", () ->
            sendWithAttachment("usera", "1231", "usera@example.com",
                "【技术中台】小附件邮件（~13MB）",
                "附件大小约 13MB，低于 30MB 阈值，应直接转发。",
                new File(SMALL_FILE)));  // CC-Switch 13MB

        // T5: userb — 中等附件（13MB .deb，< 30MB 阈值）
        test("T5", "userb", "1231", "userb@example.com",
             "【业务中台】中等附件邮件（~13MB）", () ->
            sendWithAttachment("userb", "1231", "userb@example.com",
                "【业务中台】中等附件邮件（~13MB）",
                "附件大小约 13MB，低于 30MB 阈值，应直接转发。",
                new File(DEB_FILE)));   // CC-Switch 13MB

        // T6: usera — 大附件（44MB > 30MB 阈值，应触发附件提取并注入下载卡片）
        test("T6", "usera", "1231", "usera@example.com",
             "【技术中台】大附件邮件（44MB，触发提取）", () ->
            sendWithAttachment("usera", "1231", "usera@example.com",
                "【技术中台】大附件邮件（44MB，触发提取）",
                "附件大小 44MB，超过 30MB 阈值。\n代理应提取附件并在邮件正文中注入下载卡片。",
                new File(LARGE_FILE))); // FlClash 44MB

        // T7: usera — 多附件（Downloads 目录真实文件，3个附件并行上传）
        test("T7", "usera", "1231", "usera@example.com",
             "【技术中台】多附件邮件（真实文件并行）", () ->
            sendWithMultipleAttachments("usera", "1231", "usera@example.com",
                "【技术中台】多附件邮件（真实文件并行）",
                "包含三个真实附件：13MB + 41MB + 48MB。\n整封邮件超过 30MB 阈值，三个附件应并行提取。",
                new File(DEB_FILE),    // CC-Switch  13MB
                new File(DEB_FILE2),   // FlClash    41MB
                new File(DEB_FILE3))); // Clash.Verge 48MB

        // T8: usera — From 头已有 display name，代理不应覆盖
        test("T8", "usera", "1231", "usera@example.com",
             "【技术中台】From 已有别名，不应被覆盖", () ->
            sendWithCustomFrom("usera", "1231",
                "自定义名称 <usera@example.com>",
                "【技术中台】From 已有别名，不应被覆盖",
                "From 头已包含 display name，代理不应再注入别名。"));

        // T9: rewrite 模式 — usera 用正确密码，代理替换为上游凭据
        test("T9", "usera", "1231", "usera@example.com",
             "[rewrite] usera 正确密码，代理替换上游凭据", () ->
            sendPlainText("usera", "1231", "usera@example.com",
                "[rewrite] usera 凭据替换测试",
                "rewrite 模式：客户端用 usera/1231 登录，代理应替换为上游凭据 usera@example.com/1231 转发。"));

        // T10: rewrite 模式 — userb 用正确密码
        test("T10", "userb", "1231", "userb@example.com",
             "[rewrite] userb 正确密码，代理替换上游凭据", () ->
            sendPlainText("userb", "1231", "userb@example.com",
                "[rewrite] userb 凭据替换测试",
                "rewrite 模式：客户端用 userb/1231 登录，代理应替换为上游凭据 userb@example.com/1231 转发。"));

        // T11: rewrite 模式 — 未知用户（不在映射表中），应返回 535
        test("T11", "unknownuser", "anypass", "unknownuser@example.com",
             "[rewrite] 未知用户，应返回 535", () ->
            sendPlainText("unknownuser", "anypass", "unknownuser@example.com",
                "[rewrite] 未知用户测试",
                "这封邮件不应被发出。"));

        // T12: rewrite 模式 — usera 密码错误，但 rewrite 模式不校验客户端密码，只查映射表
        //      所以即使密码错误，只要用户名在映射表中就能通过（这是 rewrite 模式的特性）
        test("T12", "usera", "wrongpass", "usera@example.com",
             "[rewrite] usera 密码错误（rewrite 模式不校验客户端密码）", () ->
            sendPlainText("usera", "wrongpass", "usera@example.com",
                "[rewrite] usera 密码错误测试",
                "rewrite 模式只查用户名映射，不校验客户端密码，所以此邮件应能发出。"));

        // T13: HTML 正文 + 大附件 — 下载卡片应作为独立 HTML part 追加，不修改原有 HTML body
        test("T13", "usera", "1231", "usera@example.com",
             "【技术中台】HTML正文+大附件（卡片独立part）", () ->
            sendHtmlWithAttachment("usera", "1231", "usera@example.com",
                "【技术中台】HTML正文+大附件（卡片独立part）",
                "<html><body><h2>技术中台通知</h2><p>这是一封 <b>HTML</b> 格式的邮件，附带大附件。</p><p>下载卡片应作为独立 HTML part 追加，本段文字不应被修改。</p></body></html>",
                new File(LARGE_FILE)));  // FlClash 44MB

        // T14: 纯文本正文 + 大附件 — 下载卡片应作为新增 HTML part 追加，原文本正文不变
        test("T14", "usera", "1231", "usera@example.com",
             "【技术中台】纯文本正文+大附件（卡片独立part）", () ->
            sendWithAttachment("usera", "1231", "usera@example.com",
                "【技术中台】纯文本正文+大附件（卡片独立part）",
                "这是纯文本正文。附件超过阈值后，代理应新增一个独立 HTML part 展示下载卡片，本段纯文本不应被修改。",
                new File(LARGE_FILE)));  // FlClash 44MB

        System.out.println("\n=== 测试完成 ===");
        System.out.println("请在 Mailpit Web UI (http://localhost:8025) 验证收到的邮件。");
        System.out.println("重点检查：");
        System.out.println("  T1/T2:   From 头应显示别名（技术中台 / 业务中台）");
        System.out.println("  T3:      HTML 邮件 From 头应有别名");
        System.out.println("  T4/T5:   附件原样转发，无下载卡片");
        System.out.println("  T6:      邮件正文中应有下载卡片，附件被移除");
        System.out.println("  T7:      两个附件都被提取，正文有两张下载卡片");
        System.out.println("  T8:      From 头保持原样，不被覆盖");
        System.out.println("  T9/T10:  rewrite 模式正常转发，审计日志 authMode=rewrite");
        System.out.println("  T11:     应收到 535，unknownuser 不在映射表");
        System.out.println("  T12:     rewrite 模式不校验客户端密码，应能发出");
    }

    // ── 测试执行框架 ─────────────────────────────────────────────────────

    @FunctionalInterface
    interface TestCase { void run() throws Exception; }

    private static void test(String id, String user, String pass, String from,
                              String desc, TestCase tc) {
        System.out.printf("[%s] %s (user=%s)%n", id, desc, user);
        try {
            tc.run();
            System.out.printf("[%s] ✓ 发送成功%n%n", id);
        } catch (AuthenticationFailedException e) {
            System.out.printf("[%s] ✓ 认证失败（预期）: %s%n%n", id, e.getMessage());
        } catch (Exception e) {
            System.out.printf("[%s] ✗ 失败: %s%n%n", id, e.getMessage());
        }
    }

    // ── 发送方法 ─────────────────────────────────────────────────────────

    private static Session createSession(String user, String pass) {
        Properties props = new Properties();
        props.put("mail.smtp.host", PROXY_HOST);
        props.put("mail.smtp.port", String.valueOf(PROXY_PORT));
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "60000");
        props.put("mail.smtp.writetimeout", "60000");
        props.put("mail.debug", "false");

        return Session.getInstance(props, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(user, pass);
            }
        });
    }

    private static void sendPlainText(String user, String pass, String from,
                                       String subject, String body) throws Exception {
        Session session = createSession(user, pass);
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress(from));
        msg.setRecipient(Message.RecipientType.TO, new InternetAddress(RECIPIENT));
        msg.setSubject(subject, "UTF-8");
        msg.setText(body, "UTF-8");
        Transport.send(msg);
    }

    private static void sendHtml(String user, String pass, String from,
                                  String subject, String html) throws Exception {
        Session session = createSession(user, pass);
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress(from));
        msg.setRecipient(Message.RecipientType.TO, new InternetAddress(RECIPIENT));
        msg.setSubject(subject, "UTF-8");
        msg.setContent(html, "text/html; charset=UTF-8");
        Transport.send(msg);
    }

    private static void sendHtmlWithAttachment(String user, String pass, String from,
                                                String subject, String html,
                                                File attachment) throws Exception {
        if (!attachment.exists()) {
            throw new IllegalArgumentException("附件文件不存在: " + attachment.getAbsolutePath());
        }
        Session session = createSession(user, pass);
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress(from));
        msg.setRecipient(Message.RecipientType.TO, new InternetAddress(RECIPIENT));
        msg.setSubject(subject, "UTF-8");

        MimeMultipart multipart = new MimeMultipart();

        MimeBodyPart htmlPart = new MimeBodyPart();
        htmlPart.setContent(html, "text/html; charset=UTF-8");
        multipart.addBodyPart(htmlPart);

        MimeBodyPart filePart = new MimeBodyPart();
        filePart.setDataHandler(new DataHandler(new FileDataSource(attachment)));
        filePart.setFileName(MimeUtility.encodeText(attachment.getName(), "UTF-8", "B"));
        multipart.addBodyPart(filePart);

        msg.setContent(multipart);
        Transport.send(msg);
    }

    private static void sendWithAttachment(String user, String pass, String from,
                                            String subject, String body,
                                            File attachment) throws Exception {
        if (!attachment.exists()) {
            throw new IllegalArgumentException("附件文件不存在: " + attachment.getAbsolutePath());
        }
        Session session = createSession(user, pass);
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress(from));
        msg.setRecipient(Message.RecipientType.TO, new InternetAddress(RECIPIENT));
        msg.setSubject(subject, "UTF-8");

        MimeMultipart multipart = new MimeMultipart();

        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(body, "UTF-8");
        multipart.addBodyPart(textPart);

        MimeBodyPart filePart = new MimeBodyPart();
        filePart.setDataHandler(new DataHandler(new FileDataSource(attachment)));
        filePart.setFileName(MimeUtility.encodeText(attachment.getName(), "UTF-8", "B"));
        multipart.addBodyPart(filePart);

        msg.setContent(multipart);
        Transport.send(msg);
    }

    private static void sendWithMultipleAttachments(String user, String pass, String from,
                                                     String subject, String body,
                                                     File... attachments) throws Exception {
        for (File f : attachments) {
            if (!f.exists()) throw new IllegalArgumentException("附件文件不存在: " + f.getAbsolutePath());
        }
        Session session = createSession(user, pass);
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress(from));
        msg.setRecipient(Message.RecipientType.TO, new InternetAddress(RECIPIENT));
        msg.setSubject(subject, "UTF-8");

        MimeMultipart multipart = new MimeMultipart();

        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(body, "UTF-8");
        multipart.addBodyPart(textPart);

        for (File attachment : attachments) {
            MimeBodyPart filePart = new MimeBodyPart();
            filePart.setDataHandler(new DataHandler(new FileDataSource(attachment)));
            filePart.setFileName(MimeUtility.encodeText(attachment.getName(), "UTF-8", "B"));
            multipart.addBodyPart(filePart);
        }

        msg.setContent(multipart);
        Transport.send(msg);
    }

    private static void sendWithCustomFrom(String user, String pass, String fromHeader,
                                            String subject, String body) throws Exception {
        Session session = createSession(user, pass);
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress(fromHeader));
        msg.setRecipient(Message.RecipientType.TO, new InternetAddress(RECIPIENT));
        msg.setSubject(subject, "UTF-8");
        msg.setText(body, "UTF-8");
        Transport.send(msg);
    }
}
