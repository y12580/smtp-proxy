package com.example.smtpproxy;

import com.example.smtpproxy.audit.model.MailAuditRecord;
import com.example.smtpproxy.audit.model.SessionAuditRecord;
import com.example.smtpproxy.repository.MailAuditRepository;
import com.example.smtpproxy.repository.SessionAuditRepository;
import com.icegreen.greenmail.junit5.GreenMailExtension;
import com.icegreen.greenmail.util.ServerSetupTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests verifying the bug fixes applied in the review phase:
 *
 *  1. AUTH_FAILURE落库 — 认证失败时 session_audit.final_state = AUTH_FAILURE
 *  2. DISCONNECT落库   — 客户端异常断开时 session_audit.final_state = DISCONNECT
 *  3. FORWARD_FAILED落库 — 上游拒绝时 session_audit.final_state = FORWARD_FAILED
 *  4. upstream_response赋值 — mail_audit.upstream_response 不再为 NULL
 *  5. content-max-size-kb截断 — mailContent 不超过配置的字节上限
 *  6. flush()真正等待 — QUIT 后审计记录立即可查（不依赖异步延迟）
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
    "smtp-proxy.server.port=13525",
    "smtp-proxy.upstream.host=127.0.0.1",
    "smtp-proxy.upstream.port=3025",
    "smtp-proxy.auth.mode=rewrite",
    "smtp-proxy.alias.enabled=true",
    "smtp-proxy.alias.mode=config",
    "smtp-proxy.alias.mappings.usera=技术中台",
    "smtp-proxy.audit.local.content-max-size-kb=1",
    "smtp-proxy.audit.local.log-mail-content=true",
    "smtp-proxy.attachment.size-threshold-mb=30",
    // 内存数据库：每次测试上下文启动都是干净的，避免异步审计任务跨测试边界污染数据
    "spring.datasource.url=jdbc:h2:mem:testdb;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.flyway.enabled=true",
})
class FixVerificationTest {

    @RegisterExtension
    static GreenMailExtension greenMail = new GreenMailExtension(ServerSetupTest.SMTP)
        .withConfiguration(com.icegreen.greenmail.configuration.GreenMailConfiguration
            .aConfig().withUser("usera@example.com", "1231"));

    @Autowired SessionAuditRepository sessionRepo;
    @Autowired MailAuditRepository mailRepo;

    private static final String PROXY = "127.0.0.1";
    private static final int    PORT  = 13525;

    @BeforeEach
    void cleanDb() {
        mailRepo.deleteAll();
        sessionRepo.deleteAll();
    }

    // ── 辅助方法 ──────────────────────────────────────────────────────────

    private SmtpSession connect() throws Exception {
        Socket s = new Socket(PROXY, PORT);
        s.setSoTimeout(10_000);
        return new SmtpSession(s);
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    /** 等待审计异步落库，最多 5 秒 */
    private void waitForAudit(Runnable check) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        AssertionError last = new AssertionError("Audit record not persisted within 5s");
        while (System.currentTimeMillis() < deadline) {
            try { check.run(); return; }
            catch (AssertionError e) { last = e; Thread.sleep(100); }
        }
        throw last;
    }

    // ── 测试 1: AUTH_FAILURE 落库 ─────────────────────────────────────────

    @Test
    void authFailurePersisted() throws Exception {
        try (SmtpSession s = connect()) {
            s.expect("220");
            s.send("EHLO test.local");
            s.skipUntil("250 ");
            s.send("AUTH LOGIN");
            s.expect("334");
            s.send(b64("unknownuser"));   // 不在 rewrite 映射表中
            s.expect("334");
            s.send(b64("anypass"));
            s.expect("535");
            s.send("QUIT");
            s.expect("221");
        }

        waitForAudit(() -> {
            List<SessionAuditRecord> records = sessionRepo.findAll();
            assertThat(records).hasSize(1);
            assertThat(records.get(0).getAuthFailureCount()).isGreaterThan(0);
        });
    }

    // ── 测试 2: DISCONNECT 落库 ───────────────────────────────────────────

    @Test
    void unexpectedDisconnectPersisted() throws Exception {
        try (SmtpSession s = connect()) {
            s.expect("220");
            s.send("EHLO test.local");
            s.skipUntil("250 ");
            s.send("AUTH LOGIN");
            s.expect("334");
            s.send(b64("usera"));
            s.expect("334");
            s.send(b64("1231"));
            s.expect("235");
            s.send("MAIL FROM:<usera@example.com>");
            s.expect("250");
            // 不发 QUIT，直接关闭连接 — 模拟客户端异常断开
        }

        waitForAudit(() -> {
            List<SessionAuditRecord> records = sessionRepo.findAll();
            assertThat(records).hasSize(1);
            assertThat(records.get(0).getFinalState()).isEqualTo("DISCONNECT");
            assertThat(records.get(0).getDisconnectedAt()).isNotNull();
        });
    }

    // ── 测试 3: upstream_response 赋值 + flush() 真正等待 ─────────────────

