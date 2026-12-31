# 可观测性与生产指标

本文档说明 `java-harness` 在生产环境如何采集「真实成功率 / 工具失败率 / 审批拒绝率 / 限额触发 / Canary 结果」等指标，包含 Micrometer 指标清单、Prometheus 抓取与 PromQL 示例、基于 PostgreSQL 的 SQL 报表，以及 Trace 排障入口。

> **关于历史数据**：本版本之前没有任何生产指标采集记录，因此本文档不提供、也不编造历史成功率/失败率。`uct8086.*` 指标自本版本部署并开始被 Prometheus 抓取后才产生时间序列；`harness_tool_invocation`、`harness_trace_event`、`eval_run`/`eval_trial`、`eval_canary_event`、`cost_usage` 等 PostgreSQL 报表现依赖对应迁移脚本已执行（见 [deployment.md](./deployment.md) 第 6 节），只覆盖功能启用/迁移完成之后的真实调用。仓库当前不内置 Grafana 看板与告警规则（除 Canary Webhook 外），需要按本文档在运维侧配置。

---

## 1. 指标采集现状

- Actuator 已启用，`application.yml` 中已暴露：
  ```yaml
  management:
    endpoints:
      web:
        exposure:
          include: health,info,metrics,prometheus
  ```
- 指标端点：
  - 健康检查：`GET /actuator/health`（`SecurityConfig` 已 `permitAll`，Docker/K8s 探活使用；仅反映进程/依赖基础状态，不单独探测 Ollama/pgvector——Ollama 不可用时 RAG/记忆向量检索优雅降级）。
  - Prometheus 文本格式：`GET /actuator/prometheus`。
  - 指标列表：`GET /actuator/metrics`。
- **访问控制注意**：`/actuator/prometheus` 与 `/actuator/metrics` 当前受 Spring Security 的 `anyRequest().authenticated()` 保护（仅 `/actuator/health` 公开），需要携带登录后的 `auth_token` Cookie，或由内网认证反代/边车转发。未在本批次放开该端点，避免把内部指标裸奔到公网。若 Prometheus 位于可信内网，可在运维侧通过认证反代抓取，或在明确网络隔离后于 `SecurityConfig` 显式放行 `/actuator/prometheus`。
- 现有基础指标（`ChatMetrics`，P0 之前已有）：`uct8086.chat.requests/errors/duration/tokens.input/tokens.output/tool_calls/turns`、`harness.rag.search/empty/rerank.fallback/search.duration`、`harness.knowledge.tool`、`harness.wiki.build`，以及 P0 batch 2B 的 `harness.tool.invocations/duration/attempts`。P1 新增指标统一使用 `uct8086.*` 前缀（下文）。派生向量索引指标由 `VectorIndexMetrics` 暴露为 `harness.vector.*`（见 §2.6）。

### 埋点位置（真实业务路径）

| 指标域 | 埋点类 | 说明 |
|--------|--------|------|
| 工具调用 / 耗时 / 错误类型 / 工具重试 / 审批 | `DefaultToolExecutionService` | 每次逻辑工具调用记录 outcome/tool/category/error_type 与耗时；内部只读工具重试链记录 success/exhausted/cancelled；审批请求与最终决定在 `requestApproval` 记录（覆盖流式 `ToolApprovalService` 与同步默认拒绝/自动批准路径）。指标异常被捕获，不影响主流程。 |
| 工具调用僵死清理 | `ToolInvocationJournalService.cleanupStaleInvocations` | 定时/启动清理将超时 `RUNNING` 恢复为 `FAILED/INTERNAL` 后按恢复行数计数；DB/缺表异常计 `result=error`。 |
| Agent Loop 硬限额 | `AgentEngine`（`completeSyncLimit`/`finishStreamLimit`） | 同步/流式达到 `max-turns`/`max-tool-calls`/token/费用预算时记录一次 `type`。 |
| 模型 API 重试 | `HarnessToolCallingAdvisor` | 同步/流式模型调用重试链最终结果 `success`/`exhausted`/`not_retryable`（流式仅在尚未输出 chunk 时重试）。 |
| 多 Agent | `AgentTool` + `InMemorySubagentRegistry`/`RedisSubagentRegistry` | 派发（spawn success/rejected）、终态（completed/failed）、取消（stopped）、等待结果、深度拒绝（depth_rejected），`mode` 标签标识 redis/memory 后端。 |
| 评测 Canary | `EvalCanaryService` | 锁冲突/运行中（locked）、校验或启动错误（error）、监控结果 passed/failed/error、监控超时 timeout。 |
| 上下文压缩 | `ContextCompressionService` | 每次评估/压缩尝试记录 `outcome`（compressed/skipped/failed/validation_failed/lock_contended）、耗时与摘要 token；前置层记录 `outcome`（preprocessed/noop/skipped/failed）、清理/折叠消息数与节省 token 估算；日志 `[CONTEXT-COMPRESS]`/`[CONTEXT-PREPROCESS]`、trace `context_compress`（`session.summary`/`session.preprocess`）同步记录。 |
| 工具调用审计/幂等 | `ToolInvocationJournalService`（PostgreSQL `harness_tool_invocation`） | 每次逻辑调用的状态/错误类型/尝试次数/耗时/脱敏参数与结果，供 SQL 报表与排障。 |
| 向量索引 | `PgDerivedVectorStore` / `VectorBackfillService` | `harness.vector.index/search/delete/fallback/rebuild` 计数与耗时；标签仅 `source_type`（`knowledge_chunk`/`memory`/`mixed`）、`result`/`reason`/`operation`，不记录 content/query/secret/embedding；降级/失败同时写日志 `[VECTOR-INDEX]`/`[VECTOR-REBUILD]` 与 trace `vector_index`/`vector_rebuild`。 |
| 全流程 Trace | `TraceRecorder`（PostgreSQL `harness_trace_event` + MDC `[traceId]`） | 请求/模型/工具/审批/检索等阶段事件，`GET /api/traces/{traceId}` 查询。 |

