CREATE TABLE session_audit (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    session_id      VARCHAR(36)  NOT NULL,
    client_ip       VARCHAR(45)  NOT NULL,
    client_port     INT          NOT NULL,
    client_user     VARCHAR(255),
    upstream_user   VARCHAR(255),
    auth_mode       VARCHAR(20),
    connected_at    TIMESTAMP    NOT NULL,
    disconnected_at TIMESTAMP,
    final_state     VARCHAR(20),
    created_at      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE mail_audit (
    id                    BIGINT AUTO_INCREMENT PRIMARY KEY,
    session_id            VARCHAR(36)   NOT NULL,
    mail_from             VARCHAR(255)  NOT NULL,
    rcpt_to               VARCHAR(2000) NOT NULL,
    subject               VARCHAR(1000),
    message_id            VARCHAR(255),
    original_size         BIGINT,
    processed_size        BIGINT,
    attachment_count      INT DEFAULT 0,
    attachments_extracted BOOLEAN DEFAULT FALSE,
    mail_content          CLOB,
    upstream_response     VARCHAR(255),
    sent_at               TIMESTAMP,
    created_at            TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE stored_attachment (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    session_id    VARCHAR(36)   NOT NULL,
    mail_audit_id BIGINT,
    filename      VARCHAR(500)  NOT NULL,
    content_type  VARCHAR(255),
    size_bytes    BIGINT,
    sha256        VARCHAR(64),
    storage_path  VARCHAR(1000),
    download_url  VARCHAR(1000),
    created_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_session_audit_session_id ON session_audit(session_id);
CREATE INDEX idx_mail_audit_session_id ON mail_audit(session_id);
CREATE INDEX idx_mail_audit_mail_from ON mail_audit(mail_from);
