package com.example.smtpproxy.audit.model;

import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;

@Data
@Entity
@Table(name = "session_audit")
public class SessionAuditRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, length = 36)
    private String sessionId;

    @Column(name = "client_ip", nullable = false, length = 45)
    private String clientIp;

    @Column(name = "client_port", nullable = false)
    private int clientPort;

    @Column(name = "client_user", length = 255)
    private String clientUser;

    @Column(name = "upstream_user", length = 255)
    private String upstreamUser;

    @Column(name = "auth_mode", length = 20)
    private String authMode;

    @Column(name = "connected_at", nullable = false)
    private Instant connectedAt;

    @Column(name = "disconnected_at")
    private Instant disconnectedAt;

    @Column(name = "final_state", length = 20)
    private String finalState;

    @Column(name = "auth_failure_count")
    private int authFailureCount = 0;

    @Column(name = "created_at")
    private Instant createdAt = Instant.now();
}
