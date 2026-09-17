package com.tongji.qa.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.messaging.MessagePublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 多轮问答事件生产者：将记忆更新事件发送到选定消息传输。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QaEventProducer {

    private final MessagePublisher publisher;
    private final ObjectMapper objectMapper;

    /**
     * 发布记忆自动更新事件。
     */
    public void publishMemoryUpdate(long userId) {
        try {
            String payload = objectMapper.writeValueAsString(MemoryUpdateEvent.of(userId));
            publisher.publish(QaTopics.MEMORY_UPDATE, String.valueOf(userId), payload);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize MemoryUpdateEvent for user {}: {}", userId, e.getMessage());
        }
    }
}
