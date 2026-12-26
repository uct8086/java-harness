# UCT8086-AI: Open Agent Harness

> 基于 Java 21 + Spring Boot 4.0 + Spring AI 2.0 构建的 AI Agent Harness 基础设施，提供完整的 Agent 工程化能力。
>
> **架构总览（统一入口）**：[docs/architecture.md](./docs/architecture.md) — 分层架构、请求链路、运行时边界、存储、评测与发布治理、知识地图与当前限制。

## 项目简介

UCT8086-AI（Open Agent Harness）是一个用 Java 技术栈实现的 AI Agent 管理框架，目标是提供类似 OpenHarness 的全套 Harness 流程管控能力，涵盖工具管理、权限控制、Hook 机制、Agent 引擎、Prompt 组装、会话管理、成本追踪等完整 AI 工程化能力。

### 核心能力

| 能力 | 说明 |
|------|------|
| **Agent Loop** | 查询 → 模型调用 → 工具执行 → 结果回传 → 循环直到完成，支持 **SSE 流式** token 级输出；服务端强制 `max-turns` / `max-tool-calls` / 请求 token 与费用预算上限，模型 API 可重试错误指数退避有限重试（流式输出后不重试） |
| **Authentication / Authorization** | Spring Security + Cookie Token 登录，用户/角色（ROLE_USER/ROLE_ADMIN），**全功能按用户隔离** |
| **Tool Registry** | 工具注册、发现、分类管理，支持动态注册插件和 MCP 工具 |
| **Permission System** | 四级安全模式（DEFAULT / AUTO / PLAN_MODE / READ_ONLY），路径级规则控制，危险命令拦截；DEFAULT 写/执行工具**交互式审批**（SSE `approval_required` + `POST /api/chat/approvals/{id}`，默认超时拒绝，同步接口默认拒绝）；Bash 可插拔命令沙箱（process 加固默认 / docker 容器隔离可选）；文件工具工作目录越界/符号链接防护 |
| **Hook System** | PreToolUse / PostToolUse 生命周期钩子，支持阻止执行或修改结果 |
| **Skill System** | 系统技能（代码目录 Markdown）+ 用户技能（MySQL `harness_skill` 表） |
| **Memory System** | 跨会话记忆，**MySQL 持久化 + 系统自动总结（现有记忆上下文 + ADD/UPDATE/MERGE/SUPERSEDE/SKIP 操作语义 + profileSummary 用户档案聚合）+ pgvector 相关检索/语义去重/维护合并** |
| **Context Compression** | 长对话滚动摘要：原始消息为事实源，`harness_session_summary` 版本化/checkpoint/可重建；按 token 预算触发压缩最老段并保留最近 K 条原始消息；确定性关键事实抽取+校验（数字/日期/权限必须保留）、PII 脱敏、快速模型固定 schema、Redis 锁/DB 乐观版本、失败回退；`Conversation Summary` 注入 + `GET /api/sessions/{id}/summary`、`GET .../summaries`、`POST .../summary/rebuild`；详见 [docs/context-compression.md](./docs/context-compression.md) |
| **Session Management** | 会话创建、恢复、历史记录（Redis ZSET + meta 缓存），消息缓存限 100 条 |
| **Cost Tracking** | Token 用量与成本追踪（MySQL `cost_usage` 明细），**按用户配额熔断** |
| **Multi-Agent Coordination** | LLM 驱动的动态 Agent 编排：`agent`/`send_message`/`task_stop` 三原语 + LOCAL/COORDINATOR/SWARM 拓扑约束 + Redis Stream 分布式派发 |
| **RAG Knowledge Base** | 基于 pgvector + Ollama 的语义检索，与记忆按 userId/type 隔离 |
| **MCP Client** | Model Context Protocol 客户端集成（Streamable HTTP，超时 + 自动连接；服务器配置持久化 MySQL `harness_mcp_server`） |
| **Metrics** | Actuator + Prometheus（`/actuator/prometheus`）指标：对话请求/失败/Token/耗时 + P1 `uct8086.tool.*`（调用/耗时/重试/审批/错误类型）、`uct8086.agent.*`（限额/模型重试）、`uct8086.subagent.events`、`uct8086.eval.canary.runs`、`uct8086.tool.invocation.stale_cleaned`、`uct8086.context.compression*`（outcome/model/duration/summary_tokens）；指标清单/PromQL/SQL 报表见 [docs/observability.md](./docs/observability.md) |
| **Agent Evaluation** | 原生 Java 评测后端 + Web 评测工作台：YAML Suite/Case、Trial Runner（独立 session/epochs/超时/取消/续跑）、四类证据、确定性 Grader + 可选 LLM Judge、离线重评、pass@1/pass@k/pass^k/Wilson/bootstrap、切片、门禁与基线对比（`/api/eval/*`）；评测专用用户 `mofete` + `/api/eval/**` 权限隔离、fixture 自包含 seed/清理、每 trial workspace 沙箱 + Outcome 文件/只读 DB 终态断言（P1 部分；写库副作用/完整 DB 重置/容器隔离仍不支持）；B1 生产失败回灌：trial/trace/session 脱敏草稿（`EvalRedactor`）+ 人工确认保存自定义 Case 到 MySQL `eval_custom_case` + `SuiteRegistry` 动态合并（可运行/rescore/列表）；B2 定时/手动 synthetic Canary + Webhook 告警（json/slack、冷却、`eval_canary_event`、`/api/eval/canary/*`、运行态 Redis 共享）+ CI/发布门禁（`scripts/eval-gate.sh` / `scripts/eval-gate.ps1`、GitHub Actions workflow、`deploy --eval-gate`）；C 阶段 `/eval` 前端工作台仅 `mofete` 等允许名单用户可见（路由/导航守卫、回灌草稿弹窗、自定义 Case 编辑/删除、Canary 弹窗、指标 hover 解释）；P2-A RunManifest prompt/tool 版本指纹、单 run 模型/温度/Prompt 覆盖与 A/B Experiments API（多变体并行建 run + 指标对比）；P2-B LLM Judge 人工复核（`eval_judge_review`、`POST/GET/DELETE /api/eval/trials/{id}/judge-review`、Trial 抽屉复核控件）与校准统计（`GET /api/eval/calibration` 混淆矩阵/agreement/Cohen's kappa/coverage/切片 + 运行详情校准摘要卡；单人复核后写覆盖、无多评委/历史版本，小样本/退化 κ 返回 null） |
| **REST API** | 全功能 HTTP API，暴露所有子系统 |

## 技术栈

