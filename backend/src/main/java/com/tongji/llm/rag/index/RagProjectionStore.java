package com.tongji.llm.rag.index;

import com.tongji.admin.dto.IndexStatsResponse;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.llm.rag.RetrievalContext;
import com.tongji.llm.rag.model.RetrievalChunk;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.function.Supplier;

/** MySQL is the authority for active versions, current permissions and the text sent to models. */
@Repository
public class RagProjectionStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    public RagProjectionStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    // The lock survives embedding/Qdrant writes, serializing this post across all backend instances.
    // Source edits remain free until the final source-row lock and fingerprint comparison.
    public <T> T withPostLock(long id, Supplier<T> action) {
        return transaction.execute(status -> {
            jdbc.update("INSERT IGNORE INTO rag_index_state(post_id) VALUES (?)", id);
            jdbc.queryForObject("SELECT generation FROM rag_index_state WHERE post_id=? FOR UPDATE", Long.class, id);
            return action.get();
        });
    }
    public String nextVersion(long id) {
        jdbc.update("UPDATE rag_index_state SET generation=generation+1 WHERE post_id=?", id);
        return jdbc.queryForObject("SELECT generation FROM rag_index_state WHERE post_id=?", String.class, id);
    }
    public List<String> pointIds(long id) {
        return jdbc.queryForList("SELECT point_id FROM rag_chunks WHERE post_id=?", String.class, id);
    }
    public boolean upToDate(KnowPostDetailRow row) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) " + VALID_FROM + " AND p.id=?", Long.class, row.getId());
        return n != null && n > 0;
    }
    public void activate(KnowPostDetailRow row, String version, List<Chunk> chunks) {
        List<Long> current = jdbc.queryForList("""
                SELECT id FROM know_posts WHERE id=? AND status='published'
                AND visible <=> ? AND creator_id <=> ? AND BINARY title <=> BINARY ?
                AND content_sha256 <=> ? AND BINARY content_etag <=> BINARY ?
                AND BINARY content_url <=> BINARY ? AND BINARY content_object_key <=> BINARY ? FOR UPDATE
                """, Long.class, row.getId(), row.getVisible(), row.getCreatorId(), row.getTitle(),
                row.getContentSha256(), row.getContentEtag(), row.getContentUrl(), row.getContentObjectKey());
        if (current.isEmpty()) throw new IllegalStateException("Post changed during indexing; retry required: " + row.getId());
        for (Chunk c : chunks) {
            jdbc.update("""
                    INSERT INTO rag_chunks(point_id,post_id,version,position,content,title,visible,creator_id,
                    content_sha256,content_etag,content_url,content_object_key) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    """, c.id(), row.getId(), version, c.position(), c.content(), row.getTitle(), row.getVisible(), row.getCreatorId(),
                    row.getContentSha256(), row.getContentEtag(), row.getContentUrl(), row.getContentObjectKey());
        }
        jdbc.update("UPDATE rag_index_state SET active_version=? WHERE post_id=?", version, row.getId());
        jdbc.update("DELETE FROM rag_chunks WHERE post_id=? AND version<>?", row.getId(), version);
    }
    /** Called only while holding the post's state lock. Locks the current source before event deletion. */
    public boolean sourceStillEligible(long id) {
        List<Boolean> rows = jdbc.query("SELECT status,visible FROM know_posts WHERE id=? FOR UPDATE",
                (rs, n) -> "published".equals(rs.getString(1))
                        && Set.of("public", "private", "followers", "school", "unlisted").contains(Objects.toString(rs.getString(2), "")), id);
        return !rows.isEmpty() && rows.getFirst();
    }
    public void invalidate(long id) {
        jdbc.update("UPDATE rag_index_state SET active_version=NULL WHERE post_id=?", id);
        jdbc.update("DELETE FROM rag_chunks WHERE post_id=?", id);
    }
    private static final String VALID_FROM = """
            FROM rag_chunks c JOIN rag_index_state s ON s.post_id=c.post_id AND s.active_version=c.version
            JOIN know_posts p ON p.id=c.post_id
            WHERE p.status='published' AND p.visible IN ('public','private','followers','school','unlisted')
            AND c.visible=p.visible AND c.creator_id=p.creator_id AND BINARY c.title <=> BINARY p.title
            AND c.content_sha256 <=> p.content_sha256 AND BINARY c.content_etag <=> BINARY p.content_etag
            AND BINARY c.content_url <=> BINARY p.content_url AND BINARY c.content_object_key <=> BINARY p.content_object_key
            """;
    private String acl(RetrievalContext ctx, List<Object> args) {
        if (ctx == null) return " AND p.visible='public' ";
        args.add(ctx.userId());
        return ctx.scope() == RetrievalContext.Scope.PRIVATE
                ? " AND p.visible<>'public' AND p.creator_id=? "
                : " AND (p.visible='public' OR (p.visible<>'public' AND p.creator_id=?)) ";
    }
    public List<RetrievalChunk> authorized(List<String> ids, RetrievalContext ctx) {
        if (ids.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>();
        String sql = "SELECT c.point_id,c.post_id,c.content,c.title,c.position " + VALID_FROM + acl(ctx, args)
                + " AND c.point_id IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
        args.addAll(ids);
        Map<String,RetrievalChunk> found = new HashMap<>();
        for (RetrievalChunk c : query(sql, args)) found.put(c.getChunkId(), c);
        return ids.stream().map(found::get).filter(Objects::nonNull).toList();
    }
    public List<RetrievalChunk> keywordSearch(String query, int limit, RetrievalContext ctx) {
        String pattern = likePattern(query);
        List<Object> args = new ArrayList<>();
        String sql = "SELECT c.point_id,c.post_id,c.content,c.title,c.position " + VALID_FROM + acl(ctx, args)
                + " AND (c.title LIKE ? ESCAPE '!' OR c.content LIKE ? ESCAPE '!')"
                + " ORDER BY (c.title LIKE ? ESCAPE '!') DESC,c.post_id DESC,c.position LIMIT ?";
        args.addAll(List.of(pattern, pattern, pattern, Math.min(50, Math.max(1, limit))));
        return query(sql, args);
    }
    public static String likePattern(String query) {
        if (query == null || query.codePointCount(0, query.length()) > 200) throw new IllegalArgumentException("Search query is limited to 200 Unicode characters");
        return "%" + query.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }
    private List<RetrievalChunk> query(String sql, List<Object> args) {
        return jdbc.query(sql, (rs, n) -> RetrievalChunk.of(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)), args.toArray());
    }
    public IndexStatsResponse stats() {
        Long total = jdbc.queryForObject("SELECT COUNT(*) " + VALID_FROM, Long.class);
        Long posts = jdbc.queryForObject("SELECT COUNT(DISTINCT c.post_id) " + VALID_FROM, Long.class);
        var buckets = jdbc.query("SELECT c.visible, COUNT(*) " + VALID_FROM + " GROUP BY c.visible",
                (rs,n) -> new IndexStatsResponse.VisibleBucket(rs.getString(1), rs.getLong(2)));
        return new IndexStatsResponse(total, posts, buckets);
    }
    public record Chunk(String id, int position, String content) {}
}
