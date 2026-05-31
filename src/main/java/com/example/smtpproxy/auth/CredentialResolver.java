package com.example.smtpproxy.auth;

public interface CredentialResolver {
    /**
     * Resolve upstream credentials from client-provided credentials.
     * Passthrough mode returns them as-is; rewrite mode substitutes from config/DB.
     */
    AuthResult resolve(String sessionId, String clientUsername, String clientPassword);
}
