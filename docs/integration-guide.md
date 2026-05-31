# SMTP Proxy 对接文档

## 概述

本文档面向需要将邮件客户端或业务系统接入 SMTP Proxy 的开发者和运维人员。

---

## 一、邮件客户端对接

### 连接参数

| 参数 | 值 |
|---|---|
| SMTP 服务器地址 | 部署机器的 IP 或域名 |
| SMTP 端口 | 2525（默认，可配置） |
| 加密方式 | 无（当前版本不支持 STARTTLS/SSL） |
| 认证方式 | AUTH LOGIN 或 AUTH PLAIN |
| 用户名 | 代理账号（见下方账号说明） |
| 密码 | 代理账号密码 |

### 账号说明

**passthrough 模式：** 使用上游 SMTP 服务器的真实账号和密码直接登录。

**rewrite 模式：** 使用代理账号登录，代理内部自动替换为上游凭据。当前内置账号：

| 代理账号 | 上游账号 | 显示名称 |
|---|---|---|
| usera | usera@example.com | 技术中台 |
| userb | userb@example.com | 业务中台 |

> 生产环境需修改 `RewriteCredentialResolver.java` 中的映射表，或替换为数据库查询。

### Outlook 配置示例

1. 文件 → 账户设置 → 新建账户 → 手动设置
2. 选择 POP 或 IMAP（仅配置发件，收件按原有方式）
3. 发件服务器（SMTP）填写：
   - 服务器：`smtp-proxy.company.com`
   - 端口：`2525`
   - 加密：`无`
   - 需要身份验证：`是`
   - 用户名：`usera`
   - 密码：`（代理账号密码）`

### Thunderbird 配置示例

账户设置 → 发件服务器（SMTP）→ 添加：

```
描述: SMTP Proxy
服务器名称: smtp-proxy.company.com
端口: 2525
连接安全性: 无
身份验证方式: 普通密码
用户名: usera
```

---

## 二、程序化对接（Java）

### 使用 Jakarta Mail 发送邮件

```java
import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.util.Properties;

public class SmtpProxyClient {

    public static void send(String subject, String body, String... recipients) throws Exception {
        Properties props = new Properties();
        props.put("mail.smtp.host", "smtp-proxy.company.com");
        props.put("mail.smtp.port", "2525");
        props.put("mail.smtp.auth", "true");
        // 当前版本不支持 STARTTLS，生产环境建议在内网部署
        props.put("mail.smtp.starttls.enable", "false");

        Session session = Session.getInstance(props, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication("usera", "your-password");
            }
        });

        Message message = new MimeMessage(session);
        message.setFrom(new InternetAddress("usera@example.com"));
        message.setRecipients(Message.RecipientType.TO,
            InternetAddress.parse(String.join(",", recipients)));
        message.setSubject(subject);
        message.setText(body);

        Transport.send(message);
    }
}
```

### 发送带附件的邮件

```java
public static void sendWithAttachment(String subject, String body,
        String recipientEmail, File attachment) throws Exception {

    Properties props = new Properties();
    props.put("mail.smtp.host", "smtp-proxy.company.com");
    props.put("mail.smtp.port", "2525");
    props.put("mail.smtp.auth", "true");

    Session session = Session.getInstance(props, new Authenticator() {
        @Override
        protected PasswordAuthentication getPasswordAuthentication() {
            return new PasswordAuthentication("usera", "your-password");
        }
    });

    Message message = new MimeMessage(session);
    message.setFrom(new InternetAddress("usera@example.com"));
    message.setRecipient(Message.RecipientType.TO, new InternetAddress(recipientEmail));
    message.setSubject(subject);

    // 构建 multipart
    Multipart multipart = new MimeMultipart();

    // 正文
    MimeBodyPart textPart = new MimeBodyPart();
    textPart.setText(body, "UTF-8");
    multipart.addBodyPart(textPart);

    // 附件
    MimeBodyPart attachPart = new MimeBodyPart();
    attachPart.attachFile(attachment);
    multipart.addBodyPart(attachPart);

    message.setContent(multipart);
    Transport.send(message);
}
```

> **注意：** 当附件使整封邮件超过 `size-threshold-mb`（默认 30MB）时，代理会自动提取附件并在邮件正文注入下载卡片。收件人看到的邮件正文中会包含附件下载链接，而不是附件本身。

### 使用 Spring Boot 集成

```yaml
# application.yml
spring:
  mail:
    host: smtp-proxy.company.com
    port: 2525
    username: usera
    password: your-password
    properties:
      mail.smtp.auth: true
      mail.smtp.starttls.enable: false
```