所有标签只使用受控、低基数的维度（工具名、类别、outcome、错误类型、审批决定、限额类型、action、mode）；**不会**把用户 ID、会话 ID、参数、调用 ID 或任何 secret 值放入标签。

---

## 2. Micrometer 指标清单

> Prometheus 导出名规则：Micrometer 中的 `.` 转为 `_`；Counter 追加 `_total`；Timer 导出 `_seconds_count/_seconds_sum/_seconds_max`。下表同时列出 Micrometer 名与 Prometheus 名。

### 2.1 工具执行

| Micrometer 名 | Prometheus 名 | 类型 | 标签 | 含义 |
|---|---|---|---|---|
| `uct8086.tool.invocations` | `uct8086_tool_invocations_total` | Counter | `tool`、`category`、`outcome=success\|error\|denied\|rejected\|cancelled`、可选 `error_type` | 每次逻辑工具调用计数（含 schema 拒绝、权限/审批拒绝、幂等拒绝、取消；`replayed` 记为 success）。 |
| `uct8086.tool.duration` | `uct8086_tool_duration_seconds_*` | Timer | `tool`、`category` | 逻辑工具调用耗时（毫秒记录，Prometheus 秒）。 |
| `uct8086.tool.retries` | `uct8086_tool_retries_total` | Counter | `tool`、`result=success\|exhausted\|cancelled` | 发生至少一次内部重试的逻辑工具调用最终结果（每次逻辑调用一次）。 |
| `uct8086.tool.approvals` | `uct8086_tool_approvals_total` | Counter | `tool`、`decision=requested\|approved\|denied\|timeout\|cancelled` | 审批请求与最终决定；`requested` 在发起审批时 +1，终态决定再 +1（超时/无通道/异常按 fail-closed 记 denied）。 |
| `uct8086.tool.error_types` | `uct8086_tool_error_types_total` | Counter | `tool`、`error_type=TRANSIENT\|VALIDATION\|PERMISSION_DENIED\|NOT_FOUND\|BUSINESS\|INTERNAL\|UNKNOWN` | 按工具错误分类的失败计数（与 `tool.invocations` 的 `error_type` 一致）。 |
| `uct8086.tool.invocation.stale_cleaned` | `uct8086_tool_invocation_stale_cleaned_total` | Counter | `result=ok\|error` | `result=ok` 的累计值为清理恢复的僵死 RUNNING 行数（按行数累加）；`result=error` 为清理失败次数。 |

### 2.2 Agent Loop 与模型调用

| Micrometer 名 | Prometheus 名 | 类型 | 标签 | 含义 |
|---|---|---|---|---|
| `uct8086.agent.limits` | `uct8086_agent_limits_total` | Counter | `type=max_turns\|max_tool_calls\|request_tokens\|request_cost`（由 `AgentLoopGuard.Limit` 归一化） | 单次请求触发 Agent Loop 硬限额的次数。 |
| `uct8086.agent.model_retries` | `uct8086_agent_model_retries_total` | Counter | `outcome=success\|exhausted\|not_retryable` | 模型 API 调用遇到错误后的重试链结果；`success` 表示重试后成功，`exhausted` 表示可重试错误耗尽重试仍失败，`not_retryable` 表示未进行重试（不可重试/取消/禁用/已输出后失败）。 |

模型调用耗时/首 token 延迟：当前未新增独立 Timer，复用既有 `uct8086.chat.duration` 与 `harness_trace_event` 的 `llm_call.durationMs`，避免重复指标。

### 2.3 多 Agent 编排

