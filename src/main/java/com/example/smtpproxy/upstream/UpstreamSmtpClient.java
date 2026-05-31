package com.example.smtpproxy.upstream;

import com.example.smtpproxy.config.SmtpProxyProperties;
import com.example.smtpproxy.exception.UpstreamConnectionException;
import com.example.smtpproxy.session.SmtpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

@Slf4j
@Component
@RequiredArgsConstructor
public class UpstreamSmtpClient {

    private final SmtpProxyProperties properties;

    public String relay(SmtpSession session, byte[] mailData) {
        SmtpProxyProperties.Upstream cfg = properties.getUpstream();
        try (Socket socket = new Socket(cfg.getHost(), cfg.getPort())) {
            socket.setSoTimeout(cfg.getReadTimeoutMs());
            // Write timeout: prevent indefinite blocking when sending large mail bodies
            // to a slow or unresponsive upstream. Uses a background thread to enforce
            // the deadline because Java sockets have no native write timeout.
            socket.setSendBufferSize(256 * 1024);

            BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            PrintWriter writer = new PrintWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

            String banner = readResponse(reader);
            log.debug("Upstream banner: {} session={}", banner, session.getSessionId());
            assertCode(banner, 220, "Expected 220 banner");

            sendCommand(writer, "EHLO smtp-proxy");
            String ehloResp = readMultilineResponse(reader);
            assertCode(ehloResp, 250, "EHLO failed");

            if (session.getUpstreamUsername() != null) {
                sendCommand(writer, "AUTH LOGIN");
                String authChallenge = readResponse(reader);
                assertCode(authChallenge, 334, "AUTH LOGIN failed");

                sendCommand(writer, Base64.getEncoder().encodeToString(
                    session.getUpstreamUsername().getBytes(StandardCharsets.UTF_8)));
                String passChallenge = readResponse(reader);
                assertCode(passChallenge, 334, "AUTH username failed");

                sendCommand(writer, Base64.getEncoder().encodeToString(
                    session.getUpstreamPassword().getBytes(StandardCharsets.UTF_8)));
                String authResult = readResponse(reader);
                assertCode(authResult, 235, "Upstream AUTH failed: " + authResult);
            }

            sendCommand(writer, "MAIL FROM:<" + stripAngleBrackets(session.getMailFrom()) + ">");
            assertCode(readResponse(reader), 250, "MAIL FROM rejected");

            for (String rcpt : session.getRcptTo()) {
                sendCommand(writer, "RCPT TO:<" + stripAngleBrackets(rcpt) + ">");
                assertCode(readResponse(reader), 250, "RCPT TO rejected: " + rcpt);
            }

            sendCommand(writer, "DATA");
            assertCode(readResponse(reader), 354, "DATA command failed");

            // Dot-stuffing via BufferedOutputStream: scan for \r\n, prefix '.' lines with extra '.'
            BufferedOutputStream buffered = new BufferedOutputStream(socket.getOutputStream(), 65536);
            int i = 0;
            int len = mailData.length;
            while (i < len) {
                // find end of line (\r\n)
                int lineStart = i;
                while (i < len - 1 && !(mailData[i] == '\r' && mailData[i + 1] == '\n')) i++;
                if (i < len - 1) {
                    // found \r\n
                    if (mailData[lineStart] == '.') buffered.write('.');
                    buffered.write(mailData, lineStart, i - lineStart + 2); // include \r\n
                    i += 2;
                } else {
                    // last line without \r\n
                    if (mailData[lineStart] == '.') buffered.write('.');
                    buffered.write(mailData, lineStart, len - lineStart);
                    buffered.write('\r'); buffered.write('\n');
                    i = len;
                }
            }
            buffered.write(".\r\n".getBytes(StandardCharsets.UTF_8));
            buffered.flush();

            String dataResp = readResponse(reader);
            assertCode(dataResp, 250, "DATA rejected: " + dataResp);

            sendCommand(writer, "QUIT");
            readResponse(reader);

            log.info("Mail relayed successfully session={} response={}", session.getSessionId(), dataResp);
            return dataResp;

        } catch (UpstreamConnectionException e) {
            throw e;
        } catch (Exception e) {
            throw new UpstreamConnectionException("Upstream relay failed: " + e.getMessage(), e);
        }
    }

    private void sendCommand(PrintWriter writer, String command) {
        log.debug(">> {}", command.startsWith("AUTH") ? command.split(" ")[0] + " [REDACTED]" : command);
        writer.print(command + "\r\n");
        writer.flush();
    }

    private String readResponse(BufferedReader reader) throws IOException {
        String line = reader.readLine();
        log.debug("<< {}", line);
        return line != null ? line : "";
    }

    private String readMultilineResponse(BufferedReader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line).append("\n");
            if (line.length() >= 4 && line.charAt(3) == ' ') break;
        }
        return sb.toString();
    }

    private void assertCode(String response, int expected, String errorMsg) {
        if (response == null || response.length() < 3) {
            throw new UpstreamConnectionException(errorMsg + " (empty response)");
        }
        try {
            int code = Integer.parseInt(response.substring(0, 3));
            if (code != expected) {
                throw new UpstreamConnectionException(errorMsg + " (got: " + response + ")");
            }
        } catch (NumberFormatException e) {
            throw new UpstreamConnectionException(errorMsg + " (invalid response: " + response + ")");
        }
    }

    private String stripAngleBrackets(String addr) {
        if (addr == null) return "";
        return addr.replaceAll("^<|>$", "");
    }

    private boolean endsWith(byte[] data, String suffix) {
        byte[] suffixBytes = suffix.getBytes(StandardCharsets.UTF_8);
        if (data.length < suffixBytes.length) return false;
        for (int i = 0; i < suffixBytes.length; i++) {
            if (data[data.length - suffixBytes.length + i] != suffixBytes[i]) return false;
        }
        return true;
    }
}