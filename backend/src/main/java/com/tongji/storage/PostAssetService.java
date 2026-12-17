package com.tongji.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 文章对象的权限变更与文章写操作共用 MySQL 行锁。读详情不应更改对象权限。 */
@Service
@RequiredArgsConstructor
public class PostAssetService {
    private final KnowPostMapper posts;
    private final OssStorageService storage;
    private final ObjectMapper json;

    public static boolean publicRead(KnowPost post) {
        return "published".equals(post.getStatus()) && "public".equals(post.getVisible());
    }

    /** 转私密、删除、替换对象时先收回旧权限。失败则拒绝本次写入。 */
    public void restrictBeforeCommit(KnowPost previous, KnowPost current) {
        Set<String> restrict = references(previous);
        if (publicRead(current)) {
            restrict.removeAll(references(current));
        } else {
            restrict.addAll(references(current));
        }
        if (!restrict.isEmpty()) storage.setPostAssetsAccess(null, List.copyOf(restrict), false);
    }

    /** 只按行锁内重读的当前版本授权，过期的任务不能重新公开已撤回的资源。 */
    @Transactional
    public void reconcile(long postId) {
        KnowPost current = posts.lockById(postId);
        if (current == null) return;
        reconcileLocked(current);
        // 旧版本没有保存替换记录。迁移时仅收回本文章目录中已不再引用的正文和图片。
        String prefix = "posts/" + postId + "/";
        Set<String> retained = references(current);
        List<String> obsolete = storage.listPostAssetKeys(postId).stream()
                .filter(key -> key.startsWith(prefix) && !key.contains("..") && !retained.contains(key))
                .filter(key -> key.startsWith(prefix + "images/") ||
                        key.substring(prefix.length()).matches("content(?:-[0-9a-f]{32})?\\.md"))
                .toList();
        if (!obsolete.isEmpty()) storage.setPostAssetsAccess(null, obsolete, false);
    }

    public void reconcileLocked(KnowPost current) {
        Set<String> keys = references(current);
        if (!keys.isEmpty()) storage.setPostAssetsAccess(null, List.copyOf(keys), publicRead(current));
    }

    private Set<String> references(KnowPost post) {
        Set<String> keys = new LinkedHashSet<>();
        String content = post.getContentObjectKey();
        addOwned(keys, post.getId(), content == null || content.isBlank() ? post.getContentUrl() : content);
        String images = post.getImgUrls();
        if (images != null && !images.isBlank()) {
            try {
                List<String> urls = json.readValue(images, new TypeReference<>() {});
                if (urls != null) urls.forEach(url -> addOwned(keys, post.getId(), url));
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("无法确认文章图片，取消权限变更", error);
            }
        }
        return keys;
    }

    private void addOwned(Set<String> keys, long postId, String reference) {
        String key = storage.extractObjectKey(reference);
        if (key != null && key.startsWith("posts/" + postId + "/") && !key.contains("..")) {
            keys.add(key);
        }
    }
}
