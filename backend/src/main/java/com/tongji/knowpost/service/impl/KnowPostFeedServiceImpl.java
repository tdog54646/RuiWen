package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.FeedContentPage;
import com.tongji.knowpost.model.KnowPostFeedRow;
import com.tongji.knowpost.service.FeedCacheService;
import com.tongji.knowpost.service.FeedResponseAssembler;
import com.tongji.knowpost.service.KnowPostFeedService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** 首页、我的发布和用户主页 Feed 的统一缓存/回源实现。 */
@Service
public class KnowPostFeedServiceImpl implements KnowPostFeedService {

    private static final Logger log = LoggerFactory.getLogger(KnowPostFeedServiceImpl.class);
    private static final int MAX_PAGE_SIZE = 50;

    private final KnowPostMapper mapper;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final FeedResponseAssembler assembler;
    private final FeedCacheService cache;
    private final HotKeyDetector hotKey;

    public KnowPostFeedServiceImpl(KnowPostMapper mapper,
                                   StringRedisTemplate redis,
                                   ObjectMapper objectMapper,
                                   FeedResponseAssembler assembler,
                                   FeedCacheService cache,
                                   HotKeyDetector hotKey) {
        this.mapper = mapper;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.assembler = assembler;
        this.cache = cache;
        this.hotKey = hotKey;
    }

    @Override
    public FeedPageResponse getPublicFeed(int page, int size, Long currentUserIdNullable) {
        return loadPage(new FeedQuery(Scope.PUBLIC, null, currentUserIdNullable, PageBounds.of(page, size),
                mapper::listFeedPublic));
    }

    @Override
    public FeedPageResponse getMyPublished(long userId, int page, int size) {
        return loadPage(new FeedQuery(Scope.MINE, userId, userId, PageBounds.of(page, size),
                (limit, offset) -> mapper.listMyPublished(userId, limit, offset)));
    }

    @Override
    public FeedPageResponse getUserPublicPublished(long userId, int page, int size, Long currentUserId) {
        return loadPage(new FeedQuery(Scope.USER_PUBLIC, userId, currentUserId, PageBounds.of(page, size),
                (limit, offset) -> mapper.listUserPublicPublished(userId, limit, offset)));
    }

    private FeedPageResponse loadPage(FeedQuery query) {
        String baseKey = query.baseKey();
        hotKey.record(baseKey);
        FeedContentPage content = cache.getPage(baseKey, query.authorId(), key -> {
            FeedContentPage cached = readRedisPage(key);
            return cached != null ? cached : loadFromDatabase(query, key);
        });
        Long mineOwnerId = query.scope() == Scope.MINE ? query.authorId() : null;
        return assembler.assemble(content, query.viewerId(), mineOwnerId);
    }

    private FeedContentPage loadFromDatabase(FeedQuery query, String key) {
        int offset = (query.bounds().page() - 1) * query.bounds().size();
        List<KnowPostFeedRow> rows = query.loader().load(query.bounds().size() + 1, offset);
        boolean hasMore = rows.size() > query.bounds().size();
        if (hasMore) rows = new ArrayList<>(rows.subList(0, query.bounds().size()));

        List<FeedContentPage.Item> items = mapRowsToContent(rows, query.scope() != Scope.PUBLIC);
        FeedContentPage page = new FeedContentPage(
                items, query.bounds().page(), query.bounds().size(), hasMore);
        // 仅在回源时按稳定键的热度设置 TTL，旧代次不会因反复命中而无限续期。
        boolean isPublic = query.scope() == Scope.PUBLIC;
        int baseTtl = isPublic ? 60 : 30;
        int targetTtl = isPublic ? hotKey.ttlForPublic(baseTtl, query.baseKey())
                : hotKey.ttlForMine(baseTtl, query.baseKey());
        int jitter = ThreadLocalRandom.current().nextInt(baseTtl / 2);
        writeRedisPage(key, page, Duration.ofSeconds(Math.max(targetTtl, baseTtl + jitter)));
        log.info("feed.{} source=db key={} page={} size={} hasMore={}",
                query.scope(), key, query.bounds().page(), query.bounds().size(), hasMore);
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

    private List<String> parseStringArray(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    @FunctionalInterface
    private interface RowLoader {
        List<KnowPostFeedRow> load(int limit, int offset);
    }

    private enum Scope { PUBLIC, MINE, USER_PUBLIC }

    private record FeedQuery(Scope scope, Long authorId, Long viewerId, PageBounds bounds, RowLoader loader) {
        String baseKey() {
            String prefix = switch (scope) {
                case PUBLIC -> "feed:public:";
                case MINE -> "feed:mine:" + authorId + ":all:";
                case USER_PUBLIC -> "feed:mine:" + authorId + ":public:";
            };
            return prefix + bounds.size() + ":" + bounds.page();
        }
    }

    private record PageBounds(int page, int size) {
        private static PageBounds of(int page, int size) {
            return new PageBounds(Math.max(1, page), Math.min(MAX_PAGE_SIZE, Math.max(1, size)));
        }
    }
}
