package com.tongji.knowpost.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.cache.RedisKeyScanner;
import com.tongji.counter.event.CounterEvent;
import com.tongji.counter.event.UserCounterChangedConsumer;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.springframework.kafka.support.Acknowledgment;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.UserCounterKeys;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "COUNTER_TEST_REDIS_PORT", matches = "[0-9]+")
class PostCounterCleanupRedisTest {
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    private final long post = ThreadLocalRandom.current().nextLong(1L << 58, 1L << 59);
    private final long author = post + 1;
    private final String id = Long.toString(post);
    private final String user = UserCounterKeys.sdsKey(author);
    private final String revision = CounterKeys.revisionKey("knowpost", id);
    private final String pending = CounterKeys.userPendingKey("knowpost", id);
    private final String totals = CounterKeys.sdsKey("knowpost", id);
    private final String aggregate = CounterKeys.aggKey("knowpost", id);
    private final String shards = CounterKeys.shardsKey("knowpost", id);
    private final String like = CounterKeys.bitmapKey("like", "knowpost", id, 0);
    private final String like2 = CounterKeys.bitmapKey("like", "knowpost", id, 1024);
    private final String fav = CounterKeys.bitmapKey("fav", "knowpost", id, 3);
    private final String unrelated = like + ":other";
    private final PostCounterCleanup cleanup = new PostCounterCleanup(redis, new RedisKeyScanner(redis));

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("COUNTER_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @AfterEach
    void clearFixtures() {
        redis.delete(List.of(user, revision, pending, totals, aggregate, shards, like, like2, fav, unrelated));
    }

    @Test
    void lateDuplicateAndReorderedMessagesSettleOnlyOutstandingDeltas() throws Exception {
        var posts = mock(KnowPostMapper.class);
        when(posts.findById(post)).thenReturn(KnowPost.builder().id(post).creatorId(author).status("published").build());
        var json = new ObjectMapper();
        var consumer = new UserCounterChangedConsumer(json, posts, redis);
        var plus = CounterEvent.of("knowpost", id, "like", 1, 3L, 1);
        var minus = CounterEvent.of("knowpost", id, "like", 1, 3L, -1);
        plus.setSnapshotApplied(true);
        minus.setSnapshotApplied(true);
        var ack = mock(Acknowledgment.class);
        redis.opsForHash().put(pending, "like", "1");
        consumer.onMessage(json.writeValueAsString(plus), ack);
        assertFalse(redis.hasKey(user));
        assertEquals("1", redis.opsForHash().get(pending, "like"));
        redis.delete(pending);
        writeUser(1, 0, 1);
        // 已点赞又取消，净值为零。取消先送达时不能留下虚假的 +1。
        consumer.onMessage(json.writeValueAsString(minus), ack);
        consumer.onMessage(json.writeValueAsString(plus), ack);
        assertArrayEquals(userBytes(1, 0, 1), readUser());
        redis.opsForHash().put(pending, "like", "2");
        consumer.onMessage(json.writeValueAsString(plus), ack);
        consumer.onMessage(json.writeValueAsString(plus), ack);
        assertArrayEquals(userBytes(1, 2, 1), readUser());
        assertFalse(redis.hasKey(pending));
        redis.opsForValue().set(revision, "deleted");
        redis.opsForHash().put(pending, "like", "1");
        consumer.onMessage(json.writeValueAsString(plus), ack);
        assertArrayEquals(userBytes(1, 2, 1), readUser());
        verify(ack, times(6)).acknowledge();
    }

    @Test
    void decrementsOnlyAppliedDeltasAndOnlyOnce() {
        writeUser(4, 256, 300);
        redis.opsForValue().set(revision, "25");
        redis.opsForValue().set(totals, "stale");
        redis.opsForHash().put(aggregate, "1", "8");
        redis.opsForSet().add(shards, like);
        redis.opsForValue().setBit(like, 3, true);
        redis.opsForValue().setBit(like2, 17, true);
        redis.opsForValue().setBit(fav, 5, true);
        redis.opsForHash().put(pending, "like", "1");
        redis.opsForHash().put(pending, "fav", "-1");
        redis.opsForValue().set(unrelated, "keep");

        cleanup.remove(post, author, true);
        cleanup.remove(post, author, true);

        assertArrayEquals(userBytes(3, 255, 298), readUser());
        assertEquals("deleted", redis.opsForValue().get(revision));
        assertEquals("keep", redis.opsForValue().get(unrelated));
        assertEquals(0L, redis.countExistingKeys(List.of(pending, totals, aggregate, shards, like, like2, fav)));
    }

    @Test
    void deletingDraftDoesNotDecrementPostsOrAddPendingLikes() {
        writeUser(2, 3, 4);
        redis.opsForHash().put(pending, "like", "1");
        cleanup.remove(post, author, false);
        assertArrayEquals(userBytes(2, 3, 4), readUser());
        assertEquals("deleted", redis.opsForValue().get(revision));
    }

    @Test
    void rejectsRevisionChangeDuringScanAndAllowsRetryWithoutUnderflow() {
        writeUser(0, 0, 0);
        RedisKeyScanner concurrentScan = new RedisKeyScanner(redis) {
            @Override public Set<String> scan(String pattern) {
                var result = super.scan(pattern);
                redis.opsForValue().setBit(like, 7, true);
                redis.opsForValue().set(revision, "1");
                return result;
            }
        };
        var raced = new PostCounterCleanup(redis, concurrentScan);
        assertThrows(IllegalStateException.class, () -> raced.remove(post, author, true));
        assertTrue(redis.hasKey(like));
        assertEquals("1", redis.opsForValue().get(revision));
        cleanup.remove(post, author, true);
        assertFalse(redis.hasKey(like));
        assertArrayEquals(userBytes(0, 0, 0), readUser());
    }

    @Test
    void invalidPendingDoesNotPartiallyApplyCleanup() {
        writeUser(3, 2, 1);
        redis.opsForValue().setBit(like, 7, true);
        redis.opsForHash().put(pending, "fav", "invalid");
        assertThrows(DataAccessException.class, () -> cleanup.remove(post, author, true));
        assertArrayEquals(userBytes(3, 2, 1), readUser());
        assertTrue(redis.hasKey(like));
        assertFalse(redis.hasKey(revision));
    }

    @Test
    void damagedUserSnapshotIsInvalidatedSoCleanupAndRebuildCanProceed() {
        redis.opsForValue().setBit(like, 7, true);
        redis.opsForValue().set(user, "bad");
        cleanup.remove(post, author, true);
        assertFalse(redis.hasKey(user));
        assertFalse(redis.hasKey(like));
        assertEquals("deleted", redis.opsForValue().get(revision));
    }

    @Test
    void keepsMissingUserCounterEligibleForRebuild() {
        cleanup.remove(post, author, true);
        assertFalse(redis.hasKey(user));
        assertEquals("deleted", redis.opsForValue().get(revision));
    }

    private byte[] userBytes(int posts, int likes, int favs) {
        return ByteBuffer.allocate(20).putInt(1234).putInt(5678).putInt(posts).putInt(likes).putInt(favs).array();
    }

    private void writeUser(int posts, int likes, int favs) {
        redis.execute((RedisCallback<Boolean>) c -> c.stringCommands().set(
                user.getBytes(StandardCharsets.UTF_8), userBytes(posts, likes, favs)));
    }

    private byte[] readUser() {
        return redis.execute((RedisCallback<byte[]>) c -> c.stringCommands().get(user.getBytes(StandardCharsets.UTF_8)));
    }
}
