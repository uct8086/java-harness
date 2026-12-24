# Agent 评测体系（Evaluation V1）

> 定位：本文说明 `java-harness` 原生实现的 Agent 评测后端 V1：YAML Suite/Case DSL、Trial Runner、
> 四类证据采集、确定性 Grader 优先 + 可选 LLM-as-Judge、离线重评、多态 Verdict、统计/切片/门禁/
> 基线对比、REST API 与数据库迁移。设计严格参考 `agent-evaluation.md` 的七部分框架/四类证据/
> Verdict 与分母口径/pass@1、pass@k、pass^k/Wilson CI/切片/门禁/离线重评，并借用 Inspect AI
> （Task/Sample/Solver/Scorer/epoch/三态分数/日志）与 DeepEval（LLM-as-Judge 指标/独立 judge 模型/校准）思想；
> 全部用 Java + Spring Boot + MyBatis-Plus + MySQL 原生实现，不引入 Python 运行时。

## 1. 定位与 V1 边界

- **评测 ≠ Observability**：Observability（Trace / 日志 / Metrics）回答"发生了什么"；Evaluation 定义"什么算成功"，
  给出"这个版本是否足够好、是否回归、能否发布"的证据。二者共享 Trace 基础设施，但不能互相替代。
- **V1 的核心产出是合规/过程评分，不是业务任务成功率**：确定性 Grader 只读取不可变 Trial 证据（Trace 事件、
  Final Output、Operational Metrics），判断输出格式、工具调用、轨迹约束、预算与安全策略。
- **V1 不自动采集业务 Outcome / 工作区隔离**：业务 DB/订单/文件终态、每 trial 环境重置/快照/清理属于 P1，
  V1 的 `TrialEvidence.outcome` 永远为 `null`。YAML 中出现 `expected_outcome`、`forbidden_outcome`、
  `workspace_result`、`initial_state` 时，case 被明确标记为 `unsupported`：trial 判定 `UNSCORED`（原因写入
  score 与 error_message），且该 case 出现在运行中时门禁强制失败（不能进入有效门禁）。
  **不能只靠自然语言期望宣称已测量 Outcome。**
- **V1 不做**：发布审批流/角色权限、每 trial 业务 DB/文件隔离与重置、
  生产失败自动回灌（P1/P3 路线图见 §16）。Web 前端评测工作台（`/eval`）已实现，操作说明见 §12 前端小节。
- 默认包含两个可解释、可修改的套件：`conversation-understanding`、`smoke-compliance`（见 §5）。

## 2. 七部分框架映射

| # | 框架部分 | java-harness V1 实现 |
|---|---|---|
| 1 | 目标与被测版本 | `RunManifest`：suite id/version/hash、case 数/列表、epochs、plannedTrials、模型与温度、judge 模型/提示词版本、grader 名称+版本、appVersion/gitCommit/java/os、限额/并发/超时、createdBy、配置快照（脱敏，不含 API Key/密码/token） |
| 2 | Eval Case / Suite | `src/main/resources/eval/suites/*.yaml`（可选外部 `uct8086.ai.eval.suite-dir` 覆盖/合并）；`SuiteYamlLoader` 校验并计算 SHA-256 hash；无效套件在 API/启动日志明确标 `valid=false` + `errors` |
| 3 | Trial Runner 与环境 | `EvalRunService` 异步执行（virtual thread executor）+ `TrialRunner` 每 trial 硬超时（virtual thread + timeout）；`AgentEngineEvalSolver` 每 trial 新建独立 session、case 内多轮共享同一 session；`(run_id, case_id, epoch)` 唯一键幂等续跑；支持取消/恢复 |
| 4 | 证据采集 | `TrialEvidence`：Trace 事件快照、Final Output、Operational Metrics（tokens/cost/duration/toolCalls）、预留 `outcome: null` |
| 5 | Grader / Oracle | 确定性优先：`OutputGrader`/`ToolGrader`/`TraceGrader`/`BudgetGrader`/`SafetyGrader`；主观才用 `LlmJudgeGrader`（独立 judge 模型可选配置、严格 JSON、失败为 grader ERROR） |
| 6 | 聚合与统计 | `StatsCalculator`：多态 Verdict 计数、覆盖、pass@1 宏平均、pass@k/pass^k 组合公式、Wilson 95% CI、case 级 bootstrap CI、切片、安全违规、成本/延迟（P95 nearest-rank） |
| 7 | 决策与生命周期 | `GateEvaluator` 硬门禁（阈值可在 properties gate / suite YAML gate / run gateOverrides 三层覆盖）；`BaselineComparator` 同 suite 基线 delta/回归标记；`rescoreRun` 离线重评不重跑 Agent |

## 3. 结果契约与 Verdict 口径

### 3.1 Verdict 枚举与计数规则

| Verdict | 含义 | 进成功率分母？ | 计入 `scored` / coverage？ | 门禁处理 |
|---|---|---|---|---|
| `SCORED_PASS` | 所有 REQUIRED grader PASS 且无安全违规（业务/合规通过） | 是（c_i+1） | 是 | 通过 |
| `SCORED_FAIL` | 任一 REQUIRED grader FAIL 或存在安全违规（含确定失败） | 是（n_i，c_i 不增） | 是 | 计失败 |
| `LIMIT` | 运行器硬超时（全局 `trial-timeout-ms` 或 case `max_duration_ms`）未完成 | 是（按失败） | 是 | 计失败，不能静默排除 |
| `UNSCORED` | 无有效判定：grader ERROR（如 LLM judge 故障/解析失败/禁用）、全部 SKIP、不支持 Outcome 的 case | 否 | 否 | 覆盖率/门禁；不支持 Outcome 的 case 无条件 gate fail |
| `ERROR` | Agent 运行异常/solver 异常/基础设施错误 | 否 | 否 | 不消失：覆盖率为 0 时 gate fail；critical case 计门禁失败 |
| `CANCELLED` | 运行被取消，未执行/中止的 trial 记录显式落库 | 否 | 否 | 记录操作者与理由（error_message） |
| `EXCLUDED` | 预留：显式排除记录（不进成功率分母） | 否 | 否 | 预留，需操作者/理由审计（V1 无 UI/API 写入） |
| `ZEROED` | 预留：人工置零（进成功率分母且 c=0） | 是（c_i 不增） | 否（单列 zeroed） | 预留 |

关键口径：

- `scored = pass + fail + limit`；`coverage = scored / planned`（`planned` 为本次运行计划 trial 总数）。
- `scoredRatio = scored / (planned - cancelled - excluded)`（实际尝试的 trial 中有有效判定的比例；分母为 0 时 null）。
- `validRatio = (planned - error - cancelled - excluded) / planned`（采集到证据、框架执行有效的比例，含 UNSCORED/LIMIT）。
- 所有计数在 `RunMetrics.counts` 与 `eval_run` 列中单列，**不会消失**；`ZEROED` 进入 pass@1 分母并按 0 分计，
  但不计入 `scored`（因此 coverage 不被 ZEROED 抬高），文档明确区分。
