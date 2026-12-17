package com.tongji.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.UserCounterKeys;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** 通过 Kafka 可靠、幂等地维护作者获赞/获收藏计数。 */
@Service
public class UserCounterChangedConsumer {

    private final ObjectMapper objectMapper;
    private final KnowPostMapper knowPostMapper;
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> applyScript;

    public UserCounterChangedConsumer(ObjectMapper objectMapper, KnowPostMapper knowPostMapper,
                                      StringRedisTemplate redis) {
        this.objectMapper = objectMapper;
        this.knowPostMapper = knowPostMapper;
        this.redis = redis;
        this.applyScript = new DefaultRedisScript<>();
        this.applyScript.setResultType(Long.class);
        this.applyScript.setScriptText(APPLY_LUA);
    }

    @KafkaListener(topics = CounterTopics.EVENTS, groupId = "user-counter-write")
    public void onMessage(String message, Acknowledgment ack) throws Exception {
        CounterEvent event = objectMapper.readValue(message, CounterEvent.class);
        if (!"knowpost".equals(event.getEntityType())
                || (!"like".equals(event.getMetric()) && !"fav".equals(event.getMetric()))) {
            ack.acknowledge();
            return;
        }
        long postId = Long.parseLong(event.getEntityId());
        KnowPost post = knowPostMapper.findById(postId);
        // 删除流程会按位图事实统一扣减；删除后到达的旧事件不能重新加回作者计数。
        if (post == null || post.getCreatorId() == null || "deleted".equals(post.getStatus())) {
            ack.acknowledge();
            return;
        }
        if (event.getDelta() != 1 && event.getDelta() != -1) {
            throw new IllegalArgumentException("用户计数事件增量非法");
        }
        String eventId = event.getEventId();
        if (eventId == null || eventId.isBlank()) {
            eventId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(message.getBytes(StandardCharsets.UTF_8)));
        }
        int fieldIndex = "like".equals(event.getMetric()) ? 3 : 4;
        redis.execute(applyScript, List.of(
                        UserCounterKeys.sdsKey(post.getCreatorId()),
                        "counter:user:dedup:" + eventId,
                        CounterKeys.revisionKey("knowpost", event.getEntityId()),
                        CounterKeys.userPendingKey("knowpost", event.getEntityId())),
                String.valueOf(fieldIndex), String.valueOf(event.getDelta()),
                String.valueOf(7 * 24 * 3600), event.getMetric(), event.isSnapshotApplied() ? "1" : "0");
        ack.acknowledge();
    }

    // 新事件只唤醒净增量结算。点赞与取消乱序、重复投递都不会按到达顺序重复加减。
    private static final String APPLY_LUA = """
            if redis.call('GET', KEYS[3]) == 'deleted' then return 0 end
            local delta = tonumber(ARGV[2])
            local snapshotApplied = ARGV[5] == '1'
            if snapshotApplied then
              local pending = redis.call('HGET', KEYS[4], ARGV[4])
              if not pending then return 0 end
              if not string.match(pending, '^%-?%d+$') then error('invalid pending delta') end
              delta = tonumber(pending)
            end
            local len = redis.call('STRLEN', KEYS[1])
            -- 缺失的作者快照由全量重建恢复，不能把一次互动写成完整作者统计。
            if snapshotApplied and len ~= 20 then return 0 end
            if not snapshotApplied and not redis.call('SET', KEYS[2], '1', 'EX', ARGV[3], 'NX') then
              return 0
            end
            if len ~= 20 then redis.call('SET', KEYS[1], string.rep(string.char(0), 20)) end
            local updated = redis.call('BITFIELD', KEYS[1], 'OVERFLOW', 'SAT',
                'INCRBY', 'u32', '#' .. ARGV[1], delta)
            if snapshotApplied then redis.call('HDEL', KEYS[4], ARGV[4]) end
            return updated[1]
            """;
}
