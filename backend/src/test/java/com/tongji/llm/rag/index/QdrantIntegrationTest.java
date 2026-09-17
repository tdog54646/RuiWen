package com.tongji.llm.rag.index;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.llm.rag.RetrievalContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="RUN_QDRANT_TEST", matches="true")
class QdrantIntegrationTest {
    @Test void realRestContractFiltersMissingAndForeignPermissions() throws Exception {
        String collection="migration_test_"+UUID.randomUUID().toString().replace("-", "");
        String url=System.getenv("QDRANT_TEST_URL");
        var client=new QdrantClient(url,"",collection,2,Duration.ofSeconds(5),new ObjectMapper());
        try {
            client.ensureCollection();
            String pub=QdrantClient.pointId("1","1",0), mine=QdrantClient.pointId("2","1",0), other=QdrantClient.pointId("3","1",0), missing=QdrantClient.pointId("4","1",0);
            client.upsert(List.of(
                    new QdrantClient.Point(pub,new float[]{1,0},Map.of("visible","public","creatorId","8")),
                    new QdrantClient.Point(mine,new float[]{1,0},Map.of("visible","private","creatorId","7")),
                    new QdrantClient.Point(other,new float[]{1,0},Map.of("visible","private","creatorId","8")),
                    new QdrantClient.Point(missing,new float[]{1,0},Map.of("creatorId","7"))));
            assertEquals(4,client.count());
            assertEquals(Set.of(pub,mine),new HashSet<>(client.search(new float[]{1,0},50,RetrievalContext.of(7,RetrievalContext.Scope.ALL))));
            assertEquals(List.of(mine),client.search(new float[]{1,0},50,RetrievalContext.of(7,RetrievalContext.Scope.PRIVATE)));
            assertEquals(List.of(pub),client.search(new float[]{1,0},50,null));
            client.deleteIds(List.of(mine));
            assertEquals(3,client.count());
        } finally {
            HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url+"/collections/"+collection)).DELETE().build(),HttpResponse.BodyHandlers.discarding());
        }
    }
}
