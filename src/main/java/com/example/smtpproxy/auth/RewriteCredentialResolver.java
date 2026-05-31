package com.example.smtpproxy.auth;

import com.example.smtpproxy.exception.AuthenticationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Rewrite mode: substitutes upstream credentials from a static map.
 * In production, replace the map lookup with a database query.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "smtp-proxy.auth.mode", havingValue = "rewrite")
public class RewriteCredentialResolver implements CredentialResolver {

    // In production, inject a repository and query by clientUsername
    private static final Map<String, String[]> CREDENTIAL_MAP = Map.of(
        "proxyuser", new String[]{"real-upstream-user@example.com", "real-password"},
        "usera",     new String[]{"usera@example.com", "1231"},
        "userb",     new String[]{"userb@example.com", "1231"}
    );

    @Override
    public AuthResult resolve(String sessionId, String clientUsername, String clientPassword) {
        String[] upstream = CREDENTIAL_MAP.get(clientUsername);
        if (upstream == null) {
            log.warn("No upstream credential mapping for clientUser={} sessionId={}", clientUsername, sessionId);
            throw new AuthenticationException("No credential mapping found for user: " + clientUsername);
        }
        return new AuthResult(upstream[0], upstream[1], "rewrite");
    }
}
