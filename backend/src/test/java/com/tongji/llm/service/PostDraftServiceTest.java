package com.tongji.llm.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.knowpost.service.KnowPostService;
import com.tongji.qa.config.QaProperties;
import com.tongji.storage.OssStorageService;
import com.tongji.storage.api.dto.ContentUploadResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;

import java.io.IOException;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class PostDraftServiceTest {
    private static final String KEY = "posts/42/content.md";
    private static final String URL = "https://example.org/" + KEY;
    private static final ContentUploadResult UPLOAD = new ContentUploadResult(KEY, URL, "etag", 4, "sha");

    private final ChatClient chat = mock(ChatClient.class, RETURNS_DEEP_STUBS);
    private final KnowPostService posts = mock(KnowPostService.class);
    private final KnowPostMapper mapper = mock(KnowPostMapper.class);
    private final OssStorageService storage = mock(OssStorageService.class);
    private final PostDraftService service = new PostDraftService(chat, posts, mapper,
            mock(KnowPostDescriptionService.class), storage, new ObjectMapper(), new QaProperties());

    @BeforeEach
    void setUp() throws IOException {
        service.init();
        when(chat.prompt().user(anyString()).options(any()).call().content()).thenReturn("body");
        when(posts.createDraft(7L)).thenReturn(42L);
        when(storage.uploadPostContent(42L, "body")).thenReturn(UPLOAD);
        when(mapper.updateContent(any())).thenReturn(1);
        when(mapper.updateMetadata(any())).thenReturn(1);
    }

    @Test
    void writesContentForTheNewDraftBeforeReturningPreview() {
        var result = createDraft();
        var content = ArgumentCaptor.forClass(KnowPost.class);
        verify(mapper).updateContent(content.capture());
        KnowPost row = content.getValue();
        assertEquals(42L, row.getId());
        assertEquals(7L, row.getCreatorId());
        assertEquals("draft", row.getStatus());
        assertEquals(KEY, row.getContentObjectKey());
        assertEquals(URL, row.getContentUrl());
        assertEquals("42", result.postId());
        assertEquals("body", result.preview());
    }

    @Test
    void rejectsEmptyGeneratedContentBeforeCreatingADraft() {
        when(chat.prompt().user(anyString()).options(any()).call().content()).thenReturn("  ");
        assertThrows(IllegalStateException.class, this::createDraft);
        verifyNoInteractions(posts, storage, mapper);
    }

    @ParameterizedTest
    @MethodSource("incompleteUploads")
    void rejectsIncompleteUploadBeforeWritingContent(ContentUploadResult upload) {
        when(storage.uploadPostContent(42L, "body")).thenReturn(upload);
        assertThrows(IllegalStateException.class, this::createDraft);
        verifyNoInteractions(mapper);
    }

    static Stream<ContentUploadResult> incompleteUploads() {
        return Stream.of(null,
                new ContentUploadResult(" ", URL, "etag", 4, "sha"),
                new ContentUploadResult(KEY, null, "etag", 4, "sha"),
                new ContentUploadResult(KEY, URL, null, 4, "sha"),
                new ContentUploadResult(KEY, URL, "etag", 0, "sha"),
                new ContentUploadResult(KEY, URL, "etag", 4, ""));
    }

    @Test
    void stopsBeforeMetadataWhenContentWasNotSaved() {
        when(mapper.updateContent(any())).thenReturn(0);
        assertThrows(IllegalStateException.class, this::createDraft);
        verify(mapper, never()).updateMetadata(any());
    }

    @Test
    void rejectsPreviewWhenMetadataWasNotSaved() {
        when(mapper.updateMetadata(any())).thenReturn(0);
        assertThrows(IllegalStateException.class, this::createDraft);
    }

    private PostDraftService.DraftResult createDraft() {
        return service.createDraft(7L, "标题", "主题", List.of("标签"));
    }
}
