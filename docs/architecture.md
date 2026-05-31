# SMTP Proxy 架构文档

## 概述

SMTP Proxy 是一个基于 Netty 的高性能 SMTP 代理服务器，运行在邮件客户端与上游 SMTP 服务器之间。核心职责：

- 透明转发 SMTP 会话，支持凭据改写（rewrite）和透传（passthrough）两种认证模式
- 对超过阈值的邮件自动提取附件，存储到本地文件系统，并在邮件正文注入下载卡片
- 对 From 头注入显示名称别名
- 全链路审计，落库到本地 H2 数据库

---

## 技术栈

| 组件 | 版本 | 用途 |
|---|---|---|
| Java | 17 | 运行时 |
| Spring Boot | 3.2.5 | 应用框架、配置、JPA |
| Netty | 4.1.108 | 异步 TCP 服务器 |
| Jakarta Mail | 2.0.1 | MIME 解析与重新序列化 |
| H2 | 内置 | 本地审计数据库 |
| Flyway | 内置 | 数据库迁移 |
| Lombok | 内置 | 样板代码消除 |

---

## 整体架构

```
┌─────────────────────────────────────────────────────────────────┐
│                        邮件客户端                                │
│              (Outlook / Thunderbird / 自定义程序)                │
└──────────────────────────┬──────────────────────────────────────┘
                           │ SMTP :2525
                           ▼
┌─────────────────────────────────────────────────────────────────┐
│                      Netty TCP 服务器                            │
│                                                                  │
│  bossGroup(1线程)  ──accept──▶  workerGroup(CPU×2线程)           │
│                                        │                         │
│              ┌─────────────────────────┤                         │
│              │      Channel Pipeline   │                         │
│              │  IdleStateHandler       │  空闲超时检测            │
│              │  DelimiterFrameDecoder  │  按行分帧（命令阶段）     │
│              │  StringDecoder          │  字节→字符串             │
│              │  SmtpResponseEncoder    │  SmtpResponse→字节       │
│              │  SmtpSessionHandler     │  核心命令处理            │
│              │  SmtpDataAccumulatorHandler (DATA阶段动态插入)     │
│              └─────────────────────────┘                         │
└──────────────────────────┬──────────────────────────────────────┘
                           │ 数据收齐后提交到线程池
                           ▼
┌─────────────────────────────────────────────────────────────────┐
│                   mimeProcessorExecutor                          │
│                  (core=4, max=8, queue=50)                       │
│                                                                  │
│   MimeProcessor.process()                                        │
│   ├── rewriteFromHeader()     From 别名注入                      │
│   ├── collectAttachmentInfos() 小邮件：仅扫描元数据              │
│   └── extractAttachments()    大邮件：提取附件 + 注入下载卡片    │
│          └── AttachmentStorageService.store()                    │
│                                                                  │
│   UpstreamSmtpClient.relay()  转发到上游 SMTP                    │
└──────────────────────────┬──────────────────────────────────────┘
                           │ 异步发布审计事件
                           ▼
┌─────────────────────────────────────────────────────────────────┐
│                     auditExecutor (单线程)                       │
│                                                                  │
│   LocalAuditService.publish()                                    │
│   ├── session_audit 表  连接/认证/断开记录                       │
│   └── mail_audit 表     邮件发送记录                             │
└─────────────────────────────────────────────────────────────────┘
                           │
                           ▼
                    上游 SMTP 服务器
                    (Exchange / 企业邮箱)
```

---

## 核心模块

### 1. Netty 服务器层

**文件：** `netty/SmtpProxyServer.java`、`netty/SmtpProxyChannelInitializer.java`

每个 TCP 连接对应一个 `Channel`，会话状态存储在 `Channel.attr(SESSION_KEY)` 中，线程安全由 Netty 的单线程 EventLoop 保证。

**Pipeline 组成：**

| Handler | 阶段 | 职责 |
|---|---|---|
| `IdleStateHandler` | 全程 | 读空闲超时，触发 421 断开 |
| `DelimiterBasedFrameDecoder` | 命令阶段 | 按 `\r\n` 分帧，最大帧 8MB |
| `StringDecoder` | 命令阶段 | ByteBuf → UTF-8 字符串 |
| `SmtpResponseEncoder` | 全程 | SmtpResponse → ByteBuf |
| `SmtpSessionHandler` | 全程 | SMTP 命令路由与状态机 |
| `SmtpDataAccumulatorHandler` | DATA 阶段 | 字节累积 + dot-unstuffing |

