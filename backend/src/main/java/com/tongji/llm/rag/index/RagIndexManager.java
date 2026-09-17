package com.tongji.llm.rag.index;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.util.List;

/** Qdrant collection lifecycle. Legacy method/DTO names remain for existing admin clients. */
@Component
@RequiredArgsConstructor
public class RagIndexManager {
    private final QdrantClient qdrant;
    @PostConstruct public void ensureAliasReady() { qdrant.ensureCollection(); }
    public String readAlias() { return qdrant.collection(); }
    public String targetIndex() { return qdrant.collection(); }
    public int dimensions() { return qdrant.dimensions(); }
    /** Initializes/validates the collection; does not copy Elasticsearch data or switch aliases. Rebuild re-embeds source posts. */
    public synchronized MigrationResult migrateToCurrentVersion() {
        qdrant.ensureCollection();
        long count = qdrant.count();
        return new MigrationResult(qdrant.collection(), List.of(), qdrant.collection(), count, count, false);
    }
    public record MigrationResult(String alias, List<String> previousIndices, String targetIndex,
                                  long sourceDocuments, long targetDocuments, boolean switched) {}
}
