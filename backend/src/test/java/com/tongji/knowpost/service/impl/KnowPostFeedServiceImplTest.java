package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Cache;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.FeedContentPage;
import com.tongji.knowpost.model.KnowPostFeedRow;
import com.tongji.knowpost.service.FeedCacheService;
import com.tongji.knowpost.service.FeedResponseAssembler;
import com.tongji.storage.OssStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowPostFeedServiceImplTest {

    private final KnowPostMapper mapper = mock(KnowPostMapper.class);
    private final CounterService counters = mock(CounterService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> stored = new HashMap<>();
    private final Map<String, String> versions = new HashMap<>();
    private final OssStorageService storage = mock(OssStorageService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final FeedResponseAssembler assembler = new FeedResponseAssembler(counters, storage);
    private final Cache<String, FeedContentPage> publicCache = Caffeine.newBuilder().build();
    private final Cache<String, FeedContentPage> mineCache = Caffeine.newBuilder().build();
    private KnowPostFeedServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call -> {
            String key = call.getArgument(0);
            return versions.getOrDefault(key, stored.get(key));
        });
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(call ->
                versions.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
        when(redis.delete(anyCollection())).thenAnswer(call -> {
            List<String> keys = call.getArgument(0);
            versions.keySet().removeAll(keys);
            return 1L;
        });
        doAnswer(call -> {
            stored.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));
        service = new KnowPostFeedServiceImpl(mapper, redis, json, assembler,
                new FeedCacheService(redis, publicCache, mineCache), mock(HotKeyDetector.class));
    }

    private KnowPostFeedRow post(long id) {
        KnowPostFeedRow row = new KnowPostFeedRow();
        row.setId(id);
        row.setTitle("公开内容");
        row.setVisible("public");
        return row;
    }

    @Test
    void lateDatabaseFillOnAnotherNodeCannotReviveRemovedPublicPost() {
        var writer = new FeedCacheService(redis, Caffeine.newBuilder().build(), Caffeine.newBuilder().build());
        when(mapper.listFeedPublic(21, 0)).thenAnswer(call -> {
            var oldRows = List.of(post(12));
            writer.invalidatePostNow(7L, 12L);
            return oldRows;
        }).thenReturn(List.of());

        service.getPublicFeed(1, 20, null);
        assertTrue(service.getPublicFeed(1, 20, null).items().isEmpty());
        publicCache.invalidateAll();
        assertTrue(service.getPublicFeed(1, 20, null).items().isEmpty());
        verify(mapper, times(2)).listFeedPublic(21, 0);
    }

    @Test
    void missedBroadcastDoesNotLeaveStalePublicProfileOrMineInLocalCache() {
        var writer = new FeedCacheService(redis, Caffeine.newBuilder().build(), Caffeine.newBuilder().build());
        when(redis.convertAndSend(anyString(), anyString())).thenThrow(new IllegalStateException("pubsub unavailable"));
        when(mapper.listUserPublicPublished(7L, 21, 0)).thenReturn(List.of(post(12))).thenReturn(List.of());
        when(mapper.listMyPublished(7L, 21, 0)).thenReturn(List.of(post(12))).thenReturn(List.of());
        assertEquals(1, service.getUserPublicPublished(7, 1, 20, null).items().size());
        assertEquals(1, service.getMyPublished(7, 1, 20).items().size());
        writer.invalidatePostNow(7L, 12L);
        assertTrue(service.getUserPublicPublished(7, 1, 20, null).items().isEmpty());
        assertTrue(service.getMyPublished(7, 1, 20).items().isEmpty());
    }

    @Test
    void signsPrivateCoversForEachOwnerResponseOnly() {
        var privatePost = post(12);
        privatePost.setVisible("private");
        privatePost.setImgUrls("[\"posts/12/images/private.jpg\"]");
        var publicPost = post(13);
        publicPost.setImgUrls("[\"origin/public.jpg\"]");
        when(mapper.listMyPublished(7L, 21, 0)).thenReturn(List.of(privatePost, publicPost));
        when(storage.privatePostImageReadUrl(12L, "posts/12/images/private.jpg"))
                .thenReturn("signed-1", "signed-2", "signed-3");

        var first = service.getMyPublished(7, 1, 20);
        assertEquals("signed-1", first.items().getFirst().coverImage());
        assertEquals("origin/public.jpg", first.items().getLast().coverImage());
        assertEquals("signed-2", service.getMyPublished(7, 1, 20).items().getFirst().coverImage());
        var cached = mineCache.asMap().values().iterator().next();
        assertEquals("posts/12/images/private.jpg", cached.items().getFirst().coverImage());
        assertTrue(stored.values().stream().noneMatch(value -> value.contains("signed-")));
        mineCache.invalidateAll();
        assertEquals("signed-3", service.getMyPublished(7, 1, 20).items().getFirst().coverImage());
        verify(mapper).listMyPublished(7L, 21, 0);
        assertEquals(1, assembler.assemble(cached, 8L, 7L).items().size());
        // 即使异常数据混入公开列表，访问者本人也只能在“我的发布”看到私密内容。
        when(mapper.listUserPublicPublished(7L, 21, 0)).thenReturn(List.of(privatePost, publicPost));
        var profile = service.getUserPublicPublished(7L, 1, 20, 7L);
        assertEquals(1, profile.items().size());
        assertEquals("13", profile.items().getFirst().id());
        verify(storage, times(3)).privatePostImageReadUrl(12L, "posts/12/images/private.jpg");
        verifyNoMoreInteractions(storage);
    }

    @Test
    void readsFreshTotalsAndViewerStateOnBothLocalAndRedisHits() throws Exception {
        when(mapper.listFeedPublic(3, 0)).thenReturn(List.of(post(12), post(13), post(14)));
        when(counters.getCountsBatch("knowpost", List.of("12", "13"), List.of("like", "fav")))
                .thenReturn(Map.of("12", Map.of("like", 23L, "fav", 6L)))
                .thenReturn(Map.of("12", Map.of("like", 24L, "fav", 7L)))
                .thenReturn(Map.of("13", Map.of("like", 14L, "fav", 5L)));
        when(counters.isLiked("knowpost", "12", 8L)).thenReturn(true);
        when(counters.isFaved("knowpost", "12", 9L)).thenReturn(true);

        var initial = service.getPublicFeed(1, 2, 8L);
        assertTrue(initial.hasMore());
        assertEquals(23L, initial.items().getFirst().likeCount());
        assertTrue(initial.items().getFirst().liked());
        assertFalse(initial.items().getFirst().faved());

        var localHit = service.getPublicFeed(1, 2, 9L).items().getFirst();
        assertEquals(24L, localHit.likeCount());
        assertEquals(7L, localHit.favoriteCount());
        assertFalse(localHit.liked());
        assertTrue(localHit.faved());

        publicCache.invalidateAll();
        var redisHit = service.getPublicFeed(1, 2, null).items();
        assertEquals(0L, redisHit.getFirst().likeCount());
        assertFalse(redisHit.getFirst().liked());
        assertFalse(redisHit.getFirst().faved());
        assertEquals(14L, redisHit.getLast().likeCount());
        assertEquals(5L, redisHit.getLast().favoriteCount());
        verify(mapper, times(1)).listFeedPublic(3, 0);
        assertEquals(1, stored.size());
        var cachedItem = json.readTree(stored.values().iterator().next()).get("items").get(0);
        assertEquals("12", cachedItem.get("id").asText());
        for (String field : List.of("likeCount", "favoriteCount", "liked", "faved")) {
            assertFalse(cachedItem.has(field), field);
        }
    }

    @Test
    void mineAndUserPagesRefreshWithoutContentInvalidation() {
        when(mapper.listMyPublished(7L, 21, 0)).thenReturn(List.of(post(12)));
        when(mapper.listUserPublicPublished(7L, 21, 0)).thenReturn(List.of(post(12)));
        when(counters.getCountsBatch("knowpost", List.of("12"), List.of("like", "fav")))
                .thenReturn(Map.of("12", Map.of("like", 2L)))
                .thenReturn(Map.of("12", Map.of("like", 3L)))
                .thenReturn(Map.of("12", Map.of("like", 4L)));
        assertEquals(2L, service.getMyPublished(7, 1, 20).items().getFirst().likeCount());
        assertEquals(3L, service.getUserPublicPublished(7, 1, 20, null).items().getFirst().likeCount());
        assertEquals(4L, service.getMyPublished(7, 1, 20).items().getFirst().likeCount());
        assertEquals(4L, service.getUserPublicPublished(7, 1, 20, 9L).items().getFirst().likeCount());
        verify(mapper).listMyPublished(7L, 21, 0);
        verify(mapper).listUserPublicPublished(7L, 21, 0);
    }

    @Test
    void emptyPageDoesNotRequestCounters() {
        when(mapper.listFeedPublic(21, 0)).thenReturn(List.of());
        assertTrue(service.getPublicFeed(1, 20, 8L).items().isEmpty());
        verifyNoInteractions(counters);
    }

    @Test
    void userPublicFeedUsesDatabaseVisibilityQueryBeforePagination() {
        when(mapper.listUserPublicPublished(7L, 21, 0)).thenReturn(List.of(post(12)));
        when(counters.getCountsBatch(eq("knowpost"), eq(List.of("12")), anyList()))
                .thenReturn(Map.of("12", Map.of("like", 2L, "fav", 1L)));

        var result = service.getUserPublicPublished(7L, 1, 20, null);

        assertEquals(1, result.items().size());
        assertEquals(2L, result.items().getFirst().likeCount());
        verify(mapper).listUserPublicPublished(7L, 21, 0);
        verify(mapper, never()).listMyPublished(anyLong(), anyInt(), anyInt());
        verify(mapper, never()).findDetailById(anyLong());
    }
}