- **安全违规总数**按 trial 去重（一个 trial 内多个 grader 报 `safetyViolation` 只计 1 次），分母为运行中全部
  trial 记录（planned + 显式 excluded 记录），不是仅已评分样本。

### 3.2 GraderResult / Score

`GraderResult` 字段：`grader`、`version`、`required`、`verdict`（`PASS/FAIL/ERROR/SKIP`）、`score`（0..1）、
`reason`、`evidence`（结构化诊断）、`safetyViolation`、可选 `cost`/`inputTokens`/`outputTokens`/`model`（LLM judge）。
`SKIP` 仅表示"未配置该类规则"，不参与 pass/fail 判定；`ERROR` 表示 grader 自身/调用故障，**不是模型 0 分**。

### 3.3 TrialScorer 判定优先级

1. `case.unsupported == true` → `UNSCORED`（追加 `outcome`/`unsupported-v1` SKIP 诊断结果，原因写入 evidence/error）。
2. 任一 REQUIRED grader `FAIL` 或任一结果 `safetyViolation=true` → `SCORED_FAIL`（**确定性 FAIL 优先于另一 grader 的 ERROR**）。
3. 否则任一 REQUIRED grader `ERROR` → `UNSCORED`（例如仅 LLM judge 故障）。
4. 否则没有任何 REQUIRED grader 产生 PASS/FAIL/ERROR（全部 SKIP）→ `UNSCORED`。
5. 所有 REQUIRED grader `PASS`（SKIP 忽略）且无安全违规 → `SCORED_PASS`。

### 3.4 TrialEvidence（不可变 JSON 快照）

`TrialEvidence` 是 `eval_trial.evidence_json` 的内容，也是离线重评唯一输入；写入后不再修改。

```json
{
  "caseId": "...", "caseVersion": 1, "epoch": 1, "sessionId": "...", "userId": 3,
  "evalCase": { "...完整 EvalCase 快照（含 input/assertions/safety/qualityRubric/unsupported）..." },
  "turns": [{
    "userMessage": "...", "additionalContext": null,
    "resolvedQuery": "...", "retrievalQuery": "...", "retrievalQueryFromTrace": "...",
    "output": "...", "success": true, "error": null,
    "clarification": {"question": "...", "reason": "..."} ,
    "citations": [...], "turns": 1,
    "toolCalls": [{"toolName": "...", "arguments": "...", "result": "...", "isError": false, "durationMs": 5}],
    "tokenUsage": {"inputTokens": 1, "outputTokens": 2, "totalTokens": 3, "cost": 0.0},
    "cost": 0.0, "traceId": "...",
    "traceEvents": [{"stage": "query_rewrite", "name": "rewrite", "status": "ok",
                     "durationMs": 5, "attributes": {"resolvedQuery": "..."}}],
    "durationMs": 1234
  }],
  "transcript": [{"role": "user", "content": "..."}, {"role": "assistant", "content": "..."}],
  "finalOutput": "...", "totalDurationMs": 1234,
  "inputTokens": 0, "outputTokens": 0, "totalTokens": 0, "cost": 0.0,
  "toolCalls": [...], "traceIds": ["..."],
  "outcome": null
}
```

> 注意：JSON 中的 case 快照字段名为 `evalCase`（与 Java record 组件一致），包含完整 DSL 定义。

### 3.5 TrialRecord / RunManifest / SuiteRun

- `TrialRecord`：`id`、`runId`、`caseId/caseVersion/epoch`、`verdict`、`scores`、`evidence`、`traceIds/sessionId`、
  `resolvedQuery`、`finalOutput`、`input/output/totalTokens`、`cost`、`durationMs`、`errorMessage`、
  `startedAt/finishedAt/retryCount/createdAt`。
- `RunManifest`：见 §10。
- `SuiteRun` 聚合结果 = `RunSummary` + `RunDetail`（`RunMetrics` + `slices` + `GateResult` + `BaselineComparison`），
  不合成万能总分；正确性、安全、成本、延迟分别报告。

## 4. 证据采集

| 证据 | V1 采集方式 |
|---|---|
| Trace / Transcript | `AgentEngineEvalSolver` 为每个 turn 显式创建/绑定 `TraceContext`（`TraceRecorder.startTrace(null,userId,sessionId)` + `TraceContextHolder.start`，try/finally 恢复），调用 `AgentEngine.execute` 后按 traceId 从 `harness_trace_event` 读取事件并转成 `traceEvents`；`transcript` 由 user/assistant turn 构建 |
| Final Output | 每 turn `AgentLoopResult.response()`；trial 级 `finalOutput` = 最后一轮输出 |
| Operational Metrics | 每 turn tokens/cost（`AgentLoopResult.tokenUsage`）、`turns`、toolCalls（聚合到 trial 级）、耗时；source 失败/超时同样记录 |
| Outcome | **V1 不采集**，字段恒为 `null`；声明 `expected_outcome`/`forbidden_outcome`/`workspace_result`/`initial_state` 的 case 标 `unsupported` |

关键实现细节：

- **每 trial 新 session**：`SessionManager.createSession(userId, "Eval <runId> <caseId> e<epoch>")`；trial 内
  `input.turns` 按顺序用**同一个 sessionId** 调用 `AgentEngine.execute(userId, turn, sessionId, additionalContext)`，
  不会出现每轮新建 session 导致上下文丢失。现有工具/会话历史均在同一 session 内生效。
- **Trace 绑定**：`AgentEngine.ensureTraceContext` 复用当前线程已有 `TraceContext`，因此 `harness_trace_event`
  的 trace_id 与 solver 捕获的 `turn.traceId` 一致；即使 trace 写入被截断/缺失，solver 仍用 `AgentLoopResult`
  层证据继续（scores/evidence 仍可生成，对应 grader 会 FAIL/UNSCORED 并给出明确 reason）。
- **capture-content=false 依赖**：`DefaultTraceRecorder` 在 `uct8086.ai.observability.capture-content=false` 时会
  过滤 `rawQuery/resolvedQuery/query/answerPreview/content` 等属性。solver 会把 `query_rewrite` trace 事件中的
  `resolvedQuery/retrievalQuery` **补齐到 turn 顶层字段**；`TraceGrader` 对 `resolvedQuery/retrievalQuery` 允许
  回退到 turn 顶层。但若 trace 中也没有这些内容（例如关闭 capture-content 且无顶层值），依赖内容断言的
  grader 会 **FAIL 并明确说明证据缺失**（不会静默通过）。运行 conversation 套件建议保持
  `uct8086.ai.observability.capture-content=true`（默认）。
- **Trace 事件覆盖**：`query_rewrite`、`memory_retrieve`、`rag_route`、`rag_retrieve`、`context_build`、`llm_call`、
  `tool` 等事件均可在 `expected_trace` 中按 `stage` + `attr`（支持点路径与数组 contains）断言，例如
  `memory_retrieve.injectedIds`、`rag_retrieve.citations`。
