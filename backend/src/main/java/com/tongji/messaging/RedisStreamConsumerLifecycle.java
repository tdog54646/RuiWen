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
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs one bounded Redis Streams worker per application consumer group.
 *
 * <p>Phase 1 deliberately permits one active worker process. The non-expiring Redis owner key
 * fails closed after a crash: an operator must verify the old process is dead before deleting the
 * key. This avoids an expiring lease allowing an unfenced, paused handler to overlap a replacement
 * process.</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "messaging.backend", havingValue = "redis", matchIfMissing = true)
public class RedisStreamConsumerLifecycle implements SmartLifecycle {

    private final EventRedisClient redis;
    private final List<MessageHandler> handlers;
    private final RedisStreamSettings settings;
    private volatile boolean running;
    private volatile ExecutorService executor;
    private volatile String ownerToken;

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
        String token = settings.consumerName() + "-" + UUID.randomUUID();
        if (!redis.acquireWorkerOwnership(settings.workerOwnerKey(), token)) {
            throw new IllegalStateException(
                    "A Redis Streams worker process is already active; " +
                            "only one active process is supported in this migration phase");
        }
        ownerToken = token;
        try {
            AtomicInteger sequence = new AtomicInteger();
            executor = Executors.newFixedThreadPool(Math.max(1, handlers.size()), runnable -> {
                Thread thread = new Thread(runnable,
                        "redis-stream-consumer-" + sequence.incrementAndGet());
                thread.setDaemon(false);
                return thread;
            });
            running = true;
            for (MessageHandler handler : handlers) {
                executor.submit(() -> run(handler));
            }
        } catch (RuntimeException | Error e) {
            running = false;
            ExecutorService current = executor;
            if (stopWorkers(current)) {
                executor = null;
                releaseOwnership(token);
            } else {
                executor = current;
                log.error("Retaining Redis Streams ownership key {} after worker startup failure",
                        settings.workerOwnerKey());
            }
            throw e;
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        ExecutorService current = executor;
        boolean terminated = stopWorkers(current);
        if (terminated) {
            executor = null;
            releaseOwnership(ownerToken);
        } else {
            executor = current;
            log.error("Retaining Redis Streams ownership key {} because a worker may still be active",
                    settings.workerOwnerKey());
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
                if (recoverOldestPending(handler)) {
                    backoffMs = settings.retryBackoffMs();
                    continue;
                }
                if (!running) break;
                for (MapRecord<String, String, String> record : redis.readNew(
                        stream(handler), handler.groupId(), consumerName(handler),
                        settings.batchSize(), Duration.ofMillis(settings.blockMs()))) {
                    if (!running || !process(handler, record)) break;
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

    private boolean recoverOldestPending(MessageHandler handler) {
        String stream = stream(handler);
        var pendingMessages = redis.pending(stream, handler.groupId(), 1);
        var iterator = pendingMessages.iterator();
        if (!iterator.hasNext()) return false;

        PendingMessage pending = iterator.next();
        Duration claimIdle = Duration.ofMillis(settings.claimIdleMs());
        if (!running) return true;
        if (pending.getElapsedTimeSinceLastDelivery().compareTo(claimIdle) < 0) {
            sleep(Math.min(settings.retryBackoffMs(), settings.claimIdleMs()));
            return true;
        }
        List<MapRecord<String, String, String>> claimed = redis.claim(
                stream, handler.groupId(), consumerName(handler), claimIdle, pending.getId());
        if (claimed.isEmpty()) {
            sleep(settings.retryBackoffMs());
            return true;
        }
        MapRecord<String, String, String> record = claimed.getFirst();
        if (pending.getTotalDeliveryCount() >= settings.maxDeliveries()) {
            deadLetter(handler, record, pending.getTotalDeliveryCount());
        } else {
            process(handler, record);
        }
        return true;
    }

    private boolean process(MessageHandler handler, MapRecord<String, String, String> record) {
        String payload = record.getValue().get("payload");
        try {
            if (payload == null) {
                throw new IllegalArgumentException("Redis stream record has no payload field");
            }
            handler.handle(payload);
            redis.acknowledge(stream(handler), handler.groupId(), record.getId());
            return true;
        } catch (Exception e) {
            log.warn("Message handling failed and remains pending: topic={} group={} id={}",
                    handler.topic(), handler.groupId(), record.getId(), e);
            return false;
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

    private void releaseOwnership(String token) {
        if (token == null) return;
        if (!redis.releaseWorkerOwnership(settings.workerOwnerKey(), token)) {
            log.error("Redis Streams ownership key {} was not owned by this process during release",
                    settings.workerOwnerKey());
        }
        if (token.equals(ownerToken)) ownerToken = null;
    }

    private boolean stopWorkers(ExecutorService workers) {
        if (workers == null) return true;
        workers.shutdownNow();
        try {
            boolean terminated = workers.awaitTermination(
                    settings.shutdownTimeoutMs(), TimeUnit.MILLISECONDS);
            if (!terminated) {
                log.error("Redis stream consumers did not stop within {}ms",
                        settings.shutdownTimeoutMs());
            }
            return terminated;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Interrupted while stopping Redis stream consumers", e);
            return false;
        }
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
