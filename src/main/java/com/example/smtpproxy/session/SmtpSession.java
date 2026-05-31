package com.example.smtpproxy.session;

import lombok.Data;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Data
public class SmtpSession {
    private final String sessionId;
    private final String clientIp;
    private final int clientPort;
    private final Instant connectedAt = Instant.now();

    private SmtpState state = SmtpState.INIT;

    // Auth
    private String clientUsername;
    private String clientPassword;
    private String upstreamUsername;
    private String upstreamPassword;
    private String authMode;

    // Mail envelope
    private String mailFrom;
    private String resolvedMailFrom;
    private final List<String> rcptTo = new ArrayList<>();

    // DATA buffer
    private byte[] rawMailData;

    // Alias
    private String displayName;

    // Upstream response
    private String upstreamResponse;

    public void reset() {
        state = SmtpState.AUTHENTICATED;
        mailFrom = null;
        resolvedMailFrom = null;
        rcptTo.clear();
        rawMailData = null;
        displayName = null;
        upstreamResponse = null;
    }
}