```java
@Service
@RequiredArgsConstructor
public class MailService {

    private final JavaMailSender mailSender;

    public void sendNotification(String to, String subject, String content) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom("usera@example.com");
        message.setTo(to);
        message.setSubject(subject);
        message.setText(content);
        mailSender.send(message);
    }

    public void sendReport(String to, String subject, byte[] reportBytes, String filename) {
        MimeMessage message = mailSender.createMimeMessage();
        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom("usera@example.com");
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText("请查收附件报告。");
            helper.addAttachment(filename, new ByteArrayResource(reportBytes));
            mailSender.send(message);
        } catch (MessagingException e) {
            throw new RuntimeException("Failed to send mail", e);
        }
    }
}
```

---

## 三、程序化对接（Python）

```python
import smtplib
from email.mime.multipart import MIMEMultipart
from email.mime.text import MIMEText
from email.mime.base import MIMEBase
from email import encoders

SMTP_HOST = "smtp-proxy.company.com"
SMTP_PORT = 2525
USERNAME  = "usera"
PASSWORD  = "your-password"

def send_email(to: str, subject: str, body: str):
    msg = MIMEMultipart()
    msg["From"]    = "usera@example.com"
    msg["To"]      = to
    msg["Subject"] = subject
    msg.attach(MIMEText(body, "plain", "utf-8"))

    with smtplib.SMTP(SMTP_HOST, SMTP_PORT) as smtp:
        smtp.login(USERNAME, PASSWORD)
        smtp.sendmail(msg["From"], [to], msg.as_bytes())

def send_with_attachment(to: str, subject: str, body: str,
                         filepath: str, filename: str):
    msg = MIMEMultipart()
    msg["From"]    = "usera@example.com"
    msg["To"]      = to
    msg["Subject"] = subject
    msg.attach(MIMEText(body, "plain", "utf-8"))

    with open(filepath, "rb") as f:
        part = MIMEBase("application", "octet-stream")
        part.set_payload(f.read())
    encoders.encode_base64(part)
    part.add_header("Content-Disposition", f'attachment; filename="{filename}"')
    msg.attach(part)

    with smtplib.SMTP(SMTP_HOST, SMTP_PORT) as smtp:
        smtp.login(USERNAME, PASSWORD)
        smtp.sendmail(msg["From"], [to], msg.as_bytes())
```

---

## 四、SMTP 协议交互参考

对接调试时可用 `telnet` 或 `openssl s_client` 直接与代理交互。

### 完整会话示例

```
# 连接
$ telnet smtp-proxy.company.com 2525

# 服务器返回 banner
220 smtp-proxy ESMTP ready

# 客户端发送 EHLO
EHLO client.example.com

# 服务器返回能力列表
250-smtp-proxy Hello client.example.com
250-SIZE 104857600
250-AUTH LOGIN PLAIN
250 OK

# AUTH LOGIN 认证
AUTH LOGIN
334 VXNlcm5hbWU6          # base64("Username:")

dXNlcmE=                  # base64("usera")
334 UGFzc3dvcmQ6          # base64("Password:")

eW91ci1wYXNzd29yZA==      # base64("your-password")
235 Authentication successful

# 发件人
MAIL FROM:<usera@example.com>
250 OK

# 收件人（可多次）
RCPT TO:<recipient@example.com>
250 OK

# 开始发送邮件内容
DATA
354 Start mail input; end with <CRLF>.<CRLF>

From: usera@example.com
To: recipient@example.com
Subject: Test

Hello World.
.
250 Message accepted for delivery

# 退出
QUIT
221 Bye
```

### AUTH PLAIN 示例

PLAIN 认证将 `\0username\0password` 做 base64 编码后一次性发送：

```python
import base64
credentials = base64.b64encode(b"\x00usera\x00your-password").decode()
# 发送: AUTH PLAIN <credentials>
```

```
AUTH PLAIN AHVzZXJhAHlvdXItcGFzc3dvcmQ=
235 Authentication successful
```

---

## 五、SMTP 响应码说明

| 响应码 | 含义 | 处理建议 |
|---|---|---|
| 220 | 服务就绪 | 正常，继续发送 EHLO |
| 235 | 认证成功 | 正常，继续发送 MAIL FROM |
| 250 | 命令成功 | 正常 |
| 354 | 开始发送邮件内容 | 正常，发送邮件内容后以 `\r\n.\r\n` 结束 |
| 221 | 连接关闭 | 正常，QUIT 后收到此响应 |
| 421 | 服务暂时不可用 | 临时错误，可重试。原因：上游不可达、服务器内部错误、空闲超时 |
| 452 | 存储空间不足 | 临时错误，可重试。原因：附件存储失败（磁盘满或权限问题） |
| 500 | 命令不识别 | 客户端发送了不支持的命令 |
| 503 | 命令顺序错误 | 检查 SMTP 命令顺序（EHLO → AUTH → MAIL FROM → RCPT TO → DATA） |
| 504 | 认证机制不支持 | 仅支持 AUTH LOGIN 和 AUTH PLAIN |
| 535 | 认证失败 | 用户名不存在或密码错误 |
| 552 | 邮件过大 | 邮件超过 `max-message-size-mb` 限制（默认 100MB） |

