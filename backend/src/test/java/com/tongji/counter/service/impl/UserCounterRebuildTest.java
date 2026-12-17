package com.tongji.counter.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.event.CounterEvent;
import com.tongji.counter.event.UserCounterChangedConsumer;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.UserCounterKeys;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.relation.mapper.RelationMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.support.Acknowledgment;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserCounterRebuildTest {
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final RelationMapper relations = mock(RelationMapper.class);
    private final CounterService counters = mock(CounterService.class);

    @Test
    void pendingDeletionSkipsRebuildAfterAuthorLock() {
        var redis = mock(StringRedisTemplate.class);
        when(posts.lockCounterOwner(7L)).thenReturn(7L);
        when(posts.hasPendingPublishedDeletion(7L)).thenReturn(true);

        new UserCounterServiceImpl(redis, posts, counters, relations).rebuildAllCounters(7L);

        var order = inOrder(posts);
        order.verify(posts).lockCounterOwner(7L);
        order.verify(posts).hasPendingPublishedDeletion(7L);
        verify(posts, never()).listMyPublishedIds(7L);
        verifyNoInteractions(redis, relations, counters);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "COUNTER_TEST_REDIS_PORT", matches = "[0-9]+")
    void rebuildIncludesPendingChangesExactlyOnceAndPreservesThemOnInvalidSnapshot() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("COUNTER_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        long owner = ThreadLocalRandom.current().nextLong(1L << 58, 1L << 59);
        long id = owner + 1;
        String postId = Long.toString(id);
        String user = UserCounterKeys.sdsKey(owner);
        String snapshot = CounterKeys.sdsKey("knowpost", postId);
        String other = CounterKeys.sdsKey("knowpost", Long.toString(id + 1));
        String pending = CounterKeys.userPendingKey("knowpost", postId);
        var event = CounterEvent.of("knowpost", postId, "like", 1, 42L, 1);
        event.setSnapshotApplied(true);
        try {
            when(posts.lockCounterOwner(owner)).thenReturn(owner);
            when(posts.listMyPublishedIds(owner)).thenReturn(List.of(id, id + 1));
            when(posts.findById(id)).thenReturn(KnowPost.builder().id(id).creatorId(owner).status("published").build());
            when(relations.countFollowingActive(owner)).thenReturn(4);
            when(relations.countFollowerActive(owner)).thenReturn(5);
            var service = new UserCounterServiceImpl(redis, posts, counters, relations);
            write(redis, snapshot, 3, 2);
            write(redis, user, 1, 2);
            byte[] original = read(redis, user);
            redis.opsForHash().put(pending, "like", "1");
            redis.opsForHash().put(pending, "fav", "-1");
            for (String malformed : List.of("bad", "")) {
                redis.opsForValue().set(other, malformed);
                service.rebuildAllCounters(owner);
                assertArrayEquals(original, read(redis, user));
                assertEquals(2L, redis.opsForHash().size(pending));
            }
            verify(counters, times(2)).getCounts("knowpost", Long.toString(id + 1), List.of("like", "fav"));

            write(redis, other, 10, 7);
            service.rebuildAllCounters(owner);
            assertFalse(redis.hasKey(pending));
            byte[] expected = ByteBuffer.allocate(20).putInt(4).putInt(5).putInt(2).putInt(13).putInt(9).array();
            assertArrayEquals(expected, read(redis, user));

            var json = new ObjectMapper();
            new UserCounterChangedConsumer(json, posts, redis)
                    .onMessage(json.writeValueAsString(event), mock(Acknowledgment.class));
            assertArrayEquals(expected, read(redis, user));
            assertFalse(redis.hasKey(pending));
        } finally {
            redis.delete(List.of(user, snapshot, other, pending, "counter:user:dedup:" + event.getEventId()));
            factory.destroy();
        }
    }

    private static void write(StringRedisTemplate redis, String key, int likes, int favorites) {
        byte[] data = ByteBuffer.allocate(20).putInt(4, likes).putInt(8, favorites).array();
        redis.execute((RedisCallback<Boolean>) c -> c.stringCommands().set(key.getBytes(StandardCharsets.UTF_8), data));
    }

    private static byte[] read(StringRedisTemplate redis, String key) {
        return redis.execute((RedisCallback<byte[]>) c -> c.stringCommands().get(key.getBytes(StandardCharsets.UTF_8)));
    }
}
