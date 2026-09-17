package com.tongji.llm.rag.search;

import com.tongji.llm.rag.RetrievalContext;
import com.tongji.llm.rag.embedding.EmbeddingService;
import com.tongji.llm.rag.index.*;
import com.tongji.llm.rag.model.*;
import com.tongji.llm.rag.rerank.RerankerService;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class HybridSearchServiceTest {
    @Test void permissionRevokedBeforeRerankNeverReachesModel() {
        QdrantClient q = mock(QdrantClient.class);
        RagProjectionStore db = mock(RagProjectionStore.class);
        RerankerService reranker = mock(RerankerService.class);
        RagProperties props = new RagProperties();
        RagIndexManager manager = mock(RagIndexManager.class);
        var ctx = RetrievalContext.of(7, RetrievalContext.Scope.ALL);
        var chunk = RetrievalChunk.of("one", "12", "private text", "title", 0);
        when(reranker.isAvailable()).thenReturn(true);
        when(reranker.rerank(anyString(), anyList())).thenReturn(List.of());
        when(q.search(any(), anyInt(), eq(ctx))).thenReturn(List.of("one"));
        when(db.authorized(List.of("one"), ctx)).thenReturn(List.of(chunk), List.of());
        when(db.keywordSearch(anyString(), anyInt(), eq(ctx))).thenReturn(List.of());
        when(db.authorized(List.of(), ctx)).thenReturn(List.of());
        var service = new HybridSearchService(q, db, mock(EmbeddingService.class), new RrfFusionService(props), reranker, props, manager);
        var result = service.searchWithVector("query", ctx, new RetrievalOptions(20,50,20,5,5,true), new float[]{1,0}, 0);
        assertTrue(result.chunks().isEmpty());
        verify(reranker, never()).rerank(anyString(), anyList());
    }
    @Test void oversizedQueryIsRejectedBeforeEmbedding() {
        var embedding = mock(EmbeddingService.class);
        var props = new RagProperties();
        var service = new HybridSearchService(mock(QdrantClient.class), mock(RagProjectionStore.class), embedding,
                new RrfFusionService(props), mock(RerankerService.class), props, mock(RagIndexManager.class));
        assertThrows(IllegalArgumentException.class, () -> service.hybridSearch("文".repeat(201), 5, null));
        verifyNoInteractions(embedding);
    }
}
