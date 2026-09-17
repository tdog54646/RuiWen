# Go 搜索入口、Qdrant 与 Redis Streams 第一阶段迁移计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** 交付无 Elasticsearch 运行依赖、Go 搜索入口、默认 Redis Streams 且可切 Kafka 的可运行过渡版本。

**Architecture:** Go API 负责搜索、建议、健康检查并代理尚未迁移的 Java API/SSE/WS。Java 保留现有业务，向量检索切 Qdrant，词法查询只用 MySQL LIKE。这个阶段不声称所有业务已改写为 Go。

**Tech Stack:** Go net/http + database/sql + MySQL driver；Java 21/Spring Boot；MySQL；Redis Streams（默认）；Kafka（可选）；Canal；Qdrant REST。

**Spec:** ../specs/2026-09-17-go-rag-architecture-design.md；2026-09-17 用户的新指示优先：ES 直接移除，搜索用 LIKE，不使用 FULLTEXT/ngram/BM25，Kafka 可选，默认 Redis Stream。

## Global Constraints

- 原有未提交修改最初隔离保留；用户后续确认是旧 demo 并要求删除，已按原始清单清理。工作路径 `.worktrees/go-search-streams`，实施分支 `feature/go-search-streams`；完成后快进集成到原功能分支 `feature/go-rag-architecture`。
- 不删除、重置或迁移真实 MySQL/Redis/OSS 数据；删除的是代码/部署中的 ES 依赖及随仓库分发的插件，已有运行数据卷保留。
- 阶段完成后默认部署必须仍提供现有 UI/API，不能用占位返回值代替旧功能。
- 认证、计数、SSE 事件、WS 由旧服务兼容；搜索的权限检查必须直接来自 MySQL 当前状态。
- SQL 使用参数绑定，LIKE 使用 `!` 转义字符，输入中的 `!`、`%`、`_` 按字面量搜索。列表最大 50，建议最大 20，搜索词最多 200 Unicode 字符。
- 共享表 `search_documents(post_id BIGINT UNSIGNED PRIMARY KEY, title VARCHAR(256), body MEDIUMTEXT NOT NULL, content_sha256 CHAR(64), updated_at TIMESTAMP(3))`；正文命中必须满足 `sd.content_sha256 <=> p.content_sha256`，且源文章公开并已发布。
- Go 默认监听 `:8080`，`LEGACY_BACKEND_URL=http://legacy-backend:8080`，`MYSQL_DSN` 必填；不以配置名伪装已实现的 Go Worker/CDC。
- 消息设置 `messaging.backend=${MESSAGE_BROKER:redis}`，只接受 `redis/kafka`。事件 Redis 使用 `EVENT_REDIS_HOST/PORT/PASSWORD`，默认回退普通 Redis；Compose 使用独立 redis-events。
- Qdrant 配置 `QDRANT_URL`、`QDRANT_API_KEY`、`QDRANT_COLLECTION`、Embedding 维度以当前配置为准；只使用 REST，不依赖 ES。
- Maven 操作通过 `python3 /tmp/ruiwen-migration-mvn.py ...` 串行化，避免共享 target 并发编译；各任务仅提交自己拥有的文件。
- 测试按行为编写，先失败后实现。真实服务测试使用独立任务容器，不连接宿主现有 3306/6379 服务。

## Task 1: Go API 与 MySQL LIKE 搜索

**Files:** 创建 `backend-go/` 模块、`cmd/api/main.go`、`internal/config/`、`internal/search/`、`internal/legacy/`、`internal/httpapi/`、Dockerfile、README、go.mod/go.sum；新增 Java `counter/api/CounterBatchController.java` 及对应测试。不改 Compose、pom、现有 Java search/RAG 文件。

**Interfaces:**
- Go `GET /api/search?q=&size=&tags=&after=` 返回现有 SearchResponse `{items,nextAfter,hasMore}` 与 FeedItemResponse 字段。
- `GET /api/search/suggest?prefix=&size=` 返回 `{items:[]}`。
- 搜索认证将 Bearer 原样转发内部 `GET /api/auth/me`，失败即拒绝搜索，不能信任客户端 userId；拒绝重定向，短超时，错误不回传敏感信息。
- 新 `POST /api/counter/knowpost/batch`（由旧 Spring Security 鉴权）接受 `{"ids":["12"]}`，返回 `{"items":{"12":{"likeCount":3,"favoriteCount":2,"liked":true,"faved":false}}}`，最多 50 IDs；通过既有 CounterService 获取真实值与当前 JWT 身份，不能伪造全 0。
- Go 搜索取得结果后一次请求批量互动；用同一 Bearer；失败返回 503，避免把错误展示成空数据。
- 未迁移路由通过 ReverseProxy 转发旧后端，SSE 及时 flush、WS upgrade 正常、取消向上传递；healthz 存活，readyz 检查 SQL 与旧 backend。
- 搜索 JOIN users、know_posts、search_documents；status=published、visible=public 必须在 SQL 中；标题/描述或已验证指纹的正文 LIKE；tags 为 OR 匹配，与现有行为一致；按 publish_time DESC、id DESC，游标绑定 q/tags、格式校验，过期旧 ES 游标返回明确 400；LIMIT size+1 推导 hasMore。
- 从 SQL 提取摘要为纯文本，不输出任意 HTML；输出 IDs 为字符串、空列表为 []。