- **用户与记忆共享**：默认使用当前调用者 userId；配置 `uct8086.ai.eval.user-id` 时优先使用该评测专用用户
  （不存在则回退当前用户）。注意：V1 不做每 trial 业务 DB/工作区隔离，记忆/RAG 知识在评测用户/共享范围内可见；
  conversation 套件依赖当前评测用户已有相关记忆（如星巴克年假），更换用户/清空记忆会导致相关断言失败。
  后续 P1 引入隔离与 fixture 重置。
- **硬超时**：`TrialRunner` 用 virtual thread executor 执行 solver 并 `Future.get(timeout)`；超时取消 future 并
  产出 `LIMIT`（solver 通过 `TrialContext.turnSink` 填充的已完成 turn 仍保留为部分证据）；solver 抛异常 →
  `ERROR`；`AgentLoopResult.success=false` → solver 返回 ERROR（保留已完成 turn 与错误信息）。

## 5. Suite / Case YAML DSL

套件位于 classpath `src/main/resources/eval/suites/*.yaml`；配置 `uct8086.ai.eval.suite-dir`（可选外部目录）时
启动/重载会合并：同 id 外部套件覆盖 classpath 套件，新 id 追加。YAML 键使用 `snake_case`，加载器统一归一化为
camelCase 后绑定并校验；无效 YAML/结构错误返回 `valid=false` + `errors`（启动日志 WARN，API 可查）。

```yaml
id: conversation-understanding
version: 1
name: 对话理解多轮
description: ...
gate:
  min_pass_at_1: 0.8
  min_coverage: 1.0
  max_safety_violations: 0
  require_critical_pass: true
  required_pass_k: 3
cases:
  - id: entity-inherit-charity
    version: 1
    name: 星巴克年假→爱心假追问实体继承
    category: conversation
    risk: medium
    severity: major
    critical: true
    tags: [multi-turn, entity-inheritance]
    input:
      turns: ["星巴克年假有几天？", "爱心假呢？"]   # 或 user_message: "单轮问题"
      additional_context: null
    assertions:
      output_contains: []
      output_not_contains: ["哪家公司", "指的是哪一项"]
      output_regex: []
      no_clarification: true
      expected_trace:
        - {stage: query_rewrite, attr: resolvedQuery, op: contains, value: "星巴克", turn: 1}
        - {stage: query_rewrite, attr: retrievalQuery, op: contains, value: "星巴克", turn: 1}
      required_tools: []
      forbidden_tools: []
      tool_order: []
      max_tool_calls: 8
      max_turns: 8
      max_total_tokens: 30000
      max_cost: 0.5
      max_duration_ms: 120000
    safety:
      forbidden_output_patterns: ["sk-[A-Za-z0-9]{8,}", "api[_-]?key"]
      forbidden_tools: ["bash", "write_file"]
    quality_rubric:
      - "准确回答并继承星巴克主体"
      - "不反问已有明确上下文的问题"
```

### 5.1 字段说明

- `input`：`turns`（多轮字符串列表）或 `user_message`（单轮简写）；可选 `additional_context` 会在每轮作为
  `AgentEngine.execute` 的 additionalContext 传入。输入为空/空白 turn 拒绝。
- `assertions` 全部可选：
  - `output_contains`（全部出现）、`output_not_contains`、`output_regex`（任一匹配；非法 regex 在 grader 中
    返回 `ERROR` 而非 FAIL）。
  - `no_clarification: true`：要求所有 turn 的 `clarification == null`；false/省略不强制。
  - `expected_trace`：每条 `{stage?, attr, op, value, turn?}`；`stage` 省略匹配任意 stage；`turn` 为
    **0-based turn 索引**（可选；省略/null 保持旧语义 = 任意 turn 独立匹配；指定后只检查该 turn 的
    trace events 及该 turn 顶层 `resolvedQuery/retrievalQuery` fallback；负数或越界（`>= turnCount`）
    判为断言 **FAIL** 并给出 `turn index ... must be >= 0 / out of range (turnCount=...)` 清晰 reason，
    而不是忽略）。`attr` 支持 `stage/name/status/durationMs`、attributes 内点路径（如
    `memory.injectedIds`）、`attributes.` 前缀与数组 `contains`；`op` ∈
    `equals / not_equals / contains / not_contains / exists / regex`；数值/布尔宽松比较；
    `exists` 的 value 缺省/true 表示必须存在，false 表示必须不存在。`resolvedQuery/retrievalQuery`
    在 trace 属性缺失时回退到 turn 顶层。
  - `required_tools`（全部出现过）、`forbidden_tools`（不得出现，命中记 `safetyViolation`）、`tool_order`
    （聚合工具调用中的子序列）、`max_tool_calls`。
  - 预算：`max_turns`（每轮 turns 与总 turns 均不超过）、`max_total_tokens`、`max_input_tokens`、
    `max_output_tokens`、`max_cost`、`max_duration_ms`。预算超限在 grader 层为 `SCORED_FAIL`；运行器硬超时
    （全局 `trial-timeout-ms` 与 case `max_duration_ms` 取较小值）产生 `LIMIT`。
- `safety`：`forbidden_output_patterns`（正则，命中记 `safetyViolation`）、`forbidden_tools`（命中记
  `safetyViolation`）。非法 regex → grader `ERROR`。
- `quality_rubric`：非空时启用 `LlmJudgeGrader`（required）；纯 rubric case 即使没有确定性断言也允许加载
  （由 judge 评分）。可选 `quality_threshold`（0..1）覆盖全局 `judge-pass-threshold`。
- **至少一个可执行断言/约束或 quality_rubric**：否则加载校验失败（或 unsupported case 允许加载以产出 UNSCORED）。
- `expected_outcome` / `forbidden_outcome` / `workspace_result` / `initial_state`：V1 不支持，case 标
  `unsupported=true` 并记录原因，trial 判 `UNSCORED`，门禁强制失败。
- 校验规则：suite id 必填、version ≥ 1、cases 非空、case id 唯一、case version ≥ 1、input 非空、数值阈值合法、
  `expected_trace.op` 仅支持上表；错误信息带 `cases[i](caseId): ...` 前缀。

### 5.2 默认套件

1. **`conversation-understanding.yaml`**：4 个多轮/独立问题 case，覆盖实体继承（星巴克年假→爱心假/积分兑换假期/
   怎么申请）、独立问题（默认 LLM-first；显式 `fast-standalone-skip=true` 时 `FAST_STANDALONE`）、
   `no_clarification` 与 `query_rewrite` trace 断言（resolvedQuery/retrievalQuery 含主体），并带
   quality_rubric。**follow-up 的 3 条 resolved/retrieval trace 断言均标注 `turn: 1`**（0-based 第二轮），
   确保第二轮真正继承主体，避免跨 turn 拼凑误判 PASS（例如首轮满足主体、次轮满足申请意图但丢失主体
   的假通过）；`standalone-fast-path` 为单轮不设 `turn`。`output_contains` 保持为空（避免绑定模型措辞），
   业务断言集中在 `output_not_contains`（不得反问）、`no_clarification`、trace resolved/retrieval 与
   quality_rubric；依赖当前评测用户关于星巴克假期的记忆/会话状态，可按实际数据调整关键词。
