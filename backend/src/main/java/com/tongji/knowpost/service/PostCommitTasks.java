package com.tongji.knowpost.service;

import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.event.KnowPostEvent;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.relation.outbox.OutboxService;
import com.tongji.storage.PostAssetService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.concurrent.Semaphore;

/**
 * 与知文写入同事务落一条独立 outbox 记录。提交后快速执行，进程中断或外部失败靠定时任务重试。
 * 只消费自己的 aggregate_type，保留原有 Canal 搜索、关系事件。
 */
@Service
@Slf4j
public class PostCommitTasks {
    static final String AGGREGATE = "post_maintenance";
    enum Operation { SYNC_ACCESS, PUBLISH, UPDATE, MAKE_PUBLIC, DELETE_PUBLISHED, DELETE_DRAFT }
    // afterCommit 尚占有写连接，限制同步开启第二个事务的数量，繁忙时交给工作队列。
    private final Semaphore immediate = new Semaphore(2);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OutboxService outbox;
    private final TaskExecutor executor;
    private final KnowPostMapper posts;
    private final PostAssetService assets;
    private final PostCounterCleanup cleanup;
    private final FeedCacheService cache;

    public PostCommitTasks(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                           OutboxService outbox, @Qualifier("taskExecutor") TaskExecutor executor,
                           KnowPostMapper posts, PostAssetService assets, PostCounterCleanup cleanup,
                           FeedCacheService cache) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.outbox = outbox;
        this.executor = executor;
        this.posts = posts;
        this.assets = assets;
        this.cleanup = cleanup;
        this.cache = cache;
    }

    /** 前后两次锁定读取都在调用方写事务中；旧对象在更新覆盖引用之前已被记录。 */
    public void changed(KnowPost before) {
        long postId = before.getId();
        KnowPost current = posts.lockById(postId);
        Operation op = scheduleIndex(before, current);
        long taskId = outbox.insert(AGGREGATE, postId, op.name(), Map.of());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    cache.invalidatePostNow(before.getCreatorId(), postId);
                    if (PostAssetService.publicRead(current) && immediate.tryAcquire()) {
                        try {
                            run(taskId, false);
                        } finally {
                            immediate.release();
                        }
                    } else {
                        executor.execute(() -> run(taskId, false));
                    }
                } catch (RuntimeException error) {
                    log.warn("Post task deferred id={}", taskId, error);
                }
            }

            @Override
            public void afterCompletion(int status) {
                // 若部分对象已收回而数据库回滚，只允许根据回滚后的当前行恢复。
                if (status == STATUS_ROLLED_BACK) {
                    executor.execute(() -> tx.executeWithoutResult(ignored ->
                            outbox.insert(AGGREGATE, postId, Operation.SYNC_ACCESS.name(), Map.of())));
                }
            }
        });
        assets.restrictBeforeCommit(before, current);
    }

    // 删除和收回可见性与原写入一起通知索引。需要公开对象的事件等到 ACL 成功再投递。
    private Operation scheduleIndex(KnowPost before, KnowPost current) {
        if ("deleted".equals(current.getStatus())) {
            index(current.getId(), "KnowPostDeleted", "delete");
            return "published".equals(before.getStatus()) ? Operation.DELETE_PUBLISHED : Operation.DELETE_DRAFT;
        }
        if ("draft".equals(before.getStatus()) && "published".equals(current.getStatus())) {
            return Operation.PUBLISH;
        }
        if (PostAssetService.publicRead(current)) {
            return PostAssetService.publicRead(before) ? Operation.UPDATE : Operation.MAKE_PUBLIC;
        }
        if (PostAssetService.publicRead(before)) {
            index(current.getId(), "KnowPostPrivate", current.getVisible());
        } else {
            index(current.getId(), "KnowPostUpdated", "update");
        }
        return Operation.SYNC_ACCESS;
    }

    private void index(long postId, String type, String op) {
        outbox.insert("knowpost", postId, type, new KnowPostEvent("knowpost", op, postId));
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    public void retry() {
        var pending = jdbc.queryForList("""
                SELECT id FROM outbox WHERE aggregate_type = ?
                  AND created_at < NOW(3) - INTERVAL 5 SECOND
                ORDER BY created_at, id LIMIT 25
                """, Long.class, AGGREGATE);
        for (long id : pending) executor.execute(() -> run(id, true));
    }

    private void run(long id, boolean retry) {
        try {
            tx.executeWithoutResult(status -> {
                var tasks = jdbc.query("""
                        SELECT aggregate_id, type FROM outbox
                        WHERE id = ? AND aggregate_type = ? FOR UPDATE SKIP LOCKED
                        """, (rs, i) -> new Task(rs.getLong(1), Operation.valueOf(rs.getString(2))), id, AGGREGATE);
                if (tasks.isEmpty()) return;
                Task task = tasks.getFirst();
                var current = posts.lockById(task.postId());
                if (current == null) throw new IllegalStateException("Missing post " + task.postId());
                if (retry) cache.invalidatePostNow(current.getCreatorId(), current.getId());
                boolean affectsTotal = task.op() == Operation.PUBLISH || task.op() == Operation.DELETE_PUBLISHED;
                if (task.op() == Operation.DELETE_PUBLISHED || task.op() == Operation.DELETE_DRAFT) {
                    if (!"deleted".equals(current.getStatus())) throw new IllegalStateException("Expected deleted post");
                    if (affectsTotal) lockAuthor(current.getCreatorId());
                    cleanup.remove(current.getId(), current.getCreatorId(), task.op() == Operation.DELETE_PUBLISHED);
                } else {
                    assets.reconcileLocked(current);
                    if (affectsTotal) lockAuthor(current.getCreatorId());
                    if ("published".equals(current.getStatus())) {
                        switch (task.op()) {
                            case PUBLISH -> index(current.getId(), "KnowPostInserted", "insert");
                            case UPDATE -> index(current.getId(), "KnowPostUpdated", "update");
                            case MAKE_PUBLIC -> {
                                if (PostAssetService.publicRead(current)) index(current.getId(), "KnowPostPublic", "public");
                            }
                            default -> { }
                        }
                    }
                }
                if (affectsTotal) {
                    long creatorId = current.getCreatorId();
                    cleanup.syncPublishedCount(creatorId, posts.countMyPublished(creatorId));
                }
                jdbc.update("DELETE FROM outbox WHERE id = ? AND aggregate_type = ?", id, AGGREGATE);
            });
        } catch (RuntimeException error) {
            log.warn("Post task will retry id={}", id, error);
            // 将失败任务排到队尾，避免不可用的对象阻塞其他文章。
            tx.executeWithoutResult(ignored -> jdbc.update(
                    "UPDATE outbox SET created_at = NOW(3) WHERE id = ? AND aggregate_type = ?", id, AGGREGATE));
        }
    }

    private void lockAuthor(long id) {
        if (posts.lockCounterOwner(id) == null) throw new IllegalStateException("Missing author " + id);
    }

    private record Task(long postId, Operation op) {}
}
