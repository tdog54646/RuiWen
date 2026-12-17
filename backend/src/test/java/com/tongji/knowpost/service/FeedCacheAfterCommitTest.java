package com.tongji.knowpost.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.knowpost.listener.FeedPublicCacheRedisSubscriber;
import com.tongji.knowpost.model.FeedContentPage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FeedCacheAfterCommitTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final Cache<String, FeedContentPage> publicCache = Caffeine.newBuilder().build();
    private final Cache<String, FeedContentPage> mineCache = Caffeine.newBuilder().build();
    private final FeedCacheService service = new FeedCacheService(redis, publicCache, mineCache);
    private final FeedContentPage page = new FeedContentPage(List.of(), 1, 20, false);

    @Test
    void invalidationRunsOnlyAfterSuccessfulCommit() {
        publicCache.put("feed:public:20:1:v4:old", page);
        mineCache.put("feed:mine:7:all:20:1:v4:old", page);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            service.invalidatePostAfterCommit(7L, 12L);
            assertNotNull(publicCache.getIfPresent("feed:public:20:1:v4:old"));
            assertNotNull(mineCache.getIfPresent("feed:mine:7:all:20:1:v4:old"));
            verifyNoInteractions(redis);

            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(synchronization -> synchronization.afterCommit());
            assertNull(publicCache.getIfPresent("feed:public:20:1:v4:old"));
            assertNull(mineCache.getIfPresent("feed:mine:7:all:20:1:v4:old"));
            verify(redis).delete(List.of("feed:version:public", "feed:version:mine:7", "knowpost:version:detail:12"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void subscriberEvictsPublicAndOnlyTheAffectedAuthorsPagesWithoutRepublishing() {
        service.invalidatePostNow(7L, 12L);
        var payload = ArgumentCaptor.forClass(String.class);
        verify(redis).convertAndSend(eq(FeedCacheService.PUBLIC_FEED_CACHE_INVALIDATE_CHANNEL), payload.capture());

        StringRedisTemplate remoteRedis = mock(StringRedisTemplate.class);
        var subscriber = new FeedPublicCacheRedisSubscriber(new FeedCacheService(remoteRedis, publicCache, mineCache));
        publicCache.put("feed:public:20:1:v4:old", page);
        mineCache.put("feed:mine:7:all:20:1:v4:old", page);
        mineCache.put("feed:mine:7:public:20:1:v4:old", page);
        mineCache.put("feed:mine:70:public:20:1:v4:old", page);
        Message message = mock(Message.class);
        when(message.getBody()).thenReturn(payload.getValue().getBytes(StandardCharsets.UTF_8));
        subscriber.onMessage(message, null);

        assertTrue(publicCache.asMap().isEmpty());
        assertEquals(Map.of("feed:mine:70:public:20:1:v4:old", page), mineCache.asMap());
        verifyNoInteractions(remoteRedis);
    }

    @Test
    @SuppressWarnings("unchecked")
    void detailVersionsAreNeverReusedAfterEvictionOrInvalidation() {
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        Map<String, String> versions = new HashMap<>();
        when(values.get(anyString())).thenAnswer(call -> versions.get(call.getArgument(0, String.class)));
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(call ->
                versions.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
        when(redis.delete(anyCollection())).thenAnswer(call -> {
            List<String> keys = call.getArgument(0);
            versions.keySet().removeAll(keys);
            return 1L;
        });

        String before = service.detailVersion(12L);
        assertEquals("knowpost:detail:12:v4:" + before, FeedCacheService.detailKey(12L, before));
        assertEquals(before, service.detailVersion(12L));
        versions.clear();
        String afterEviction = service.detailVersion(12L);
        assertNotEquals(before, afterEviction);
        String other = service.detailVersion(13L);
        service.invalidatePostNow(7L, 12L);
        assertNotEquals(afterEviction, service.detailVersion(12L));
        assertEquals(other, service.detailVersion(13L));
    }
}
