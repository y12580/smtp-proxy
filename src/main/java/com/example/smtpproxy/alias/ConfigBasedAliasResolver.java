package com.example.smtpproxy.alias;

import com.example.smtpproxy.config.SmtpProxyProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@ConditionalOnProperty(name = "smtp-proxy.alias.mode", havingValue = "config", matchIfMissing = true)
public class ConfigBasedAliasResolver implements AliasResolver {

    private final SmtpProxyProperties properties;

    public ConfigBasedAliasResolver(SmtpProxyProperties properties) {
        this.properties = properties;
    }

    @Override
    public Optional<String> resolveDisplayName(String username) {
        if (!properties.getAlias().isEnabled() || username == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(properties.getAlias().getMappings().get(username));
    }
}
