package com.tongji.llm.rag.index;

import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.llm.rag.RetrievalContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit isolated MySQL contract test; never uses the application's production datasource. */
@EnabledIfEnvironmentVariable(named="RUN_SEARCH_MYSQL_TEST", matches="true")
class RagProjectionIntegrationTest {
    JdbcTemplate jdbc;
    RagProjectionStore store;
    KnowPostDetailRow source;
    static final long ID=920002, OWNER=920001;
    @BeforeEach void setup() {
        var ds = new DriverManagerDataSource(System.getenv("SEARCH_TEST_JDBC_URL"), "root", System.getenv("SEARCH_TEST_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(ds);
        store = new RagProjectionStore(jdbc, new DataSourceTransactionManager(ds));
        jdbc.update("INSERT IGNORE INTO users(id,nickname) VALUES (?, 'isolated RAG test')", OWNER);
        jdbc.update("DELETE FROM search_documents WHERE post_id=?",ID);
        jdbc.update("DELETE FROM rag_chunks WHERE post_id=?", ID);
        jdbc.update("DELETE FROM rag_index_state WHERE post_id=?", ID);
        jdbc.update("DELETE FROM know_posts WHERE id=?", ID);
        jdbc.update("INSERT INTO know_posts(id,creator_id,title,status,visible,content_url,content_sha256) VALUES(?,?,'literal','published','public','http://test/content',?)", ID, OWNER, "a".repeat(64));
        source=new KnowPostDetailRow(); source.setId(ID); source.setCreatorId(OWNER); source.setTitle("literal");
        source.setStatus("published"); source.setVisible("public"); source.setContentUrl("http://test/content"); source.setContentSha256("a".repeat(64));
    }
    @AfterEach void clean() {
        jdbc.update("DELETE FROM search_documents WHERE post_id=?",ID);
        jdbc.update("DELETE FROM rag_chunks WHERE post_id=?",ID); jdbc.update("DELETE FROM rag_index_state WHERE post_id=?",ID);
        jdbc.update("DELETE FROM know_posts WHERE id=?",ID); jdbc.update("DELETE FROM users WHERE id=?",OWNER);
    }
    String publish(String body) {
        return store.withPostLock(ID, () -> {
            String version=store.nextVersion(ID), point=QdrantClient.pointId(""+ID,version,0);
            store.activate(source,version,List.of(new RagProjectionStore.Chunk(point,0,body))); return point;
        });
    }
    @Test void delayedDeleteAfterRebuildPreservesCurrentActiveVersionButAdminCanForceDelete() throws Exception {
        publish("previous version");
        String current = publish("rebuilt current version");
        var qdrant = org.mockito.Mockito.mock(QdrantClient.class);
        var rag = new RagIndexService(qdrant, store,
                org.mockito.Mockito.mock(com.tongji.knowpost.mapper.KnowPostMapper.class),
                org.mockito.Mockito.mock(com.tongji.storage.OssStorageService.class),
                org.mockito.Mockito.mock(com.tongji.llm.rag.chunk.SemanticChunker.class),
                org.mockito.Mockito.mock(org.springframework.ai.embedding.EmbeddingModel.class));
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var consumer = new com.tongji.search.outbox.CanalOutboxConsumerSearch(json,
                org.mockito.Mockito.mock(com.tongji.search.index.SearchIndexService.class), rag);
        String payload = json.writeValueAsString(java.util.Map.of("entity", "knowpost", "op", "delete", "id", ID));
        consumer.handle(json.writeValueAsString(java.util.Map.of("table", "outbox", "type", "INSERT",
                "data", List.of(java.util.Map.of("payload", payload)))));
        assertEquals(List.of(current), store.authorized(List.of(current), null).stream().map(com.tongji.llm.rag.model.RetrievalChunk::getChunkId).toList());
        org.mockito.Mockito.verify(qdrant, org.mockito.Mockito.never()).deleteIds(org.mockito.ArgumentMatchers.anyList());
        rag.deletePostChunks(ID);
        assertTrue(store.authorized(List.of(current), null).isEmpty());
        org.mockito.Mockito.verify(qdrant).deleteIds(List.of(current));
        String genuinelyDeleted = publish("later deleted version");
        jdbc.update("UPDATE know_posts SET status='deleted' WHERE id=?", ID);
        consumer.handle(json.writeValueAsString(java.util.Map.of("table", "outbox", "type", "INSERT",
                "data", List.of(java.util.Map.of("payload", payload)))));
        assertTrue(store.pointIds(ID).isEmpty());
        org.mockito.Mockito.verify(qdrant).deleteIds(List.of(genuinelyDeleted));
    }
    @Test void sourceUrlCaseChangeCannotActivateStaleFetchedContent() {
        jdbc.update("UPDATE know_posts SET content_url='http://test/CONTENT' WHERE id=?",ID);
        assertThrows(IllegalStateException.class, () -> publish("old URL bytes"));
    }
    @Test void publicSearchProjectionCannotWriteBytesFromOldUrl() {
        jdbc.update("UPDATE know_posts SET content_sha256=NULL,content_url='http://test/CONTENT' WHERE id=?",ID);
        source.setContentSha256(null);
        var mapper=org.mockito.Mockito.mock(com.tongji.knowpost.mapper.KnowPostMapper.class);
        org.mockito.Mockito.when(mapper.findDetailById(ID)).thenReturn(source);
        var http=org.mockito.Mockito.mock(org.springframework.web.client.RestTemplate.class);
        org.mockito.Mockito.when(http.getForObject(source.getContentUrl(),byte[].class)).thenReturn("stale body".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var service=new com.tongji.search.index.SearchIndexService(jdbc,mapper);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"http",http);
        service.upsertKnowPost(ID);
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM search_documents WHERE post_id=?",Integer.class,ID));
    }
    @Test void currentMysqlAclAndFingerprintOverrideStaleVectorCandidate() {
        String id=publish("a!b%_c and protected text");
        assertEquals(1,store.authorized(List.of(id), null).size());
        jdbc.update("UPDATE know_posts SET visible='private' WHERE id=?",ID);
        assertTrue(store.authorized(List.of(id), null).isEmpty());
        assertTrue(store.authorized(List.of(id), RetrievalContext.of(OWNER,RetrievalContext.Scope.ALL)).isEmpty(), "stale permission version is rejected even for owner");
        source.setVisible("private"); id=publish("private content");
        assertTrue(store.authorized(List.of(id), RetrievalContext.of(OWNER+1,RetrievalContext.Scope.ALL)).isEmpty());
        assertEquals(1,store.authorized(List.of(id), RetrievalContext.of(OWNER,RetrievalContext.Scope.PRIVATE)).size());
        jdbc.update("UPDATE know_posts SET content_sha256=? WHERE id=?","b".repeat(64),ID);
        assertTrue(store.authorized(List.of(id), RetrievalContext.of(OWNER,RetrievalContext.Scope.ALL)).isEmpty());
    }
    @Test void literalLikeAndFailedOrStaleActivationPreservePreviousVersion() {
        String old=publish("a!b%_c");
        assertEquals(1,store.keywordSearch("a!b%_c",20,null).size());
        assertTrue(store.keywordSearch("x%",20,null).isEmpty());
        assertThrows(IllegalStateException.class, () -> store.withPostLock(ID, () -> {
            store.nextVersion(ID); throw new IllegalStateException("vector failed");
        }));
        assertEquals(1,store.authorized(List.of(old),null).size());
        jdbc.update("UPDATE know_posts SET title='new title' WHERE id=?",ID);
        assertThrows(IllegalStateException.class, () -> publish("stale text"));
        jdbc.update("UPDATE know_posts SET title='literal' WHERE id=?",ID);
        assertEquals(1,store.authorized(List.of(old),null).size());
    }
}
