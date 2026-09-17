package com.tongji.llm.rag.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.llm.rag.RetrievalContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** Qdrant REST boundary. Acknowledged writes are synchronous; transport errors never become empty success. */
@Component
public class QdrantClient {
    private final URI base;
    private final String key, collection;
    private final int dimensions;
    private final Duration timeout;
    private final ObjectMapper mapper;
    private final HttpClient http;

    @Autowired
    public QdrantClient(@Value("${rag.qdrant.url:http://localhost:6333}") String url,
                        @Value("${rag.qdrant.api-key:}") String key,
                        @Value("${rag.qdrant.collection:ruiwen_chunks_v1}") String collection,
                        @Value("${rag.index.dimensions:1536}") int dimensions,
                        ObjectMapper mapper) {
        this(url, key, collection, dimensions, Duration.ofSeconds(15), mapper);
    }
    public QdrantClient(String url, String key, String collection, int dimensions, Duration timeout, ObjectMapper mapper) {
        if (!collection.matches("[A-Za-z0-9_-]+") || dimensions < 1) throw new IllegalArgumentException("Invalid Qdrant collection/dimensions");
        this.base = URI.create(url.replaceAll("/+$", ""));
        if (!Set.of("http", "https").contains(base.getScheme())) throw new IllegalArgumentException("Qdrant URL must use HTTP(S)");
        this.key = key; this.collection = collection; this.dimensions = dimensions; this.timeout = timeout; this.mapper = mapper;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }
    public String collection() { return collection; }
    public int dimensions() { return dimensions; }
    public static String pointId(String postId, String version, int position) {
        return UUID.nameUUIDFromBytes((postId + ":" + version + ":" + position).getBytes(StandardCharsets.UTF_8)).toString();
    }
    public synchronized void ensureCollection() {
        JsonNode info;
        try { info = request("GET", "", null); }
        catch (QdrantException e) {
            if (e.status != 404) throw e;
            try { request("PUT", "", Map.of("vectors", Map.of("size", dimensions, "distance", "Cosine"))); }
            catch (QdrantException race) { if (race.status != 409) throw race; }
            info = request("GET", "", null);
        }
        JsonNode vectors = info.path("result").path("config").path("params").path("vectors");
        if (vectors.path("size").asInt(-1) != dimensions || !"Cosine".equalsIgnoreCase(vectors.path("distance").asText()))
            throw new IllegalStateException("Qdrant collection vector schema does not match configured dimensions/Cosine");
    }
    public void upsert(List<Point> points) {
        if (points.isEmpty()) return;
        List<Map<String,Object>> body = new ArrayList<>();
        for (Point p : points) {
            UUID.fromString(p.id()); validate(p.vector());
            body.add(Map.of("id", p.id(), "vector", p.vector(), "payload", p.payload()));
        }
        JsonNode result = request("PUT", "/points?wait=true", Map.of("points", body));
        if (!"completed".equals(result.path("result").path("status").asText()))
            throw new IllegalStateException("Qdrant did not complete point write");
    }
    public void deleteIds(List<String> ids) {
        if (ids.isEmpty()) return;
        JsonNode result = request("POST", "/points/delete?wait=true", Map.of("points", ids));
        if (!"completed".equals(result.path("result").path("status").asText()))
            throw new IllegalStateException("Qdrant did not complete point deletion");
    }
    public List<String> search(float[] vector, int limit, RetrievalContext ctx) {
        validate(vector);
        JsonNode result = request("POST", "/points/search", Map.of("vector", vector, "limit", Math.min(50, Math.max(1, limit)),
                "filter", permissionFilter(ctx), "with_payload", false));
        if (!result.path("result").isArray()) throw new IllegalStateException("Invalid Qdrant search response");
        List<String> ids = new ArrayList<>();
        result.path("result").forEach(p -> ids.add(p.path("id").asText()));
        return ids;
    }
    public long count() {
        JsonNode value = request("POST", "/points/count", Map.of("exact", true)).path("result").path("count");
        if (!value.canConvertToLong()) throw new IllegalStateException("Invalid Qdrant count response");
        return value.asLong();
    }
    static Map<String,Object> permissionFilter(RetrievalContext ctx) {
        var publicCondition = match("visible", "public");
        if (ctx == null) return Map.of("must", List.of(publicCondition));
        Map<String,Object> mine = Map.of("must", List.of(Map.of("key", "visible", "match", Map.of("any", List.of("private", "followers", "school", "unlisted"))), match("creatorId", Long.toString(ctx.userId()))));
        if (ctx.scope() == RetrievalContext.Scope.PRIVATE) return mine;
        return Map.of("should", List.of(publicCondition, mine));
    }
    private static Map<String,Object> match(String key, String value) { return Map.of("key", key, "match", Map.of("value", value)); }
    private void validate(float[] vector) {
        if (vector == null || vector.length != dimensions) throw new IllegalArgumentException("Embedding dimensions do not match Qdrant collection");
        double norm = 0;
        for (float f : vector) { if (!Float.isFinite(f)) throw new IllegalArgumentException("Embedding must be finite"); norm += f*f; }
        if (norm == 0) throw new IllegalArgumentException("Embedding must be nonzero");
    }
    private JsonNode request(String method, String suffix, Object body) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + "/collections/" + collection + suffix)).timeout(timeout).header("Content-Type", "application/json");
            if (key != null && !key.isBlank()) builder.header("api-key", key);
            builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw new QdrantException(response.statusCode());
            JsonNode json = mapper.readTree(response.body());
            if (json == null || !"ok".equals(json.path("status").asText())) throw new IllegalStateException("Qdrant returned unsuccessful response");
            return json;
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("Qdrant interrupted", e); }
        catch (java.io.IOException e) { throw new IllegalStateException("Qdrant transport failure", e); }
    }
    public record Point(String id, float[] vector, Map<String,Object> payload) {}
    private static class QdrantException extends IllegalStateException {
        final int status;
        QdrantException(int status) { super("Qdrant HTTP " + status); this.status = status; }
    }
}
