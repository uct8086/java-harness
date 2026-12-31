# AGENTS.md — java-harness 仓库协作规则（所有 bot / 开发者必读）

本文是仓库根**权威规则文件**。任何 bot（Codex、Claude、Cursor、CodeBuddy 等）或开发者修改 `java-harness` 后端代码、测试、资源、配置或结构文档，**必须遵守本文件**；评审与后续重构均以此为准。

## 0. 底线与兼容约束

- 适用范围：`src/main/java/uct8086/ai/`、`src/test/java/uct8086/ai/`、资源/配置/测试/结构文档。
- 保留仓库既有改动：当前主线已包含 MySQL → 单一 PostgreSQL + pgvector 迁移等历史改造。**禁止**为目录重构 revert / stash / 丢弃任何非本次改动；默认不要 commit / push / 重启容器 / 执行数据库迁移 / 直连修改数据库（除非用户明确要求）。
- 目录重构只移动包，**不重命名类**（确需重命名必须全仓更新并说明理由）；不得改变业务行为、Spring Bean 默认名、REST API 路径/契约、SQL、配置键（`uct8086.ai.*`）、测试语义。
- 不修改 `.env` 与数据库数据；不做与当前任务无关的功能逻辑“顺手修复”，发现其他 bot 的问题只记录不擅自修改。

## 1. 强制包结构规范

### 1.1 功能包 = 按业务能力划分的顶层包

功能包包括：`auth`、`memory`、`mcp`、`skills`、`rag`、`eval`、`coordinator`。以后新增业务能力同样按功能建顶层包（例如 `foo`），但**功能包内部必须按职责分子包**。

### 1.2 功能包内部必须按职责/层分子包（参考样板 `uct8086.ai.auth`）

`auth` 的 `config` / `controller` / `entity` / `mapper` / `service` 是标准样板。按需选用下列子包，命名保持职责清晰：

| 子包 | 放什么 |
|---|---|
| `controller` | 功能自有 REST Controller（如 `auth/controller/AuthController`、`eval/controller/EvalController`） |
| `service` | 编排/门面/定时任务/业务流程（如 `MemoryService`、`SkillRegistry`、`KnowledgeService`） |
| `model` | 领域模型、枚举、DTO/请求/响应 record、功能内异常（如 `MemoryEntry`、`KnowledgeHit`、`SkillNotFoundException`） |
| `persistence` | Entity、Mapper、Store/Repository、数据库访问（如 `MemoryEntity`/`MemoryMapper`/`MemoryStore`、`KnowledgeDocumentMapper`） |
| `tool` | Agent 工具（`HarnessTool` 实现）及工具私有支持类（如 `MemorySaveTool`、`KnowledgeSearchTool`、`*ToolSupport`） |
| `config` | 功能配置绑定（`*Properties`，按需；如 `rag/config/RagProperties`） |
| `support` | 纯函数 helper（清洗/解析/规则，无 Spring 依赖；如 `memory/support/MemorySanitizer`、`MemoryLlmJson`、`MemoryProfileRules`） |
| 领域语义子包 | 按功能复杂度拆分：`context`、`merge`、`retrieval`、`rerank`、`chunk`、`knowledge`、`wiki`、`canary`、`dsl`、`grader`、`runner`、`stats`、`api`（仅 DTO/拦截器等 API 支撑）等 |

**硬性规则**：

1. **禁止把多个不相关职责的类继续平铺在功能包根目录**。当前 `memory`/`mcp`/`skills`/`rag`/`coordinator`/`eval` 的**主代码**根目录不得直接放 `.java`。
2. 功能包根目录仅允许保留功能级聚合入口/极少公共门面；确实需要时必须在 `docs/project-structure.md` 说明。
3. **平铺判定**：若功能包根目录出现 `*Controller`、`*Service`、`*Entity`/`*Mapper`、`*Tool`、`*Request`/`*Result` 等不同职责类混放，必须先拆入对应职责子包再提交。
4. 功能内异常放功能包 `model`（当前 `MemoryValidationException`、`SkillNotFoundException`、`KnowledgeNotFoundException`/`KnowledgeValidationException`）；不要散落到 `common.exception`，除非确为跨功能共享异常。
5. 跨子包共享的 helper/方法（如 `MemoryProfileRules`、`MemoryLlmJson`、`MemoryTextMatcher`、`MemoryLexicalSimilarity`、`RagReranker.stripJsonWrapper`、`KnowledgeService.extractKeywords`）必须显式 `public`；不要依赖“同包可见”跨越子包。
6. 不重命名类；移动/新增包必须同步 `package`、所有 `import`（主代码 + 测试 + 配置/资源/文档中的全限定类名），并保持类名不变。

### 1.3 基础设施 / 横切层（保持既有分层，不为统一而乱改）

