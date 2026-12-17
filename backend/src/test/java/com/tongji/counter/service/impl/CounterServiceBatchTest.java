package com.tongji.counter.service.impl;

import com.tongji.cache.RedisKeyScanner;
import com.tongji.counter.event.CounterEventProducer;
import com.tongji.counter.schema.CounterSchema;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CounterServiceBatchTest {

    @Test
    void readsBinaryCountsThroughStringTemplateAndKeepsMissingResultsInOrder() {
        // 仅模拟 Redis 连接，让真实的 StringRedisTemplate 执行管道结果反序列化。
        RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
        RedisConnection connection = mock(RedisConnection.class);
        when(factory.getConnection()).thenReturn(connection);
        when(connection.stringCommands()).thenReturn(mock(RedisStringCommands.class));
        when(connection.closePipeline()).thenReturn(Arrays.asList(
                snapshot(23, 6), null, new byte[3], snapshot(255, 256)));
        CounterServiceImpl service = new CounterServiceImpl(
                new StringRedisTemplate(factory), mock(CounterEventProducer.class),
                mock(RedissonClient.class), mock(RedisKeyScanner.class));

        var counts = service.getCountsBatch("knowpost", List.of("1", "2", "3", "4"), List.of("like", "fav"));

        assertEquals(Map.of("like", 23L, "fav", 6L), counts.get("1"));
        assertEquals(Map.of("like", 0L, "fav", 0L), counts.get("2"));
        assertEquals(Map.of("like", 0L, "fav", 0L), counts.get("3"));
        assertEquals(Map.of("like", 255L, "fav", 256L), counts.get("4"));
    }

    private static byte[] snapshot(int likes, int favorites) {
        return ByteBuffer.allocate(CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE)
                .putInt(CounterSchema.IDX_LIKE * CounterSchema.FIELD_SIZE, likes)
                .putInt(CounterSchema.IDX_FAV * CounterSchema.FIELD_SIZE, favorites)
                .array();
    }
}
