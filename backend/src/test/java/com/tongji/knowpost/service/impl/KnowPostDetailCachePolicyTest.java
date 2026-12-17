package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.auth.exception.BusinessException;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.knowpost.service.FeedCacheService;
import com.tongji.knowpost.service.PostCommitTasks;
import com.tongji.storage.OssStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KnowPostDetailCachePolicyTest {

    private static final String DETAIL_KEY = "knowpost:detail:42:v4:A";
    private final FeedCacheService cache = mock(FeedCacheService.class);
    private final PostCommitTasks tasks = mock(PostCommitTasks.class);
    private final ObjectMapper json = new ObjectMapper();
    private final KnowPostMapper mapper = mock(KnowPostMapper.class);
    private final CounterService counters = mock(CounterService.class);
    private final OssStorageService oss = mock(OssStorageService.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private KnowPostServiceImpl service;

    @BeforeEach
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(values);
        when(cache.detailVersion(42L)).thenReturn("A");
        service = new KnowPostServiceImpl(mapper, null, json, oss, cache,
                counters, redis, mock(HotKeyDetector.class), null, tasks);
    }

    @Test
    void aDetailReadCannotChangeObjectAccessEvenWhenTheDatabaseSnapshotIsOld() {
        var published = row("published", "public");
        published.setId(42L);
        published.setCreatorId(7L);
        when(mapper.findDetailById(42L)).thenReturn(published);
        when(oss.isConfigured()).thenReturn(true);
        service.getDetail(42L, null);
        verify(oss, never()).setPostAssetsAccess(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void anOssFailureNeverDeletesCounterFacts() {
        var post = KnowPost.builder().id(42L).creatorId(7L).status("published").build();
        when(mapper.lockById(42L)).thenReturn(post);
        when(mapper.softDelete(42L, 7L)).thenReturn(1);
        org.mockito.Mockito.doThrow(new IllegalStateException("OSS unavailable"))
                .when(tasks).changed(post);
        assertThrows(IllegalStateException.class, () -> service.delete(7L, 42L));
        verifyNoInteractions(counters);
    }

    @Test
    void staleReadCannotPopulateTheNewDetailVersion() throws Exception {
        var published = row("published", "public");
        published.setId(42L);
        published.setCreatorId(7L);
        var hidden = row("published", "private");
        hidden.setId(42L);
        hidden.setCreatorId(7L);
        when(mapper.findDetailById(42L)).thenReturn(published, hidden);
        when(cache.detailVersion(42L)).thenReturn("A", "B");
        service.getDetail(42L, null);
        var old = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(DETAIL_KEY), old.capture(), any(Duration.class));
        when(values.get(DETAIL_KEY)).thenReturn(old.getValue());
        assertThrows(BusinessException.class, () -> service.getDetail(42L, null));
        verify(values, never()).set(eq("knowpost:detail:42:v4:B"), any(), any(Duration.class));
    }

    @Test
    void onlyPublishedPublicPostsAreCacheable() {
        assertTrue(KnowPostServiceImpl.isPubliclyCacheable(row("published", "public")));
        assertFalse(KnowPostServiceImpl.isPubliclyCacheable(row("published", "private")));
        assertFalse(KnowPostServiceImpl.isPubliclyCacheable(row("draft", "public")));
        assertFalse(KnowPostServiceImpl.isPubliclyCacheable(row("deleted", "public")));
    }

    @Test
    void cachesOnlyContentAndRefreshesCountersOnEachRead() throws Exception {
        KnowPostDetailRow post = row("published", "public");
        post.setId(42L);
        post.setCreatorId(7L);
        post.setTitle("测试文章");
        when(mapper.findDetailById(42L)).thenReturn(post);
        when(counters.getCountsBatch("knowpost", List.of("42"), List.of("like", "fav")))
                .thenReturn(Map.of("42", Map.of("like", 23L, "fav", 6L)))
                .thenReturn(Map.of("42", Map.of("like", 24L, "fav", 7L)));
        when(counters.isLiked("knowpost", "42", 8L)).thenReturn(true);

        var first = service.getDetail(42L, 8L);
        assertEquals(23L, first.likeCount());
        assertEquals(6L, first.favoriteCount());
        assertTrue(first.liked());

        var cached = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(DETAIL_KEY), cached.capture(), any(Duration.class));
        var content = json.readTree(cached.getValue());
        for (String field : List.of("likeCount", "favoriteCount", "liked", "faved")) {
            assertFalse(content.has(field), field);
        }
        when(values.get(DETAIL_KEY)).thenReturn(cached.getValue());
        var second = service.getDetail(42L, null);
        assertEquals("测试文章", second.title());
        assertEquals(24L, second.likeCount());
        assertEquals(7L, second.favoriteCount());
        assertFalse(second.liked());
        verify(mapper).findDetailById(42L);
        verify(values, never()).get("feed:count:42");
    }

    @Test
    void readsFreshCountersAndViewerFlagsOnSecondCacheLookup() {
        when(values.get(DETAIL_KEY)).thenReturn(null, """
                {"id":"42","visible":"public"}
                """);
        when(counters.getCountsBatch("knowpost", List.of("42"), List.of("like", "fav")))
                .thenReturn(Map.of("42", Map.of("like", 14L, "fav", 5L)));
        when(counters.isFaved("knowpost", "42", 9L)).thenReturn(true);

        var result = service.getDetail(42L, 9L);

        assertEquals(14L, result.likeCount());
        assertEquals(5L, result.favoriteCount());
        assertFalse(result.liked());
        assertTrue(result.faved());
        verifyNoInteractions(mapper);
        verify(values, never()).get("feed:count:42");
    }

    @Test
    void missingSnapshotDoesNotTriggerARebuildWhileEventsAreInFlight() {
        when(values.get(DETAIL_KEY)).thenReturn("""
                {"id":"42","visible":"public"}
                """);
        when(counters.isLiked("knowpost", "42", 8L)).thenReturn(true);

        var result = service.getDetail(42L, 8L);

        assertTrue(result.liked());
        assertEquals(0L, result.likeCount());
        assertEquals(0L, result.favoriteCount());
        verify(counters, never()).getCounts(any(), any(), any());
    }

    @Test
    void checksVisibilityBeforeReadingCounters() {
        KnowPostDetailRow post = row("published", "private");
        post.setCreatorId(7L);
        when(mapper.findDetailById(42L)).thenReturn(post);

        assertThrows(BusinessException.class, () -> service.getDetail(42L, 8L));

        verifyNoInteractions(counters);
    }

    private static KnowPostDetailRow row(String status, String visible) {
        KnowPostDetailRow row = new KnowPostDetailRow();
        row.setStatus(status);
        row.setVisible(visible);
        return row;
    }
}
