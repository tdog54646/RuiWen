package com.tongji.messaging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Tunable Redis Streams worker limits and recovery intervals. */
@Component
@ConditionalOnProperty(name = "messaging.backend", havingValue = "redis", matchIfMissing = true)
public class RedisStreamSettings {

    private final String consumerName;
    private final String workerOwnerKey;
    private final int batchSize;
    private final long blockMs;
    private final long claimIdleMs;
    private final long retryBackoffMs;
    private final long maxRetryBackoffMs;
    private final int maxDeliveries;
    private final long shutdownTimeoutMs;

    public RedisStreamSettings(
            @Value("${messaging.redis.consumer-name:${HOSTNAME:ruiwen}}") String consumerName,
            @Value("${messaging.redis.worker-owner-key:${EVENT_REDIS_WORKER_OWNER_KEY:events:worker:owner}}")
            String workerOwnerKey,
            @Value("${messaging.redis.batch-size:20}") int batchSize,
            @Value("${messaging.redis.block-ms:1000}") long blockMs,
            @Value("${messaging.redis.claim-idle-ms:30000}") long claimIdleMs,
            @Value("${messaging.redis.retry-backoff-ms:250}") long retryBackoffMs,
            @Value("${messaging.redis.max-retry-backoff-ms:5000}") long maxRetryBackoffMs,
            @Value("${messaging.redis.max-deliveries:5}") int maxDeliveries,
            @Value("${messaging.redis.shutdown-timeout-ms:30000}") long shutdownTimeoutMs) {
        this.consumerName = requireText(consumerName, "consumerName");
        this.workerOwnerKey = requireText(workerOwnerKey, "workerOwnerKey");
        this.batchSize = positive(batchSize, "batchSize");
        this.blockMs = positive(blockMs, "blockMs");
        this.claimIdleMs = positive(claimIdleMs, "claimIdleMs");
        this.retryBackoffMs = positive(retryBackoffMs, "retryBackoffMs");
        this.maxRetryBackoffMs = positive(maxRetryBackoffMs, "maxRetryBackoffMs");
        this.maxDeliveries = positive(maxDeliveries, "maxDeliveries");
        this.shutdownTimeoutMs = positive(shutdownTimeoutMs, "shutdownTimeoutMs");
        if (maxRetryBackoffMs < retryBackoffMs) {
            throw new IllegalArgumentException("maxRetryBackoffMs must be >= retryBackoffMs");
        }
    }

    String consumerName() { return consumerName; }
    String workerOwnerKey() { return workerOwnerKey; }
    int batchSize() { return batchSize; }
    long blockMs() { return blockMs; }
    long claimIdleMs() { return claimIdleMs; }
    long retryBackoffMs() { return retryBackoffMs; }
    long maxRetryBackoffMs() { return maxRetryBackoffMs; }
    int maxDeliveries() { return maxDeliveries; }
    long shutdownTimeoutMs() { return shutdownTimeoutMs; }

    private static int positive(int value, String name) {
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    private static long positive(long value, String name) {
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
