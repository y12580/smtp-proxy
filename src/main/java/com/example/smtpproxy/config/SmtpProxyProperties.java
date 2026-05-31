package com.example.smtpproxy.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

@Data
@Component
@ConfigurationProperties(prefix = "smtp-proxy")
public class SmtpProxyProperties {

    private Server server = new Server();
    private Upstream upstream = new Upstream();
    private Auth auth = new Auth();
    private Alias alias = new Alias();
    private Attachment attachment = new Attachment();
    private Audit audit = new Audit();

    @Data
    public static class Server {
        private int port = 2525;
        private String bindAddress = "0.0.0.0";
        private String banner = "smtp-proxy ESMTP ready";
        private int maxConnections = 1000;
        private int idleTimeoutSeconds = 300;
        private int maxMessageSizeMb = 100;
    }

    @Data
    public static class Upstream {
        private String host = "127.0.0.1";
        private int port = 25;
        private boolean starttls = false;
        private int connectTimeoutMs = 5000;
        private int readTimeoutMs = 30000;
    }

    @Data
    public static class Auth {
        private String mode = "passthrough";
    }

    @Data
    public static class Alias {
        private boolean enabled = true;
        private String mode = "config";
        private Map<String, String> mappings = new HashMap<>();
    }

    @Data
    public static class Attachment {
        private int sizeThresholdMb = 30;
        private Storage storage = new Storage();

        @Data
        public static class Storage {
            private String type = "local";
            private Local local = new Local();
            private S3 s3 = new S3();
            private Oss oss = new Oss();

            @Data
            public static class Local {
                private String basePath = "./data/attachments";
                private String baseUrl = "http://localhost:8080/attachments";
            }

            @Data
            public static class S3 {
                private String bucket = "smtp-attachments";
                private String region = "us-east-1";
                private String endpoint = "";
                private String baseUrl = "https://smtp-attachments.s3.amazonaws.com";
            }

            @Data
            public static class Oss {
                private String endpoint = "oss-cn-hangzhou.aliyuncs.com";
                private String accessKeyId = "";
                private String accessKeySecret = "";
                private String bucket = "smtp-attachments";
                private String baseUrl = "https://smtp-attachments.oss-cn-hangzhou.aliyuncs.com";
            }
        }
    }

    @Data
    public static class Audit {
        private boolean enabled = true;
        private String backend = "local";
        private Local local = new Local();
        private Kafka kafka = new Kafka();
        private Webhook webhook = new Webhook();

        @Data
        public static class Local {
            private boolean logMailContent = true;
            private int contentMaxSizeKb = 512;
        }

        @Data
        public static class Kafka {
            private String topic = "smtp-audit-events";
        }

        @Data
        public static class Webhook {
            /** 推送地址，空字符串表示不推送 */
            private String url = "";
            /** 连接超时（毫秒） */
            private int connectTimeoutMs = 3000;
            /** 读取超时（毫秒） */
            private int readTimeoutMs = 10000;
        }
    }
}
