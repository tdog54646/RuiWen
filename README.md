<div align="center">
  <img src="./frontend/public/brand/line-logo-transparent.png" alt="Line" width="360" />

  <h3>Write once. Discover together. Ask your knowledge.</h3>

  <p>
    <a href="#quick-start">Quick Start</a> ·
    <a href="#how-it-works">How It Works</a> ·
    <a href="#features">Features</a> ·
    <a href="#configuration">Configuration</a> ·
    <a href="#deployment">Deployment</a> ·
    <a href="#troubleshooting">Troubleshooting</a>
  </p>

  <p>
    <img alt="Java 21" src="https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white" />
    <img alt="Spring Boot 3.2" src="https://img.shields.io/badge/Spring_Boot-3.2-6DB33F?logo=springboot&logoColor=white" />
    <img alt="Next.js 16" src="https://img.shields.io/badge/Next.js-16-000000?logo=nextdotjs&logoColor=white" />
    <img alt="React 19" src="https://img.shields.io/badge/React-19-61DAFB?logo=react&logoColor=111827" />
    <a href="./LICENSE"><img alt="MIT License" src="https://img.shields.io/badge/License-MIT-2563EB" /></a>
  </p>
</div>

Line is a self-hosted knowledge platform that brings a Markdown community, a private knowledge base, and a memory-aware AI assistant into one product.

Publish ideas for others to discover, keep private notes searchable only by you, and use retrieval-augmented conversations to turn everything you have written into useful answers.

> [!NOTE]
> The product name is **Line**. The repository path, Java application name, database name, Docker images, and some index names still use `RuiWen` or `ruiwen` for compatibility with existing data and deployments.

> Migration in progress: Go owns keyword search and the HTTP entrypoint. The remaining API, RAG workers and Canal bridge still run in Java behind the Go proxy. Elasticsearch has been removed; Redis Streams is the default broker, and Kafka is optional. See the [architecture](./docs/superpowers/specs/2026-09-17-go-rag-architecture-design.md) and [implementation plan](./docs/superpowers/plans/2026-09-17-go-search-streams-phase1.md).

---

## Quick Start

The full stack runs with Docker Compose.

### Requirements

- Docker 24+
- Docker Compose v2
- At least 4 CPU cores and 8 GB of memory recommended
- API credentials for the AI or storage capabilities you plan to enable

### 1. Create your environment file

```bash
cp .env.example .env
```

At minimum, configure the providers you need:

```dotenv
DEEPSEEK_API_KEY=
OPENAI_API_KEY=

OSS_ACCESS_KEY_ID=
OSS_ACCESS_KEY_SECRET=
OSS_BUCKET=

# Required only for voice input
DASHSCOPE_ASR_API_KEY=
```

The example file contains development-only default passwords. Replace every MySQL, Redis, Canal, and deployment secret before using Line in production.

### 2. Add HTTPS certificates

The complete Compose stack exposes Line through Nginx and expects:

```text
certs/nginx/line68.cn_bundle.crt
certs/nginx/line68.cn.key
```

```bash
mkdir -p certs/nginx
```

For source-level frontend and backend development, you can skip Nginx and the certificates.

### 3. Validate and start

```bash
docker compose --env-file .env config
docker compose --env-file .env up -d --build
```

Check the stack:

```bash
docker compose --env-file .env ps
docker compose --env-file .env logs -f backend
```

| Service | Default address |
| --- | --- |
| Web | `https://localhost` |
| Backend API | `http://localhost:8080` |
| MySQL | `127.0.0.1:3306` |
| Redis | `127.0.0.1:6379` |
| Event Redis | `127.0.0.1:6380` |
| Qdrant | `http://127.0.0.1:6333` |
| Kafka / Kafka UI (optional profile) | `127.0.0.1:9092` / `127.0.0.1:18080` |

