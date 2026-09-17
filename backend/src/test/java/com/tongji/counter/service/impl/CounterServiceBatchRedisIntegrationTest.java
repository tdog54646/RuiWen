package com.tongji.counter.service.impl;

import com.tongji.cache.RedisKeyScanner;
import com.tongji.counter.event.CounterEventProducer;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.CounterSchema;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

class CounterServiceBatchRedisIntegrationTest {

    @Test
    void getCountsBatchReadsBinarySdsThroughStringTemplatePipeline() {
        String portValue = System.getenv("TEST_REDIS_PORT");
        assumeTrue(portValue != null && !portValue.isBlank(), "TEST_REDIS_PORT is not set");
        String host = System.getenv().getOrDefault("TEST_REDIS_HOST", "127.0.0.1");
        String password = System.getenv().getOrDefault("TEST_REDIS_PASSWORD", "");
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(host, Integer.parseInt(portValue));
        if (!password.isEmpty()) {
            configuration.setPassword(password);
        }
        LettuceConnectionFactory factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        String entityId = "zzverify_batch_910012";
        String key = CounterKeys.sdsKey("knowpost", entityId);
        try {
            byte[] raw = new byte[CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE];
            write32be(raw, CounterSchema.IDX_LIKE * CounterSchema.FIELD_SIZE, 3L);
            write32be(raw, CounterSchema.IDX_FAV * CounterSchema.FIELD_SIZE, 2L);
            redis.execute((RedisCallback<Void>) connection -> {
                connection.stringCommands().set(key.getBytes(StandardCharsets.UTF_8), raw);
                return null;
            });
            CounterServiceImpl service = new CounterServiceImpl(
                    redis,
                    mock(CounterEventProducer.class),
                    mock(ApplicationEventPublisher.class),
                    mock(RedissonClient.class),
                    new RedisKeyScanner(redis));

            Map<String, Map<String, Long>> counts = service.getCountsBatch(
                    "knowpost", List.of(entityId), List.of("like", "fav"));

            assertEquals(3L, counts.get(entityId).get("like"));
            assertEquals(2L, counts.get(entityId).get("fav"));
        } finally {
            redis.delete(key);
            factory.destroy();
        }
    }

    private static void write32be(byte[] buffer, int offset, long value) {
        buffer[offset] = (byte) ((value >>> 24) & 0xFF);
        buffer[offset + 1] = (byte) ((value >>> 16) & 0xFF);
        buffer[offset + 2] = (byte) ((value >>> 8) & 0xFF);
        buffer[offset + 3] = (byte) (value & 0xFF);
    }
}
