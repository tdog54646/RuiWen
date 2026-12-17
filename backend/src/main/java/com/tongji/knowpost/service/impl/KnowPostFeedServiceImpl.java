package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.FeedContentPage;
import com.tongji.knowpost.model.KnowPostFeedRow;
import com.tongji.knowpost.service.FeedResponseAssembler;
import com.tongji.knowpost.service.KnowPostFeedService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/** 首页、我的发布和用户主页 Feed 的统一缓存/回源实现。 */
@Service
public class KnowPostFeedServiceImpl implements KnowPostFeedService {

    private static final Logger log = LoggerFactory.getLogger(KnowPostFeedServiceImpl.class);
    private static final int LAYOUT_VERSION = 3;
    private static final int MAX_PAGE_SIZE = 50;

    private final KnowPostMapper mapper;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final FeedResponseAssembler assembler;
    private final Cache<String, FeedContentPage> feedPublicCache;
    private final Cache<String, FeedContentPage> feedMineCache;
    private final HotKeyDetector hotKey;
    private final ConcurrentHashMap<String, Object> singleFlight = new ConcurrentHashMap<>();

    public KnowPostFeedServiceImpl(KnowPostMapper mapper,
                                   StringRedisTemplate redis,
                                   ObjectMapper objectMapper,
                                   FeedResponseAssembler assembler,
                                   @Qualifier("feedPublicCache") Cache<String, FeedContentPage> feedPublicCache,
                                   @Qualifier("feedMineCache") Cache<String, FeedContentPage> feedMineCache,
                                   HotKeyDetector hotKey) {
        this.mapper = mapper;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.assembler = assembler;
        this.feedPublicCache = feedPublicCache;
        this.feedMineCache = feedMineCache;
        this.hotKey = hotKey;
    }

    @Override
    public FeedPageResponse getPublicFeed(int page, int size, Long currentUserIdNullable) {
        PageBounds bounds = PageBounds.of(page, size);
        String key = "feed:public:" + bounds.size() + ":" + bounds.page() + ":v" + LAYOUT_VERSION;
        return loadPage(new FeedQuery(
                "public", key, bounds, currentUserIdNullable, false, 60, feedPublicCache,
                (limit, offset) -> mapper.listFeedPublic(limit, offset), true));
    }

    @Override
    public FeedPageResponse getMyPublished(long userId, int page, int size) {
        PageBounds bounds = PageBounds.of(page, size);
        String key = personalKey(userId, "all", bounds);
        return loadPage(new FeedQuery(
                "mine", key, bounds, userId, true, 30, feedMineCache,
                (limit, offset) -> mapper.listMyPublished(userId, limit, offset), false));
    }

    @Override
    public FeedPageResponse getUserPublicPublished(long userId, int page, int size, Long currentUserId) {
        PageBounds bounds = PageBounds.of(page, size);
        String key = personalKey(userId, "public", bounds);
        return loadPage(new FeedQuery(
                "user-public", key, bounds, currentUserId, true, 30, feedMineCache,
                (limit, offset) -> mapper.listUserPublicPublished(userId, limit, offset), false));
    }

    private FeedPageResponse loadPage(FeedQuery query) {
        return assembler.assemble(loadContent(query), query.viewerId());
    }

    private FeedContentPage loadContent(FeedQuery query) {
        FeedContentPage base = query.localCache().getIfPresent(query.key());
        if (base != null) {
            recordHit(query);
            return base;
        }

        base = readRedisPage(query.key());
        if (base != null) {
            query.localCache().put(query.key(), base);
            recordHit(query);
            return base;
        }

        Object lock = singleFlight.computeIfAbsent(query.key(), ignored -> new Object());
        try {
            synchronized (lock) {
                base = query.localCache().getIfPresent(query.key());
                if (base == null) base = readRedisPage(query.key());
                if (base == null) base = loadFromDatabase(query);
                query.localCache().put(query.key(), base);
                return base;
            }
        } finally {
            singleFlight.remove(query.key(), lock);
        }
    }