| 组件 | 版本 |
|------|------|
| Java | 21 |
| Spring Boot | 4.0.0 |
| Spring AI | 2.0.0 |
| Spring Security | 7.x（认证授权） |
| MyBatis-Plus | 3.5.x（`mybatis-plus-spring-boot4-starter`） |
| MySQL | 8.0（会话/消息/记忆/技能/成本/用户角色持久化） |
| Redis | 7.x（会话缓存、Task Stream、熔断标记） |
| PostgreSQL + pgvector | 17（向量存储：知识库 + 记忆） |
| Ollama | `bge-m3` 模型（本地 Embedding） |
| Micrometer + Prometheus | Actuator 指标 |
| 构建工具 | Maven |

## 项目结构

后端是**单个 Maven 模块**（根 `pom.xml`，不是多模块聚合工程）；Java 源码位于 `src/main/java/uct8086/ai/`，按包分层。前端是独立的 `web/` 目录（Vue 3 + Vite，独立 `package.json` 与镜像构建）。

```
java-harness/
├── pom.xml                          # 单 Maven 模块 POM（Spring Boot 4 / Spring AI 2.0 依赖与版本）
├── src/main/java/uct8086/ai/
│   ├── api/                         # REST API：HarnessController、EvalController/CanaryController、全局异常处理
│   ├── auth/                        # 认证授权：Spring Security + Cookie Token + RBAC
│   ├── common/                      # 公共枚举/模型/异常；common/approval（审批 DTO）、common/enums（含 SandboxMode/ToolErrorType/ToolInvocationStatus）
│   ├── config/                      # RedisConfig、PgVectorConfig、SecretFileEnvironmentPostProcessor（*_FILE）
│   ├── coordinator/                 # 多 Agent 编排：SubagentRegistry（InMemory/Redis）、RegistryMode、OrchestrationMode/AgentScope
│   ├── core/                        # Agent 引擎与工具管线：engine（AgentEngine/HarnessToolCallingAdvisor/AgentLoopGuard/ModelRetryPolicy）、
│   │                                #   tool（DefaultToolExecutionService/ToolRetryPolicy/Journal/Schema/AgentTool/SendMessageTool/TaskStopTool）、
│   │                                #   tools（Bash/Read/Write/Glob/Grep/AtomicFileWriter/WorkspacePathGuard）、approval（ToolApprovalService）、
│   │                                #   permission/hook/session/cost/prompt/command/lock（RedisLockService）
│   ├── eval/                        # Agent 评测：model/dsl/grader/runner/stats/service/canary/api/persistence（YAML 套件在 resources/eval/suites）
│   ├── memory/                      # 记忆：MySQL 真相源 + pgvector + 语义去重/自动总结/档案/维护
│   ├── metrics/                     # Micrometer 指标：ChatMetrics + HarnessObservabilityMetrics
│   ├── observability/               # 全流程 Trace（harness_trace_event + MDC）
│   ├── rag/ skills/ mcp/ tasks/ persistence/       # 知识库/RAG、技能、MCP 客户端、Redis Stream 任务、会话/消息持久化
│   └── sandbox/                     # Bash 命令沙箱：ProcessSandboxRunner（默认加固）/ DockerSandboxRunner（可选容器）
├── src/main/resources/              # application.yml、logback-spring.xml、eval/suites/*.yaml、META-INF/spring.factories
├── src/test/java/uct8086/ai/        # 单元测试（JUnit 5 + Mockito + SimpleMeterRegistry）
├── docker/                          # Dockerfile、mysql/init（init.sql + migration_*.sql）、migrate.sh、postgres/init
├── docs/                            # 配置/部署/可观测性/评测/记忆/RAG/前端等文档
├── scripts/                         # eval-gate.sh / eval-gate.ps1 门禁脚本、test-deploy-safety.sh 发布安全自动化测试等运维脚本
└── web/                             # 前端：Vue 3 + Vite Web UI（独立构建）
```

> 各包/类职责、P0/P1 新增组件与迁移脚本详见 [docs/project-structure.md](./docs/project-structure.md)；可观测性指标与 SQL 报表见 [docs/observability.md](./docs/observability.md)。


## 架构设计

### Agent Loop 流程

```
用户输入 Prompt
      │
      ▼
┌─────────────────────────────┐
│  buildSystemPrompt (AgentEngine)  │  组装上下文：基础系统提示 + 系统/用户技能
│                                  │  + profile summary 优先 + 相关记忆（总注入上限 top8）+ RAG 文档（默认 top4）
└──────┬───────────────────────┘
       │
       ▼
┌─────────────┐
│ SessionManager │  读取最近 10 条历史消息（Redis 消息缓存，限 100 条）
└──────┬──────┘
       │
       ▼
┌─────────────┐
│  ChatClient  │  调用 Spring AI ChatClient，携带历史消息 + ToolCallback
│  (Spring AI) │
└──────┬──────┘
       │
       ▼ (模型请求工具调用)
┌──────────────────────────────────────────┐
│        HarnessToolCallbackAdapter         │  适配 HarnessTool → Spring AI ToolCallback
│                    │                      │
│        ┌───────────▼──────────┐           │
│        │ ToolExecutionService  │           │
│        │    (执行管线)          │           │
│        │  1. Permission Check  │           │
│        │  2. PreToolUse Hook   │           │
│        │  3. Execute Tool      │           │
│        │  4. PostToolUse Hook  │           │
│        └──────────────────────┘           │
└──────────────────────────────────────────┘
       │
       ▼
┌─────────────┐
│ CostTracker  │  记录 Token 用量
└─────────────┘
       │
       ▼
   返回结果
```

### 工具执行管线

每次工具调用都会经过完整的管线：

1. **Permission Check** — 检查权限模式、路径规则、危险命令
2. **PreToolUse Hook** — 执行前置钩子，可阻止执行
3. **Execute Tool** — 执行工具逻辑
4. **PostToolUse Hook** — 执行后置钩子，可修改结果

### 权限模式

| 模式 | 行为 |
|------|------|
| `DEFAULT` | 危险命令拦截 + 路径规则；需要审批的非只读工具（`bash`/`write_file`/MCP/未知非只读回调等）在流式对话中发 `approval_required` 等待用户决定（拒绝/超时/取消均不执行），同步接口默认拒绝；只读工具免审批；模型伪造 `__read_only` 无效 |
| `AUTO` | 自动允许所有操作（沙箱环境） |
| `PLAN_MODE` | 全部拒绝（含只读工具，审查模式） |
| `READ_ONLY` | 仅允许服务端声明 `isReadOnly()==true` 的工具；`bash`/`write_file`/`memory_save`/`memory_forget` 等写/执行工具及 MCP/未知工具一律拒绝 |

> **注意**：`READ_ONLY` 由服务端按工具自身 `isReadOnly()` 元数据判定，不信任模型入参（`__read_only` 等参数一律忽略）；`bash` 即使命令是 `ls` 也因工具本身非只读被拒绝；MCP/外部回调无法确认只读，保守拒绝。`DEFAULT` 模式下，危险命令检测仅对 `bash`（SHELL 类）工具生效，文件工具内容不会被误判。

### 工具审批（DEFAULT 模式，已落地）

