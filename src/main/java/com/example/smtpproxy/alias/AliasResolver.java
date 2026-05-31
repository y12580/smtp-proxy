package com.example.smtpproxy.alias;

import java.util.Optional;

public interface AliasResolver {
    /**
     * Resolve display name for the given authenticated username.
     * Returns empty if no alias is configured.
     */
    Optional<String> resolveDisplayName(String username);
}
