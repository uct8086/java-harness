# 项目结构详情

`uct8086-ai` 各模块的类职责说明。

## common

公共枚举、模型和异常定义：

- **枚举**: `AgentRole`、`HookPhase`、`PermissionDecision`、`PermissionMode`、`TaskStatus`、`ToolCategory`
- **模型**: `AgentMessage`、`HookContext`、`HookDefinition`、`HookResult`、`PathRule`、`PermissionResult`、`SessionInfo`、`TokenUsage`、`ToolDescriptor`、`ToolExecutionContext`、`ToolResult`（包：`uct8086.ai.common.model`）
- **异常**: `Uct8086Exception`、`PermissionDeniedException`、`SkillLoadException`、`ToolExecutionException`、`CostLimitExceededException`

## auth

认证与授权（Spring Security）：

- `UserEntity` / `RoleEntity` — 用户、角色实体（MySQL `auth_user`/`auth_role`）
- `UserMapper` / `RoleMapper` — MyBatis-Plus Mapper
- `AuthService` / `AuthTokenService` / `AuthController` — 登录、Token 签发
- `AuthTokenFilter` — Cookie Token 认证过滤器
- `SecurityConfig` — 安全配置（路径权限、放行规则）
- `CurrentUser` — 当前用户上下文（基于 ThreadLocal）

## persistence

持久化层（MyBatis-Plus）：

- `SessionEntity` / `MessageEntity` — 会话、消息实体
- `SessionMapper` / `MessageMapper` — 分页查询、增量查询

## core

核心引擎和子系统：

- **engine** — `AgentEngine`（Agent Loop）、`AgentLoopResult`、`HarnessToolCallbackAdapter`（Spring AI 桥接）（包：`uct8086.ai.core.engine`）
- **tool** — `ToolRegistry`、`HarnessTool` 接口、`AbstractTool`、`ToolExecutionService` 管线
- **tools** — 内置工具：`BashTool`、`FileReadTool`、`FileWriteTool`、`GlobTool`、`GrepTool`
- **permission** — `PermissionChecker` 接口、`DefaultPermissionChecker`（四级安全模式 + 路径规则 + 危险命令拦截）
- **hook** — `HookManager`、`ToolHook` 接口（PreToolUse/PostToolUse 生命周期）
- **prompt** — `PromptAssembler`（系统提示组装）
- **session** — `SessionManager`（会话管理 + 消息历史，Redis ZSET + meta 缓存，消息缓存限 100 条）
- **cost** — `CostTracker`（Token 用量与成本追踪，MySQL 明细 + 按用户配额熔断）
- **command** — `CommandRegistry`、`HarnessCommand` 接口（Slash 命令系统）
- **config** — `HarnessProperties`（`uct8086.ai.*` 配置）、`HarnessCoreAutoConfiguration`（自动注册工具）

## skills

技能加载与注册系统：

- `Skill` — 技能 record（name, description, content, sourcePath, metadata）（包：`uct8086.ai.skills`）
- `SkillLoader` — 从文件系统加载 Markdown 技能，解析 YAML frontmatter
- `SkillRegistry` — 技能注册表：系统技能（项目目录）+ 用户技能（MySQL `harness_skill` 表）
- `SkillEntity` / `SkillMapper` — 用户技能持久化

## memory

持久化记忆存储 + 向量检索 + 语义去重 + 增量整理 + 用户档案 + 维护重建（详见 [memory.md](./memory.md)）：

- `MemoryEntry` / `MemoryHistoryEntry` / `MemoryKind` / `MemoryStatus` / `MemorySourceType` — 记忆领域模型与枚举（包：`uct8086.ai.memory`）
- `MemoryStore` / `MySqlMemoryStore` / `FileMemoryStore` — 存储接口/MySQL 实现（`harness_memory` 真相源）/旧文件实现（弃用，不再注册 Bean）
- `MemoryEntity` / `MemoryMapper`、`MemoryHistoryEntity` / `MemoryHistoryMapper` — `harness_memory` 与 `harness_memory_history`（append-only 审计）持久化
- `MemoryService` — 编排门面：sanitize/hash、exact hash 去重、语义去重（`findSimilar` + `MemoryTextMatcher` 包含合并 + `MemoryMergeAdvisor`）、history/向量同步、`forget`/`restore`/`supersede`/`mergeDuplicate`、相关性优先混合检索
- `MemorySanitizer`、`MemoryTextMatcher`、`MemoryLexicalSimilarity`、`MemoryLlmJson`、`MemoryProfileRules`、`MergeDecision` — 安全检查/包含判断/词面 Dice/LLM JSON 解析/档案规则/合并决策模型
- `MemoryVectorService` — 记忆向量化写入 pgvector、按 userId 相关检索、`findSimilar` 语义相似召回、`reindexMissingVectors` 缺失向量补齐
- `MemoryContextBuilder` — system prompt 注入（active profile summary 优先 → relevant → pinned，硬预算 3500 字符、总条数 ≤ 8）
- `MemoryConsolidationService` / `ConsolidationPlan` / `MemoryContextSelector` — 定时/手动增量整理（Redis 锁 + 水位线、现有记忆上下文、`ADD/UPDATE/MERGE/SUPERSEDE/SKIP` + `profileSummary`）
- `MemoryMergeAdvisor` — 语义合并 LLM 决策（快速模型 `semantic-dedupe-model`、虚拟线程超时、失败回落 ADD）
- `MemoryProfileService` — 用户档案 summary 合成/upsert/合并（`profile-categories`、`kind=summary`）
- `MemoryMaintenanceService` — 定时维护与 `POST /api/memory/reorganize`（补齐向量、exact 去重、跨类别语义合并、profile 合成、dryRun/maxMerges/合并对统计）
- `MemorySaveTool` / `MemorySearchTool` / `MemoryForgetTool` — `memory_save` / `memory_search` / `memory_forget` Agent 工具