- **判定**：服务端工具元数据 `HarnessTool.requiresApproval()`（默认 `!isReadOnly()`）决定；`bash`、`write_file`、MCP/未知非只读回调需要审批，只读工具（`read_file`/`glob`/`grep`/检索/读取类）免审批；内部写工具未豁免（保守策略）。`AUTO` 不审批，`PLAN_MODE`/`READ_ONLY` 直接拒绝。
- **流式流程**：后端暂停工具执行，SSE 发送 `approval_required`（字段 `approvalId/toolName/category/arguments(脱敏截断)/timeoutSeconds/message/sessionId/requestedAt`），前端弹出审批面板（剩余倒计时 + 参数摘要 + 允许执行/拒绝）；用户点击调用 `POST /api/chat/approvals/{approvalId}`（body `{"decision":"approve"|"deny"}`，需登录，仅所属用户可处理；未知 404 / 已终结 409 / 跨用户 403 / 非法 400），后端立即唤醒等待并发送 `approval_resolved`。
- **失败语义**：拒绝 → `ToolResult.error("用户拒绝执行工具 ...")`；超时（`approval.timeout-seconds`，默认 60s）→ `ToolResult.error("审批超时...")`；取消/停止生成/SSE 断开 → `ToolResult.error("审批已取消...")`；绝不绕过权限执行。同步 `/api/chat`、`/api/chat-with-context` 无交互通道，默认拒绝需要审批的工具（仅显式 `approval.sync-auto-approve=true` 才自动批准）。审批等待不绕过 P0-1 的轮次/工具次数/token/费用预算；trace 记录 stage `approval`（request/decision，无敏感参数）。
- **前端**：`ChatView` 复用 `AppModal` 展示工具名、类别、倒计时、脱敏参数与两个按钮；提交 loading/防重复点击，成功/拒绝/超时/失效以 Toast 提示；SSE 结束、停止生成、切换会话、组件卸载时清理弹窗；不阻塞流式其他事件。

### Bash 命令沙箱与文件工具边界

- **Bash 沙箱**（`uct8086.ai.sandbox.*`）：默认 `process` 模式 = 工作目录锁定为真实路径（拒绝 root/home/系统目录）、清理环境变量仅传白名单+必要 PATH、保留 shell 参数化执行/硬超时/1MB 输出截断/退出码语义；可选 `docker` 模式 = `docker run --rm --network none --read-only --tmpfs /tmp --cap-drop ALL --security-opt no-new-privileges --pids-limit/--memory/--cpus` + 仅挂载工作目录到 `/workspace` + `sh -lc` 在 `/workspace` 执行；Docker 不可用默认 fail-closed（不执行），仅显式 `fallback-to-process=true` 才降级。**process 模式是进程加固而非容器隔离**；docker 模式需宿主机能访问 Docker daemon（见 [docs/deployment.md](./docs/deployment.md)）。
- **文件工具边界**：`read_file`/`write_file`/`glob`/`grep` 统一经 `WorkspacePathGuard` 校验工作目录（必须存在且为目录）、拒绝 `../` 越界/绝对路径越界/符号链接逃逸（含悬空与父目录链接），结果路径与 grep/glob 结果均限制在工作目录内；工作目录为空/不存在返回明确 `ToolResult.error`。
- 完整配置项、安全边界与部署注意事项见 [docs/configuration.md](./docs/configuration.md) 与 [docs/deployment.md](./docs/deployment.md)。

### 记忆系统（Memory）

项目提供「**MySQL 真相源 + pgvector 可选相似度索引 + 增量整理 + 用户档案聚合 + 语义去重/维护**」的跨会话长期记忆，详见 [docs/memory.md](./docs/memory.md) 与 [docs/configuration.md](./docs/configuration.md)。

- **写入/检索/审计**：`memory_save` / `memory_search` / `memory_forget` 工具与 `/api/memory*`；写入前 sanitize，exact hash 去重后执行语义去重/合并，所有变更写 `harness_memory_history` 并同步向量；`GET /api/memory/{id}/history` 与 `POST /api/memory/{id}/restore` 可审计/恢复。
- **自动整理（Consolidation，默认每小时）**：Redis 锁 + 水位线增量读取新消息，`MemoryContextSelector` 注入现有 active 记忆（profile summary 优先 → 相关 → 优先级补足），LLM 输出 `ADD/UPDATE/MERGE/SUPERSEDE/SKIP` 操作 + `profileSummary`；手动 `POST /api/memory/consolidate`（`saved` 为 affected count）。
- **语义去重（save 热路径）**：向量 `findSimilar`（默认阈值 0.86、topK 5、同主题）+ 确定性包含合并 + 快速模型 `MemoryMergeAdvisor`（`semantic-dedupe-model` / `MEMORY_MERGE_MODEL`，默认 `deepseek-flash`，超时 `semantic-dedupe-llm-timeout-ms` 默认 8000ms）；LLM 失败/超时/ADD 回落普通 insert。
- **维护/整理（默认 03:30 + 手动 API）**：补齐缺失向量 → exact content_hash 合并 → 跨类别语义合并（向量 + 词面 Dice 候选 + 包含/LLM）→ profile summary 合成；`POST /api/memory/reorganize` 支持 `dryRun`、`maxMerges`（别名 `limit`），返回分项统计、`merges` 合并对、`hasMore/remainingMergeable` 收敛提示，可多轮执行；前端暂未提供 reorganize 按钮/历史恢复 UI，需通过 API 调用。
- **注入**：`MemoryContextBuilder` 始终把 active profile summary 排最前（即使 query 无关），随后相关记忆、pinned 补充；总条数 ≤ `inject-top-k`（默认 8），硬预算 3500 字符，保留去重/未验证标注/秘密过滤。

### RAG 知识库

项目集成了「**MySQL 真相源 + 独立 pgvector 向量表 + 混合检索 + Agentic 工具**」的 RAG（检索增强生成）能力，在每次 Agent 调用前自动从知识库检索相关分块（带引用编号/安全声明/预算截断）注入系统 Prompt，同时提供 `knowledge_search` / `knowledge_read` 工具供 Agent 按需继续检索。详见 [docs/rag.md](./docs/rag.md)。

