package com.example.smtpproxy.exception;

public class StorageException extends SmtpProxyException {
    public StorageException(String message, Throwable cause) {
        super(452, message, cause);
    }
}
