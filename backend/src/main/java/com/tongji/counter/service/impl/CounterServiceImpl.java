package com.tongji.counter.service.impl;

import com.tongji.counter.event.CounterEvent;
import com.tongji.cache.RedisKeyScanner;
import com.tongji.counter.event.CounterEventProducer;
import com.tongji.counter.schema.BitmapShard;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.CounterSchema;
import com.tongji.counter.service.CounterService;
import org.redisson.api.RedissonClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 位图、SDS 和 Outbox 同步写入，读取只访问快照并提交异步校准。 */
@Service
public class CounterServiceImpl implements CounterService {

    private static final Logger log = LoggerFactory.getLogger(CounterServiceImpl.class);
    private static final int SNAPSHOT_BYTES = CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE;
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> toggleScript = new DefaultRedisScript<>(TOGGLE_LUA, Long.class);
    private final CounterEventProducer eventProducer;
    private final RedissonClient redisson;
    private final RedisKeyScanner keyScanner;
    private final CounterSnapshotReconciler reconciler;
    private final AtomicBoolean repairing = new AtomicBoolean();

    public CounterServiceImpl(StringRedisTemplate redis, CounterEventProducer eventProducer,
                              RedissonClient redisson, RedisKeyScanner keyScanner) {
        this.redis = redis;
        this.eventProducer = eventProducer;
        this.redisson = redisson;
        this.keyScanner = keyScanner;
        this.reconciler = new CounterSnapshotReconciler(redis);
    }

