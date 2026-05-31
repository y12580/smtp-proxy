# SMTP Proxy 扩展开发文档

## 概述

项目有四个扩展点，每个对应一个接口。新增实现只需要三步：

1. 实现接口
2. 加 `@ConditionalOnProperty` 注解
3. 改配置文件切换

不需要修改任何现有代码。示例实现在 `docs/extensions/` 目录下，可以直接复制到对应包里使用。

---

## 扩展点一览

| 扩展点 | 接口 | 配置项 | 内置值 |
|---|---|---|---|
| 认证模式 | `auth/CredentialResolver` | `smtp-proxy.auth.mode` | `passthrough` / `rewrite` |
| 附件存储 | `storage/AttachmentStorageService` | `smtp-proxy.attachment.storage.type` | `local` |
| 别名解析 | `alias/AliasResolver` | `smtp-proxy.alias.mode` | `config` |
| 审计后端 | `audit/AuditService` | `smtp-proxy.audit.backend` | `local` |

---

## 扩展点一：认证模式

### 接口

```java
// auth/CredentialResolver.java
public interface CredentialResolver {
    AuthResult resolve(String sessionId, String clientUsername, String clientPassword);
}
```

`resolve()` 接收客户端登录凭据，返回用于连接上游 SMTP 的凭据。认证失败时抛出 `AuthenticationException`，代理自动返回 535。

`AuthResult` 包含三个字段：

```java
new AuthResult(
    "upstream-user@company.com",  // 上游用户名
    "upstream-password",           // 上游密码
    "my-mode"                      // 认证模式标识，写入审计日志
)
```

### 内置实现

| 模式 | 行为 |
|---|---|
| `passthrough` | 客户端凭据原样转发给上游 |
| `rewrite` | 按 `clientUsername` 查硬编码映射表，替换为上游凭据 |

### 示例：数据库认证

文件位置：`docs/extensions/DatabaseCredentialResolver.java`  
目标包：`com.example.smtpproxy.auth`

```java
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
            throw new AuthenticationException("Account disabled");
        }

        return new AuthResult(
            (String) row.get("upstream_username"),
            (String) row.get("upstream_password"),
            "database"
        );
    }
}
```

依赖表结构：

```sql
CREATE TABLE smtp_credentials (
    client_username   VARCHAR(255) PRIMARY KEY,
    upstream_username VARCHAR(255) NOT NULL,
    upstream_password VARCHAR(255) NOT NULL,  -- 建议加密存储
    enabled           BOOLEAN DEFAULT TRUE
);
```

如需校验客户端密码（而不是直接信任），在表中加一列 `client_password_hash` 存 BCrypt 哈希，在 `resolve()` 里验证：

```java
// 加入 spring-security-crypto 依赖后
if (!BCrypt.checkpw(clientPassword, (String) row.get("client_password_hash"))) {
    throw new AuthenticationException("Authentication failed");
}
```

启用：

```yaml
smtp-proxy:
  auth:
    mode: database
```

### 其他扩展思路

- **LDAP 认证**：用 `LdapTemplate` 查询 AD/OpenLDAP，`havingValue = "ldap"`
- **HTTP 接口认证**：调用内部 SSO 接口换取上游凭据，`havingValue = "sso"`
- **多租户**：按 `clientUsername` 的域名后缀路由到不同上游账号

---

## 扩展点二：附件存储

### 接口

```java
// storage/AttachmentStorageService.java
public interface AttachmentStorageService {

    /**
     * 存储单个附件。失败时抛出 StorageException（code=452）。
     */
    StoredAttachment store(String sessionId, String filename, String contentType, byte[] content);

    /**
     * 并行存储多个附件。全部成功才返回，任一失败则回滚所有已存附件并抛出 StorageException。
     * 返回结果顺序与输入列表一致。
     */
    List<StoredAttachment> storeAll(String sessionId, List<PendingAttachment> attachments);

    /**
     * 删除附件（回滚用）。失败只需 warn 日志，不要抛异常。
     */
    void delete(StoredAttachment attachment);
}
```

