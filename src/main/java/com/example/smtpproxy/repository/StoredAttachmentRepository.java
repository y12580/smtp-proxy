package com.example.smtpproxy.repository;

import com.example.smtpproxy.audit.model.StoredAttachmentRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface StoredAttachmentRepository extends JpaRepository<StoredAttachmentRecord, Long> {
    List<StoredAttachmentRecord> findBySessionId(String sessionId);
}