```
写入：POST /api/knowledge/ingest（旧 {content, metadata} 兼容，新增可选 title/collection/visibility）
  → KnowledgeIngestService：规范化/SHA-256 幂等/元数据白名单/TextChunker 父子分块
  → MySQL harness_knowledge_document + harness_knowledge_chunk（真相源）
  → 仅子块写入独立 pgvector 表 knowledge_chunk_vec（metadata 白名单）

检索：KnowledgeService.search(userId, query, options)
  → 权限/状态/collection 过滤 → 向量召回（recall-top-k + 阈值）+ MySQL FULLTEXT(ngram)→LIKE 稀疏召回
  → RRF 融合 → 可选 LLM 精排（RagReranker，CostTracker rag-rerank，失败降级）
  → topK 截断 → 父块扩展（Small-to-Big）→ KnowledgeHit

注入：AgentEngine.enrichWithRag(userId, systemPrompt, resolvedQuery)
  → RagContextBuilder：综合类 query 先查 active Wiki（wiki-first）→ 命中注入 ## Relevant Knowledge (Wiki)，
    未命中/非综合类回退经典：## Relevant Documents + [n] 引用 + 安全声明 + 工具提示 + 字符预算
  → RagContext（空/异常降级返回原 prompt）
  → RagEnrichment(prompt, citations)：同步 AgentLoopResult.citations 与流式 SSE done.citations 返回本轮引用

Wiki（阶段 B）：
  POST /api/knowledge/wiki/build → WikiBuildService：选源（chunkIds/documentIds/topic/collection，截断 40 chunks/16000 chars）
  → openAiChatModel 严格 JSON {title,topic,summary,content,sourceChunkIds}（校验来源 ⊆ 候选）→ MySQL harness_knowledge_wiki
  → 文档 ingest/delete/reindex 自动 markStaleByDocumentIds → status=stale（不自动注入，可 rebuild/定时刷新）
  API：GET /api/knowledge/wiki、GET/DELETE /api/knowledge/wiki/{id}、POST /api/knowledge/wiki/build、POST /api/knowledge/wiki/{id}/rebuild
  定时自动刷新默认开启（wiki-auto-refresh-enabled=true；cron 0 0 4 * * *，每次最多 5 页，Redis 锁 best-effort）

工具：knowledge_search(query, topK?, collection?) / knowledge_read(chunkId | documentId)
      wiki_search(query, topK?) / wiki_read(wikiId | title)
  （knowledge_ 由 rag.enabled && tools-enabled 门控；wiki_ 由 rag.enabled && wiki-enabled && wiki-tools-enabled 门控；userId 只从 session 解析）
```

**架构说明：**

| 组件 | 角色 | 说明 |
|------|------|------|
| **DeepSeek API** | Chat | 对话生成（OpenAI 兼容协议，DeepSeek 不支持 Embedding） |
| **Ollama `bge-m3`** | Embedding | 本地运行，将文本转为 1024 维向量，免费、数据不出内网 |
| **MySQL `harness_knowledge_*`** | 真相源 | 文档/分块/权限/状态/正文（`harness_knowledge_wiki` 为阶段 B 预留） |
| **PostgreSQL + pgvector** | 向量存储 | 知识库独立表 `knowledge_chunk_vec`（`uct8086.ai.rag.vector-table`）+ 余弦/HNSW；Memory 仍用 `vector_store` |
| **FULLTEXT(ngram) / LIKE** | 稀疏召回 | `harness_knowledge_chunk` FULLTEXT 索引，失败/为空回退 LIKE 关键词 |

**为什么不直接用 DeepSeek 做 Embedding？** DeepSeek 专注对话/推理模型，不提供 Embedding API。Ollama 本地补位，无需额外购买 API Key。

> **知识库与记忆向量隔离**：用户的长期记忆（`harness_memory` 表）仍写入/检索 `pgVectorStore`（`public.vector_store`，`metadata.type=memory`）；知识库使用独立的 `knowledgeVectorStore`（`knowledge_chunk_vec`），并在 MySQL 真相源上按 `(visibility='shared' OR owner_user_id=userId)` 做权限过滤，历史上 `/api/knowledge/search` 的 memory 泄露问题已修复。

**知识库 API / 工具：**

- `POST /api/knowledge/ingest`（旧契约兼容；返回 `success/documentId/chunks/title/deduplicated/status` 等）
- `GET /api/knowledge/search?q=&topK=&collection=&documentId=`（保留旧 `content/metadata`，追加 `documentId/chunkId/title/sectionPath/score/citationId`）
- `GET /api/knowledge/documents`、`GET /api/knowledge/documents/{id}`、`DELETE /api/knowledge/documents/{id}`、`POST /api/knowledge/documents/{id}/reindex`
- `POST /api/knowledge/migrate-legacy`（旧 `public.vector_store` 历史知识批量迁移：可选 `{"limit":100,"dryRun":false}`；返回 `ok/dryRun/scanned/migrated/duplicate/skippedEmpty/failed/deletedLegacy/errors`）
- 聊天引用返回：同步 `/api/chat`、`/api/chat-with-context` 的 `AgentLoopResult.citations` 与流式 `/api/chat/stream` 的 `done` 事件 `citations` 字段（`RagCitation` 列表，空时为 `[]`）
- 停止生成：`POST /api/chat/stream/stop`（body `{"sessionId":"..."}`，需登录，幂等返回 `{stopped,sessionId}`）真正取消该会话活跃的流式运行——dispose 上游 Reactor 订阅并停止后续 token/工具/done，保存已生成的部分 assistant 回复（仅一次）、记录 cancelled trace/估算成本并清理按 sessionId 索引的活跃 run registry；流式取消后会向 SSE 发送 `cancelled` 事件；同步 `/api/chat`、`/api/chat-with-context` 也注册可取消句柄（best-effort：标记取消 + 线程 interrupt + 检查点中止，阻塞中的 `chatModel.call()` 无法瞬时中断，返回后丢弃结果不保存）；详见 [docs/web-frontend.md](./docs/web-frontend.md)
- Wiki（阶段 B）：`GET /api/knowledge/wiki`、`GET/DELETE /api/knowledge/wiki/{id}`、`POST /api/knowledge/wiki/build`、`POST /api/knowledge/wiki/{id}/rebuild`（LLM 严选来源编译主题页；文档 ingest/delete/reindex 自动把引用它的 wiki 置 stale；定时自动刷新默认开启）
- Agent 工具：`knowledge_search`、`knowledge_read`（`uct8086.ai.rag.enabled && tools-enabled` 时注册）；`wiki_search`、`wiki_read`（`rag.enabled && wiki-enabled && wiki-tools-enabled` 时注册）
- 配置：`uct8086.ai.rag.*`（见 [docs/configuration.md](./docs/configuration.md) 与 [docs/rag.md](./docs/rag.md)）
- 可观测 / Trace：每次 HTTP/Agent 请求生成/透传 `X-Trace-Id`，全流程 stage 事件（`request.start/complete`、`query_rewrite`、`skill_route`、`memory_retrieve`、`rag_route`、`rag_retrieve` + `vector_recall/sparse_recall/fusion/rerank/context_build`、`llm_call`、`knowledge_*`、`knowledge_tool.*`、`wiki_search/wiki_read/wiki_build/wiki_stale`）best-effort 写入 MySQL `harness_trace_event`，日志带 `[traceId]`；工具回调（含流式 `boundedElastic` 线程）继承父请求 trace/user/session（工具内 `knowledge_tool.*`/`wiki_*`/`vector_recall`/`sparse_recall` 同 trace_id 且带 userId/sessionId）；`request.complete` 的 `turns` 为真实模型调用轮次、`toolCallCount` 为工具回调执行次数（同步/流式/异常路径一致）；`llm_call.attributes.model` 始终非空（取 `uct8086.ai.model` 或 `spring.ai.openai.chat.options.model` / `SPRING_AI_MODEL`，否则 fallback）；查询 API `GET /api/traces/{traceId}`、`GET /api/traces?sessionId=`；配置 `uct8086.ai.observability.*`，详见 [docs/rag.md](./docs/rag.md) 第 10 节
- 对话理解 / 查询改写：LLM 结构化理解为主、规则只做领域无关规范化与快路径（无 state/无历史/无依赖信号的独立问题走 `FAST_STANDALONE` 跳过 LLM）；`slots` 任意 key/value、无假期/公司等业务词表；LLM 超时（`conversation.timeout-ms`，默认 `6000`）/异常/非法 JSON/低置信一律 PASSTHROUGH（保留规范化原问题与上一轮状态、绝不规则澄清），并自动用上一轮 `subject` 补 `retrievalQuery` 供 Memory/RAG 使用；`query_rewrite` trace 增加 source/model/confidence/degraded/errorReason/slots/retrievalQuery；配置 `uct8086.ai.conversation.*`（旧 `rewrite-*` 已 deprecated），详见 [docs/conversation.md](./docs/conversation.md) 与 [docs/configuration.md](./docs/configuration.md)

