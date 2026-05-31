package com.example.smtpproxy;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test against a running Mailpit instance.
 * Start Mailpit before running: mailpit --smtp-auth-accept-any
 * Mailpit SMTP: localhost:1025  Web UI: http://localhost:8025
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
    "smtp-proxy.server.port=12525",
    "smtp-proxy.upstream.host=127.0.0.1",
    "smtp-proxy.upstream.port=1025",
    "smtp-proxy.auth.mode=passthrough",
    "smtp-proxy.alias.enabled=true",
    "smtp-proxy.alias.mode=config",
    "smtp-proxy.alias.mappings.testuser=Test User"
})
class SmtpProxyIntegrationTest {

    @BeforeAll
    static void checkMailpit() throws Exception {
        try (Socket s = new Socket("127.0.0.1", 1025)) {
            // Mailpit is reachable
        } catch (Exception e) {
            throw new IllegalStateException(
                "Mailpit is not running on localhost:1025. " +
                "Start it with: mailpit --smtp-auth-accept-any", e);
        }
    }

    @Test
    void shouldRelaySimpleEmail() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", 12525)) {
            socket.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            PrintWriter writer = new PrintWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

            assertThat(reader.readLine()).startsWith("220");

            writer.print("EHLO test.local\r\n"); writer.flush();
            String line;
            while (!(line = reader.readLine()).startsWith("250 ")) { /* consume multi-line */ }
            assertThat(line).startsWith("250");

            writer.print("AUTH LOGIN\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("334");

            writer.print(b64("testuser") + "\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("334");

            writer.print(b64("testpass") + "\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("235");

            writer.print("MAIL FROM:<testuser@example.com>\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("250");

            writer.print("RCPT TO:<recipient@example.com>\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("250");

            writer.print("DATA\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("354");

            writer.print("From: testuser@example.com\r\n");
            writer.print("To: recipient@example.com\r\n");
            writer.print("Subject: Integration Test\r\n");
            writer.print("\r\n");
            writer.print("Hello from smtp-proxy integration test\r\n");
            writer.print(".\r\n");
            writer.flush();
            assertThat(reader.readLine()).startsWith("250");

            writer.print("QUIT\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("221");
        }
        // Check Mailpit Web UI at http://localhost:8025 to verify the email arrived
    }

    @Test
    void shouldFillFromAlias() throws Exception {
        // From header has no display name → proxy should inject "Test User"
        try (Socket socket = new Socket("127.0.0.1", 12525)) {
            socket.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            PrintWriter writer = new PrintWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

            reader.readLine(); // 220 banner
            writer.print("EHLO test.local\r\n"); writer.flush();
            String line;
            while (!(line = reader.readLine()).startsWith("250 ")) { /* skip */ }

            writer.print("AUTH LOGIN\r\n"); writer.flush();
            reader.readLine();
            writer.print(b64("testuser") + "\r\n"); writer.flush();
            reader.readLine();
            writer.print(b64("testpass") + "\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("235");

            writer.print("MAIL FROM:<testuser@example.com>\r\n"); writer.flush();
            reader.readLine();
            writer.print("RCPT TO:<recipient@example.com>\r\n"); writer.flush();
            reader.readLine();
            writer.print("DATA\r\n"); writer.flush();
            reader.readLine();

            // No display name in From — proxy should add "Test User"
            writer.print("From: testuser@example.com\r\n");
            writer.print("To: recipient@example.com\r\n");
            writer.print("Subject: Alias Fill Test\r\n");
            writer.print("\r\n");
            writer.print("Testing alias injection\r\n");
            writer.print(".\r\n");
            writer.flush();
            assertThat(reader.readLine()).startsWith("250");

            writer.print("QUIT\r\n"); writer.flush();
            reader.readLine();
        }
        // Verify in Mailpit UI: From should show "Test User <testuser@example.com>"
    }

    @Test
    void shouldRejectBadSequence() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", 12525)) {
            socket.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            PrintWriter writer = new PrintWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

            reader.readLine(); // 220
            writer.print("EHLO test.local\r\n"); writer.flush();
            String line;
            while (!(line = reader.readLine()).startsWith("250 ")) { /* skip */ }

            // MAIL FROM without AUTH → should get 503
            writer.print("MAIL FROM:<test@example.com>\r\n"); writer.flush();
            assertThat(reader.readLine()).startsWith("503");
        }
    }

    private String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
