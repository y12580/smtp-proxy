package com.example.smtpproxy.exception;

public class UpstreamConnectionException extends SmtpProxyException {
    public UpstreamConnectionException(String message) {
        super(421, message);
    }

    public UpstreamConnectionException(String message, Throwable cause) {
        super(421, message, cause);
    }
}
