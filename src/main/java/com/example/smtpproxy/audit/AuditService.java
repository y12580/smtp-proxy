package com.example.smtpproxy.audit;

import java.util.concurrent.CompletableFuture;

public interface AuditService {
    /**
     * Publish an audit event asynchronously. Must not block the Netty I/O thread.
     */
    void publish(AuditEvent event);

    /**
     * Flush all pending events for a session. Called on QUIT for graceful shutdown.
     */
    CompletableFuture<Void> flush(String sessionId);
}
