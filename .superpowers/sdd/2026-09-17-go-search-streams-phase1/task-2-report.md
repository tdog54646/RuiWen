# Task 2 — Java ES removal, Qdrant RAG and MySQL projections

## Implemented

- Removed Java Elasticsearch configuration/properties, Elasticsearch dependencies, Spring AI Elasticsearch store factory, Java public search controller/service/implementation and ES search initializer. Java public search now belongs to Go. Checked the clean-built JAR: no Elasticsearch libraries/classes, EsProperties, SearchController or SearchServiceImpl remain.
- Added Qdrant REST client using Java HttpClient: connect/request timeouts, API-key header, strict HTTP/status checks, collection dimension/Cosine validation, UUID point IDs, synchronous acknowledged batched writes/deletes and explicit permission prefilters. Missing/unknown visibility is never accepted. Known nonpublic visibility values (private/followers/school/unlisted) are author-only in RAG, preserving the personal library behavior.
- Replaced RAG keyword retrieval with parameterized MySQL literal LIKE (`!` escaping for `!`, `%`, `_`; max 200 Unicode code points; max 50 results). Existing `bm25OnlySearch`, Bm25QueryOptions and trace-field names remain compatibility names only; weighting/fuzziness/phrase options do not implement BM25.
- Qdrant candidates contain IDs only. Content, title and access are loaded from current MySQL state by joining active version, source publication/visibility/owner and source fingerprints. Checks run again before reranking and before final result return. No indexed payload can grant access or supply stale text to a model.
- Indexing holds an independent READ COMMITTED transaction and per-post state-row lock across embedding/vector writes, serializing the same post across Java instances. All point batches must succeed before SQL chunks/version activate. Activation locks/rechecks current source state. Failures roll back SQL and preserve the previous active version. A content-derived version includes the length-prefixed source snapshot, exact chunks and SQL generation, preventing delayed writes from an earlier timed-out attempt colliding with different content on a retry.
- Binary comparisons on source URL, object key, ETag and title avoid case-insensitive database collation accepting an obsolete source snapshot. Fetched bytes are verified against SHA256 when present.
- SearchIndexService writes guarded public-body projections to `search_documents`; no fallback description is falsely stored as fetched body. Delayed deletes cannot remove a republished source's projection. No automatic OSS scan runs during startup. Admin single/full rebuild explicitly populates search_documents; full rebuild progress and existing DTOs remain compatible.
- Admin stats report active/current SQL chunks and explicitly check Qdrant availability; backend failure cannot masquerade as successful zero statistics. The legacy migrate endpoint now initializes/validates the collection; full rebuild re-embeds source posts.
- Startup reporter checks Qdrant and conditionally reports Kafka or Event Redis according to messaging.backend.

## Schema and configuration

Explicit additive migration: `deploy/mysql/migration-search-qdrant.sql`. The same CREATE TABLE IF NOT EXISTS statements are appended to schema.sql. Parent applied migration twice successfully in isolated MySQL.

- `search_documents(post_id BIGINT UNSIGNED PRIMARY KEY, title VARCHAR(256), body MEDIUMTEXT NOT NULL, content_sha256 CHAR(64), updated_at TIMESTAMP(3))` — shared Go contract unchanged.
- `rag_index_state(post_id PRIMARY KEY, generation BIGINT UNSIGNED, active_version VARCHAR(64), updated_at)` — serialization and active generation.
- `rag_chunks(point_id CHAR(36) PRIMARY KEY, post_id, version, position, content MEDIUMTEXT, title, visible, creator_id, content_sha256, content_etag, content_url, content_object_key)`; `(post_id, version)` index.
- Spring properties: `rag.qdrant.url`, `rag.qdrant.api-key`, `rag.qdrant.collection` (default `ruiwen_chunks_v1`), `rag.index.dimensions` (default 1536, must equal actual embedding dimensions). Parent wires QDRANT_URL/QDRANT_API_KEY/QDRANT_COLLECTION and existing OPENAI_EMBEDDING_DIMENSIONS in application.yml.
- Deploy migration before starting Java; then invoke authenticated `POST /api/admin/index/rag/rebuild-all` and poll `/api/admin/index/rag/rebuild-all/status`. Existing ES vectors are not copied; content is re-embedded with the configured model.

## RED/GREEN evidence

All Maven operations used the shared serialized wrapper from backend/.

