package com.example.smtpproxy.audit;

import com.example.smtpproxy.audit.model.MailAuditRecord;
import com.example.smtpproxy.audit.model.SessionAuditRecord;
import com.example.smtpproxy.repository.MailAuditRepository;
import com.example.smtpproxy.repository.SessionAuditRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/audit")
@RequiredArgsConstructor
public class AuditController {

    private final SessionAuditRepository sessionRepo;
    private final MailAuditRepository mailRepo;

    /** GET /audit/sessions?page=0&size=20 */
    @GetMapping("/sessions")
    public Page<SessionAuditRecord> sessions(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return sessionRepo.findAll(
            PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "connectedAt")));
    }

    /** GET /audit/sessions/{sessionId} */
    @GetMapping("/sessions/{sessionId}")
    public Map<String, Object> session(@PathVariable String sessionId) {
        SessionAuditRecord session = sessionRepo.findBySessionId(sessionId).orElse(null);
        List<MailAuditRecord> mails = mailRepo.findBySessionId(sessionId);
        return Map.of(
            "session", session != null ? session : Map.of(),
            "mails", mails
        );
    }

    /** GET /audit/mails?page=0&size=20 */
    @GetMapping("/mails")
    public Page<MailAuditRecord> mails(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return mailRepo.findAll(
            PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "sentAt")));
    }

    /** GET /audit/mails/{id} — includes mail_content */
    @GetMapping("/mails/{id}")
    public MailAuditRecord mail(@PathVariable long id) {
        return mailRepo.findById(id).orElse(null);
    }

    /** GET /audit/stats */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return Map.of(
            "totalSessions", sessionRepo.count(),
            "totalMails", mailRepo.count()
        );
    }
}
