package com.example.smtpproxy.exception;

public class AuthenticationException extends SmtpProxyException {
    public AuthenticationException(String message) {
        super(535, message);
    }
}
