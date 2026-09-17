# RuiWen Go 重构架构设计

日期：2026-09-17

状态：已获准逐步实施；本文件区分最终目标与第一阶段过渡结构。

## 1. 已确认的决策

目标技术栈：**Go + MySQL + Redis + Canal + Qdrant**，消息队列默认 **Redis Streams**，**Kafka 可选**。

用户追加要求优先于初稿：

- Elasticsearch 直接退出代码与运行依赖，不保留为新的搜索方案。
- 普通关键词搜索与 RAG 词法召回使用参数化 MySQL `LIKE`，不引入 FULLTEXT、ngram 或 BM25。
- 保留 Kafka 传输适配器，通过配置启用；默认部署无需 Kafka。
- 先完成可运行的迁移阶段，再逐步把其余 Java 模块迁移为 Go。

默认保留现有前端、MySQL/Redis 数据、OSS 对象与模型供应商。当前没有获得删除现有业务数据或清空数据卷的指示；移除 ES 指的是运行服务、依赖、源码及随仓库分发的插件。旧 ES 数据卷不主动删除。

## 2. 迁移前架构与现有能力

调研基线为 `8e82b8e` 与现有未提交的注册/前端修改。代码发现通过 codebase-memory-mcp，再核对源码；部署目录的索引覆盖不足，因此直接读取配置与 SQL。

迁移前是 Next.js 16 / React 19 前端与 Java 21 / Spring Boot 3.2 单体。MySQL、Redis、Canal 和 Kafka 已经存在，ES 同时承担全文与向量检索。OSS 保存 Markdown 原文和图片，MySQL 保存对象引用与内容指纹。

| 模块 | 必须保留的能力 | 最终 Go 模块 |
| --- | --- | --- |
| 认证/资料 | 邮箱/手机注册、验证码、Google、JWT/刷新、封禁/角色、注册策略、登录审计 | identity / profile |
| 内容/存储 | Markdown 草稿、发布、编辑、可见性、置顶、删除、预签名上传、PDF | content / storage / export |
| 社交/互动 | 关注粉丝、点赞收藏、聚合计数、排行榜 | social / interaction / ranking |
| 搜索/RAG | 标签、游标、建议、正文搜索、结构感知切片、向量、RRF、可选重排 | search / retrieval / indexing |
| 问答/记忆 | SSE、多会话、历史、手动/自动记忆、按需检索、图片识别、生成草稿 | conversation / memory / ai |
| 语音/管理 | ASR WebSocket、用户/内容/会话/记忆/配置/索引管理 | speech / admin / settings |

关键迁移事实：

1. 发布/关注写 MySQL 与事务 Outbox，经 Canal 分发。
2. 点赞/收藏的原始状态目前在 Redis 分片位图，不能把 Redis 整体清空当作缓存重建。
3. QA 由模型按需调用检索、图片识别和文章草稿工具；模型没有直接发布工具。
4. RAG 包含当前用户的非公开文章；索引 ACL 会滞后，必须用当前 MySQL 状态复核。
5. 当前 SQL、配置和仓库不证明线上数据库版本、数据量和实际并发情况。

## 3. 第一阶段可运行结构

```mermaid
flowchart TB
    U[浏览器] --> N[Nginx]
    N --> FE[现有 Next.js]
    N --> GO[Go API 入口]
    GO --> S[Go MySQL LIKE 搜索]
    S --> DB[(MySQL)]
    GO --> J[尚未迁移的 Java API / SSE / WS]
    S --> J
    J --> DB
    J --> R[(Redis 互动事实与缓存)]
    J --> Q[(Qdrant)]
    J --> OSS[OSS 与模型服务]
    DB --> C[Canal]
    C --> BR[现有 CDC Bridge / 传输适配器]
    BR --> BUS[Redis Streams 默认 / Kafka 可选]
    J --> BUS
    BUS --> W[Java 消费者]
    W --> DB
    W --> R
    W --> Q
```

Go 的 `GET /api/search` 和 `/api/search/suggest` 直接查询 MySQL，其余路由代理到 `legacy-backend`，包括 SSE 和 WebSocket。认证阶段通过内部请求复用 Java 的当前用户校验；搜索互动数据通过一个受鉴权的批量接口补齐，不返回伪造的零计数。

此阶段两个后端来自同一仓库，作为语言迁移过渡。Java 尚存不表示最终目标改变；不为了删除 Java 而以占位实现替代问答、管理或文件功能。