`storeAll()` 是多附件场景的入口，内部并行执行，总耗时等于最慢那个附件。失败时代理向客户端返回 452，session 状态回到 AUTHENTICATED，客户端可以重试。

`PendingAttachment` 是传入 `storeAll()` 的数据载体：

```java
new PendingAttachment(
    filename,     // 原始文件名
    contentType,  // MIME 类型
    content       // 原始字节
)
```

`StoredAttachment` 是存储结果：

```java
new StoredAttachment(
    filename,      // 原始文件名
    contentType,   // MIME 类型
    content.length,// 字节数
    sha256,        // SHA-256 校验值（64位十六进制）
    storagePath,   // 存储路径（本地绝对路径 或 对象存储 key）
    downloadUrl    // HTTP 下载地址
)
```

### 内置实现

`local`：写入本地文件系统，路径结构为 `{basePath}/{yyyy-MM-dd}/{sessionId}/{filename}_{sha256前8位}.{ext}`。上传结果（耗时、响应内容）落库到 `stored_attachment` 表。

### 示例：S3 / MinIO / 阿里云 OSS

文件位置：`docs/extensions/S3AttachmentStorage.java`  
目标包：`com.example.smtpproxy.storage`

**第一步：加依赖**

```xml
<!-- pom.xml -->
<dependency>
    <groupId>software.amazon.awssdk</groupId>
    <artifactId>s3</artifactId>
    <version>2.25.0</version>
</dependency>
```

**第二步：注册 S3Client Bean**

新建一个配置类（或加到现有 `@Configuration` 里）：

```java
@Configuration
public class S3Config {

    @Bean
    @ConditionalOnProperty(name = "smtp-proxy.attachment.storage.type", havingValue = "s3")
    public S3Client s3Client(SmtpProxyProperties properties) {
        SmtpProxyProperties.Attachment.Storage.S3 cfg =
            properties.getAttachment().getStorage().getS3();

        S3ClientBuilder builder = S3Client.builder()
            .region(Region.of(cfg.getRegion()));

        // MinIO / OSS / 其他 S3 兼容存储需要自定义 endpoint
        if (!cfg.getEndpoint().isBlank()) {
            builder.endpointOverride(URI.create(cfg.getEndpoint()))
                   .forcePathStyle(true);  // MinIO 需要 path-style
        }

        return builder.build();
    }
}
```

**第三步：复制实现类**

将 `docs/extensions/S3AttachmentStorage.java` 复制到 `src/main/java/com/example/smtpproxy/storage/`。

**第四步：启用**

```yaml
smtp-proxy:
  attachment:
    storage:
      type: s3
      s3:
        bucket: my-smtp-attachments
        region: cn-hangzhou
        # MinIO 或阿里云 OSS 填 endpoint，AWS S3 留空
        endpoint: https://oss-cn-hangzhou.aliyuncs.com
        base-url: https://my-smtp-attachments.oss-cn-hangzhou.aliyuncs.com
```

AWS 凭据通过标准 SDK 链加载，优先级依次为：环境变量 `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` → `~/.aws/credentials` → EC2/ECS IAM Role。

### 示例：阿里云 OSS（原生 SDK）

文件位置：`docs/extensions/OssAttachmentStorage.java`  
目标包：`com.example.smtpproxy.storage`

S3 兼容模式可以复用 `S3AttachmentStorage`，但阿里云官方 SDK 在鉴权、分片上传、自定义域名等场景下更稳定，推荐生产环境使用原生实现。

**第一步：加依赖**

```xml
<!-- pom.xml -->
<dependency>
    <groupId>com.aliyun.oss</groupId>
    <artifactId>aliyun-sdk-oss</artifactId>
    <version>3.17.4</version>
</dependency>
```

**第二步：复制实现类**

将 `docs/extensions/OssAttachmentStorage.java` 复制到 `src/main/java/com/example/smtpproxy/storage/`。

**第三步：启用**

