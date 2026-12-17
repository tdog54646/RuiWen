package com.tongji.knowpost.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.admin.mapper.AdminKnowPostMapper;
import com.tongji.admin.service.AdminKnowPostService;
import com.tongji.auth.exception.BusinessException;
import com.tongji.cache.RedisKeyScanner;
import com.tongji.counter.event.CounterEvent;
import com.tongji.counter.event.UserCounterChangedConsumer;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.UserCounterKeys;
import com.tongji.knowpost.id.SnowflakeIdGenerator;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.service.impl.KnowPostServiceImpl;
import com.tongji.relation.outbox.OutboxMapper;
import com.tongji.relation.outbox.OutboxService;
import com.tongji.storage.OssStorageService;
import com.tongji.storage.PostAssetService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅使用独立的本机 Redis 和 MySQL 8 空测试库 ruiwen_test（按部署 schema 建 users、know_posts、outbox）。 */
@EnabledIfEnvironmentVariable(named = "RUIWEN_TEST_MYSQL_PORT", matches = "[0-9]+")
@EnabledIfEnvironmentVariable(named = "COUNTER_TEST_REDIS_PORT", matches = "[0-9]+")
class PostLifecycleIntegrationTest {
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    private static JdbcTemplate jdbc;
    private static DataSourceTransactionManager tx;
    private static SqlSessionTemplate sql;

    private final long author = ThreadLocalRandom.current().nextLong(1L << 58, 1L << 59);
    private final String userKey = UserCounterKeys.sdsKey(author);
    private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
    private final ObjectMapper json = new ObjectMapper();
    private final PostAssetService assets = mock(PostAssetService.class);
    private final OssStorageService storage = mock(OssStorageService.class);
    private final CounterEvent like = CounterEvent.of("knowpost", "", "like", 1, 7L, 1);
    private PostCounterCleanup cleanup;
    private PostCommitTasks tasks;
    private KnowPostService posts;
    private KnowPostMapper mapper;
    private long post;

    @BeforeAll
    static void connect() throws Exception {
        String port = System.getenv("RUIWEN_TEST_MYSQL_PORT");
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + port + "/ruiwen_test?useSSL=false", "root", "");
        jdbc = new JdbcTemplate(source);
        tx = new DataSourceTransactionManager(source);
        var sessions = new SqlSessionFactoryBean();
        sessions.setDataSource(source);
        sessions.setMapperLocations(new ClassPathResource("mapper/KnowPostMapper.xml"),
                new ClassPathResource("mapper/AdminKnowPostMapper.xml"), new ClassPathResource("mapper/OutboxMapper.xml"));
        sql = new SqlSessionTemplate(sessions.getObject());
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("COUNTER_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void disconnect() {
        if (factory != null) factory.destroy();
    }

    @SuppressWarnings("unchecked")
    private static <T> T transactional(T target) {
        var proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(tx);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        proxy.addAdvice(interceptor);
        return (T) proxy.getProxy();
    }

    @BeforeEach
    void createDraft() {
        mapper = sql.getMapper(KnowPostMapper.class);
        var outbox = new OutboxService(sql.getMapper(OutboxMapper.class), json);
        var cache = mock(FeedCacheService.class);
        cleanup = spy(new PostCounterCleanup(redis, new RedisKeyScanner(redis)));
        tasks = new PostCommitTasks(jdbc, tx, outbox, queue::add, mapper, assets, cleanup, cache);
        posts = transactional(new KnowPostServiceImpl(mapper, new SnowflakeIdGenerator(), json, storage, cache,
                null, redis, null, null, tasks));

        jdbc.update("INSERT INTO users (id,nickname) VALUES (?, 'test')", author);
        redis.execute((RedisCallback<Boolean>) c -> c.stringCommands().set(
                userKey.getBytes(StandardCharsets.UTF_8), counters(0, 7)));
        post = posts.createDraft(author);
        like.setEntityId(Long.toString(post));
    }

    private void confirmContent(long id) {
        String key = "posts/" + id + "/content.md";
        when(storage.validatePostContentObjectKey(key, id)).thenReturn(key);
        when(storage.originUrl(key)).thenReturn("https://example.org/" + key);
        posts.confirmContent(author, id, key, "etag", 4L, "hash");
        assertEquals(key, mapper.findById(id).getContentObjectKey());
    }

    private void publish() {
        confirmContent(post);
        posts.publish(author, post);
        assertEquals("published", mapper.findById(post).getStatus());
        assertTrue(queue.isEmpty());
        assertEquals(1, events("KnowPostInserted"));
        verify(assets).reconcileLocked(argThat(row -> "published".equals(row.getStatus())));
        assertEquals(0, events("PUBLISH"));
        assertCounts(1, 7);
    }

    @AfterEach
    void clearFixtures() {
        jdbc.update("DELETE FROM outbox WHERE aggregate_id IN (SELECT id FROM know_posts WHERE creator_id = ?)", author);
        jdbc.update("DELETE FROM know_posts WHERE creator_id = ?", author);
        jdbc.update("DELETE FROM users WHERE id = ?", author);
        redis.delete(List.of(userKey, bitmap(), CounterKeys.userPendingKey("knowpost", like.getEntityId()),
                CounterKeys.revisionKey("knowpost", like.getEntityId()), "counter:user:dedup:" + like.getEventId()));
    }

