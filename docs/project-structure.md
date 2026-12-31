# 项目结构详情

> 架构总览与知识地图见 [architecture.md](./architecture.md)；本文聚焦目录/包结构规范、包/类职责与迁移脚本索引。
> **强制规则**：所有 bot/开发者修改后端代码前必须遵守仓库根 [AGENTS.md](../AGENTS.md) 与本文「目录与包结构规范」。

`uct8086-ai` 各模块的类职责说明。

## 目录与包结构规范

### 顶层分层

后端只有单个 Maven 模块，Java 根包为 `uct8086.ai`。顶层包分两类：

- **功能包（按业务能力）**：`auth`、`memory`、`mcp`、`skills`、`rag`、`eval`、`coordinator`。
  **功能包内部必须按职责/层分子包**，参考样板 `uct8086.ai.auth`（`config`/`controller`/`entity`/`mapper`/`service`）；禁止把多个不相关职责的类平铺在功能包根目录。主代码功能包根目录当前不允许直接放 `.java`（仅当确需功能级聚合门面时保留并在此说明）。
- **基础设施/横切层（保持既有分层）**：`core`（Agent 运行时、工具管线、会话/上下文/成本/权限/命令/锁）、`common`（公共枚举/模型/异常/审批 DTO）、`config`（全局数据源/Redis/PGVector/Secret 配置）、`api`（共享 REST 入口 `HarnessController` 与 `GlobalExceptionHandler`）、`auth`（认证授权，功能包样板）、`sandbox`（Bash 沙箱执行器）、`observability`（全流程 Trace）、`metrics`（Micrometer 指标）、`tasks`（Redis Stream 后台任务）、`persistence`（会话/消息共享持久化）、`vector`（PostgreSQL+pgvector 派生向量索引层）。

### 功能包内部职责子包约定

| 子包 | 职责 | 示例 |
|---|---|---|
| `controller` | 功能自有 REST Controller | `eval/controller/EvalController`、`auth/controller/AuthController` |
| `service` | 编排/门面/定时任务/业务流程 | `memory/service/MemoryService`、`skills/service/SkillRegistry` |
| `model` | 领域模型、枚举、DTO/请求/响应 record、异常 | `memory/model/MemoryEntry`、`rag/model/KnowledgeHit`、`skills/model/Skill` |
| `persistence` | Entity、Mapper、Store/Repository、数据库访问 | `memory/persistence/MemoryEntity`、`rag/persistence/KnowledgeDocumentMapper` |
| `tool` | Agent 工具（`HarnessTool` 实现）及工具私有支持类 | `memory/tool/MemorySaveTool`、`rag/tool/KnowledgeSearchTool` |
| `config` / `support` | 配置绑定（`*Properties`，按需）与纯函数 helper（无 Spring 依赖的清洗/解析/规则） | `rag/config/RagProperties`、`memory/support/MemorySanitizer` |
| 领域检索/上下文/合并子包 | 按功能语义拆分（`context`、`merge`、`retrieval`、`rerank`、`chunk`、`knowledge`、`wiki` 等） | `memory/context/MemoryContextBuilder`、`rag/context/RagContextBuilder`、`rag/rerank/RagReranker` |

### 可执行 checklist（改代码前逐条确认）

1. 先读 [AGENTS.md](../AGENTS.md)、本文目标功能包章节，以及 `auth` 或同类功能包已有子包风格，再动手。
2. 新增类按职责放进既有子包；只有确实出现新职责才新建子包，并同步更新本文与 `docs/architecture.md`。
3. **禁止平铺判定**：若功能包根目录出现 `*Controller`、`*Service`、`*Entity`/`*Mapper`、`*Tool`、`*Request`/`*Result` 等不同职责类混放，必须先按职责拆分子包。
4. 不把某功能专用的 Mapper/Service/Tool 散落到全局 `persistence`/`core/tool`/`api`；跨功能共享代码放 `common`/`core` 并在文档说明。功能自有 Controller 放功能包 `controller`，`api` 只保留共享入口。
5. 测试目录镜像主代码包结构（`src/test/java/uct8086/ai/<功能>/<职责>/...`）；移动后包级可见性（package-private）测试需与目标类同包，跨子包共享的 helper/方法须显式改为 `public`。
6. 移动类只改包、不重命名类；同步更新 `package`、所有 `import`、测试、字符串形式的全限定类名、反射/MyBatis Mapper 扫描、配置/资源/文档；Spring Boot 从 `uct8086.ai` 扫描全部子包，Mapper 以 `@Mapper` + 注解 SQL 声明，无 XML namespace；`application.yml` 配置前缀 `uct8086.ai.*` 不变。
7. 完成后执行 `git grep` 检查旧包名无残留、`mvn -q test` 全绿、`git diff --check` 通过，并更新 `docs/project-structure.md`、`docs/architecture.md` 及项目记忆 `.codebuddy/memory/`。