| Micrometer 名 | Prometheus 名 | 类型 | 标签 | 含义 |
|---|---|---|---|---|
| `uct8086.subagent.events` | `uct8086_subagent_events_total` | Counter | `action=spawn\|terminal\|cancel\|wait\|depth_rejected`、`outcome`（success/rejected/completed/failed/stopped/cancelled 等）、`mode=redis\|memory` | 子代理生命周期事件：`AgentTool` 记录 `depth_rejected` 与 `wait` 结果；`SubagentRegistry` 记录 `spawn` 成功/拒绝、`terminal` completed/failed、`cancel` stopped。Redis 降级到内存时仍按外层注册表 backend 记录。 |

### 2.4 评测 Canary

| Micrometer 名 | Prometheus 名 | 类型 | 标签 | 含义 |
|---|---|---|---|---|
| `uct8086.eval.canary.runs` | `uct8086_eval_canary_runs_total` | Counter | `outcome=passed\|failed\|error\|timeout\|locked` | Canary 触发/监控结果：`locked`=本地已在运行或分布式锁被占用（含定时 tick 跳过）；`error`=触发校验/启动/监控异常；`timeout`=监控超时并调用幂等取消；`passed`=run COMPLETED 且 gatePassed=true；`failed`=其余终态（门禁失败/运行失败/取消/未知）。 |

### 2.5 既有基础指标（备查）

| Micrometer 名 | 类型 | 说明 |
|---|---|---|
| `uct8086.chat.requests` / `uct8086.chat.errors` | Counter | 对话请求总数 / 失败数（成功与失败都会使 requests +1，错误失败使 errors +1） |
| `uct8086.chat.duration` | Timer | Agent Loop 端到端耗时 |
| `uct8086.chat.tokens.input` / `output` | DistributionSummary | 每请求 token 用量 |
| `uct8086.chat.tool_calls` / `uct8086.chat.turns` | Counter | 工具回调调用总数 / 模型轮次 |
| `harness.rag.search` / `harness.rag.empty` / `harness.rag.rerank.fallback` / `harness.rag.search.duration` | Counter/Timer | RAG 检索、空结果、精排降级、耗时 |
| `harness.knowledge.tool` / `harness.wiki.build` | Counter | 知识库/ Wiki 工具调用（`status=ok\|error`） |
| `harness.tool.invocations` / `harness.tool.duration` / `harness.tool.attempts` | Counter/Timer/Summary | P0 batch 2B 已有工具指标（保留兼容；新看板优先使用 `uct8086.tool.*`） |

### 2.6 派生向量索引（PostgreSQL + pgvector）

| Micrometer 名 | Prometheus 名 | 类型 | 标签 | 含义 |
|---|---|---|---|---|
| `harness.vector.index` | `harness_vector_index_total` | Counter | `source_type`、`result=indexed\|skipped\|failed` | 向量 upsert 结果计数；`skipped` 表示 content_hash/model/dimensions 未变跳过重算 |
| `harness.vector.index.duration` | `harness_vector_index_duration_seconds_*` | Timer | `source_type` | 向量 upsert 批次耗时 |
| `harness.vector.search` | `harness_vector_search_total` | Counter | `source_type`、`result=ok\|empty\|degraded` | 向量召回结果（degraded 表示 disabled/embedding/PG/维度等降级） |
| `harness.vector.search.duration` | `harness_vector_search_duration_seconds_*` | Timer | `source_type` | 向量召回耗时 |
| `harness.vector.delete` | `harness_vector_delete_total` | Counter | `source_type`、`result=ok\|failed` | 按 source_id 删除向量计数 |
| `harness.vector.fallback` | `harness_vector_fallback_total` | Counter | `operation=schema_init\|index\|search\|delete`、`reason=disabled\|embedding_unavailable\|embedding_error\|embedding_empty\|dimension_mismatch\|table_missing\|connection_error\|db_error\|schema_unavailable` | fail-open 降级原因计数 |
| `harness.vector.rebuild` | `harness_vector_rebuild_total` | Counter | `source_type`、`result=ok\|degraded` | 回填/重建完成计数（至少 1） |
| `harness.vector.rebuild.duration` | `harness_vector_rebuild_duration_seconds_*` | Timer | `source_type` | 回填/重建耗时 |

### 2.7 上下文压缩（Context Compression）