DATA 阶段开始时，`SmtpSessionHandler` 动态移除 `frameDecoder` 和 `stringDecoder`，插入 `SmtpDataAccumulatorHandler`；DATA 结束后恢复原 pipeline。

---

### 2. SMTP 状态机

**文件：** `session/SmtpState.java`、`netty/handler/SmtpSessionHandler.java`

```
INIT
 │ EHLO/HELO
 ▼
GREETED
 │ AUTH LOGIN/PLAIN
 ▼
AUTHENTICATING ──(多步 LOGIN)──▶ AUTHENTICATED
                                      │ MAIL FROM
                                      ▼
                                    MAIL
                                      │ RCPT TO
                                      ▼
                                    RCPT
                                      │ DATA
                                      ▼
                               DATA_RECEIVING
                                      │ \r\n.\r\n 收齐
                                      ▼
                               DATA_PROCESSING
                                      │ 处理完成
                                      ▼
                               AUTHENTICATED (reset)
                                      │ QUIT
                                      ▼
                                    DONE
```

**RSET 行为：** 在 `AUTHENTICATED`/`MAIL`/`RCPT` 状态下调用 `session.reset()`，状态回到 `AUTHENTICATED`，不需要重新认证。

---

### 3. 认证模块

**文件：** `auth/CredentialResolver.java` 及实现类

| 模式 | 实现类 | 行为 |
|---|---|---|
| `passthrough` | `PassthroughCredentialResolver` | 客户端凭据原样转发给上游 |
| `rewrite` | `RewriteCredentialResolver` | 按 `clientUsername` 查映射表，替换为上游凭据 |

通过 `@ConditionalOnProperty(name = "smtp-proxy.auth.mode")` 自动选择实现。

**rewrite 模式的凭据映射**（当前硬编码，生产环境应替换为数据库查询）：

```java
// RewriteCredentialResolver.java
private static final Map<String, String[]> CREDENTIAL_MAP = Map.of(
    "usera", new String[]{"usera@example.com", "1231"},
    "userb", new String[]{"userb@example.com", "1231"}
);
```

---

### 4. MIME 处理模块

**文件：** `mime/MimeProcessor.java`

处理链路（在 `mimeProcessorExecutor` 线程池中执行）：

```
rawData (byte[])
    │
    ├── Jakarta Mail 解析 → MimeMessage
    │
    ├── rewriteFromHeader()
    │     └── 用 clientUsername 查别名配置
    │         若 From 无 display name 则注入
    │
    ├── 判断 rawData.length > sizeThresholdMb
    │     ├── 小邮件：collectAttachmentInfos() 仅扫描元数据
    │     └── 大邮件：extractAttachments()
    │               ├── 倒序遍历 multipart，移除 attachment part
    │               ├── storageService.store() 存储每个附件
    │               ├── 失败时回滚已存附件
    │               └── 注入 HTML 下载卡片到邮件正文
    │
    ├── message.saveChanges() + writeTo() → processedData (byte[])
    │
    └── 返回 MimeProcessingResult
```

**附件提取阈值：** 比较整封邮件的原始字节数（非单个附件大小）。

**下载卡片注入：**
- 有 HTML part：在 `</body>` 前插入卡片 HTML
- 无 HTML part：向 multipart 追加新的 `text/html` part

---

### 5. 附件存储模块

**文件：** `storage/LocalFileAttachmentStorage.java`

存储路径结构：

```
{basePath}/{yyyy-MM-dd}/{sessionId}/{sanitizedFilename}_{sha256前8位}.{ext}
```

下载 URL：

```
{baseUrl}/{yyyy-MM-dd}/{sessionId}/{safeFilename}
```

静态资源由 `AttachmentWebConfig` 映射，通过 Spring Boot 内嵌 Tomcat（`:8080`）提供 HTTP 下载。

---

### 6. 上游转发模块