## tasks

后台任务管理（分布式）：

- `BackgroundTask` — 后台任务 record（状态机：PENDING → RUNNING → COMPLETED/FAILED/CANCELLED）（包：`uct8086.ai.tasks`）
- `TaskManager` — 基于 **Redis Stream + 消费组** 的分布式任务（任务状态存 Redis Hash，跨实例共享、重启可恢复）

## coordinator

多 Agent 协作：

- `Subagent` — 子 Agent record（id, name, role, systemPrompt, status）（包：`uct8086.ai.coordinator`）
- `AgentCoordinator` — 子 Agent 生成、任务委派
- `TeamRegistry` — Agent 团队注册表

## mcp

MCP（Model Context Protocol）客户端集成：

- `McpClientService` — 连接 MCP 服务器、列出工具、调用工具、读取资源
- `McpConnectionManager` — MCP 连接管理（懒加载自动连接）
- `McpConfigManager` — MCP 服务器配置管理（MySQL `harness_mcp_server` 表，按 `user_id` 隔离，无内存缓存；启动时把旧 `.uct8086/mcp-servers/{userId}.json` 只读导入 DB，DB 已有配置则跳过）
- `McpServerEntity` / `McpServerMapper` — MCP 配置表实体与 MyBatis-Plus Mapper（`args_json` ↔ `List<String>`）
- `SyncMcpToolCallback` — Spring AI ToolCallback 适配

## api

REST API 层：

- `HarnessController` — REST API 控制器，暴露所有子系统
- `EvalController` — Agent 评测 API（`/api/eval/suites`、`/runs`、`/trials`、`rescore/cancel/resume`，B1 新增
  `POST /cases/draft` 与 `GET/POST/PUT/DELETE /cases`）
- `EvalCanaryController` — B2 Canary API（`/api/eval/canary/status|run|events`）
- `GlobalExceptionHandler` — 全局异常处理（`CostLimitExceededException` → 429 等）

## eval

Agent 评测体系 V1 + 生产化升级 A/B/C（`uct8086.ai.eval.*`，详见 [evaluation.md](./evaluation.md)）：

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
  每 trial 新建 session、多轮同 session、逐轮 TraceContext 绑定、传入 trial workspace override）、
  `TrialRunner`（virtual thread 硬超时→LIMIT、异常→ERROR、评分→TrialRecord；fixture seed/cleanup 与 Outcome
  采集编排）、`EvalFixtureService`（A2 fixture seed/清理，评测用户作用域）、`TrialWorkspaceManager`（A3 每 trial
  独立 workspace 沙箱）、`OutcomeCollector`、`OutcomeDbClient`/`JdbcOutcomeDbClient`、`ReadOnlySqlValidator`
- **stats** — `StatsCalculator`（纯函数：counts/pass@1/pass@k/pass^k/Wilson/bootstrap/切片/P95）、
  `GateEvaluator`、`BaselineComparator`
- **service** — `EvalRunService`（启动/异步执行/取消/续跑/离线重评/读模型）、`EvalStore`/`MyBatisEvalStore`、
  `RunManifestBuilder`；A1 `EvalAccessService`（allow-list + 评测用户解析）；B1 `EvalRedactor`（8 类脱敏）、
  `EvalCaseDraftService`（trial/trace/session 脱敏草稿）、`EvalCustomCaseService`（`eval_custom_case` CRUD/校验/
  冲突/版本）、`EvalCanaryEventService`；**canary**（B2）`EvalCanaryService`（定时/手动触发、基线选择、监控、
  冷却/告警/事件）、`CanaryAlertSupport`、`EvalAlertNotifier`/`WebhookEvalAlertNotifier`、`CanaryAlertPayload`；
  **persistence** — `EvalRunEntity`/`EvalTrialEntity`/`EvalRunMapper`/`EvalTrialMapper`，B1
  `EvalCustomCaseEntity`/`EvalCustomCaseMapper`，B2 `EvalCanaryEventEntity`/`EvalCanaryEventMapper`
- **api** — `EvalApiModels`（前端 REST DTO 契约）、`EvalCanaryModels`（B2 Canary DTO）、`EvalAccessInterceptor` +
  `EvalWebMvcConfig`（A1 `/api/eval/**` 401/403 JSON 守卫）
- **资源 / 迁移 / 脚本** — `src/main/resources/eval/suites/conversation-understanding.yaml`（suite 级星巴克记忆
  fixture）、`smoke-compliance.yaml`；迁移 `docker/mysql/init/migration_add_eval_v1.sql`、`v2`（mofete/ROLE_EVAL）、
  `v3`（`eval_custom_case`）、`v4`（`eval_canary_event`）与 `migration_add_mcp_v1.sql`（`harness_mcp_server`，
  fixture MCP 持久化依赖）；CI/发布门禁 `scripts/eval-gate.sh`、`scripts/eval-gate.ps1`、
  `.github/workflows/eval-gate.yml` 与 `deploy.sh --eval-gate` / `deploy.ps1 -EvalGate` 可选集成

## metrics

可观测性：

- `ChatMetrics` — 对话指标（请求数、Token、耗时），接入 Actuator/Prometheus

## app

Spring Boot 应用入口：

- `AiApplication` — 主启动类（含 `@EnableScheduling`）
