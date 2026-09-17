# RuiWen Go 重构架构设计

日期：2026-09-17

状态：架构草案，可评审；尚未开始业务代码迁移

功能分支：`feature/go-rag-architecture`

调研基线：`main` 的 `8e82b8e`，结合当前工作区已有的认证、注册与前端修改

## 1. 设计结论与边界

建议目标架构为：**保留 Next.js 前端，后端改为 Go 模块化单体，使用 MySQL 存储业务事实，Redis 提供缓存与实时读模型，Canal 订阅事务 Outbox，默认通过 Redis Streams 分发事件，Qdrant 承担向量检索。Kafka 保留为可替换的消息适配器。**

本轮交付架构文档与功能分支。文中目录、表结构、进程、指标和迁移步骤均为设计，不表示已经实现或经过压测。现有未提交修改不纳入文档提交，也不回退。

用户已明确的要求：Go、MySQL、Redis、Canal；Kafka 可选并允许 Redis 替代；先完成架构文档。已确认最终移除 Elasticsearch，由 Qdrant 做向量检索、MySQL 全文检索补充关键词搜索。

尚未确认的条件采用以下草案假设，不视为用户已经选择：

| 条件 | 草案采用的假设 | 改变后的影响 |
| --- | --- | --- |
| 使用规模 | 个人或小团队，先单机 Docker Compose | 若强调生产高可用或长期事件回放，优先 Kafka 与多节点部署 |
| 现有数据 | 保留用户、文章、对象文件、会话、记忆、关注、点赞和收藏 | 若允许空库重建，可省去历史数据回填与兼容窗口 |
| 前端 | 保留当前 Next.js/React 界面和 API 契约 | 前端重写另立项目范围 |
| 模型与存储 | 继续使用可配置的外部聊天、Embedding、重排、视觉、ASR 和 OSS 服务 | 本地模型需要额外评估算力和推理部署 |

Elasticsearch 退役已确认，不属于上述假设。允许迁移期间暂存 ES 做对比和回滚，最终运行栈不包含 ES；不能通过放弃已有搜索能力来完成退役。

不在本次重构中新增微服务集群、Kubernetes、服务网格或新的组织/租户权限体系。现有用户级私有知识隔离必须保留。

## 2. 当前架构：基于实现的梳理

### 2.1 系统形态

目前是一个前后端分离的知识社区与 AI 知识库：前端 Next.js 16.1.6、React 19.2.3；后端 Java 21、Spring Boot 3.2.4、Spring Security、MyBatis、Spring AI。版本以当前 `package.json` 和 `pom.xml` 为准。

后端以单个 Spring Boot 应用运行，同时承担 HTTP、SSE、WebSocket、定时任务、Canal 桥接和 Kafka 消费。MySQL、Redis、Kafka、Elasticsearch、Canal、Nginx 已经存在于 Compose 中；本次不是从零引入这些中间件。

```mermaid
flowchart LR
    B[浏览器] --> N[Nginx]
    N --> F[Next.js 前端]
    N --> J[Spring Boot 单体]
    J --> M[(MySQL)]
    J --> R[(Redis 与本地缓存)]
    J --> E[(Elasticsearch 全文与向量)]
    J --> O[OSS 正文与图片]
    J --> AI[聊天 / Embedding / 重排 / 视觉 / ASR]
    M --> C[Canal]
    C --> BR[Java CanalKafkaBridge]
    BR --> K[Kafka]
    J --> K
    K --> W[Java 消费者]
    W --> E
    W --> R
    W --> M
```

### 2.2 模块与迁移责任

| 当前模块 | 当前能力 | Go 目标模块 |
| --- | --- | --- |
| `auth`、`profile`、`user` | 邮箱/手机注册、验证码、密码、Google 登录、JWT、个人资料、登录日志 | `identity`、`profile` |
| `knowpost`、`storage` | Markdown 草稿、发布、编辑、可见性、置顶、删除、OSS 上传、PDF | `content`、`storage`、`export` |
| `relation` | 关注/粉丝、游标列表、Outbox 事件 | `social` |
| `counter`、`leaderboard` | 点赞收藏位图、异步聚合、用户计数、排行榜 | `interaction`、`ranking` |
| `search` | 全文搜索、标签、排序、高亮、建议、游标 | `search` |
| `llm/rag` | Markdown 分块、Embedding、向量/BM25 召回、RRF、去重与可选重排 | `retrieval`、`indexing` |
| `qa`、`llm/service`、`llm/vision` | 多会话、SSE、用户记忆、检索工具、生成文章草稿、图片识别 | `conversation`、`memory`、`ai` |
| `asr` | `/ws/asr` 语音 WebSocket 中继 | `speech` |
| `admin`、`systemconfig` | 用户角色、内容、问答、记忆、注册配置、索引运维 | `admin`、`settings` |

### 2.3 三条关键数据链路

**文章与索引。** 正文主要保存在 OSS，`know_posts` 保存对象引用、摘要、状态和指纹。发布等操作在 MySQL 事务内写业务数据和 `outbox`。Canal 订阅 `ruiwen.outbox`，Java 桥接器拉取未确认批次，等待 Kafka 发送成功后才 ACK；失败则 rollback。搜索消费者刷新公共全文文档和 RAG 切片。全文索引只接收公开且已发布文章；RAG 索引还包含已发布的非公开文章，检索时按用户过滤。

**互动与榜单。** 点赞、收藏的事实状态目前在 Redis 分片位图中。Lua 原子修改位图和 Redis Outbox，再投递 Kafka；失败由 relay 补发。关注关系则写 MySQL 与事务 Outbox。因而当前 Redis 不能整体视为可丢弃缓存，迁移必须单独导出位图事实。

