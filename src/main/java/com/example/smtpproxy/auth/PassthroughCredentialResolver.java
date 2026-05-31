package com.example.smtpproxy.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "smtp-proxy.auth.mode", havingValue = "passthrough", matchIfMissing = true)
public class PassthroughCredentialResolver implements CredentialResolver {

    @Override
    public AuthResult resolve(String sessionId, String clientUsername, String clientPassword) {
        return new AuthResult(clientUsername, clientPassword, "passthrough");
    }
}
