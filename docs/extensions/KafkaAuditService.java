package com.example.smtpproxy.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Kafka 审计服务实现。
 *
 * 启用方式：
 *   smtp-proxy.audit.backend: kafka
 *
 * 额外配置（在 SmtpProxyProperties.Audit 中扩展）：
 *   smtp-proxy.audit.kafka.topic: smtp-audit-events
 *   smtp-proxy.audit.kafka.bootstrap-servers: kafka:9092
 *
 * 每个 AuditEvent 序列化为 JSON 发送到 Kafka，key 为 sessionId（保证同一 session 的事件
 * 落到同一 partition，消费端可按 session 顺序处理）。
 *
 * 依赖（pom.xml 中添加）：
 *   <dependency>
 *     <groupId>org.springframework.kafka</groupId>
 *     <artifactId>spring-kafka</artifactId>
 *   </dependency>
 *
 * Spring Kafka 配置（application.yml）：
 *   spring.kafka.bootstrap-servers: kafka:9092
 *   spring.kafka.producer.key-serializer: org.apache.kafka.common.serialization.StringSerializer
 *   spring.kafka.producer.value-serializer: org.apache.kafka.common.serialization.StringSerializer
 *   spring.kafka.producer.acks: 1
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "smtp-proxy.audit.backend", havingValue = "kafka")
@RequiredArgsConstructor
public class KafkaAuditService implements AuditService {

    private static final String DEFAULT_TOPIC = "smtp-audit-events";

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    @Override
    public void publish(AuditEvent event) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", event.getSessionId());
            payload.put("type", event.getType().name());
            payload.put("timestamp", event.getTimestamp().toString());

            // 排除 mailContent 避免超过 Kafka 消息大小限制
            Map<String, Object> filteredPayload = new LinkedHashMap<>(event.getPayload());
            filteredPayload.remove("mailContent");
            filteredPayload.remove("snapshot");  // MailSnapshot 对象不可直接序列化，按需处理
            payload.put("payload", filteredPayload);

            String json = objectMapper.writeValueAsString(payload);

            // key = sessionId，保证同一 session 的事件落到同一 partition
            kafkaTemplate.send(DEFAULT_TOPIC, event.getSessionId(), json)
                .whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("Failed to send audit event to Kafka sessionId={} type={}",
                            event.getSessionId(), event.getType(), ex);
                    }
                });

        } catch (Exception e) {
            log.error("Failed to serialize audit event sessionId={} type={}",
                event.getSessionId(), event.getType(), e);
        }
    }

    @Override
    public CompletableFuture<Void> flush(String sessionId) {
        // Kafka producer 是异步的，flush 确保本地缓冲区已发送
        return CompletableFuture.runAsync(() -> kafkaTemplate.flush());
    }
}
