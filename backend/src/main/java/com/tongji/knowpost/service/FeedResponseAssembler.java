package com.tongji.knowpost.service;

import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.tongji.knowpost.model.FeedContentPage;
import com.tongji.storage.OssStorageService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 在内容回源锁外按页读取 Redis 计数，再按当前访问者组装响应。 */
@Component
public class FeedResponseAssembler {
    private final CounterService counters;
    private final OssStorageService storage;

    public FeedResponseAssembler(CounterService counters, OssStorageService storage) {
        this.counters = counters;
        this.storage = storage;
    }

    /** mineOwnerId 仅由“我的发布”入口传入。签名链接只进入本次响应。 */
    public FeedPageResponse assemble(FeedContentPage page, Long viewerId, Long mineOwnerId) {
        boolean ownPage = mineOwnerId != null && mineOwnerId.equals(viewerId);
        List<FeedContentPage.Item> visible = ownPage ? page.items() : page.items().stream()
                .filter(item -> "public".equals(item.visible())).toList();
        if (visible.isEmpty()) {
            return new FeedPageResponse(List.of(), page.page(), page.size(), page.hasMore());
        }
        List<String> ids = visible.stream().map(FeedContentPage.Item::id).toList();
        var counts = counters.getCountsBatch("knowpost", ids, List.of("like", "fav"));
        List<FeedItemResponse> items = new ArrayList<>(ids.size());
        for (var item : visible) {
            var totals = counts.getOrDefault(item.id(), Map.of());
            boolean liked = viewerId != null && counters.isLiked("knowpost", item.id(), viewerId);
            boolean faved = viewerId != null && counters.isFaved("knowpost", item.id(), viewerId);
            String cover = item.coverImage();
            if (ownPage && !"public".equals(item.visible()) && cover != null && !cover.isBlank()) {
                cover = storage.privatePostImageReadUrl(Long.parseLong(item.id()), cover);
            }
            items.add(new FeedItemResponse(
                    item.id(), item.title(), item.description(), cover, item.tags(),
                    item.authorAvatar(), item.authorNickname(), item.tagJson(),
                    totals.getOrDefault("like", 0L), totals.getOrDefault("fav", 0L),
                    liked, faved, item.isTop(), item.visible()));
        }
        return new FeedPageResponse(items, page.page(), page.size(), page.hasMore());
    }
}
