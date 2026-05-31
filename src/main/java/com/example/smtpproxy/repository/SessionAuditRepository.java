package com.example.smtpproxy.repository;

import com.example.smtpproxy.audit.model.SessionAuditRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface SessionAuditRepository extends JpaRepository<SessionAuditRecord, Long> {
    Optional<SessionAuditRecord> findBySessionId(String sessionId);
}
