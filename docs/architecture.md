# UCT8086-AI（java-harness）架构总览

> 本文是项目的**统一架构入口**：一页看清当前框架体系、请求链路、运行时边界、存储、评测与发布治理，并提供到各专题文档的**知识地图**。
> 基于当前代码（P0/P1/P2 升级后，Git 提交 `96e4a1d`）整理；如与代码细节不一致，以代码与专题文档为准。
>
> **快速导航**：[README 快速开始](../README.md) · [包结构规范 AGENTS.md](../AGENTS.md) · [配置手册](./configuration.md) · [部署与回滚](./deployment.md) · [可观测性运维](./observability.md) · [评测体系](./evaluation.md) · [上下文压缩](./context-compression.md) · [项目结构](./project-structure.md) · [面试/演进总结](./总结.md) · [架构图 HTML](../architecture.html)

---

## 1. 项目定位与设计原则

**UCT8086-AI（Open Agent Harness）** 是基于 Java 21 + Spring Boot 4.0 + Spring AI 2.0 的 **AI Agent 运行时与工程化平台**，对标 HKUDS/OpenHarness。它不是“套壳 Chat 接口”，而是把模型能力包在自研运行时与治理边界中：

- **模型负责决策与表达**：自然语言回答、工具选择与参数生成、对话理解/改写、Rerank/记忆合并判断、Judge 评分、子任务拆分。
- **Harness 负责边界、状态、成本、可信与回溯**：认证/授权、会话归属、权限/沙箱/审批、Loop 硬限额与预算、成本熔断、模型解析、Prompt 预算、工具 Schema/校验、幂等/审计、Trace/指标、评测/门禁/回滚。
- **存储定位（单一 PostgreSQL 数据源）**：PostgreSQL 同时是**业务事实真相源与审计账本**（用户/会话/消息/记忆/知识库/评测/Trace/成本等全部业务表）和 **pgvector 派生向量索引**（`public.harness_vector_index` 只存 embedding+过滤字段，不存原文，可丢弃/重建，权限/状态以业务表为准）；Redis 做会话缓存/分布式协调/熔断；运行时不再依赖 MySQL（旧 MySQL 仅作为只读迁移源/备份保留）。
- **确定性优先、失败可降级**：关键规则用确定性代码实现；辅助 LLM 调用（理解、Rerank、记忆合并、Judge）都显式模型、独立超时、严格解析与 fail-open/保守降级，避免单点故障扩大。
- **可复现与可发布**：评测记录版本指纹/Manifest、支持基线对比/门禁/Canary/CI；发布支持镜像快照、审批门与失败回滚。