| 运行服务 | 当前职责 |
| --- | --- |
| `backend` | Go HTTP 入口、LIKE 搜索/建议、健康检查、旧业务代理 |
| `legacy-backend` | 已有身份/内容/互动/QA/管理能力，以及本阶段 CDC/消费者 |
| `mysql` | 业务事实、Outbox、关键词/切片投影 |
| `redis` | 原有缓存、位图、计数、刷新令牌等 |
| `redis-events` | 独立 Redis Streams，AOF、持久卷、noeviction |
| `qdrant` | 向量检索 |
| `canal` | MySQL binlog 订阅 |
| `kafka` / `kafka-ui` | 可选 profile；默认不启动 |
| `frontend` / `nginx` | 保持 UI 与 HTTPS/SSE/WS 入口 |

## 4. 最终 Go 架构

一个 Go 模块化单体，分 `cmd/api`、`cmd/worker`、`cmd/cdc` 三个进程入口；业务模块内部普通函数调用，不为每个领域拆网络微服务。第一阶段只交付 `cmd/api`，Worker/CDC 尚在 Java，之后逐步迁入 Go。

```text
backend-go/
  cmd/api/
  internal/config/
  internal/httpapi/
  internal/search/
  internal/legacy/
  # 后续阶段增加业务模块以及 cmd/worker、cmd/cdc
```

最终数据责任：MySQL 保存业务事实与事务事件；OSS 保存原文/图片；Redis 保存可重建读模型与短期状态；Qdrant 保存可重建向量。**互动事实移入 MySQL 是后续阶段，当前不能按这个目标清空旧 Redis。**

业务用例拥有事务边界；数据库、队列、模型、对象存储使用明确的适配接口。SQL 变更通过显式 migration；后台计算限制并发，HTTP 和长连接支持取消；不在请求中无约束派生后台 goroutine。

## 5. MySQL LIKE 搜索

搜索标题、摘要与已同步的正文，标题建议采用前缀 `LIKE`。正文来源是 OSS 抽取文本，保存在 `search_documents`，不只搜索文章标题就宣称支持全文内容。

```sql
SELECT p.id, p.title, p.description
FROM know_posts p
LEFT JOIN search_documents sd ON sd.post_id = p.id
WHERE p.status = 'published'
  AND p.visible = 'public'
  AND (
    p.title LIKE ? ESCAPE '!'
    OR p.description LIKE ? ESCAPE '!'
    OR (sd.content_sha256 IS NOT NULL AND p.content_sha256 IS NOT NULL
        AND sd.content_sha256 <=> p.content_sha256
        AND sd.body LIKE ? ESCAPE '!')
  );
```