## common

公共枚举、模型和异常定义：

- **枚举**: `AgentRole`、`HookPhase`、`PermissionDecision`、`PermissionMode`、`TaskStatus`、`ToolCategory`、`SandboxMode`、`ToolErrorType`、`ToolInvocationStatus`（P0 batch 2B / P1 新增）
- **模型**: `AgentMessage`、`HookContext`、`HookDefinition`、`HookResult`、`PathRule`、`PermissionResult`、`SessionInfo`、`TokenUsage`、`ToolDescriptor`、`ToolExecutionContext`（含 runId/toolCallId/cancel/agentDepth/agentName）、`ToolResult`（含可选 `error_type`）（包：`uct8086.ai.common.model`）
- **审批 DTO**（`uct8086.ai.common.approval`）: `ApprovalRequest`、`ApprovalResult`、`ApprovalStatus`、`ToolApprovalHandler`、`ApprovalArgumentsSanitizer`
- **异常**: `Uct8086Exception`、`PermissionDeniedException`、`SkillLoadException`、`ToolExecutionException`、`CostLimitExceededException`

## auth

认证与授权（Spring Security；**功能包结构样板**：按 `config`/`controller`/`entity`/`mapper`/`service` 分职责子包）：

- `UserEntity` / `RoleEntity` — 用户、角色实体（PostgreSQL `auth_user`/`auth_role`）
- `UserMapper` / `RoleMapper` — MyBatis-Plus Mapper
- `AuthService` / `AuthTokenService` / `AuthController` — 登录、Token 签发
- `AuthTokenFilter` — Cookie Token 认证过滤器
- `SecurityConfig` — 安全配置（路径权限、放行规则）
- `CurrentUser` — 当前用户上下文（基于 ThreadLocal）

## persistence

持久化层（MyBatis-Plus）：

- `SessionEntity` / `MessageEntity` — 会话、消息实体
- `SessionMapper` / `MessageMapper` — 分页查询、增量查询
- `SessionSummaryEntity` / `SessionSummaryMapper` — 上下文压缩摘要表 `harness_session_summary`（按 `user_id+session_id` 隔离、`version` 递增、`up_to_message_id` checkpoint；旧版本保留）

## core

核心引擎和子系统：

- **engine** — `AgentEngine`（Agent Loop）、`AgentLoopResult`、`AgentLoopStats`、`HarnessToolCallbackAdapter`（Spring AI 桥接）、`HarnessToolCallingAdvisor`（自研同步/流式循环控制）、`AgentLoopGuard`（`max-turns`/`max-tool-calls`/请求 token 与费用预算，`Limit` 枚举）、`ModelRetryPolicy`（模型 API 可重试错误有限重试）、`PermissionAwareToolCallback`（MCP/外部回调保守权限 + 错误标记）、`TraceContextToolCallback`（跨线程 trace/context 传播 + max-tool-calls 拦截）、`ChatStreamEvent`（包：`uct8086.ai.core.engine`）
- **tool** — `ToolRegistry`、`HarnessTool` 接口、`AbstractTool`、`ToolExecutionService`/`DefaultToolExecutionService` 管线（schema 校验 → 权限/审批 → hook → 幂等 claim → 执行/只读重试 → journal/trace/metrics）、
  `ToolInvocationJournalService`（`harness_tool_invocation` 审计/副作用幂等 + P1 僵死 RUNNING 清理 `cleanupStaleInvocations`/启动与 cron + `uct8086.tool.invocation.stale_cleaned`）、`ToolInvocationEntity`/`ToolInvocationMapper`/`ToolIdempotencyKeyGenerator`、`ToolRetryPolicy`/`ToolErrorClassifier`/`ToolSchemaValidator`/`ToolSchemas`、`AgentTool`/`SendMessageTool`/`TaskStopTool`（编排三原语，P1 分布式/深度/协作取消）
