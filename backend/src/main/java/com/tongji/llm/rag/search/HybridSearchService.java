package com.tongji.llm.rag.search;

import com.tongji.llm.rag.RetrievalContext;
import com.tongji.llm.rag.embedding.EmbeddingService;
import com.tongji.llm.rag.index.*;
import com.tongji.llm.rag.model.RagProperties;
import com.tongji.llm.rag.model.RetrievalChunk;
import com.tongji.llm.rag.rerank.RerankerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import java.util.*;

/** Qdrant vector + MySQL literal LIKE retrieval, followed by RRF and optional reranking.
 * The legacy bm25 method/trace field names remain solely for existing evaluation callers.
 * Every candidate is read and authorized against current MySQL state before use.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HybridSearchService {
    private final QdrantClient qdrant;
    private final RagProjectionStore projections;
    private final EmbeddingService embeddingService;
    private final RrfFusionService rrfFusionService;
    private final RerankerService rerankerService;
    private final RagProperties properties;
    private final RagIndexManager indexManager;

    public List<RetrievalChunk> hybridSearch(String query, int topK, RetrievalContext ctx) {
        int finalTopK = Math.min(Math.max(1, topK), properties.getPrompt().getContextLimit());
        int retrievalTopK = Math.max(finalTopK, properties.getRetrieval().getTopK());
        RetrievalOptions options = new RetrievalOptions(
                retrievalTopK,
                Math.max(retrievalTopK, properties.getRetrieval().getKnnCandidates()),
                properties.getRrf().getK(),
                Math.max(finalTopK, properties.getRerank().getTopK()),
                finalTopK,
                properties.getRerank().isEnabled(),
                properties.getRetrieval().getTitleBoost(),
                properties.getRetrieval().getPhraseBoost(),
                properties.getRetrieval().isDiversityEnabled(),
                properties.getRetrieval().getNearDuplicateThreshold());
        return search(query, ctx, options).chunks();
    }

    /**
     * 使用显式参数执行完整检索并返回分阶段轨迹。生产问答与离线评测共用此方法，
     * 避免评测脚本复制出一套与线上不一致的算法。
     */
    public RetrievalSearchResult search(String query, RetrievalContext ctx, RetrievalOptions options) {
        if (!StringUtils.hasText(query)) {
            log.warn("Hybrid search called with empty query");
            RetrievalTrace trace = new RetrievalTrace(
                    query, indexManager.readAlias(), options,
                    List.of(), List.of(), List.of(), List.of(), List.of(),
                    new RetrievalTrace.Latency(0, 0, 0, 0, 0, 0),
                    false, "empty-query");
            return new RetrievalSearchResult(List.of(), trace);
        }

        RagProjectionStore.likePattern(query); // Shared Unicode query bound.
        // Step 1: 生成查询向量
        long embeddingStarted = System.nanoTime();
        float[] queryVector = embeddingService.embedQuery(query);
        long embeddingMs = elapsedMs(embeddingStarted);
        return searchWithVector(query, ctx, options, queryVector, embeddingMs);
    }

    /** 离线网格评测复用同一查询向量，避免参数组合重复调用 Embedding API。 */
    public RetrievalSearchResult searchWithVector(
            String query,
            RetrievalContext ctx,
            RetrievalOptions options,
            float[] queryVector,
            long embeddingMs) {
        if (!StringUtils.hasText(query)) {
            return search(query, ctx, options);
        }
        RagProjectionStore.likePattern(query);
        long retrievalStarted = System.nanoTime();
        int retrievalTopK = options.retrievalTopK();
        // 用户隔离 filter：两路检索共用，在召回阶段即过滤，RRF/rerank 只对已过滤结果排序
        if (queryVector == null || queryVector.length == 0) {
            log.warn("Embedding returned empty vector for query: {}", query);
            RetrievalTrace trace = new RetrievalTrace(
                    query, indexManager.readAlias(), options,
                    List.of(), List.of(), List.of(), List.of(), List.of(),
                    new RetrievalTrace.Latency(embeddingMs, 0, 0, 0, 0, embeddingMs),
                    false, "empty-embedding");
            return new RetrievalSearchResult(List.of(), trace);
        }

        // Step 2: 并行执行两路检索（使用 CompletableFuture 以降低延迟）
        TimedResults vectorTimed;
        TimedResults bm25Timed;
        try {
            var vectorFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> timed(() -> vectorSearch(queryVector, query, retrievalTopK,
                            options.knnCandidates(), ctx)));
            var bm25Future = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> timed(() -> bm25Search(query, retrievalTopK, ctx,
                            bm25Options(options.titleBoost(), options.phraseBoost()))));

            // join 等待两路都完成
            java.util.concurrent.CompletableFuture.allOf(vectorFuture, bm25Future).join();

            vectorTimed = vectorFuture.join();
            bm25Timed = bm25Future.join();
        } catch (Exception e) {
            log.error("Parallel retrieval failed, falling back to sequential: {}", e.getMessage());
            vectorTimed = timed(() -> vectorSearch(queryVector, query, retrievalTopK,
                    options.knnCandidates(), ctx));
            bm25Timed = timed(() -> bm25Search(query, retrievalTopK, ctx,
                    bm25Options(options.titleBoost(), options.phraseBoost())));
        }

        List<RetrievalChunk> vectorResults = vectorTimed.results();
        List<RetrievalChunk> bm25Results = bm25Timed.results();
        List<RetrievalTrace.RankedChunk> vectorSnapshot =
                RetrievalTrace.snapshot(vectorResults, RetrievalTrace.Score.SOURCE);
        List<RetrievalTrace.RankedChunk> bm25Snapshot =
                RetrievalTrace.snapshot(bm25Results, RetrievalTrace.Score.SOURCE);

        log.debug("Retrieval stats - vector: {}, bm25: {}", vectorResults.size(), bm25Results.size());

        // Step 3: RRF 融合
        long fusionStarted = System.nanoTime();
        List<RetrievalChunk> fused = rrfFusionService.fuseResults(
                vectorResults, bm25Results, options.rrfK(), properties.getRetrieval().getMinScore());
        long fusionMs = elapsedMs(fusionStarted);
        List<RetrievalTrace.RankedChunk> fusedSnapshot =
                RetrievalTrace.snapshot(fused, RetrievalTrace.Score.RRF);

        // Step 4: 可选精排（Reranker）
        List<RetrievalChunk> ranked = fused;
        List<RetrievalTrace.RankedChunk> rerankedSnapshot = List.of();
        boolean rerankerApplied = false;
        String fallbackReason = null;
        long rerankMs = 0;
        if (options.rerankEnabled() && !fused.isEmpty()) {
            List<RetrievalChunk> candidates = revalidate(fused.stream().limit(options.rerankTopK()).toList(), ctx);
            long rerankStarted = System.nanoTime();
            if (!candidates.isEmpty()) {
            try {
                if (!rerankerService.isAvailable()) {
                    throw new IllegalStateException("Reranker 配置不完整");
                }
                ranked = rerankerService.rerank(query, candidates);
                rerankerApplied = true;
                rerankedSnapshot = RetrievalTrace.snapshot(ranked, RetrievalTrace.Score.RERANK);
            } catch (Exception e) {
                fallbackReason = e.getMessage();
                if (!properties.getRerank().isFailOpen()) {
                    throw new IllegalStateException("Reranker 调用失败且禁止降级", e);
                }
                ranked = fused;
                log.warn("Reranker call failed, falling back to RRF result: {}", fallbackReason);
            }
            }
            rerankMs = elapsedMs(rerankStarted);
        }

        // Step 5: 截取 topK
        List<RetrievalChunk> selected = selectFinal(revalidate(ranked, ctx), options);
        RetrievalTrace.Score selectedScore = rerankerApplied
                ? RetrievalTrace.Score.RERANK : RetrievalTrace.Score.RRF;
        RetrievalTrace trace = new RetrievalTrace(
                query,
                indexManager.readAlias(),
                options,
                vectorSnapshot,
                bm25Snapshot,
                fusedSnapshot,
                rerankedSnapshot,
                RetrievalTrace.snapshot(selected, selectedScore),
                new RetrievalTrace.Latency(
                        embeddingMs,
                        vectorTimed.elapsedMs(),
                        bm25Timed.elapsedMs(),
                        fusionMs,
                        rerankMs,
                        embeddingMs + elapsedMs(retrievalStarted)),
                rerankerApplied,
                fallbackReason);
        return new RetrievalSearchResult(selected, trace);
    }

    private List<RetrievalChunk> selectFinal(
            List<RetrievalChunk> ranked, RetrievalOptions options) {
        if (!options.diversityEnabled()) {
            return ranked.stream().limit(options.finalTopK()).toList();
        }
        List<RetrievalChunk> selected = new ArrayList<>(options.finalTopK());
        for (RetrievalChunk candidate : ranked) {
            boolean duplicate = selected.stream().anyMatch(existing ->
                    ContentSimilarity.isNearDuplicate(
                            existing.getContent(), candidate.getContent(),
                            options.nearDuplicateThreshold()));
            if (!duplicate) selected.add(candidate);
            if (selected.size() == options.finalTopK()) break;
        }
        return List.copyOf(selected);
    }

    public List<RetrievalChunk> vectorOnlySearch(String query, int topK) {
        RagProjectionStore.likePattern(query);
        return vectorSearch(embeddingService.embedQuery(query), query, topK, topK, null);
    }
    /** Compatibility name: this performs literal MySQL LIKE, never BM25/full-text. */
    public List<RetrievalChunk> bm25OnlySearch(String query, int topK) {
        return projections.keywordSearch(query, topK, null);
    }
    /** Compatibility options are accepted; BM25 field/phrase/fuzziness weights do not apply to LIKE. */
    public List<RetrievalChunk> bm25OnlySearch(String query, int topK, RetrievalContext ctx, Bm25QueryOptions options) {
        return projections.keywordSearch(query, topK, ctx);
    }
    private List<RetrievalChunk> vectorSearch(float[] vector, String query, int topK, int candidates, RetrievalContext ctx) {
        return projections.authorized(qdrant.search(vector, Math.min(50, Math.max(topK, candidates)), ctx), ctx)
                .stream().limit(Math.min(50, Math.max(1, topK))).toList();
    }
    private List<RetrievalChunk> bm25Search(String query, int topK, RetrievalContext ctx, Bm25QueryOptions ignored) {
        return projections.keywordSearch(query, topK, ctx);
    }
    private Bm25QueryOptions bm25Options(double titleBoost, double phraseBoost) {
        return new Bm25QueryOptions(titleBoost, phraseBoost, 0, "1", "best_fields", "NONE");
    }
    private List<RetrievalChunk> revalidate(List<RetrievalChunk> chunks, RetrievalContext ctx) {
        Map<String, RetrievalChunk> ranked = new HashMap<>();
        chunks.forEach(c -> ranked.put(c.getChunkId(), c));
        return projections.authorized(chunks.stream().map(RetrievalChunk::getChunkId).toList(), ctx).stream().map(c -> {
            RetrievalChunk original = ranked.get(c.getChunkId());
            c.setRrfScore(original.getRrfScore()); c.setRerankScore(original.getRerankScore()); return c;
        }).toList();
    }
    private static long elapsedMs(long started) { return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started); }
    private static TimedResults timed(java.util.function.Supplier<List<RetrievalChunk>> supplier) {
        long start = System.nanoTime(); return new TimedResults(supplier.get(), elapsedMs(start));
    }
    private record TimedResults(List<RetrievalChunk> results, long elapsedMs) {}
}