| Micrometer 名 | Prometheus 名 | 类型 | 标签 | 含义 |
|---|---|---|---|---|
| `uct8086.context.compression` | `uct8086_context_compression_total` | Counter | `outcome=compressed\|skipped\|failed\|validation_failed\|lock_contended`（未知归 `unknown`）、`model` | 每次 token 预算评估/压缩尝试结果；`skipped` 含低于阈值/无可归档段/不足最小归档数，`failed` 含 LLM 超时/异常、非法 JSON/schema 超限、模型未解析、存储异常，`validation_failed` 为关键事实校验失败，`lock_contended` 含锁争用与乐观版本冲突（`context_compress` trace 的 `reason` 区分）。 |
| `uct8086.context.compression.duration` | `uct8086_context_compression_duration_seconds_*` | Timer | `outcome`、`model` | 每次评估/压缩尝试耗时（毫秒记录，Prometheus 秒）。 |
| `uct8086.context.compression.summary_tokens` | `uct8086_context_compression_summary_tokens_total` | Counter | `outcome` | 成功压缩（`outcome=compressed`）产出的摘要估算 token 数（按 `tokenCount` 累加）；非成功 outcome 不递增。 |
| `uct8086.context.preprocess` | `uct8086_context_preprocess_total` | Counter | `outcome=preprocessed\|noop\|skipped\|failed`（未知归 `unknown`） | 摘要前工具结果前置层评估/处理结果：`skipped` 为低于前置层阈值（不改写历史），`noop` 为达到阈值但没有可转换工具结果，`failed` 为异常 fail-open，`preprocessed` 为发生清理/折叠。 |
| `uct8086.context.preprocess.duration` | `uct8086_context_preprocess_duration_seconds_*` | Timer | `outcome` | 前置层评估/处理耗时（毫秒记录，Prometheus 秒）。 |
| `uct8086.context.preprocess.messages` | `uct8086_context_preprocess_messages_total` | Counter | `action=cleared\|folded` | 前置层实际转换的消息数：`cleared`（较早工具结果替换为占位）、`folded`（近期大工具结果折叠/截断）。 |
| `uct8086.context.preprocess.saved_tokens` | `uct8086_context_preprocess_saved_tokens_total` | Counter | `outcome` | 前置层节省的估算 token 数（`savedTokens > 0` 时累加，仅前置层后的候选消息 token 差，不含 system/query）。 |

标签只使用受控低基数维度：`outcome` 固定枚举归一化，`model` 为摘要快速模型名（清洗/截断，不含 userId/sessionId/原文/secret）。`model` 未解析时记 `unknown`；前置层指标只带 `outcome`/`action` 固定枚举。

---

## 3. Prometheus 抓取配置

`/actuator/prometheus` 受登录保护；下面示例假设抓取链路已通过内网认证反代/边车提供访问（或已在明确网络隔离条件下放行该端点）。

```yaml
# prometheus.yml
scrape_configs:
  - job_name: java-harness
    metrics_path: /actuator/prometheus
    scrape_interval: 15s
    scrape_timeout: 10s
    static_configs:
      - targets: ["127.0.0.1:9081"]   # 后端默认仅绑定本机回环；容器/K8s 请改为内网可达地址
        labels:
          service: java-harness
          env: prod
    # 若通过反代/边车做 Cookie 认证，可按反代要求附加 header；或由反代统一注入 auth_token。
    # 不要把 admin/mofete 的真实密码或 token 写进仓库。
```

> 健康检查仍使用 `GET /actuator/health`（Docker healthcheck 判定 `UP`，默认仅本机回环映射）。不要为了抓取指标而把 `9081` 暴露到公网。

可选日志排障：应用日志带 `[traceId]`（`logging.pattern.console/file` 含 `%X{traceId:-}`），日志滚动策略见 [deployment.md](./deployment.md) 第 5 节；业务日志前缀：`[TOOL-CALL]`、`[TOOL-RETRY]`、`[TOOL-APPROVAL]`、`[TOOL-JOURNAL]`、`[TOOL-METRICS]`、`[AGENT-LIMIT]`、`[MODEL-RETRY]`、`[SUBAGENT]`、`[EVAL-CANARY]`、`[CONTEXT-COMPRESS]`、`[CONTEXT-PREPROCESS]`、`[SECRET-FILE]`。

---

## 4. PromQL 示例

> 下列 PromQL 使用 Prometheus 导出名（Counter 带 `_total`、Timer 带 `_seconds`）。时间窗口/阈值请按实际流量调整。

### 4.1 对话/任务失败率

```promql
# 对话失败率（失败数 / 总请求数）
sum(rate(uct8086_chat_errors_total[5m]))
  / clamp_min(sum(rate(uct8086_chat_requests_total[5m])), 1e-9)

# 5xx/失败错误速率
sum(rate(uct8086_chat_errors_total[5m]))
```

### 4.2 工具失败率 / 成功率 / 错误类型 / 耗时

```promql
# 工具失败率（outcome=error；不含 denied/rejected/cancelled）
sum(rate(uct8086_tool_invocations_total{outcome="error"}[5m]))
  / clamp_min(sum(rate(uct8086_tool_invocations_total[5m])), 1e-9)

# 工具成功率
sum(rate(uct8086_tool_invocations_total{outcome="success"}[5m]))
  / clamp_min(sum(rate(uct8086_tool_invocations_total[5m])), 1e-9)

# 按工具 × 结果看调用量
sum by (tool, outcome) (rate(uct8086_tool_invocations_total[5m]))

# 错误类型分布 Top 10（最近 1 小时增量）
topk(10, sum by (tool, error_type) (increase(uct8086_tool_error_types_total[1h])))

# 工具平均耗时（Timer 默认导出 count/sum/max）
sum by (tool) (rate(uct8086_tool_duration_seconds_sum[5m]))
  / clamp_min(sum by (tool) (rate(uct8086_tool_duration_seconds_count[5m])), 1e-9)

# 工具 P95 耗时：需先启用 Micrometer 直方图/摘要发布
# （例如 management.metrics.distribution.percentiles-histogram.uct8086.tool.duration=true），
# 启用后可用：
# histogram_quantile(0.95, sum by (le, tool) (rate(uct8086_tool_duration_seconds_bucket[5m])))

# 工具重试结果
sum by (result) (rate(uct8086_tool_retries_total[15m]))
```

