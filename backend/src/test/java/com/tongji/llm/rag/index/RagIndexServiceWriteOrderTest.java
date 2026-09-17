package com.tongji.llm.rag.index;

import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.llm.rag.chunk.SemanticChunker;
import com.tongji.storage.OssStorageService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RagIndexServiceWriteOrderTest {
    @Test void failedVectorWriteNeverActivatesOrDeletesValidVersion() {
        var client = mock(QdrantClient.class);
        var projections = mock(RagProjectionStore.class);
        var mapper = mock(KnowPostMapper.class);
        var storage = mock(OssStorageService.class);
        var chunker = mock(SemanticChunker.class);
        var embedding = mock(EmbeddingModel.class);
        var http = mock(RestTemplate.class);
        KnowPostDetailRow row = new KnowPostDetailRow();
        row.setId(12L); row.setCreatorId(7L); row.setStatus("published"); row.setVisible("public");
        row.setContentUrl("https://content.example/12.md"); row.setTitle("标题");
        when(mapper.findDetailById(12L)).thenReturn(row);
        when(projections.nextVersion(12L)).thenReturn("1");
        when(projections.withPostLock(eq(12L), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(http.exchange(eq(row.getContentUrl()), any(), any(), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok("正文".getBytes(StandardCharsets.UTF_8)));
        when(chunker.chunk("正文")).thenReturn(List.of("正文"));
        when(embedding.embed("正文")).thenReturn(new float[]{1,0});
        doThrow(new IllegalStateException("Qdrant unavailable")).when(client).upsert(anyList());
        var service = new RagIndexService(client, projections, mapper, storage, chunker, embedding);
        ReflectionTestUtils.setField(service, "http", http);
        assertThrows(IllegalStateException.class, () -> service.rebuildSinglePost(12L));
        verify(projections, never()).activate(any(), anyString(), anyList());
        verify(client, never()).deleteIds(anyList());
    }
    @Test void failedAttemptCannotReusePointIdsForDifferentContent() {
        var client = mock(QdrantClient.class);
        var projections = mock(RagProjectionStore.class);
        var mapper = mock(KnowPostMapper.class);
        var storage = mock(OssStorageService.class);
        var chunker = mock(SemanticChunker.class);
        var embedding = mock(EmbeddingModel.class);
        var http = mock(RestTemplate.class);
        KnowPostDetailRow row = new KnowPostDetailRow();
        row.setId(12L); row.setCreatorId(7L); row.setStatus("published"); row.setVisible("public");
        row.setContentUrl("https://content.example/12.md"); row.setTitle("标题");
        when(mapper.findDetailById(12L)).thenReturn(row);
        when(projections.nextVersion(12L)).thenReturn("1");
        when(projections.withPostLock(eq(12L), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(http.exchange(eq(row.getContentUrl()), any(), any(), eq(byte[].class)))
                .thenReturn(ResponseEntity.ok("first".getBytes(StandardCharsets.UTF_8)), ResponseEntity.ok("second".getBytes(StandardCharsets.UTF_8)));
        when(chunker.chunk(anyString())).thenAnswer(inv -> List.of(inv.<String>getArgument(0)));
        when(embedding.embed(anyString())).thenReturn(new float[]{1,0});
        doThrow(new IllegalStateException("write timed out and may complete later")).doNothing().when(client).upsert(anyList());
        var service = new RagIndexService(client, projections, mapper, storage, chunker, embedding);
        ReflectionTestUtils.setField(service, "http", http);
        assertThrows(IllegalStateException.class, () -> service.rebuildSinglePost(12L));
        assertEquals(1, service.rebuildSinglePost(12L));
        @SuppressWarnings("unchecked") org.mockito.ArgumentCaptor<List<QdrantClient.Point>> points = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(client, times(2)).upsert(points.capture());
        assertNotEquals(points.getAllValues().get(0).getFirst().id(), points.getAllValues().get(1).getFirst().id());
    }
}