- **tools** — 内置工具：`BashTool`、`FileReadTool`、`FileWriteTool`、`GlobTool`、`GrepTool`、`AtomicFileWriter`（临时文件 + fsync + 原子 move）、`WorkspacePathGuard`/`WorkspaceBoundaryException`（工作目录越界/符号链接防护）
- **approval**（`uct8086.ai.core.approval`）— `PendingApproval`、`ToolApprovalService`（DEFAULT 模式交互审批内存注册表：create/await/decide/cancel/cancelByRun，超时视为拒绝，`max-pending` 上限；单实例内存）
- **permission** — `PermissionChecker` 接口、`DefaultPermissionChecker`（四级安全模式 + 路径规则 + 危险命令拦截）
- **hook** — `HookManager`、`ToolHook` 接口（PreToolUse/PostToolUse 生命周期）
- **prompt** — `PromptAssembler`（系统提示组装）
- **session** — `SessionManager`（会话管理 + 消息历史，Redis ZSET + meta 缓存，消息缓存限 100 条）
- **context**（`uct8086.ai.core.context`，会话上下文压缩 / 工具结果前置层 / 滚动摘要）— `TokenEstimator`（确定性近似 token 估算：CJK ~1.5 字/token、其他 ~4 字/token、消息 +4 开销）、`ContextRedactor`（PII/secret 脱敏，保留业务数字）、`ContextKeyFact`/`ContextKeyFactExtractor`（数字+单位/日期/权限/约束/ID/路径/slots 抽取与关键事实保留校验）、`ContextSummary`/`ContextSummaryParser`/`ContextSummaryFormatException`（固定 schema 严格 JSON 解析/上限校验）、`ContextSummaryRenderer`（摘要正文与 Prompt 区块渲染）、`SessionSummary`（摘要领域 record）、`SessionSummaryService`（安全读写 + 乐观版本/唯一键冲突）、`ContextToolResultPreprocessor`（确定性无损/低损前置层：较早 `role=TOOL` 结果清理占位/大结果折叠，保留关键事实与 `harness_message #id`/工具名/`tool_call_id` 回查指针，不改原始实体）、`ContextCompressionService`（前置层 fail-open 集成、token 预算触发、最老段归档、滚动合并、脱敏、LLM 调用/超时/CostTracker 伪会话、关键事实校验、Redis 锁/本地降级、版本写入、重建、fallback、trace/metrics/日志）
- **cost** — `CostTracker`（Token 用量与成本追踪，PostgreSQL 明细 + 按用户配额熔断）
- **command** — `CommandRegistry`、`HarnessCommand` 接口（Slash 命令系统）
- **config** — `HarnessProperties`（`uct8086.ai.*` 配置）、`HarnessCoreAutoConfiguration`（自动注册工具）
- **lock** — `RedisLockService`（通用分布式锁：`SET NX PX` + owner token、Lua 安全释放/续租；Redis 不可用
  自动降级进程内锁并 warn；Canary 复用）
- **sandbox**（`uct8086.ai.sandbox`）— `SandboxCommandRunner` 接口、`ProcessSandboxRunner`（默认加固：cwd 锁定/env 白名单/硬超时/输出截断）、`DockerSandboxRunner`（可选容器隔离：`--network none`/只读根/`--cap-drop ALL`/资源限制/仅挂载工作目录，Docker 不可用 fail-closed）、`SandboxPaths` 等

## skills

技能加载、注册、检索与路由（`uct8086.ai.skills.*`）：