- [x] 写 Go HTTP/查询边界、通配符、游标、权限与代理流式测试；Java 批量计数权限/参数测试。示例断言：
```go
if got := EscapeLike(`50%_!`); got != `50!%!_!!` { t.Fatalf("got %q", got) }
```
- [x] 执行 `go test ./...`，记录功能未实现导致的失败。
- [x] 完成配置、SQL repository、Go HTTP、legacy 认证/互动适配器和 Java 批量 endpoint；配置缺失应启动失败。
- [x] `go test -race ./...`、`go vet ./...`、`go build ./cmd/api`；真实 MySQL 集成测试覆盖公开/私有/删除/旧正文/字面量通配符/翻页；外部环境用 `TEST_MYSQL_DSN`，普通单测无需服务。
- [x] 单独提交并写报告。

## Task 2: 移除 Java ES，改 Qdrant 与 MySQL 投影

**Files:** 拥有 `backend/pom.xml` 中 ES 依赖；`config/ElasticsearchConfig.java`；`llm/rag/index/`、`llm/rag/search/HybridSearchService.java`、必要 model 配置；`admin/service/AdminIndexService.java`；`search/`（不改 `search/outbox`，与消息任务共享时先联系）；ES mapping resources；相关原有测试；新 migration SQL `deploy/mysql/migration-search-qdrant.sql` 与 `deploy/mysql/schema.sql` 末尾新表。不要改 application.yml（报告所需配置由主代理整合）。

**Interfaces:**
- 保持 RagIndexService、HybridSearchService、AdminIndexService 对现有调用者的公开业务接口；可以更新内部构造函数和对应测试。
- 删除 Java 对外 SearchController/SearchService/实现（Go 接管），保留 SearchIndexService 与消费者调用所需类。SearchIndexService 改把受控正文写入共享 search_documents。
- Qdrant REST client：HTTP 超时、API key、2xx/错误检查、维度校验；用确定性 UUID point ID；payload 过滤必须显式公开/本人私有，缺失权限拒绝。
- RAG SQL 切片投影支持 LIKE，不能声称仍是 BM25；两路 RRF 保留；模型/重排调用前批量或逐条核验 MySQL 当前文章权限、版本/指纹，索引旧权限不能授权。
- 索引新切片先全量写成功再激活该文章版本，旧任务晚完成不能覆写最新状态；失败不能删除仍有效的旧版本。用 MySQL 索引状态/版本与 deterministic ID；对同文章任务至少串行并在提交前复核源状态。
- 全量重建/管理统计必须可运行；移除 ES 的 alias/mapping 迁移语义，兼容管理 DTO 后提供 Qdrant collection 初始化/重建；不允许把后端不可用显示为成功的零统计。
- 创建安全 `CREATE TABLE IF NOT EXISTS` SQL（共享 search_documents schema 见上），支持既有库显式执行迁移；不在启动时破坏表。

- [x] 针对 Qdrant HTTP 操作、失败不激活、私有候选过滤、MySQL 权限变更、LIKE 转义编写失败测试。用本地 HTTP fixture 模拟实际 REST 契约，业务数据库边界可用 Mockito/JDBC stub。
- [x] 运行受影响测试并记录失败。
- [x] 实现替换并删除全部运行中的 ES 导入/配置类型；原 BM25 方法若仅用于兼容调用者，命名/注释清楚表明 LIKE 行为。
- [x] 运行相关 Java 测试与编译，测试不能依赖真实模型服务；提供供主代理真实 Qdrant 集成验证的命令。
- [x] 单独提交并写报告（表结构与配置名清单、保留的能力限制）。

## Task 3: Redis Streams 默认消息传输，Kafka 可选

**Files:** 新 `messaging/`；Kafka 配置类；counter/qa/relation/leaderboard/knowpost/search-outbox 下实际消息生产与监听类；对应测试。不改 pom、application.yml、Compose；保持搜索消费者调用 SearchIndexService/RagIndexService 的业务接口。