**文件：** `upstream/UpstreamSmtpClient.java`

每封邮件新建一条 TCP 连接，完整走 SMTP 握手：

```
建连 → 220 banner → EHLO → AUTH LOGIN → MAIL FROM → RCPT TO → DATA → 邮件内容 → QUIT
```

**dot-stuffing：** 发送邮件内容时对行首 `.` 加倍（RFC 5321 §4.5.2）。接收端的 dot-unstuffing 在 `SmtpDataAccumulatorHandler` 中完成。

**超时配置：**
- 连接超时：`connect-timeout-ms`（默认 5s）
- 读超时：`read-timeout-ms`（默认 30s，作用于每次等待上游响应）

---

### 7. 审计模块

**文件：** `audit/LocalAuditService.java`

`auditExecutor` 为**单线程**，保证同一 session 的事件按提交顺序串行落库，避免 `CONNECT` 未落库时 `AUTH_FAILURE` 等事件查不到 session 记录的竞态。

**落库事件映射：**

| 事件类型 | 落库行为 |
|---|---|
| `CONNECT` | 新建 `session_audit` 行 |
| `AUTH_SUCCESS` | 更新 `session_audit`（clientUser/upstreamUser/authMode） |
| `AUTH_FAILURE` | 更新 `session_audit.auth_failure_count + 1` |
| `DATA_COMPLETE` | 新建 `mail_audit` 行（含 upstreamResponse） |
| `FORWARDED` | 更新 `session_audit.final_state = FORWARDED` |
| `FORWARD_FAILED` | 更新 `session_audit.final_state = FORWARD_FAILED` |
| `QUIT/ERROR/TIMEOUT` | 更新 `session_audit`（disconnectedAt/finalState） |
| `DISCONNECT` | 更新 `session_audit`（disconnectedAt/finalState = DISCONNECT） |

**flush() 机制：** 向 `auditExecutor` 提交 sentinel 任务，等其执行完即可确认所有已提交的 publish 任务都已完成。

---

## 数据库表结构

### session_audit

| 字段 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK | 自增主键 |
| session_id | VARCHAR(36) | UUID，每次连接唯一 |
| client_ip | VARCHAR(45) | 支持 IPv6 |
| client_port | INT | 客户端端口 |
| client_user | VARCHAR(255) | 认证用户名（clientUsername） |
| upstream_user | VARCHAR(255) | 上游用户名 |
| auth_mode | VARCHAR(20) | passthrough / rewrite |
| connected_at | TIMESTAMP | 连接时间 |
| disconnected_at | TIMESTAMP | 断开时间 |
| final_state | VARCHAR(20) | QUIT / ERROR / TIMEOUT / DISCONNECT / FORWARD_FAILED / FORWARDED |
| auth_failure_count | INT | 认证失败次数（V2 迁移新增） |
| created_at | TIMESTAMP | 记录创建时间 |

### mail_audit

| 字段 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK | 自增主键 |
| session_id | VARCHAR(36) | 关联 session_audit（软关联，无外键） |
| mail_from | VARCHAR(255) | 发件人地址 |
| rcpt_to | VARCHAR(2000) | 收件人列表（JSON 数组） |
| subject | VARCHAR(1000) | 邮件主题 |
| message_id | VARCHAR(255) | Message-ID 头 |
| original_size | BIGINT | 原始邮件字节数 |
| processed_size | BIGINT | 处理后字节数 |
| attachment_count | INT | 附件数量 |
| attachments_extracted | BOOLEAN | 是否触发了附件提取 |
| mail_content | CLOB | 邮件快照 JSON（受 logMailContent 开关控制，截断至 contentMaxSizeKb） |
| upstream_response | VARCHAR(255) | 上游 SMTP 响应（如 `250 OK`） |
| sent_at | TIMESTAMP | 发送时间 |
| created_at | TIMESTAMP | 记录创建时间 |

### stored_attachment

| 字段 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK | 自增主键 |
| session_id | VARCHAR(36) | 关联 session |
| mail_audit_id | BIGINT | 关联 mail_audit（可为 NULL） |
| filename | VARCHAR(500) | 原始文件名 |
| content_type | VARCHAR(255) | MIME 类型 |
| size_bytes | BIGINT | 文件大小 |
| sha256 | VARCHAR(64) | SHA-256 校验值 |
| storage_path | VARCHAR(1000) | 本地存储绝对路径 |
| download_url | VARCHAR(1000) | HTTP 下载地址 |
| created_at | TIMESTAMP | 存储时间 |

