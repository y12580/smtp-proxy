package com.example.smtpproxy.netty.handler;

import com.example.smtpproxy.audit.AuditEvent;
import com.example.smtpproxy.audit.AuditEventType;
import com.example.smtpproxy.audit.AuditService;
import com.example.smtpproxy.auth.AuthResult;
import com.example.smtpproxy.auth.CredentialResolver;
import com.example.smtpproxy.config.SmtpProxyProperties;
import com.example.smtpproxy.exception.AuthenticationException;
import com.example.smtpproxy.exception.BadSequenceException;
import com.example.smtpproxy.exception.SmtpProxyException;
import com.example.smtpproxy.exception.StorageException;
import com.example.smtpproxy.mime.MimeProcessingResult;
import com.example.smtpproxy.mime.MimeProcessor;
import com.example.smtpproxy.session.SmtpCommand;
import com.example.smtpproxy.session.SmtpResponse;
import com.example.smtpproxy.session.SmtpSession;
import com.example.smtpproxy.session.SmtpState;
import com.example.smtpproxy.upstream.UpstreamSmtpClient;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleStateEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;

@Slf4j
@Component
@ChannelHandler.Sharable
@RequiredArgsConstructor
public class SmtpSessionHandler extends SimpleChannelInboundHandler<String> {

    static final io.netty.util.AttributeKey<SmtpSession> SESSION_KEY =
        io.netty.util.AttributeKey.valueOf("smtpSession");

    private final SmtpProxyProperties properties;
    private final CredentialResolver credentialResolver;
    private final MimeProcessor mimeProcessor;
    private final UpstreamSmtpClient upstreamClient;
    private final AuditService auditService;
    private final Executor mimeProcessorExecutor;

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        InetSocketAddress remoteAddr = (InetSocketAddress) ctx.channel().remoteAddress();
        String sessionId = UUID.randomUUID().toString();
        SmtpSession session = new SmtpSession(sessionId, remoteAddr.getHostString(), remoteAddr.getPort());
        ctx.channel().attr(SESSION_KEY).set(session);

        auditService.publish(AuditEvent.of(session, AuditEventType.CONNECT)
            .with("clientIp", remoteAddr.getHostString())
            .with("clientPort", remoteAddr.getPort()));

        log.info("Client connected sessionId={} from={}:{}", sessionId,
            remoteAddr.getHostString(), remoteAddr.getPort());

