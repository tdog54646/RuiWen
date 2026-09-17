package com.tongji.llm.rag.index;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tongji.llm.rag.RetrievalContext;
import org.junit.jupiter.api.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class QdrantClientTest {
    HttpServer server;
    QdrantClient client;
    List<String> requests = new ArrayList<>();
    int status = 200;
    String response = "{\"status\":\"ok\",\"result\":{\"status\":\"completed\"}}";
    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("api-key") + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        client = new QdrantClient("http://127.0.0.1:" + server.getAddress().getPort(), "secret", "chunks", 2, Duration.ofSeconds(2), new ObjectMapper());
    }
    @AfterEach void stop() { server.stop(0); }
    @Test void upsertUsesUuidApiKeyAndWaitForCompletion() {
        String id = QdrantClient.pointId("12", "revision", 0);
        assertEquals(UUID.fromString(id).toString(), id);
        assertEquals(id, QdrantClient.pointId("12", "revision", 0));
        client.upsert(List.of(new QdrantClient.Point(id, new float[]{1, 0}, Map.of("visible", "private", "creatorId", "7"))));
        assertTrue(requests.getFirst().startsWith("PUT /collections/chunks/points?wait=true secret "));
        assertTrue(requests.getFirst().contains("\"vector\":[1.0,0.0]"));
    }
    @Test void rejectsHttpFailureAndWrongDimensionsBeforeWrite() {
        assertThrows(IllegalArgumentException.class, () -> client.upsert(List.of(new QdrantClient.Point(UUID.randomUUID().toString(), new float[]{1}, Map.of()))));
        assertTrue(requests.isEmpty());
        status = 503;
        assertThrows(IllegalStateException.class, client::count);
    }
    @Test void privateQueryRequiresExplicitPrivateOwner() throws Exception {
        response = "{\"status\":\"ok\",\"result\":[{\"id\":\"abc\",\"score\":0.9}]}";
        assertEquals(List.of("abc"), client.search(new float[]{1,0}, 10, RetrievalContext.of(7, RetrievalContext.Scope.PRIVATE)));
        var body = new ObjectMapper().readTree(requests.getFirst().substring(requests.getFirst().indexOf("{")));
        String filter = body.path("filter").toString();
        assertTrue(filter.contains("\"key\":\"visible\""));
        assertTrue(filter.contains("\"private\""));
        assertTrue(filter.contains("\"value\":\"7\""));
        assertFalse(filter.contains("must_not"));
    }
    @Test void rejectsExistingCollectionWithWrongDimensions() {
        response = "{\"status\":\"ok\",\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":3,\"distance\":\"Cosine\"}}}}}";
        assertThrows(IllegalStateException.class, client::ensureCollection);
    }
}
