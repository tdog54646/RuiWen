package com.tongji.knowpost.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.tongji.knowpost.model.FeedContentPage;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** 在数据库事务提交后统一失效详情、首页和个人 Feed 缓存。 */
@Service
@Slf4j
public class FeedCacheService {

    public static final String PUBLIC_FEED_CACHE_INVALIDATE_CHANNEL = "knowpost:feed:public:invalidate";
    private static final String PUBLIC_VERSION = "feed:version:public";
    private static final Duration VERSION_TTL = Duration.ofMinutes(15);

    private final StringRedisTemplate redis;
    private final Cache<String, FeedContentPage> feedPublicCache;
    private final Cache<String, FeedContentPage> feedMineCache;

    public FeedCacheService(StringRedisTemplate redis,
                            @Qualifier("feedPublicCache") Cache<String, FeedContentPage> feedPublicCache,
                            @Qualifier("feedMineCache") Cache<String, FeedContentPage> feedMineCache) {
        this.redis = redis;
        this.feedPublicCache = feedPublicCache;
        this.feedMineCache = feedMineCache;
    }

    /**
     * 在访问本地缓存之前取得所有实例共享的版本。版本贯穿本次加载，提交后才完成的旧查询
     * 也只能写入旧版本。Caffeine 的按键加载合并同实例并发回源。
     */
    public FeedContentPage getPage(String baseKey, Long authorId, Function<String, FeedContentPage> loader) {
        String version = version(authorId == null ? PUBLIC_VERSION : authorVersionKey(authorId));
        Cache<String, FeedContentPage> local = authorId == null ? feedPublicCache : feedMineCache;
        return local.get(baseKey + ":v4:" + version, loader);
    }

    public String detailVersion(long postId) {
        return version(detailVersionKey(postId));
    }

    public static String detailKey(long postId, String version) {
        return "knowpost:detail:" + postId + ":v4:" + version;
    }

    private static String authorVersionKey(long authorId) {
        return "feed:version:mine:" + authorId;
    }

    private static String detailVersionKey(long postId) {
        return "knowpost:version:detail:" + postId;
    }

    private String version(String key) {
        var values = redis.opsForValue();
        String current = values.get(key);
        if (current != null) return current;
        // 过期和失效均使用全新版本，避免旧请求迟到回填后被新请求重新命中。
        String next = UUID.randomUUID().toString();
        if (Boolean.TRUE.equals(values.setIfAbsent(key, next, VERSION_TTL))) return next;
        String winner = values.get(key);
        // 若竞争者刚写入的版本又已失效，本次使用独立版本，不覆盖下一代。
        return winner == null ? next : winner;
    }

    /**
     * 事务内调用时只注册 afterCommit 回调，避免提交前删除后被并发请求重新填入旧数据。
     */
    public void invalidatePostAfterCommit(long creatorId, long postId) {
        Runnable invalidation = () -> {
            try {
                invalidatePostNow(creatorId, postId);
            } catch (Exception e) {
                log.error("Post cache invalidation failed after commit, creatorId={}, postId={}",
                        creatorId, postId, e);
            }
        };
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidation.run();
                }
            });
        } else {
            invalidation.run();
        }
    }

    public void invalidatePostNow(long creatorId, long postId) {
        invalidate(List.of(PUBLIC_VERSION, authorVersionKey(creatorId), detailVersionKey(postId)),
                "post:" + creatorId);
    }

    public void deletePublicFeedCaches() {
        invalidate(List.of(PUBLIC_VERSION), "public");
    }

    public void deletePersonalFeedCaches(long userId) {
        invalidate(List.of(authorVersionKey(userId)), "mine:" + userId);
    }

    private void invalidate(List<String> versions, String message) {
        // 一次 DEL 切换所有受影响的版本。旧页面按 TTL 回收，广播仅用于提前释放本地缓存。
        redis.delete(versions);
        invalidateLocal(message);
        try {
            redis.convertAndSend(PUBLIC_FEED_CACHE_INVALIDATE_CHANNEL, message);
        } catch (Exception e) {
            log.warn("Feed cache invalidation broadcast failed, message={}", message, e);
        }
    }

    /** 订阅者仅清理本机，不重新发布事件。旧版时间戳消息也按公共页处理。 */
    public void invalidateLocal(String message) {
        if (!message.startsWith("mine:")) deletePublicFeedLocalCaches();
        if (message.startsWith("mine:") || message.startsWith("post:")) {
            long authorId = Long.parseLong(message.substring(message.indexOf(':') + 1));
            String prefix = "feed:mine:" + authorId + ":";
            feedMineCache.asMap().keySet().removeIf(key -> key.startsWith(prefix));
        }
    }

    public void deletePublicFeedLocalCaches() {
        feedPublicCache.invalidateAll();
    }
}
