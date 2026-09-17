package com.tongji.llm.rag.index;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RagProjectionStoreTest {
    @Test void escapesLiteralLikeWildcardsAndRejectsOverlongQueries() {
        assertEquals("%a!!b!%!_c%", RagProjectionStore.likePattern("a!b%_c"));
        assertThrows(IllegalArgumentException.class, () -> RagProjectionStore.likePattern("文".repeat(201)));
        assertDoesNotThrow(() -> RagProjectionStore.likePattern("😀".repeat(200)));
    }
}
