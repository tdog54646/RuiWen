package com.tongji.counter.service.impl;

import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.UserCounterKeys;
import com.tongji.counter.service.CounterService;
import com.tongji.counter.service.UserCounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.relation.mapper.RelationMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * 用户维度计数服务实现。
 *
 * <p>职责：</p>
 * - 异步维护关注/粉丝/发文/获赞/获收藏计数（SDS）；
 * - 提供按需重建能力以纠偏异常；
 * - 重建过程聚合作者所有内容的获赞/获收藏总数。
 */
@Service
public class UserCounterServiceImpl implements UserCounterService {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> incrScript;
    private final DefaultRedisScript<Long> setFieldScript;
    private final KnowPostMapper knowPostMapper;
    private final CounterService counterService;
    private final RelationMapper relationMapper;

    public UserCounterServiceImpl(StringRedisTemplate redis,
                                  KnowPostMapper knowPostMapper,
                                  CounterService counterService,
                                  RelationMapper relationMapper) {
        this.redis = redis;
        this.knowPostMapper = knowPostMapper;
        this.counterService = counterService;
        this.relationMapper = relationMapper;
        this.incrScript = new DefaultRedisScript<>();
        this.incrScript.setResultType(Long.class);
        // 用户维度计数原子折叠（1 基坐标）
        this.incrScript.setScriptText(INCR_FIELD_LUA);
        this.setFieldScript = new DefaultRedisScript<>();
        this.setFieldScript.setResultType(Long.class);
        this.setFieldScript.setScriptText(SET_FIELD_LUA);
    }

    /** 增量更新关注数 */
    @Override
    public void incrementFollowings(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        redis.execute(incrScript, List.of(key), "5", "4", "1", String.valueOf(delta));
    }

    /** 增量更新粉丝数 */
    @Override
    public void incrementFollowers(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        redis.execute(incrScript, List.of(key), "5", "4", "2", String.valueOf(delta));
    }

    /** 增量更新发文数 */
    @Override
    public void incrementPosts(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        redis.execute(incrScript, List.of(key), "5", "4", "3", String.valueOf(delta));
    }

    /** 增量更新获赞数（作者维度） */
    @Override
    public void incrementLikesReceived(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        redis.execute(incrScript, List.of(key), "5", "4", "4", String.valueOf(delta));
    }

    /** 增量更新获收藏数（作者维度） */
    @Override
    public void incrementFavsReceived(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        redis.execute(incrScript, List.of(key), "5", "4", "5", String.valueOf(delta));
    }

    @Override
    public void syncRelationshipCounts(long fromUserId, long toUserId) {
        long followings = relationMapper.countFollowingActive(fromUserId);
        long followers = relationMapper.countFollowerActive(toUserId);
        redis.execute(setFieldScript, List.of(UserCounterKeys.sdsKey(fromUserId)),
                "5", "4", "1", String.valueOf(followings));
        redis.execute(setFieldScript, List.of(UserCounterKeys.sdsKey(toUserId)),
                "5", "4", "2", String.valueOf(followers));
    }

    /** 发布列表和待删除任务须来自同一个数据库快照，避免先排除已删文章再被清理任务扣除一次。 */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public void rebuildAllCounters(long userId) {
        if (knowPostMapper.lockCounterOwner(userId) == null
                || knowPostMapper.hasPendingPublishedDeletion(userId)) return;
        List<Long> ids = knowPostMapper.listMyPublishedIds(userId);
        List<String> keys = new ArrayList<>(1 + ids.size() * 3);
        keys.add(UserCounterKeys.sdsKey(userId));
        for (long id : ids) {
            String postId = Long.toString(id);
            keys.add(CounterKeys.sdsKey("knowpost", postId));
            keys.add(CounterKeys.userPendingKey("knowpost", postId));
            keys.add(CounterKeys.revisionKey("knowpost", postId));
        }
        Long result = redis.execute(REBUILD, keys,
                Integer.toString(relationMapper.countFollowingActive(userId)),
                Integer.toString(relationMapper.countFollowerActive(userId)));
        if (result != null && result < 0) {
            // 保留原作者快照和所有未结算增量，通过现有读取路径触发坏快照的后台修复。
            long invalid = ids.get(Math.toIntExact(-result - 1));
            counterService.getCounts("knowpost", Long.toString(invalid), List.of("like", "fav"));
        }
    }

