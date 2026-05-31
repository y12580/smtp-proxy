package com.example.smtpproxy.session;

public enum SmtpState {
    INIT,
    GREETED,
    TLS_PENDING,
    AUTHENTICATING,
    AUTHENTICATED,
    MAIL,
    RCPT,
    DATA_RECEIVING,
    DATA_PROCESSING,
    DONE,
    ERROR
}