```yaml
smtp-proxy:
  attachment:
    storage:
      type: oss
      oss:
        endpoint: oss-cn-hangzhou.aliyuncs.com
        access-key-id: your-access-key-id
        access-key-secret: your-access-key-secret
        bucket: my-smtp-attachments
        base-url: https://my-smtp-attachments.oss-cn-hangzhou.aliyuncs.com
```

#### 文件名唯一性

OSS 开启版本控制后，同一 object key 被覆盖会叠加版本，`GetObject` 默认返回最新版本，导致历史邮件中的下载链接指向错误内容。

本实现的 object key 格式：

```
{yyyy-MM-dd}/{sessionId前8位}_{UUID前8位}_{sanitizedFilename}.{ext}
```

示例：`2024-01-15/abc12345_f7e3d291_report.pdf`

- `sessionId前8位` — 隔离不同会话
- `UUID前8位` — 同一会话内多次上传同名文件也不会碰撞
- 两者组合保证 key 全局唯一，与版本控制是否开启无关

#### 真实文件名透传

上传时在 `ObjectMetadata` 中设置 `Content-Disposition`：

```java
meta.setContentDisposition(
    "attachment; filename*=UTF-8''" +
    URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20")
);
```

OSS 会将此 header 透传给浏览器，浏览器下载时用原始文件名保存，而不是 object key 中经过 sanitize 的名称。`filename*=UTF-8''...` 是 RFC 5987 编码，支持中文、空格等特殊字符。

同时通过自定义 header 保留原始文件名，方便后续审计或迁移：

```java
meta.addUserMetadata("original-filename", filename);
meta.addUserMetadata("session-id", sessionId);
meta.addUserMetadata("sha256", sha256);
```

### 其他扩展思路

- **MinIO**：与 S3 实现相同，`endpoint` 填 MinIO 地址，`forcePathStyle(true)`
- **Azure Blob Storage**：用 `BlobServiceClient`，`havingValue = "azure"`
- **数据库 BLOB**：小附件场景，直接存 `stored_attachment.content` 列，`havingValue = "db"`

---

## 扩展点三：别名解析

### 接口

```java
// alias/AliasResolver.java
public interface AliasResolver {
    Optional<String> resolveDisplayName(String username);
}
```

传入 `clientUsername`（登录用户名），返回 From 头的显示名称。返回 `Optional.empty()` 表示不注入别名。

注入规则由 `MimeProcessor` 控制：只有 From 头没有 display name 时才注入，有则保留原值。

### 内置实现

`config`：从 `application.yml` 的 `smtp-proxy.alias.mappings` 读取静态映射。

### 示例：数据库别名（带缓存）

文件位置：`docs/extensions/DatabaseAliasResolver.java`  
目标包：`com.example.smtpproxy.alias`

```java
@Slf4j
@Component
@ConditionalOnProperty(name = "smtp-proxy.alias.mode", havingValue = "database")
@RequiredArgsConstructor
public class DatabaseAliasResolver implements AliasResolver {

    private static final int CACHE_TTL_MINUTES = 5;

    private final JdbcTemplate jdbcTemplate;
    private final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();

    @PostConstruct
    void init() {
        refreshCache();
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "alias-cache-refresh");
            t.setDaemon(true);
            return t;
        }).scheduleAtFixedRate(this::refreshCache, CACHE_TTL_MINUTES, CACHE_TTL_MINUTES, TimeUnit.MINUTES);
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
```

依赖表结构：

```sql
CREATE TABLE smtp_aliases (
    username     VARCHAR(255) PRIMARY KEY,
    display_name VARCHAR(255) NOT NULL
);
```

启用：

```yaml
smtp-proxy:
  alias:
    mode: database
```

**缓存说明：** 启动时全量加载，每 5 分钟刷新一次。刷新失败时保留旧数据，不影响正常发信。如需修改后立即生效，将 `CACHE_TTL_MINUTES` 改为 `0` 并删除 `scheduleAtFixedRate` 调用（每封邮件都查库，适合低频场景）。

### 其他扩展思路