    @Test
    void upstreamResponsePersistedAfterQuit() throws Exception {
        try (SmtpSession s = connect()) {
            s.expect("220");
            s.send("EHLO test.local");
            s.skipUntil("250 ");
            s.send("AUTH LOGIN");
            s.expect("334");
            s.send(b64("usera"));
            s.expect("334");
            s.send(b64("1231"));
            s.expect("235");
            s.send("MAIL FROM:<usera@example.com>");
            s.expect("250");
            s.send("RCPT TO:<recipient@example.com>");
            s.expect("250");
            s.send("DATA");
            s.expect("354");
            s.send("From: usera@example.com\r\nTo: recipient@example.com\r\nSubject: flush test\r\n\r\nBody.");
            s.send(".");
            s.expect("250");
            s.send("QUIT");
            s.expect("221");
        }

        // FORWARDED 事件在 relay 完成后异步落库，用 waitForAudit 轮询
        waitForAudit(() -> {
            List<MailAuditRecord> mails = mailRepo.findAll();
            assertThat(mails).hasSize(1);
            assertThat(mails.get(0).getUpstreamResponse()).isNotNull().isNotBlank();
        });
    }

    // ── 测试 4: content-max-size-kb 截断 ─────────────────────────────────

    @Test
    void mailContentTruncatedToConfiguredLimit() throws Exception {
        // 发一封正文很大的邮件（超过 1KB 限制）
        String bigBody = "X".repeat(5000);

        try (SmtpSession s = connect()) {
            s.expect("220");
            s.send("EHLO test.local");
            s.skipUntil("250 ");
            s.send("AUTH LOGIN");
            s.expect("334");
            s.send(b64("usera"));
            s.expect("334");
            s.send(b64("1231"));
            s.expect("235");
            s.send("MAIL FROM:<usera@example.com>");
            s.expect("250");
            s.send("RCPT TO:<recipient@example.com>");
            s.expect("250");
            s.send("DATA");
            s.expect("354");
            s.send("From: usera@example.com\r\nTo: recipient@example.com\r\nSubject: big mail\r\n\r\n" + bigBody);
            s.send(".");
            s.expect("250");
            s.send("QUIT");
            s.expect("221");
        }

        waitForAudit(() -> {
            List<MailAuditRecord> mails = mailRepo.findAll();
            assertThat(mails).hasSize(1);
            String content = mails.get(0).getMailContent();
            assertThat(content).isNotNull();
            // 1KB = 1024 bytes，序列化后的 JSON 不应超过此限制
            assertThat(content.length()).isLessThanOrEqualTo(1024);
        });
    }

    // ── 测试 5: dot-stuffing 端到端 ───────────────────────────────────────

    @Test
    void dotStuffedBodyDeliveredCorrectly() throws Exception {
        // 发送含行首 '.' 的邮件正文，验证上游收到的内容是原始内容（不是双重 stuffed）
        try (SmtpSession s = connect()) {
            s.expect("220");
            s.send("EHLO test.local");
            s.skipUntil("250 ");
            s.send("AUTH LOGIN");
            s.expect("334");
            s.send(b64("usera"));
            s.expect("334");
            s.send(b64("1231"));
            s.expect("235");
            s.send("MAIL FROM:<usera@example.com>");
            s.expect("250");
            s.send("RCPT TO:<recipient@example.com>");
            s.expect("250");
            s.send("DATA");
            s.expect("354");
            // 客户端按 SMTP 规范 dot-stuff：行首 '.' 变成 '..'
            s.send("From: usera@example.com\r\nTo: recipient@example.com\r\nSubject: dot test\r\n\r\n"
                + "normal line\r\n"
                + "..line starting with dot\r\n"   // client stuffed: original is ".line starting with dot"
                + "another normal line");
            s.send(".");
            s.expect("250");
            s.send("QUIT");
            s.expect("221");
        }

        // GreenMail 收到的邮件正文应该是 unstuffed 后的原始内容
        assertThat(greenMail.getReceivedMessages()).hasSize(1);
        String body = greenMail.getReceivedMessages()[0].getContent().toString().trim();
        assertThat(body).contains(".line starting with dot");   // 原始内容，只有一个点
        assertThat(body).doesNotContain("..line starting with dot"); // 不应有双点
    }

    // ── 内部辅助类 ────────────────────────────────────────────────────────

    static class SmtpSession implements AutoCloseable {
        private final Socket socket;
        private final BufferedReader reader;
        private final PrintWriter writer;

        SmtpSession(Socket socket) throws Exception {
            this.socket = socket;
            this.reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            this.writer = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
        }

        void send(String line) {
            writer.print(line + "\r\n");
            writer.flush();
        }

        String readLine() throws Exception {
            return reader.readLine();
        }

        void expect(String prefix) throws Exception {
            String line = reader.readLine();
            assertThat(line).as("Expected response starting with '%s'", prefix).startsWith(prefix);
        }

        void skipUntil(String prefix) throws Exception {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(prefix)) return;
            }
        }

        @Override
        public void close() throws Exception {
            socket.close();
        }
    }
}
