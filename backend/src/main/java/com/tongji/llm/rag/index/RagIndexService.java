package com.tongji.llm.rag.index;

import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.llm.rag.chunk.SemanticChunker;
import com.tongji.storage.OssStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Stage vectors first; publish SQL chunks and active version atomically only after all writes succeed. */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagIndexService {
    private final QdrantClient qdrant;
    private final RagProjectionStore projections;
    private final KnowPostMapper knowPostMapper;
    private final OssStorageService storage;
    private final SemanticChunker chunker;
    private final EmbeddingModel embedding;
    private final RestTemplate http = buildHttp();
    private static RestTemplate buildHttp() {
        var f = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        f.setConnectTimeout(3000); f.setReadTimeout(5000); return new RestTemplate(f);
    }
    public void ensureIndexed(long id) { reindexSinglePost(id); }
    public int reindexSinglePost(long id) { return index(id, false); }
    public int rebuildSinglePost(long id) { return index(id, true); }
    /** Compatibility overload: collection selection is explicit and cannot route writes to an arbitrary index. */
    public int rebuildSinglePost(long id, String collection) {
        if (!qdrant.collection().equals(collection)) throw new IllegalArgumentException("Unknown Qdrant collection");
        return index(id, true);
    }
    private int index(long id, boolean force) {
        List<String> obsolete = new ArrayList<>();
        int count = projections.withPostLock(id, () -> {
            KnowPostDetailRow row = knowPostMapper.findDetailById(id);
            if (row == null || !"published".equals(row.getStatus()) || !Set.of("public", "private", "followers", "school", "unlisted").contains(Objects.toString(row.getVisible(), ""))) {
                obsolete.addAll(projections.pointIds(id)); projections.invalidate(id); return 0;
            }
            if (!force && projections.upToDate(row)) return 0;
            String reference = row.getContentObjectKey() == null ? row.getContentUrl() : row.getContentObjectKey();
            String url = "public".equals(row.getVisible()) ? row.getContentUrl() : storage.privateReadUrl(reference);
            String text = fetchContent(url, row.getContentSha256());
            List<String> chunks = chunker.chunk(text.replace("\r\n", "\n").trim());
            if (chunks.isEmpty()) throw new IllegalStateException("Post produced no chunks: " + id);
            String version = contentVersion(projections.nextVersion(id), row, chunks);
            List<QdrantClient.Point> points = new ArrayList<>();
            List<RagProjectionStore.Chunk> sqlChunks = new ArrayList<>();
            for (int position = 0; position < chunks.size(); position++) {
                String pointId = QdrantClient.pointId(Long.toString(id), version, position);
                String content = chunks.get(position);
                Map<String,Object> payload = Map.of("postId", Long.toString(id), "version", version,
                        "visible", row.getVisible(), "creatorId", row.getCreatorId().toString());
                points.add(new QdrantClient.Point(pointId, embedding.embed(content), payload));
                sqlChunks.add(new RagProjectionStore.Chunk(pointId, position, content));
            }
            // Bound request sizes. A partial batch remains invisible because SQL activation has not happened.
            for (int from = 0; from < points.size(); from += 64) qdrant.upsert(points.subList(from, Math.min(points.size(), from + 64)));
            obsolete.addAll(projections.pointIds(id));
            projections.activate(row, version, sqlChunks);
            return chunks.size();
        });
        // Runs after commit; generations are never reused after a successful commit, so these IDs cannot become active again.
        cleanup(obsolete);
        return count;
    }
    /** Outbox deletion is a reconciliation hint, not permission to delete a newer published generation. */
    public void reconcileDeletedPost(long id) {
        List<String> ids = projections.withPostLock(id, () -> {
            if (projections.sourceStillEligible(id)) return List.<String>of();
            List<String> old = projections.pointIds(id);
            projections.invalidate(id);
            return old;
        });
        cleanup(ids);
    }
    /** Explicit administrator force-delete; event consumers must use reconcileDeletedPost. */
    public void deletePostChunks(long id) {
        List<String> ids = projections.withPostLock(id, () -> {
            List<String> old = projections.pointIds(id); projections.invalidate(id); return old;
        });
        cleanup(ids);
    }
    private void cleanup(List<String> ids) {
        for (int from=0; from<ids.size(); from+=64) {
            try { qdrant.deleteIds(ids.subList(from, Math.min(ids.size(), from+64))); }
            catch (RuntimeException e) { log.warn("Inactive Qdrant point cleanup failed; SQL authorization excludes these points", e); }
        }
    }
    private String fetchContent(String url, String sha) {
        if (url == null || url.isBlank()) throw new IllegalStateException("Missing post content URL");
        var response = http.exchange(url, HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), byte[].class);
        byte[] bytes = response.getBody();
        if (bytes == null || bytes.length == 0) throw new IllegalStateException("Empty post content");
        verifyHash(bytes, sha);
        MediaType type = response.getHeaders().getContentType();
        return new String(bytes, type != null && type.getCharset() != null ? type.getCharset() : StandardCharsets.UTF_8);
    }
    // Include the full immutable snapshot and chunk content as well as the SQL sequence.
    // If an HTTP write times out and the SQL transaction rolls back, a late Qdrant completion
    // must not overwrite a retry for different content that reuses the rolled-back sequence.
    private static String contentVersion(String sequence, KnowPostDetailRow row, List<String> chunks) {
        try {
            var bytes = new java.io.ByteArrayOutputStream();
            var data = new java.io.DataOutputStream(bytes);
            List<String> fields = new ArrayList<>(Arrays.asList(sequence, row.getId().toString(), row.getCreatorId().toString(),
                    row.getTitle(), row.getVisible(), row.getContentSha256(), row.getContentEtag(), row.getContentUrl(), row.getContentObjectKey()));
            fields.addAll(chunks);
            for (String field : fields) {
                if (field == null) { data.writeInt(-1); continue; }
                byte[] utf8 = field.getBytes(StandardCharsets.UTF_8);
                data.writeInt(utf8.length); data.write(utf8);
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public static void verifyHash(byte[] bytes, String sha) {
        if (sha == null || sha.isBlank()) return;
        try {
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!actual.equalsIgnoreCase(sha)) throw new IllegalStateException("Fetched content fingerprint does not match source");
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
