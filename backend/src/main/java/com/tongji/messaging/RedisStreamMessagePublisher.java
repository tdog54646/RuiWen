package com.tongji.messaging;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Default event publisher backed by Redis Streams. */
@Component
@ConditionalOnProperty(name = "messaging.backend", havingValue = "redis", matchIfMissing = true)
public class RedisStreamMessagePublisher implements MessagePublisher {

    static final String STREAM_PREFIX = "events:";

    private final EventRedisClient redis;

    public RedisStreamMessagePublisher(EventRedisClient redis) {
        this.redis = redis;
    }

    @Override
    public void publish(String topic, String key, String payload) {
        redis.add(streamName(topic), key, payload);
    }

    static String streamName(String topic) {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("topic must not be blank");
        }
        return STREAM_PREFIX + topic;
    }
}
