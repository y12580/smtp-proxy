package com.example.smtpproxy.auth;

import com.example.smtpproxy.exception.AuthenticationException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 数据库凭据解析器。
 *
 * 启用方式：
 *   smtp-proxy.auth.mode: database
 *
 * 依赖表结构（示例）：
 *   CREATE TABLE smtp_credentials (
 *       client_username   VARCHAR(255) PRIMARY KEY,
 *       upstream_username VARCHAR(255) NOT NULL,
 *       upstream_password VARCHAR(255) NOT NULL,
 *       display_name      VARCHAR(255),
 *       enabled           BOOLEAN DEFAULT TRUE
 *   );
 *
 * 密码字段存储 BCrypt 哈希（passthrough 模式）或明文上游密码（rewrite 模式）。
 * 生产环境建议对 upstream_password 字段加密存储。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "smtp-proxy.auth.mode", havingValue = "database")
@RequiredArgsConstructor
public class DatabaseCredentialResolver implements CredentialResolver {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public AuthResult resolve(String sessionId, String clientUsername, String clientPassword) {
        var rows = jdbcTemplate.queryForList(
            "SELECT upstream_username, upstream_password, enabled " +
            "FROM smtp_credentials WHERE client_username = ?",
            clientUsername
        );

        if (rows.isEmpty()) {
            log.warn("No credential record for clientUser={} sessionId={}", clientUsername, sessionId);
            throw new AuthenticationException("Authentication failed");
        }

        var row = rows.get(0);
        if (Boolean.FALSE.equals(row.get("enabled"))) {
            log.warn("Disabled account clientUser={} sessionId={}", clientUsername, sessionId);
            throw new AuthenticationException("Account disabled");
        }

        // upstream_password 列存储的是上游真实密码（rewrite 语义）
        // 如需校验客户端密码，可在表中额外存一列 client_password_hash 并用 BCrypt 验证：
        //   if (!BCrypt.checkpw(clientPassword, (String) row.get("client_password_hash")))
        //       throw new AuthenticationException("Authentication failed");

        String upstreamUsername = (String) row.get("upstream_username");
        String upstreamPassword = (String) row.get("upstream_password");

        log.debug("Resolved credentials clientUser={} -> upstreamUser={} sessionId={}",
            clientUsername, upstreamUsername, sessionId);

        return new AuthResult(upstreamUsername, upstreamPassword, "database");
    }
}
