package com.tongji.knowpost.service;

import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.tongji.knowpost.model.FeedContentPage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 在内容回源锁外按页读取 Redis 计数，再按当前访问者组装响应。 */
@Component
public class FeedResponseAssembler {
    private final CounterService counters;

    public FeedResponseAssembler(CounterService counters) {
        this.counters = counters;
    }

    public FeedPageResponse assemble(FeedContentPage page, Long viewerId) {
        if (page.items().isEmpty()) {
            return new FeedPageResponse(List.of(), page.page(), page.size(), page.hasMore());
        }
        List<String> ids = page.items().stream().map(FeedContentPage.Item::id).toList();
        var counts = counters.getCountsBatch("knowpost", ids, List.of("like", "fav"));
        List<FeedItemResponse> items = new ArrayList<>(ids.size());
        for (var item : page.items()) {
            var totals = counts.getOrDefault(item.id(), Map.of());
            boolean liked = viewerId != null && counters.isLiked("knowpost", item.id(), viewerId);
            boolean faved = viewerId != null && counters.isFaved("knowpost", item.id(), viewerId);
            items.add(new FeedItemResponse(
                    item.id(), item.title(), item.description(), item.coverImage(), item.tags(),
                    item.authorAvatar(), item.authorNickname(), item.tagJson(),
                    totals.getOrDefault("like", 0L), totals.getOrDefault("fav", 0L),
                    liked, faved, item.isTop(), item.visible()));
        }
        return new FeedPageResponse(items, page.page(), page.size(), page.hasMore());
    }
}