### 内置工具

| 工具名 | 类别 | 只读 | 说明 |
|--------|------|------|------|
| `bash` | SHELL | 否 | 执行 Shell 命令，支持超时控制 |
| `read_file` | FILE_IO | 是 | 读取文件内容，支持路径解析和截断 |
| `write_file` | FILE_IO | 否 | 写入文件，支持追加模式 |
| `glob` | FILE_IO | 是 | 按 Glob 模式查找文件 |
| `grep` | SEARCH | 是 | 正则搜索文件内容 |

## 快速开始

### 环境要求

- JDK 21+
- Maven 3.8+
- MySQL 8.x（本地默认 `127.0.0.1:3306`；Docker 默认直连宿主机 MySQL，也可启用可选内置 MySQL）
- Redis 7.x（会话缓存）
- PostgreSQL 16+ + pgvector 扩展（向量存储）
- Ollama（本地 Embedding 模型）

### Docker 一键部署（推荐）

项目根目录提供完整的前后端容器化编排，默认**直连宿主机本地 MySQL**：`postgres`（pgvector）+ `redis` + `backend`（Java 21，经 `host.docker.internal:3306` 访问宿主机 MySQL）+ `frontend`（Vue/Nginx），共 4 个服务，一条命令构建并启动：

```powershell
# Windows PowerShell（.env 不存在时自动从 .env.example 复制并提示填写 SPRING_AI_OPENAI_API_KEY）
powershell -ExecutionPolicy Bypass -File .\deploy.ps1
```

```bash
# Linux / macOS / Git Bash
chmod +x deploy.sh && ./deploy.sh
```

等价手动命令：`cp .env.example .env`（填写 `SPRING_AI_OPENAI_API_KEY`，并按宿主机 MySQL 实际地址/凭据调整 `MYSQL_HOST`/`MYSQL_PORT`/`MYSQL_USER`/`MYSQL_PASSWORD`）→ `docker compose up -d --build`。

使用前请准备好宿主机 MySQL：创建 `uct8086_ai` 库并执行 `docker/mysql/init/init.sql`（旧库按需执行 `migration_add_*.sql`），并确保账号允许来自 Docker 容器（`'%'` 主机）的连接；详见下方「MySQL 数据库初始化」与 [docs/deployment.md](./docs/deployment.md)。

没有本地 MySQL 的机器可使用**可选内置 MySQL**（额外启动 `mysql` + `mysql-migrate` 容器，MySQL 映射 `127.0.0.1:3307`，后端改为连接容器内 `mysql:3306`）：

```powershell
.\deploy.ps1 -BundledMysql
# 或
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d --build
```

```bash
bash deploy.sh --bundled-mysql
# 或
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d --build
```

- 前端入口：<http://localhost:8081>（`FRONTEND_PORT` 可配置），默认账号 `admin / admin123`（首次登录后请修改）。
- 后端健康检查：<http://127.0.0.1:9081/actuator/health>（默认仅本机回环映射；前端经 Nginx 同源反代 `/api`，SSE `/api/chat/stream` 已透传）。
- 应用日志：后端同时输出控制台（Docker 日志）与文件，容器内 `/app/logs/uct8086-ai.log` 默认挂载到宿主机 `./logs/uct8086-ai.log`（`LOG_HOST_DIR` 可改宿主机目录；`LOG_DIR` 可覆盖应用日志目录，容器默认 `/app/logs`）；按 50MB/天滚动，保留 30 天、总上限 5GB。
- 常用命令：`docker compose ps` 查看状态、`docker compose logs -f backend` 或 `tail -f logs/uct8086-ai.log` 查看日志、`docker compose down` 停止、`docker compose down -v` 重置数据卷（默认模式仅删 PostgreSQL/Redis 卷，宿主机 MySQL 与 `logs/` 日志不受影响；bundled 模式额外删除 `mysql-data`）。bundled 模式下上述 `docker compose` 命令需带 `-f docker-compose.yml -f docker-compose.bundled-mysql.yml`。
- 已有数据库升级 `state_json` / 知识库表 / Trace 表 / 评测表 / 自定义用例表 / Canary 事件表 / A/B 实验列 / MCP 配置表 / 工具调用日志表 / 上下文摘要表 / 评测账号 seed：默认宿主机 MySQL 需手动执行迁移脚本（含 `migration_add_mcp_v1.sql`、`migration_add_eval_v2.sql`、`migration_add_eval_v3.sql`、`migration_add_eval_v4.sql`、`migration_add_eval_v5.sql`、`migration_add_eval_v6.sql`、`migration_add_tool_invocation_v1.sql`、`migration_add_context_summary_v1.sql`）；可选内置模式的 `mysql-migrate` 每次启动都会幂等检查缺列与缺表，执行 `migration_add_session_state.sql` / `migration_add_knowledge_v2.sql` / `migration_add_trace_v1.sql` / `migration_add_eval_v1.sql` / `migration_add_mcp_v1.sql` / `migration_add_eval_v2.sql` / `migration_add_eval_v3.sql` / `migration_add_eval_v4.sql` / `migration_add_eval_v5.sql` / `migration_add_eval_v6.sql` / `migration_add_tool_invocation_v1.sql` / `migration_add_context_summary_v1.sql`（新库由 `init.sql` 直接建出完整 schema）；评测账号 seed 为 `mofete` / `mofete123`（`ROLE_EVAL`），生产请修改密码并通过 `EVAL_PASSWORD`/CI secret 注入门禁脚本。
- 发布安全（P2-B，`deploy.sh` / `deploy.ps1`）：默认部署前用 `docker tag` 备份当前 backend/frontend 镜像为 `java-harness-backend:rollback-<UTC时间戳>` / `java-harness-frontend:rollback-<UTC时间戳>`，成功后打 `:<git短sha>` 版本 tag 并写入 `.deploy-state/state.json`（已 gitignore，不含 secret）；失败（compose up/健康检查/`--eval-gate`）默认自动回滚到快照镜像并再次健康检查；新增 `--require-approval` + `--approved-by`/`--approval-id`（或 env `DEPLOY_APPROVAL_ID`/`RELEASE_APPROVAL_ID`）、`--no-auto-rollback`、`--dry-run`、`--rollback`（PowerShell 同名参数 `-RequireApproval`/`-ApprovedBy`/`-ApprovalId`/`-NoAutoRollback`/`-DryRun`/`-Rollback`）。**仅镜像级回滚：不删数据卷、不回滚 DB 数据/迁移**；生产推荐 `--require-approval --eval-gate`；详见 [docs/deployment.md](./docs/deployment.md) 6.6。
- 完整说明（服务拓扑、端口、`.env` 配置、日志、重置数据、已有库迁移与排障）见 [docs/deployment.md](./docs/deployment.md)。

