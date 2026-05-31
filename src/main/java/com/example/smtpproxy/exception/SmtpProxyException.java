package com.example.smtpproxy.exception;

public class SmtpProxyException extends RuntimeException {
    private final int smtpCode;

    public SmtpProxyException(int smtpCode, String message) {
        super(message);
        this.smtpCode = smtpCode;
    }

    public SmtpProxyException(int smtpCode, String message, Throwable cause) {
        super(message, cause);
        this.smtpCode = smtpCode;
    }

    public int getSmtpCode() {
        return smtpCode;
    }
}