- **model** — `Skill`（name, description, content, sourcePath, metadata, whenToUse/whenNotToUse/category/subcategory）、`SkillMetadataPatch`、`SkillRoutingResult`、`SkillNotFoundException`
- **persistence** — `SkillEntity` / `SkillMapper`（用户技能持久化，PostgreSQL `harness_skill` 表）
- **retrieval** — `SkillRetriever`（关键词 + 可选 Embedding 粗排召回）、`SkillReranker`（LLM 精排，严格校验名称、失败降级粗排）、`SkillRouter`（渐进披露路由）、`SkillTree`（分类树）
- **service** — `SkillLoader`（从文件系统加载 Markdown 技能，解析 YAML frontmatter）、`SkillRegistry`（系统技能（项目目录）+ 用户技能注册/更新）、`SkillNormalizer`、`SkillPromptBuilder`（目录/提示词注入与预算截断）
- **tool** — `SkillLoadTool`、`SkillSearchTool`（`skill_load`/`skill_search` Agent 工具）、`SkillToolSupport`

## memory

持久化记忆存储 + 向量检索 + 语义去重 + 增量整理 + 用户档案 + 维护重建（`uct8086.ai.memory.*`，详见 [memory.md](./memory.md)）：

- **model** — `MemoryEntry` / `MemoryHistoryEntry` / `MemoryKind` / `MemoryStatus` / `MemorySourceType`（记忆领域模型与枚举）、`MemorySearchOptions` / `MemorySearchResult`、`MemoryValidationException`
- **context** — `MemoryContext`、`MemoryContextBuilder`（system prompt 注入：active profile summary 优先 → relevant → pinned，硬预算 3500 字符、总条数 ≤ 8）、`MemoryContextSelector`、`ConsolidationPlan`（整理操作计划，`ADD/UPDATE/MERGE/SUPERSEDE/SKIP`）
- **merge** — `MemoryMergeAdvisor`（语义合并 LLM 决策：快速模型 `semantic-dedupe-model`、虚拟线程超时、失败回落 ADD）、`MergeDecision`、`MemoryTextMatcher`（包含判断）、`MemoryLexicalSimilarity`（中文 bigram + 英文 token Dice）
- **persistence** — `MemoryEntity` / `MemoryMapper`、`MemoryHistoryEntity` / `MemoryHistoryMapper`（`harness_memory` 与 `harness_memory_history` append-only 审计）、`MemoryStore` / `MySqlMemoryStore`（PostgreSQL 实现，`harness_memory` 真相源；`MySqlMemoryStore` 为兼容类名保留）/ `FileMemoryStore`（旧文件实现，弃用，不再注册 Bean）
- **service** — `MemoryService`（编排门面：sanitize/hash、exact hash 去重、语义去重（`findSimilar` + `MemoryTextMatcher` 包含合并 + `MemoryMergeAdvisor`）、history/向量同步、`forget`/`restore`/`supersede`/`mergeDuplicate`、相关性优先混合检索）、`MemoryConsolidationService`（定时/手动增量整理：Redis 锁 + 水位线、现有记忆上下文、`ADD/UPDATE/MERGE/SUPERSEDE/SKIP` + `profileSummary`）、`MemoryMaintenanceService`（定时维护与 `POST /api/memory/reorganize`：补齐向量、exact 去重、跨类别语义合并、profile 合成、dryRun/maxMerges/合并对统计）、`MemoryProfileService`（用户档案 summary 合成/upsert/合并，`profile-categories`、`kind=summary`）、`MemoryVectorService`（记忆向量写入派生表 `harness_vector_index`（source_type=memory，幂等 upsert/跳过未变、不存原文）、按 userId 下推过滤检索、`findSimilar` 语义相似召回、`reindexMissingVectors` 缺失/过期向量补齐、`indexWithResult`）
- **tool** — `MemorySaveTool` / `MemorySearchTool` / `MemoryForgetTool`（`memory_save` / `memory_search` / `memory_forget` Agent 工具）、`MemoryToolSupport`
- **support** — `MemorySanitizer`（规范化/SHA-256/secret 检查）、`MemoryLlmJson`（LLM JSON 包裹提取）、`MemoryProfileRules`（档案分类/同主题规则）

## rag

知识库 / RAG / Wiki（`uct8086.ai.rag.*`，详见 [rag.md](./rag.md)）：