### 4.3 审批拒绝/超时率

```promql
# 用户拒绝率（denied / requested）
sum(rate(uct8086_tool_approvals_total{decision="denied"}[15m]))
  / clamp_min(sum(rate(uct8086_tool_approvals_total{decision="requested"}[15m])), 1e-9)

# 审批超时率
sum(rate(uct8086_tool_approvals_total{decision="timeout"}[15m]))
  / clamp_min(sum(rate(uct8086_tool_approvals_total{decision="requested"}[15m])), 1e-9)

# 审批取消量
sum(rate(uct8086_tool_approvals_total{decision="cancelled"}[15m]))
```

### 4.4 Agent Loop 限额触发

```promql
# 最近 1 小时各类型限额触发次数
sum by (type) (increase(uct8086_agent_limits_total[1h]))

# 限额触发速率
sum by (type) (rate(uct8086_agent_limits_total[15m]))
```

### 4.5 模型 API 重试

```promql
sum by (outcome) (rate(uct8086_agent_model_retries_total[15m]))

# 重试耗尽占比
sum(rate(uct8086_agent_model_retries_total{outcome="exhausted"}[15m]))
  / clamp_min(sum(rate(uct8086_agent_model_retries_total[15m])), 1e-9)
```

### 4.6 多 Agent 与僵死清理

```promql
sum by (action, outcome, mode) (increase(uct8086_subagent_events_total[1h]))
sum by (result) (rate(uct8086_tool_invocation_stale_cleaned_total[1h]))
```

### 4.7 Canary

```promql
# 最近 24 小时 Canary 结果分布
sum by (outcome) (increase(uct8086_eval_canary_runs_total[24h]))

# 最近 24 小时 Canary 失败（failed/error/timeout）次数
sum(increase(uct8086_eval_canary_runs_total{outcome=~"failed|error|timeout"}[24h]))

# Canary 通过率（passed / (passed+failed+error+timeout)）
sum(rate(uct8086_eval_canary_runs_total{outcome="passed"}[24h]))
  / clamp_min(sum(rate(uct8086_eval_canary_runs_total{outcome=~"passed|failed|error|timeout"}[24h])), 1e-9)
```

### 4.8 上下文压缩

```promql
# 最近 1 小时压缩 outcome 分布（按模型）
sum by (outcome, model) (increase(uct8086_context_compression_total[1h]))

# 压缩失败/校验失败/锁争用速率
sum(rate(uct8086_context_compression_total{outcome=~"failed|validation_failed|lock_contended"}[15m]))

# 成功压缩占比（compressed / 全部评估；含 below_threshold skipped）
sum(rate(uct8086_context_compression_total{outcome="compressed"}[1h]))
  / clamp_min(sum(rate(uct8086_context_compression_total[1h])), 1e-9)

# 压缩平均耗时（Timer 默认 count/sum，毫秒记录→Prometheus 秒 * 1000）
1000 * sum(rate(uct8086_context_compression_duration_seconds_sum{outcome="compressed"}[15m]))
  / clamp_min(sum(rate(uct8086_context_compression_duration_seconds_count{outcome="compressed"}[15m])), 1e-9)

# 平均摘要 token（成功压缩）
sum(rate(uct8086_context_compression_summary_tokens_total[1h]))
  / clamp_min(sum(rate(uct8086_context_compression_total{outcome="compressed"}[1h])), 1e-9)

# 前置层处理 outcome 分布 / 清理折叠速率 / 节省 token
sum by (outcome) (increase(uct8086_context_preprocess_total[1h]))
sum by (action) (rate(uct8086_context_preprocess_messages_total[15m]))
sum(rate(uct8086_context_preprocess_saved_tokens_total[1h]))
```

---

## 5. 基于 PostgreSQL 的 SQL 报表

> 仅统计已落库的真实行；表不存在或迁移未执行时查询会报错，请先按 [deployment.md](./deployment.md) 第 6 节执行对应 `migration_add_*.sql`。示例默认库名 `uct8086_ai`。

### 5.1 工具调用失败率、错误类型分布与耗时（`harness_tool_invocation`）