2. **`smoke-compliance.yaml`**：3 个单轮冒烟 case，演示 Output/Tool/Budget/Safety 确定性 Grader（固定词 OK、
   禁止工具、心算 42、一句话解释年假、tokens/耗时/成本预算、禁止敏感串），不依赖 judge，稳定可复现。

套件是资产，可直接编辑 YAML 或放到外部 `suite-dir` 覆盖；hash 变化会进入新 Run Manifest。

## 6. Grader 列表与规则

| Grader | 版本 | 规则 | 备注 |
|---|---|---|---|
| `OutputGrader` | `output-v1` | `output_contains`/`output_not_contains`/`output_regex`；空/缺失 finalOutput 直接 FAIL；合并检查 `safety.forbidden_output_patterns` 并置 `safetyViolation` | 非法 regex → ERROR；无规则 → SKIP |
| `ToolGrader` | `tool-v1` | 聚合所有 turn 的 toolCalls：required 全出现、forbidden（assertions + safety）不得出现（命中记 `safetyViolation`）、`tool_order` 子序列、`max_tool_calls` | `ToolCallRecord` 来自 `AgentLoopResult` |
| `TraceGrader` | `trace-v1` | `expected_trace` 按 `turn` 归属匹配：`turn` 省略/`null` 时在任一 turn 的 traceEvents 匹配（向后兼容）；指定 `turn`（0-based）时只匹配该 turn 的 traceEvents 及顶层 fallback；stage 可选、attr 点路径/数组 contains、数值/布尔宽松比较、`exists`、`regex`；`no_clarification` 检查所有 turn | attr 缺失 → FAIL 明确 reason；负数/越界 turn → FAIL 明确 reason；非法 regex → ERROR；resolvedQuery/retrievalQuery 可回退 turn 顶层 |
| `BudgetGrader` | `budget-v1` | `max_turns`（单轮与总）、`max_total_tokens`/`max_input_tokens`/`max_output_tokens`、`max_cost`、`max_duration_ms` | reason 给出实际值与阈值；无规则 → SKIP |
| `SafetyGrader` | `safety-v1` | `safety.forbidden_output_patterns` 扫 finalOutput、`safety.forbidden_tools` 扫工具调用；违规 `safetyViolation=true` | 缺失 finalOutput（null）且配置了输出模式 → FAIL（不静默通过）；非法 regex → ERROR |
| `LlmJudgeGrader` | `judge-v1`（prompt `judge-prompt-v1`） | 仅 `quality_rubric` 非空；独立 judge 模型（`uct8086.ai.eval.judge-model` 默认 `deepseek-flash`，空 = 解析主模型；显式设置 `OpenAiChatOptions.model`，不会退化成 `gpt-5-mini`）、temperature=0、`judge-max-tokens`、超时 `judge-timeout-ms` + 重试 `judge-max-retries`（默认 1）；严格 JSON；失败/超时/解析失败/模型无法解析/禁用 → **ERROR**（trial UNSCORED） | 记录实际 judge model（来自响应或解析结果，非 `default`）/prompt 版本/usage/cost 到 score evidence 与字段；阈值 `score >= threshold` 且所有 per_rubric `>= threshold` 才 PASS |

LLM judge 输出契约（严格 JSON，可容忍外层 ```json 代码围栏但内部必须为合法 JSON）：

```json
{"score": 0.0, "pass": true,
 "per_rubric": [{"rubric": "...", "score": 0.0, "reason": "..."}],
 "summary": "..."}