- **model** — `KnowledgeDocumentDetail`、`KnowledgeHit`、`KnowledgeIngestCommand`、`KnowledgeIngestResult`、`KnowledgeSearchOptions`、`KnowledgeSearchResult`、`KnowledgeNotFoundException`、`KnowledgeValidationException`、`KnowledgeWikiDetail`、`WikiBuildCandidate`、`WikiBuildRequest`、`WikiBuildResult`、`WikiSearchHit`、`WikiSourceRef`、`LegacyMigrationResult`
- **persistence** — `KnowledgeChunkEntity` / `KnowledgeChunkMapper`、`KnowledgeDocumentEntity` / `KnowledgeDocumentMapper`、`KnowledgeWikiEntity` / `KnowledgeWikiMapper`、`KnowledgeRepository`（PostgreSQL 真相源 + 词面检索）
- **chunk** — `TextChunker`（子块切分 + Small-to-Big 父块）
- **config** — `RagProperties`
- **context** — `RagContext`、`RagCitation`、`RagEnrichment`、`RagContextBuilder`（RAG 注入、wiki-first 路由、引用/预算/降级/trace）
- **rerank** — `RagReranker`（可选 LLM 精排，严格校验候选 id、失败降级融合顺序）
- **knowledge** — `KnowledgeService`（混合检索：向量 + 稀疏召回 RRF 融合）、`KnowledgeIngestService`（ingest/delete/reindex）、`KnowledgeVectorService`（知识向量写入派生索引）、`KnowledgeStaleHook`（文档更新后标记 wiki 过期）、`LegacyKnowledgeMigrator`（旧 `public.vector_store` 迁移）
- **wiki** — `KnowledgeWikiService`、`WikiBuildService`（LLM Wiki 构建/刷新）
- **tool** — `KnowledgeReadTool`、`KnowledgeSearchTool`、`KnowledgeToolSupport`、`WikiReadTool`、`WikiSearchTool`、`WikiToolSupport`（`knowledge_*` / `wiki_*` Agent 工具）

## vector

派生向量索引层（基础设施包，保持现有结构；PostgreSQL + pgvector；PostgreSQL 为业务真相源，PG 只存 embedding + 索引字段，不存原文）：

- `PgDerivedVectorStore` — 统一派生向量表 `harness_vector_index`（`source_type=knowledge_chunk|memory`）的 VectorStore/FilteredVectorStore/VectorStoreControl 实现：幂等 upsert（`content_hash+embedding_model+dimensions` 未变跳过、force 强制）、按 source_id 删除、SQL 下推 source_type/status/user/visibility/collection/scope 过滤与 cosine 相似度检索、懒初始化幂等建表（extension/表/唯一约束/过滤索引/HNSW）、PG/embedding 故障 fail-open、日志/trace/指标（不打印原文/secret/embedding）
- `VectorQueryFilter` / `FilteredVectorStore` / `VectorStoreControl` / `VectorUpsertResult` / `VectorRebuildResult` — 过滤条件、可选能力接口、结果模型
- `VectorIndexSettings` — `uct8086.ai.vector.*` 有效值解析与标识符校验（schema/table/维度/模型/池/重试/默认阈值）
- `VectorIndexMetrics` — `harness.vector.index/search/delete/fallback/rebuild` 计数与耗时（`VectorIndexMetrics`）
- `VectorBackfillService` — 按用户/collection 从 PostgreSQL 回填/重建知识或记忆向量（幂等、dryRun/force、逐项重试与失败隔离、统计/日志/trace/指标）；API：`POST /api/knowledge/vectors/rebuild`、`POST /api/memory/vectors/rebuild`
- `LegacyPublicVectorStore` — 旧 `public.vector_store` 删除适配器（仅供 `LegacyKnowledgeMigrator` 迁移后删除旧行，不创建/读取旧表）

## tasks

后台任务管理（分布式）：

- `BackgroundTask` — 后台任务 record（状态机：PENDING → RUNNING → COMPLETED/FAILED/CANCELLED）（包：`uct8086.ai.tasks`）
- `TaskManager` — 基于 **Redis Stream + 消费组** 的分布式任务（任务状态存 Redis Hash，跨实例共享、重启可恢复）

## coordinator

多 Agent 协作（P1 阶段 A 分布式化；`uct8086.ai.coordinator.*`）：

