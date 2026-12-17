package com.tongji.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.cache.RedisKeyScanner;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.CounterSchema;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 兼容尚未切换至同步快照的历史计数事件。 */
@Service
public class CounterAggregationConsumer {

    private static final String PENDING = "counter:legacy:pending";
    private static final int BATCH_SIZE = 128;
    private boolean registeredLegacyBuckets;
    private static final long DEDUP_TTL_SECONDS = 7 * 24 * 3600L;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final RedisKeyScanner keyScanner;
    private final DefaultRedisScript<Long> aggregateScript;
    private final DefaultRedisScript<Long> drainScript;

    public CounterAggregationConsumer(ObjectMapper objectMapper, StringRedisTemplate redis,
                                      RedisKeyScanner keyScanner) {
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.keyScanner = keyScanner;
        this.aggregateScript = script(AGGREGATE_EVENT_LUA);
        this.drainScript = script(DRAIN_BUCKET_LUA);
    }

    @KafkaListener(topics = CounterTopics.EVENTS, groupId = "counter-agg")
    public void onMessage(String message, Acknowledgment ack) throws Exception {
        CounterEvent event = objectMapper.readValue(message, CounterEvent.class);
        validate(event);
        if (event.isSnapshotApplied()) {
            ack.acknowledge();
            return;
        }
        String eventId = event.getEventId();
        if (eventId == null || eventId.isBlank()) eventId = sha256(message);
        String aggKey = CounterKeys.aggKey(event.getEntityType(), event.getEntityId());
        String dedupKey = "counter:event:dedup:" + eventId;
        redis.execute(aggregateScript, List.of(aggKey, dedupKey,
                        CounterKeys.revisionKey(event.getEntityType(), event.getEntityId()), PENDING),
                String.valueOf(event.getIdx()), String.valueOf(event.getDelta()),
                String.valueOf(DEDUP_TTL_SECONDS));
        ack.acknowledge();
    }

    @Scheduled(fixedDelay = 1000L)
    public void flush() {
        // 仅在进程启动后补登记一次升级前已落桶的增量，后续由消费脚本原子登记。
        if (!registeredLegacyBuckets) {
            var buckets = new ArrayList<>(keyScanner.scan("agg:" + CounterSchema.SCHEMA_ID + ":*"));
            for (int i = 0; i < buckets.size(); i += BATCH_SIZE) {
                var batch = buckets.subList(i, Math.min(i + BATCH_SIZE, buckets.size()));
                redis.opsForSet().add(PENDING, batch.toArray(String[]::new));
            }
            registeredLegacyBuckets = true;
        }
        Set<String> keys = redis.opsForSet().distinctRandomMembers(PENDING, BATCH_SIZE);
        if (keys == null) return;
        for (String aggKey : keys) {
            String[] parts = aggKey.split(":", 4);
            if (parts.length != 4) continue;
            String cntKey = CounterKeys.sdsKey(parts[2], parts[3]);
            redis.execute(drainScript, List.of(aggKey, cntKey, CounterKeys.revisionKey(parts[2], parts[3]), PENDING),
                    Integer.toString(CounterSchema.SCHEMA_LEN), Integer.toString(CounterSchema.FIELD_SIZE));
        }
    }

    private void validate(CounterEvent event) {
        if (event == null || event.getEntityType() == null || event.getEntityType().isBlank()
                || event.getEntityId() == null || event.getEntityId().isBlank()
                || event.getIdx() < 0 || event.getIdx() >= CounterSchema.SCHEMA_LEN
                || (event.getDelta() != 1 && event.getDelta() != -1)) {
            throw new IllegalArgumentException("计数事件字段非法");
        }
    }

    private static DefaultRedisScript<Long> script(String source) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setResultType(Long.class);
        script.setScriptText(source);
        return script;
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static final String AGGREGATE_EVENT_LUA = """
            -- 旧事件已在位图中；该帖由同步写入/位图校准接管后不得再次累加。
            if redis.call('EXISTS', KEYS[3]) == 1 then return 0 end
            if redis.call('SETNX', KEYS[2], '1') == 0 then return 0 end
            redis.call('EXPIRE', KEYS[2], tonumber(ARGV[3]))
            redis.call('HINCRBY', KEYS[1], ARGV[1], tonumber(ARGV[2]))
            redis.call('SADD', KEYS[4], KEYS[1])
            return 1
            """;

    private static final String DRAIN_BUCKET_LUA = """
            if redis.call('EXISTS', KEYS[3]) == 0 and redis.call('EXISTS', KEYS[1]) == 1 then
              local fields = tonumber(ARGV[1])
              local size = fields * tonumber(ARGV[2])
              local deltas = {}
              for i = 0, fields - 1 do
                local raw = redis.call('HGET', KEYS[1], i)
                if raw then deltas[i] = assert(tonumber(raw), 'invalid counter delta') end
              end
              if redis.call('STRLEN', KEYS[2]) ~= size then
                redis.call('SET', KEYS[2], string.rep(string.char(0), size))
              end
              for i, delta in pairs(deltas) do
                redis.call('BITFIELD', KEYS[2], 'OVERFLOW', 'SAT', 'INCRBY', 'u32', '#' .. i, delta)
              end
            end
            redis.call('DEL', KEYS[1])
            redis.call('SREM', KEYS[4], KEYS[1])
            return 1
            """;
}