---

## 线程模型

```
Netty bossGroup (1线程)
  └── accept 新连接

Netty workerGroup (CPU×2线程)
  └── 处理 TCP 读写、SMTP 命令解析
      └── DATA 收齐后 → 提交到 mimeProcessorExecutor

mimeProcessorExecutor (core=4, max=8, queue=50, CallerRunsPolicy)
  └── MIME 解析、附件存储、上游转发（全部同步阻塞）
      └── 完成后通过 channel.writeAndFlush() 回写响应

auditExecutor (单线程, queue=500, CallerRunsPolicy)
  └── 所有审计事件串行落库
```

**CallerRunsPolicy：** 两个线程池队列满时，由调用方线程（Netty worker 或 mime-proc 线程）直接执行任务，起到自然背压作用，不会丢弃任务。

---

## 异常体系

| 异常类 | SMTP 响应码 | 触发场景 |
|---|---|---|
| `AuthenticationException` | 535 | 认证失败（用户不存在、凭据错误） |
| `BadSequenceException` | 503 | 命令顺序错误（如 AUTH 前发 MAIL FROM） |
| `StorageException` | 452 | 附件存储失败（磁盘满、权限不足） |
| `UpstreamConnectionException` | 421 | 上游不可达、上游拒绝、超时 |

`StorageException` 触发时，已成功存储的附件会被回滚删除，客户端收到 452 可重试。

---

## 项目目录结构

```
smtp-proxy/
├── src/main/java/com/example/smtpproxy/
│   ├── SmtpProxyApplication.java
│   ├── alias/                    # 别名解析
│   │   ├── AliasResolver.java
│   │   └── ConfigBasedAliasResolver.java
│   ├── audit/                    # 审计
│   │   ├── AuditEvent.java
│   │   ├── AuditEventType.java
│   │   ├── AuditService.java
│   │   ├── LocalAuditService.java
│   │   ├── MailSnapshot.java
│   │   └── model/
│   ├── auth/                     # 认证
│   │   ├── AuthResult.java
│   │   ├── CredentialResolver.java
│   │   ├── PassthroughCredentialResolver.java
│   │   └── RewriteCredentialResolver.java
│   ├── config/                   # 配置
│   │   ├── AttachmentWebConfig.java
│   │   ├── NettyServerConfig.java
│   │   └── SmtpProxyProperties.java
│   ├── exception/                # 异常体系
│   ├── mime/                     # MIME 处理
│   │   ├── MimeProcessor.java
│   │   └── MimeProcessingResult.java
│   ├── netty/                    # Netty 服务器
│   │   ├── SmtpProxyServer.java
│   │   ├── SmtpProxyChannelInitializer.java
│   │   ├── SmtpResponseEncoder.java
│   │   └── handler/
│   │       ├── SmtpSessionHandler.java
│   │       └── SmtpDataAccumulatorHandler.java
│   ├── repository/               # JPA Repository
│   ├── session/                  # 会话模型
│   │   ├── SmtpCommand.java
│   │   ├── SmtpResponse.java
│   │   ├── SmtpSession.java
│   │   └── SmtpState.java
│   ├── storage/                  # 附件存储
│   │   ├── AttachmentStorageService.java
│   │   ├── LocalFileAttachmentStorage.java
│   │   └── model/StoredAttachment.java
│   └── upstream/                 # 上游转发
│       └── UpstreamSmtpClient.java
├── src/main/resources/
│   ├── application.yml
│   ├── db/migration/
│   │   ├── V1__init_audit_tables.sql
│   │   └── V2__add_auth_failure_count.sql
│   └── templates/
│       └── attachment-card.html
└── src/test/java/com/example/smtpproxy/
    ├── DotUnstuffTest.java
    ├── ExceptionScenarioTest.java
    ├── FixVerificationTest.java
    ├── ManualSmtpTest.java
    └── SmtpProxyIntegrationTest.java
```