**评测工作台与评测专用账号（mofete）**

- **账号与权限**：默认评测专用账号 `mofete / mofete123`（`ROLE_EVAL`，由 `init.sql` / `migration_add_eval_v2.sql` 幂等 seed，**生产务必修改密码**）；只有 `EVAL_ALLOWED_USERS`（默认 `mofete`，不按 `ROLE_ADMIN` 放行）名单内的用户能看到「评测」菜单与 `/eval`，`admin`/`Cruise` 无评测菜单、直达 `/eval` 被重定向 `/`、调用 `/api/eval/**` 返回 403。
- **快速开始**：先按下方「MySQL 数据库初始化」执行 `init.sql`（旧库按需补 `migration_add_eval_v1/v2/v3/v4/v5/v6.sql` 与 `migration_add_mcp_v1.sql`）→ 配置 `.env` 的 `EVAL_ALLOWED_USERS/EVAL_USERNAME/EVAL_PASSWORD`（可选 `EVAL_JUDGE_MODEL`、`EVAL_KEEP_WORKSPACE`、`EVAL_CANARY_*`；compose 会注入 backend，`EVAL_BASE_URL` 在 shell 环境 export 或门禁传 `--eval-base-url`）→ 用 `mofete` 登录 `http://localhost:8081` 进入「评测」查看套件/运行/Trials/门禁/基线 → 使用「＋ 回灌用例」/「＋ 发起评测」/自定义 case 编辑/Canary 弹窗；Trial 抽屉可做人工复核，运行详情展示 Judge 校准摘要（`eval_judge_review` / `GET /api/eval/calibration`，见 docs/evaluation.md §18）；A/B 实验可通过 `POST /api/eval/experiments` 创建并查询（见 docs/evaluation.md §4.3）。完整步骤（迁移、跑 suite、epochs/pass@k、回灌、Canary、CI 门禁、人工复核/校准）见 [docs/evaluation.md](./docs/evaluation.md) §0。
- **入口与运维**：前端组件与已知限制见 [docs/web-frontend.md](./docs/web-frontend.md)「评测工作台」；部署/迁移/CI 门禁/Canary 运维见 [docs/deployment.md](./docs/deployment.md) 第 6、6.5 节；门禁脚本 `scripts/eval-gate.sh`（curl+python3）/`scripts/eval-gate.ps1`（PowerShell）、GitHub Actions `.github/workflows/eval-gate.yml`、`deploy.sh --eval-gate` / `deploy.ps1 -EvalGate`（默认关闭，失败阻断部署）；报告输出到 `eval-reports/`（已 gitignore）。
- **容器配置与脚本注意**：`docker-compose.yml` 已显式透传 `SPRING_AI_*`、`OLLAMA_BASE_URL`、`MYSQL_*`、`REDIS_*`、`PGVECTOR_*`、`CONVERSATION_LLM_MODEL` / `RAG_RERANK_MODEL` / `MEMORY_*_MODEL` / `CONTEXT_COMPRESSION_*`、`EVAL_ALLOWED_USERS` / `EVAL_USERNAME` / `EVAL_JUDGE_MODEL` / `EVAL_KEEP_WORKSPACE` / `EVAL_CANARY_*`，以及 P0/P1 新增的 `SANDBOX_*`、`APPROVAL_*`、`AGENT_*`、`MODEL_*`、`TOOL_RETRY_*`、`FILE_WRITE_MAX_BYTES`、`TOOL_INVOCATION_*`、`TOOL_JOURNAL_MAX_CHARS`、`ORCHESTRATION_*` 与可选 `*_FILE` 路径变量（默认空值 = 不启用）到 backend，修改 `.env` 后重新 `deploy` 或 `docker compose up -d` 即可生效；`EVAL_PASSWORD` 供门禁脚本登录（deploy 读取 `.env`，直接运行 `scripts/eval-gate.*` 时需在进程环境提供）、`EVAL_BASE_URL` 从 shell 环境或 `--eval-base-url`/`-EvalBaseUrl` 读取（不解析 `.env`）；`EVAL_WORKSPACE_ROOT` / `EVAL_SUITE_DIR` / `EVAL_USER_ID` 在 `application.yml` 为注释占位符，需取消注释或 `JAVA_OPTS -D`；其他额外覆盖仍可用 `docker-compose.override.yml`（见 [docs/deployment.md](./docs/deployment.md) 第 4、6.5 节与 `.env.example` 注释）。

### 本地开发依赖（不用 Docker 时）

本机运行 `mvn spring-boot:run` 时，`application.yml` 默认连接 `127.0.0.1:3306`（MySQL）、`127.0.0.1:6379`（Redis）、`localhost:5432`（pgvector），也可用环境变量覆盖：`MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USER`、`MYSQL_PASSWORD`、`REDIS_HOST`、`REDIS_PORT`、`PGVECTOR_HOST`、`PGVECTOR_PORT`、`PGVECTOR_DB`、`PGVECTOR_USER`、`PGVECTOR_PASSWORD`。

本机启动时应用日志默认写入项目根目录 `logs/uct8086-ai.log`（与容器内相同的滚动/保留策略，可用 `LOG_DIR` 环境变量改目录），同时保留控制台输出；配置见 [docs/configuration.md](./docs/configuration.md)。