- `core`：Agent 运行时与工具管线（`engine`/`tool`/`tools`/`approval`/`permission`/`hook`/`prompt`/`session`/`context`/`conversation`/`cost`/`command`/`config`/`lock`）。
- `common`：公共枚举/模型/异常、审批 DTO（`approval`/`enums`/`exception`/`model`）。
- `config`：全局基础设施配置（Redis/PostgreSQL/PGVector/Secret 文件）。
- `api`：**仅共享 REST 入口**（`HarnessController`、`GlobalExceptionHandler`）。功能自有 Controller 必须放功能包 `controller`（如 `eval/controller/EvalCanaryController`）。
- `auth`：认证授权（功能包样板）。
- `sandbox`、`observability`、`metrics`、`tasks`、`persistence`、`vector`：运行时/基础设施层小包，当前保持现有结构（`persistence` 只放会话/消息等共享持久化）。
- 禁止把某功能专用的 Mapper/Service/Tool 散落到全局 `persistence`/`core/tool`/`api` 等共享包（已有共享框架机制如 `core/tool` 工具注册表/管道、`core/tool/AgentTool` 等编排三原语除外）。跨功能共享代码放 `common`/`core` 并在文档说明。

### 1.4 测试目录镜像主代码包结构

- `src/test/java/uct8086/ai/<功能>/<职责>/...` 必须与主代码包一致；集成/跨功能测试按主要被测功能归位。
- 移动包时测试必须同步移动 `package`/`import`；依赖同包 package-private 可见性的测试要与目标类同子包，或把跨子包 helper/方法改为 `public`。
- 测试共享 fixture 放 `src/test/java/uct8086/ai/<功能>/support/` 并保持可被其他测试包访问（`public`），不要散落平铺。
- 修改不得减少/删除既有测试断言；`mvn -q test` 必须全绿。

## 2. 修改前 checklist（逐条执行）

1. 先读本文件、`docs/project-structure.md`（尤其「目录与包结构规范」）、`docs/architecture.md` 与目标功能包现有子包/`auth` 样板。
2. 新类确定归属：先找现有职责子包；确实没有合适职责才新建子包，并同步更新 `docs/project-structure.md` 与 `docs/architecture.md`。
3. 移动类时全仓搜索旧包名/类名（含测试、字符串 FQCN、反射、Spring 配置、MyBatis Mapper 扫描、`application.yml`/`logback`、文档、脚本）：
   - `git grep --untracked <old-package-or-class>`（注意新建/未跟踪文件也要查）
   - 检查 `@MapperScan`/`@ComponentScan`/`@EntityScan`、Mapper XML namespace（当前 Mapper 均为 `@Mapper` + 注解 SQL，无 XML；如新增 XML 必须同步 namespace）
   - 检查 MyBatis-Plus/Flyway/资源路径/`META-INF/spring.factories` 中的 FQCN
4. 只改包不重命名类；保留 `application.yml` 配置前缀 `uct8086.ai.*` 与所有环境变量/Bean 名。
5. 同步测试包结构与 import；跨子包 helper 可见性改为 `public`；避免循环依赖/Spring 注入问题。
6. 运行 `mvn -q test`（全量）与 `git diff --check`；确认旧包名零残留、无未引用旧 FQCN/配置。
7. 更新 `docs/project-structure.md`、`docs/architecture.md`、`README.md`（涉及结构/路径时）与 `.codebuddy/memory/`（见 §5）。

## 3. 当前功能包布局（2026-12-31 重构后）

