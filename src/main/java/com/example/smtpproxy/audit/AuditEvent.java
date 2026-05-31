package com.example.smtpproxy.audit;

import com.example.smtpproxy.session.SmtpSession;
import lombok.Data;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Data
public class AuditEvent {
    private final String sessionId;
    private final AuditEventType type;
    private final Instant timestamp = Instant.now();
    private final Map<String, Object> payload = new HashMap<>();

    public static AuditEvent of(SmtpSession session, AuditEventType type) {
        return new AuditEvent(session.getSessionId(), type);
    }

    public AuditEvent with(String key, Object value) {
        payload.put(key, value);
        return this;
    }
}
