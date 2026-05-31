package com.example.smtpproxy.repository;

import com.example.smtpproxy.audit.model.MailAuditRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MailAuditRepository extends JpaRepository<MailAuditRecord, Long> {
    List<MailAuditRecord> findBySessionId(String sessionId);
}
