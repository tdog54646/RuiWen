package com.tongji.counter.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.CounterSchema;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * 只在后台核对位图。所有历史实体共用本批次的一次 SCAN；已登记分片的帖子只读分片索引。
 * 先读版本再统计，提交时若已有新互动或删除，放弃本轮结果，避免用过时计数覆盖并发写。
 */
final class CounterSnapshotReconciler {
    private static final int BATCH_SIZE = 128;
    private static final int MAX_PENDING = 4096;
    private static final int SHARD_BATCH = 256;
    private static final String INDEX_READY = "ready";

    private final StringRedisTemplate redis;
    private final Set<Entity> pending = new LinkedHashSet<>();
    private final Cache<Entity, Boolean> checked = Caffeine.newBuilder()
            .maximumSize(50_000).expireAfterWrite(Duration.ofMinutes(5)).build();

    private record Entity(String type, String id) {
        String revision() { return CounterKeys.revisionKey(type, id); }
        String index() { return CounterKeys.shardsKey(type, id); }
    }

    private static final class Probe {
        final Set<String> keys = new LinkedHashSet<>();
        final String revision;
        boolean indexed;
        long likes = -1;
        long favorites = -1;

        Probe(String revision) {
            this.revision = revision == null ? "" : revision;
        }

        void add(String key, long count) {
            if (key.startsWith("bm:like:")) likes = Math.max(0, likes) + count;
            if (key.startsWith("bm:fav:")) favorites = Math.max(0, favorites) + count;
        }
    }

    CounterSnapshotReconciler(StringRedisTemplate redis) {
        this.redis = redis;
    }

    // Boolean 标记上次是否找到分片。常规采样和“从未互动”均限频，已有分片但快照失效则立即排队。
    synchronized void request(String type, String id, boolean invalid) {
        Entity entity = new Entity(type, id);
        Boolean found = checked.getIfPresent(entity);
        if (found != null && (!invalid || !found)) return;
        if (pending.size() < MAX_PENDING) pending.add(entity);
    }

    synchronized void afterFirstWrite(String type, String id) {
        Entity entity = new Entity(type, id);
        checked.invalidate(entity);
        if (pending.size() < MAX_PENDING) pending.add(entity);
    }

    synchronized boolean hasPending() {
        return !pending.isEmpty();
    }

    private synchronized List<Entity> takeBatch() {
        List<Entity> batch = pending.stream().limit(BATCH_SIZE).toList();
        pending.removeAll(batch);
        return batch;
    }

    void repairPending() {
        List<Entity> batch = takeBatch();
        if (batch.isEmpty()) return;
        try {
            Map<Entity, Probe> probes = loadIndexes(batch);
            if (probes.values().stream().anyMatch(p -> !p.indexed)) discover(probes);
            count(probes.values());
            probes.forEach(this::commit);
        } catch (RuntimeException error) {
            batch.forEach(this::retry);
            throw error;
        }
    }

    private synchronized void retry(Entity entity) {
        if (pending.size() < MAX_PENDING) pending.add(entity);
    }

    private Map<Entity, Probe> loadIndexes(List<Entity> batch) {
        List<String> revisions = redis.opsForValue().multiGet(batch.stream().map(Entity::revision).toList());
        List<Object> indexes = redis.executePipelined((RedisCallback<Object>) c -> {
            for (Entity e : batch) c.setCommands().sMembers(e.index().getBytes(StandardCharsets.UTF_8));
            return null;
        });
        Map<Entity, Probe> result = new LinkedHashMap<>();
        for (int i = 0; i < batch.size(); i++) {
            Entity entity = batch.get(i);
            Probe probe = new Probe(revisions.get(i));
            if ("deleted".equals(probe.revision)) {
                checked.put(entity, false);
                continue;
            }
            Set<?> members = (Set<?>) indexes.get(i);
            probe.indexed = members.contains(INDEX_READY);
            if (probe.indexed) {
                for (Object member : members) {
                    if (!INDEX_READY.equals(member)) probe.keys.add((String) member);
                }
            }
            result.put(entity, probe);
        }
        return result;
    }