For Kafka, set both `MESSAGE_BROKER=kafka` and `COMPOSE_PROFILES=kafka` before starting the stack. Keep `MESSAGE_BROKER=redis` and an empty `COMPOSE_PROFILES` for the default. Follow the [broker cutover procedure](./DEPLOY_DOCKER.md#switching-message-brokers) when moving existing data.

---

## Why Line

Most knowledge tools make you choose between publishing, private retrieval, and AI assistance. Line keeps them in one loop:

| Write | Discover | Ask |
| --- | --- | --- |
| Compose Markdown in Monaco Editor, save drafts, publish selectively, and export posts as PDF. | Browse a public feed, follow writers, search by text and tags, and surface useful work through rankings. | Search public knowledge plus your own private library through hybrid RAG, then continue the answer in a remembered conversation. |

Public writing becomes community knowledge. Private writing remains user-scoped. Both can become context for the person who is allowed to retrieve them.

---

## How It Works

### Current migration stage

```mermaid
flowchart TB
    User[Browser] --> Nginx[Nginx]
    Nginx --> Frontend[Next.js]
    Nginx --> Go[Go API and proxy]
    Frontend --> Go
    Go -->|search and suggestions: LIKE| MySQL[(MySQL)]
    Go -->|remaining REST, SSE, WebSocket| Java[Legacy Java modules]
    Java --> MySQL
    Java --> Redis[(Cache and interaction Redis)]
    Java --> Qdrant[(Qdrant vectors)]
    Java --> Providers[OSS, chat, embeddings, ASR]
    MySQL -->|outbox binlog| Canal
    Canal --> Bridge[Java CDC bridge]
    Bridge --> Events[Redis Streams by default / Kafka optional]
    Events --> Workers[Java event consumers]
    Workers --> MySQL
    Workers --> Qdrant
```

The target is a modular Go application with separate API and worker processes. This first executable stage keeps existing business routes available while moving search and replacing the middleware. It is not yet a complete Java-to-Go rewrite.

### From Markdown to searchable knowledge

A post transaction updates MySQL and its outbox. Canal forwards committed changes to the configured broker. Consumers build a MySQL text projection (`search_documents`) and Qdrant vector points with versioned chunks (`rag_chunks`, `rag_index_state`). Embeddings are written before activating a new chunk version; a failed build cannot activate a partial index.

Public search uses parameterized `LIKE` on title, description and a current body projection. `%`, `_` and the escape character are treated literally. Results require current `published` and `public` status, use tag filters and stable publish-time/ID pagination. LIKE is substring matching without Chinese segmentation or relevance ranking; large collections need measured latency and query limits.

### From a question to a streamed answer

```mermaid
flowchart LR
    Question[Question and user scope] --> Vector[Qdrant vector candidates]
    Question --> Keyword[MySQL LIKE chunk candidates]
    Vector --> Verify[Current MySQL permission and active-version check]
    Keyword --> Verify
    Verify --> RRF[Reciprocal Rank Fusion]
    RRF --> Rerank[Optional reranker]
    Rerank --> LLM[Conversation history, memory and chat model]
    LLM --> SSE[SSE through Go and Nginx]
```

For `all`, retrieval includes public posts plus the current user's non-public posts. For `private`, it includes only that user's non-public posts. Candidate content is checked against current MySQL publication, ownership, visibility and content-version state before being sent to reranking or answer generation. Stale vector metadata must not grant access.

Existing installations must run the additive SQL migration and rebuild projections before body search and RAG have full historical coverage. See [upgrade instructions](./DEPLOY_DOCKER.md#upgrading-an-existing-installation).

---

## Features

| Area | What is included |
| --- | --- |
| Markdown authoring | Monaco Editor, GFM, syntax highlighting, drafts, publishing, editing, pinning, soft deletion, content fingerprints, PDF export, and AI-generated descriptions |
| Community | Public feed, profiles, following and followers, likes, favorites, interaction counts, and popularity rankings |
| Search | Go API, MySQL LIKE, tag filters, suggestions, and cursor pagination |
| Private RAG | Structure-aware chunking, Qdrant vector search, MySQL LIKE candidates, RRF fusion, optional reranking, and query-time user isolation |
| AI conversations | Multi-turn chat, SSE streaming, saved conversations and messages, conversation rename/delete, retrieval context, and recent-history prompts |
| User memory | Manual memory management and AI summaries generated asynchronously from recent conversations through Redis Streams or Kafka |
| Voice input | JWT-authenticated WebSocket relay to DashScope real-time ASR |
| Authentication | Email or phone registration, verification codes, password reset, JWT refresh, Google sign-in, and login auditing |
| Administration | User, role, post, visibility, conversation, memory, registration, settings, audit, and RAG-index management |
| Operations | Docker Compose, Nginx, health checks, Kafka UI profile, offline release bundles, and an HMAC-signed deployment hook |

---

## Technology Stack

| Layer | Technologies |
| --- | --- |
| Frontend | Next.js 16, React 19, TypeScript, Tailwind CSS 4, Radix UI, Monaco Editor, Framer Motion |
| Backend | Go HTTP entrypoint and search; transitional Java 21 / Spring Boot 3.2 modules |
| AI | DeepSeek Chat, OpenAI-compatible embeddings, optional reranker, DashScope real-time ASR |
| Search and RAG | MySQL LIKE, Qdrant, RRF |
| Data and cache | MySQL 8, Redis 7, Caffeine, Redisson |
| Async pipeline | Canal, Redis Streams (default), Kafka (optional), transactional outbox |
| File storage | Aliyun OSS with presigned uploads |
| Deployment | Docker, Docker Compose, Nginx, HMAC deployment hook |

---

## Repository Layout

```text
.
├── backend-go/                      # Go search API, legacy adapter and streaming proxy
├── backend/                         # Transitional Spring Boot modules
│   ├── Dockerfile
│   ├── pom.xml
│   └── src/main/
│       ├── java/com/tongji/
│       │   ├── admin/               # Administration APIs and services
│       │   ├── asr/                 # Real-time speech WebSocket
│       │   ├── auth/                # Authentication, JWT, verification, audit
│       │   ├── counter/             # Likes, favorites, async counters
│       │   ├── knowpost/            # Posts, feed, cache, PDF export
│       │   ├── leaderboard/         # Rankings
│       │   ├── llm/                 # Chunking, embeddings, retrieval
│       │   ├── profile/             # User profiles
│       │   ├── qa/                  # Conversations and user memory
│       │   ├── relation/            # Follow graph and outbox
│       │   ├── search/              # MySQL text projection and index sync
│       │   └── storage/             # OSS presigned uploads
│       └── resources/
│           ├── application.yml
│           ├── mapper/
│           ├── qa-prompts/
│           └── keys/
├── frontend/                        # Next.js App Router frontend
│   ├── app/                         # Pages and routes
│   ├── components/                  # Product, Markdown, AI, and admin UI
│   ├── lib/                         # API clients, types, utilities
│   └── public/                      # Static and brand assets
├── deploy/
│   ├── canal/                       # Canal configuration
│   ├── hook/                        # Automated deployment hook
│   ├── mysql/                       # Schema and migration SQL
│   ├── nginx/                       # HTTPS, API, and WebSocket proxy
│   └── docker-compose.runtime.yml   # Release runtime stack
├── docs/                            # README and architecture assets
├── scripts/                         # Packaging, deployment, and seed scripts
├── docker-compose.yml               # Complete local stack
├── .env.example                     # Local Docker configuration
├── .env.docker.example              # Server runtime configuration
├── .env.deploy.example              # Deployment-hook configuration
└── DEPLOY_DOCKER.md                 # Detailed deployment guide
```

---

## Local Development

### Start infrastructure

```bash
cp .env.example .env
docker compose --env-file .env up -d mysql redis redis-events qdrant canal
```

### Start the Java modules and Go API

Export connection and provider variables from your environment or IDE configuration; Maven and Go do not automatically load the root `.env` file. Use separate ports for the two processes:

```bash
# Terminal 1: use the configured MySQL/Redis passwords from your .env.
cd backend
SERVER_PORT=58080 EVENT_REDIS_PORT=6380 MESSAGE_BROKER=redis mvn spring-boot:run
```

```bash
# Terminal 2: MYSQL_DSN must contain your actual MySQL connection settings.
cd backend-go
LISTEN_ADDR=:8080 LEGACY_BACKEND_URL=http://localhost:58080 go run ./cmd/api
```

```bash
curl http://localhost:8080/healthz
curl http://localhost:8080/readyz
```

`/healthz` checks the Go process; `/readyz` checks its MySQL and Java dependencies. Search requests require the same Bearer token as before.

### Start the frontend

```bash
cd frontend
npm install
NEXT_PUBLIC_API_BASE_URL=http://localhost:8080 npm run dev
```

Open `http://localhost:3000`.

---

## Configuration

### AI and RAG

| Variable | Purpose |
| --- | --- |
| `DEEPSEEK_API_KEY` | Chat and AI-summary credentials |
| `DEEPSEEK_BASE_URL` | Chat API endpoint |
| `DEEPSEEK_MODEL` | Chat model name |
| `OPENAI_API_KEY` | OpenAI-compatible embedding credentials |
| `OPENAI_BASE_URL` | Embedding API endpoint |
| `OPENAI_EMBEDDING_MODEL` | Embedding model name |
| `OPENAI_EMBEDDING_DIMENSIONS` | Embedding vector dimensions |
| `QDRANT_URL`, `QDRANT_API_KEY`, `QDRANT_COLLECTION` | Vector store endpoint and collection |

`OPENAI_EMBEDDING_DIMENSIONS` must match the Qdrant collection. Changing the embedding model or dimensions requires a new collection and an explicit rebuild; do not reuse incompatible vectors.

### Data and middleware

| Variable | Purpose |
| --- | --- |
| `SPRING_DATASOURCE_URL`, `DB_USERNAME`, `DB_PASSWORD` | MySQL connection |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` | Redis connection |
| `MESSAGE_BROKER` | `redis` (default) or `kafka` |
| `EVENT_REDIS_HOST`, `EVENT_REDIS_PORT`, `EVENT_REDIS_PASSWORD` | Independent event Redis connection |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka brokers when selected |
| `MYSQL_DSN`, `LEGACY_BACKEND_URL`, `LISTEN_ADDR` | Go runtime settings |
| `CANAL_ENABLED`, `CANAL_HOST`, `CANAL_DESTINATION` | Canal synchronization |

The Canal username, password, destination, and filter must agree across the application configuration, Canal instance configuration, and MySQL initialization.

### Files, speech, and administration

| Variable | Purpose |
| --- | --- |
| `OSS_ENDPOINT`, `OSS_BUCKET` | OSS service and bucket |
| `OSS_ACCESS_KEY_ID`, `OSS_ACCESS_KEY_SECRET` | OSS credentials |
| `OSS_PUBLIC_DOMAIN` | Public file domain |
| `DASHSCOPE_ASR_API_KEY` | Real-time speech credentials |
| `ASR_WS_URL`, `ASR_MODEL` | Speech WebSocket and model |
| `ADMIN_BOOTSTRAP_ENABLED` | Enable the initial super-admin bootstrap |
| `ADMIN_BOOTSTRAP_IDENTIFIER` | Email or phone promoted at startup |

JWT uses the development RSA key pair at:

```text
backend/src/main/resources/keys/private.pem
backend/src/main/resources/keys/public.pem
```

Replace these keys and distribute the production pair securely.

---

## Application Routes

| Path | Page |
| --- | --- |
| `/login` | Sign in |
| `/register` | Create an account |
| `/reset-password` | Reset a password |
| `/app` | Community home |
| `/app/posts/create` | Markdown authoring |
| `/app/posts/[id]` | Post details |
| `/app/qa` | RAG chat and user memory |
| `/app/search` | Keyword search |
| `/app/leaderboard` | Rankings |
| `/app/profile` | Current-user profile |
| `/app/profile/[userId]` | Public user profile |
| `/admin` | Administration dashboard |
| `/admin/index` | RAG index management |
| `/admin/conversations` | AI conversation audit |
| `/admin/memories` | User-memory management |

### API groups

| Prefix | Capability |
| --- | --- |
| `/api/auth` | Registration, sign-in, refresh, sign-out, password reset |
| `/api/profile` | Profiles and avatars |
| `/api/knowposts` | Drafts, publishing, feed, details, AI descriptions, PDF, RAG rebuild |
| `/api/qa` | Streaming chat, conversations, user memory |
| `/api/search` | Search and suggestions |
| `/api/relation` | Follow relationships |
| `/api/action` | Like and favorite actions |
| `/api/counter` | Interaction counts |
| `/api/leaderboards` | Rankings |
| `/api/storage` | OSS presigned uploads |
| `/api/admin` | Administration |
| `/ws/asr` | JWT-authenticated real-time speech |
| `/actuator` | Health and runtime status |

Public feeds, public post details, public PDF exports, leaderboards, and selected authentication endpoints allow anonymous access. Other business APIs require JWT authentication. `/api/admin/**` requires an administrator role.

---

## Testing and Builds

Go:

```bash
cd backend-go
go test -race ./...
go vet ./...
go build ./cmd/api
```

Java modules (offline suite excludes existing external SMS/Redis verification tests):

```bash
cd backend
mvn '-Dtest=!GuoYangCodeSenderTest,!ClearEntityCountsVerificationTest' test
mvn -DskipTests package
```

Tests that explicitly require a live MySQL, Qdrant or event Redis are opt-in; consult the test class configuration before enabling them. Never point integration fixtures at a production database.

Frontend:

```bash
cd frontend
npm run lint
npm run build
```

Compose validation:

```bash
docker compose --env-file .env config
```

---

## Deployment

See [DEPLOY_DOCKER.md](./DEPLOY_DOCKER.md) for the complete private-deployment workflow.

### Build an offline release

```bash
scripts/package_docker_release.sh 20260716
```

Artifacts:

```text
dist/docker-release/ruiwen-20260716/
dist/docker-release/ruiwen-release-20260716.tgz
```

Release bundles contain frontend, Go API and Java module images plus runtime configuration. Infrastructure images are pulled separately; preload them for a fully offline deployment. They exclude `.env`, `.env.docker`, `.env.deploy`, and other secret files.

### Deploy through the signed hook

```bash
cp .env.deploy.example .env.deploy
vim .env.deploy
scripts/deploy_release_hook.sh 20260716
```

Deployment requests use a timestamp, SHA-256 digest, and HMAC signature. The server-side hook verifies the signature and archive path, loads the images, and restarts the runtime stack with Docker Compose.

---

## Troubleshooting

### A published post is missing from search or RAG

Inspect the pipeline in order:

```text
MySQL outbox
  -> Canal
  -> CDC bridge
  -> Redis events:canal-outbox (or Kafka canal-outbox)
  -> independent consumer groups
  -> MySQL projections and Qdrant
```

Also verify:

- The post status is `published`.
- The backend container can access the post's Markdown `contentUrl`.
- Canal credentials, instance name, and filter are consistent.
- The relevant consumer group has no stuck pending entries or dead-letter backlog. Redis keys use `events:<topic>` and `events:<topic>.DLT`.
- The embedding response dimensions match the Qdrant collection.
- The additive migration and historical rebuild have completed.
- A failed or outdated body projection is not being used: title/description search still uses current MySQL rows.

### Can another user retrieve my private posts?

Private retrieval is scoped to its owner. Qdrant filters are followed by a current MySQL permission and version check, so an outdated vector cannot authorize access after a visibility change.

### Voice input cannot connect

- Set `DASHSCOPE_ASR_API_KEY`.
- Confirm Nginx proxies `/ws/asr` as a WebSocket connection.
- When the browser uses `wss://`, verify the HTTPS certificate.
- Send a valid JWT during the WebSocket handshake.

---

## License

Line is available under the [MIT License](./LICENSE).