```sql
-- 最近 24 小时按工具汇总：调用量 / 成功 / 失败 / 拒绝取消 / 失败率 / 耗时
SELECT tool_name,
       category,
       COUNT(*)                                                        AS calls,
       SUM(status = 'SUCCEEDED')                                       AS succeeded,
       SUM(status = 'FAILED')                                          AS failed,
       SUM(status IN ('DENIED', 'REJECTED', 'CANCELLED'))              AS denied_or_cancelled,
       ROUND(SUM(status IN ('FAILED', 'DENIED', 'REJECTED', 'CANCELLED'))
             / NULLIF(COUNT(*), 0), 4)                                 AS non_success_rate,
       ROUND(AVG(duration_ms), 1)                                      AS avg_duration_ms,
       MAX(duration_ms)                                                AS max_duration_ms
FROM harness_tool_invocation
WHERE started_at >= NOW() - INTERVAL 24 HOUR
GROUP BY tool_name, category
ORDER BY calls DESC;
```

```sql
-- 错误类型分布（最近 7 天失败调用）
SELECT tool_name, error_type, COUNT(*) AS failures
FROM harness_tool_invocation
WHERE started_at >= NOW() - INTERVAL 7 DAY
  AND status = 'FAILED'
GROUP BY tool_name, error_type
ORDER BY failures DESC;
```

```sql
-- 工具重试情况（attempts > 1 表示发生过内部重试）
SELECT tool_name,
       SUM(attempts > 1)                                  AS retried_calls,
       ROUND(AVG(attempts), 2)                            AS avg_attempts,
       SUM(attempts > 1) / NULLIF(COUNT(*), 0)            AS retried_rate
FROM harness_tool_invocation
WHERE started_at >= NOW() - INTERVAL 24 HOUR
GROUP BY tool_name
ORDER BY retried_calls DESC;
```

```sql
-- 僵死 RUNNING 清理恢复行（cleanup 写入 FAILED/INTERNAL + 固定 result_text）
SELECT DATE(started_at) AS day, COUNT(*) AS stale_recovered
FROM harness_tool_invocation
WHERE error_type = 'INTERNAL'
  AND result_text LIKE 'stale RUNNING invocation recovered%'
GROUP BY DATE(started_at)
ORDER BY day DESC;
```

```sql
-- 某次请求/会话的工具调用明细（配合 Trace 排障）
SELECT id, tool_name, category, status, error_type, attempts, duration_ms,
       started_at, finished_at, LEFT(result_text, 200) AS result_preview
FROM harness_tool_invocation
WHERE session_id = ? OR request_id = ?
ORDER BY started_at DESC
LIMIT 100;
```

### 5.2 评测运行 / Trial 成功率与 pass@1（`eval_run` / `eval_trial`）

口径见 [evaluation.md](./evaluation.md) §7：case 级 `n = SCORED_PASS + SCORED_FAIL + LIMIT + ZEROED`，`c = SCORED_PASS`，`pass@1 = case 级 c/n 的宏平均`（`ERROR`/`UNSCORED`/`CANCELLED`/`EXCLUDED` 不计入分母）。

```sql
-- 最近 7 天每个 run 的 trial 状态分布与微平均通过率
SELECT run_id,
       COUNT(*)                                                        AS trials,
       SUM(verdict = 'SCORED_PASS')                                    AS passed,
       SUM(verdict = 'SCORED_FAIL')                                    AS failed,
       SUM(verdict = 'LIMIT')                                          AS limited,
       SUM(verdict = 'ZEROED')                                         AS zeroed,
       SUM(verdict = 'ERROR')                                          AS errors,
       SUM(verdict = 'UNSCORED')                                       AS unscored,
       ROUND(SUM(verdict = 'SCORED_PASS')
             / NULLIF(SUM(verdict IN ('SCORED_PASS', 'SCORED_FAIL', 'LIMIT', 'ZEROED')), 0),
             4)                                                         AS trial_pass_rate
FROM eval_trial
WHERE created_at >= NOW() - INTERVAL 7 DAY
GROUP BY run_id
ORDER BY run_id;
```

```sql
-- 最近 7 天 run 级 pass@1 宏平均（按 case 先算 c/n，再对 case 求平均）
SELECT r.id            AS run_id,
       r.suite_id,
       r.name,
       r.status,
       r.pass_count,
       r.fail_count,
       r.limit_count,
       r.zeroed_count,
       r.error_count,
       ROUND(AVG(CASE WHEN c.n > 0 THEN c.c / c.n END), 4) AS pass_at_1_macro
FROM eval_run r
JOIN (
    SELECT run_id,
           case_id,
           SUM(verdict = 'SCORED_PASS')                                   AS c,
           SUM(verdict IN ('SCORED_PASS', 'SCORED_FAIL', 'LIMIT', 'ZEROED')) AS n
    FROM eval_trial
    WHERE created_at >= NOW() - INTERVAL 7 DAY
    GROUP BY run_id, case_id
) c ON c.run_id = r.id
WHERE c.n > 0
GROUP BY r.id, r.suite_id, r.name, r.status,
         r.pass_count, r.fail_count, r.limit_count, r.zeroed_count, r.error_count
ORDER BY r.created_at DESC
LIMIT 20;
```

