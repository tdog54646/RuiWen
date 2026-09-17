package com.tongji.messaging;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.domain.Range;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        redis.template().delete("events:test-worker:owner");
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
    void failedIncrementIsRecoveredBeforeFollowingDecrement() throws Exception {
        String topic = topic();
        AtomicBoolean failFirstIncrement = new AtomicBoolean(true);
        AtomicInteger projection = new AtomicInteger();
        AtomicInteger applied = new AtomicInteger();
        MessageHandler handler = handler(topic, "ordered-counter-group", payload -> {
            int delta = Integer.parseInt(payload);
            if (delta == 1 && failFirstIncrement.compareAndSet(true, false)) {
                throw new IllegalStateException("transient projection failure");
            }
            projection.updateAndGet(current -> Math.max(0, current + delta));
            applied.incrementAndGet();
        });
        RedisStreamConsumerLifecycle lifecycle = lifecycle(redis, List.of(handler), 5);

        lifecycle.start();
        try {
            publisher.publish(topic, "post-12", "1");
            publisher.publish(topic, "post-12", "-1");
            await(() -> applied.get() == 2 && pending(topic, handler.groupId()) == 0,
                    Duration.ofSeconds(5));
        } finally {
            lifecycle.stop();
        }

        assertEquals(0, projection.get(),
                "a later decrement must not overtake a failed increment");
    }

    @Test
    void restartRecoversFailedIncrementBeforeFollowingDecrement() throws Exception {
        String topic = topic();
        AtomicBoolean blockFirstIncrement = new AtomicBoolean(true);
        AtomicInteger projection = new AtomicInteger();
        CountDownLatch firstAttemptStarted = new CountDownLatch(1);
        CountDownLatch blockUntilInterrupted = new CountDownLatch(1);
        MessageHandler handler = handler(topic, "restart-counter-group", payload -> {
            int delta = Integer.parseInt(payload);
            if (delta == 1 && blockFirstIncrement.compareAndSet(true, false)) {
                firstAttemptStarted.countDown();
                blockUntilInterrupted.await();
            }
            projection.updateAndGet(current -> Math.max(0, current + delta));
        });
        RedisStreamConsumerLifecycle first = lifecycle(redis, List.of(handler), 5);
        RedisStreamConsumerLifecycle restarted = lifecycle(redis, List.of(handler), 5);

        first.start();
        try {
            publisher.publish(topic, "post-12", "1");
            publisher.publish(topic, "post-12", "-1");
            assertTrue(firstAttemptStarted.await(5, TimeUnit.SECONDS));
        } finally {
            first.stop();
        }

        restarted.start();
        try {
            await(() -> projection.get() == 0
                            && pending(topic, handler.groupId()) == 0,
                    Duration.ofSeconds(5));
        } finally {
            restarted.stop();
        }

        assertEquals(0, projection.get());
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

    @Test
    void secondStreamsWorkerProcessFailsFastWhileOwnershipIsHeld() {
        String topic = topic();
        MessageHandler firstHandler = handler(topic, "exclusive-group", payload -> { });
        MessageHandler secondHandler = handler(topic, "exclusive-group", payload -> { });
        RedisStreamConsumerLifecycle first = lifecycle(redis, List.of(firstHandler), 3);
        RedisStreamConsumerLifecycle second = lifecycle(redis, List.of(secondHandler), 3);

        first.start();
        try {
            IllegalStateException error = assertThrows(IllegalStateException.class, second::start);
            assertTrue(error.getMessage().contains("already active"));
        } finally {
            second.stop();
            first.stop();
        }
    }

    @Test
    void crashedWorkerOwnershipRequiresExplicitOperatorRecovery() {
        String ownerKey = "events:test-worker:owner";
        assertTrue(redis.acquireWorkerOwnership(ownerKey, "dead-worker"));
        assertEquals(-1L, redis.template().getExpire(ownerKey),
                "ownership must not expire into an unsafe automatic takeover");
        String topic = topic();
        RedisStreamConsumerLifecycle lifecycle = lifecycle(redis,
                List.of(handler(topic, "manual-recovery-group", payload -> { })), 3);

        assertThrows(IllegalStateException.class, lifecycle::start);
        redis.template().delete(ownerKey);
        lifecycle.start();
        try {
            assertTrue(lifecycle.isRunning());
        } finally {
            lifecycle.stop();
        }
    }

    @Test
    void onlyTheOwningTokenCanReleaseWorkerOwnership() {
        String ownerKey = "events:test-worker:owner";
        assertTrue(redis.acquireWorkerOwnership(ownerKey, "worker-a"));

        assertFalse(redis.releaseWorkerOwnership(ownerKey, "worker-b"));
        assertEquals("worker-a", redis.template().opsForValue().get(ownerKey));
        assertTrue(redis.releaseWorkerOwnership(ownerKey, "worker-a"));
    }

    @Test
    void repeatedStopRetainsOwnershipUntilUninterruptibleHandlerTerminates() throws Exception {
        String topic = topic();
        CountDownLatch handlerStarted = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        MessageHandler handler = handler(topic, "slow-handler-group", payload -> {
            handlerStarted.countDown();
            boolean released = false;
            while (!released) {
                try {
                    releaseHandler.await();
                    released = true;
                } catch (InterruptedException ignored) {
                    // Model a downstream call that cannot be cancelled by thread interruption.
                }
            }
        });
        RedisStreamConsumerLifecycle first = lifecycle(redis, List.of(handler), 3, 50L);
        RedisStreamConsumerLifecycle competitor = lifecycle(redis,
                List.of(handler(topic, "competitor-group", payload -> { })), 3, 50L);

        first.start();
        publisher.publish(topic, "key", "payload");
        assertTrue(handlerStarted.await(5, TimeUnit.SECONDS));
        try {
            first.stop();
            first.stop();
            assertThrows(IllegalStateException.class, competitor::start);
        } finally {
            releaseHandler.countDown();
            first.stop();
            competitor.stop();
        }

        competitor.start();
        try {
            assertTrue(competitor.isRunning());
        } finally {
            competitor.stop();
        }
    }

    private RedisStreamConsumerLifecycle lifecycle(EventRedisClient client,
                                                    List<MessageHandler> handlers,
                                                    int maxDeliveries) {
        return lifecycle(client, handlers, maxDeliveries, 1000L);
    }

    private RedisStreamConsumerLifecycle lifecycle(EventRedisClient client,
                                                    List<MessageHandler> handlers,
                                                    int maxDeliveries,
                                                    long shutdownTimeoutMs) {
        RedisStreamSettings settings = new RedisStreamSettings(
                "test-" + UUID.randomUUID(), "events:test-worker:owner", 10, 25L, 40L,
                10L, 100L, maxDeliveries, shutdownTimeoutMs);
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