- **model** — `AgentScope`、`OrchestrationMode`（拓扑范围与模式过滤：LOCAL/COORDINATOR/SWARM；深度上限由 `uct8086.ai.orchestration.max-subagent-depth` 控制，超深时拒绝并剔除 `agent` 工具）、`RegistryMode`（auto/redis/memory）
- **registry** — `SubagentRegistry` 接口 + `Status`/`SubagentState`（RUNNING → COMPLETED/FAILED/STOPPED，
  STOPPED 终态且迟到结果丢弃；含 name/role/task/sessionId/depth/parentName/token/createdAt/updatedAt/lastResponse）、
  `InMemorySubagentRegistry`（进程内 fallback：`registry-mode=memory`、Redis 不可用降级；重启丢状态、多副本不可见）、
  `RedisSubagentRegistry` / `SubagentRedisOps` / `StringRedisSubagentOps` / `SubagentRecord`（Redis 状态后端）：
  `harness:subagent:{userId}:{name}` JSON 状态、`harness:subagent:lock:{userId}:{name}` SET NX PX 幂等占位、
  `harness:subagent:index:{userId}` 诊断索引；Lua 按 token 条件终态迁移/停止/续租，心跳续租 + TTL，
  运行期 Redis 异常 warn 并降级内存
- **config** — `SubagentRegistryConfiguration`（按 `uct8086.ai.orchestration.registry-mode` 装配后端）

已删除的遗留死代码：空文件 `TeamRegistry` 与无调用方的 `AgentCoordinator`/`Subagent` record（多 Agent 统一经
`agent`/`send_message`/`task_stop` 工具 + `SubagentRegistry`；不再保留未接线的 SUBTASK 分布式生产者）。

## mcp

MCP（Model Context Protocol）客户端集成（`uct8086.ai.mcp.*`）：

- **client** — `McpClient`、`McpSyncClient`（自实现 MCP 客户端/Sync 适配，原 `uct8086.ai.client` 迁入；SyncSpec 用反射实例化底层 `McpAsyncClient`）
- **config** — `McpConfigManager` — MCP 服务器配置管理（PostgreSQL `harness_mcp_server` 表，按 `user_id` 隔离，无内存缓存；启动时把旧 `.uct8086/mcp-servers/{userId}.json` 只读导入 DB，DB 已有配置则跳过）
- **model** — `McpConnectionInfo`（连接元数据 record）
- **persistence** — `McpServerEntity` / `McpServerMapper` — MCP 配置表实体与 MyBatis-Plus Mapper（`args_json` ↔ `List<String>`）
- **service** — `McpClientService`（连接 MCP 服务器、列出工具、调用工具、读取资源）、`McpConnectionManager`（MCP 连接管理，懒加载自动连接/超时/错误脱敏/关闭）
- **tool** — `SyncMcpToolCallback`、`SyncMcpToolCallbackProvider`（Spring AI ToolCallback 适配）、`McpToolUtils`（工具回调/名称/过滤辅助）

## api

REST API 共享入口层（`uct8086.ai.api`）：

- `HarnessController` — REST API 控制器，暴露所有子系统
  - 会话摘要 API：`GET /api/sessions/{id}/summary`（最新摘要/压缩中/可重建）、`GET /api/sessions/{id}/summaries`（版本历史回放）、`POST /api/sessions/{id}/summary/rebuild`（从原始消息强制重建新版本，失败不破坏旧摘要；会话归属校验/404/400）
- `GlobalExceptionHandler` — 全局异常处理（`CostLimitExceededException` → 429 等）

> 约定：`api` 只保留共享入口；各功能自有 Controller 放在对应功能包 `controller` 子包（例如 `EvalController`、`EvalCanaryController` 位于 `uct8086.ai.eval.controller`）。

## eval

Agent 评测体系 V1 + 生产化升级 A/B/C（`uct8086.ai.eval.*`，详见 [evaluation.md](./evaluation.md)）：

- **controller** — `EvalController`（Agent 评测 API：`/api/eval/suites`、`/runs`、`/trials`、`rescore/cancel/resume`，B1 新增 `POST /cases/draft` 与 `GET/POST/PUT/DELETE /cases`）、`EvalCanaryController`（B2 Canary API：`/api/eval/canary/status|run|events`）
- **model** — 结果契约：`Verdict`、`GraderResult`、`TrialEvidence`/`TurnEvidence`、`TrialRecord`、`EvalCase`、
  `EvalSuite`、`RunManifest`、`RunMetrics`/`RunCounts`/`SliceMetrics`/`KStats`/`ConfidenceInterval`、
  `GateConfig`/`GateConfigPatch`/`GateResult`/`GateCheck`、`BaselineComparison`、`EvalFixture`/`FixtureEvidence`/
  `OutcomeEvidence`、`EvalRunRequest`、`EvalError`
