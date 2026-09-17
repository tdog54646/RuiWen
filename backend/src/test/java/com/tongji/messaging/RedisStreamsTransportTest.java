package com.tongji.messaging;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.domain.Range;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

@EnabledIfEnvironmentVariable(named = "TEST_EVENT_REDIS_PORT", matches = "\\d+")
class RedisStreamsTransportTest {

    private EventRedisClient redis;
    private RedisStreamMessagePublisher publisher;
    private final CopyOnWriteArrayList<String> streams = new CopyOnWriteArrayList<>();

    @BeforeEach
    void connect() {
        redis = new EventRedisClient(
                "127.0.0.1", Integer.parseInt(System.getenv("TEST_EVENT_REDIS_PORT")), "");
        redis.afterPropertiesSet();
        publisher = new RedisStreamMessagePublisher(redis);
    }

    @AfterEach
    void cleanup() {
        for (String stream : streams) {
            redis.template().delete(stream);
        }
        redis.destroy();
    }

    @Test
    void twoGroupsEachReceiveTheSameEvent() throws Exception {
        String topic = topic();
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        RedisStreamConsumerLifecycle lifecycle = lifecycle(redis, List.of(
                handler(topic, "group-a", payload -> first.incrementAndGet()),
                handler(topic, "group-b", payload -> second.incrementAndGet())), 3);

        lifecycle.start();
        try {
            publisher.publish(topic, "post-12", "payload");
            await(() -> first.get() == 1 && second.get() == 1, Duration.ofSeconds(5));
        } finally {
            lifecycle.stop();
        }

        assertEquals(1, first.get());
        assertEquals(1, second.get());
    }

    @Test
    void failedHandlerStaysPendingAndIsClaimedAfterItRecovers() throws Exception {
        String topic = topic();
        AtomicBoolean fail = new AtomicBoolean(true);
        AtomicInteger attempts = new AtomicInteger();
        MessageHandler handler = handler(topic, "recovering-group", payload -> {
            attempts.incrementAndGet();
            if (fail.get()) throw new IllegalStateException("downstream unavailable");
        });
        RedisStreamConsumerLifecycle lifecycle = lifecycle(redis, List.of(handler), 5);

        lifecycle.start();
        try {
            publisher.publish(topic, "key", "payload");
            await(() -> pending(topic, handler.groupId()) == 1, Duration.ofSeconds(5));
            fail.set(false);
            await(() -> attempts.get() >= 2 && pending(topic, handler.groupId()) == 0,
                    Duration.ofSeconds(5));
        } finally {
            lifecycle.stop();
        }

        assertTrue(attempts.get() >= 2);
    }

    @Test
    void poisonMessageIsAcknowledgedOnlyAfterDeadLetterWriteSucceeds() throws Exception {
        String topic = topic();
        MessageHandler handler = handler(topic, "dead-letter-group", payload -> {
            throw new IllegalArgumentException("poison");
        });
        RedisStreamConsumerLifecycle lifecycle = lifecycle(redis, List.of(handler), 2);

        lifecycle.start();
        try {
            publisher.publish(topic, "key", "poison-payload");
            await(() -> pending(topic, handler.groupId()) == 0
                            && redis.template().opsForStream().size(stream(topic) + ".DLT") == 1,
                    Duration.ofSeconds(5));
        } finally {
            lifecycle.stop();
        }

        assertEquals(0, pending(topic, handler.groupId()));
        assertEquals(1, redis.template().opsForStream().size(stream(topic) + ".DLT"));
    }

    @Test
    void deadLetterWriteFailureNeverAcknowledgesOriginalMessage() throws Exception {
        String topic = topic();
        EventRedisClient failingDlt = spy(redis);
        doThrow(new MessagePublishException("DLT unavailable"))
                .when(failingDlt).add(eq(stream(topic) + ".DLT"), anyString(), anyString());
        MessageHandler handler = handler(topic, "dlt-failure-group", payload -> {
            throw new IllegalArgumentException("poison");
        });
        RedisStreamConsumerLifecycle lifecycle = lifecycle(failingDlt, List.of(handler), 1);

        lifecycle.start();
        try {
            publisher.publish(topic, "key", "poison-payload");
            await(() -> pending(topic, handler.groupId()) == 1, Duration.ofSeconds(5));
            org.mockito.Mockito.verify(failingDlt, org.mockito.Mockito.timeout(2000).atLeastOnce())
                    .add(eq(stream(topic) + ".DLT"), anyString(), anyString());
        } finally {
            lifecycle.stop();
        }

        assertEquals(1, pending(topic, handler.groupId()));
        assertEquals(0, redis.template().opsForStream().size(stream(topic) + ".DLT"));
    }

    private RedisStreamConsumerLifecycle lifecycle(EventRedisClient client,
                                                    List<MessageHandler> handlers,
                                                    int maxDeliveries) {
        RedisStreamSettings settings = new RedisStreamSettings(
                "test-" + UUID.randomUUID(), 10, 25L, 40L,
                10L, 100L, maxDeliveries, 1000L);
        return new RedisStreamConsumerLifecycle(client, handlers, settings);
    }

    private long pending(String topic, String group) {
        return redis.template().opsForStream()
                .pending(stream(topic), group, Range.unbounded(), 100).size();
    }

    private String topic() {
        String topic = "test-" + UUID.randomUUID();
        streams.add(stream(topic));
        streams.add(stream(topic) + ".DLT");
        return topic;
    }

    private static String stream(String topic) {
        return "events:" + topic;
    }

    private static MessageHandler handler(String topic, String group, ThrowingConsumer consumer) {
        return new MessageHandler() {
            @Override public String topic() { return topic; }
            @Override public String groupId() { return group; }
            @Override public void handle(String payload) throws Exception { consumer.accept(payload); }
        };
    }

    private static void await(BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("condition was not met within " + timeout);
            }
            Thread.sleep(20L);
        }
    }

    @FunctionalInterface
    private interface ThrowingConsumer {
        void accept(String payload) throws Exception;
    }
}
