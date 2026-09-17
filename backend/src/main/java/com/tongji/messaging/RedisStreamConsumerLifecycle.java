package com.tongji.messaging;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs one bounded Redis Streams worker per application consumer group. */
@Slf4j
@Component
@ConditionalOnProperty(name = "messaging.backend", havingValue = "redis", matchIfMissing = true)
public class RedisStreamConsumerLifecycle implements SmartLifecycle {

    private final EventRedisClient redis;
    private final List<MessageHandler> handlers;
    private final RedisStreamSettings settings;
    private volatile boolean running;
    private volatile ExecutorService executor;

    public RedisStreamConsumerLifecycle(EventRedisClient redis,
                                        List<MessageHandler> handlers,
                                        RedisStreamSettings settings) {
        this.redis = redis;
        this.handlers = List.copyOf(handlers);
        this.settings = settings;
        validateUniqueGroups(this.handlers);
    }

    @Override
    public synchronized void start() {
        if (running) return;
        for (MessageHandler handler : handlers) {
            redis.ensureGroup(stream(handler), handler.groupId());
        }
        AtomicInteger sequence = new AtomicInteger();
        executor = Executors.newFixedThreadPool(Math.max(1, handlers.size()), runnable -> {
            Thread thread = new Thread(runnable, "redis-stream-consumer-" + sequence.incrementAndGet());
            thread.setDaemon(false);
            return thread;
        });
        running = true;
        for (MessageHandler handler : handlers) {
            executor.submit(() -> run(handler));
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        ExecutorService current = executor;
        executor = null;
        if (current == null) return;
        current.shutdownNow();
        try {
            if (!current.awaitTermination(settings.shutdownTimeoutMs(), TimeUnit.MILLISECONDS)) {
                log.error("Redis stream consumers did not stop within {}ms",
                        settings.shutdownTimeoutMs());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Interrupted while stopping Redis stream consumers", e);
        }
    }

    @Override
    public void stop(Runnable callback) {
        try {
            stop();
        } finally {
            callback.run();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    private void run(MessageHandler handler) {
        long backoffMs = settings.retryBackoffMs();
        while (running) {
            try {
                recoverPending(handler);
                if (!running) break;
                for (MapRecord<String, String, String> record : redis.readNew(
                        stream(handler), handler.groupId(), consumerName(handler),
                        settings.batchSize(), Duration.ofMillis(settings.blockMs()))) {
                    process(handler, record);
                    if (!running) break;
                }
                backoffMs = settings.retryBackoffMs();
            } catch (RuntimeException e) {
                if (running) {
                    log.error("Redis stream worker failed: topic={} group={}; retrying in {}ms",
                            handler.topic(), handler.groupId(), backoffMs, e);
                    sleep(backoffMs);
                    backoffMs = Math.min(settings.maxRetryBackoffMs(), backoffMs * 2L);
                }
            }
        }
    }

    private void recoverPending(MessageHandler handler) {
        String stream = stream(handler);
        for (PendingMessage pending : redis.pending(stream, handler.groupId(), settings.batchSize())) {
            if (!running || pending.getElapsedTimeSinceLastDelivery()
                    .compareTo(Duration.ofMillis(settings.claimIdleMs())) < 0) {
                continue;
            }
            List<MapRecord<String, String, String>> claimed = redis.claim(
                    stream, handler.groupId(), consumerName(handler),
                    Duration.ofMillis(settings.claimIdleMs()), pending.getId());
            for (MapRecord<String, String, String> record : claimed) {
                if (pending.getTotalDeliveryCount() >= settings.maxDeliveries()) {
                    deadLetter(handler, record, pending.getTotalDeliveryCount());
                } else {
                    process(handler, record);
                }
            }
        }
    }

    private void process(MessageHandler handler, MapRecord<String, String, String> record) {
        String payload = record.getValue().get("payload");
        try {
            if (payload == null) {
                throw new IllegalArgumentException("Redis stream record has no payload field");
            }
            handler.handle(payload);
            redis.acknowledge(stream(handler), handler.groupId(), record.getId());
        } catch (Exception e) {
            log.warn("Message handling failed and remains pending: topic={} group={} id={}",
                    handler.topic(), handler.groupId(), record.getId(), e);
        }
    }

    private void deadLetter(MessageHandler handler, MapRecord<String, String, String> record,
                            long deliveries) {
        String originalStream = stream(handler);
        String key = record.getValue().getOrDefault("key", "");
        String payload = record.getValue().getOrDefault("payload", "");
        redis.add(originalStream + ".DLT", key, payload);
        redis.acknowledge(originalStream, handler.groupId(), record.getId());
        log.error("Message moved to Redis dead letter stream: topic={} group={} id={} deliveries={}",
                handler.topic(), handler.groupId(), record.getId(), deliveries);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String consumerName(MessageHandler handler) {
        return settings.consumerName() + "-" + handler.groupId();
    }

    private static String stream(MessageHandler handler) {
        return RedisStreamMessagePublisher.streamName(handler.topic());
    }

    private static void validateUniqueGroups(List<MessageHandler> handlers) {
        Set<String> seen = new HashSet<>();
        for (MessageHandler handler : handlers) {
            String id = handler.topic() + "\u0000" + handler.groupId();
            if (!seen.add(id)) {
                throw new IllegalStateException(
                        "Duplicate message handler for topic/group " + handler.topic() + "/" + handler.groupId());
            }
        }
    }
}
