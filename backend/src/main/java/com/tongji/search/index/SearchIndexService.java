package com.tongji.search.index;

import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.llm.rag.index.RagIndexService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import java.nio.charset.StandardCharsets;

/** Controlled body projection for the Go search service. Source rows remain the authority for metadata and ACL. */
@Slf4j
@Service
@RequiredArgsConstructor
public class SearchIndexService {
    private final JdbcTemplate jdbc;
    private final KnowPostMapper knowPostMapper;
    private final RestTemplate http = buildHttp();
    private static RestTemplate buildHttp() {
        var f = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        f.setConnectTimeout(3000); f.setReadTimeout(5000); return new RestTemplate(f);
    }
    @PostConstruct public void ensureBackfill() {
        // Reconcile every public source on startup; a previous partial backfill must not suppress retries.
        int offset = 0;
        while (true) {
            var rows = knowPostMapper.listFeedPublic(500, offset);
            if (rows == null || rows.isEmpty()) break;
            for (var row : rows) {
                try { upsertKnowPost(row.getId()); }
                catch (RuntimeException e) { log.error("Search body backfill failed for post {}", row.getId(), e); }
            }
            offset += rows.size();
        }
    }
    public void upsertKnowPost(long id) {
        KnowPostDetailRow row = knowPostMapper.findDetailById(id);
        if (row == null || !"published".equals(row.getStatus()) || !"public".equals(row.getVisible())) {
            softDeleteKnowPost(id); return;
        }
        if (row.getContentUrl() == null || row.getContentUrl().isBlank()) throw new IllegalStateException("Missing content URL: " + id);
        byte[] bytes = http.getForObject(row.getContentUrl(), byte[].class);
        if (bytes == null || bytes.length == 0) throw new IllegalStateException("Empty content: " + id);
        RagIndexService.verifyHash(bytes, row.getContentSha256());
        // One guarded statement reads the current source: old fetches cannot replace a newer projection.
        jdbc.update("""
                INSERT INTO search_documents(post_id,title,body,content_sha256)
                SELECT id,title,?,content_sha256 FROM know_posts WHERE id=? AND status='published' AND visible='public'
                AND content_sha256 <=> ? AND BINARY content_etag <=> BINARY ? AND BINARY content_url <=> BINARY ? AND BINARY title <=> BINARY ?
                ON DUPLICATE KEY UPDATE title=VALUES(title),body=VALUES(body),content_sha256=VALUES(content_sha256),updated_at=CURRENT_TIMESTAMP(3)
                """, new String(bytes, StandardCharsets.UTF_8), id, row.getContentSha256(), row.getContentEtag(), row.getContentUrl(), row.getTitle());
    }
    public void softDeleteKnowPost(long id) {
        // A delayed DELETE event must not erase a republished post's projection.
        jdbc.update("DELETE sd FROM search_documents sd LEFT JOIN know_posts p ON p.id=sd.post_id WHERE sd.post_id=? AND (p.id IS NULL OR p.status<>'published' OR p.visible<>'public')", id);
    }
}