- **dsl** — `SuiteYamlLoader`（SnakeYAML 解析、snake_case→camelCase、校验、SHA-256 hash、unsupported 检测、
  fixture/outcome DSL）、`SuiteRegistry`（classpath `eval/suites/*.yaml` + 外部 `suite-dir` 覆盖/合并 +
  B1 每次读取合并 `eval_custom_case` enabled 行/动态合成纯自定义 suite，重算 hash/source 与
  `customCaseCount/customCaseIds`）
- **grader** — `EvalGrader`、`OutputGrader`、`ToolGrader`、`TraceGrader`、`BudgetGrader`、`SafetyGrader`、
  `OutcomeGrader`（A3/P1 `outcome-v1`）、`LlmJudgeGrader`、`JudgeClient`/`SpringAiJudgeClient`、`TrialScorer`、
  `EvalGraderConfiguration`
- **runner** — `EvalSolver`、`TrialContext`、`TrialExecution`、`AgentEngineEvalSolver`（真实调用 AgentEngine，
  每 trial 新建 session、多轮同 session、逐轮 TraceContext 绑定、传入 trial workspace override 与
  P2-A 单 run 模型/温度/Prompt suffix/judge model 覆盖）、
  `TrialRunner`（virtual thread 硬超时→LIMIT、异常→ERROR、评分→TrialRecord；fixture seed/cleanup 与 Outcome
  采集编排）、`EvalFixtureService`（A2 fixture seed/清理，评测用户作用域）、`TrialWorkspaceManager`（A3 每 trial
  独立 workspace 沙箱）、`OutcomeCollector`、`OutcomeDbClient`/`JdbcOutcomeDbClient`、`ReadOnlySqlValidator`
- **stats** — `StatsCalculator`（纯函数：counts/pass@1/pass@k/pass^k/Wilson/bootstrap/切片/P95）、
  `GateEvaluator`、`BaselineComparator`
- **service** — `EvalRunService`（启动/异步执行/幂等取消/续跑/离线重评/读模型；P2-A 单 run 覆盖校验 + A/B
  Experiments 多变体建 run/汇总；启动只读扫描超时 PENDING/RUNNING 孤儿 run 并 WARN，不自动修改）、
  `EvalStore`/`MyBatisEvalStore`、`RunManifestBuilder`（P2-A `systemPromptHash`/`toolSchemasHash`/
  `promptVariant`/`systemPromptSuffix(+hash)`）；A1 `EvalAccessService`（allow-list + 评测用户解析）；B1
  `EvalRedactor`（8 类脱敏）、
  `EvalCaseDraftService`（trial/trace/session 脱敏草稿）、`EvalCustomCaseService`（`eval_custom_case` CRUD/校验/
  冲突/版本）、`EvalCanaryEventService`；**canary**（B2 + P1）`EvalCanaryService`（定时/手动触发、Redis 分布式锁
  `harness:eval:canary:lock` + owner token、基线选择、监控、超时幂等 cancelRun、冷却/告警/单事件记录）、
  `CanaryAlertSupport`、`EvalAlertNotifier`/`WebhookEvalAlertNotifier`、`CanaryAlertPayload`；
  P2-A `CanaryRuntimeState`/`CanaryRuntimeStore`（`harness:eval:canary:current` Redis 共享 + owner/TTL +
  内存回退）；
  **persistence** — `EvalRunEntity`/`EvalTrialEntity`/`EvalRunMapper`/`EvalTrialMapper`，B1
  `EvalCustomCaseEntity`/`EvalCustomCaseMapper`，B2 `EvalCanaryEventEntity`/`EvalCanaryEventMapper`
- **api** — `EvalApiModels`（前端 REST DTO 契约）、`EvalCanaryModels`（B2 Canary DTO）、`EvalAccessInterceptor` +
  `EvalWebMvcConfig`（A1 `/api/eval/**` 401/403 JSON 守卫）