SQL 为说明查询边界，实际实现还包含作者、标签、分页和响应字段。输入中的 `!`、`%`、`_` 先转义，所有值参数绑定；不把用户输入当作 SQL 或通配符表达式。[MySQL LIKE 文档](https://dev.mysql.com/doc/refman/8.0/en/string-comparison-functions.html)。

- 列表最多 50 条、建议最多 20 条、搜索词最多 200 Unicode 字符。
- 按发布时间和 ID 稳定排序；游标绑定查询及标签，格式错误返回明确 400，不误解析旧 ES 游标。
- 查询直接关联 `know_posts` 的当前公开/发布状态，不能信任异步投影里的权限。
- 正文指纹缺失或不匹配时不使用正文命中，文章更新同步期间仍可通过当前标题/摘要搜索。历史无 SHA256 的文章需先补齐源指纹，再重建正文投影。
- `LIMIT size+1` 计算 `hasMore`；不将数据库或认证故障伪装成“没有结果”。
- 摘要保持纯文本，任意 HTML 不直接送入页面。

`LIKE '%词%'` 通常不能利用普通 B-tree 做高效前缀定位，也没有 ES 的相关性评分、分词和 Completion Suggester 语义。这是已选择方案的边界；先限制查询规模与超时，根据真实数据压测。此阶段不再以复现 ES 排名或 BM25 质量作为完成条件。

## 6. Qdrant、索引与授权

推荐 Qdrant：提供明确的 REST/gRPC 接口与官方 Go 客户端，支持向量检索和 payload 过滤，便于后续 Go 接管。它不承担本项目的 LIKE 关键词检索。[官方客户端](https://qdrant.tech/documentation/interfaces/)、[过滤](https://qdrant.tech/course/beginners/module-3/filtering/)。

向量 collection 以模型/切片 pipeline 版本区分，维度由实际 Embedding 输出确定。模型变化即使维度相同，也要重建，不能混用语义空间。当前默认维度 1536 只是现有模型配置，不是任意模型通用值。

Point ID 使用确定性 UUID，包含文章、内容/权限版本和切片序号；当前 payload 仅保存文章 ID、所有者、可见性与版本；标题、正文及指纹保存在 MySQL 切片投影，检索时以当前 MySQL 校验后读出的内容为准。不能将任意 `postId#version#chunk` 字符串作为 Qdrant point ID。[Points 文档](https://qdrant.tech/documentation/manage-data/points/)。

索引流程：

1. 从 MySQL 读取文章和对象引用，受控读取 OSS 正文，切块与校验指纹。
2. 写新版本 MySQL 切片与 Qdrant points，等待整批操作完成。
3. 再检查源文章状态/指纹和任务版本，在 MySQL 激活有效版本。
4. 查询仅使用活动版本；旧任务晚到的向量不能生效；失败不提前删除仍有效数据。
5. 旧版本按明确版本清理，禁止无约束按文章 ID 删除所有版本而误删新任务。

词法召回对 MySQL 切片做 `LIKE`，与 Qdrant 候选以同一切片标识融合，保留 RRF、去重与可选重排。LIKE 排序分数不是 BM25，不沿用 BM25 参数或对外承诺。

权限：公共搜索只允许公开且已发布文章；RAG `all` 为公开已发布文章加本人的非公开已发布文章；`private` 仅为本人的非公开已发布文章。草稿不进入检索，缺失权限默认拒绝。

两路检索都前置权限过滤；在候选文本交给外部重排/聊天模型或浏览器前，使用当前 MySQL 状态和指纹再次复核。MySQL 不可用时不得用旧索引绕过授权。已经发给模型/浏览器的内容无法追溯撤回。

后续 Go Worker 阶段完善持久化全量任务进度、pipeline 蓝绿切换和恢复策略。Qdrant alias 原子操作不等于与 MySQL 的跨库事务；活动 pipeline 必须由一个权威配置决定。[Collection aliases](https://qdrant.tech/documentation/manage-data/collections/)。

## 7. 消息传输与 Canal

统一消息发布边界，`MESSAGE_BROKER=redis` 默认选 Redis Streams；`MESSAGE_BROKER=kafka` 与 Compose kafka profile 配合启用 Kafka。非法 mode 启动失败。

```mermaid
sequenceDiagram
    participant A as 业务 API
    participant M as MySQL Outbox
    participant C as Canal
    participant B as Bridge
    participant Q as Streams 或 Kafka
    participant W as 消费者
    A->>M: 业务数据与 Outbox 同一事务提交
    M->>C: binlog ROW
    B->>C: getWithoutAck
    C-->>B: 批次
    B->>Q: 发送整个批次
    Q-->>B: 接受确认
    B->>C: ACK
    Q->>W: 按消费组投递
    W->>W: 完成业务效果或抛出错误
    W->>Q: 成功才 ACK
```

第一阶段 Streams 采用单活消费者进程，事件 Redis 的无过期所有权 key 阻止并行实例；组内严格先处理最早 pending，再取新消息，避免失败的加一事件晚于减一事件处理。正常停机等消费者退出后释放所有权；硬崩溃后需确认旧进程已停止，再按部署文档解除占用并恢复。此阶段不承诺自动故障切换，多实例自动接管需求使用 Kafka 或待后续实现端到端 fencing。

Streams 按 topic 建流，按既有 group 分组；首次从 0 建组，独立消费者可各自处理。失败消息保持 pending，由超时接管恢复；重试超限写死信，只有死信写入获得确认后才确认原消息。禁止无条件 MAXLEN 裁剪，禁止使用 Pub/Sub 代替业务事件。[Redis pending 接管](https://redis.io/docs/latest/commands/xautoclaim/)。

Kafka 使用相同业务 handler 和 topic/group，默认模式不得启动 Kafka 消费容器。保持手动确认与失败重试。已有 Redis 互动 Outbox/relay 保留；事件 Redis 和互动位图 Redis 使用不同连接，不能错误切换事实存储。

Canal 的桥接顺序是 `getWithoutAck → 全批发布成功 → ack`，中途失败 rollback。MySQL 使用 ROW/FULL binlog，保留独立复制账号和足够恢复窗口。[Canal 示例](https://github.com/alibaba/canal/wiki/ClientExample)。

**持久性边界：** 两种传输按至少一次投递设计，重复由业务幂等处理；不声称 exactly-once。Redis AOF everysec 有最近约一秒丢失窗口，单机也没有节点级高可用。[Redis 持久化](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)。第一阶段解决消费失败和重启恢复，后续 Go Worker/CDC 阶段增加 MySQL 消费回执、Outbox 全链路补偿、租约/fence 和保留治理，之后才按演练结果确定 RPO。

## 8. 接口、SSE 与兼容性

前端继续使用已有 API 前缀、字符串 ID、错误结构、JWT 与角色语义。Go 入口代理尚未迁移的路由，不改变原有 SSE `meta/status/delta/sources/draft/done/error` 契约，及时 flush，保持 WebSocket upgrade 与请求取消。

问答、工具调用、ASR、PDF 和管理能力在第一阶段由 Java 承接。后续迁移时保留 `ChatProvider` 的 streaming/tool calls/cancel；不能用普通文本 completion 代替工具编排。工具执行绑定服务器用户身份；草稿需要前端确认发布。

后续 Go 会话阶段增加 assistant `streaming` 占位与有界持久化检查点，完成后保存再发送 done，取消标记 interrupted，崩溃遗留状态可恢复处理。记忆更新与答案完成事务写 Outbox，并避免覆盖手动记忆。

## 9. 部署与迁移

部署入口仍为 `backend:8080`，但镜像为 `GO_BACKEND_IMAGE`；旧 Java 使用 `BACKEND_IMAGE`，服务名 `legacy-backend`。这样原前端/Nginx API 地址不变，发布包需要包含两个后端镜像。

新建库执行完整 `deploy/mysql/schema.sql`。已有库先备份，再执行幂等的 `deploy/mysql/migration-search-qdrant.sql`，然后启动 Qdrant 与新后端并回填索引。不要用 `docker compose down -v` 迁移；不主动删除任何旧卷。

搜索正文投影与向量从 MySQL/OSS 重建；需确认历史私有对象可访问。Go 搜索指纹/权限检查不能绕过；同步未完成期间的正文缺失应被识别为待回填。

旧 Kafka 切换到 Streams 前，停写/暂停相关生产者并排空旧消费积压和 Redis Outbox；记录位点后再切换。单改环境变量不搬运积压，观察期保留旧 Kafka 数据。回滚同样需要排空或回放，不同时启用两个非幂等消费者更新同一计数。

部署规模尚未提供，先按单机小团队验证；不承诺高并发 LIKE 或单机高可用。MySQL/OSS 备份是事实恢复基础，Qdrant 快照和 Redis AOF 用于加速恢复。

## 10. 分阶段交付

| 阶段 | 交付内容 | 完成门槛 |
| --- | --- | --- |
| 1：搜索与中间件 | Go 入口/LIKE、移除 ES、Qdrant、Streams 默认/Kafka 可选、过渡部署 | 可离线测试、真实隔离服务验证、默认无 ES/Kafka 可运行 |
| 2：Go 身份与内容 | 身份、资料、注册策略、内容/OSS、关系、事务 Outbox | API 契约与权限测试；单一写入实现 |
| 3：Go Worker/CDC | 队列消费、Canal、索引、持久任务、消费回执/补偿 | 失败重放、并发版本、恢复/重建演练 |
| 4：Go QA 与管理 | SSE、工具调用、记忆、视觉、语音、PDF、管理 | 功能与异常路径完整；逐路由移除代理 |
| 5：互动事实与收口 | 位图明细迁入 MySQL、计数/榜单、退役 Java | 明细/计数对账、数据恢复与回滚演练 |

阶段 5 的互动事实迁移默认短只读窗口：停写 → 排空事件 → 备份位图 → 导出明细 → 写 MySQL → 对账 → 切 Go 写入 → 重建 Redis。可接受的停写时间尚待确认；此阶段前不改变旧事实存储。

每个阶段独立计划、测试与评审，不能以第一阶段通过宣称整个 Go 重构完成。

## 11. 验证重点

- LIKE 字面量转义、SQL 注入、标签、游标、正文指纹及公开/私有/删除状态。
- Go 认证失败不查询数据；互动真实值；代理 SSE 不缓冲、取消与 WS 兼容。
- Qdrant HTTP 错误、维度、确定性 ID、新切片失败不激活、撤权/更新后旧切片不授权。
- Streams 两个组独立消费、业务失败不 ACK、pending 接管、DLT 写失败不丢消息；Kafka 选项配置与传输验证。
- 真实服务测试使用专属临时容器和数据库，不访问本机其他项目的 3306/6379。
- 保留已有认证/内容/存储/QA 回归测试；需要真实短信或外部资源的测试单独注明，不冒充已通过。

## 12. 尚待确认

实际部署机器、用户/文章/并发量、必须保留的线上数据规模、后续互动迁移的停写窗口、是否需要本地模型推理。上述条件不阻止第一阶段，默认保留现有数据和供应商继续推进。
