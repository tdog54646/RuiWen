package com.tongji.admin.service;

import com.tongji.admin.dto.IndexStatsResponse;
import com.tongji.admin.dto.RebuildStatusResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.llm.rag.index.RagIndexService;
import com.tongji.llm.rag.index.RagIndexManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 后台索引库管理服务（RAG 向量索引）。
 * <p>复用 {@link RagIndexService} 的单篇重建/删除；全量重建异步串行执行 + 内存进度。
 * 进度仅单实例有效（admin 低频运维操作可接受；多实例需改 Redis）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminIndexService {

    private final RagIndexService ragIndexService;
    private final KnowPostMapper knowPostMapper;
    private final com.tongji.llm.rag.index.QdrantClient qdrant;
    private final com.tongji.llm.rag.index.RagProjectionStore projections;
    private final RagIndexManager ragIndexManager;
    private final com.tongji.search.index.SearchIndexService searchIndexService;


    // 全量重建进度（内存）
    private volatile boolean rebuildRunning = false;
    private volatile int rebuildTotal = 0;
    private final AtomicInteger rebuildDone = new AtomicInteger(0);
    private final AtomicInteger rebuildFailed = new AtomicInteger(0);
    private volatile Long rebuildStartedAt = null;
    private volatile Long rebuildFinishedAt = null;

    /** Active, currently valid SQL chunk statistics; Qdrant health failures are propagated. */
    public IndexStatsResponse stats() {
        qdrant.count();
        return projections.stats();
    }

    /** Initialize/validate the Qdrant collection. Use rebuildAll to re-embed source posts. */
    public RagIndexManager.MigrationResult migrateIndex() {
        if (rebuildRunning) {
            throw new IllegalStateException("全量重建进行中，不能同时迁移索引");
        }
        return ragIndexManager.migrateToCurrentVersion();
    }

    /** 强制重建单篇，返回写入切片数。 */
    public int rebuildPost(long id) {
        searchIndexService.upsertKnowPost(id);
        return ragIndexService.rebuildSinglePost(id);
    }

    /** 删除单篇向量切片。 */
    public void deletePostIndex(long id) {
        ragIndexService.deletePostChunks(id);
    }

    /** 触发异步全量重建；已在运行则直接返回当前进度。 */
    public synchronized RebuildStatusResponse rebuildAll() {
        if (rebuildRunning) {
            return currentStatus();
        }
        List<Long> ids = knowPostMapper.listAllPublishedIds();
        rebuildTotal = ids.size();
        rebuildDone.set(0);
        rebuildFailed.set(0);
        rebuildStartedAt = System.currentTimeMillis();
        rebuildFinishedAt = null;
        rebuildRunning = true;

        CompletableFuture.runAsync(() -> {
            try {
                for (Long id : ids) {
                    try {
                        rebuildPost(id);
                        rebuildDone.incrementAndGet();
                    } catch (Exception e) {
                        rebuildFailed.incrementAndGet();
                        log.warn("Rebuild post {} failed: {}", id, e.getMessage());
                    }
                }
            } finally {
                rebuildFinishedAt = System.currentTimeMillis();
                rebuildRunning = false;
            }
        });

        return currentStatus();
    }

    /** 查询全量重建进度。 */
    public RebuildStatusResponse rebuildAllStatus() {
        return currentStatus();
    }

    private RebuildStatusResponse currentStatus() {
        String message = rebuildRunning ? "进行中" : (rebuildFinishedAt != null ? "已完成" : "未运行");
        return new RebuildStatusResponse(
                rebuildRunning, rebuildTotal, rebuildDone.get(), rebuildFailed.get(),
                rebuildStartedAt, rebuildFinishedAt, message);
    }
}
