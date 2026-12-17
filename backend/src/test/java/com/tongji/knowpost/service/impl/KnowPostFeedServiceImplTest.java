package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Cache;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.FeedContentPage;
import com.tongji.knowpost.model.KnowPostFeedRow;
import com.tongji.knowpost.service.FeedResponseAssembler;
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
    private final Cache<String, FeedContentPage> publicCache = Caffeine.newBuilder().build();
    private final Cache<String, FeedContentPage> mineCache = Caffeine.newBuilder().build();
    private KnowPostFeedServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call -> stored.get(call.getArgument(0, String.class)));
        doAnswer(call -> {
            stored.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));
        service = new KnowPostFeedServiceImpl(mapper, redis, json, new FeedResponseAssembler(counters),
                publicCache, mineCache, mock(HotKeyDetector.class));
    }

    private KnowPostFeedRow post(long id) {
        KnowPostFeedRow row = new KnowPostFeedRow();
        row.setId(id);
        row.setTitle("公开内容");
        row.setVisible("public");
        return row;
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