- `/tmp/task2-red-acl.log`: existing ACL regression failed because an author's missing-visible record was accepted (`expected false but true`). Qdrant real-service test now confirms missing-visible points are excluded even for owner.
- `/tmp/task2-red-http.log`: Qdrant client contract tests initially failed compilation because the replacement client was absent. Four local HTTP fixture tests now pass, covering API key/request payload/UUID, failure/dimension handling, explicit private filter and incompatible existing schema.
- `/tmp/task2-red-revalidate.log`: revoked candidates still triggered rerank with an empty list; fixed to skip the model call after current-ACL revalidation empties candidates.
- `/tmp/task2-red-admin-behavior.log`: admin rebuild did not write public search projection; regression passed after wiring SearchIndexService.
- `/tmp/task2-red-source-url.log`: both real-MySQL regressions failed (old URL was activated/written after URL changed only by case). Both pass with binary source comparison.
- `/tmp/task2-red-late-write.log`: different fetched content after a timed-out write reused the same point UUID. Passes after content-derived version fencing.
- `/tmp/task2-green-final.log`: 17 targeted tests passed, including four actual isolated MySQL cases and one actual Qdrant v1.16.2 REST test. No real model service required.
- `/tmp/task2-clean-package.log`: `python3 /tmp/ruiwen-migration-mvn.py -q clean '-Dtest=*Test,!GuoYangCodeSenderTest,!ClearEntityCountsVerificationTest' test package` returned exit 0. The external SMS and host Redis tests were intentionally excluded; environment-gated integration tests skip in this baseline invocation. Shared target reports may subsequently be overwritten by other agents.
- `/tmp/task2-final-package.log`: package after the final read-only startup reporter adjustment returned exit 0. JAR inspection found no old ES/public-search runtime artifacts.
- `git diff --check` passed before commit.

Integration command (from backend/, isolated services only):

```sh
RUN_QDRANT_TEST=true QDRANT_TEST_URL=http://127.0.0.1:16333 \
RUN_SEARCH_MYSQL_TEST=true SEARCH_TEST_JDBC_URL='jdbc:mysql://127.0.0.1:13360/ruiwen_test' \
SEARCH_TEST_MYSQL_PASSWORD=migration-test-only \
python3 /tmp/ruiwen-migration-mvn.py -q \
-Dtest=AdminIndexServiceTest,QdrantClientTest,QdrantIntegrationTest,RagProjectionStoreTest,RagIndexServiceWriteOrderTest,HybridSearchServiceTest,RagIndexManagerTest,RagProjectionIntegrationTest test
```

MySQL fixtures use IDs 920001/920002 and remove only those rows. Qdrant integration creates and deletes a unique migration_test_* collection. Never point these commands at production.

## Operational limits

- Literal LIKE scans are intentional and have neither tokenization nor BM25 relevance. Legacy evaluation weights are compatibility-only.
- Long embedding/index writes hold one MySQL connection and the per-post state-row lock. Source edits remain unlocked until the final activation check. Throughput is bounded by the datasource pool and configured external model latency.
- A failed/timed-out staged vector batch or failed post-commit cleanup can leave inactive points in Qdrant. Current MySQL state always rejects them, but accumulated orphan vectors can lower vector recall within the bounded candidate window and consume disk. This phase does not add a durable orphan sweeper.
- Full rebuild progress remains per-process memory, as before. Restarts require restarting a rebuild; admin rebuild reports individual failures and can be retried.
- SHA256 is checked when available. Legacy source rows without a content hash rely on URL/ETag snapshot consistency; in-place external object mutation without metadata change cannot be detected solely from MySQL.
- No production datasource, volume or existing ES data was changed.

## Review follow-up — delayed deletion and bounded startup

- Outbox delete now calls `reconcileDeletedPost`, which takes the per-post state lock, locks/reads the current source row, and retains the active generation if the post is currently published with an eligible visibility. The explicit admin `deletePostChunks` still force-deletes. Actual deleted/unpublished sources still invalidate and clean their vectors.
- `/tmp/task2-red-stale-delete.log`: real MySQL regression published two generations, delivered an old delete through the actual CanalOutboxConsumerSearch and observed the current candidate disappear (expected UUID list, got empty).
- `/tmp/task2-green-stale-delete.log`: the same workflow now preserves the rebuilt version, verifies admin force deletion remains functional, and checks genuine source deletion still removes the projection. Consumer routing, admin backfill, and failed-write regressions included.
- Removed SearchIndexService's synchronous `@PostConstruct` full-body scan. Startup does not fetch every historical OSS body; explicit admin rebuild and normal event updates are the supported population paths.
- Go requires a non-null matching content hash before body matches; historical null-hash sources remain title/description-only in public search until their source fingerprint is populated.