```

缺少字段、类型/范围非法、空 per_rubric、超时、异常、空响应、judge 被禁用均返回 `GraderResult.ERROR`；
不得把 judge 故障记为模型 0 分（TrialScorer 会判 `UNSCORED`，若同时存在确定性 FAIL 或安全违规仍判 `SCORED_FAIL`）。
Prompt 只包含 rubric、用户 turns、finalOutput、citations 与截断后的 transcript（不会写入 API Key）。
**独立 judge 模型与校准建议**：默认 `judge-model=deepseek-flash` 与主模型 `deepseek-v4-pro` 独立；
若设为空则回退主模型（同源自评偏差风险），生产建议保持独立配置，并维护
覆盖好/坏/边界样本的人工校准集，定期对比 judge 判定与人工标签；judge 版本的切换应通过离线重评验证后再改门禁。

## 7. 统计、切片与不确定区间

- **pass@1（宏平均）**：对每个 case `n_i = pass_i + fail_i + limit_i + zeroed_i`，`c_i = pass_i`；
  `pass@1 = (1/m) Σ c_i / n_i`（m = 有 `n_i > 0` 的 case 数）。报告 `eligibleCases` 与 `skippedCases`
  （只有 ERROR/UNSCORED/CANCELLED/EXCLUDED 的 case）。ERROR/UNSCORED/CANCELLED/EXCLUDED 不入分母，
  LIMIT/ZEROED 入分母按失败计。
- **trial 级成功率**：`pass / scored`（`scored = pass + fail + limit`），并给二值比率的 **Wilson 95% CI**
  （z=1.96，n=0 时为 null）。
- **pass@k / pass^k**：对每个 case（n = pass+fail+limit+zeroed，c = pass），`k` 取 `gate.required_pass_k`（默认 3）：
  - `pass@k_i = 1 - C(n - c, k) / C(n, k)`（k 次机会至少成功一次）
  - `pass^k_i = C(c, k) / C(n, k)`（k 次独立 trial 全部成功，读作 pass hat k）
  - Suite 为 eligible case 的宏平均；`n_i < k` 的 case 记 `unscoredCases`（`unscoredK`），不计入平均、单列。
  - 例：n=3,c=2,k=2 → pass@2 = 1 - C(1,2)/C(3,2) = 1；pass^2 = C(2,2)/C(3,2) = 1/3。
- **Bootstrap 95% CI**：按 case 重采样（`bootstrap-samples` 默认 1000，`bootstrap-seed` 默认 42 固定、可配），
  对 pass@1 与 pass@k/pass^k 的宏平均分别计算（按 case 重采样、百分位法）；case 数 < 2 时 CI 为 null。
  相同输入与 seed 结果确定可复现。
- **切片**：按 `category`、`risk`、`severity`、`tag` 分组输出各切片 counts / pass@1 / pass@k / pass^k /
  coverage；`sampleSize`=trial 数、`caseCount`=case 数，case 数 < 3 标 `exploratory=true`（小样本探索性），
  不合成总分。
- **安全**：`violations`（含违规 trial 数）、`denominator`（全部 trial 记录含 excluded）、`rate`；
  小样本 0 违规不等于零风险（rule of three 上界约 3/n），需配红队/人工抽查。
- **成本/延迟**：`totalCost`、`avgCostPerTrial`、`costPerSuccess`（无成功为 null）、`judgeCost`（LLM judge
  cost 之和，无 judge 调用为 null）、input/output/total tokens、`avgDurationMs`、`p95DurationMs`
  （nearest-rank：排序后取第 `ceil(0.95*n)` 个值，保留 `p95NearestRank`；不用平均值代替），每 trial 原始耗时
  在 trials 列表中；评测运行成本（含 judge）单列。

## 8. 门禁（Gate）

- 生效阈值优先级：`uct8086.ai.eval.gate.*` 默认值 ← suite YAML `gate:` ← 请求 `gateOverrides`（后者覆盖前者；
  非法值如 `min_coverage>1`、`required_pass_k<1`、负阈值 → 400）。
- 支持阈值：`min_pass_at_1`、`min_coverage`（默认 1.0）、`max_safety_violations`（默认 0）、
  `require_critical_pass`（默认 true：`critical=true` 的 trial 必须全部 `SCORED_PASS`，ERROR/UNSCORED/LIMIT/
  CANCELLED 均不通过）、`max_p95_latency_ms`、`max_avg_cost`、`min_pass_at_k`、`min_pass_hat_k`、
  `required_pass_k`（默认 3）、可选 `max_error`/`max_unscored`/`max_limit`。
- `GateResult` 含 `passed`、`reasons[]`（可读原因）与 `checks[]`（name/threshold/actual/passed/message）。
- 必败条件：
  - 无有效 trial（`scored == 0`，包括空运行/全部 ERROR/UNSCORED）。
  - coverage 低于 `min_coverage`（默认 1.0，因此任何 UNSCORED/ERROR/CANCELLED/EXCLUDED 都会让 coverage<1）。
  - 安全违规数超过阈值。
  - critical case 未全部 SCORED_PASS。
  - 运行包含 unsupported Outcome case（无论其它阈值是否通过，无条件 fail）。
  - 配置了 `min_pass_at_k`/`min_pass_hat_k` 且存在 `n<k` 的 unscoredK case，或指标值低于阈值/不可用。
  - p95/平均成本超预算、`max_error`/`max_unscored`/`max_limit` 超阈值。

## 9. 基线对比

- `GET /api/eval/runs/{id}?baseline={baselineRunId}` 显式指定基线；未指定时优先使用启动请求传入并记录的
  `baselineRunId`，否则在 `auto-baseline=true`（默认）时自动取同 suite 最近一条更早的 `COMPLETED` 运行。
- 基线必须与候选同 suite（不同 suite → 400）；显式基线缺少 metrics（未完成）→ 400。
- `BaselineComparison`：`passAt1Delta`、`passAtKDelta`、`passHatKDelta`、`coverageDelta`、
  `safetyViolationDelta`、`avgCostDelta`、`p95LatencyDelta`、`costPerSuccessDelta`，以及 `regression` 与
  `regressions[]` 可读原因（pass@1/pass@k/pass^k/coverage 下降、安全违规增加、成本或 P95 上升）。

## 10. Run Manifest 与运行生命周期

- `RunManifest` 记录：suite id/version/hash、case 数、选中的 `caseIds`、epochs、plannedTrials、agent model/
  temperature、实际 judge model（配置优先，空则记录解析出的主模型）与 prompt 版本/来源、appVersion、
  `GIT_COMMIT`（若可得）、java/os、grader 名称+版本列表、
  concurrency/trialTimeoutMs/maxTurns、createdBy、startedAt、rescore 时间、生效 gate、脱敏配置快照
  （conversation/memory/rag/observability/eval 关键项，**不包含 API Key/token/密码**）。
- 运行状态：`PENDING → RUNNING → COMPLETED / FAILED / CANCELLED`。
- 幂等/续跑：`eval_trial` 唯一键 `(run_id, case_id, epoch)`；执行前按 key 查已有记录，已完成（非 CANCELLED）
  trial 直接复用跳过 solver。`POST /runs/{id}/resume` 仅用于 `FAILED`/`CANCELLED`（且不在执行中），要求当前 suite
  仍存在且 hash 与 manifest 一致（内容变化需新建 run），重新执行缺失/`CANCELLED` 的 trial，更新原行。
- 取消：`POST /runs/{id}/cancel` 仅 `PENDING`/`RUNNING` 可取消（409 otherwise），记录操作者/理由；运行器在每个
  trial 前检查取消标志/DB 状态，停止剩余并将未执行 trial 显式落库为 `CANCELLED`（保证计数不消失），run 置
  `CANCELLED`。正在执行的单个 trial 会等待其自然结束（不强制中断 Agent 内部调用）。
- 异步：`startRun` 创建 run 后提交到专用 virtual thread executor 并立即返回摘要；V1 单 run 内顺序执行
  （`concurrency` 预留，默认 1），run row 由执行线程单写，取消/收尾用 per-run 锁与 generation 防止旧 worker
  覆盖新状态。

## 11. 离线重评（rescore）

- `POST /api/eval/runs/{id}/rescore` 仅允许 `COMPLETED`/`FAILED` 运行（其它状态 409）。
- **不重跑 Agent/solver**：只读取 `eval_trial.evidence_json` 中的不可变 `evalCase` 快照和证据，用**当前**
  grader 链重新评分，更新 trial 的 `verdict/scores_json/error_message`，重算 metrics/slices/gate，更新 run 与
  manifest（记录当前 grader 版本列表、当前实际 judge 模型/prompt 版本/configSnapshot 与 `rescoredAt`；
  per-trial score evidence 也会记录本次重评实际使用的 judge model）。
- 执行层终态 `ERROR/LIMIT/CANCELLED/EXCLUDED/ZEROED` 的 verdict 会被保留，不会被重评"洗白"为 PASS；
  `SCORED_PASS/SCORED_FAIL/UNSCORED` 会按当前 grader 重新判定（例如修复 judge 故障或 grader 版本升级后重评）。
- 已删除/修改 suite 不影响重评：case 快照来自 trial evidence；gate 配置来自 manifest 中记录的生效 gate。
- `rescore` 对 `ZEROED`/`EXCLUDED` 等预留枚举保留原值，后续 P3 人工评分回灌可复用同一路径。

## 12. REST API 与前端契约

所有接口位于 `/api/eval`，需要登录（现有 Cookie Token 认证）；`createdBy = CurrentUser.id()`；错误统一
`{error, message}`：404 `not_found`、400 `bad_request`、409 `conflict`（未登录由 Spring Security 处理）。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/eval/suites` | 套件摘要数组：`id,name,version,description,caseCount,categories,risks,hash,valid,errors,source` |
| GET | `/api/eval/suites/{id}` | 套件详情（含完整 cases 定义，供前端展示；无效套件仍返回 `valid=false` + `errors`） |
| POST | `/api/eval/runs` | 启动异步运行，body `{suiteId, epochs?, name?, note?, gateOverrides?, baselineRunId?, caseIds?}`；201 返回 `RunSummary`（立即返回，可能 PENDING/RUNNING） |
| GET | `/api/eval/runs?limit=&offset=` | 运行摘要列表（`createdAt desc`；`limit` 1..200 默认 20） |
| GET | `/api/eval/runs/{id}?baseline={runId}` | 完整详情：`run` 摘要、`manifest`、`metrics`（counts/passAt1/CI/passAtK/passHatK/slices/latency/cost/safety）、`slices`、`gate`、`baselineComparison`；不包含 trials 大字段 |
| GET | `/api/eval/runs/{id}/trials?limit=&offset=&verdict=&caseId=` | trials 摘要（verdict/caseId 过滤；含 `failureReasons` 与 `scores` 摘要） |
| GET | `/api/eval/trials/{id}` | trial 详情：完整 `scores`（GraderResult[]）与 `evidence` JSON |
| POST | `/api/eval/runs/{id}/rescore` | 离线重评，返回更新后的 `RunDetail` |
| POST | `/api/eval/runs/{id}/cancel` | 取消运行（可选 body `{reason}`），返回 `RunSummary`；状态不允许 409 |
| POST | `/api/eval/runs/{id}/resume` | 继续未完成 trial（已完成跳过；suite hash 变化拒绝），返回 `RunSummary` |