        send(ctx, SmtpResponse.of(220, properties.getServer().getBanner()));
        session.setState(SmtpState.INIT);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, String line) {
        SmtpSession session = ctx.channel().attr(SESSION_KEY).get();
        if (session == null) return;

        try {
            if (session.getState() == SmtpState.AUTHENTICATING) {
                handleAuthStep(ctx, session, line);
                return;
            }

            SmtpCommand cmd = SmtpCommand.parse(line);
            log.debug("sessionId={} state={} cmd={}", session.getSessionId(), session.getState(), cmd.getVerb());

            switch (cmd.getVerb()) {
                case "EHLO", "HELO" -> handleEhlo(ctx, session, cmd);
                case "AUTH"         -> handleAuth(ctx, session, cmd);
                case "MAIL"         -> handleMailFrom(ctx, session, cmd);
                case "RCPT"         -> handleRcptTo(ctx, session, cmd);
                case "DATA"         -> handleData(ctx, session);
                case "RSET"         -> handleRset(ctx, session);
                case "QUIT"         -> handleQuit(ctx, session);
                case "NOOP"         -> send(ctx, SmtpResponse.of(250, "OK"));
                default             -> send(ctx, SmtpResponse.of(500, "Command not recognized"));
            }
        } catch (SmtpProxyException e) {
            log.warn("SMTP error sessionId={} code={} msg={}", session.getSessionId(), e.getSmtpCode(), e.getMessage());
            send(ctx, SmtpResponse.of(e.getSmtpCode(), e.getMessage()));
            auditService.publish(AuditEvent.of(session, AuditEventType.ERROR)
                .with("error", e.getMessage()).with("code", e.getSmtpCode()));
        } catch (Exception e) {
            log.error("Unexpected error sessionId={}", session.getSessionId(), e);
            send(ctx, SmtpResponse.of(421, "Internal server error"));
            auditService.publish(AuditEvent.of(session, AuditEventType.ERROR).with("error", e.getMessage()));
            auditService.flush(session.getSessionId());
            ctx.close();
        }
    }

    private void handleEhlo(ChannelHandlerContext ctx, SmtpSession session, SmtpCommand cmd) {
        session.setState(SmtpState.GREETED);
        auditService.publish(AuditEvent.of(session, AuditEventType.EHLO).with("domain", cmd.getArgument()));
        send(ctx, SmtpResponse.multiLine(250, List.of(
            "smtp-proxy Hello " + cmd.getArgument(),
            "SIZE " + (properties.getServer().getMaxMessageSizeMb() * 1024 * 1024),
            "AUTH LOGIN PLAIN",
            "OK"
        )));
    }

    private void handleAuth(ChannelHandlerContext ctx, SmtpSession session, SmtpCommand cmd) {
        requireState(session, SmtpState.GREETED);
        String[] parts = cmd.getArgument().split(" ", 2);
        String mechanism = parts[0].toUpperCase();

        if ("PLAIN".equals(mechanism) && parts.length == 2) {
            processPlainAuth(ctx, session, parts[1]);
            return;
        }
        if ("LOGIN".equals(mechanism)) {
            session.setState(SmtpState.AUTHENTICATING);
            session.setAuthMode("LOGIN");
            // Store step in session using a simple counter approach via clientUsername as step marker
            session.setClientUsername(null);
            send(ctx, SmtpResponse.of(334, b64("Username:")));
            return;
        }
        send(ctx, SmtpResponse.of(504, "Authentication mechanism not supported"));
    }

    private void handleAuthStep(ChannelHandlerContext ctx, SmtpSession session, String line) {
        if (session.getClientUsername() == null) {
            session.setClientUsername(decodeB64(line));
            send(ctx, SmtpResponse.of(334, b64("Password:")));
        } else {
            session.setClientPassword(decodeB64(line));
            completeAuth(ctx, session);
        }
    }

    private void processPlainAuth(ChannelHandlerContext ctx, SmtpSession session, String encoded) {
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded);
            String plain = new String(decoded, StandardCharsets.UTF_8);
            String[] parts = plain.split("\0");
            if (parts.length < 3) throw new AuthenticationException("Invalid PLAIN auth format");
            session.setClientUsername(parts[1]);
            session.setClientPassword(parts[2]);
            session.setAuthMode("PLAIN");
            completeAuth(ctx, session);
        } catch (AuthenticationException e) {
            throw e;
        } catch (Exception e) {
            throw new AuthenticationException("Invalid PLAIN auth encoding");
        }
    }

    private void completeAuth(ChannelHandlerContext ctx, SmtpSession session) {
        try {
            AuthResult result = credentialResolver.resolve(
                session.getSessionId(), session.getClientUsername(), session.getClientPassword());
            session.setUpstreamUsername(result.getUpstreamUsername());
            session.setUpstreamPassword(result.getUpstreamPassword());
            session.setAuthMode(result.getMode());
            session.setState(SmtpState.AUTHENTICATED);

            auditService.publish(AuditEvent.of(session, AuditEventType.AUTH_SUCCESS)
                .with("clientUser", session.getClientUsername())
                .with("upstreamUser", result.getUpstreamUsername())
                .with("authMode", result.getMode()));

            log.info("Auth success sessionId={} user={}", session.getSessionId(), result.getUpstreamUsername());
            send(ctx, SmtpResponse.of(235, "Authentication successful"));
        } catch (AuthenticationException e) {
            session.setState(SmtpState.GREETED);
            auditService.publish(AuditEvent.of(session, AuditEventType.AUTH_FAILURE)
                .with("clientUser", session.getClientUsername()));
            send(ctx, SmtpResponse.of(535, "Authentication failed"));
        }
    }

    private void handleMailFrom(ChannelHandlerContext ctx, SmtpSession session, SmtpCommand cmd) {
        requireState(session, SmtpState.AUTHENTICATED);
        String from = cmd.getArgument().replaceFirst("(?i)FROM:", "").trim();
        session.setMailFrom(from);
        session.setState(SmtpState.MAIL);
        auditService.publish(AuditEvent.of(session, AuditEventType.MAIL_FROM).with("from", from));
        send(ctx, SmtpResponse.of(250, "OK"));
    }

    private void handleRcptTo(ChannelHandlerContext ctx, SmtpSession session, SmtpCommand cmd) {
        if (session.getState() != SmtpState.MAIL && session.getState() != SmtpState.RCPT) {
            throw new BadSequenceException("RCPT TO requires MAIL FROM first");
        }
        String to = cmd.getArgument().replaceFirst("(?i)TO:", "").trim();
        session.getRcptTo().add(to);
        session.setState(SmtpState.RCPT);
        auditService.publish(AuditEvent.of(session, AuditEventType.RCPT_TO).with("to", to));
        send(ctx, SmtpResponse.of(250, "OK"));
    }

    private void handleData(ChannelHandlerContext ctx, SmtpSession session) {
        requireState(session, SmtpState.RCPT);
        session.setState(SmtpState.DATA_RECEIVING);
        auditService.publish(AuditEvent.of(session, AuditEventType.DATA_START));

        // Switch pipeline to raw-byte accumulator: remove line-based decoders,
        // insert SmtpDataAccumulatorHandler which detects \r\n.\r\n directly.
        ctx.pipeline().remove("stringDecoder");
        ctx.pipeline().remove("frameDecoder");

        int maxBytes = properties.getServer().getMaxMessageSizeMb() * 1024 * 1024;
        ctx.pipeline().addBefore("smtpHandler", "dataAccumulator",
            new SmtpDataAccumulatorHandler(session, maxBytes,
                (handlerCtx, rawData) -> {
                    session.setState(SmtpState.DATA_PROCESSING);
                    mimeProcessorExecutor.execute(() -> processAndRelay(handlerCtx, session, rawData));
                },
                (handlerCtx, errorMsg) -> {
                    auditService.publish(AuditEvent.of(session, AuditEventType.ERROR)
                        .with("error", errorMsg)
                        .with("code", 552));
                    session.setState(SmtpState.AUTHENTICATED);
                    send(handlerCtx, SmtpResponse.of(552, errorMsg));
                }
            ));

        send(ctx, SmtpResponse.of(354, "Start mail input; end with <CRLF>.<CRLF>"));
    }

    private void processAndRelay(ChannelHandlerContext ctx, SmtpSession session, byte[] rawData) {
        try {
            MimeProcessingResult result = mimeProcessor.process(rawData, session);
            String upstreamResponse = upstreamClient.relay(session, result.getProcessedData());
            session.setUpstreamResponse(upstreamResponse);

            // Snapshot rcptTo before session.reset() clears it.
            // auditService.publish() is async — by the time auditExecutor picks it up,
            // session.getRcptTo() would already be an empty list.
            List<String> rcptToSnapshot = List.copyOf(session.getRcptTo());

            auditService.publish(AuditEvent.of(session, AuditEventType.DATA_COMPLETE)
                .with("mailFrom", session.getMailFrom())
                .with("rcptTo", rcptToSnapshot)
                .with("upstreamResponse", upstreamResponse)
                .with("snapshot", result.getSnapshot()));

            auditService.publish(AuditEvent.of(session, AuditEventType.FORWARDED)
                .with("upstreamResponse", upstreamResponse)
                .with("mailFrom", session.getMailFrom())
                .with("rcptTo", rcptToSnapshot));

            session.reset();
            writeRaw(ctx, SmtpResponse.of(250, "Message accepted for delivery"));
        } catch (StorageException e) {
            log.error("Attachment storage failed sessionId={}", session.getSessionId(), e);
            auditService.publish(AuditEvent.of(session, AuditEventType.FORWARD_FAILED)
                .with("error", e.getMessage())
                .with("code", e.getSmtpCode())
                .with("reason", "attachment_storage_failed"));
            session.setState(SmtpState.AUTHENTICATED);
            writeRaw(ctx, SmtpResponse.of(e.getSmtpCode(), e.getMessage()));
        } catch (SmtpProxyException e) {
            log.error("Relay failed sessionId={} code={}", session.getSessionId(), e.getSmtpCode(), e);
            auditService.publish(AuditEvent.of(session, AuditEventType.FORWARD_FAILED)
                .with("error", e.getMessage())
                .with("code", e.getSmtpCode())
                .with("reason", "upstream_failed"));
            session.setState(SmtpState.AUTHENTICATED);
            writeRaw(ctx, SmtpResponse.of(e.getSmtpCode(), e.getMessage()));
        } catch (Exception e) {
            log.error("Unexpected relay error sessionId={}", session.getSessionId(), e);
            auditService.publish(AuditEvent.of(session, AuditEventType.ERROR)
                .with("error", e.getMessage()));
            auditService.flush(session.getSessionId());
            session.setState(SmtpState.ERROR);
            writeRaw(ctx, SmtpResponse.of(421, "Temporary failure, please retry"));
            ctx.channel().close();
        }
    }

    private void handleRset(ChannelHandlerContext ctx, SmtpSession session) {
        SmtpState current = session.getState();
        if (current == SmtpState.AUTHENTICATED
                || current == SmtpState.MAIL
                || current == SmtpState.RCPT) {
            session.reset(); // reset() sets state back to AUTHENTICATED
        } else {
            // GREETED or other pre-auth states: just stay where we are
            session.setState(current);
        }
        send(ctx, SmtpResponse.of(250, "OK"));
    }

    private void handleQuit(ChannelHandlerContext ctx, SmtpSession session) {
        session.setState(SmtpState.DONE);
        auditService.publish(AuditEvent.of(session, AuditEventType.QUIT));
        auditService.flush(session.getSessionId());
        send(ctx, SmtpResponse.of(221, "Bye"));
        ctx.close();
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
        if (evt instanceof IdleStateEvent) {
            SmtpSession session = ctx.channel().attr(SESSION_KEY).get();
            if (session != null) {
                log.warn("Session idle timeout sessionId={}", session.getSessionId());
                auditService.publish(AuditEvent.of(session, AuditEventType.TIMEOUT));
                auditService.flush(session.getSessionId());
                send(ctx, SmtpResponse.of(421, "Idle timeout, closing connection"));
            }
            ctx.close();
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        SmtpSession session = ctx.channel().attr(SESSION_KEY).get();
        String sessionId = session != null ? session.getSessionId() : "unknown";
        log.error("Channel exception sessionId={}", sessionId, cause);
        if (session != null) {
            auditService.publish(AuditEvent.of(session, AuditEventType.ERROR).with("error", cause.getMessage()));
            auditService.flush(session.getSessionId());
        }
        ctx.close();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        SmtpSession session = ctx.channel().attr(SESSION_KEY).get();
        if (session == null) return;
        log.info("Client disconnected sessionId={} state={}", session.getSessionId(), session.getState());
        // Only publish DISCONNECT for unexpected drops — normal exits (QUIT, timeout, error)
        // have already published their own terminal event and called flush().
        SmtpState state = session.getState();
        if (state != SmtpState.DONE && state != SmtpState.ERROR) {
            auditService.publish(AuditEvent.of(session, AuditEventType.DISCONNECT)
                .with("state", state.name()));
            auditService.flush(session.getSessionId());
        }
    }

    private void send(ChannelHandlerContext ctx, SmtpResponse response) {
        ctx.writeAndFlush(response);
    }

    /** Write response bytes directly to the channel, bypassing the encoder pipeline.
     *  Use this when calling from a non-I/O thread (e.g. mime-proc executor). */
    private void writeRaw(ChannelHandlerContext ctx, SmtpResponse response) {
        byte[] bytes = response.encode().getBytes(StandardCharsets.UTF_8);
        io.netty.buffer.ByteBuf buf = ctx.alloc().buffer(bytes.length);
        buf.writeBytes(bytes);
        ctx.channel().writeAndFlush(buf);
    }

    private void requireState(SmtpSession session, SmtpState required) {
        if (session.getState() != required) {
            throw new BadSequenceException("Command out of sequence (expected state: " + required + ")");
        }
    }

    private String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private String decodeB64(String s) {
        try {
            return new String(Base64.getDecoder().decode(s.trim()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return s;
        }
    }
}
