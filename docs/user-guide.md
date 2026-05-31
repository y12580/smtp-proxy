# SMTP Proxy 使用文档

## 环境要求

- Java 17+
- Maven 3.8+
- 上游 SMTP 服务器（Exchange、企业邮箱等）

---

## 快速启动

### 1. 编译打包

```bash
mvn package -DskipTests
```

### 2. 启动服务

```bash
java -jar target/smtp-proxy-1.0.0-SNAPSHOT.jar
```

启动后监听两个端口：

| 端口 | 用途 |
|---|---|
| 2525 | SMTP 代理（邮件客户端连接此端口） |
| 8080 | HTTP 服务（附件下载 + H2 控制台） |

### 3. 验证启动

```bash
# 检查 SMTP 端口
nc -z localhost 2525 && echo "SMTP OK"

# 检查 HTTP 端口
curl -s http://localhost:8080/actuator/health 2>/dev/null || curl -s http://localhost:8080/
```

---

## 配置说明

所有配置项在 `src/main/resources/application.yml`，也可通过环境变量或 `-D` 参数覆盖。

### 服务器配置

```yaml
smtp-proxy:
  server:
    port: 2525                  # SMTP 监听端口
    bind-address: "0.0.0.0"    # 监听地址，0.0.0.0 表示所有网卡
    banner: "smtp-proxy ESMTP ready"  # 连接时的欢迎语
    max-connections: 1000       # 最大并发连接数
    idle-timeout-seconds: 300   # 空闲超时（秒），超时发送 421 断开
    max-message-size-mb: 100    # 单封邮件最大大小（MB），超过返回 552
```

### 上游 SMTP 配置

```yaml
smtp-proxy:
  upstream:
    host: "mail.company.com"    # 上游 SMTP 服务器地址
    port: 25                    # 上游端口（25 / 465 / 587）
    starttls: false             # 是否启用 STARTTLS（当前版本不支持，保留配置项）
    connect-timeout-ms: 5000    # 连接超时（毫秒）
    read-timeout-ms: 30000      # 读超时（毫秒），等待上游响应的最长时间
```

### 认证模式配置

```yaml
smtp-proxy:
  auth:
    mode: "rewrite"   # passthrough 或 rewrite
```

**passthrough 模式：** 客户端凭据原样转发给上游，适合上游直接认证的场景。

**rewrite 模式：** 按客户端用户名查映射表，替换为上游凭据。客户端只需知道代理账号，不需要知道上游真实密码。映射表在 `RewriteCredentialResolver.java` 中维护（生产环境建议改为数据库查询）。

### 别名配置

```yaml
smtp-proxy:
  alias:
    enabled: true
    mode: "config"
    mappings:
      "usera": "技术中台"       # 客户端用户名 → 邮件 From 显示名称
      "userb": "业务中台"
```

别名注入规则：
- 仅在 From 头没有 display name 时注入
- 用 `clientUsername`（登录用户名）查映射，不是上游用户名
- `enabled: false` 时完全跳过别名处理

### 附件提取配置

```yaml
smtp-proxy:
  attachment:
    size-threshold-mb: 30       # 整封邮件超过此大小时触发附件提取
    storage:
      type: "local"
      local:
        base-path: "./data/attachments"           # 附件存储根目录
        base-url: "http://your-server:8080/attachments"  # 下载 URL 前缀
```

**注意：** `base-url` 必须是客户端可访问的地址，生产环境需要改为实际域名或 IP。

### 审计配置

```yaml
smtp-proxy:
  audit:
    enabled: true
    backend: "local"
    local:
      log-mail-content: true    # 是否将邮件快照 JSON 存入数据库
      content-max-size-kb: 512  # 邮件快照最大大小（KB），超过截断
```

### 数据库配置

默认使用 H2 文件数据库，数据持久化到 `./data/smtp-proxy.mv.db`：

```yaml
spring:
  datasource:
    url: "jdbc:h2:file:./data/smtp-proxy;AUTO_SERVER=TRUE"
    username: "sa"
    password: ""
```

生产环境建议替换为 MySQL / PostgreSQL：

```yaml
spring:
  datasource:
    url: "jdbc:mysql://localhost:3306/smtp_proxy"
    driver-class-name: "com.mysql.cj.jdbc.Driver"
    username: "smtp_proxy"
    password: "your-password"
  jpa:
    database-platform: org.hibernate.dialect.MySQL8Dialect
  flyway:
    enabled: true
```

---

## 运行模式

### 开发模式（Maven）

```bash
mvn spring-boot:run
```

### 生产模式（JAR）

```bash
# 使用外部配置文件覆盖默认配置
java -jar smtp-proxy.jar \
  --spring.config.location=file:/etc/smtp-proxy/application.yml

# 或通过环境变量
SMTP_PROXY_UPSTREAM_HOST=mail.company.com \
SMTP_PROXY_UPSTREAM_PORT=587 \
java -jar smtp-proxy.jar
```

### 环境变量映射

Spring Boot 自动将配置项转换为环境变量，规则：`.` → `_`，全大写。

