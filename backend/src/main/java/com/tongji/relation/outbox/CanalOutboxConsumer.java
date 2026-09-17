package com.tongji.relation.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.relation.event.RelationEvent;
import com.tongji.messaging.MessageHandler;
import com.tongji.relation.processor.RelationEventProcessor;
import com.tongji.util.OutboxMessageUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Canal Outbox 消费者。
 * 职责：消费 Canal 桥接写入的 outbox 主题消息，提取 payload 并反序列化为 RelationEvent，交由处理器落库与更新缓存/计数；使用手动位点确保处理成功语义。
 */
@Slf4j
@Service
public class CanalOutboxConsumer implements MessageHandler {
    private final ObjectMapper objectMapper;
    private final RelationEventProcessor processor;

    /**
     * Outbox 消费者构造函数。
     * @param objectMapper JSON 序列化器
     * @param processor 关系事件处理器
     */
    public CanalOutboxConsumer(ObjectMapper objectMapper, RelationEventProcessor processor) {
        this.objectMapper = objectMapper;
        this.processor = processor;
    }

    /**
     * 消费 Canal outbox 消息并转为关系事件处理。
     * Kafka 适配器监听 outbox 主题；使用手动位点提交。
     * @param message 消息内容
     * @param ack 位点确认对象
     */
    @KafkaListener(topics = OutboxTopics.CANAL_OUTBOX, groupId = "relation-outbox-consumer",
            autoStartup = MessageHandler.KAFKA_AUTO_STARTUP)
    public void onMessage(String message, Acknowledgment ack) {
        handle(message);
        ack.acknowledge();
    }

    @Override
    public String topic() {
        return OutboxTopics.CANAL_OUTBOX;
    }

    @Override
    public String groupId() {
        return "relation-outbox-consumer";
    }

    @Override
    public void handle(String message) {
        try {
            List<JsonNode> rows = OutboxMessageUtil.extractRows(objectMapper, message);
            if (rows.isEmpty()) {
                return;
            }
            for (JsonNode row : rows) {
                JsonNode payloadNode = row.get("payload");
                if (payloadNode == null) {
                    throw new IllegalArgumentException("outbox 行缺少 payload");
                }

                JsonNode payload = objectMapper.readTree(payloadNode.asText());
                RelationEvent evt;
                if (isUnifiedPayload(payload)) {
                    if (!"following".equals(text(payload.get("aggregateType")))) {
                        continue;
                    }
                    JsonNode data = payload.get("data");
                    if (data == null || data.isNull()) {
                        throw new IllegalArgumentException("following outbox payload 缺少 data");
                    }
                    evt = objectMapper.treeToValue(data, RelationEvent.class);
                } else {
                    String entity = text(payload.get("entity"));
                    if ("knowpost".equals(entity)) {
                        continue;
                    }
                    evt = objectMapper.readValue(payloadNode.asText(), RelationEvent.class);
                }
                processor.process(evt);
            }
        } catch (Exception e) {
            // 1. 打印完整的错误日志
            log.error("消费 Canal Outbox 消息失败, message: {}", message, e);
            // 必须将异常抛出，让当前传输保留 pending 或触发重试/DLT。
            throw new RuntimeException("处理 Outbox 消息失败", e);
        }
    }

    private String text(JsonNode n) {
        return n == null ? null : n.asText();
    }

    private boolean isUnifiedPayload(JsonNode payload) {
        return payload != null
                && payload.has("aggregateType")
                && payload.has("eventType")
                && payload.has("data");
    }
}