本地可直接使用 Compose 只启动依赖服务：使用本机 MySQL 时执行 `docker compose up -d postgres redis`（映射端口 `5433` / `6380`）；使用内置 MySQL 时执行 `docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d mysql postgres redis`（`mysql-migrate` 随后执行一次，映射端口 `3307` / `5433` / `6380`）。本机启动后端时请相应设置 `MYSQL_PORT`（`3306` 或 `3307`）、`PGVECTOR_PORT=5433`、`REDIS_PORT=6380`，或改 `.env` 端口映射。

**MySQL 数据库初始化（本机/外部实例手动执行一次）：**

```bash
# 1. 创建数据库（如尚未创建）
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS uct8086_ai DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"

# 2. 执行建表脚本（幂等，可重复执行；已包含 state_json 列）
mysql -u root -p uct8086_ai < docker/mysql/init/init.sql

# 3. 创建/授权允许容器访问的应用账号（示例；使用 root 可跳过）
mysql -u root -p -e "CREATE USER IF NOT EXISTS 'harness'@'%' IDENTIFIED BY 'harness.2026'; GRANT ALL PRIVILEGES ON uct8086_ai.* TO 'harness'@'%'; FLUSH PRIVILEGES;"
```

> 已有旧库升级：按顺序按需执行 `docker/mysql/init/migration_add_user_id.sql`、`migration_add_internal.sql`、`migration_add_session_state.sql`、`migration_add_memory_v2.sql`、`migration_add_skills_v2.sql`、`migration_add_knowledge_v2.sql`、`migration_add_trace_v1.sql`、`migration_add_eval_v1.sql`、`migration_add_mcp_v1.sql`、`migration_add_eval_v2.sql`、`migration_add_eval_v3.sql`、`migration_add_eval_v4.sql`、`migration_add_eval_v5.sql`、`migration_add_eval_v6.sql`、`migration_add_tool_invocation_v1.sql`、`migration_add_context_summary_v1.sql`（详见 [docs/deployment.md](./docs/deployment.md) 第 6 节与 [docs/rag.md](./docs/rag.md) 第 6 节；项目当前使用手工 SQL 迁移而**未引入 Flyway**，原因/规范/脚本顺序见 deployment.md 第 6.1 节）。
> PostgreSQL 的 `vector`、`hstore`、`uuid-ossp` 扩展由 `docker/postgres/init/01-extensions.sql` 自动安装；`vector_store`（Memory）与 `knowledge_chunk_vec`（知识库）表由 `PgVectorStore` 启动时自动创建（1024 维）。
> 旧 `vector_store` 中无 `type=knowledge` 的历史知识向量可调用 `POST /api/knowledge/migrate-legacy` 迁移（支持 `dryRun` 与 `limit` 分批）。

脚本会创建以下表，并初始化默认角色（`ROLE_USER`/`ROLE_ADMIN`）与默认管理员账号 **`admin / admin123`**（首次部署后请尽快修改密码）：

- `auth_user`、`auth_role`、`auth_user_role` — 用户、角色及关联
- `harness_session`、`harness_message` — 会话与消息
- `harness_session_summary` — 会话上下文压缩摘要（版本/checkpoint/结构化 JSON/pinned facts/模型/prompt 版本；原始消息仍是事实源）
- `harness_memory` — 用户长期记忆（MySQL 真相源）
- `harness_knowledge_document` / `harness_knowledge_chunk` — 知识库文档与分块（RAG 真相源）；`harness_knowledge_wiki` — LLM Wiki 预编译主题页（派生层，含 source_refs_json/version/stale 状态）
- `harness_trace_event` — 全流程 Trace 事件（append-only，评测/排查）
- `eval_run` / `eval_trial` — Agent 评测运行清单/聚合指标/门禁/基线（含 P2-A `experiment_id/experiment_name/variant_name`）与 trial 不可变证据/评分（V1）
- `eval_custom_case` — 评测自定义/回灌用例（B1：完整 EvalCase JSON 快照 + 来源 trial/trace/session + 创建者）
- `eval_canary_event` — 评测定时 Canary 事件与告警记录（B2：run/suite/触发方式/告警原因 JSON/webhook 状态/错误/pass@1/gatePassed/时间）
- `eval_judge_review` — LLM Judge 人工复核记录（P2-B：trial 唯一、reviewer、human_pass/human_score/note、judge 判定快照、时间）
- `harness_mcp_server` — MCP 服务器配置（按用户隔离；旧 `.uct8086/mcp-servers/{userId}.json` 启动时自动只读导入）
- `harness_tool_invocation` — 工具调用日志 / 副作用幂等 journal（P0 batch 2B：request/run/session/tool/status/error_type/idempotency_key/attempts/耗时；P1 定时与启动清理僵死 RUNNING）
- `cost_usage` — 成本使用明细（配额熔断依据）
- `harness_skill` — 用户自定义技能

**Ollama**（本地 Embedding，需单独安装，容器部署默认通过 `host.docker.internal:11434` 访问宿主机 Ollama）：
```bash
# 下载安装：https://ollama.com/download/windows
# 拉取中文 Embedding 模型（约 1.2GB）
ollama pull bge-m3
```
默认运行在 `localhost:11434`，无需额外配置。

### 构建项目

```bash
# 设置 JAVA_HOME 指向 JDK 21
export JAVA_HOME=/path/to/jdk-21

# 编译所有模块
mvn clean compile

# 打包
mvn clean package -DskipTests
```

### 配置

API Key、数据库密码等 secret 默认通过环境变量注入，不硬编码在配置文件中（不会被提交到版本库）。也支持通用的 `*_FILE` 文件注入（K8s/Docker secrets），例如 `SPRING_DATASOURCE_PASSWORD_FILE`、`SPRING_DATA_REDIS_PASSWORD_FILE`、`SPRING_AI_OPENAI_API_KEY_FILE`/`OPENAI_API_KEY_FILE`、`MYSQL_PASSWORD_FILE`：启动时读取文件内容映射为对应配置；优先级为**显式环境变量 > `*_FILE` 文件值 > `application.yml` 默认值**，文件内容不会写入日志。用法与 Docker/K8s 示例见 [docs/configuration.md](./docs/configuration.md) 与 [docs/deployment.md](./docs/deployment.md)。

**方式一：直接设环境变量**（推荐，避免每次输入）

```powershell
# PowerShell
$env:SPRING_AI_OPENAI_API_KEY="sk-your-deepseek-key"
```

```bash
# Linux / macOS / Git Bash
export SPRING_AI_OPENAI_API_KEY=sk-your-deepseek-key
```

**方式二：IntelliJ 启动配置中设置**

Run/Debug Configuration → Environment variables → 添加：
```
SPRING_AI_OPENAI_API_KEY=sk-your-deepseek-key
```

**application.yml 中的引用（无需修改）：**

