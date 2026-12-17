package com.tongji.counter.event;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 计数事件模型。
 *
 * <p>用于描述一次状态变化导致的计数增量（如点赞 +1 / 取消点赞 -1），
 * 由生产者发送到 Kafka，供作者统计、排行以及旧版计数事件消费。</p>
 */
@Data
@NoArgsConstructor
public class CounterEvent {
    private String eventId;
    private String entityType;
    private String entityId;
    private String metric; // like | fav（指标名称）
    private int idx; // schema index（见 CounterSchema.NAME_TO_IDX）
    private long userId;
    private int delta; // +1 / -1
    private boolean snapshotApplied; // 旧消息缺少该字段，默认 false

    public CounterEvent(String entityType, String entityId, String metric, int idx, long userId, int delta) {
        this.eventId = java.util.UUID.randomUUID().toString();
        this.entityType = entityType;
        this.entityId = entityId;
        this.metric = metric;
        this.idx = idx;
        this.userId = userId;
        this.delta = delta;
    }

    public static CounterEvent of(String entityType, String entityId, String metric, int idx, long userId, int delta) {
        return new CounterEvent(entityType, entityId, metric, idx, userId, delta);
    }
}
