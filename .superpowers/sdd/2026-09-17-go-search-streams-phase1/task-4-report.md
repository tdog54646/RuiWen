# Task 4 — deployment, documentation and integration

Parent-owned deployment changes: Go backend entrypoint plus legacy-backend; default independent redis-events and Qdrant; Kafka/Kafka UI opt-in profile; ES service/environment/IK plugin artifacts removed without deleting old data volumes. Updated example environments, explicit migration/backfill and broker cutover instructions, offline three-application-image packaging, deployment hook default services, and Go/Java CI checks. Legacy stop grace is 60 seconds. Architecture separates current stage from later complete Go migration.

Additional integration fix: existing QaConfig unconditionally created NewTopic, making KafkaAdmin connect to Kafka even in Redis mode. RED: QaBrokerConfigurationTest 3 cases, 2 failed (default and explicit Redis). GREEN after ConditionalOnProperty on the topic bean: all 3 passed. Kafka retains topic provisioning. Task2 separately made its startup reporter conditional.

Checks already run:
- Dev and runtime Compose parse in redis and kafka modes. Programmatic assertions confirm ES absent, Kafka absent in default/present in optional profile, Go forwards to legacy-backend, event Redis separate, healthcheck uses Go readiness.
- Additive migration executed twice on isolated MySQL 8.4 successfully.
- Go Docker image builds passed, including the final rebuild after the shutdown fix.
- bash -n release packaging script, Python AST parse of hook, git diff --check passed.
- Real Java/Go startup exposed and fixed KafkaAdmin issue; authenticated MySQL search, suggestions, public filtering and literal wildcard passed. Counter flow exposed an existing raw-byte pipeline deserialization bug, fixed by Task1 with real Redis regression.

Final aggregate tests and fresh Redis/Kafka smoke were completed by the parent after removing the user-identified old demo: Java clean test/package reports 95 tests, 0 failures, 0 errors, 3 skipped external vision tests. See the final verification section below. No frontend bundle or real external AI/OSS/ASR call is part of acceptance; those product integrations remain through the Java proxy. No production services or data volumes were changed.

Operational limit chosen after ordering review: Streams uses fail-closed single active worker ownership without expiry; normal drain releases ownership, hard crashes require confirmed-dead operator recovery. Documented in DEPLOY_DOCKER.md; Kafka remains available for its partitioned consumer behavior. This avoids unsafe TTL takeover while an old handler can still write.

## Review follow-up

Fixed two release-hook findings: persistent IMAGE_TAG now follows the signed uploaded tag on successful deployment (explicit Compose child environment prevents inherited IMAGE_TAG override); failed deployment restores the prior env, while preserving private values/mode. Packaged hook Compose fallback now includes legacy-backend. Regression uses actual temporary tar extraction with a stub Docker boundary, runs two consecutive tags and verifies chosen/persisted tags, secret preservation and failure rollback. RED reproduced all findings; GREEN: 2 Python tests passed. Effective hook Compose configuration independently confirms legacy-backend in the default. These tests do not run a real release deployment or destructive Docker image pruning.

User explicitly identified pre-existing dirty auth/frontend changes as an old demo and instructed deletion. Parent verified their patch hash, then restored exactly those 20 tracked paths and deleted only the 3 copied untracked demo files. The final tests below ran without that demo baseline.

## Final verification — 2026-09-17

- Final source (without old demo): clean Java suite and package, 95 tests / 0 failures / 0 errors / 3 external vision skips. Existing real SMS and unrelated host Redis verification classes excluded; actual MySQL, Qdrant, Streams and binary Redis counter integrations explicitly enabled against isolated task services. Logs include known Mockito/JVM warnings and intentionally failing fixture logs; no claim of pristine output.
- Go: all 5 packages pass race tests, including a disposable actual MySQL database; vet and build pass. Docker image rebuild passes after shutdown fix.
- Runtime Redis mode: Java starts in about 4 seconds with Kafka pointed at a closed port; no KafkaAdmin connection attempt. Go readiness, auth proxy, unauthenticated search rejection, MySQL literal wildcard matching/public ACL, suggestions, like/unlike events and real batch counts pass. All counter-related groups reach zero lag and pending. Normal Java stop releases the owner key.
- Runtime Kafka mode: same end-to-end auth/search/interaction smoke passes; event Redis stream length does not increase and no Streams owner is acquired. Six Kafka listener groups receive assignments. Repeated with final clean Java build after demo deletion.
- Qdrant REST integration includes actual point writes, permission filters and collection validation; MySQL cases exercise stale source/visibility/version and delayed deletion. Source SQL migration runs twice safely.
- Dev/runtime Compose redis and kafka modes parse and satisfy routing/transport assertions. Release hook: 2 Python behavioral tests pass, packaged Compose default includes Java; release script shell syntax passes.
- Clean JAR inspection confirms no ES libraries/config classes or old Java public-search controller/service.

Not executed: production deployment, real provider embedding/chat/OSS/ASR calls, full Canal-server CDC integration, complete frontend production bundle or live signed HTTP hook deployment. SSE/WS proxying is covered by local network regression fixtures. CanaryCanal protocol behavior uses existing bridge unit tests; Canal continues using its existing process startup dependency in Compose (no new semantic readiness guarantee).

First milestone only: Java business modules/CDC/workers remain behind Go. Streams is single-active with manual crash recovery; LIKE scans have bounded results but no relevance engine; inactive Qdrant points may need cleanup and rebuild status is in memory. Later Go migration remains in the architecture roadmap.

## Whole-branch review

Independent final review found no Critical or Important issues. One minor compatibility issue was verified: the existing frontend reads `message`, while Go returned `error`. Go now exposes the public error through `message`. Five HTTP regression cases first failed on the old response, then passed after the fix: authentication, invalid size, legacy cursor, dependency failure and invalid suggestions. Go race tests across all 5 packages (with actual MySQL), vet and build passed again.

Scoped re-review approved the fix; final Go Docker rebuild passed. The implementation was fast-forwarded into the original `feature/go-rag-architecture` branch. Original-checkout verification initially exposed 35 ignored, untracked local ES evaluation source/test/data files that were absent from the reviewed checkout. They were moved intact outside Maven source roots to `.local/rag-reports/archived-es-evaluation-2026-09-17/`, with a SHA-256 manifest verifying every file. No tracked product code referenced them. They remain local and are not part of the migration commits.

After that local cleanup, clean test/package in the original checkout again reports Java 95 tests / 0 failures / 0 errors / 3 external vision skips. Go race tests in all 5 packages with actual MySQL, vet/build, 2 Python release-hook tests, shell syntax and diff whitespace checks pass. The final Java artifact has no ES or local evaluation classes. This is the accepted integrated result; main and remote branches were not changed.
