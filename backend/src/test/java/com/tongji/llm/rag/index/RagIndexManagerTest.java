package com.tongji.llm.rag.index;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class RagIndexManagerTest {
    @Test void collectionManagementPropagatesBackendFailure() {
        QdrantClient client = mock(QdrantClient.class);
        doThrow(new IllegalStateException("unavailable")).when(client).ensureCollection();
        assertThrows(IllegalStateException.class, () -> new RagIndexManager(client).migrateToCurrentVersion());
    }
}
