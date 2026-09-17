# RuiWen Docker deployment — Go migration stage 1

The public `backend` service is the Go API. `legacy-backend` retains the Java business modules during migration. Keyword search uses MySQL LIKE; RAG uses Qdrant and MySQL chunk projections. Redis Streams is the default message transport. Kafka is an optional profile. Elasticsearch and its IK plugin are no longer deployed.

## New installation

```bash
cp .env.example .env
# Edit passwords, provider credentials, and public addresses.
docker compose --env-file .env config --quiet
docker compose --env-file .env up -d --build
```

Set up TLS files before starting Nginx:

```text
certs/nginx/line68.cn_bundle.crt
certs/nginx/line68.cn.key
```

For local development without Nginx, start only infrastructure and the backend services; the frontend can run separately with `npm run dev`. Chat, embedding, OSS and voice features still require their corresponding provider credentials. Empty AI keys may prevent the transitional Spring AI modules from starting.

| Service | Default host address | Purpose |
| --- | --- | --- |
| nginx | HTTPS 443 / HTTP 80 | Browser entrypoint |
| backend | 127.0.0.1:8080 | Go search, auth adapter and HTTP/SSE/WebSocket proxy |
| legacy-backend | Container network only | Remaining Java APIs and workers |
| mysql | 127.0.0.1:3306 | Authoritative data, outbox, search and RAG projections |
| redis | 127.0.0.1:6379 | Existing cache, interaction state and deduplication |
| redis-events | 127.0.0.1:6380 | AOF-backed Streams with `noeviction` |
| qdrant | 127.0.0.1:6333 | Persistent vector collection |
| canal | 127.0.0.1:11111 | MySQL binlog reader |
| kafka / kafka-ui | 127.0.0.1:9092 / 18080 | Only enabled by the `kafka` profile |

The Compose overrides use internal DNS names and container ports. For host-side Go/Java processes, set `MYSQL_DSN`, JDBC/Redis settings, `EVENT_REDIS_PORT=6380`, `QDRANT_URL=http://localhost:6333`, and run Java on 58080 with Go on 8080.

## Upgrading an existing installation

Do this as a controlled cutover. Existing MySQL/Redis/OSS data remains authoritative. A new Qdrant collection must be rebuilt from that source; old ES indexes are not imported. Keep the same Compose project name and existing data-volume mapping.

1. Back up MySQL and existing cache/interaction Redis, preserve OSS objects, and record broker consumer positions. Export the current deployment configuration and retain the previous application images for rollback.
2. Pause writes and producers. Let the old Kafka groups finish, and resolve or record any DLT entries before changing the broker. Stop the old Java `backend` and Canal bridge. Do not start old and new bridges against the same Canal destination concurrently.
3. Apply the additive migration to the existing database. Docker initialization scripts run only on an empty MySQL volume, so an image upgrade alone will **not** add these tables:

   ```bash
   docker compose --env-file .env exec -T mysql sh -c \
     'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot "$MYSQL_DATABASE"' \
     < deploy/mysql/migration-search-qdrant.sql
   ```

   This creates `search_documents`, `rag_index_state` and `rag_chunks` with `IF NOT EXISTS`. It does not alter or erase source rows. Apply the repository's older migrations too if your installation predates them.

4. Merge the new example settings into your existing environment file. Default to `MESSAGE_BROKER=redis`, empty `COMPOSE_PROFILES`, and a new `QDRANT_COLLECTION=ruiwen_chunks_v1`. Ensure `OPENAI_EMBEDDING_DIMENSIONS` matches your embedding response. Compose runs a separate persistent event Redis; its password inherits `REDIS_PASSWORD` unless `EVENT_REDIS_PASSWORD` is set.
5. Check MySQL is using ROW binlogs with FULL row images. Match Canal credentials and the database/filter in `deploy/canal/conf/example/instance.properties`, the MySQL replication user, and `CANAL_*`. The checked-in Canal file targets database `ruiwen`; changing `MYSQL_DATABASE` requires changing this filter/config too.
6. Start the new infrastructure, Java modules and Go API using the new Compose file. Remove the obsolete ES container after stopping it, but **retain its old volume** until the new deployment is accepted. `docker compose up` does not delete orphaned containers automatically. Do not run `docker compose down -v`.
7. Sign in as an administrator and use `/admin/index` to run a full rebuild. Equivalent API calls with an administrator Bearer token:

   ```bash
   curl -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
     http://localhost:8080/api/admin/index/rag/rebuild-all
   curl -H "Authorization: Bearer $ADMIN_TOKEN" \
     http://localhost:8080/api/admin/index/rag/rebuild-all/status
   curl -H "Authorization: Bearer $ADMIN_TOKEN" \
     http://localhost:8080/api/admin/index/rag/stats
   ```

   The rebuild reads original content through the storage service and requires working OSS and embedding credentials. Inspect failures and retry before declaring historical body search/RAG complete. Title/description search can work before body projection backfill finishes. Legacy rows without `content_sha256` remain title/description-only in public search until their source fingerprints are safely populated and their projections rebuilt.
8. Verify search, private/public retrieval, post update/delete, interactions, conversation SSE and voice WebSocket. Inspect stream pending/DLT counts and Canal lag, then reopen writes.

If a rebuild fails, retain the source database and diagnose the failed source/provider operation. Do not erase all vector points to retry one post. Changing embedding models or dimensions requires a new collection and an explicit full rebuild.

The first-stage rebuild task status is process-local; a Java restart interrupts that job. Restart the full rebuild after recovery. Durable rebuild-job management is a later migration step.