---

## 六、附件下载接口

当邮件触发附件提取时，邮件正文中会注入下载卡片，卡片中包含每个附件的下载链接。

### 下载 URL 格式

```
GET http://{base-url}/{yyyy-MM-dd}/{sessionId}/{filename}_{sha256前8位}.{ext}
```

示例：

```
GET http://smtp-proxy.company.com:8080/attachments/2024-01-15/abc123-def456/report_4ba2bb3b.pdf
```

### 响应

- 成功：`200 OK`，`Content-Type` 为文件的 MIME 类型，响应体为文件内容
- 不存在：`404 Not Found`

### 注意事项

- 下载链接无鉴权，任何能访问 8080 端口的人都可以下载
- 生产环境建议在 Nginx 前置层加访问控制，或将 `base-url` 指向内网地址
- 附件文件不会自动清理，需要定期清理 `data/attachments/` 目录

---

## 七、审计数据接口

代理没有提供 REST API，审计数据直接通过数据库查询获取。

### 查询某用户的发件记录

```sql
SELECT m.session_id, m.mail_from, m.rcpt_to, m.subject,
       m.original_size, m.processed_size,
       m.attachments_extracted, m.upstream_response, m.sent_at
FROM mail_audit m
JOIN session_audit s ON m.session_id = s.session_id
WHERE s.client_user = 'usera'
ORDER BY m.sent_at DESC
LIMIT 50;
```

### 查询某时间段内的发件量

```sql
SELECT DATE(sent_at) AS date,
       COUNT(*) AS mail_count,
       SUM(original_size) / 1024 / 1024 AS total_mb
FROM mail_audit
WHERE sent_at BETWEEN '2024-01-01' AND '2024-01-31'
GROUP BY DATE(sent_at)
ORDER BY date;
```

### 查询认证失败记录（安全审计）

```sql
SELECT client_ip, client_user, auth_failure_count, connected_at
FROM session_audit
WHERE auth_failure_count > 0
  AND connected_at >= NOW() - INTERVAL 24 HOUR
ORDER BY auth_failure_count DESC;
```

---

## 八、新增用户账号

### rewrite 模式

修改 `RewriteCredentialResolver.java`：

```java
private static final Map<String, String[]> CREDENTIAL_MAP = Map.of(
    "usera",   new String[]{"usera@company.com",   "upstream-password-a"},
    "userb",   new String[]{"userb@company.com",   "upstream-password-b"},
    "newuser", new String[]{"newuser@company.com",  "upstream-password-new"}  // 新增
);
```

同时在 `application.yml` 中添加别名（可选）：

```yaml
smtp-proxy:
  alias:
    mappings:
      "newuser": "新用户显示名称"
```

重新打包部署后生效。

> 生产环境建议将凭据映射改为数据库查询，避免每次新增用户都需要重新部署。

### passthrough 模式

passthrough 模式下代理不维护用户列表，客户端直接使用上游 SMTP 账号登录，无需在代理侧配置。

---

## 九、常见对接问题

**Q: 发送后收件人收到的邮件 From 显示名称不对**

检查 `alias.mappings` 中是否配置了该用户的显示名称，以及邮件客户端发送时 From 头是否已经包含了 display name（已有 display name 时代理不会覆盖）。

**Q: 大附件邮件发送后收件人看不到附件**

附件被提取后，收件人需要通过邮件正文中的下载卡片链接下载。确认 `attachment.storage.local.base-url` 配置的是收件人可访问的地址。

**Q: 程序发送邮件返回 535**

rewrite 模式下，检查程序使用的用户名是否在 `CREDENTIAL_MAP` 中。passthrough 模式下，检查上游 SMTP 账号密码是否正确。

**Q: 发送超时**

默认连接超时 5 秒，读超时 30 秒。如果上游 SMTP 响应慢，调大 `upstream.read-timeout-ms`。如果是大邮件发送慢，属于正常现象，客户端需要等待代理处理完成后才会收到 250 响应。

**Q: 邮件发送成功但上游没有收到**

查看 `mail_audit` 表中的 `upstream_response` 字段，确认上游返回了 `250 OK`。如果 `upstream_response` 为空或包含错误码，查看 `session_audit.final_state` 是否为 `FORWARD_FAILED`。