**问答。** `QaChatService.streamChat` 先校验会话归属、持久化问题、读取历史与用户记忆，再调用聊天模型。检索由模型按需调用工具触发，并非每个问题都先固定执行 RAG。现有工具还包括生成文章草稿和图片识别。草稿需用户在界面确认后经普通发布 API 发布。流式回答结束或取消后保存答案，并按阈值触发异步记忆更新。

### 2.4 必须解决的架构差异

1. **ES 同时承担两类能力。** Qdrant 迁移只解决向量部分，中文全文、建议、高亮和稳定翻页必须另有实现。
2. **异步索引的 ACL 会过期。** 当前 RAG 的候选过滤和结果校验都依赖索引元数据；文章从公开改私有到索引更新之间，需要增加 MySQL 权限复核，不能仅复制已有过滤条件。
3. **全文与向量索引在同一消费流程中串行处理。** Embedding 慢或失败会拖延该流程；目标拆分消费组与资源池。
4. **不能把 Java 类逐一翻译成 Go。** HTTP 请求、长连接、CDC 与计算任务需要明确生命周期、取消与并发上限。
5. **聊天持久化需要可恢复状态机。** 当前答案通过异步订阅保存；新架构应明确断连、进程崩溃与存储失败的结果。
6. **仓库不等于生产实况。** 本次未连接线上数据库、未统计真实流量；现有初始化 SQL 不证明运行中的数据库完全一致。

### 2.5 调研证据

结构发现优先使用 codebase-memory-mcp 的 `search_graph`、`trace_path` 和 `get_code_snippet`，并检查引用路径的索引覆盖。调用图包含启发式边，结论以实际源码为准。`deploy/` 未纳入图索引，已直接读取配置和 SQL；被忽略的本地 RAG 评测目录不作为已验证的测试资产。

| 证据 | 支持的结论 |
| --- | --- |
| [后端依赖](../../../backend/pom.xml)、[前端依赖](../../../frontend/package.json) | 当前语言、框架和客户端依赖 |
| [运行栈](../../../deploy/docker-compose.runtime.yml)、[初始化表结构](../../../deploy/mysql/schema.sql) | 已有组件、业务表与 OSS 正文引用 |
| [文章服务](../../../backend/src/main/java/com/tongji/knowpost/service/impl/KnowPostServiceImpl.java) | 发布/可见性修改、事务 Outbox、缓存失效 |
| [CanalKafkaBridge](../../../backend/src/main/java/com/tongji/relation/outbox/CanalKafkaBridge.java) | 发送成功后 ACK、rollback、以表名作 Kafka key |
| [搜索消费者](../../../backend/src/main/java/com/tongji/search/outbox/CanalOutboxConsumerSearch.java) | 全文和 RAG 更新在同一消费流程 |
| [RAG 索引](../../../backend/src/main/java/com/tongji/llm/rag/index/RagIndexService.java) | 私有内容、指纹、先写新切片再清旧切片 |
| [混合检索](../../../backend/src/main/java/com/tongji/llm/rag/search/HybridSearchService.java) | 用户隔离与基于索引元数据的二次检查 |
| [全文检索](../../../backend/src/main/java/com/tongji/search/service/impl/SearchServiceImpl.java) | ES 排序、建议、高亮和游标 |
| [互动服务](../../../backend/src/main/java/com/tongji/counter/service/impl/CounterServiceImpl.java) | Redis 位图与 Redis Outbox 是互动事实链路 |
| [问答服务](../../../backend/src/main/java/com/tongji/qa/service/QaChatService.java) | 工具调用、流式消息、答案保存与记忆更新 |
| [前端 SSE 契约](../../../frontend/lib/types/qa.ts)、[前端聊天请求](../../../frontend/lib/api/qa-chat.ts) | 请求字段和事件类型兼容要求 |
| [Nginx 配置](../../../deploy/nginx/default.conf)、[RAG 配置](../../../backend/src/main/resources/application.yml) | SSE/WS 代理、当前检索参数 |

## 3. 方案比较与向量数据库推荐

### 3.1 三种可行组合

| 方案 | 组成 | 收益 | 代价与使用条件 |
| --- | --- | --- | --- |
| A：精简目标，草案首选 | Go + MySQL + Redis Streams + Canal + Qdrant | 去掉 Kafka/ES 两类运行服务；技术栈接近用户要求 | 需要 Canal→Streams 桥接；全文搜索效果须重新验收 |
| B：保留 Kafka | Go + MySQL + Redis + Canal + Kafka + Qdrant | 沿用现有消息基础设施；独立消费、积压和回放更自然 | 多维护 Kafka；仍需解决 ES 全文搜索替代 |
| C：迁移过渡，非最终方案 | A 或 B，暂存 ES 仅做全文/BM25 对照 | 延续中文搜索基线并支持回滚 | 存储引擎最多；用户已确认最终退役 ES |

先推荐 A，但这不是性能测量结论。如果实际目标是多机高可用、长周期回放或大量独立消费者，优先 B。C 只用于迁移过渡；若替代搜索未达标，继续改进和评测后再完成退役。

### 3.2 推荐 Qdrant