```sql
-- 按套件的 Trial verdict 分布 / 成功率（最近 30 天）
SELECT r.suite_id,
       COUNT(*)                                                              AS trials,
       SUM(t.verdict = 'SCORED_PASS')                                        AS passed,
       ROUND(SUM(t.verdict = 'SCORED_PASS') / NULLIF(COUNT(*), 0), 4)        AS trial_success_rate
FROM eval_trial t
JOIN eval_run r ON r.id = t.run_id
WHERE t.created_at >= NOW() - INTERVAL 30 DAY
GROUP BY r.suite_id
ORDER BY trials DESC;
```

```sql
-- Canary 最近 30 天结果与告警
SELECT suite_id,
       COUNT(*)                                      AS runs,
       SUM(gate_passed = 1)                          AS gate_passed_runs,
       SUM(gate_passed = 0)                          AS gate_failed_runs,
       SUM(alert_triggered = 1)                      AS alert_runs,
       ROUND(AVG(pass_at1), 4)                       AS avg_pass_at1
FROM eval_canary_event
WHERE created_at >= NOW() - INTERVAL 30 DAY
GROUP BY suite_id
ORDER BY runs DESC;
```

> 运行时完整 pass@1 / pass@k / pass^k / bootstrap CI 以 `eval_run.metrics_json` 与 `GET /api/eval/runs/{id}` 返回为准；SQL 的 `pass_at_1_macro` 是基于持久化 verdict 的重算口径，便于做跨 run 趋势报表。

### 5.3 成本报表（`cost_usage`）

```sql
-- 最近 30 天每日 token / 成本（CNY）
SELECT DATE(created_at)                 AS day,
       SUM(total_tokens)                AS total_tokens,
       SUM(input_tokens)                AS input_tokens,
       SUM(output_tokens)               AS output_tokens,
       ROUND(SUM(cost), 4)              AS cost_cny
FROM cost_usage
WHERE created_at >= NOW() - INTERVAL 30 DAY
GROUP BY DATE(created_at)
ORDER BY day DESC;
```

```sql
-- 最近 7 天 Top 用户 / Top 会话成本
SELECT user_id,
       COUNT(*)                         AS records,
       SUM(total_tokens)                AS total_tokens,
       ROUND(SUM(cost), 4)              AS cost_cny
FROM cost_usage
WHERE created_at >= NOW() - INTERVAL 7 DAY
GROUP BY user_id
ORDER BY cost_cny DESC
LIMIT 20;

SELECT user_id, session_id,
       SUM(total_tokens)                AS total_tokens,
       ROUND(SUM(cost), 4)              AS cost_cny
FROM cost_usage
WHERE created_at >= NOW() - INTERVAL 7 DAY
GROUP BY user_id, session_id
ORDER BY cost_cny DESC
LIMIT 20;
```

> 成本按配置的 `input-price-per-m` / `output-price-per-m` 与用量计算；成本硬限/熔断配置见 [configuration.md](./configuration.md)「成本配额 / 熔断」。`rag-rerank` / `rag-wiki-build` / `memory-*` 等伪会话也会出现在 `cost_usage` 中，可在报表中按 `session_id` 过滤。

### 5.4 Trace 排障入口（`harness_trace_event`）

- 每个 HTTP/Agent 请求在响应头返回/透传 `X-Trace-Id`（也可在请求头传入）；日志行带 `[traceId]`。
- 查询 API：
  - `GET /api/traces/{traceId}` — 该请求的完整 stage 事件链（`request.start/complete`、`query_rewrite`、`skill_route`、`memory_retrieve`、`rag_route/retrieve`、`llm_call`、`tool_call`、`approval`、`knowledge_*` 等）。
  - `GET /api/traces?sessionId=...` — 某会话的近期 trace。
- 常见 SQL 入口：

```sql
-- 最近 1 小时失败/限额请求
SELECT trace_id, user_id, session_id, stage, name, status, duration_ms, created_at
FROM harness_trace_event
WHERE created_at >= NOW() - INTERVAL 1 HOUR
  AND stage = 'request.complete'
  AND status = 'error'
ORDER BY created_at DESC
LIMIT 50;

-- 某 trace 的完整事件链
SELECT stage, name, status, duration_ms, attributes_json, created_at
FROM harness_trace_event
WHERE trace_id = ?
ORDER BY id;

-- 某 trace 相关工具日志（journal.request_id 优先为 traceId）
SELECT tool_name, status, error_type, attempts, duration_ms, result_text
FROM harness_tool_invocation
WHERE request_id = ?
ORDER BY started_at;
```

