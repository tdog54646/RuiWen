package com.tongji.knowpost.service;

import com.tongji.cache.RedisKeyScanner;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.UserCounterKeys;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 删除事务提交后由 Outbox 调用。版本检查保护 SCAN，删除标志防止重复扣减。 */
@Service
@RequiredArgsConstructor
public class PostCounterCleanup {
    private static final String TYPE = "knowpost";
    private final StringRedisTemplate redis;
    private final RedisKeyScanner scanner;

    /** 重试和乱序到达均以已提交的发文数为准，保留作者其余四项计数。 */
    public void syncPublishedCount(long creatorId, long count) {
        redis.execute(SYNC_POSTS, List.of(UserCounterKeys.sdsKey(creatorId)), String.valueOf(count));
    }

    private static final DefaultRedisScript<Long> SYNC_POSTS = new DefaultRedisScript<>("""
            if redis.call('STRLEN', KEYS[1]) ~= 20 then return 0 end
            redis.call('BITFIELD', KEYS[1], 'SET', 'u32', '#2', ARGV[1])
            return 1
            """, Long.class);

    public void remove(long postId, long creatorId, boolean wasPublished) {
        String id = Long.toString(postId);
        String revisionKey = CounterKeys.revisionKey(TYPE, id);
        String revision = redis.opsForValue().get(revisionKey);
        if ("deleted".equals(revision)) return;

        List<String> keys = new ArrayList<>(List.of(
                revisionKey, UserCounterKeys.sdsKey(creatorId), CounterKeys.userPendingKey(TYPE, id),
                CounterKeys.sdsKey(TYPE, id), CounterKeys.aggKey(TYPE, id), CounterKeys.shardsKey(TYPE, id)));
        appendShards(keys, "like", id);
        int lastLike = keys.size();
        appendShards(keys, "fav", id);
        Long result = redis.execute(REMOVE, keys, revision == null ? "" : revision,
                wasPublished ? "1" : "0", Integer.toString(lastLike));
        if (result == null || result < 0) {
            throw new IllegalStateException("计数版本已变化，需重试删除 postId=" + postId);
        }
    }

    private void appendShards(List<String> keys, String metric, String id) {
        String prefix = "bm:" + metric + ":" + TYPE + ":" + id + ":";
        Pattern shard = Pattern.compile(Pattern.quote(prefix) + "[0-9]+");
        scanner.scan(prefix + "*").stream().filter(shard.asMatchPredicate()).forEach(keys::add);
    }

    private static final DefaultRedisScript<Long> REMOVE = new DefaultRedisScript<>("""
            local revision = redis.call('GET', KEYS[1])
            if revision == 'deleted' then return 0 end
            if (revision or '') ~= ARGV[1] then return -1 end

            -- 所有校验和读取先完成，避免脚本中途报错留下部分写入。
            local user = redis.call('GET', KEYS[2])
            local function applied(metric, first, last)
              local pending = redis.call('HGET', KEYS[3], metric) or '0'
              if not string.match(pending, '^%-?%d+$') then error('invalid user pending delta') end
              local total = 0
              for i = first, last do total = total + redis.call('BITCOUNT', KEYS[i]) end
              return math.max(0, total - tonumber(pending))
            end
            local lastLike = tonumber(ARGV[3])
            local likes = applied('like', 7, lastLike)
            local favs = applied('fav', lastLike + 1, #KEYS)

            -- BITFIELD 按大端读写，#2 起依次是发文、获赞、获藏。不存在时保留按需重建语义。
            if user and #user ~= 20 then
              -- 非法快照不可扣减，也不能永久阻止删除任务完成。移除后由作者计数接口按事实重建。
              redis.call('DEL', KEYS[2])
            elseif user then
              redis.call('BITFIELD', KEYS[2], 'OVERFLOW', 'SAT',
                'INCRBY', 'u32', '#2', 0 - tonumber(ARGV[2]),
                'INCRBY', 'u32', '#3', 0 - likes,
                'INCRBY', 'u32', '#4', 0 - favs)
            end
            redis.call('SET', KEYS[1], 'deleted')
            for i = 3, #KEYS do redis.call('DEL', KEYS[i]) end
            return 1
            """, Long.class);
}