**Interfaces:**
- `MessagePublisher.publish(topic,key,payload)` 同步等待接收确认；redis/kafka 两种 Spring 条件实现。
- 复用现有 topic/group 契约与业务 handler；默认模式不得启动 Kafka listener 或要求 Kafka 可用。Kafka 模式正常启用手动 ACK、错误重试/死信；非法 mode 启动报错。
- Redis 流 `events:<topic>`，消息 fields 为 key/payload；每个既有消费组独立收到事件，从 0 初始化；首次组创建安全处理 BUSYGROUP。
- ACK 仅在业务成功后；失败 pending 保留、过期接管（XPENDING/XCLAIM 或 XAUTOCLAIM）、有界退避、可观测死信；写 DLT 失败不能 ACK 原消息。禁止无条件 MAXLEN 裁剪与 Pub/Sub 替代。
- 生命周期停止时取消阻塞读、join/有界等待，限制批量与并发；读取不同 group 不相互阻塞。
- Canal 仍采用 getWithoutAck → 全批 publish 成功 → ack；中途失败 rollback；类可保留旧名以降低迁移噪声但注释正确。
- 保留 Redis 位图 Outbox、relay、既有 dedup 行为；队列单独 Redis 连接不改变事实位图所在实例。
- 此阶段至少一次投递，不承诺 exactly-once 或零丢失；不得忽略抛出的后台错误。

- [x] 写默认模式无 Kafka、发布失败不 ACK、pending 恢复、两个组独立处理、死信后 ACK 的失败测试。
- [x] 运行受影响测试并记录失败。
- [x] 实现两种传输和所有生产者/消费者接线，保留业务行为。
- [x] 运行相关 Java 测试；提供真实 Redis 集成测试，以 `TEST_EVENT_REDIS_PORT` 等独立配置运行。
- [x] 单独提交并写报告；列出 application.yml 所需配置与消息恢复限制。

## Task 4: 部署、文档、集成和阶段收口

**Files:** 主代理拥有 docker-compose.yml、deploy/docker-compose.runtime.yml、deploy/nginx/default.conf、.env 示例、发布脚本、CI、README/DEPLOY_DOCKER.md、架构文档；删除 deploy/elasticsearch 分发目录；整合 application.yml。

- [x] 架构更新明确 LIKE / ES 立即退出运行栈 / Redis 默认，不把目标阶段能力标记为已经实现。
- [x] 默认 frontend → Go backend → legacy-backend；Nginx SSE/WS 保留；Qdrant、redis-events 加 healthcheck/持久卷，Canal 沿用现有进程启动依赖及持久卷；Kafka 和 Kafka UI 用 kafka profile，并去除默认依赖。
- [x] 新库 schema 包含迁移表；旧库先显式 migration，再构建/重启。原数据卷不删除。
- [x] 发布脚本打包两个后端镜像，Go Dockerfile/CI 进入验证；默认 env 不保留 ES。
- [x] 隔离 MySQL/Redis/Qdrant 实测：迁移幂等、Go LIKE 权限/正文、流式代理、向量 REST、Streams/Kafka 选项 Compose 渲染；运行 Go race/vet 与全部可离线 Java 测试。
- [x] 任务级与整分支审查通过；修复搜索错误响应与前端 `message` 字段不一致的问题，5 个新增回归场景先失败后通过，复审无遗留问题。
- [x] 仅提交迁移相关文件，已快进集成到原功能分支 `feature/go-rag-architecture` 并在主目录完成复测。原未提交修改已由用户确认是旧 demo 并要求删除；已按原始清单清理。

## 实施补充与验收

- Streams 第一阶段采用无过期所有权 key 的单活消费；逐个完成最早 pending 再读取新消息，避免加减计数重试乱序。异常退出需确认旧进程死亡后解除占用；不承诺自动故障转移，Kafka 继续可选。
- 普通启动不自动扫描全部 OSS 正文；历史投影由管理员显式重建。旧数据库先执行 `deploy/mysql/migration-search-qdrant.sql`。
- 已修复联调发现的批量 Redis SDS 反序列化问题，以及发布钩子沿用旧 IMAGE_TAG 和漏重启 Java 服务的问题。
- 最终去除旧 demo 后：Java 95 项测试，0 失败/0 错误、3 项外部视觉模型测试跳过；Go 5 个包竞态测试、vet、编译通过；两个消息模式的真实搜索/认证/点赞计数链路通过；MySQL/Redis/Qdrant 集成通过；发布钩子 2 项测试通过。
- 原主目录另有被 Git 忽略的本地 ES 评测实验，导致集成后的本地编译失败。35 个源文件、测试与数据文件已完整归档到 `.local/rag-reports/archived-es-evaluation-2026-09-17/`，逐文件 SHA-256 验证，未删除或纳入提交；移出源码路径后主目录的 Java、Go 与发布钩子测试全部通过。
- 未执行生产发布、真实 AI/OSS/ASR 请求、完整 Canal 服务集成和前端生产构建。SSE/WS 使用本地网络 fixture 验证。
