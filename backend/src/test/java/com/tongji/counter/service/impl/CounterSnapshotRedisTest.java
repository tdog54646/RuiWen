package com.tongji.counter.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.cache.RedisKeyScanner;
import com.tongji.counter.event.CounterAggregationConsumer;
import com.tongji.counter.event.CounterEvent;
import com.tongji.counter.event.CounterEventProducer;
import com.tongji.counter.event.CounterRebuildConsumer;
import com.tongji.counter.schema.CounterKeys;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.support.Acknowledgment;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅连接显式指定的本机隔离 Redis。 */
@EnabledIfEnvironmentVariable(named = "COUNTER_TEST_REDIS_PORT", matches = "[0-9]+")
class CounterSnapshotRedisTest {
    private static final String TYPE = "knowpost";
    private static final List<String> METRICS = List.of("like", "fav");
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    private final String id = UUID.randomUUID().toString();
    private final ObjectMapper mapper = new ObjectMapper();
    private final CounterEventProducer producer = mock(CounterEventProducer.class);
    private CounterServiceImpl service;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("COUNTER_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void stop() {
        factory.destroy();
    }

    @BeforeEach
    void init() {
        when(producer.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
        service = new CounterServiceImpl(redis, producer, mock(RedissonClient.class), new RedisKeyScanner(redis));
    }

    @AfterEach
    void cleanup() {
        redis.delete(new RedisKeyScanner(redis).scan("*" + id + "*"));
        redis.opsForSet().remove("counter:legacy:pending", CounterKeys.aggKey(TYPE, id));
    }

    @Test
    void repairsMissingAndMalformedSnapshotsAndReusesShardIndex() {
        redis.opsForValue().setBit(CounterKeys.bitmapKey("like", TYPE, id, 0), 10, true);
        redis.opsForValue().setBit(CounterKeys.bitmapKey("like", TYPE, id, 2), 4, true);
        redis.opsForValue().setBit(CounterKeys.bitmapKey("fav", TYPE, id, 0), 1, true);
        assertEquals(0L, counts().get("like"));
        service.repairPending();
        assertEquals(Map.of("like", 2L, "fav", 1L), counts());
        assertTrue(service.fav(TYPE, id, 100000));
        redis.opsForValue().set(CounterKeys.sdsKey(TYPE, id), "bad");
        counts();
        service.repairPending();
        assertEquals(Map.of("like", 2L, "fav", 2L), counts());
    }

    @Test
    void singleMetricReadRepairsDriftWithoutErasingImportedOrReservedFields() {
        byte[] key = CounterKeys.sdsKey(TYPE, id).getBytes(StandardCharsets.UTF_8);
        byte[] value = ByteBuffer.allocate(20).putInt(0, 42).putInt(4, 6).putInt(8, 7).array();
        redis.execute((RedisCallback<Boolean>) c -> c.stringCommands().set(key, value));
        redis.opsForValue().setBit(CounterKeys.bitmapKey("like", TYPE, id, 3), 0, true);
        service.getCounts(TYPE, id, List.of("like"));
        service.repairPending();
        assertEquals(Map.of("like", 1L, "fav", 7L), counts());
        byte[] repaired = redis.execute((RedisCallback<byte[]>) c -> c.stringCommands().get(key));
        assertEquals(42, ByteBuffer.wrap(repaired).getInt());
    }

    @Test
    void preUpgradeBucketsDrainOnceAndLegacyMessagesRegisterWithoutAnotherScan() throws Exception {
        var ack = mock(Acknowledgment.class);
        String agg = CounterKeys.aggKey(TYPE, id);
        var scanner = mock(RedisKeyScanner.class);
        when(scanner.scan("agg:v1:*")).thenReturn(java.util.Set.of(agg));
        var consumer = new CounterAggregationConsumer(mapper, redis, scanner);
        redis.opsForHash().putAll(agg, Map.of("1", "7", "2", "3"));
        consumer.flush();
        assertEquals(Map.of("like", 7L, "fav", 3L), counts());
        var legacy = CounterEvent.of(TYPE, id, "like", 1, 77, -1);
        String message = mapper.writeValueAsString(legacy);
        consumer.onMessage(message, ack);
        consumer.onMessage(message, ack);
        consumer.flush();
        assertEquals(Map.of("like", 6L, "fav", 3L), counts());
        verify(scanner, times(1)).scan("agg:v1:*");
        redis.delete("counter:event:dedup:" + legacy.getEventId());
    }

    @Test
    void firstLikeIsVisibleImmediatelyAndLateEventsNeverDoubleCount() throws Exception {
        var ack = mock(Acknowledgment.class);
        var scanner = mock(RedisKeyScanner.class);
        var consumer = new CounterAggregationConsumer(mapper, redis, scanner);
        var replay = new CounterRebuildConsumer(mapper, redis);
        var legacy = mapper.valueToTree(CounterEvent.of(TYPE, id, "like", 1, 7, 1));
        ((com.fasterxml.jackson.databind.node.ObjectNode) legacy).remove("snapshotApplied");
        String old = mapper.writeValueAsString(legacy);
        String agg = CounterKeys.aggKey(TYPE, id);
        redis.opsForValue().setBit(CounterKeys.bitmapKey("like", TYPE, id, 0), 7, true);
        consumer.onMessage(old, ack);
        assertTrue(redis.hasKey(agg));
        assertTrue(service.fav(TYPE, id, 9));
        assertFalse(service.fav(TYPE, id, 9));
        assertEquals(1L, counts().get("fav"));
        assertEquals("1", redis.opsForHash().get(CounterKeys.userPendingKey(TYPE, id), "fav"));
        assertTrue(service.isFaved(TYPE, id, 9));
        var event = org.mockito.ArgumentCaptor.forClass(CounterEvent.class);
        verify(producer).publish(event.capture());
        assertTrue(event.getValue().isSnapshotApplied());
        consumer.flush();
        assertFalse(redis.hasKey(agg));
        service.repairPending();
        assertFalse(redis.hasKey(agg));
        String fresh = mapper.writeValueAsString(event.getValue());
        consumer.onMessage(fresh, ack);
        consumer.onMessage(old, ack);
        consumer.onMessage(mapper.writeValueAsString(CounterEvent.of(TYPE, id, "like", 1, 7, 1)), ack);
        replay.onMessage(fresh, ack);
        assertFalse(redis.hasKey(agg));
        assertEquals(Map.of("like", 1L, "fav", 1L), counts());
        assertTrue(service.unfav(TYPE, id, 9));
        assertFalse(redis.hasKey(CounterKeys.userPendingKey(TYPE, id)));
        consumer.onMessage(fresh, ack);
        assertEquals(Map.of("like", 1L, "fav", 0L), counts());
        redis.delete("counter:event:dedup:" + legacy.get("eventId").asText());
    }

    @Test
    void changeBetweenBitcountAndCommitRetainsLiveValueAndRetries() {
        redis.opsForValue().setBit(CounterKeys.bitmapKey("like", TYPE, id, 0), 9, true);
        AtomicBoolean intervened = new AtomicBoolean();
        var writer = service;
        var racing = new StringRedisTemplate(factory) {
            @Override
            public <T> T execute(org.springframework.data.redis.core.script.RedisScript<T> script,
                                 List<String> keys, Object... args) {
                if (keys.contains(CounterKeys.sdsKey(TYPE, id)) && intervened.compareAndSet(false, true)) {
                    assertTrue(writer.fav(TYPE, id, 17));
                }
                return super.execute(script, keys, args);
            }
        };
        service = new CounterServiceImpl(racing, producer, mock(RedissonClient.class), new RedisKeyScanner(racing));
        counts();
        service.repairPending();
        assertTrue(intervened.get());
        assertEquals(Map.of("like", 0L, "fav", 1L), writer.getCounts(TYPE, id, METRICS));
        service.repairPending();
        assertEquals(Map.of("like", 1L, "fav", 1L), counts());
    }

    @Test
    void scansUnknownShardsOnceForWholeBatchAndLimitsIndexWrites() {
        var observer = spy(redis);
        service = new CounterServiceImpl(observer, producer, mock(RedissonClient.class), new RedisKeyScanner(observer));
        String second = id + "-other";
        redis.executePipelined((RedisCallback<Object>) c -> {
            for (int i = 0; i < 301; ++i) {
                byte[] key = CounterKeys.bitmapKey("like", TYPE, id, i).getBytes(StandardCharsets.UTF_8);
                c.stringCommands().setBit(key, 9, true);
            }
            return null;
        });
        redis.opsForValue().setBit(CounterKeys.bitmapKey("fav", TYPE, second, 0), 1, true);
        var ids = List.of(id, second);
        service.getCountsBatch(TYPE, ids, METRICS);
        service.repairPending();
        assertEquals(301L, counts().get("like"));
        assertEquals(1L, service.getCounts(TYPE, second, METRICS).get("fav"));
        redis.delete(CounterKeys.sdsKey(TYPE, id));
        counts();
        service.repairPending();
        assertEquals(301L, counts().get("like"));
        verify(observer, times(1)).scan(any(ScanOptions.class));
    }

    @Test
    void deletionFencesQueuedRepairAndLateToggle() {
        redis.opsForValue().setBit(CounterKeys.bitmapKey("like", TYPE, id, 0), 9, true);
        counts();
        redis.opsForValue().set(CounterKeys.revisionKey(TYPE, id), "deleted");
        service.repairPending();
        assertFalse(service.like(TYPE, id, 10));
        assertFalse(redis.hasKey(CounterKeys.sdsKey(TYPE, id)));
        verify(producer, never()).publish(any());
    }

    private Map<String, Long> counts() {
        return service.getCountsBatch(TYPE, List.of(id), METRICS).get(id);
    }
}