    private FeedContentPage loadFromDatabase(FeedQuery query) {
        int offset = (query.bounds().page() - 1) * query.bounds().size();
        List<KnowPostFeedRow> rows = query.loader().load(query.bounds().size() + 1, offset);
        boolean hasMore = rows.size() > query.bounds().size();
        if (hasMore) rows = new ArrayList<>(rows.subList(0, query.bounds().size()));

        List<FeedContentPage.Item> items = mapRowsToContent(rows, query.includeTop());
        FeedContentPage page = new FeedContentPage(
                items, query.bounds().page(), query.bounds().size(), hasMore);
        Duration ttl = Duration.ofSeconds(query.baseTtlSeconds()
                + ThreadLocalRandom.current().nextInt(Math.max(2, query.baseTtlSeconds() / 2)));
        writeRedisPage(query.key(), page, ttl);
        hotKey.record(query.key());
        log.info("feed.{} source=db key={} page={} size={} hasMore={}",
                query.scope(), query.key(), query.bounds().page(), query.bounds().size(), hasMore);
        return page;
    }

    private List<FeedContentPage.Item> mapRowsToContent(List<KnowPostFeedRow> rows, boolean includeTop) {
        List<FeedContentPage.Item> items = new ArrayList<>(rows.size());
        for (KnowPostFeedRow row : rows) {
            List<String> images = parseStringArray(row.getImgUrls());
            items.add(new FeedContentPage.Item(
                    String.valueOf(row.getId()), row.getTitle(), row.getDescription(),
                    images.isEmpty() ? null : images.getFirst(), parseStringArray(row.getTags()),
                    row.getAuthorAvatar(), row.getAuthorNickname(), row.getAuthorTagJson(),
                    includeTop ? row.getIsTop() : null, row.getVisible()));
        }
        return items;
    }

    private FeedContentPage readRedisPage(String key) {
        String cached = redis.opsForValue().get(key);
        if (cached == null) return null;
        try {
            FeedContentPage page = objectMapper.readValue(cached, FeedContentPage.class);
            if (page.items() == null || page.items().stream().anyMatch(item -> item == null || item.id() == null)) {
                redis.delete(key);
                return null;
            }
            return page;
        } catch (Exception e) {
            redis.delete(key);
            return null;
        }
    }

    private void writeRedisPage(String key, FeedContentPage page, Duration ttl) {
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(page), ttl);
        } catch (Exception e) {
            log.warn("feed cache serialization failed, key={}", key, e);
        }
    }

    private void recordHit(FeedQuery query) {
        hotKey.record(query.key());
        int target = query.publicPage()
                ? hotKey.ttlForPublic(query.baseTtlSeconds(), query.key())
                : hotKey.ttlForMine(query.baseTtlSeconds(), query.key());
        Long current = redis.getExpire(query.key());
        if (current != null && current >= 0 && current < target) {
            redis.expire(query.key(), Duration.ofSeconds(target));
        }
        log.info("feed.{} source=cache key={} page={} size={}",
                query.scope(), query.key(), query.bounds().page(), query.bounds().size());
    }

    private List<String> parseStringArray(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private String personalKey(long userId, String visibility, PageBounds bounds) {
        return "feed:mine:" + userId + ":" + visibility + ":" + bounds.size() + ":"
                + bounds.page() + ":v" + LAYOUT_VERSION;
    }

    @FunctionalInterface
    private interface RowLoader {
        List<KnowPostFeedRow> load(int limit, int offset);
    }

    private record FeedQuery(String scope, String key, PageBounds bounds, Long viewerId,
                             boolean includeTop, int baseTtlSeconds,
                             Cache<String, FeedContentPage> localCache,
                             RowLoader loader, boolean publicPage) {}

    private record PageBounds(int page, int size) {
        private static PageBounds of(int page, int size) {
            return new PageBounds(Math.max(1, page), Math.min(MAX_PAGE_SIZE, Math.max(1, size)));
        }
    }
}