排障顺序建议：`/actuator/health` → Prometheus/`/actuator/metrics` 定位异常类别/工具 → `GET /api/traces/{traceId}` 或 `harness_trace_event` 看阶段与耗时 → `harness_tool_invocation` 看工具错误类型/尝试次数/脱敏结果 → 日志按 `[traceId]` / `[TOOL-CALL]` / `[AGENT-LIMIT]` / `[MODEL-RETRY]` / `[EVAL-CANARY]` 检索。

### 5.5 上下文压缩摘要与 Trace（`harness_session_summary` / `harness_trace_event`）

```sql
-- 最近 24 小时摘要版本：checkpoint / 估算 token / 来源消息数 / 模型 / prompt 版本 / 耗时
SELECT session_id, user_id, version, up_to_message_id, token_count,
       source_message_count, model, prompt_version, duration_ms, created_at
FROM harness_session_summary
WHERE created_at >= NOW() - INTERVAL 24 HOUR
ORDER BY created_at DESC
LIMIT 100;

-- 按模型 × prompt 版本看摘要规模与耗时（A/B 摘要 prompt 基础）
SELECT model, prompt_version, COUNT(*) AS versions,
       ROUND(AVG(duration_ms), 1) AS avg_duration_ms,
       ROUND(AVG(token_count), 1) AS avg_token_count,
       ROUND(AVG(source_message_count), 1) AS avg_source_messages
FROM harness_session_summary
GROUP BY model, prompt_version
ORDER BY versions DESC;

-- 某会话版本回放（与 GET /api/sessions/{id}/summaries 对齐）
SELECT version, up_to_message_id, summary_text, summary_json, pinned_facts_json,
       token_count, source_message_count, model, prompt_version, created_at
FROM harness_session_summary
WHERE user_id = ? AND session_id = ?
ORDER BY version DESC;

-- context_compress trace outcome / reason 分布（不包含原文/secret）
SELECT JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.outcome')) AS outcome,
       JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.reason'))  AS reason,
       COUNT(*) AS events
FROM harness_trace_event
WHERE stage = 'context_compress'
  AND created_at >= NOW() - INTERVAL 24 HOUR
GROUP BY outcome, reason
ORDER BY events DESC;

-- 前置层 trace（session.preprocess）清理/折叠/节省 token 统计
SELECT JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.outcome')) AS outcome,
       COUNT(*) AS events,
       SUM(CAST(JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.clearedCount')) AS SIGNED)) AS cleared,
       SUM(CAST(JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.foldedCount')) AS SIGNED)) AS folded,
       SUM(CAST(JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.savedTokens')) AS SIGNED)) AS saved_tokens
FROM harness_trace_event
WHERE stage = 'context_compress'
  AND name = 'session.preprocess'
  AND created_at >= NOW() - INTERVAL 24 HOUR
GROUP BY outcome
ORDER BY events DESC;

-- 请求完成事件关联 summary_version / usedSummary
SELECT trace_id, session_id, status,
       JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.usedSummary')) AS used_summary,
       JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.summaryVersion')) AS summary_version,
       JSON_UNQUOTE(JSON_EXTRACT(attributes_json, '$.contextCompressionOutcome')) AS compress_outcome,
       created_at
FROM harness_trace_event
WHERE stage = 'request.complete'
  AND created_at >= NOW() - INTERVAL 24 HOUR
ORDER BY created_at DESC
LIMIT 100;
```

---

## 6. 已知边界

- 本批次仅新增指标与文档，不包含 Grafana 看板、Alertmanager 规则或历史数据回填。
- `harness.tool.*`（P0 旧指标）与 `uct8086.tool.*`（P1 新指标）同时存在，旧指标保留兼容；新看板以 `uct8086.*` 为准。
- 指标为进程内 Micrometer 聚合（重启清零），长期趋势依赖 Prometheus 持久化；Prometheus 不可用时看 SQL 报表（持久化在 PostgreSQL，但工具/journal 表缺失时记录 best-effort 跳过）。
- Canary 的 `currentRunId` 与进程内监控仍是单实例视图；`uct8086.eval.canary.runs` 展示的是触发/监控结果计数，跨实例排障以 `eval_canary_event` 为准。
- 上下文压缩指标/`harness_session_summary` 依赖 `migration_add_context_summary_v1.sql` 已执行；表缺失/DB 异常时聊天与指标（failed）仍工作但无法落摘要；`skipped` 计数包含每次低于阈值的普通聊天评估（用于计算压缩触发率），实际压缩尝试看 `outcome=compressed|failed|validation_failed|lock_contended`。`token_count` 是 `TokenEstimator` 近似值，非 provider 真实 usage。
- 前置层指标不依赖新表/迁移；`uct8086.context.preprocess` 的 `skipped` 表示低于前置层阈值（不改写历史），不代表摘要压缩 skipped；`saved_tokens` 是候选历史消息的确定性估算差值，非 provider 真实 usage；前置层日志/trace 不打印原文或 secret，只记录数量/枚举/估算值。
- Secret `*_FILE` 只影响配置注入，不改变指标/trace 行为；日志只记录变量名与目标 key，不记录文件内容。