    private void discover(Map<Entity, Probe> probes) {
        var options = ScanOptions.scanOptions().match("bm:*").count(500).build();
        try (var cursor = redis.scan(options)) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                String[] parts = key.split(":", 5);
                if (parts.length != 5 || !CounterSchema.SUPPORTED_METRICS.contains(parts[1])) continue;
                Probe probe = probes.get(new Entity(parts[2], parts[3]));
                if (probe != null && !probe.indexed) probe.keys.add(key);
            }
        }
    }

    private void count(Collection<Probe> probes) {
        Map<String, Probe> buffer = new LinkedHashMap<>();
        for (Probe probe : probes) {
            for (String key : probe.keys) {
                buffer.put(key, probe);
                if (buffer.size() == SHARD_BATCH) countBuffer(buffer);
            }
        }
        if (!buffer.isEmpty()) countBuffer(buffer);
    }

    private void countBuffer(Map<String, Probe> buffer) {
        List<Object> counts = redis.executePipelined((RedisCallback<Object>) c -> {
            for (String key : buffer.keySet()) c.stringCommands().bitCount(key.getBytes(StandardCharsets.UTF_8));
            return null;
        });
        int i = 0;
        for (var entry : buffer.entrySet()) {
            entry.getValue().add(entry.getKey(), ((Number) counts.get(i++)).longValue());
        }
        buffer.clear();
    }

    private void commit(Entity entity, Probe probe) {
        if (probe.keys.isEmpty()) {
            // 仅有历史导入 SDS 或从未互动，不推断为 0，也不为任意查询创建永久 Redis 键。
            checked.put(entity, false);
            return;
        }
        List<String> keys = List.of(entity.revision(), CounterKeys.sdsKey(entity.type(), entity.id()),
                CounterKeys.aggKey(entity.type(), entity.id()), entity.index());
        // 分批登记，最后的 CAS 才标记 ready。统计中断不会把半成品索引作为事实依据。
        if (!probe.indexed) {
            var shards = new ArrayList<>(probe.keys);
            for (int i = 0; i < shards.size(); i += SHARD_BATCH) {
                var part = shards.subList(i, Math.min(i + SHARD_BATCH, shards.size()));
                redis.execute(REGISTER, List.of(entity.revision(), entity.index()), part.toArray());
            }
        }
        Long applied = redis.execute(REPAIR, keys, probe.revision, UUID.randomUUID().toString(),
                Long.toString(probe.likes), Long.toString(probe.favorites),
                Integer.toString(CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE));
        if (Long.valueOf(1).equals(applied)) checked.put(entity, true);
        else retry(entity);
    }

    private static final DefaultRedisScript<Long> REGISTER = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == 'deleted' then return 0 end
            return redis.call('SADD', KEYS[2], unpack(ARGV))
            """, Long.class);

    // -1 表示该指标没有位图依据，保留已有值。修复始终独立于前台请求的指标子集。
    private static final DefaultRedisScript<Long> REPAIR = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[1]) or ''
            if current == 'deleted' or current ~= ARGV[1] then return 0 end
            if redis.call('STRLEN', KEYS[2]) ~= tonumber(ARGV[5]) then
              redis.call('SET', KEYS[2], string.rep(string.char(0), tonumber(ARGV[5])))
            end
            for i=1,2 do
              local n = tonumber(ARGV[2+i])
              if n >= 0 then
                redis.call('BITFIELD', KEYS[2], 'SET', 'u32', '#' .. i, math.min(n, 4294967295))
              end
            end
            redis.call('SADD', KEYS[4], 'ready')
            redis.call('DEL', KEYS[3])
            redis.call('SET', KEYS[1], ARGV[2])
            return 1
            """, Long.class);
}