```yaml
spring:
  ai:
    # Chat: DeepSeek (OpenAI 兼容协议)
    openai:
      api-key: ${SPRING_AI_OPENAI_API_KEY:}
      base-url: https://api.deepseek.com
      chat:
        options:
          model: deepseek-v4-pro
          temperature: 0.7
      embedding:
        enabled: false              # DeepSeek 不支持 Embedding API

    # Embedding: 本地 Ollama
    ollama:
      embedding:
        enabled: true
        options:
          model: bge-m3             # 1024 维中文 Embedding 模型
      chat:
        enabled: false              # Chat 只用 DeepSeek

  # 排除 PgVectorStore 自动配置（手动创建，用独立 PostgreSQL 数据源）
  autoconfigure:
    exclude:
      - org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreAutoConfiguration

# pgvector 数据源（独立于 MySQL 主数据源）
pgvector:
  datasource:
    url: jdbc:postgresql://${PGVECTOR_HOST:localhost}:5432/${PGVECTOR_DB:postgres}
    username: ${PGVECTOR_USER:postgres}
    password: ${PGVECTOR_PASSWORD:321432}

uct8086:
  ai:
    permission-mode: DEFAULT
    max-turns: 50
    max-tool-calls: 100
    request-max-tokens: 200000
    request-max-cost: 5.0
    working-directory: ${user.dir}
    sandbox:
      mode: process            # process（默认加固） | docker（可选容器隔离，需 Docker daemon）
      docker-image: eclipse-temurin:21-jre
      network-enabled: false
      read-only-rootfs: true
      fallback-to-process: false
    approval:
      timeout-seconds: 60
      sync-auto-approve: false
      max-pending: 100
    # 其他 P0/P1 配置（max-turns/max-tool-calls/请求预算、retry-*、tool-retry-*、file-write-max-bytes、
    # tool-invocation.* 僵死清理、sandbox.* 完整限制、orchestration.* 编排后端/深度/TTL 等）
    # 见 docs/configuration.md；docker-compose.yml/.env.example 已透传对应环境变量。
```

### 运行

```powershell
# PowerShell — 设置 Key 并启动
$env:SPRING_AI_OPENAI_API_KEY="sk-your-deepseek-key"
mvn spring-boot:run

# 或一行搞定
$env:SPRING_AI_OPENAI_API_KEY="sk-your-deepseek-key"; mvn spring-boot:run
```

```bash
# Linux / macOS / Git Bash
SPRING_AI_OPENAI_API_KEY=sk-your-deepseek-key mvn spring-boot:run
```

应用启动后，REST API 在 `http://localhost:9081` 可用。

> **Web 前端**：`web/` 目录的 Vue 3 前端项目（页面、启动、构建）详见 [docs/web-frontend.md](./docs/web-frontend.md)。


## 扩展开发

### 自定义工具

实现 `HarnessTool` 接口或继承 `AbstractTool`，并注册为 Spring Bean：

```java
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.tool.AbstractTool;
import java.util.Map;

@Component
public class MyCustomTool extends AbstractTool {

    public MyCustomTool() {
        super("my_tool",
              "描述这个工具的用途，让模型知道何时使用",
              ToolCategory.META,    // FILE_IO | SHELL | SEARCH | WEB | MCP | TASK | AGENT | META
              false);               // 是否只读
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments,
                                   ToolExecutionContext context) throws Exception {
        String input = requireString(arguments, "input");
        // 工具逻辑...
        return ToolResult.success("result");
    }
}
```

工具会自动被 `HarnessCoreAutoConfiguration` 注册到 `ToolRegistry`。

### 自定义 Hook

实现 `ToolHook` 接口：

```java
import uct8086.ai.common.enums.HookPhase;
import uct8086.ai.common.model.HookContext;
import uct8086.ai.common.model.HookDefinition;
import uct8086.ai.common.model.HookResult;
import uct8086.ai.core.hook.ToolHook;

@Component
public class LoggingHook implements ToolHook {

    @Override
    public HookDefinition getDefinition() {
        return new HookDefinition(
            "log-all",              // hook 名称
            HookPhase.PRE_TOOL_USE,  // PRE_TOOL_USE | POST_TOOL_USE
            "*",                     // 匹配的工具名（支持通配符）
            100                      // 优先级（数值越小越先执行）
        );
    }

    @Override
    public HookResult onEvent(HookContext context) {
        // 记录日志、阻止执行或修改结果
        return HookResult.continueExecution();
        // 或: return HookResult.block("不允许执行此操作");
    }
}
```

### 自定义 Slash 命令

实现 `HarnessCommand` 接口：

```java
@Component
public class HelpCommand implements HarnessCommand {

    @Override
    public String getName() { return "help"; }

    @Override
    public String getDescription() { return "显示可用命令"; }

    @Override
    public String execute(List<String> args, Map<String, Object> context) {
        return "Available commands: /help, /plan, /commit, ...";
    }
}
```

### 自定义技能

创建 Markdown 文件（如 `.uct8086/skills/git-guide.md`）：

```markdown
---
name: git-guide
description: Git 操作指南和最佳实践
---
# Git 操作指南

## 常用命令
- `git status` — 查看状态
- `git log --oneline` — 简洁日志
...
```

技能会自动加载并注入到系统 Prompt 中。

> **项目结构详情**：各模块类职责说明详见 [docs/project-structure.md](./docs/project-structure.md)。
>
> **配置参考**：全部配置项说明详见 [docs/configuration.md](./docs/configuration.md)。
>
> **可观测性与生产指标**：指标清单、埋点位置、Prometheus 抓取与 PromQL、MySQL SQL 报表、Trace 排障入口详见 [docs/observability.md](./docs/observability.md)。
>
> **上下文压缩（长对话滚动摘要）**：token 预算触发、最老段归档/保留最近 K 条、关键事实抽取与校验、PII 脱敏、版本/checkpoint/锁/降级、`Conversation Summary` 注入、摘要 API 与长对话评测详见 [docs/context-compression.md](./docs/context-compression.md)。
>
> **Skills 体系**：渐进加载、触发场景描述、Skill Tree、负样本与召回+重排详见 [docs/skills.md](./docs/skills.md)。
>
> **Agent 评测体系**：YAML Suite/Case DSL、Trial Runner、四类证据、Grader、多态 Verdict、pass@1/pass@k/pass^k、
> Wilson/bootstrap、切片、门禁、基线、离线重评、B1 生产失败脱敏回灌（`EvalRedactor` + 草稿 + 自定义 Case/动态 Suite 合并）、
> B2 定时/手动 Canary + Webhook 告警 + CI/发布门禁（`scripts/eval-gate.sh|ps1`、GitHub Actions、deploy 可选集成）；P2-A RunManifest prompt/tool 版本指纹、单 run 覆盖与 A/B Experiments
> 与 REST API 详见 [docs/evaluation.md](./docs/evaluation.md)（升级总览与快速开始见 §0，前端工作台见 [docs/web-frontend.md](./docs/web-frontend.md)）。

## License

本项目基于 [Apache License 2.0](./LICENSE) 开源协议。