    @Test
    void emptyDraftCannotPublishOrEnqueueWork() {
        assertThrows(BusinessException.class, () -> posts.publish(author, post));
        assertEquals("draft", mapper.findById(post).getStatus());
        assertEquals(0, events("PUBLISH"));
        assertEquals(0, events("KnowPostInserted"));
        assertTrue(queue.isEmpty());
        assertCounts(0, 7);
    }

    @Test
    void delayedPublicGrantUsesPrivateRowAfterVisibilityChange() {
        confirmContent(post);
        doThrow(new IllegalStateException("OSS unavailable")).doNothing().when(assets).reconcileLocked(any());
        posts.publish(author, post);
        assertEquals(1, events("PUBLISH"));
        assertEquals(0, events("KnowPostInserted"));
        scheduleRetry();
        Runnable delayedGrant = queue.remove();
        posts.updateVisibility(author, post, "private");
        clearInvocations(assets);
        delayedGrant.run();
        verify(assets).reconcileLocked(argThat(row -> "private".equals(row.getVisible())));
        verify(assets, never()).reconcileLocked(argThat(row -> "public".equals(row.getVisible())));
        assertEquals(0, events("PUBLISH"));
        queue.remove().run();
    }

    @Test
    void earlierDeletionDoesNotUndoTheAuthorsNextPublication() {
        publish();
        posts.delete(author, post);
        Runnable delayedDelete = queue.remove();
        long next = posts.createDraft(author);
        confirmContent(next);
        posts.publish(author, next);
        assertEquals("published", mapper.findById(next).getStatus());
        assertCounts(1, 7);
        delayedDelete.run();
        assertEquals(0, events("DELETE_PUBLISHED"));
        assertEquals(1L, mapper.countMyPublished(author));
        assertCounts(1, 7);
    }

    @Test
    void failedRestrictionRollsBackDeletionAndSchedulesAccessRepairOnly() {
        publish();
        redis.opsForValue().setBit(bitmap(), 7, true);
        doThrow(new IllegalStateException("OSS failure")).when(assets).restrictBeforeCommit(any(), any());
        assertThrows(IllegalStateException.class, () -> posts.delete(author, post));
        assertEquals("published", mapper.findById(post).getStatus());
        assertEquals(0, events("KnowPostDeleted"));
        assertEquals(0, events("DELETE_PUBLISHED"));
        queue.remove().run();
        assertEquals(1, events("SYNC_ACCESS"));
        scheduleRetry();
        queue.remove().run();
        assertTrue(redis.hasKey(bitmap()));
        assertCounts(1, 7);
        assertEquals(0, events("SYNC_ACCESS"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retryAfterRedisWriteDoesNotDeductTwice(boolean admin) throws Exception {
        publish();
        var consumer = new UserCounterChangedConsumer(json, mapper, redis);
        like.setSnapshotApplied(true);
        redis.opsForValue().setBit(bitmap(), 7, true);
        redis.opsForHash().put(CounterKeys.userPendingKey("knowpost", like.getEntityId()), "like", "1");
        String event = json.writeValueAsString(like);
        consumer.onMessage(event, mock(Acknowledgment.class));
        assertCounts(1, 8);

        // 模拟 Redis 清理成功、任务尚未确认时中断。
        doThrow(new IllegalStateException("interrupted")).doCallRealMethod().when(cleanup).syncPublishedCount(author, 0);
        if (admin) transactional(new AdminKnowPostService(sql.getMapper(AdminKnowPostMapper.class), posts)).delete(post);
        else posts.delete(author, post);
        assertEquals("deleted", mapper.findById(post).getStatus());
        assertEquals(1, events("KnowPostDeleted"));
        assertTrue(redis.hasKey(bitmap()));
        queue.remove().run();
        assertEquals(1, events("DELETE_PUBLISHED"));
        assertFalse(redis.hasKey(bitmap()));
        assertCounts(0, 7);
        scheduleRetry();
        queue.remove().run();
        // 排除 dedup 命中，验证迟到消息不会给已删除文章重新计数。
        redis.delete("counter:user:dedup:" + like.getEventId());
        consumer.onMessage(event, mock(Acknowledgment.class));
        assertEquals(0, events("DELETE_PUBLISHED"));
        assertEquals(1, events("KnowPostDeleted"));
        assertCounts(0, 7);
    }

    private void scheduleRetry() {
        jdbc.update("UPDATE outbox SET created_at = NOW(3) - INTERVAL 1 MINUTE WHERE aggregate_id = ?", post);
        tasks.retry();
    }

    private int events(String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE aggregate_id = ? AND type = ?", Integer.class, post, type);
    }

    private String bitmap() {
        return CounterKeys.bitmapKey("like", "knowpost", like.getEntityId(), 0);
    }

    private byte[] counters(int posts, int likes) {
        return ByteBuffer.allocate(20).putInt(8, posts).putInt(12, likes).array();
    }

    private void assertCounts(int posts, int likes) {
        byte[] value = redis.execute((RedisCallback<byte[]>) c -> c.stringCommands().get(userKey.getBytes(StandardCharsets.UTF_8)));
        assertArrayEquals(counters(posts, likes), value);
    }
}
