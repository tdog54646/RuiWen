package com.tongji.admin.service;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.llm.rag.index.*;
import com.tongji.search.index.SearchIndexService;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class AdminIndexServiceTest {
    @Test void rebuildAlsoBackfillsPublicSearchProjection() {
        var rag=mock(RagIndexService.class);
        var search=mock(SearchIndexService.class);
        var service=new AdminIndexService(rag,mock(KnowPostMapper.class),mock(QdrantClient.class),mock(RagProjectionStore.class),mock(RagIndexManager.class),search);
        when(rag.rebuildSinglePost(12)).thenReturn(2);
        assertEquals(2,service.rebuildPost(12));
        verify(search).upsertKnowPost(12);
    }
    @Test void unavailableVectorBackendDoesNotReportSuccessfulZeroStatistics() {
        var qdrant=mock(QdrantClient.class);
        var service=new AdminIndexService(mock(RagIndexService.class),mock(KnowPostMapper.class),qdrant,mock(RagProjectionStore.class),mock(RagIndexManager.class),mock(SearchIndexService.class));
        when(qdrant.count()).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(IllegalStateException.class,service::stats);
    }
}
