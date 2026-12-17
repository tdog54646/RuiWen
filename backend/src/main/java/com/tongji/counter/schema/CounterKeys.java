package com.tongji.counter.schema;

/**
 * Redis Key 生成工具。
 */
public final class CounterKeys {
    private CounterKeys() {}

    public static String sdsKey(String entityType, String entityId) {
        return String.format("cnt:%s:%s:%s", CounterSchema.SCHEMA_ID, entityType, entityId); // 固定结构计数（SDS）键
    }

    public static String revisionKey(String entityType, String entityId) {
        return "cnt:rev:" + CounterSchema.SCHEMA_ID + ":" + entityType + ":" + entityId;
    }

    public static String shardsKey(String entityType, String entityId) {
        return "cnt:shards:" + CounterSchema.SCHEMA_ID + ":" + entityType + ":" + entityId;
    }

    public static String userPendingKey(String entityType, String entityId) {
        return "cnt:user:pending:" + entityType + ":" + entityId;
    }

    /**
     * 分片键：bm:{metric}:{etype}:{eid}:{chunk}
     * @param metric 指标名称
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param chunk 分片ID
     */
    public static String bitmapKey(String metric, String entityType, String entityId, long chunk) {
        return String.format("bm:%s:%s:%s:%d", metric, entityType, entityId, chunk); // 位图事实层（分片）
    }

    // 聚合增量持久化桶（Hash）：agg:{schema}:{etype}:{eid}
    public static String aggKey(String entityType, String entityId) {
        return String.format("agg:%s:%s:%s", CounterSchema.SCHEMA_ID, entityType, entityId); // 刷写前的增量存储桶
    }
}