```text
uct8086.ai
├── api/                  # 共享入口：HarnessController、GlobalExceptionHandler
├── auth/                 # 样板：config/controller/entity/mapper/service
├── memory/
│   ├── model/            # MemoryEntry/MemoryHistoryEntry/MemoryKind/MemoryStatus/MemorySourceType/MemorySearchOptions/MemorySearchResult/MemoryValidationException
│   ├── context/          # MemoryContext/MemoryContextBuilder/MemoryContextSelector/ConsolidationPlan
│   ├── merge/            # MemoryMergeAdvisor/MergeDecision/MemoryTextMatcher/MemoryLexicalSimilarity
│   ├── persistence/      # MemoryEntity/MemoryMapper/MemoryHistoryEntity/MemoryHistoryMapper/MemoryStore/MySqlMemoryStore/FileMemoryStore
│   ├── service/          # MemoryService/MemoryConsolidationService/MemoryMaintenanceService/MemoryProfileService/MemoryVectorService
│   ├── tool/             # MemorySaveTool/MemorySearchTool/MemoryForgetTool/MemoryToolSupport
│   └── support/          # MemorySanitizer/MemoryLlmJson/MemoryProfileRules
├── mcp/
│   ├── client/           # McpClient/McpSyncClient（原 uct8086.ai.client）
│   ├── config/           # McpConfigManager
│   ├── model/            # McpConnectionInfo
│   ├── persistence/      # McpServerEntity/McpServerMapper
│   ├── service/          # McpClientService/McpConnectionManager
│   └── tool/             # SyncMcpToolCallback/SyncMcpToolCallbackProvider/McpToolUtils
├── skills/
│   ├── model/            # Skill/SkillMetadataPatch/SkillRoutingResult/SkillNotFoundException
│   ├── persistence/      # SkillEntity/SkillMapper
│   ├── retrieval/        # SkillRetriever/SkillReranker/SkillRouter/SkillTree
│   ├── service/          # SkillLoader/SkillRegistry/SkillNormalizer/SkillPromptBuilder
│   └── tool/             # SkillLoadTool/SkillSearchTool/SkillToolSupport
├── rag/
│   ├── model/            # Knowledge*/Wiki* 模型、异常、命令/结果、LegacyMigrationResult
│   ├── persistence/      # KnowledgeChunk/Document/Wiki Entity+Mapper、KnowledgeRepository
│   ├── chunk/            # TextChunker
│   ├── config/           # RagProperties
│   ├── context/          # RagContext/RagCitation/RagEnrichment/RagContextBuilder
│   ├── rerank/           # RagReranker
│   ├── knowledge/        # KnowledgeService/KnowledgeIngestService/KnowledgeVectorService/KnowledgeStaleHook/LegacyKnowledgeMigrator
│   ├── wiki/             # KnowledgeWikiService/WikiBuildService
│   └── tool/             # KnowledgeReadTool/KnowledgeSearchTool/KnowledgeToolSupport/WikiReadTool/WikiSearchTool/WikiToolSupport
├── coordinator/
│   ├── model/            # AgentScope/OrchestrationMode/RegistryMode
│   ├── registry/         # SubagentRegistry/InMemorySubagentRegistry/RedisSubagentRegistry/SubagentRedisOps/StringRedisSubagentOps/SubagentRecord
│   └── config/           # SubagentRegistryConfiguration
└── eval/
    ├── controller/       # EvalController/EvalCanaryController（原 uct8086.ai.api）
    ├── api/              # EvalApiModels/EvalCanaryModels/EvalJudgeReviewModels/EvalAccessInterceptor/EvalWebMvcConfig
    ├── model/ dsl/ grader/ runner/ stats/ service/ canary/ persistence/  # 既有职责子包
    └── ...
```

### 主要旧 → 新包映射（本次重构）

| 旧包 | 新包 |
|---|---|
| `uct8086.ai.memory.<Class>` | 按职责拆到 `uct8086.ai.memory.{model,context,merge,persistence,service,tool,support}` |
| `uct8086.ai.mcp.<Class>` | 按职责拆到 `uct8086.ai.mcp.{config,model,persistence,service,tool}` |
| `uct8086.ai.client.McpClient` / `McpSyncClient` | `uct8086.ai.mcp.client.*` |
| `uct8086.ai.skills.<Class>` | 按职责拆到 `uct8086.ai.skills.{model,persistence,retrieval,service,tool}` |
| `uct8086.ai.rag.<Class>` | 按职责拆到 `uct8086.ai.rag.{model,persistence,chunk,config,context,rerank,knowledge,wiki,tool}` |
| `uct8086.ai.coordinator.<Class>` | 按职责拆到 `uct8086.ai.coordinator.{model,registry,config}` |
| `uct8086.ai.api.EvalController` / `EvalCanaryController` | `uct8086.ai.eval.controller.*` |

> 完整类→子包清单与职责说明见 `docs/project-structure.md`；测试目录与主代码同名子包镜像。

## 4. 常见错误示例（禁止）

- ❌ 在 `uct8086.ai.memory` 根目录新增 `MemoryXxxService` / `MemoryXxxEntity` / `MemoryXxxTool` 混放 → ✅ 放进 `memory/service`、`memory/persistence`、`memory/tool`。
- ❌ 把功能自有 Mapper 加到全局 `uct8086.ai.persistence` 或把功能 Controller 加到 `uct8086.ai.api` → ✅ 放对应功能包 `persistence` / `controller`。
- ❌ 移动类后只改主代码不改测试/文档/配置引用 → ✅ 全仓 grep 旧包名并同步。
- ❌ 在功能包内为图省事继续把 helper 设为 package-private 并让其他子包依赖 → ✅ 跨子包 helper 显式 `public`，或留在同一职责子包。
- ❌ 为了“统一”重命名已有类、Bean、API 或配置键 → ✅ 保持兼容，仅移动包。

## 5. 相关文档与项目记忆

- 结构规范与类职责：`docs/project-structure.md`（「目录与包结构规范」+ 各包职责）
- 架构总览/知识地图：`docs/architecture.md`
- 快速上手/目录树：`README.md`
- 项目记忆（本地、gitignore）：`.codebuddy/memory/MEMORY.md` 与 `.codebuddy/memory/YYYY-MM-DD.md`（每次结构/规则变更追加记录；不得删除或覆盖他人条目）
- 其他专题文档：`docs/memory.md`、`docs/rag.md`、`docs/skills.md`、`docs/evaluation.md`、`docs/configuration.md`、`docs/deployment.md` 等；涉及包路径/类名变更时一并同步。