当前仍属“单实例优先 + 部分 Redis 分布式协调”，生产级完全 HA/多租户/Flyway 等边界见 [§12 当前边界](#12-当前边界与未做项)。

> **代码组织约定（强制，所有 bot/开发者遵守）**：功能包（`auth`/`memory`/`mcp`/`skills`/`rag`/`eval`/`coordinator` 等）内部必须按职责/层分子包（`controller`/`service`/`model`/`persistence`/`tool`/`config`/`context`/`merge`/`retrieval`/`rerank` 等，参考样板 `uct8086.ai.auth`），禁止把多个不相关职责的类平铺在功能包根目录；`api` 仅保留共享入口（`HarnessController`/`GlobalExceptionHandler`），`core`/`common`/`config` 等为共享运行时/横切层。修改前必读 [AGENTS.md](../AGENTS.md)，目录映射、职责表与 checklist 见 [project-structure.md](./project-structure.md)。

---

## 2. 技术栈与运行拓扑

| 层 | 技术 |
|---|---|
| 后端 | Java 21、Spring Boot 4.0.0、Spring AI 2.0.0、Spring Security 7.x、MyBatis-Plus 3.5.17、Lombok、Jackson |
| 持久化 | **单一 PostgreSQL 16 + pgvector + pg_trgm**（业务真相源/审计/评测/Trace/成本 + 派生向量索引 `harness_vector_index`，`source_type=knowledge_chunk|memory`，只存 embedding + 索引字段，不存原文）、Redis 7（缓存/锁/熔断/分布式 Registry） |
| 模型/嵌入 | DeepSeek（OpenAI 兼容，主模型/辅助模型分离）、Ollama `bge-m3`（1024 维本地 Embedding） |
| 可观测 | Spring Boot Actuator、Micrometer + Prometheus、`harness_trace_event` 全链路 Trace |
| 前端 | Vue 3.4 + Vue Router 4 + Vite 5 + axios + marked/DOMPurify，生产 Nginx |
| 运维 | Docker Compose（backend/frontend/redis/postgres + 可选 MCP，共 4 服务）、`deploy.sh`/`deploy.ps1`、PostgreSQL 幂等迁移/MySQL→PG 数据迁移脚本、GitHub Actions eval-gate |

**部署服务拓扑（默认 compose）**

```text
browser ──▶ frontend(nginx:8081) ──▶ backend(9081)
                                      ├─▶ PostgreSQL 16 + pgvector + pg_trgm
                                      │     ├─ business truth tables (sessions/users/memory/knowledge/eval/trace/...)
                                      │     └─ public.harness_vector_index (derived embeddings + filter fields only)
                                      ├─▶ Redis 7      (cache / locks / breaker / registry / canary runtime)
                                      ├─▶ Ollama bge-m3       (embedding)
                                      └─▶ DeepSeek API         (chat/judge/rerank/understanding)
```

详细端口、数据卷、环境变量、迁移与排障见 [deployment.md](./deployment.md) 与 [configuration.md](./configuration.md)。

---

## 3. 整体分层架构

```text
┌───────────────────────────────────────────────────────────────────────┐
│ 前端控制台（Vue 3 + Nginx）                                            │
│ Login / Chat(SSE + 审批弹窗) / Tools / Skills / Memory / Knowledge     │
│ Evaluation(套件/运行/Trial/实验/复核/校准/Canary) / MCP / Settings     │
└──────────────────────────────┬────────────────────────────────────────┘
                               │ REST + SSE（Cookie Token）
┌──────────────────────────────▼────────────────────────────────────────┐
│ 接入与安全层                                                          │
│ Spring Security + AuthTokenFilter(Redis opaque token) + TraceFilter   │
│ GlobalExceptionHandler / EvalAccessInterceptor(/api/eval/** allowlist)│
│ HarnessController(chat/stream/stop/approval) + 各领域 Controller       │
└──────────────────────────────┬────────────────────────────────────────┘
                               │
┌──────────────────────────────▼────────────────────────────────────────┐
│ 对话理解与 Prompt 组装层                                              │
│ ConversationUnderstanding：Normalizer/FastPath/LLM Understand/        │
│ Validator/StateMerger + ConversationState(state_json)                 │
│ ContextCompression：Token 预算触发 + 滚动摘要 + 关键事实校验/降级      │
│ PromptAssembler：基础 Prompt + Skills + Memory + RAG + 摘要 + 最近K条  │
└──────────────────────────────┬────────────────────────────────────────┘
                               │
┌──────────────────────────────▼────────────────────────────────────────┐
│ Agent Runtime 核心（自研）                                             │
│ AgentEngine(sync/stream) + HarnessToolCallingAdvisor(工具循环)         │
│ AgentLoopGuard：max-turns / max-tool-calls / 请求 token+cost 预算      │
│ ModelRetryPolicy / AgentRunOptions / ActiveRun(取消状态机)             │
│ SSE：session/token/tool/approval_required/approval_resolved/limit/... │
└───────────────┬──────────────────────────────────┬────────────────────┘
                │ 调模型                            │ 调工具
┌───────────────▼───────────────┐  ┌───────────────▼────────────────────┐
│ 模型访问层                     │  │ 工具运行时（ToolRegistry + 管线）   │
│ DeepSeek OpenAI 兼容           │  │ Schema校验→权限→审批→沙箱/路径守卫  │
│ ModelOptionResolver 显式模型   │  │ →Retry→幂等Journal→执行→PostHook    │
│ 重试/超时/降级/fail-open       │  │ →指标/Trace；内置/记忆/技能/知识/   │
│ 主模型+辅助 fast model 分离    │  │ MCP/多Agent 编排工具               │
└───────────────────────────────┘  └────────────────┬───────────────────┘
                                                    │
┌───────────────────────────────────────────────────▼───────────────────┐
│ 能力与知识层                                                           │
│ 长期记忆：档案 summary + 原子事实 + 语义去重/维护/历史恢复             │
│ 知识库 RAG：PostgreSQL真相源+pgvector&pg_trgm混合检索+RRF+Rerank+引用+Wiki│
│ Skills：分类/路由/LLM重排/预算注入；MCP：DB配置/连接池/超时/脱敏        │
│ 多Agent：agent/send_message/task_stop + 深度限制 + Redis 共享状态      │
└───────────────────────────────────────────────────┬───────────────────┘
                                                    │
┌───────────────────────────────────────────────────▼───────────────────┐
│ 存储与基础设施                                                         │
│ PostgreSQL 业务表：用户/会话/消息/记忆/历史/知识/技能/MCP/成本/Trace/评测/复核/工具日志│
│ PostgreSQL 派生向量：harness_vector_index（knowledge_chunk/memory，不存原文）│
│ Redis：会话缓存/成本熔断/记忆锁/水位/SubagentRegistry/Canary锁与运行态  │
│ Ollama Embedding：bge-m3（1024 维）；PostgreSQL+pg_trgm 关键词稀疏召回   │
└───────────────────────────────────────────────────────────────────────┘

并行治理体系（评测与发布）：
Suite/Case YAML + 自定义用例 → TrialRunner(独立 workspace/fixture/Outcome)
→ 7 Grader(Output/Tool/Trace/Budget/Safety/Outcome/LLM Judge) → Stats
→ Gate → Baseline/Regression → RunManifest(指纹/覆盖) → A/B Experiments
→ Judge 人工复核/校准 → Canary(分布式锁/超时取消) → CI eval-gate
→ deploy 审批/版本镜像快照/自动回滚/--rollback
```

可视化架构图见 [architecture.html](../architecture.html) 与 [docs/diagrams/oah_system_architecture.html](./diagrams/oah_system_architecture.html)。

---

## 4. 请求主链路（一次 Chat 的完整生命周期）

```text
POST /api/chat/stream (SSE) 或 /api/chat / /api/chat-with-context
  1. AuthTokenFilter：Cookie opaque token → Redis 校验用户/角色；TraceFilter 生成/透传 X-Trace-Id
  2. 会话归属校验（userId），读取历史与 state_json；解析当前用户消息
  3. ConversationUnderstandingService：
     rawQuery → resolvedQuery / retrievalQuery（查询改写、实体/话题继承）
     - 严格 JSON + 校验 + 6000ms 超时 + fail-open PASSTHROUGH
     - 纯指代且无上下文时可短路 pendingClarify（不调模型/工具）
  4. 上下文压缩 + PromptAssembler 组装系统 Prompt：
      估算 system prompt/摘要/未归档历史/当前 query token；超阈值且超出最近 K 条时
      压缩最老一段并写 harness_session_summary（版本+checkpoint，失败回退旧摘要/无摘要）
      基础系统提示 + 工具清单 + Skills 路由 + Memory 注入 + RAG 注入 + Conversation Summary
      有摘要时历史为 id > up_to 的最近原始消息；无摘要/关闭/失败保持最近10条
      各区块独立预算截断，注入安全声明/引用编号/未验证标记
  5. AgentLoopGuard + AgentEngine 进入工具/模型循环：
     - 模型调用（ModelOptionResolver 显式模型、温度、流式 include_usage）
     - 响应无 tool_call → 完成；有 tool_call → 进入工具执行管线
     - 每轮累计 usage/token/cost；触达 max-turns / max-tool-calls / 请求 token 或费用预算 → limit 终止
  6. 工具执行管线：
     Schema校验 → 权限判定 → (DEFAULT 写/执行工具) 交互审批 → PreHook
     → 路径/沙箱守卫 → 只读可重试错误退避重试 → 幂等 journal → 执行
     → PostHook → 指标/Trace；结果以 ToolResponseMessage 回传模型
  7. 输出与持久化：
     SSE 推送 session/token/tool/approval_required/approval_resolved/limit/done/error
     最终 user/assistant 消息落 PostgreSQL + Redis 缓存；Trace/成本/指标记录；
     流式停止/取消走 ActiveRun CAS 只终结一次并保存已生成 partial
```

### 4.1 Agent Loop 关键语义
- **工具循环**：`HarnessToolCallingAdvisor`（基于 Spring AI ToolCallingAdvisor 思路自研）执行“模型返回 tool_calls → 执行工具 → 工具结果追加会话历史 → 再次调用模型”，直到无 tool call；同一次运行内工具结果保留（`conversationHistoryEnabled`），跨请求仅持久化 user/assistant 文本，工具记录进 `harness_tool_invocation` 与 trace/eval evidence。
- **硬限额（P0-1）**：
  - `max-turns`（默认 50）：单请求最大模型调用轮次；第 N 轮若仍请求工具，工具不执行并确定性停止；同步返回 `success=false` 且保留 partial 与已累计 token；流式先发 `limit` 事件再发带 `limitReached/limitType/limit/error` 的 `done` 并正常完成；
  - `max-tool-calls`（默认 100）：单请求实际执行工具调用总数硬上限（被拒/未执行的调用不计）；
  - `request-max-tokens`（默认 200000）、`request-max-cost`（默认 5.0 CNY）：按请求累计每轮 usage（流式缺失 usage 用估算兜底），超限走同一 limit 语义；CostTracker 每请求只记账一次；
  - 未消费的 `parallel-tool-execution` 已移除（工具当前串行执行）；会话上下文压缩已实现（`uct8086.ai.context-compression.*`，见 §6 与 [context-compression.md](./context-compression.md)）。
- **模型重试**：`retry-enabled/max-retries/retry-delay-ms` 对模型 API 的 408/429/5xx/超时/连接错误做指数退避（封顶 60s）；同步按轮重试，流式仅在尚未输出任何 chunk 前重试，取消不重试。
- **取消/停止**：`/api/chat/stream/stop`（幂等，校验会话归属）与前端 AbortController 触发 `ActiveRun` 取消：dispose 上游 Reactor 订阅、流式保存已生成 partial 一次、记录 cancelled trace 与估算成本；同步路径 best-effort interrupt + 检查点丢弃迟到结果。
- **模型解析**：`ModelOptionResolver` 统一 `requested → uct8086.ai.model → ChatModel 默认 → spring.ai.openai.chat.options.model/SPRING_AI_MODEL`，显式构造 `OpenAiChatOptions`，避免 Spring AI 库默认 `gpt-5-mini` 导致 provider 400。

---

## 5. 工具子系统与安全边界

### 5.1 工具清单
- **内置执行/文件工具**：`bash`、`read_file`、`write_file`、`glob`、`grep`。
- **记忆工具**：`memory_save`、`memory_search`、`memory_forget`。
- **技能工具**：`skill_search`、`skill_load`。
- **知识/Wiki 工具**：`knowledge_search`、`knowledge_read`、`wiki_search`、`wiki_read`。
- **多 Agent 编排工具**：`agent`、`send_message`、`task_stop`。
- **MCP 工具**：用户配置的外部 MCP 服务器（Streamable HTTP）动态提供。
- 工具注册由 `ToolRegistry` + `HarnessCoreAutoConfiguration.registerTools()` 启动期按配置门控（memory/skill/knowledge/wiki/编排/本地模式）。

### 5.2 工具执行管线（P0 后）

```text
ToolRegistry / 用户 MCP callbacks
        │
        ▼
[1] Schema 校验        内置 bash/read_file/write_file/glob/grep + memory/skill/knowledge/wiki
                       ToolSchemas/ToolSchemaValidator 严格 required/type/enum/范围/unknown；
                       MCP 与未声明工具保持宽松；失败返回 VALIDATION（不执行工具）
        │
        ▼
[2] 权限判定           PermissionMode = AUTO / DEFAULT / PLAN_MODE / READ_ONLY
                       - READ_ONLY：服务端按 HarnessTool.isReadOnly() 判定（忽略 __read_only）
                       - PLAN_MODE：全拒
                       - DEFAULT：路径规则/危险命令/命令 allowlist/Hook；写操作需审批
                       - AUTO：放行
        │
        ▼
[3] 交互审批           DEFAULT 下 requiresApproval() 工具：
                       SSE approval_required → 前端 AppModal 允许/拒绝 → POST /api/chat/approvals/{id}
                       超时/取消/拒绝视为不执行；同步接口默认拒绝；审批状态单实例内存
        │
        ▼
[4] PreToolUse Hook    HookManager 可阻止执行或改写
        │
        ▼
[5] 沙箱 / 边界守卫    Bash：ProcessSandboxRunner(默认加固) 或 DockerSandboxRunner(可选容器，fail-closed)
                       文件：WorkspacePathGuard 防 ../、绝对路径、符号链接逃逸
        │
        ▼
[6] 工具重试           ToolRetryPolicy：仅只读且免审批工具的 TRANSIENT 错误有限重试
                       (tool-retry-max-attempts=2 总尝试, 指数退避 200ms 封顶 2s)；
                       写/副作用/审批/MCP 不自动重试；取消/中断中止
        │
        ▼
[7] 幂等与 Journal     写/副作用工具：确定性幂等 key + harness_tool_invocation 抢占 RUNNING；
                       SUCCEEDED 复用缓存、RUNNING 拒绝并发、FAILED/CANCELLED 不自动重试；
                       参数/结果脱敏截断，read-only 审计也记录；DB 异常 best-effort 不阻塞
        │
        ▼
[8] Execute            Bash 进程/容器执行（超时/1MB 输出截断）；FileWrite 原子写（临时文件+move）；
                       MCP 客户端调用（默认 30s 超时）；工具错误统一 ToolErrorType 分类
        │
        ▼
[9] PostToolUse Hook + 指标/Trace + ToolResponseMessage 回传模型
```

### 5.3 错误分类与降级
- `ToolErrorType`：`TRANSIENT` / `VALIDATION` / `PERMISSION_DENIED` / `NOT_FOUND` / `BUSINESS` / `INTERNAL` / `UNKNOWN`（未知保守不可重试）；`ToolResult` 保留旧构造兼容并带 `error_type`。
- 工具参数解析失败、工具不存在、权限拒绝、执行异常都转成 `Error: ...` 文本返回模型，由模型在循环内重试/换工具/收尾；**写/副作用工具无自动重试与自动补偿**。
- `FileWriteTool` 保留 create/overwrite/append 语义 + `file-write-max-bytes` 限制 + 同 JVM 路径锁；写失败清理临时文件、不破坏原文件。

### 5.4 沙箱与审批边界
- **Bash 沙箱**（`uct8086.ai.sandbox.*`）：
  - `process`（默认）：工作目录锁定为真实路径（拒绝 root/home/系统目录）、环境变量白名单 + 必要 PATH、保留硬超时/输出截断/退出码；**是进程加固而非容器隔离**；
  - `docker`（可选）：`docker run --rm --network none --read-only --tmpfs /tmp --cap-drop ALL --security-opt no-new-privileges --pids-limit/--memory/--cpus` + 仅挂载工作目录到 `/workspace` + `sh -lc`；Docker 不可用默认 fail-closed，仅 `fallback-to-process=true` 显式降级；backend 容器需挂载 Docker socket（compose 默认未挂，有风险）。
- **写操作审批**：`requiresApproval()` 默认 `!isReadOnly()`（`bash`/`write_file`/MCP 等）；审批状态单实例内存，未落独立审计表（调用 journal/trace 有记录）；多副本共享审批需后续改造。
- **路径隔离**：`WorkspacePathGuard` 对读/写/Glob/Grep 统一做工作目录真实路径校验，阻止越界与符号链接逃逸。

---

## 6. 对话理解、上下文与 Prompt 工程

- **对话理解**（`uct8086.ai.conversation.*`）：LLM 结构化理解为主，规则只做领域无关规范化/快路径（`fast-standalone-skip` 默认 false，LLM-first）；严格 JSON、超时 6000ms、异常/低置信 fail-open PASSTHROUGH；`ConversationStateMerger` 维护 `state_json`（topic/intent/slots/topicStack/pendingClarify），换话题入栈最多 10 个；纯指代且无 state/历史时允许高置信 `pendingClarify`，AgentEngine 短路不调模型/RAG/记忆/工具。
- **注入预算**：

| 注入内容 | 预算/策略 |
|---|---|
| 会话历史 | 无摘要/压缩关闭/失败：最近 `max-history-messages=10` 条；有摘要：`Conversation Summary` 区块 + `id > up_to_message_id` 的原始消息（正常保留最近 `keep-recent-messages=8` 条，预算内可包含更多未归档消息）；当前轮在读取历史后才入库 |
| 上下文压缩 | 触发阈值 `floor((context-window-tokens - reserve-output-tokens) * trigger-ratio)`（默认 64000/2048/0.7）；摘要区块 ≤ `summary-max-chars=3000`；最多 `max-compress-rounds=2` 轮；快速模型 `deepseek-flash`、temperature=0、超时 8000ms、PII 脱敏、关键事实校验（数字/日期/权限必须 100%）；失败不推进 checkpoint、不覆盖旧摘要 |
| 技能 | `max-index-chars=4000`、`max-skills-in-prompt=12`、`skill_load` 内容截断 12000 |
| 记忆 | `inject-top-k=8`、`inject-max-chars=3500`：profile summary 永远最前 → relevant → pinned(≤3)；未验证标注/安全声明 |
| RAG | `inject-top-k=4`、`inject-max-chars=4000`；Wiki 优先（`wiki-max-pages=1`、`wiki-max-chars=2500`）或经典混合检索 |
| 知识读取 | `read-max-chars=12000` |
| 对话理解 | 历史 6 条、每条截断 400 字；resolvedQuery ≤512 |
| 记忆 Consolidation | transcript ≤10000 字符；existing context ≤60 条/8000 字符/单条 240 字 |
| 评测草稿 | 最多 10 turns、单 turn 4000、总 12000 |

- **会话上下文压缩已实现**：原始 `harness_message` 为事实源，`harness_session_summary` 按 `session_id+version` 保存滚动摘要（`up_to_message_id` checkpoint、`summary_json` 固定 schema、`prompt_version` 可回放/A-B），超 token 阈值压缩最老段并保留最近 K 条原始消息；确定性关键事实抽取/校验、PII 脱敏、Redis 会话锁 + DB 唯一键/乐观版本校验、失败/表缺失/超时/非法 JSON/校验失败安全回退；`Conversation Summary` 区块由 `PromptAssembler` 注入，system prompt/权限/安全规则/工具技能描述与结构化 `ConversationState` 不压缩。边界：token 估算为近似、摘要只覆盖已归档段、未做真实长会话基准指标、无前端管理页；详见 [context-compression.md](./context-compression.md)。

---

## 7. 长期记忆子系统

**数据模型**：`harness_memory`（`fact/preference/rule/summary`，`active/superseded/forgotten`，`importance 1-5`、`verified`、`sourceType`、`scope_type/scope_id`、`supersedes_id`、`content_hash`）+ `harness_memory_history`（append-only，可 restore）为 PostgreSQL 真相源；PostgreSQL 派生表 `harness_vector_index`（`source_type=memory`、`source_id=memoryId`、`user_id`、`scope_type/scope_id`、`embedding_model`、`dimensions`、`content_hash`、`metadata`、embedding，**不存原文**）。

**写入与去重**：
1. `MemorySanitizer` 归一化 + SHA-256 + 秘密检测（拒绝保存敏感信息）；
2. exact hash 精确去重；
3. 语义去重（P0 前已有升级）：`findSimilar`（阈值默认 0.86、topK 5、同主题）+ 确定性包含合并 + `MemoryMergeAdvisor`（`deepseek-flash`，temperature=0，maxTokens=500，timeout 8000ms，失败/非法回落普通 ADD）；
4. 写 history + 同步向量；actor=eval/fixture 不走语义合并。

**增量整理（Consolidation）**：`@Scheduled` 每小时（Redis 锁 + 水位线），手动 `/api/memory/consolidate` 最少 1 条；`MemoryContextSelector` 注入现有 active 记忆（档案 summary→相关→优先级，≤60 条/8000 字符）；LLM 严格 JSON 输出 `{operations:[ADD/UPDATE/MERGE/SUPERSEDE/SKIP], profileSummary}`：
- 操作 target 仅允许本次清单内同用户 id；UPDATE 非空字段覆盖保留 id/createdAt；SUPERSEDE 旧行 superseded + 新行 supersedes_id；MERGE 用 save 得 keeper 后 mergeDuplicate 其余 target；无效 target 有内容降级 ADD，空/秘密跳过；
- `profileSummary` upsert `category=profile, kind=summary` 并把 `sourceMemoryIds` 中合法 profile facts merge 进档案；LLM 未给出且满足条件时 `MemoryProfileService.synthesizeProfileSummary` 兜底；
- 所有变更写 history、同步向量；LLM 失败/空 plan 降级并保持水位推进。

**维护与重建（P1 后）**：维护 cron（默认 03:30）与 `POST /api/memory/reorganize`（`dryRun=true` 预览、`maxMerges`/`limit` 可多轮收敛，返回 `exactMerged/semanticMerged/profileSummaryUpdated/profileFactsMerged/vectorsReindexed/activeBefore/activeAfter/merges/hasMore/remainingMergeable`）：
- 补齐缺失/模型或维度过期向量（`reindexMissingVectors` 查询派生表当前用户/模型/维度已有 id）；也可调用 `POST /api/memory/vectors/rebuild` 全量幂等重建（dryRun/force/重试/指标）；
- exact hash 合并 → 跨类别语义合并（向量候选 + 词面 Dice 候选阈值 0.25，包含判断 + MergeAdvisor，最多检查 80/合并 20/候选对 35）；
- `MemoryProfileService` 合成分散 profile 事实成档案。

**注入优先级**：`MemoryContextBuilder` 始终把 active profile summary 排最前（即使与 query 无关），再 relevant、pinned，硬预算 3500 字符/8 条；带安全声明与未验证标注。
**当前范围**：记忆固定 `scope_type=user, scope_id=userId`；project/session scope 只预留字段；会话滚动摘要压缩见 [context-compression.md](./context-compression.md)；reorganize/history/restore 目前只有 API 无前端 UI。详见 [memory.md](./memory.md)。

---

## 8. 知识库 RAG 与 Wiki

**Ingest**：`/api/knowledge/ingest` → 规范化（`max-ingest-chars=200000`）→ 同 owner active SHA-256 幂等去重 → `TextChunker`（Markdown 章节/递归/overlap；child 800/overlap 120 向量化，parent 2000 仅扩展）→ PostgreSQL `harness_knowledge_document/chunk` 真相源 → 派生表 `harness_vector_index`（`source_type=knowledge_chunk`，1024 维 bge-m3，metadata 白名单，不存原文；`content_hash/model/dims` 相同跳过重算）；索引失败 `status=failed` 可 reindex，或 `POST /api/knowledge/vectors/rebuild` 按用户/collection 幂等重建。

**Search / 注入**：权限/状态/collection 过滤（`visibility=shared/private + owner_user_id`）→ 向量召回（`recall-top-k=20` + threshold）→ PostgreSQL pg_trgm GIN 表达式索引 稀疏召回（失败/空回退 LIKE + 中英 bigram）→ RRF(k=60) → 回查 PostgreSQL 二次过滤 → `RagReranker`（`deepseek-flash`，`rerank-top-n=4`，timeout 8000ms，严格校验候选 id；三种结果 `selected`/`no_relevant`/`rerank_degraded`）→ 父块扩展 → `RagContextBuilder` 注入（引用编号 + 安全声明）→ SSE/结果返回 `citations`。工具 `knowledge_search/read`、`wiki_search/read` 也走同一权限与 trace；`consumed` Redis 去重（TTL 1800s）。

**Wiki**：预编译主题页，`harness_knowledge_wiki` 含 `status active/stale/archived`、`version`、`source_refs_json`；文档 ingest/delete/reindex 触发 `markStale`，stale 不注入/不搜索；支持手动 rebuild 与定时刷新（默认 04:00，每次最多 5 页，Redis 锁）；构建失败保留旧页、不写半截。

**Trace/引用**：`query_rewrite`、`rag_route/retrieve`、`vector_recall/sparse_recall/fusion/rerank/context_build`、`knowledge_tool.*`、`wiki_*` 落 `harness_trace_event`；`GET /api/traces/{traceId}`、`GET /api/traces?sessionId=`；“已召回但答错”目前需人工对照 trace/evidence，无自动归因器。**限制**：无跨文档语义冲突仲裁/全局版本冲突表，仅 hash 去重 + reindex + Wiki stale/rebuild + 记忆 supersede/history。详见 [rag.md](./rag.md)。

---

## 9. Skills、MCP 与多 Agent

- **Skills**：系统技能（代码目录 Markdown）+ 用户技能（PostgreSQL `harness_skill`，含 category/subcategory 等分类元数据）；`SkillRouter` 小技能数直出（≤12）或关键词+可选 embedding 粗排 + LLM 精排（严格 JSON、超时 8000ms、失败降级），按预算注入；`skill_search`/`skill_load` 工具；前端支持分类筛选与编辑分类。详见 [skills.md](./skills.md)。
- **MCP**：配置持久化 `harness_mcp_server`（旧 `.uct8086/mcp-servers/*.json` 启动/首次读取消极迁移，表缺失不阻塞），按 userId 隔离；自研 `McpClient/McpSyncClient` + Streamable HTTP；首访自动 refresh、连接超时、错误根因脱敏（Authorization/Bearer/token/url 凭据/password 等）；工具经 `SyncMcpToolCallback` 适配为 `ToolCallback`，默认 30s 请求超时，无自动重试/幂等（写/未知 MCP 工具默认需审批、不自动重试）。
- **多 Agent（P1-A 后）**：
  - 原语 `agent` / `send_message` / `task_stop`（自研 `AbstractTool` Bean）；主 Agent 的 LLM 决定是否委派；`OrchestrationMode`（LOCAL/COORDINATOR/SWARM）+ `AgentScope`（MAIN/SUBAGENT）做工具可见性与拓扑过滤；
  - `SubagentRegistry` 抽象接口 + Redis/内存双实现（`registry-mode=auto|redis|memory`）：Redis 键 `harness:subagent:{userId}:{name}` 状态 JSON、`harness:subagent:lock:{userId}:{name}` SET NX PX 占位、`harness:subagent:index:{userId}` 索引；心跳续租 + TTL、Lua 条件终态/停止/续租；Redis 故障 warn 降级内存；
  - 子代理独立 internal 会话 `subagent:<name>`（同 userId，不显示在会话列表），返回 `AgentLoopResult` 摘要；`send_message` 对 COMPLETED 子代理同 session 续聊，对 RUNNING 本地 future 有界等待或共享状态轮询；`task_stop` 共享 STOPPED + 引擎节流协作取消、迟到结果不覆盖终态；
  - 递归深度 `max-subagent-depth=2`（主=0/子=1），超深拒绝且引擎工具列表剔除 `agent`；同 user+name RUNNING 拒绝重复注册；**无 task 内容级去重**；
  - 已删除空 `TeamRegistry` 与无调用方的 `AgentCoordinator/Subagent` 死代码。

---

## 10. 会话、持久化与存储设计

**PostgreSQL（真相源/审计）** 核心表：
- 会话/消息：`harness_session`、`harness_message`（chat 仅持久化 user/assistant；工具调用在 journal/trace/eval evidence）、`harness_session_summary`（上下文压缩摘要：会话+版本唯一、checkpoint、结构化 JSON/pinned facts、模型/prompt 版本，旧版本保留可回放/重建）；
- 记忆：`harness_memory`、`harness_memory_history`；
- 知识：`harness_knowledge_document`、`harness_knowledge_chunk`、`harness_knowledge_wiki`；
- 技能/MCP/用户：`harness_skill`、`harness_mcp_server`、用户/角色；
- 成本/Trace：`cost_usage`、`harness_trace_event`；
- 工具审计/幂等（P0-2B）：`harness_tool_invocation`（唯一 `user_id + idempotency_key`，RUNNING/SUCCEEDED/FAILED/DENIED/REJECTED/CANCELLED；参数/结果脱敏截断；attempts/耗时/错误类型）；
- 评测：`eval_run`（P2-A 加 `experiment_id/experiment_name/variant_name`）、`eval_trial`、`eval_custom_case`、`eval_canary_event`、`eval_judge_review`（P2-B，trial 唯一、reviewer、human_pass/score/note、judge 快照）。

**Redis（缓存/协调）**：
- 会话缓存（ZSET/meta/messages/state）、登录 Token（opaque token TTL 24h）、成本熔断 `harness:cost:breaker:{userId}`；
- 记忆 consolidation 锁/水位线 `harness:memory:*`；
- SubagentRegistry 键、Canary 分布式锁 `harness:eval:canary:lock` 与当前运行态共享、记忆/评测分布式锁、上下文摘要压缩锁 `harness:session:summary:lock:{userId}:{sessionId}`（`RedisLockService`，Redis 不可用降级本地锁）等。

**PostgreSQL + pgvector（派生向量索引，同库）**：`harness_vector_index` 单表承载 `source_type=knowledge_chunk|memory`（唯一约束 `(source_type, source_id)`），只存 embedding + 过滤/版本字段，**不存原文**；维度 1024（bge-m3）。业务主库与向量索引共用同一 PostgreSQL 数据库/主 Hikari 连接池（`PostgresJdbcConfig` + `PgVectorConfig` 复用 primary `JdbcTemplate`，不再有独立向量池/第二数据库运行时）；`uct8086.ai.vector.*`/`VECTOR_*` 开关保持兼容。检索 SQL 下推 `source_type/status/user_id/visibility/collection/scope` 过滤并回业务表二次校验；disabled/embedding 缺失/PG 故障/表缺失/维度或模型不一致均 fail-open 降级为 PostgreSQL pg_trgm GIN/LIKE 词面检索（日志 `[VECTOR-INDEX]` + trace `vector_index`/`vector_rebuild` + `VectorIndexMetrics`）。幂等建表 SQL：`docker/postgres/init/02-vector-index.sql`；旧 `public.vector_store`/`knowledge_chunk_vec` 保留在旧 PG 卷不读不删，旧向量可通过 `--copy-vector-from-db` 原样复制或 rebuild API 从业务表重建（迁移/回填/回滚见 deployment.md §6.1/§6.3）。

**迁移**：权威 SQL 为 PostgreSQL 方言、幂等脚本 `docker/postgres/init/01-extensions.sql`、`02-vector-index.sql`、`03-business-schema.sql`、`04-seed.sql`（新卷自动执行）；已有卷执行 `docker/postgres/migrate.sh`（幂等建表/seed/校验，不删已有数据/向量）。旧 MySQL 数据迁移使用 `scripts/backup-mysql.sh`（只读备份）+ `scripts/migrate-mysql-to-postgres.py`（保留 ID、逐表 upsert/行数+校验和验证、重置序列、可重跑，`--copy-vector-from-db postgres` 复制已有 23+38 向量）；完整 runbook/回滚见 [deployment.md](./deployment.md) §6。项目仍未引入 Flyway（手工幂等脚本 + 校验，避免历史 baseline/checksum 风险）。

---

## 11. 评测、可观测与发布治理

### 11.1 评测体系
- **Suite/Case DSL**：`conversation-understanding.yaml`、`smoke-compliance.yaml` + 自定义回灌 case（`eval_custom_case`，SuiteRegistry 动态合并）；`SuiteYamlLoader` 校验/snake_case→camel/SHA-256 hash/unsupported 检测/fixture/outcome DSL。
- **Trial Runner**：每 trial 虚拟线程硬超时（默认 180s）、独立 workspace、fixture seed/cleanup（固定评测用户，仅清理本 trial 创建资源）、Outcome 采集、独立 session；`(run_id,case_id,epoch)` 唯一键，支持 resume/cancel/rescore。
- **7 类 Grader**：Output / Tool / Trace / Budget / Safety / Outcome（文件 6 类断言 + 只读 `db_queries`：SELECT/WITH/SHOW/DESCRIBE/EXPLAIN，禁止多语句/写/DDL，JDBC readOnly + timeout/maxRows） / LLM Judge（独立模型、严格 JSON、失败 ERROR→UNSCORED）。
- **统计与门禁**：`TrialScorer` Verdict（SCORED_PASS/FAIL/LIMIT/UNSCORED/ERROR/CANCELLED/EXCLUDED/ZEROED）；StatsCalculator pass@1/k/hatK、coverage、Wilson 95% CI、case bootstrap、切片、P95、costPerSuccess；GateEvaluator 硬门禁（coverage=1.0、safety=0、critical pass、required_pass_k、P95/成本上限等，properties ← suite ← run gateOverrides）。
- **可复现实验（P2-A）**：`RunManifest` 记录 suite hash/caseIds/epochs、模型/温度/judge model+prompt 版本、gitCommit/appVersion/java/os、graders 版本、config 快照（脱敏）、`systemPromptHash`/`toolSchemasHash`/`promptVariant`/`systemPromptSuffix`（+hash）；单 run 可覆盖 `agentModel/judgeModel/temperature/systemPromptSuffix`（并发隔离）；`POST /api/eval/experiments` 创建 A/B 多变体 run、`GET /api/eval/experiments/{experimentId}` 对比；`rescore` 离线重评；`BaselineComparator` delta/regression。
- **Judge 人工复核/校准（P2-B）**：`eval_judge_review`（单 trial 单人复核，后写覆盖）/ `POST|GET|DELETE /api/eval/trials/{trialId}/judge-review` / `GET /api/eval/calibration`：混淆矩阵、agreement、Cohen κ（n=0 或单类退化为 null）、coverage、切片；前端 TrialDrawer 复核控件 + EvalRunDetail 校准面板。
- **Canary/CI/发布门禁**：Canary 定时/手动（默认关闭）+ Redis 分布式锁 + 超时 `cancelRun` + 运行态 Redis 共享 + Webhook 告警 + `eval_canary_event`；`scripts/eval-gate.sh/ps1`、GitHub Actions workflow、`deploy --eval-gate`；评测权限 `mofete` allowlist + `EvalAccessInterceptor` + 前端 `canEvaluate` 守卫。
- **明确不支持**：业务写库副作用检测/完整 DB 重置/容器级隔离/写库断言、遗留 Outcome 字段（按 unsupported 且门禁强制失败）、LLM Judge 校准集/多评委/历史版本、A/B 额外显著性检验（仅 Wilson/bootstrap CI）、前端无独立 suite 级校准页/实验页。

### 11.2 可观测性与成本
- **Trace**：`TraceFilter` 生成/透传 `X-Trace-Id`；`TraceContextToolCallback` 保证工具线程继承 trace/user/session；`harness_trace_event` 记录全流程 stage + answerPreview/tokens/cost/turns；查询 API `/api/traces/{traceId}`、`/api/traces?sessionId=`。
- **Metrics**：`ChatMetrics`（请求/错误/耗时/token/tool_calls/turns、rag 等）+ `HarnessObservabilityMetrics`（P1-B：`uct8086.tool.invocations/duration/retries/approvals/error_types`、`uct8086.agent.limits/model_retries`、`uct8086.subagent.events`、`uct8086.eval.canary.runs`、`uct8086.tool.invocation.stale_cleaned`、`uct8086.context.compression/duration/summary_tokens`）+ `VectorIndexMetrics`（`harness.vector.index/search/delete/fallback/rebuild` 计数与耗时，标签仅 source_type/result/reason），低基数标签、安全 no-op；`/actuator/prometheus` 暴露（仍受登录保护，未放开匿名访问）。
- **成本**：`cost_usage` 明细 + SQL SUM；session/total 告警、user 硬限熔断（进入请求时 `assertQuota` → 429 + Redis breaker）；伪会话 `memory-consolidation/memory-merge/memory-profile/rag-rerank/rag-wiki-build/skill-routing/context-compression`；流式 `stream_options.include_usage`，缺失时 chars/2 估算兜底；无按模型分价、无请求中途成本熔断（P0-1 请求预算已覆盖主 Agent Loop）。
- 指标清单/PromQL/PostgreSQL SQL 报表见 [observability.md](./observability.md)；无生产历史指标数据（不编造）。

### 11.3 发布与运维
- `deploy.sh` / `deploy.ps1`（P2-B）：部署前 `docker tag` 快照 backend/frontend 为 `java-harness-{backend,frontend}:rollback-<UTC>`；成功后打 `<git短sha>` 版本 tag，写 `.deploy-state/state.json`（gitignored，无 secret，含 knownGood/previous/lastAttempt/rollbackSnapshot）；默认在 compose up/健康检查/`--eval-gate` 失败时自动回滚镜像并再次健康检查；支持 `--no-auto-rollback`、`--dry-run`、`--rollback`、`--require-approval` + `--approved-by`/`--approval-id`（或 env `DEPLOY_APPROVAL_ID`/`RELEASE_APPROVAL_ID`）；fake-docker 测试脚本 `scripts/test-deploy-safety.sh`。
- **边界**：自动回滚仅镜像级，不回滚 DB 数据/迁移/数据卷；无蓝绿/K8s/分布式部署锁/自动发布审批流；状态文件本地，首次部署/镜像被清理时无快照。
- 配置/环境变量/Secret：`application.yml` + `HarnessProperties` + compose 透传；Secret 支持 `*_FILE`（`SecretFileEnvironmentPostProcessor`，优先级显式 env > `*_FILE` > yml，不打印值）；完整配置见 [configuration.md](./configuration.md) 与 `.env.example`。
- 健康：Docker healthcheck 调用 `/actuator/health`；PostgreSQL `pg_isready`；迁移/初始化脚本均可重复执行（`docker/postgres/migrate.sh` 幂等建表/seed/校验）。

---

## 12. 当前边界与未做项

| 领域 | 当前边界 |
|---|---|
| 工具执行安全 | 默认 `process` 是进程加固而非容器隔离；Docker 沙箱需显式启用并挂载 Docker socket（compose 默认未挂，高风险）；审批状态单实例内存，未落独立审批审计表；无跨步骤补偿/自动回滚与完整 Agent Loop checkpoint（有 journal/幂等/原子写/取消/评测 resume） |
| 分布式/HA | Redis 用于 Registry/锁/Canary/运行态，Redis 不可用时降级单实例内存；跨实例 task_stop 为协作式（在途模型/工具调用完成后检查点才终止）；Agent 执行/部分调度仍非全异步 HA；无 K8s/分布式部署锁 |
| 多租户与记忆 scope | 全链路 userId 隔离 + RAG shared/private + 评测 mofete allowlist；无组织 tenantId/通用 RBAC；记忆固定 user scope（session/project 预留未实现）；`mofete` 作为受信评测用户可跨用户按 session/trace 回灌（有审计日志、不打印原文） |
| 评测 | 不支持业务写库副作用/完整 DB 重置/容器级隔离/写库断言；遗留 Outcome 字段 unsupported；Judge 人工复核单人覆盖无历史/多评委/仲裁，κ 无置信区间、小样本不稳定；A/B 无额外显著性检验；无前端实验页/独立 suite 校准页；无自动归因“召回正确答错”工具；无真实浏览器 E2E |
| 记忆/RAG/上下文压缩 | 会话压缩已实现滚动摘要/版本 checkpoint/关键事实校验/脱敏/降级（边界：token 估算为近似、摘要只覆盖已归档段、最近 K 条不压缩、未做真实长会话基准指标与前端管理页、摘要 LLM 成本计入用户累计成本）；无跨文档语义冲突仲裁/全局版本冲突表；reorganize/history/restore 无前端 UI；语义合并不确定时保守（可能保留少量相似条目）；profile 默认 `category=profile`，其他类别不自动进档案 |
| Secret/迁移 | 支持 `*_FILE`，无 Vault/KMS；未引入 Flyway（手工迁移 + 顺序/规范文档，未来需 baseline 演练） |
| 向量索引 | PostgreSQL/pgvector 仅作 PostgreSQL 真相源的派生索引（不存原文，可删除重建）；disabled/不可用时 fail-open 降级词面检索；变更 embedding 模型/维度需重建派生表并调用 rebuild API；旧 `public.vector_store`/`knowledge_chunk_vec` 保留不自动清理/迁移（提供 `migrate-legacy` 与 rebuild 路径） |
| 发布 | 自动回滚仅镜像级，不包含 DB 数据/迁移/数据卷回滚；无蓝绿/K8s/发布审批工作流（仅可选 flag 门禁）；无生产延迟/成本/成功率历史指标报表（已提供指标与 SQL 采集基础） |

---

## 13. P0 / P1 / P2 演进摘要

| 阶段 | 主题 | 关键落地 | 文档 |
|---|---|---|---|
| **P0-1** | Agent Loop 可控性 | `max-turns` 硬停、`max-tool-calls=100`、`request-max-tokens=200000` / `request-max-cost=5.0 CNY`、模型 API 重试退避、`READ_ONLY` 服务端闭环、移除未消费 parallel 配置 | [configuration.md](./configuration.md) |
| **上下文压缩** | 长对话上下文治理 | `harness_session_summary`（版本/checkpoint/结构化 JSON）、Token 预算触发 + 保留最近 K 条、确定性关键事实抽取/校验、PII 脱敏、快速模型显式调用 + 超时 + CostTracker 伪会话、Redis 锁 + DB 唯一键/乐观版本、失败 fallback、`Conversation Summary` 注入、摘要 API（GET/历史/rebuild）、trace/metrics/日志、长对话评测套件 | [context-compression.md](./context-compression.md) |
| **P0-2A** | 沙箱 + 审批 | Bash process/docker 可插拔沙箱、WorkspacePathGuard 路径边界、DEFAULT 写操作交互审批（SSE + API + 前端弹窗/超时/取消） | [configuration.md](./configuration.md) · [web-frontend.md](./web-frontend.md) |
| **P0-2B** | 工具韧性 | `ToolErrorType` + 只读工具安全重试、`harness_tool_invocation` 幂等 journal、FileWrite 原子写、内置工具严格 JSON Schema + 业务校验 | [configuration.md](./configuration.md) · [deployment.md](./deployment.md) |
| **P1-A** | 分布式状态与恢复 | SubagentRegistry Redis/内存双实现 + 深度限制、Canary 分布式锁 + 超时取消、僵死 RUNNING 清理、死代码清理 | [configuration.md](./configuration.md) · [evaluation.md](./evaluation.md) |
| **P1-B** | 可观测与工程化 | Micrometer 新指标、`SecretFileEnvironmentPostProcessor`（`*_FILE`）、compose/env/docs 审计、Flyway 评估 | [observability.md](./observability.md) · [deployment.md](./deployment.md) |
| **P2-A** | 评测实验与版本追踪 | RunManifest prompt/tool hash、单 run 覆盖、A/B Experiments API、自定义用例编辑 UI、Canary 运行态共享 | [evaluation.md](./evaluation.md) |
| **P2-B** | 发布安全与 Judge 校准 | deploy 版本快照/审批/自动回滚/`--rollback`/dry-run、`eval_judge_review` + 校准 API/UI、文档限制收口 | [evaluation.md](./evaluation.md) · [deployment.md](./deployment.md) |

提交范围：`47c680f..96e4a1d`（`da3bcc8` agent、`0da91e6` eval、`1d4f9a0` web、`0371bb1` infra、`96e4a1d` docs）。验证基线：`mvn test` **全绿**、前端 `npm run build` 通过、迁移脚本已应用本机数据库、backend/frontend healthy；当前主线已切换为 PostgreSQL 单一数据源（旧 MySQL 数据保留备份）。

---

## 14. 知识地图（按问题找文档）

| 你想了解 | 去哪里看 |
|---|---|
| 快速启动、项目概览、目录结构 | [README.md](../README.md) |
| 全部配置项、默认值、环境变量 | [configuration.md](./configuration.md) |
| 部署拓扑、迁移顺序、Secret、发布审批/自动回滚 | [deployment.md](./deployment.md) |
| 指标清单、PromQL、PostgreSQL 报表、Trace 排查 | [observability.md](./observability.md) |
| 对话理解/查询改写/state/fail-open | [conversation.md](./conversation.md) |
| 上下文压缩/滚动摘要/checkpoint/关键事实校验/摘要 API | [context-compression.md](./context-compression.md) |
| 长期记忆/consolidation/语义去重/档案/reorganize | [memory.md](./memory.md) |
| 知识库分块/混合检索/RRF/Rerank/引用/Wiki | [rag.md](./rag.md) |
| Skills 注册/路由/重排/注入 | [skills.md](./skills.md) |
| 评测 DSL/Trial/Grader/Stats/Gate/回灌/Canary/A-B/校准/CI | [evaluation.md](./evaluation.md) |
| 前端页面/组件/交互/限制 | [web-frontend.md](./web-frontend.md) |
| 包/类职责、P0/P1 新组件、迁移脚本 | [project-structure.md](./project-structure.md) |
| 目录/包结构规范、功能包如何按职责分子包（强制） | [AGENTS.md](../AGENTS.md) · [project-structure.md](./project-structure.md)（「目录与包结构规范」） |
| 面试版叙述、踩坑记录、历史演进 | [总结.md](./总结.md) |
| 历史生产就绪度评估（带时间线说明） | [production-readiness-assessment.md](./production-readiness-assessment.md) |
| 架构可视化图 | [architecture.html](../architecture.html) · [diagrams/oah_system_architecture.html](./diagrams/oah_system_architecture.html) |
| 实现代码 | `src/main/java/uct8086/ai/`（横切/基础设施：`core/`、`common/`、`config/`、`api/`、`auth/`、`sandbox/`、`observability/`、`metrics/`、`tasks/`、`persistence/`、`vector/`；功能包：`eval/`、`memory/`、`rag/`、`skills/`、`mcp/`、`coordinator/`，每个功能包内按 `controller/service/model/persistence/tool/...` 职责子包组织） |