    // 与 Kafka 补投、聚合定时任务隔离。每实例至多一个工作线程，集群锁限制并行扫描。
    @Scheduled(fixedDelayString = "${counter.rebuild.delay-ms:1000}")
    public void scheduleRepair() {
        if (!reconciler.hasPending() || !repairing.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                var lock = redisson.getLock("lock:cnt:repair");
                if (!lock.tryLock()) return;
                try {
                    repairPending();
                } finally {
                    lock.unlock();
                }
            } catch (RuntimeException e) {
                log.warn("Counter snapshot repair deferred", e);
            } finally {
                repairing.set(false);
            }
        });
    }

    void repairPending() {
        reconciler.repairPending();
    }

    @Override
    public boolean like(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "like", CounterSchema.IDX_LIKE, true);
    }

    /**
     * 取消点赞：位图原子清零，仅当状态从已点赞→未点赞时返回 true。
     * 产出增量事件（delta=-1）。
     */
    @Override
    public boolean unlike(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "like", CounterSchema.IDX_LIKE, false);
    }

    /**
     * 收藏：位图原子置位，并产出增量事件（delta=+1）。
     */
    @Override
    public boolean fav(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "fav", CounterSchema.IDX_FAV, true);
    }

    /**
     * 取消收藏：位图原子清零，并产出增量事件（delta=-1）。
     */
    @Override
    public boolean unfav(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "fav", CounterSchema.IDX_FAV, false);
    }

    /**
     * 位图状态切换：仅在状态变化时返回成功，并产出增量事件。
     * @param etype 实体类型
     * @param eid 实体 ID
     * @param uid 用户 ID
     * @param metric 指标名称（like/fav）
     * @param idx 指标索引（用于 SDS 固定结构定位）
     * @param add 是否置位（true=添加，false=移除）
     */
    private boolean toggle(String etype, String eid, long uid, String metric, int idx, boolean add) {
        // 固定分片定位：按用户ID映射到 chunk 与分片内 bit 偏移，避免单键膨胀与热点
        long chunk = BitmapShard.chunkOf(uid);
        // 分片内位偏移
        long bit = BitmapShard.bitOf(uid);
        String bmKey = CounterKeys.bitmapKey(metric, etype, eid, chunk);
        CounterEvent event = CounterEvent.of(etype, eid, metric, idx, uid, add ? 1 : -1);
        event.setSnapshotApplied(true);
        String payload = eventProducer.serialize(event);
        List<String> keys = List.of(bmKey, CounterEventProducer.OUTBOX_KEY,
                CounterKeys.sdsKey(etype, eid), CounterKeys.revisionKey(etype, eid),
                CounterKeys.shardsKey(etype, eid), CounterKeys.userPendingKey(etype, eid));
        Long changed = redis.execute(toggleScript, keys, Long.toString(bit), add ? "1" : "0",
                event.getEventId(), payload, Integer.toString(idx), Integer.toString(SNAPSHOT_BYTES), metric);
        boolean ok = changed != null && changed > 0;
        if (ok) {
            if (changed == 2L) reconciler.afterFirstWrite(etype, eid);
            try {
                eventProducer.publish(event);
                redis.opsForHash().delete(CounterEventProducer.OUTBOX_KEY, event.getEventId());
            } catch (RuntimeException publishError) {
                // 位图与 Redis Outbox 已原子持久化，后台 relay 会继续补投，不能回滚事实位。
                log.warn("Counter event queued for relay, eventId={}", event.getEventId(), publishError);
            }
        }
        return ok;
    }

    @Override
    public Map<String, Long> getCounts(String entityType, String entityId, List<String> metrics) {
        return getCountsBatch(entityType, List.of(entityId), metrics).getOrDefault(entityId, Map.of());
    }

    /**
     * 批量获取实体计数（管道批量 GET 降低 RTT）。
     * 缺失或结构异常（长度不符）时按零返回，保证接口稳定。
     * @param entityType 实体类型
     * @param entityIds 实体ID列表
     * @param metrics 指标名列表
     * @return 每个实体的指标计数映射
     */
    @Override
    public Map<String, Map<String, Long>> getCountsBatch(String entityType, List<String> entityIds, List<String> metrics) {
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        if (entityIds == null || entityIds.isEmpty() || metrics == null || metrics.isEmpty()) {
            return out;
        }

        List<String> keys = new ArrayList<>(entityIds.size());
        for (String eid : entityIds) {
            keys.add(CounterKeys.sdsKey(entityType, eid));
        }

        // SDS 存储二进制计数，显式保留原始字节，避免 StringRedisTemplate 将结果解码成字符串。
        List<Object> raws = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (String k : keys) {
                connection.stringCommands().get(k.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        }, RedisSerializer.byteArray());

        for (int i = 0; i < entityIds.size(); i++) {
            String eid = entityIds.get(i);
            Object rawObj = i < raws.size() ? raws.get(i) : null;
            byte[] raw = (rawObj instanceof byte[]) ? (byte[]) rawObj : null;

            Map<String, Long> m = new LinkedHashMap<>();
            boolean invalid = raw == null || raw.length != SNAPSHOT_BYTES;
            reconciler.request(entityType, eid, invalid);
            if (!invalid) {
                for (String name : metrics) {
                    Integer idx = CounterSchema.NAME_TO_IDX.get(name);
                    if (idx == null) continue;
                    int off = idx * CounterSchema.FIELD_SIZE;
                    long val = readInt32BE(raw, off);
                    m.put(name, val);
                }
            } else {
                for (String name : metrics) {
                    m.put(name, 0L); // 缺失或异常结构时补零，避免接口失败与重建风暴
                }
            }
            out.put(eid, m);
        }
        return out;
    }

    /**
     * 清除实体的全部计数数据（位图分片事实层、SDS 快照、聚合桶），并返回清除前的 like/fav 计数。
     * 用于实体被删除时回收计数事实，避免后续基于位图的重建把已删实体的点赞/收藏误计入。
     * @return 清除前的计数（key: like/fav），用于上游扣减作者维度计数
     */
    @Override
    public Map<String, Long> clearEntityCounts(String entityType, String entityId) {
        redis.opsForValue().set(CounterKeys.revisionKey(entityType, entityId), "deleted");
        // 先基于位图事实层读取最终的 like/fav（必须在删除位图之前读取），用于上游扣减作者维度计数
        long like = bitCountShardsPipelined("like", entityType, entityId);
        long fav = bitCountShardsPipelined("fav", entityType, entityId);
        // 清理该实体的全部计数 key：位图分片 / SDS 快照 / 聚合桶
        deleteBitmapShards("like", entityType, entityId);
        deleteBitmapShards("fav", entityType, entityId);
        redis.delete(List.of(CounterKeys.sdsKey(entityType, entityId), CounterKeys.aggKey(entityType, entityId),
                CounterKeys.shardsKey(entityType, entityId), CounterKeys.userPendingKey(entityType, entityId)));
        return Map.of("like", like, "fav", fav);
    }

    /**
     * 删除指定位图指标的所有分片键。
     */
    private void deleteBitmapShards(String metric, String etype, String eid) {
        Set<String> keys = keyScanner.scan(String.format("bm:%s:%s:%s:*", metric, etype, eid));
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    /**
     * 是否点赞判定：基于分片位图在分片内做位测试。
     * 毫秒级读取，不依赖计数快照。
     */
    @Override
    public boolean isLiked(String entityType, String entityId, long userId) {
        long chunk = BitmapShard.chunkOf(userId);
        long bit = BitmapShard.bitOf(userId);
        return getBit(CounterKeys.bitmapKey("like", entityType, entityId, chunk), bit);
    }

    /**
     * 是否收藏判定：同点赞，基于分片位图位测试。
     */
    @Override
    public boolean isFaved(String entityType, String entityId, long userId) {
        long chunk = BitmapShard.chunkOf(userId);
        long bit = BitmapShard.bitOf(userId);
        return getBit(CounterKeys.bitmapKey("fav", entityType, entityId, chunk), bit);
    }

    /**
     * 读取位图某偏移位（GETBIT）。
     * @param key 位图分片键
     * @param offset 分片内位偏移
     * @return 位是否为 1
     */
    private boolean getBit(String key, long offset) {
        Boolean bit = redis.execute((RedisCallback<Boolean>) connection ->
                connection.stringCommands().getBit(key.getBytes(StandardCharsets.UTF_8), offset));
        return Boolean.TRUE.equals(bit);
    }

    /**
     * 以大端序读取 32 位无符号整型。
     */
    private static long readInt32BE(byte[] buf, int off) {
        long n = 0;
        for (int i = 0; i < 4; i++) {
            n = (n << 8) | (buf[off + i] & 0xFFL);
        }
        return n;
    }

    private long bitCountShardsPipelined(String metric, String etype, String eid) {
        String pattern = String.format("bm:%s:%s:%s:*", metric, etype, eid);
        Set<String> keys = keyScanner.scan(pattern);
        if (keys.isEmpty()) return 0L;

        // 管道批量 BITCOUNT 汇总
        List<Object> res = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (String k : keys) {
                connection.stringCommands().bitCount(k.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        long sum = 0L;

        for (Object o : res) {
            if (o instanceof Number n) {
                sum += n.longValue();
            }
        }
        return sum;
    }

    // BITFIELD 的 u32 槽与 v1 的大端编码一致。返回 2 时需补登记历史位图或恢复缺失快照。
    private static final String TOGGLE_LUA = """
            local revision = redis.call('GET', KEYS[4])
            if revision == 'deleted' then return 0 end
            local bit = tonumber(ARGV[2])
            if redis.call('GETBIT', KEYS[1], ARGV[1]) == bit then return 0 end
            local delta = bit == 1 and 1 or -1
            local invalid = redis.call('STRLEN', KEYS[3]) ~= tonumber(ARGV[6])
            redis.call('SADD', KEYS[5], KEYS[1])
            if redis.call('HINCRBY', KEYS[6], ARGV[7], delta) == 0 then
              redis.call('HDEL', KEYS[6], ARGV[7])
            end
            redis.call('HSET', KEYS[2], ARGV[3], ARGV[4])
            redis.call('SETBIT', KEYS[1], ARGV[1], bit)
            if invalid then redis.call('SET', KEYS[3], string.rep(string.char(0), tonumber(ARGV[6]))) end
            redis.call('BITFIELD', KEYS[3], 'OVERFLOW', 'SAT', 'INCRBY', 'u32', '#' .. ARGV[5], delta)
            redis.call('SET', KEYS[4], ARGV[3])
            if not revision or invalid then return 2 end
            return 1
            """;
}