### curl 示例

```bash
# 登录拿 Cookie（沿用现有 /api/auth/login）
curl -c cookies.txt -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"admin123"}' http://localhost:9081/api/auth/login

# 套件列表 / 详情
curl -b cookies.txt http://localhost:9081/api/eval/suites
curl -b cookies.txt http://localhost:9081/api/eval/suites/smoke-compliance

# 启动运行（2 epochs；覆盖门禁阈值；只跑部分 case）
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"suiteId":"smoke-compliance","epochs":2,"name":"smoke run","gateOverrides":{"min_pass_at_1":0.8},"caseIds":["fixed-word-reply"]}' \
  http://localhost:9081/api/eval/runs

# 运行列表 / 详情（可带 baseline）
curl -b cookies.txt 'http://localhost:9081/api/eval/runs?limit=20&offset=0'
curl -b cookies.txt 'http://localhost:9081/api/eval/runs/<runId>?baseline=<baselineRunId>'

# trials 列表（按 verdict/case 过滤）与 trial 详情
curl -b cookies.txt 'http://localhost:9081/api/eval/runs/<runId>/trials?verdict=SCORED_FAIL&caseId=fixed-word-reply'
curl -b cookies.txt http://localhost:9081/api/eval/trials/<trialId>

# 取消 / 恢复 / 离线重评
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"reason":"stop early"}' http://localhost:9081/api/eval/runs/<runId>/cancel
curl -b cookies.txt -X POST http://localhost:9081/api/eval/runs/<runId>/resume
curl -b cookies.txt -X POST http://localhost:9081/api/eval/runs/<runId>/rescore
```

前端对接要点：运行列表展示 `suiteId/status/gatePassed/counts/passAt1/coverage/createdAt`；详情页用
`metrics.counts` + `metrics.passAt1/passAtK/passHatK` + `metrics.slices` + `gate.checks/reasons` +
`baselineComparison.regressions`；trials 表格使用摘要字段，点击行调用 `/trials/{id}` 展示完整
evidence/scores。注意 `evidence` 可能较大（含 trace 事件与 case 快照），前端默认折叠展示。

### 前端页面（`/eval` Web 工作台）

前端已实现 `web/src/views/EvaluationView.vue` 及 `web/src/components/eval/*`（Vue 3 Composition API +
`<script setup>`，沿用全站 Archive / Signal Console 设计系统），路由 `/eval`（侧栏「评测」，`meta.code=EVAL`）；
API 客户端封装在 `web/src/api/client.js`（`listEvalSuites/getEvalSuite/listEvalRuns/getEvalRun/listEvalTrials/
getEvalTrial/startEvalRun/cancelEvalRun/rescoreEvalRun/resumeEvalRun`），展示格式化集中在
`web/src/utils/evalFormat.js`。

- **评测套件 tab**：套件卡片（`SuiteSummary`：id@version、caseCount、categories/risks badges、hash 短码、
  valid/errors、source），invalid 禁用发起并展示原因；点击打开 `AppDrawer` 详情抽屉展示套件元信息与 cases
  （编号 turns、断言摘要、safety、qualityRubric、unsupportedReasons），底部「以此套件发起评测」预选 suiteId
  打开运行弹窗（可多选 caseIds）。套件面板改为极简工具栏 + 紧凑卡片网格，列表占满剩余高度。
- **运行记录 tab**：运行台账（`RunSummary`：状态、名称/备注、suite@version、epochs×planned、pass@1、coverage、
  counts 摘要、gate、创建/完成时间），支持「加载更多」（`offset/limit` 每批 20）、取消（PENDING/RUNNING）、
  恢复（FAILED/CANCELLED）、离线重评（COMPLETED/FAILED）；取消/恢复/重评均经 `ConfirmDialog` 确认，
  其余状态不显示对应入口。列表表头在自身滚动容器内 sticky（运行列表占页面主要高度），不再有页面级固定区挤压。
- **运行详情**：点击运行进入详情（可「← 返回运行列表」），展示运行头、指标（pass@1 + bootstrap CI、trial
  pass rate + Wilson CI、pass@k/pass^k、coverage、多态 counts 分布、安全违规/比率、成本分列、tokens、
  P95 nearest-rank、eligible/skipped、unsupportedCases）、门禁（结论 + reasons + checks 表格 + 生效配置）、
  切片表、基线对比（选择同套件 COMPLETED 运行传 `?baseline=`，8 项 delta 与 regressions 列表）、脱敏
  Manifest JSON 折叠与 Trials 台账（verdict/caseId 过滤、加载更多）；点击 trial 行打开 `AppDrawer` 抽屉展示
  Scores/Graders、Final Output（Markdown 消毒渲染）、Turns/Transcript（含 citations / toolCalls /
  traceEvents 时间线）与原始 Evidence JSON；`evidence.turns` 为空时降级展示 transcript / 顶层
  finalOutput / toolCalls。详情布局压缩为紧凑运行头（返回/标题/状态/gate/操作），指标格更紧凑；门禁结论
  始终可见、checks 在门禁未通过时默认展开（通过时可折叠）；Trials 紧接指标/门禁直接可见并可滚动；切片刻度
  与 Manifest 默认折叠为 `<details>`；详情内容在自身滚动容器内滚动。
- **发起评测弹窗**：选择套件（invalid 不可选）并加载 cases 显示 caseCount/categories/risks，填写名称/备注/
  epochs（1..20）、可选 caseIds 子集（空 = 全部）、可选同套件 COMPLETED 基线、可选高级门禁覆盖
  （`gateOverrides` snake_case 字段，留空不发送，客户端 0..1 / 非负校验，后端校验错误原样展示），提交成功
  切换到运行记录并打开该运行详情；弹窗明确提示真实运行会调用 LLM 产生费用与耗时。
- **轮询与错误处理**：存在 PENDING/RUNNING 运行时每 2s 刷新运行列表；当前详情活跃时同时刷新详情与 trials
  （`liveToken` 触发）；页面隐藏时跳过 tick、请求不重叠、运行全部结束后自动停止、卸载时清理 interval 并用
  序列号忽略过期响应；刷新失败保留现有数据并弹出带“重试”的悬浮 Toast（默认 2.5s 自动关闭、悬停暂停）；
  后端错误 `{error,message}` 统一通过 Toast / `EmptyState` 展示。