Qdrant 提供官方 Go 客户端、REST/gRPC 接口，适合在 Go 中明确封装向量存储边界；支持 payload 过滤、dense/sparse 检索与混合查询。这里推荐它是基于接入方式和项目运维范围，并非声称它在所有规模下性能最好。[官方客户端](https://qdrant.tech/documentation/interfaces/)、[混合查询](https://qdrant.tech/documentation/search/hybrid-queries/)、[过滤](https://qdrant.tech/course/beginners/module-3/filtering/)。

| 候选 | 本项目判断 |
| --- | --- |
| **Qdrant** | 首选。单独承担向量索引，配合 MySQL 权限与业务数据；可逐步引入 sparse 检索 |
| Milvus | 当向量数据规模、团队经验或分布式需求证明有必要时重新评估；其默认 standalone Compose 包含 etcd、MinIO 和 Milvus，当前并不优先增加这套运维边界。[官方部署](https://milvus.io/docs/install_standalone-docker-compose.md) |
| PostgreSQL + pgvector | 若主数据库选 PostgreSQL 很值得评估；本次明确保留 MySQL，再引入 PostgreSQL 会增加第二套关系库职责。[项目说明](https://github.com/pgvector/pgvector) |

Qdrant 支持什么功能与能否复现 ES + IK 的搜索体验是两件事。首版采用“Qdrant dense + MySQL 词法召回 + Go RRF”；不把 sparse 编码器、中文分词和模型部署隐含在“换向量库”四个字里。

## 4. 目标组件与 Go 代码边界

```mermaid
flowchart TB
    U[浏览器] --> N[Nginx / HTTPS]
    N --> FE[现有 Next.js 前端]
    N --> API[Go API / SSE / WebSocket]
    API --> DB[(MySQL 业务事实 / Outbox / 索引清单)]
    API --> RC[(Redis Cache)]
    API --> Q[(Qdrant 向量索引)]
    API --> OBJ[OSS 私有对象]
    API --> EXT[聊天 / 视觉 / ASR 服务]
    DB --> CANAL[Canal binlog]
    CANAL --> BR[Go CDC Bridge]
    BR --> BUS[Redis Streams 或 Kafka]
    BUS --> TXT[全文投影 Worker]
    BUS --> VEC[向量索引 Worker]
    BUS --> OTHER[缓存 / 计数 / 记忆 Worker]
    TXT --> DB
    VEC --> OBJ
    VEC --> EMB[Embedding 服务]
    VEC --> Q
    VEC --> DB
    OTHER --> RC
    OTHER --> DB
    REPAIR[补偿与重建任务] --> DB
    REPAIR --> BUS
```

Redis Cache 与 Redis Streams 使用同一产品的两个独立实例：缓存可以淘汰，事件实例禁止自动淘汰，并配置 AOF 和持久卷。仅分 Redis DB 编号不能隔离内存淘汰策略。

### 4.1 一个代码仓库，三个进程入口

| 入口 | 职责 | 伸缩方式 |
| --- | --- | --- |
| `cmd/api` | REST、鉴权、SSE、WS、业务事务、查询编排 | 多副本；长连接优雅排空；状态不依赖本地内存 |
| `cmd/worker` | 全文、Embedding、计数、记忆、重试/补偿、重建 | 按消费组和任务类型设置独立并发；后续可按角色部署 |
| `cmd/cdc` | Canal 连接、协议解析、消息投递、ACK 与重连 | 每个 destination 一个活动实例，备用实例接管 |

这是模块化单体加后台进程，不是为每个业务模块创建网络微服务。模块内部普通 Go 调用，数据库仍一套；异步与资源隔离在进程/消费组层处理。

建议在 `backend-go/` 新建后端，与 `backend/` 并存迁移：

```text
backend-go/
  cmd/{api,worker,cdc,migrate}/
  internal/
    identity/ profile/ content/ social/ interaction/ ranking/
    search/ retrieval/ indexing/ conversation/ memory/
    ai/ speech/ storage/ export/ admin/ settings/
    platform/
      config/ http/ mysql/ redis/ eventbus/ canal/ qdrant/ telemetry/
  migrations/
  api/openapi.yaml
  testdata/contracts/
  tests/integration/
```

每个业务模块划分 handler、usecase、repository/port 与 model。事务在 usecase 层开始，业务层不接收 Redis 或 Qdrant 的具体 SDK 类型。避免复制 Java 的层层空接口；仅对数据库、队列、外部模型、对象存储等边界建立接口。

技术实现基线：Go 标准 `net/http` 处理 HTTP/SSE，`database/sql` 配合 MySQL 驱动与显式 SQL，显式 SQL migration 管理变更；Redis、Qdrant 和模型服务通过适配器封装。具体依赖版本在实施时锁定并验证，不能把本文的建议当作已验证的兼容矩阵。Canal 本身仍是 Java 中间件，“Go 后端”不表示所有运行组件都改写为 Go。

### 4.2 保持现有能力的实现约束

- HTTP、长连接和 Worker 都设置超时、连接池和并发上限；Embedding 与聊天分别限流。
- `ChatProvider` 必须支持流式输出、tool calls 和取消，不能只实现文本 completion。工具执行始终携带服务端生成的用户身份。
- `Storage` 以 object key 为持久引用；授权后生成短期下载地址，不把签名 URL 当作长期数据。
- PDF 导出保留独立接口。先用 Go 生成受控 Markdown HTML，并封装隔离的 Chromium 渲染进程；中文字体、图片和分页列入验收。渲染器依赖作为可选部署 profile 明示，不伪装成纯 Go 标准库能力。
- ASR 保留 `/ws/asr`，验证握手身份，限制音频大小/时长，断开浏览器时取消上游连接。

## 5. 数据责任与表结构演进

### 5.1 数据的权威来源

| 数据 | 权威来源 | 可重建副本 |
| --- | --- | --- |
| 用户、角色、注册策略、文章元数据、关注、会话、记忆 | MySQL | Redis 缓存 |
| Markdown 原文、图片 | OSS 对象及对象版本/内容指纹 | 索引中的抽取文本 |
| 点赞、收藏 | **目标迁移到 MySQL 明细**；迁移前仍以旧 Redis 位图为准 | Redis 位图/计数、榜单 |
| 领域事件 | MySQL 事务 Outbox | Streams 或 Kafka |
| 全文、切片文本 | MySQL 派生投影，可由原文重建 | 查询结果缓存 |
| 向量 | Qdrant 派生索引，可由原文与模型重建 | 快照用于加速恢复 |

用户 IDs、文章 IDs 与会话 IDs 保持已有值，JSON 中统一按现有契约输出十进制字符串，避免 JavaScript 精度损失。数据库时间统一 UTC，显示由前端转换。密码哈希、JWT 声明、刷新与注销行为通过契约测试迁移，不要求用户重置密码。

### 5.2 保留与新增

保留 `users`、`user_oauth`、`login_logs`、`system_config`、`know_posts`、`outbox`、`following`、`follower`、`qa_conversations`、`qa_messages`、`user_memories`。`following/follower` 先兼容现有双表投影，之后再评估是否合并，避免与语言迁移同时改变所有读写模型。

| 变更 | 关键字段/约束 | 用途 |
| --- | --- | --- |
| `know_posts` 加版本 | `row_version` 单调递增；另记录对象版本/内容 SHA | 内容、标题、状态、权限修改均推进版本 |
| `post_interactions` | 唯一 `(post_id,user_id,kind)`；`active`、`version`、时间 | 点赞/收藏事实；重复点击不重复计数 |
| `post_stats` | `post_id` 主键；绝对计数与 `version` | 在互动事务中更新；Redis 异步投影 |
| 扩展 `outbox` | `event_id` 唯一、`schema_version`、`aggregate_version`、`trace_id` | 可回放、可去重、可演进事件；兼容旧列与旧 payload |
| `event_consumptions` | 唯一 `(consumer_group,event_id)`；状态、租约、尝试次数、完成时间 | 消费幂等、失败定位、队列丢失补偿 |
| `search_documents` | `(post_id,row_version)`；标题、正文、标签投影；ngram FULLTEXT | 公共文章全文搜索与摘要 |
| `rag_chunks` | `(pipeline_id,post_id,row_version,ordinal)`；UUID、文本、标题路径、指纹 | 与 Qdrant 对齐的词法召回和切片定位 |
| `rag_manifests` | 唯一 `(pipeline_id,post_id)`；期望/活动版本、数量、状态、任务 fence | 只有完整且仍有效的索引版本可用于回答 |
| `index_jobs` | 范围、目标 pipeline/collection、游标、状态、错误、进度 | 可恢复的全量重建与后台任务 |

这是逻辑模型，DDL 在实施阶段与现有 SQL、真实数据库版本核对后编写。迁移采用先增加后移除的方式，不在 API 启动时执行破坏性改表。

## 6. Canal、消息与一致性

### 6.1 统一事件路径

```mermaid
sequenceDiagram
    participant A as Go API
    participant M as MySQL
    participant C as Canal
    participant B as CDC Bridge
    participant Q as Streams / Kafka
    participant W as Worker
    A->>M: 同一事务写业务数据与 Outbox
    M-->>A: COMMIT
    A-->>A: 返回业务结果，索引状态 pending
    M->>C: binlog ROW
    B->>C: getWithoutAck
    C-->>B: 批次
    B->>Q: 发布规范化事件
    Q-->>B: 接受消息
    B->>C: 全批投递成功后 ACK
    Q->>W: 按消费组投递
    W->>M: 建立幂等处理记录并读取最新业务版本
    W->>W: 写投影，校验/激活有效版本
    W->>M: 标记该消费组完成
    W->>Q: ACK / 提交连续完成的 offset
```

消息示例：

```json
{
  "event_id": "7cf62ead-52ed-4e99-9cc9-bcd858010f5c",
  "schema_version": 1,
  "event_type": "post.updated",
  "aggregate_type": "post",
  "aggregate_id": "1934000000000000001",
  "aggregate_version": 12,
  "occurred_at": "2026-09-17T08:00:00Z",
  "trace_id": "request-trace-id",
  "data": {"changed_fields": ["title", "content_object_key", "visible"]}
}
```

事件只携带处理所需字段，正文从已授权的对象存储读取。post 事件重新读取最新状态，防止重放旧的删除/公开事件把新版本覆盖。旧事件通过适配器映射为新事件；缺少版本时强制回读数据库，不能猜测。

### 6.2 Redis Streams 方案

使用 `XADD`、`XREADGROUP`、`XACK`；消费者崩溃后的 pending 消息由 `XAUTOCLAIM` 接管。普通 Redis Pub/Sub 不作为持久业务事件通道。[Redis 消费与接管说明](https://redis.io/docs/latest/commands/xclaim/)、[XAUTOCLAIM](https://redis.io/docs/latest/commands/xautoclaim/)。

- 事件流按领域设置，如 `events:post:v1`、`events:interaction:v1`、`events:memory:v1`；全文、向量、缓存是独立消费组，每组都收到自己需要的事件。
- `XACK` 在该组的业务效果完成后执行。进程在外部写入成功后、ACK 前崩溃会重复投递，必须允许幂等重试。
- 同一 Stream 中多消费者并行不保证同一文章的处理完成顺序。首版按实体串行调度，并用版本检查、数据库租约/fence 和不可变索引版本防止旧任务生效。
- 重试采用有上限的指数退避；超限写死信流并记录 MySQL 失败状态，原消息才 ACK。死信重放沿用原 `event_id`，修复后恢复该组处理状态。
- Streams 不设置 TTL。裁剪必须考虑所有消费组未读位置和最早 pending 项；不能仅按 `MAXLEN` 把未完成消息截掉。超长积压触发告警与扩容/限流。
- 事件 Redis 使用独立持久卷、AOF 和 `noeviction`；缓存实例可以按缓存策略淘汰。

**持久化边界：** `XADD` 成功不是跨 MySQL/Redis 的事务确认。AOF `everysec` 存在最近约一秒写入丢失窗口；复制也不能自动变成严格零丢失。[Redis 持久化](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)。因此保留 MySQL Outbox，并由补偿任务查找应处理却没有对应消费完成记录的事件，重新入队；不能仅记录“桥接已发送”后就删除源事件。

补偿扫描使用分页和重叠窗口，并定期覆盖仍保留的未完成事件；不把雪花 ID 大小当作事务提交顺序。Outbox 初始保留策略为“至少 7 天，且全部必需消费组完成后才可归档”；失败事件不按到期时间静默删除。新增消费者从保留事件回放或全量重建。

### 6.3 Canal 接入与 Kafka 替换

MySQL 开启 `log_bin`、`binlog_format=ROW`，明确配置 `binlog_row_image=FULL`；独立 Canal 复制账号，binlog 保留时间覆盖最长故障恢复窗口。首版继续仅订阅 Outbox，不再同时订阅业务表产生重复的领域事件。

Canal 使用 TCP client 协议，由 `cmd/cdc` 负责解析、重连、ACK/rollback。只有整个批次已投递才 ACK；半批成功后断开按批重放，通过 `event_id` 去重。该顺序依据 [Canal 官方示例](https://github.com/alibaba/canal/wiki/ClientExample)。

Go 客户端候选为社区的 [withlin/canal-go](https://github.com/withlin/canal-go)，它不是 Alibaba 官方 Go SDK。实施第一阶段必须用锁定的 Canal/MySQL 版本验证鉴权、长连接重连、批次确认、rollback、DDL、空批和重放；失败则不推进 Redis 方案切换，保留现有 Kafka 链路作为过渡。不能把 `go-mysql/canal` 的直接 binlog 订阅误当成对现有 Canal Server 的接入。

Kafka 模式保持同一事件契约和消费者用例，替换 `EventBus` 适配器。以 `aggregate_id` 为分区 key，而不是沿用现有桥接器的表名 key；使用手动 offset 提交、独立 consumer group 和死信 topic。并发消费只提交已连续完成的位点。生产副本、`acks`、最小同步副本和保留策略另按 RPO/运维条件确定；当前单节点 Kafka 不等于高可用。

不承诺端到端 exactly-once。两种队列都按至少一次投递设计，依靠数据库事务、唯一键、版本与可恢复副作用实现业务幂等。Redis/Kafka 的切换需要积压排空、同一事件去重和回放核对，不只是修改一个环境变量。

## 7. 全文搜索、向量索引与权限

### 7.1 Elasticsearch 移除后的职责分配

| 现有能力 | 方案 A 的实现 | 验收关注点 |
| --- | --- | --- |
| 公共文章全文搜索 | `search_documents` + MySQL ngram FULLTEXT；关联 `know_posts` 实时状态/权限 | 中文词、短词、技术标识符、标签过滤、相关性 |
| 标题建议 | 受控的标题前缀查询；只返回当前公开文章 | 有界 limit、索引执行计划、大小写与中文行为 |
| 高亮与摘要 | Go 根据命中词生成片段，HTML 转义后仅开放固定高亮标签 | XSS、中文截断、Markdown 去标记 |
| 排序与分页 | 词法分数与业务排序；游标附查询摘要、排序版本、最后排序值 | 分数随语料改变；避免宣称与 ES 排序逐项相同 |
| RAG 词法召回 | `rag_chunks` 的 FULLTEXT，关联有效 manifest 与文章 ACL | 与向量候选使用相同 chunk ID |
| RAG 语义召回 | Qdrant dense 向量 + payload 条件 | 相同模型/维度/权限语义 |
| 融合与重排 | Go RRF、去重与多样性选择、可选重排 provider | 明确不同分数不可直接相加 |

MySQL 内置 ngram 支持中日韩文本，默认 ngram 大小为 2；它和 IK 分词的结果不相同。单字查询、英文停用词、代码标识符需单独测试。目标先固定 ngram 配置和停用词表，再构建索引。[MySQL 官方说明](https://dev.mysql.com/doc/refman/8.0/en/fulltext-search-ngram.html)。

不通过只索引 `know_posts.title` 来冒充正文搜索：全文投影必须从 OSS 抽取正文。全文消费者可独立于 Embedding 完成。分页期间有修改时，普通游标只提供尽力稳定性；如需稳定会话，首版可缓存有界候选 ID 顺序并返回带有效期的 search token，每次翻页仍复核权限。旧 ES 游标不能直接解释为 MySQL 游标，切换时前端重新发起第一页。

若方案 A 在固定评测集上的全文搜索不能达标，暂缓 ES 退役并改进 MySQL 查询、分词配置、摘要与排序，达到双方确认的验收要求后移除。C 仅是过渡回滚路径；不在缺少评测结果时承诺“搜索效果不变”。

### 7.2 Qdrant 数据布局

采用按检索 pipeline 版本划分的共享 collection，例如 `ruiwen_chunks_p1_d1536`，稳定读别名 `ruiwen_chunks_read`。不按用户创建大量 collection；用户隔离由服务端过滤与权威权限校验共同实现。

- Point ID 使用 UUIDv5，由 `pipeline_id + post_id + row_version + chunk_ordinal` 确定；Qdrant point ID 支持 UUID/无符号整数，不能直接照搬 `postId#version#chunk` 字符串。[Points 文档](https://qdrant.tech/documentation/manage-data/points/)。
- `dense` 维度与实际 Embedding 输出一致；1536 只是当前配置默认值，不表示选定任意模型都支持它。
- payload 包含 `post_id`、`owner_id`、`visibility`、`status`、`row_version`、`pipeline_id`、`chunk_ordinal`、`title`、`heading_path`、`content_sha256`、`text`。
- 为常用权限/版本/实体字段建立 payload index；用户 ID 和文章 ID 统一为 keyword 字符串。
- pipeline 指纹包含模型标识、维度、切分器版本、归一化规则。模型变化即使维度相同也要重建，不能混用语义空间。

当前配置的结构感知切分约 500 tokens/50 overlap、候选数 20、RRF 参数 20 可作为迁移评测起点；这些不是 Go 版本自动成立的最优值。需特别验证中文、代码块、表格、标题锚定和 token 计算差异。

### 7.3 索引提交和权限收紧

1. Worker 读取文章版本与权限，获取受控对象 key，校验指纹，生成不可变切片版本。
2. 将新切片写入 `rag_chunks`，保持未激活；批量生成向量并 upsert 到对应 Qdrant collection，等待该批操作完成。
3. 在 MySQL 事务中重新检查文章仍为该版本、任务 fence 未失效、切片数一致，再激活 `rag_manifests`。失败则该批切片保持不可见并安排清理。
4. 查询只接受 manifest 的活动版本，旧任务即使晚写入 Qdrant 也不能成为可返回结果。清理按明确的旧版本集合进行，不能按 `post_id` 删除所有版本而误删新任务。
5. 更新失败保留旧数据用于诊断；如果旧数据版本不再匹配文章当前版本，查询跳过并报告同步中，而不返回过期正文。后台补偿继续重建。

权限规则：公开搜索只允许 `published AND public`；RAG `all` 为公开已发布内容或当前用户的非公开已发布内容；`private` 仅为当前用户的非公开已发布内容。草稿不自动进入检索，缺失权限字段默认拒绝。

**每条召回路径都必须前置过滤，再做权威复核。** Qdrant 的 dense/sparse 查询都带同一用户条件；MySQL 词法召回在 SQL 中关联当前文章状态和活动版本。在候选文本传给外部重排模型、聊天模型或浏览器之前，批量读取 MySQL 核验文章的归属、可见性、删除状态和版本；数据库不可用时不使用旧缓存绕过权限。候选因旧版本被剔除时有界补召回，并记录过滤比例。

这样权限收紧不依赖 CDC 及时到达。权限判定以送入模型前的数据库复核为准；已经发送给上游或用户的内容无法撤回。若要求撤权后终止正在生成的回答，需要额外订阅撤权事件并取消相关会话，作为独立增强项。

缓存以用户、scope、查询、索引代次等隔离；跨请求复用检索结果仍须检查 ACL。共享缓存不得保存私有签名 URL。OSS 私有对象通过受控授权访问，不能只限制检索接口而继续暴露永久公开正文地址。

### 7.4 全量重建

显式后台任务构建新 collection 和对应 pipeline 的 MySQL 投影；按主键分页，记录进度，保留索引期间的增量事件。扫描完成后追平增量、抽样核对内容/切片/权限与质量，再切换。

Qdrant collection alias 支持原子更新，但它不提供与 MySQL 的跨库原子事务。[Collection aliases](https://qdrant.tech/documentation/manage-data/collections/)。Go 请求开始时固定读取 MySQL 中的活动 pipeline 配置，并使用其中明确的物理 collection 名；先准备两边数据，再在 MySQL 一次切换活动 pipeline，别名作为管理便利同步更新。旧 pipeline 保留回滚窗口，并继续接收增量或在回滚前追平。

## 8. 问答与接口兼容

### 8.1 API 契约

保留 `/api/auth`、`/api/profile`、`/api/knowposts`、`/api/qa`、`/api/search`、`/api/relation`、`/api/action`、`/api/counter`、`/api/leaderboards`、`/api/storage`、`/api/admin` 与 `/ws/asr`。实施阶段依据 Controller、DTO 和前端 `lib/api` 输出 OpenAPI 与样例；这张前缀表不是完整端点清单。

固定状态码、错误结构、可空字段、ID 格式、时间格式、游标、JWT 与角色行为。当前工作区注册策略已经把 `mode` 定义为默认展示方式，开放注册时两种方式均可用；应以最终确认后的工作区行为建立基线，不能从旧 README 推导并覆盖它。

保留健康检查兼容入口 `/actuator/health`，新增 `/healthz` 与 `/readyz`。管理员修改用户角色、封禁和文章权限在服务端生效；JWT 存有角色不代表可以一直绕过当前账号状态。

### 8.2 SSE 与任务状态

`POST /api/qa/chat` 保持现有 JSON 请求及 `text/event-stream`。事件 `type` 继续使用 `meta`、`status`、`delta`、`sources`、`draft`、`done`、`error`；保留 `scope=all/private`、`imageUrls`、`topK`、`maxTokens`、`conversationId`。对用户可调参数设置服务器上限。

请求流：校验身份和会话 → 持久化 user 消息和 `streaming` assistant 占位 → 读取历史/记忆 → 流式工具编排 → 最终答案持久化 → 发送 `done`。工具仍支持知识库检索、文章草稿与图片识别；模型不获得直接发布工具。

客户端取消时停止上游请求，以独立、短超时的收尾上下文保存已产生内容并标记 `interrupted`。上游错误标记 `error`；进程崩溃遗留的 `streaming` 状态由恢复任务核对并终止。增量文本按时间/大小有界检查点保存，不逐 token 写库；最后一次检查点后的片段可能在崩溃中丢失，不能宣称完整恢复。

答案完成、会话统计和记忆更新 Outbox 在 MySQL 事务中提交。记忆 Worker 按用户串行合并，读取最新消息版本；提交前复核用户记忆修订版本，防止覆盖用户手动编辑/删除。不在 API 请求中无约束派生后台 goroutine。

Nginx 保持 SSE 禁缓冲、禁缓存、合理长连接超时；Go 每批事件 flush，定时发送心跳注释。现有 ASR WebSocket 的升级头与转发路径继续保留。

## 9. 部署、容量与故障行为

### 9.1 首版部署

默认 Compose 服务：`frontend`、`api`、`worker`、`cdc`、`mysql`、`redis-cache`、`redis-events`、`canal`、`qdrant`、`nginx`。Kafka、过渡 ES、PDF 渲染器作为显式 profile；外部 OSS 与模型 provider 单独配置。

正式镜像锁定版本或 digest；不在本文猜测最新兼容组合。MySQL 大版本升级与业务语言迁移分开；先与现有实例兼容，再测试后续数据库升级。数据库、队列、Canal、Qdrant 仅开放内部网络，配置最小权限凭据。

在缺少实际数据前，容量验证先按 **1 万篇文章、10 万切片、20 路并发问答** 建立样本，不当作当前数据量或单机承诺。10 万条 1536 维 float32 原始向量约 0.57 GiB，另加图索引、payload、MySQL 全文索引、运行时及重建空间。可从 4 核/8–16 GiB 的测试机起步，实际预算以压测和重建峰值为准；双版本索引至少预留额外存储。

### 9.2 目标指标与观测

以下是建议验收目标，不是实测结果：同机环境下普通 API P95 < 300 ms；正常负载下发布到可检索 P95 < 10 s；RAG 检索阶段 P95 < 1 s；模型首 token 与总生成时延独立统计，不纳入数据库性能承诺。首轮压测后结合实际模型配额调整。

必须观测：HTTP 延迟/错误率、SSE 活跃与取消数、模型耗时/限流/token 成本、Outbox 最老未完成年龄、Canal 位点/延迟、pending/lag、重试/死信、索引失败和版本落后、ACL 剔除数、Redis 淘汰、MySQL 连接池与慢查询。请求到事件携带 `trace_id`；日志不输出密钥、私有正文或完整会话。

### 9.3 故障降级

| 故障 | 预期行为 |
| --- | --- |
| Redis Cache 不可用 | 普通读有界回源 MySQL；敏感限流、验证码和会话撤销功能按安全策略拒绝，不无限放行 |
| Streams/Kafka 或 Canal 不可用 | 业务事务仍可提交 Outbox；索引显示同步中；积压超过阈值限流；恢复后补投 |
| Qdrant/Embedding 不可用 | 可降级到已授权的 MySQL 词法检索；明确标记降级，索引任务重试 |
| 重排服务不可用 | 使用融合候选，记录降级原因 |
| MySQL 不可用 | 写操作和需要权威 ACL 的检索失败；不拿旧索引绕过校验 |
| OSS 对象缺失或超时 | 索引任务失败待修复；不把空正文写成成功 |
| 模型生成失败 | SSE 错误事件、消息 `error` 状态，持久化已有片段 |

MySQL 备份/binlog 和 OSS 备份是业务恢复基础；Redis AOF、Qdrant 快照加快恢复。索引可重建不等于没有恢复成本。单机方案没有节点级高可用承诺，RPO/RTO 必须结合备份频率和恢复演练确定。

## 10. 渐进迁移与回滚

| 阶段 | 工作 | 完成条件 |
| --- | --- | --- |
| P0：契约与兼容验证 | 冻结功能矩阵；确认工作区已有改动；备份；盘点真实 SQL/Redis/OSS；验证 Go Canal client、模型工具调用、Qdrant、全文样本 | 技术路径验证通过；明确不能等价的行为 |
| P1：Go 基础与只读影子 | 建 Go 目录、配置、观测、SQL migration、鉴权与只读接口；不承接生产写入 | API/权限契约通过；影子请求不产生短信、模型写入等副作用 |
| P2：事务写入与事件 | 迁移内容/资料/关系；新 Outbox 契约、CDC、消费者、补偿与死信 | 故障注入证明可补偿、重复无业务损害；同一业务写入口仅一个实现活动 |
| P3：搜索与 RAG | MySQL 全文 + Qdrant 回填、增量追平、权限复核、质量对比 | 质量/时延/隔离达标；双版本可回滚 |
| P4：问答与配套功能 | 会话、工具调用、记忆、图片、ASR、PDF、管理后台完整迁移 | 前端主流程与异常路径通过；流式与数据状态一致 |
| P5：互动事实迁移与切换 | Redis 位图导入 MySQL；对账、切写、榜单重建；按路由逐步切换 | 明细、计数和用户互动状态对齐；回滚演练通过 |
| P6：收敛运行栈 | 完成观察窗口后停用旧 Java 与 ES；按选定队列方案决定是否停用 Kafka | 无必需旧消费者；积压归零；备份和发布流程更新 |

阶段不是可以一次生成的大型实现计划；每阶段另写可执行任务和验收范围。首先完成 P0/P1，再推进复杂的索引和互动迁移。

### 10.1 全量与增量交接

先建立增量捕获和可恢复 checkpoint，再开始全量扫描。快照使用一致性读取或按版本回读机制，记录 binlog/事件边界；回放期间处理更新、删除和权限变化。不能“先扫完表再启动 Canal”，否则扫描间隙会丢变更。旧 Java 在共存期必须能产生兼容事件/版本，或该业务切换时短暂停写完成校准。

保留原来的 MySQL IDs 和 OSS key，不批量替换公开 URL 后删除旧对象。私有正文迁移需校验旧公开地址与缓存访问策略，保证权限模型覆盖对象访问。

### 10.2 点赞收藏的特别迁移

草案采用短暂只读窗口，避免引入新的双写错误：暂停该类写 API → 排空旧 Redis Outbox 与 Kafka 相关积压 → 备份 Redis → 按原分片位图编码导出用户动作明细 → 导入 `post_interactions` → 聚合到 `post_stats` → 按文章/用户抽样与全量计数对账 → 切换 Go 写路径 → 重建 Redis 读模型。

导出以实际 `BitmapShard` 编码和已存在实体/用户为依据，分批执行，不在生产执行阻塞全库扫描。旧位图备份保留到观察窗口结束。用户尚未确认可接受的停写时间；若要求无停写，需要单独设计旧写路径事件镜像、版本对齐和增量追平。

### 10.3 回滚界限

- Go 和 Java 并存时，按业务路由指定唯一写入实现，禁止两个实现同时消费非幂等计数事件或同时写同一业务事实。
- 只增加兼容表/列的阶段，可以排空请求后把路由切回 Java；新事件必须有旧消费者兼容策略，旧消费者与新消费者使用不同组或完全隔离的投影。
- **互动事实切换后，不能仅切 Nginx 就回到旧系统。** 回滚需先停写、从 MySQL 最新明细重建旧 Redis 位图与计数、核对积压及旧消费者位点，再启用 Java。
- Go 问答产生的新状态、元数据和哈希必须保持旧代码可读；不兼容变更放到旧系统退役之后。
- Qdrant/全文读路径的回滚需要旧索引已追平，或停写重建；alias 原子切换不保证旧索引数据新鲜。
- 整体切换失败时优先恢复受影响模块，避免清库或覆盖现有数据。最终停用组件前另做恢复演练。

## 11. 验证与验收

实施阶段至少覆盖以下场景，文档阶段未执行这些测试：

| 类别 | 验收场景 |
| --- | --- |
| 功能兼容 | 登录/刷新/注销、两种注册方式和默认选项、Google、草稿发布编辑删除、资料、关注、点赞收藏、榜单、全部管理入口 |
| 权限 | A 不能检索 B 的私有文章；公开改私有、下架、删除后即使索引/缓存滞后也不得通过复核；匿名/本人/他人/管理员分别验证 |
| CDC/队列 | MySQL 提交后队列不可用、桥接半批失败、ACK 前崩溃、pending 接管、死信重放、binlog 过期恢复、Redis AOF 丢失后补偿 |
| 幂等与乱序 | 重复事件、旧版本后到、版本生成中撤权、Worker 租约过期后晚写；统计不重复递增、旧向量不生效 |
| 搜索质量 | 固定中文、英文标识符、短查询、标签、私有内容、无答案集合；对比现有 ES 的 Recall@20/nDCG、Top5 冗余和可解释样例 |
| 搜索替代 | 标题建议、摘要、高亮、游标、并发编辑时翻页；逐项列明与 ES 的可接受差异 |
| AI 完整性 | 按需检索、图片识别、生成草稿而非自动发布、source/draft 事件、多轮历史、手动记忆不被覆盖 |
| 流式 | 代理下逐步输出、用户取消、模型超时、进程重启、收尾落库失败、并发会话归属、WS 断开 |
| 数据与运维 | 位图导入对账、SQL/OSS 备份恢复、索引全量+增量、旧路径回滚、离线发布包与 hook 适配 |

质量阈值先由 P0 建立基线，再与用户确认，不能引用当前配置文件注释中的历史评测数字作为本次验证结果。迁移中保留模型与测试集一致，再单独优化模型/分块，避免同时改变所有变量。

## 12. 待确认的设计输入

这些问题不会阻止阅读本草案，但会影响后续实施顺序和成本：

1. 项目以个人/小团队、正式产品，还是学习展示为主？预计文章/用户/并发量、部署机器和预算是多少？
2. Elasticsearch 最终移除已确认；全文搜索排序/建议与当前结果存在差异时，可接受的质量阈值是什么？该阈值在 P0 对比样例后确定。
3. 是否有必须保留的线上数据？点赞收藏迁移能否接受短暂只读窗口，最长多久？
4. 是否继续保留现有前端、OSS 和外部模型供应商？是否计划本地推理或新增文档导入类型？

在回答前，按第 1 节的明确假设评审方案；确认后先修订本文，再把 P0/P1 拆为实现计划。

## 13. 架构决策摘要

| 决策 | 理由 | 重新评估条件 |
| --- | --- | --- |
| Go 模块化单体 + 独立 Worker/CDC | 保持业务边界与资源隔离，控制部署复杂度 | 出现明确的独立团队、伸缩或故障域需求 |
| Qdrant 做向量库 | Go 接入清晰，向量与业务数据职责独立 | 规模和压测证明其他数据库更合适 |
| Streams 默认、Kafka 适配器可选 | 小团队可减少运行组件；保留事件契约 | 长期回放、多订阅者、吞吐或高可用要求提高 |
| MySQL Outbox + 消费回执补偿 | 业务提交与异步分发分离，覆盖队列确认后的故障窗口 | 任何替代方案能提供同等级可恢复性时 |
| MySQL 权威 ACL 复核 | 避免异步索引和缓存延迟造成私有内容泄露 | 引入同等严格、可证明的授权机制时 |
| 互动事实移入 MySQL | Redis 可恢复为读模型，备份与迁移边界统一 | 实际写入规模要求专门的高吞吐事实存储时 |
| ES 最终退役，以搜索验收为门槛 | 已确认的技术栈目标，同时保留已有产品能力 | 替代搜索未达标时调整迁移节奏与实现，不能默认为永久保留 ES |