| 配置项 | 环境变量 |
|---|---|
| `smtp-proxy.upstream.host` | `SMTP_PROXY_UPSTREAM_HOST` |
| `smtp-proxy.upstream.port` | `SMTP_PROXY_UPSTREAM_PORT` |
| `smtp-proxy.server.port` | `SMTP_PROXY_SERVER_PORT` |
| `smtp-proxy.attachment.size-threshold-mb` | `SMTP_PROXY_ATTACHMENT_SIZE_THRESHOLD_MB` |

---

## 附件下载

附件提取后通过 HTTP 提供下载，URL 格式：

```
http://{base-url}/{yyyy-MM-dd}/{sessionId}/{filename}_{sha256前8位}.{ext}
```

示例：

```
http://localhost:8080/attachments/2024-01-15/abc123/report_4ba2bb3b.pdf
```

邮件正文中会自动注入下载卡片，收件人点击卡片中的链接即可下载。

---

## 审计查询

### H2 控制台

开发环境可通过浏览器访问 H2 控制台：

```
http://localhost:8080/h2-console
JDBC URL: jdbc:h2:file:./data/smtp-proxy
用户名: sa
密码: (空)
```

### 常用查询

**查看最近的会话记录：**

```sql
SELECT session_id, client_ip, client_user, upstream_user,
       auth_mode, connected_at, disconnected_at, final_state, auth_failure_count
FROM session_audit
ORDER BY connected_at DESC
LIMIT 20;
```

**查看最近的邮件记录：**

```sql
SELECT m.session_id, m.mail_from, m.rcpt_to, m.subject,
       m.original_size, m.processed_size,
       m.attachments_extracted, m.upstream_response, m.sent_at
FROM mail_audit m
ORDER BY m.sent_at DESC
LIMIT 20;
```

**查看认证失败记录：**

```sql
SELECT session_id, client_ip, client_user, auth_failure_count, connected_at
FROM session_audit
WHERE auth_failure_count > 0
ORDER BY connected_at DESC;
```

**查看已提取的附件：**

```sql
SELECT sa.session_id, sa.filename, sa.size_bytes, sa.download_url, sa.created_at
FROM stored_attachment sa
ORDER BY sa.created_at DESC
LIMIT 20;
```

**统计今日邮件量：**

```sql
SELECT COUNT(*) AS mail_count,
       SUM(original_size) AS total_bytes,
       SUM(CASE WHEN attachments_extracted THEN 1 ELSE 0 END) AS extracted_count
FROM mail_audit
WHERE sent_at >= CURRENT_DATE;
```

---

## 日志

日志级别在 `application.yml` 中配置：

```yaml
logging:
  level:
    com.example.smtpproxy: DEBUG   # 代理详细日志
    io.netty: INFO                  # Netty 框架日志
```

关键日志示例：

```
# 连接建立
INFO  SmtpSessionHandler - Client connected sessionId=abc123 from=192.168.1.100:54321

# 认证成功
INFO  SmtpSessionHandler - Auth success sessionId=abc123 user=usera@example.com

# 附件提取
INFO  MimeProcessor - Message size 35MB exceeds threshold 30MB, extracting attachments
INFO  LocalFileAttachmentStorage - Stored attachment filename=report.pdf size=33554432 elapsed=1234ms

# 转发成功
INFO  UpstreamSmtpClient - Mail relayed successfully session=abc123 response=250 OK

# 空闲超时
WARN  SmtpSessionHandler - Session idle timeout sessionId=abc123
```

---

## 测试

### 运行单元测试

```bash
mvn test -Dtest="DotUnstuffTest"
```

### 运行集成测试

集成测试使用内嵌 GreenMail 作为上游，不需要外部依赖：

```bash
mvn test -Dtest="FixVerificationTest,ExceptionScenarioTest"
```

### 运行所有测试

```bash
mvn test
```

### 手动测试

启动 Mailpit 作为上游（本地开发用）：

```bash
mailpit --smtp-auth-accept-any
# SMTP: localhost:1025
# Web UI: http://localhost:8025
```

启动代理后运行手动测试脚本：

```bash
mvn test-compile exec:java \
  -Dexec.mainClass=com.example.smtpproxy.ManualSmtpTest \
  -Dexec.classpathScope=test
```

---

## 常见问题

**Q: 邮件客户端连接后立即断开**

检查 `idle-timeout-seconds` 配置，以及客户端是否在超时前完成认证。

**Q: 大附件邮件返回 452**

附件存储失败（磁盘空间不足或目录权限问题）。检查 `attachment.storage.local.base-path` 目录是否可写：

```bash
ls -la ./data/attachments
```

**Q: 邮件 From 头没有显示别名**

确认：
1. `alias.enabled: true`
2. `alias.mappings` 中有对应的 `clientUsername`（登录用户名，不是邮件地址）
3. 邮件客户端发送的 From 头没有已有的 display name

**Q: 上游连接超时**

调大 `upstream.read-timeout-ms`，或检查上游 SMTP 服务器是否可达：

```bash
nc -zv mail.company.com 25
```

**Q: 生产环境关闭 H2 控制台**

```yaml
spring:
  h2:
    console:
      enabled: false
```
