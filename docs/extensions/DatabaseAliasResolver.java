package com.example.smtpproxy.alias;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 数据库别名解析器，带本地缓存。
 *
 * 启用方式：
 *   smtp-proxy.alias.mode: database
 *
 * 依赖表结构（示例）：
 *   CREATE TABLE smtp_aliases (
 *       username     VARCHAR(255) PRIMARY KEY,
 *       display_name VARCHAR(255) NOT NULL
 *   );
 *
 * 缓存策略：启动时全量加载，每 5 分钟刷新一次，避免每封邮件都查库。
 * 如需实时生效，将 CACHE_TTL_MINUTES 改为 0 并删除缓存逻辑。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "smtp-proxy.alias.mode", havingValue = "database")
@RequiredArgsConstructor
public class DatabaseAliasResolver implements AliasResolver {

    private static final int CACHE_TTL_MINUTES = 5;

    private final JdbcTemplate jdbcTemplate;

    // username -> displayName 的本地缓存
    private final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "alias-cache-refresh");
        t.setDaemon(true);
        return t;
    });

    // Spring 调用 @PostConstruct 时初始化缓存并启动定时刷新
    @jakarta.annotation.PostConstruct
    void init() {
        refreshCache();
        scheduler.scheduleAtFixedRate(this::refreshCache, CACHE_TTL_MINUTES, CACHE_TTL_MINUTES, TimeUnit.MINUTES);
    }

    @Override
    public Optional<String> resolveDisplayName(String username) {
        if (username == null) return Optional.empty();
        return Optional.ofNullable(cache.get(username));
    }

    private void refreshCache() {
        try {
            var rows = jdbcTemplate.queryForList("SELECT username, display_name FROM smtp_aliases");
            ConcurrentHashMap<String, String> fresh = new ConcurrentHashMap<>();
            rows.forEach(row -> fresh.put(
                (String) row.get("username"),
                (String) row.get("display_name")
            ));
            cache.clear();
            cache.putAll(fresh);
            log.debug("Alias cache refreshed: {} entries", cache.size());
        } catch (Exception e) {
            log.error("Failed to refresh alias cache, keeping stale data", e);
        }
    }
}