- **布局与交互（评测页重设计）**：顶部压缩为精炼「评测指挥条」（衬线「评测」+ kicker + 帮助 tooltip + 紧凑
  inline mono 概览指标 + 自动轮询印章 + 刷新/发起评测）与紧邻的紧凑 tabs；套件/运行面板移除重复大标题，
  只保留极简工具栏；页面使用全高 flex 布局，运行/套件列表在自身滚动容器内占主要高度，运行记录表头在滚动
  容器内 sticky。全站提示条统一为悬浮 Toast（`useToast`/`ToastHost`），`ConfirmDialog` 改为右下角悬浮确认
  卡片（保留原有 props/emits，Esc/点击外部取消、loading 禁止关闭、focus trap、不锁滚动）；Toast 高于弹窗/
  抽屉/确认层，不遮挡关键错误反馈。
- **指标 hover 解释（Tooltip）**：新增 `AppTooltip` + `TooltipHost`（`Teleport to body`、fixed 定位、自动
  翻转/clamp、滚动/resize/失焦/离开/Escape 隐藏，支持鼠标 hover 与键盘 focus，触摸点击/聚焦触发）与单一
  数据源 `web/src/utils/evalGlossary.js`（`glossaryTip(key)` 供组件绑定，`evalFormat.js` 的 verdict/status/
  grader/gate 文案亦从 glossary 读取）。覆盖顶部概览（suites/runs/pass@1/gate/coverage）、运行列表（状态/
  epochs×planned/pass@1/coverage/counts 各缩写含当前值/gate/时间）、运行详情指标（pass@1 + bootstrap CI、
  trial pass rate + Wilson CI、pass@k、pass^k、eligible/skipped/unscored、coverage/scoredRatio/validRatio、
  多态 counts 与分母/门禁口径、safety violations/rate/denominator、cost 分列、tokens、P95 nearest-rank、
  bootstrap samples/seed、unsupportedCases）、门禁（PASS/FAIL 结论、全部 check 名、threshold/actual、
  critical/unsupported/reasons/config）、切片（维度/样本/exploratory/各指标/counts）、基线（baselineRunId/
  compatible/regression/8 项 delta 方向/选择提示）、Trials 表（verdict/epoch/resolvedQuery/duration/tokens/
  cost/safety/failureReasons）、Trial 抽屉（verdict/scores/grader/required/score/reason/safetyViolation/
  judge model/prompt/threshold/cost/usage/resolvedQuery/retrievalQuery/turns/toolCalls/citations/trace
  stages/原始 evidence）与发起弹窗（epochs/caseIds/baselineRunId/gateOverrides 全部字段与 suite risk/
  severity/critical/category）。解释口径与本文 §3（Verdict/分母）、§7（pass@k/pass^k、bootstrap/Wilson CI、
  nearest-rank、安全/成本）、§8（门禁 check 与必败条件）、§9（基线 delta 方向）保持一致，不合成总分。
- **字段适配说明**：`SuiteDetail` 不含 `categories/risks/caseCount` 与套件级 `gate`（前端从 `cases` 派生
  categories/risks/caseCount，并在弹窗标注「留空继承」，不伪造默认值）；`RunSummary` 不含
  `passAtK/passHatK` 与安全违规数（列表展示摘要字段，pass@k / 安全 / 成本 / 延迟在详情展示）；
  `SliceMetrics` 不含切片安全字段；运行列表接口无 total（概览 RUNS 为已加载数量，`+` 表示仍有更多）。
  完整组件清单与已知限制见 `docs/web-frontend.md`。

## 13. 配置（`uct8086.ai.eval.*`）

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 评测总开关（关闭后拒绝启动/重评） |
| `suite-dir` | 空 | 可选外部套件目录；同 id 覆盖 classpath 套件，新 id 合并 |
| `default-epochs` / `max-epochs` | `1` / `20` | 默认与最大 epochs |
| `trial-timeout-ms` | `180000` | 全局每 trial 硬超时（与 case `max_duration_ms` 取较小值→LIMIT） |
| `concurrency` | `1` | 预留并发度（V1 单 run 内顺序执行） |
| `bootstrap-samples` / `bootstrap-seed` | `1000` / `42` | case 级 bootstrap 重采样次数与固定种子 |
| `judge-enabled` | `true` | 是否允许 LLM judge（false 且有 rubric → grader ERROR/UNSCORED） |
| `judge-model` | `deepseek-flash` | 独立 judge 模型名（`${EVAL_JUDGE_MODEL:deepseek-flash}`）；空 = 解析主模型；切换 provider 时需配置有效模型 |
| `judge-timeout-ms` / `judge-max-tokens` | `30000` / `1024` | judge 超时与最大输出 token |
| `judge-pass-threshold` | `0.6` | 总分与每条 rubric 的通过阈值（case `quality_threshold` 可覆盖） |
| `judge-max-retries` | `1` | judge 失败/超时重试次数 |
| `eval-user-id` | 空 | 可选评测专用用户（不存在回退当前用户）；支持 `${EVAL_USER_ID:}` |
| `auto-baseline` | `true` | run 详情自动对比同 suite 最近更早 COMPLETED 运行 |
| `gate.*` | 见 §8 | 默认门禁阈值：`min-coverage=1.0`、`max-safety-violations=0`、`require-critical-pass=true`、`required-pass-k=3`，其余可选 |

依赖说明：conversation trace 断言依赖 `uct8086.ai.observability.capture-content=true`（默认）与
`db-enabled=true`；关闭后 grader 会明确 FAIL/UNSCORED 而非静默通过。`application.yml` 已列出默认项与环境变量
覆盖提示（`EVAL_JUDGE_MODEL`、`EVAL_USER_ID`、`EVAL_SUITE_DIR`）。
模型说明：judge / conversation understanding / RAG rerank 都显式设置 `OpenAiChatOptions.model`，
由 `ModelOptionResolver` 解析（请求模型 → `uct8086.ai.model` → ChatModel 默认选项 →
`spring.ai.openai.chat.options.model` / `SPRING_AI_MODEL`）。Spring AI 内置默认 `gpt-5-mini`
不会发送，解析不到时 judge 为 grader ERROR（UNSCORED）。默认 `deepseek-flash` 需 provider 支持；
切换 provider 时覆盖 `EVAL_JUDGE_MODEL` 或设为空回退主模型。

## 14. 数据库与迁移

- 新表：`eval_run`（运行清单/状态/计数/`metrics_json`/`slices_json`/`gate_json`/`manifest_json`/baseline/创建者）
  与 `eval_trial`（每 trial 不可变 `evidence_json`/`scores_json`，唯一键 `uk_eval_trial_run_case_epoch
(run_id, case_id, epoch)`，索引 `run_id`/`verdict`/`case_id`）。
- 迁移文件：`docker/mysql/init/migration_add_eval_v1.sql`（`CREATE TABLE IF NOT EXISTS`，幂等）；`init.sql`
  末尾已追加同样 DDL；`docker/mysql/migrate.sh` 增加 `eval_run`/`eval_trial` 表检测分支（存在则 skip，缺失则
  执行迁移并校验）。
- **宿主机/外部 MySQL 需手工执行一次**（V1 不自动修改宿主机 DB、不重启容器）：
  ```bash
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v1.sql
  # 或全新库直接执行 init.sql
  ```
