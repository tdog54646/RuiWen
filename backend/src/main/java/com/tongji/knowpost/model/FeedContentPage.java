package com.tongji.knowpost.model;

import java.util.List;

/** 由所有访问者共享的分页内容。计数和个人互动状态只存在于响应中。 */
public record FeedContentPage(List<Item> items, int page, int size, boolean hasMore) {
    public record Item(String id, String title, String description, String coverImage,
                       List<String> tags, String authorAvatar, String authorNickname,
                       String tagJson, Boolean isTop, String visible) {}
}