- **LDAP 别名**：从 AD 的 `displayName` 属性读取，`havingValue = "ldap"`
- **HTTP 接口**：调用内部员工信息系统，`havingValue = "http"`
- **组合模式**：先查 config，查不到再查数据库，`havingValue = "composite"`

---

## 扩展点四：审计后端

### 接口

```java
// audit/AuditService.java
public interface AuditService {
    void publish(AuditEvent event);
    CompletableFuture<Void> flush(String sessionId);
}
```

`publish()` 由 `auditExecutor`（单线程）异步调用，不会阻塞 Netty I/O 线程。实现里可以做同步 I/O（写库、发 HTTP 等）。

`flush()` 在 QUIT 时调用，等待该 session 所有事件处理完成后返回。实现需要保证 flush 返回后，之前 publish 的事件都已落地。

### AuditEvent 结构

```java
event.getSessionId()          // String，UUID
event.getType()               // AuditEventType 枚举
event.getTimestamp()          // Instant
event.getPayload()            // Map<String, Object>，事件附加数据
```

常用事件类型及 payload：

| 类型 | 触发时机 | payload 字段 |
|---|---|---|
| `CONNECT` | 客户端建立连接 | `clientIp`, `clientPort` |
| `EHLO` | 客户端发送 EHLO/HELO | `domain` |
| `AUTH_ATTEMPT` | 开始认证 | — |
| `AUTH_SUCCESS` | 认证成功 | `clientUser`, `upstreamUser`, `authMode` |
| `AUTH_FAILURE` | 认证失败 | `clientUser` |
| `MAIL_FROM` | 收到 MAIL FROM | `from` |
| `RCPT_TO` | 收到 RCPT TO | `to` |
| `DATA_START` | 收到 DATA 命令 | — |
| `DATA_COMPLETE` | 邮件接收完成并转发 | `mailFrom`, `rcptTo`, `upstreamResponse`, `snapshot`(MailSnapshot) |
| `MIME_ERROR` | MIME 解析失败 | `error`, `errorType` |
| `ATTACHMENT_STORED` | 单个附件存储成功 | `filename`, `contentType`, `sizeBytes`, `sha256`, `storagePath`, `downloadUrl`, `elapsedMs`, `responseBody` |
| `ATTACHMENT_STORE_FAILED` | 附件存储失败（单个或批量回滚） | `filename`, `contentType`, `sizeBytes`, `elapsedMs`, `error`；批量时额外有 `totalCount`, `rolledBack` |
| `ATTACHMENT_EXTRACTED` | 附件提取完成 | — |
| `FORWARDED` | 上游转发成功 | `upstreamResponse`, `mailFrom`, `rcptTo` |
| `FORWARD_FAILED` | 转发失败 | `error`, `code`, `reason`（`upstream_failed` 或 `attachment_storage_failed`） |
| `DISCONNECT` | 客户端异常断开 | `state` |
| `QUIT` | 客户端正常退出 | — |
| `ERROR` | 未预期异常（含消息超限 code=552） | `error`, `code`（可选） |
| `TIMEOUT` | 空闲超时 | — |

### 内置实现

`local`：单线程异步落库到 H2，写入三张表：`session_audit`、`mail_audit`、`stored_attachment`。

相关配置项：

```yaml
smtp-proxy:
  audit:
    enabled: true              # false 可完全关闭审计
    backend: local
    local:
      log-mail-content: true   # 是否将 MailSnapshot 序列化写入 mail_audit.mail_content
      content-max-size-kb: 512 # mail_content 截断阈值，超出部分追加 [TRUNCATED]
```

### 示例：Kafka 审计

文件位置：`docs/extensions/KafkaAuditService.java`  
目标包：`com.example.smtpproxy.audit`

**第一步：加依赖**

```xml
<!-- pom.xml -->
<dependency>
    <groupId>org.springframework.kafka</groupId>
    <artifactId>spring-kafka</artifactId>
</dependency>
```

**第二步：复制实现类**