    // 文章 SDS 已含待消费的增量。读取和清空 pending 必须原子完成，防止迟到消息重复入账。
    private static final DefaultRedisScript<Long> REBUILD = new DefaultRedisScript<>("""
            local likes, favorites = 0, 0
            local pending = {}
            for i = 2, #KEYS, 3 do
              local len = redis.call('STRLEN', KEYS[i])
              local changes = redis.call('HLEN', KEYS[i + 1])
              if len == 20 then
                local counts = redis.call('BITFIELD_RO', KEYS[i], 'GET', 'u32', '#1', 'GET', 'u32', '#2')
                likes = likes + counts[1]
                favorites = favorites + counts[2]
                if changes > 0 then pending[#pending + 1] = KEYS[i + 1] end
              elseif changes > 0 or redis.call('EXISTS', KEYS[i], KEYS[i + 2]) > 0 then
                return -((i - 2) / 3 + 1)
              end
            end
            redis.call('SET', KEYS[1], string.rep(string.char(0), 20))
            redis.call('BITFIELD', KEYS[1], 'OVERFLOW', 'SAT',
              'SET', 'u32', '#0', ARGV[1], 'SET', 'u32', '#1', ARGV[2],
              'SET', 'u32', '#2', (#KEYS - 1) / 3, 'SET', 'u32', '#3', math.min(likes, 4294967295),
              'SET', 'u32', '#4', math.min(favorites, 4294967295))
            for _, key in ipairs(pending) do redis.call('HDEL', key, 'like', 'fav') end
            return 1
            """, Long.class);

    private static final String INCR_FIELD_LUA = """
            
            local cntKey = KEYS[1]
            local schemaLen = tonumber(ARGV[1])
            local fieldSize = tonumber(ARGV[2])
            local idx = tonumber(ARGV[3])
            local delta = tonumber(ARGV[4])
            local function read32be(s, off)
              local b = {string.byte(s, off+1, off+4)}
              local n = 0
              for i=1,4 do n = n * 256 + b[i] end
              return n
            end
            local function write32be(n)
              local t = {}
              for i=4,1,-1 do t[i] = n % 256; n = math.floor(n/256) end
              return string.char(unpack(t))
            end
            local cnt = redis.call('GET', cntKey)
            if not cnt then cnt = string.rep(string.char(0), schemaLen * fieldSize) end
            local off = (idx - 1) * fieldSize
            local v = read32be(cnt, off) + delta
            if v < 0 then v = 0 end
            local seg = write32be(v)
            cnt = string.sub(cnt, 1, off) .. seg .. string.sub(cnt, off+fieldSize+1)
            redis.call('SET', cntKey, cnt)
            return 1
            """;

    private static final String SET_FIELD_LUA = """
            local cntKey = KEYS[1]
            local schemaLen = tonumber(ARGV[1])
            local fieldSize = tonumber(ARGV[2])
            local idx = tonumber(ARGV[3])
            local value = tonumber(ARGV[4])
            local function write32be(n)
              local t = {}
              for i=4,1,-1 do t[i] = n % 256; n = math.floor(n/256) end
              return string.char(unpack(t))
            end
            local cnt = redis.call('GET', cntKey)
            if not cnt or string.len(cnt) ~= schemaLen * fieldSize then
              cnt = string.rep(string.char(0), schemaLen * fieldSize)
            end
            local off = (idx - 1) * fieldSize
            local bounded = math.max(0, math.min(value, 4294967295))
            cnt = string.sub(cnt, 1, off) .. write32be(bounded) .. string.sub(cnt, off + fieldSize + 1)
            redis.call('SET', cntKey, cnt)
            return bounded
            """;
}
