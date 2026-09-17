# Task 4 — deployment, documentation and integration

Parent-owned deployment changes: Go backend entrypoint plus legacy-backend; default independent redis-events and Qdrant; Kafka/Kafka UI opt-in profile; ES service/environment/IK plugin artifacts removed without deleting old data volumes. Updated example environments, explicit migration/backfill and broker cutover instructions, offline three-application-image packaging, deployment hook default services, and Go/Java CI checks. Legacy stop grace is 60 seconds. Architecture separates current stage from later complete Go migration.

Additional integration fix: existing QaConfig unconditionally created NewTopic, making KafkaAdmin connect to Kafka even in Redis mode. RED: QaBrokerConfigurationTest 3 cases, 2 failed (default and explicit Redis). GREEN after ConditionalOnProperty on the topic bean: all 3 passed. Kafka retains topic provisioning. Task2 separately made its startup reporter conditional.

Checks already run:
- Dev and runtime Compose parse in redis and kafka modes. Programmatic assertions confirm ES absent, Kafka absent in default/present in optional profile, Go forwards to legacy-backend, event Redis separate, healthcheck uses Go readiness.
- Additive migration executed twice on isolated MySQL 8.4 successfully.
- Go Docker image built successfully before review fixes; final build will be rerun for changed Go sources.
- bash -n release packaging script, Python AST parse of hook, git diff --check passed.
- Real Java/Go startup exposed and fixed KafkaAdmin issue; authenticated MySQL search, suggestions, public filtering and literal wildcard passed. Counter flow exposed an existing raw-byte pipeline deserialization bug, fixed by Task1 with real Redis regression.

Final aggregate tests and fresh full-chain Redis/Kafka smoke remain to be completed by the parent; this report does not claim those are finished. No frontend bundle or real external AI/OSS/ASR call is part of acceptance; those product integrations remain through the Java proxy. No production services or data volumes were changed.

Operational limit chosen after ordering review: Streams uses fail-closed single active worker ownership without expiry; normal drain releases ownership, hard crashes require confirmed-dead operator recovery. Documented in DEPLOY_DOCKER.md; Kafka remains available for its partitioned consumer behavior. This avoids unsafe TTL takeover while an old handler can still write.
