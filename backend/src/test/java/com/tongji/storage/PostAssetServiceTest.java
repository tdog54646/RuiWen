package com.tongji.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.auth.exception.BusinessException;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.storage.config.OssProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PostAssetServiceTest {
    private static final String BUCKET = "https://bucket.oss.test/";
    private static final String OLD = "posts/42/content-0123456789abcdef0123456789abcdef.md";
    private static final String BODY = "posts/42/content-0123456789abcdef0123456789abcdee.md";
    private static final String COVER = "posts/42/images/cover.png";
    private static final String REMOVED = "posts/42/images/removed.png";
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final OssProperties properties = new OssProperties();
    private final OssStorageService storage = spy(new OssStorageService(properties));
    private final PostAssetService service = new PostAssetService(posts, storage, new ObjectMapper());

    @BeforeEach
    void init() {
        properties.setEndpoint("oss.test");
        properties.setBucket("bucket");
        doNothing().when(storage).setPostAssetsAccess(any(), any(), anyBoolean());
    }

    @Test
    void editingRevokesOnlyRemovedObjectsOwnedByThePost() {
        var before = post("published", "public", OLD, COVER + "?signature=old", REMOVED,
                "posts/421/images/unrelated.png", "posts/42/../43/content.md");
        var current = post("published", "public", BODY, COVER);
        service.restrictBeforeCommit(before, current);
        verify(storage).setPostAssetsAccess(null, List.of(OLD, REMOVED), false);
        verify(storage, never()).setPostAssetsAccess(any(), any(), eq(true));
        verify(storage, never()).listPostAssetKeys(anyLong());
        service.reconcileLocked(current);
        verify(storage).setPostAssetsAccess(null, List.of(BODY, COVER), true);
    }

    @Test
    void privatizingRestrictsOldAndNewAssetsAndNeverGrantsOnRetry() {
        var current = post("published", "private", BODY, COVER);
        service.restrictBeforeCommit(post("published", "public", OLD, REMOVED), current);
        verify(storage).setPostAssetsAccess(null, List.of(OLD, REMOVED, BODY, COVER), false);
        service.reconcileLocked(current);
        verify(storage).setPostAssetsAccess(null, List.of(BODY, COVER), false);
        verify(storage, never()).setPostAssetsAccess(any(), any(), eq(true));
    }

    @Test
    void missingConfigurationCannotSilentlySkipRevocation() {
        doCallRealMethod().when(storage).setPostAssetsAccess(any(), any(), anyBoolean());
        assertThrows(BusinessException.class, () -> service.restrictBeforeCommit(
                post("published", "public", OLD), post("deleted", "public", OLD)));
    }

    @Test
    void startupMigrationUsesLockedRowAndOnlyRevokesObsoletePostAssets() {
        when(posts.lockById(42L)).thenReturn(post("published", "public", BODY, COVER));
        doReturn(List.of(BODY, COVER, OLD, REMOVED, "posts/42/other.txt", "posts/43/images/y"))
                .when(storage).listPostAssetKeys(42L);
        service.reconcile(42L);
        verify(storage).setPostAssetsAccess(null, List.of(OLD, REMOVED), false);
        verify(storage).setPostAssetsAccess(null, List.of(BODY, COVER), true);
    }

    @Test
    void privateCoverCannotSignAnotherPostOrAnExternalImage() {
        doReturn("signed").when(storage).generatePresignedGetUrl(COVER);
        assertEquals("signed", storage.privatePostImageReadUrl(42L, BUCKET + COVER));
        assertNull(storage.privatePostImageReadUrl(43L, BUCKET + COVER));
        assertNull(storage.privatePostImageReadUrl(42L, BUCKET + BODY));
        assertEquals("https://other.org/cover", storage.privatePostImageReadUrl(42L, "https://other.org/cover"));
        verify(storage, times(1)).generatePresignedGetUrl(any());
    }

    private KnowPost post(String status, String visible, String key, String... images) {
        String urls = images.length == 0 ? "[]" : "[\"" + BUCKET + String.join("\",\"" + BUCKET, images) + "\"]";
        return KnowPost.builder().id(42L).status(status).visible(visible).contentObjectKey(key).imgUrls(urls).build();
    }
}
