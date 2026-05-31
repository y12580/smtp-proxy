package com.example.smtpproxy.exception;

public class BadSequenceException extends SmtpProxyException {
    public BadSequenceException(String message) {
        super(503, message);
    }
}