将 `docs/extensions/KafkaAuditService.java` 复制到 `src/main/java/com/example/smtpproxy/audit/`。

**第三步：启用**

```yaml
smtp-proxy:
  audit:
    backend: kafka
    kafka:
      topic: smtp-audit-events

spring:
  kafka:
    bootstrap-servers: kafka:9092
    producer:
      key-serializer: org.apache.kafka.common.serialization.StringSerializer
      value-serializer: org.apache.kafka.common.serialization.StringSerializer
      acks: 1
```

发送到 Kafka 的消息格式（JSON）：

```json
{
  "sessionId": "abc123-...",
  "type": "DATA_COMPLETE",
  "timestamp": "2024-01-15T10:30:00Z",
  "payload": {
    "mailFrom": "<usera@example.com>",
    "rcptTo": ["<recipient@example.com>"],
    "upstreamResponse": "250 OK"
  }
}
```

消息 key 为 `sessionId`，同一 session 的事件落到同一 partition，消费端按 partition 顺序消费即可还原完整会话链路。

**flush() 实现说明：** Kafka producer 有本地缓冲区，`flush()` 调用 `kafkaTemplate.flush()` 强制将缓冲区内的消息发送出去，确保 QUIT 前的所有事件都已提交给 broker。

### 其他扩展思路

- **Elasticsearch**：用 `RestHighLevelClient` 写入，`havingValue = "elasticsearch"`，适合全文检索审计日志
- **远程数据库**：将 `LocalAuditService` 的数据源改为 MySQL/PostgreSQL，不需要新建实现类，只需改 `spring.datasource` 配置
- **双写**：同时写本地数据库和 Kafka，实现一个 `CompositeAuditService` 包装两个实现

---

## 通用注意事项

### 选择机制

Spring 通过 `@ConditionalOnProperty` 在启动时选择实现。同一接口只能有一个实现被加载，配置项的值决定加载哪个。

如果配置项的值没有匹配到任何实现，Spring 启动时会报 `NoSuchBeanDefinitionException`。内置实现通常加了 `matchIfMissing = true` 作为默认值兜底。

### 线程安全

`publish()` 由单线程 `auditExecutor` 调用，`store()` 由 `mimeProcessorExecutor`（多线程）调用。实现类的字段如果有共享状态（如缓存 Map），需要使用线程安全的数据结构（`ConcurrentHashMap`、`AtomicReference` 等）。

### 异常处理

| 扩展点 | 异常类型 | 代理行为 |
|---|---|---|
| `CredentialResolver` | `AuthenticationException` | 返回 535，session 继续 |
| `AttachmentStorageService.store()` | `StorageException` | 回滚已存附件，返回 452 |
| `AttachmentStorageService.delete()` | 任意异常 | 只记录 warn 日志，不影响主流程 |
| `AuditService.publish()` | 任意异常 | 只记录 error 日志，不影响邮件发送 |
| `AliasResolver` | 任意异常 | 跳过别名注入，邮件正常发送 |

### 配置属性扩展

如果新实现需要额外配置项，在 `SmtpProxyProperties` 对应的嵌套类里加字段即可，Spring Boot 会自动绑定：

```java
// SmtpProxyProperties.java
@Data
public static class Audit {
    private String backend = "local";
    private Local local = new Local();
    private Kafka kafka = new Kafka();  // 新增

    @Data
    public static class Kafka {
        private String topic = "smtp-audit-events";
        // 继续加字段...
    }
}
```

对应配置：

```yaml
smtp-proxy:
  audit:
    backend: kafka
    kafka:
      topic: my-topic
```

---

## 文件清单

```
docs/extensions/
├── DatabaseCredentialResolver.java   # 认证：数据库查询
├── DatabaseAliasResolver.java        # 别名：数据库 + 本地缓存
├── S3AttachmentStorage.java          # 存储：S3 / MinIO / OSS
└── KafkaAuditService.java            # 审计：Kafka
```

使用时将对应文件复制到 `src/main/java/com/example/smtpproxy/{包名}/`，加上所需依赖，修改配置文件即可。