## Switching message brokers

For a fresh deployment, select one transport in `.env` / `.env.docker`:

```dotenv
# Default; Kafka is not started.
MESSAGE_BROKER=redis
COMPOSE_PROFILES=
```

```dotenv
# Alternative; enables Kafka and Kafka UI.
MESSAGE_BROKER=kafka
COMPOSE_PROFILES=kafka
```

After changing values, recreate `legacy-backend`. Merely starting the Kafka profile does not change the application's transport.

For an existing deployment, pause writes, drain the old broker's groups and DLTs, stop producers/consumers, change configuration, restart, verify health, then resume. Redis stream IDs and Kafka offsets are unrelated: changing the setting does not transfer backlog or provide dual publishing. Keep the previous broker's data until the cutover has been checked.

Streams use `events:<topic>`, with independent consumer groups and `events:<topic>.DLT`. Consumers ACK only after success; pending deliveries are reclaimed and retried, and exhausted entries are acknowledged only after a confirmed DLT write. The deployment intentionally does not apply blind `MAXLEN` trimming, which could remove entries needed by lagging groups. Monitor disk usage and retention before sustained production traffic.

### Streams ownership and crash recovery

This stage permits one active Streams worker process per event Redis. A non-expiring, token-checked owner key (`events:worker:owner`) prevents another Java replica from consuming concurrently. Each group drains its oldest pending entry before reading new messages, preserving counter event order through retries. Normal shutdown releases ownership only after all worker threads have stopped. Do not horizontally scale `legacy-backend` in Streams mode.

After a hard crash, the retained owner key deliberately blocks restart. Confirm the old Java process/container is fully stopped, keep producers paused while recovering, inspect the owner key, then remove **only that key** and restart the single worker:

```bash
docker compose --env-file .env stop legacy-backend
# Confirm there is no other worker using this event Redis before proceeding.
docker compose --env-file .env exec redis-events sh -c \
  'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli GET events:worker:owner'
docker compose --env-file .env exec redis-events sh -c \
  'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli DEL events:worker:owner'
docker compose --env-file .env up -d legacy-backend
```

Never clear ownership while the previous process might still be running. Never clear the stream, pending entries or consumer groups to restart. The consumer resumes pending delivery from Redis. Fully automatic fenced failover is deferred; use Kafka if this operational limit is unsuitable. If `messaging.redis.worker-owner-key` is customized, use that same key for recovery; different worker keys must not be used to bypass single ownership on the same streams.

Delivery is at least once. Existing business deduplication remains in place; this stage does not promise end-to-end exactly-once or automatic replay from every outbox after broker data loss. Redis AOF `everysec` can lose recently acknowledged writes after a crash. Back up event Redis, retain binlogs/outbox data appropriately, and validate replay procedures for your required recovery objective.

## Health and troubleshooting

```bash
curl -f http://localhost:8080/healthz
curl -f http://localhost:8080/readyz
docker compose --env-file .env ps
docker compose --env-file .env logs --tail=100 backend legacy-backend canal
```

`/readyz` covers Go's MySQL and Java dependencies, not every asynchronous worker. Inspect Qdrant, broker consumers and Canal separately. A healthy Go process alone does not prove projection freshness.

For missing body/vector results, inspect this chain:

```text
MySQL outbox -> Canal -> bridge -> events:canal-outbox / Kafka canal-outbox
             -> consumer groups -> search_documents / rag_chunks / Qdrant
```

Check publication/visibility state, source-content fingerprint, access to OSS, embedding dimensions, pending messages and DLTs. Search reads current MySQL permissions and RAG revalidates candidates against current source rows.

## Release bundles

```bash
scripts/package_docker_release.sh 20260917
```

Outputs:

```text
dist/docker-release/ruiwen-20260917/
dist/docker-release/ruiwen-release-20260917.tgz
```

The bundle includes Go API, Java module and frontend images, runtime Compose, MySQL migrations, Canal and Nginx configuration. Infrastructure images are not included; preload those separately for an offline host. Secret environment files and TLS private keys are not packaged. The frontend build currently requires `NEXT_PUBLIC_GOOGLE_CLIENT_ID`.

Bootstrap a release:

```bash
tar -xzf ruiwen-release-20260917.tgz
cd ruiwen-20260917
docker load -i ruiwen-images-20260917.tar
cp .env.docker.example .env.docker
# Edit the file and install the TLS certificates.
docker compose --env-file .env.docker config --quiet
docker compose --env-file .env.docker up -d
```

For an existing database, run the upgrade procedure first, substituting `--env-file .env.docker` in commands. Keep `COMPOSE_PROJECT_NAME` consistent so a new release directory uses the existing named volumes.

## Deployment hook

The existing signed hook still verifies timestamp, HMAC, SHA-256 and archive paths, then loads application images and restarts services. Its default `DEPLOY_SERVICES` now includes `legacy-backend backend frontend nginx`. Existing hook environment files must be updated to include `legacy-backend` too. A successful upload persists its signed release tag in `.env.docker` and passes that tag to Compose; other private settings are preserved. A failed recreation restores the previous environment file, but does not automatically roll back partially recreated containers.

The hook does not execute database migrations or drain broker backlogs. Perform those steps manually before the first migration release; deploy the new infrastructure once before using routine hook updates.

```bash
scripts/package_deploy_hook.sh latest
# On the server, load the image and configure deploy-hook.env as before.
# On the development machine:
cp .env.deploy.example .env.deploy
# Configure the target and DEPLOY_SECRET.
scripts/deploy_release_hook.sh 20260917
```