- **资源 / 迁移 / 脚本** — `src/main/resources/eval/suites/conversation-understanding.yaml`（suite 级星巴克记忆
  fixture）、`smoke-compliance.yaml`；PostgreSQL schema/seed 见 `docker/postgres/init/03-business-schema.sql` 与 `04-seed.sql`（含 mofete/ROLE_EVAL）、
  `v3`（`eval_custom_case`）、`v4`（`eval_canary_event`）、`v5`（`eval_run` A/B 实验列+索引）与
  `migration_add_mcp_v1.sql`（`harness_mcp_server`，
  fixture MCP 持久化依赖）；CI/发布门禁 `scripts/eval-gate.sh`、`scripts/eval-gate.ps1`、
  `.github/workflows/eval-gate.yml` 与 `deploy.sh --eval-gate` / `deploy.ps1 -EvalGate` 可选集成

## metrics

可观测性：

- `ChatMetrics` — 基础对话/RAG/知识库指标（请求数、Token、耗时、工具/轮次等），接入 Actuator/Prometheus
- `HarnessObservabilityMetrics` — P1 生产指标（`uct8086.tool.invocations/duration/retries/approvals/error_types`、`uct8086.agent.limits/model_retries`、`uct8086.subagent.events`、`uct8086.eval.canary.runs`、`uct8086.tool.invocation.stale_cleaned`、`uct8086.context.compression/duration/summary_tokens`）；注入 `MeterRegistry` 缺失/异常时安全 no-op；清单/标签/PromQL/SQL 报表见 [observability.md](./observability.md)

## observability

全流程 Trace（`harness_trace_event` + MDC `[traceId]`）：

- `TraceContext` / `TraceContextHolder` / `TraceRecorder` / `DefaultTraceRecorder` / `NoopTraceRecorder` / `TraceFilter` / `TraceEventEntity` / `TraceEventMapper` — trace 上下文、ThreadLocal+MDC 绑定、HTTP `X-Trace-Id` 过滤、事件 best-effort 落库；查询 API `GET /api/traces/{traceId}`、`GET /api/traces?sessionId=`

## 资源 / 迁移（上下文压缩）

- `src/main/resources/eval/suites/context-compression.yaml` — 长对话上下文压缩评测套件（早期数字/日期/权限口径 + 多轮填充 + 追问；断言关键事实与 `context_compress` trace；说明前置层仅作用于 `role=TOOL` 历史、由单测覆盖）；
- `docker/postgres/init/03-business-schema.sql` — `harness_session_summary` 等全部业务表幂等建表，`04-seed.sql` 幂等 seed，`docker/postgres/migrate.sh` 幂等应用/校验；
- 文档 `docs/context-compression.md`（五层治理对照、前置层设计/配置/格式/指标/边界、摘要设计与公式/schema/校验降级/API/评测/边界）。
- 派生向量索引迁移：`docker/postgres/init/02-vector-index.sql`（幂等建 extension/表/唯一约束/过滤索引/HNSW，默认 `public.harness_vector_index`）；PostgreSQL 业务表结构不变，向量可随时从 PostgreSQL 重建（见 deployment.md §6.1.1）。

## sandbox / 配置

- `uct8086.ai.sandbox` — Bash 沙箱可插拔执行器（运行时/基础设施层小包，保持现有结构；被 `core/tools/BashTool` 使用）
- `uct8086.ai.config.SecretFileEnvironmentPostProcessor` — 通用 `*_FILE` Secret 文件读取（Spring Boot 4 `org.springframework.boot.EnvironmentPostProcessor`，`META-INF/spring.factories` 注册；`SPRING_DATASOURCE_PASSWORD_FILE` 等映射、显式 env > 文件 > `application.yml`、内容不入日志）；`RedisConfig`、`PostgresJdbcConfig`（@Primary PostgreSQL JdbcTemplate/Hikari 主数据源）、`PgVectorConfig`（复用主 `JdbcTemplate` 的 `pgVectorJdbcTemplate`/`harnessVectorStore`/`pgVectorStore` 旧表删除适配器）等

## app

Spring Boot 应用入口：

- `AiApplication` — 主启动类（含 `@EnableScheduling`）