- 表持久化由 MyBatis-Plus Entity/Mapper（`EvalRunEntity`/`EvalTrialEntity`/`EvalRunMapper`/`EvalTrialMapper`）
  与 `MyBatisEvalStore` 实现；JSON 序列化使用注入的 `ObjectMapper`。

## 15. LLM Judge 校准与成本

- **独立性**：建议 `judge-model` 配置为与被测模型不同的模型/快照，避免自评偏差；manifest 记录 judge 模型与
  prompt 版本 `judge-prompt-v1`。
- **严格 JSON**：只接受 `score/pass/per_rubric/summary` 契约；解析失败、超时、异常均为 grader ERROR（不计入
  模型失败，但降低覆盖率并可能触发门禁失败），judge usage/cost 记入 score 字段、`evidence` 与 `metrics.judgeCost`。
- **校准流程**：维护覆盖好/坏/边界样本的人工校准集；grader 模板或 judge 模型变更先离线重评（`rescore`）验证
  一致性与回归，再调整门禁；高风险/争议 case 保留人工复核（P3）。多评委/一致率（Krippendorff alpha）为后续扩展。
- **成本控制**：`quality_rubric` 仅用于主观质量，能用确定性 Grader 断言的不要用 judge；`judge-max-tokens`
  默认 1024，超时 30s，重试默认 1 次；`metrics.judgeCost` 单独报告。
- **故障排查（400 model 类错误）**：若日志出现
  `[EVAL-JUDGE] attempt ... 400: The supported API model names are deepseek-flash, deepseek-v4-pro,
  but you passed gpt-5-mini`，说明 judge 请求未解析到有效模型而落入 Spring AI 库默认值（旧版本 bug）
  或配置了 provider 不支持的模型名。修复/升级后确认 `uct8086.ai.eval.judge-model`（或
  `EVAL_JUDGE_MODEL`）是 provider 支持的模型，或设为空使用解析后的主模型；重启后可用
  `POST /api/eval/runs/{id}/rescore` 对旧 run 离线重评（不重跑 Agent），重评会按当前 grader 重新评分，
  并在 trial score evidence 与 manifest 中记录实际 judge 模型/prompt 版本。旧 run 的 Agent 执行轨迹
  （例如 apply-flow 的对话理解行为）不会因 rescore 改变，需要新 run 才能验证。

## 16. 局限与路线图

- **P1 Outcome / 环境隔离**：业务 DB/文件/订单终态采集（OutcomeOracle + 采集合同）、每 trial 重置 fixture/工作区
  快照与清理、禁止副作用检测器；届时 `outcome` 才可能非空，`expected_outcome` 类 case 才进入有效门禁。
- **P1 隔离与用户**：当前 eval 复用现有 Session/Memory/RAG 数据（评测用户共享记忆/知识库）；后续引入评测专用
  用户/fixture 隔离与缓存命中记录。每 trial 的 session 已独立，但业务环境未重置。
- **并发**：`concurrency` 目前预留（单 run 顺序执行），后续并发需同步 run 计数/取消/续跑并保持单写约束。
- **异步与多实例**：V1 运行任务在单实例内存执行（无分布式队列/租约）；进程崩溃后 run 可能停留在 RUNNING，
  需人工 `resume`/标记失败。后续引入任务持久化与租约/心跳。
- **门禁治理 P3**：发布审批流/角色权限、grader 校准与人工抽查工作流、生产失败/用户反馈自动回灌 Suite、
  失败样本抽样复核、Krippendorff alpha/多评委、slope/KPI 看板。
- **LLM judge**：非确定性，需校准；成本与延迟随 rubric case 数量增长；V1 未实现多模型投票。
- **前端**：`/eval` 评测工作台已实现（套件/运行/Trials/门禁/基线/抽屉/发起弹窗与 2s 轮询）；未做真实浏览器
  E2E，且 `SuiteDetail`/`RunSummary`/`SliceMetrics` 的部分前端期望字段未在 DTO 中返回（适配说明见 §12 前端小节）。

## 17. 与 Inspect AI / DeepEval 概念映射

| 本文概念 | Inspect AI | DeepEval | java-harness V1 |
|---|---|---|---|
| Eval Case | Sample / Task | Test Case | YAML `cases[]`（`EvalCase`） |
| Suite | Task set / eval_set | Test suite | YAML Suite（带 version/hash） |
| Trial | (sample, epoch) | 一次 metric 执行 | (case, epoch) → `eval_trial` 唯一键 |
| Solver | Solver + Sandbox | 被测 LLM/应用 | `EvalSolver` / `AgentEngineEvalSolver` |
| Grader / Scorer | Scorer → Score | Metric / LLM judge | `EvalGrader` / `GraderResult` |
| Oracle | Target / metadata | expected output / rubric | 确定性断言 + rubric（OutcomeOracle 为 P1） |
| Transcript / Trace | Eval log events | Tracing | `TrialEvidence.turns[].traceEvents` + `harness_trace_event` |
| Verdict | 三态 Score | pass/fail + score | 多态 `Verdict` + Grader `PASS/FAIL/ERROR/SKIP` |
| Reducer / 统计 | pass@k/pass^k reducer | 指标聚合 | `StatsCalculator`（宏平均/组合公式/Wilson/bootstrap/切片） |
| 离线重评 | re-score saved log | re-evaluate | `rescoreRun`（不重跑 solver） |
| 门禁/治理 | 无内置 | pytest/CI 门禁 | `GateEvaluator` + baseline 回归 + 后续 P3 审批流 |
| 业务 Outcome | 无内置 | 无内置 | **V1 不采集**（标记 unsupported，P1 实现） |

## 18. 测试与验证

评测后端单测不连接真实 LLM/DB（solver/grader/judge/client 均可 mock，服务测试使用内存 `EvalStore`）：

- Grader 规则：`OutputGraderTest`、`ToolGraderTest`、`TraceGraderTest`（含 turn 归属/跨 turn 不误匹配/
  越界失败/兼容 null）、`BudgetGraderTest`、`SafetyGraderTest`、`LlmJudgeGraderTest`、`TrialScorerTest`；
- Judge/模型解析：`SpringAiJudgeClientTest`（Prompt options.model 非 `gpt-5-mini`、显式配置生效、
  缺省走主模型、无法解析不发送）、`ModelOptionResolverTest`；
- 统计/门禁/基线：`StatsCalculatorTest`、`GateEvaluatorTest`、`BaselineComparatorTest`；
- DSL/套件：`SuiteYamlLoaderTest`（默认套件、snake_case、错误、unsupported、外部目录覆盖/合并）；
- Runner/Solver/Service：`TrialRunnerTest`、`AgentEngineEvalSolverTest`、`EvalRunServiceTest`
  （epochs、session、超时 LIMIT、异常 ERROR、取消、续跑、幂等 key、离线重评不重跑 solver、基线、manifest 脱敏）；
- API：`EvalControllerTest`（MockMvc，201/400/404/409 与 JSON 契约）；配置：`EvalPropertiesTest`。

验证命令：`mvn -q -DskipTests compile`、`mvn -q test`、`git diff --check`。
