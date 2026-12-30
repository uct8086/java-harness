# 会话上下文压缩（Context Compression / Rolling Summary）

> 相关文档：[架构总览](./architecture.md) · [配置手册](./configuration.md) · [对话理解](./conversation.md) ·
> [可观测性](./observability.md) · [评测体系](./evaluation.md) · [项目结构](./project-structure.md)

本文说明 `java-harness` 的会话上下文压缩实现：**原始消息是事实源，摘要是可重建、带版本与 checkpoints 的视图**；按 token 预算触发，先执行确定性的工具结果无损/低损**前置层**（清理/折叠），仍超预算时再滚动压缩最老的未归档消息并保留最近 K 条原始消息；压缩失败/超时/校验失败/DB 异常一律 fail-open，不阻塞聊天。

整体遵循腾讯云开发者《Agent上下文管理，90%的人第一步就做反了》的五层工程化治理思路：**能保留原文就保留，能剪除就不改写，能折叠就不摘要；摘要不是主力而是兜底；按 Prompt Cache 友好方式批量触发、不在低于阈值时逐轮改写前缀**。当前实现与文章五层的对照、差距见 §4.5。

---

## 1. 设计原则与边界

1. **原始消息是事实源，摘要只是视图**：`harness_message` 不修改、不删除，始终可回放/重建；摘要存独立表 `harness_session_summary`，按 `session_id + version` 递增保存，旧版本不覆盖，最新 active = `version` 最大。
2. **checkpoint 精确到消息 id**：每条摘要带 `up_to_message_id`（摘要覆盖到的最后一条原始消息 id）。增量压缩只处理 `id > up_to_message_id` 的未压缩旧消息。
3. **保留最近 K 条原始消息**：`keep-recent-messages`（默认 8，语义是**消息条数**，不是轮数；user/assistant 各算一条）永不归档。最近 K 条本身超过阈值时不会死循环，按保留 K 条 + 安全扫描上限处理（见 §4.4）。
4. **system prompt / 权限 / 安全规则 / 工具与技能描述不压缩**：摘要只以独立 `Conversation Summary` 区块注入；基础 system prompt、权限模式、安全指引、工具清单、Skills 目录、RAG 知识仍按原链路生成。结构化 `ConversationState`（`state_json` 的 slots/topicStack/pendingClarify）仍由对话理解链路原样维护，不被摘要替代；slots 会作为关键事实参与压缩校验。
5. **确定性优先 + 失败降级**：关键事实先由纯函数抽取，再让快速模型按固定 schema 写摘要，最后确定性校验；超时/异常/非法 JSON/schema 超限/关键事实丢失/锁争用/版本冲突/DB 异常都不推进 checkpoint、不覆盖旧摘要，聊天继续使用旧摘要或既有 `max-history-messages=10` 窗口。
6. **明确未做/近似**：Token 估算为确定性近似（非真实 tokenizer）；摘要只覆盖已归档旧消息；最近 K 条不压缩；未做真实生产长会话基准成本/延迟测量（仅提供评测套件与指标/SQL 基础）；未做多实例强一致事务（Redis 锁不可用时降级本地锁 + DB 唯一约束/乐观校验）。
7. **摘要前先做无损/低损前置层**：只对较早的 `role=TOOL` 工具结果做确定性清理/折叠；不改/删 `harness_message` 原始行；占位与折叠保留原消息 `#id`、工具名、`tool_call_id`、关键事实与可回查指针；不做基于模型/启发式的语义剪除（避免误删“我爸妈腿脚不好”这类隐性约束）。
8. **Prompt Cache 友好**：前置层只在接近阈值时批量触发，触发判断使用确定性**历史 token**（旧摘要 + 未归档原始消息，不含当前 query 与动态 system/RAG/记忆注入），低于阈值不改写历史；同一输入重复组装结果确定、稳定；历史改写不会每轮零碎发生。现有 legacy 滑动窗口与动态 system prompt 的边界见 §4.5。

---

## 2. 数据模型与迁移

### 2.1 `harness_session_summary`

迁移文件：`docker/mysql/init/migration_add_context_summary_v1.sql`（幂等 `CREATE TABLE IF NOT EXISTS`，已同步到 `docker/mysql/init/init.sql` 与 `docker/mysql/migrate.sh` 自动检测）。**已有宿主机 MySQL 需手工执行一次迁移脚本**；新库执行 `init.sql` 即可；bundled compose 的 `mysql-migrate` 会自动检测缺表并执行。

| 字段 | 说明 |
|---|---|
| `id` | 主键自增 |
| `session_id` / `user_id` | 会话与所属用户（所有读写按 `user_id + session_id` 隔离） |
| `version` | 同会话摘要版本，从 1 递增；`UNIQUE (session_id, version)`；最新 active = version 最大 |
| `up_to_message_id` | checkpoint：摘要覆盖到的最后一条原始消息 id |
| `summary_text` | 渲染后的摘要正文（注入用，含 Pinned critical facts；受 `summary-max-chars` 限制） |
| `summary_json` | 结构化 JSON：`goal/confirmedFacts/constraints/permissions/entities/decisions/toolResults/openQuestions/pinnedFacts` |
| `pinned_facts_json` | 关键事实数组 JSON（与 `summary_json.pinnedFacts` 同步，便于 API/回放/校验） |
| `token_count` | 摘要正文的估算 token 数（`TokenEstimator`） |
| `source_message_count` | 该摘要累计覆盖的原始消息数（滚动压缩时累加） |
| `model` / `prompt_version` | 摘要模型与 prompt 版本（A/B 与回放审计） |
| `duration_ms` | 本次压缩耗时 |
| `created_at` | 创建时间 |

索引：`UNIQUE uk_session_summary_session_version (session_id, version)`（同时满足 `(session_id, version)` 查询），`KEY idx_session_summary_user_session (user_id, session_id)`。原始 `harness_message` 表不改/不删。

### 2.2 持久化组件

- `SessionSummaryEntity` / `SessionSummaryMapper`（`persistence`，MyBatis-Plus `@Mapper`）
- `SessionSummaryService`（`core.context`）：`lookupLatest`（区分“无摘要”与“表缺失/DB 异常”）、`findLatestSafe`、`listVersionsSafe`、`saveVersion(candidate, expectedPrevVersion, expectedPrevUpTo)`（写入前重读最新 version/up_to 乐观校验 + 唯一键冲突处理；失败返回 `SaveResult`，不抛出）
- `ContextCompressionService`（`core.context`）：触发判断、归档段选择、关键事实抽取/脱敏/LLM/校验/版本写入、历史组装、手动重建、锁、trace/metrics/日志
- `ContextToolResultPreprocessor`（`core.context`）：确定性工具结果前置层（纯函数）；按 `role=TOOL` + 保护最近 K 条 + 字符阈值批量生成清理占位/折叠片段（含关键事实与回查指针），不改原始实体，可单测复现

---

## 3. 配置（`uct8086.ai.context-compression.*`）

`HarnessProperties.ContextCompression` 与 `application.yml` 已给默认值；环境变量名见 `application.yml`/`.env.example`（如 `CONTEXT_COMPRESSION_*`）。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 总开关；false 时完全保持原 `max-history-messages=10` 行为 |
| `model` | `deepseek-flash` | 摘要快速模型（`${CONTEXT_COMPRESSION_MODEL:deepseek-flash}`）；经 `ModelOptionResolver` 显式设置到请求 options，`temperature=0.0`。**禁止回退 Spring AI 内置默认 `gpt-5-mini` 或主慢模型**：配置为空或解析为库默认/主模型时压缩直接 `failed/model_unresolved`（不调用模型） |
| `context-window-tokens` | `64000` | 触发公式中的上下文窗口 |
| `trigger-ratio` | `0.7` | 触发比例（`0 < r <= 1`，非法值按 0.7） |
| `reserve-output-tokens` | `2048` | 预留输出 token（先于比例扣除） |
| `keep-recent-messages` | `8` | 最近保留的原始消息条数（消息数，不是轮数） |
| `summary-max-tokens` | `1024` | 摘要 LLM 最大输出 token（上限 4096） |
| `summary-max-chars` | `3000` | 渲染/注入的 `Conversation Summary` 区块最大字符数 |
| `timeout-ms` | `8000` | 摘要 LLM 调用超时（毫秒），超时降级 |
| `max-input-chars` | `12000` | 归档消息送摘要 LLM 的总字符上限（按消息数均分单条预算，至少 200 字符/条） |
| `min-archive-messages` | `2` | 一次归档段最少消息数（不足则本次不压） |
| `max-compress-rounds` | `2` | 单次请求最多压缩轮次（每轮压最老一段，可续压下一段） |
| `redact-enabled` | `true` | 归档消息/旧摘要/state slots/摘要输出是否过脱敏（PII/secret） |
| `key-fact-validation-enabled` | `true` | 是否校验确定性关键事实全部保留 |
| `key-fact-validation-ratio` | `1.0` | 非关键事实最低保留比例；`NUMBER/DATE/PERMISSION` 始终要求 100% |
| `max-key-facts` | `40` | 一次压缩抽取/校验的关键事实上限 |
| `lock-seconds` | `30` | 会话摘要压缩锁 TTL（Redis `SET NX PX`，RedisLockService 自动降级本地锁） |
| `max-pinned-facts` | `20` | 摘要 `pinnedFacts` 上限（超限视为 schema 校验失败） |
| `max-summary-items` | `20` | 摘要每个列表字段最大项数（schema 校验上限） |
| `max-summary-item-chars` | `400` | 摘要每个字符串/列表项最大字符数（schema 校验上限） |
| `history-scan-max-messages` | `500` | 每会话读取原始消息的安全上限（避免一次加载无限历史） |
| `llm-max-retries` | `0` | 摘要 LLM/校验失败后的重试次数（0 = 直接回退；>0 最多重试 N 次） |
| `cost-session` | `context-compression` | CostTracker 伪会话名 |
| `prompt-version` | `v1` | 写入摘要行与 trace 的 Prompt 版本（A/B 用） |
| `pre-layer-enabled` | `true` | 工具结果前置层总开关；false 时保持原摘要/legacy 行为 |
| `pre-layer-trigger-ratio` | `0.8` | 前置层触发比例（相对 `triggerTokens()`，`0 < r <= 1`，非法按 0.8）；只比较确定性历史 token（旧摘要 + 未归档消息，不含 query/system/RAG/记忆） |
| `pre-layer-min-tool-chars` | `400` | 可被前置层处理的工具结果最小字符数，过小保持原样避免抖动/膨胀 |
| `pre-layer-fold-max-chars` | `1200` | 折叠/截断后大工具结果的字符上限（含 header/facts/head/tail/footer） |
| `pre-layer-clear-window-messages` | `8` | 可归档区中最新 N 条消息为“近期区”：其中工具结果只折叠/截断；更早的工具结果替换为简短占位（清理） |
| `pre-layer-max-preserved-facts` | `8` | 占位/折叠中最多嵌入多少条确定性关键事实（数字/日期/权限等） |
| `pre-layer-placeholder-max-chars` | `600` | 清理占位的最大字符数（回查指针行优先保留） |

**触发公式（明确）**：

```text
triggerTokens = floor((contextWindowTokens - reserveOutputTokens) * triggerRatio)
estimatedContextTokens =
    estimate(systemPrompt 基础/注入后预算)
  + estimate(current resolved query)
  + (有旧摘要 ? summary.tokenCount（无则 estimate(summaryText)） : 0)
  + Σ estimateMessage(raw message)   // 所有未归档原始消息（id > checkpoint，受 history-scan 上限约束）
```

前置层触发（§4.5）：`preLayerTriggerTokens = floor(triggerTokens * preLayerTriggerRatio)`；`historyTokens = summaryTokens + Σ estimate(未归档原始消息)`，仅当 `pre-layer-enabled && historyTokens > preLayerTriggerTokens` 时批量处理。**主摘要触发**仍使用上面的完整公式（在应用前置层结果之后重新估算），当 `estimatedContextTokens > triggerTokens` 且存在超出最近 K 条的未归档旧消息时触发压缩；未超阈值不调用摘要 LLM（`context_compress` trace 记录 `skipped/below_threshold`）。

---

## 4. 触发、归档与压缩流程

### 4.1 每次对话（sync / stream）

`AgentEngine` 在保存当前用户消息之前调用 `ContextCompressionService.prepareContext(userId, sessionId, resolvedQuery, baseSystemPrompt)`：

1. 读取原始消息（按 `user_id + session_id`，最近 `history-scan-max-messages` 条）与最新摘要（`lookupLatest`）；表缺失/DB 异常 → warn + 本次失败降级（不调用 LLM，回退既有历史窗口）。
2. **工具结果前置层（§4.5，无损/低损）**：按阈值批量清理/折叠较早 `role=TOOL` 结果，生成仅用于本轮组装的副本；原始 `harness_message` 实体不改；任何异常 warn 并 fail-open 到原始消息。
3. 用前置层后的消息估算上下文 token（公式见 §3）。
4. 未超阈值：不压缩；若已有旧摘要仍使用 `摘要 + id > up_to 的最近原始消息` 组装，否则在无摘要且前置层未改变内容时回退 `max-history-messages=10`。
5. 超阈值但未归档消息数 `<= keep-recent-messages`：`skipped/no_archivable_messages`（不压缩）。
6. 超阈值且存在可归档旧消息：获取 session 级锁（`harness:session:summary:lock:{userId}:{sessionId}`，TTL `lock-seconds`；Redis 不可用由 `RedisLockService` warn 降级进程内锁）。锁被占用 → `lock_contended` 跳过，本次对话继续。最多 `max-compress-rounds` 轮：
   - 未归档消息 = `id > checkpoint`（已代入前置层副本）；候选归档段 = 未归档消息中排除最近 K 条后的最老部分；
   - 候选数 `< min-archive-messages` → `skipped/min_archive_not_met`；
   - 从候选最老端选取一段（至少 `min-archive-messages` 条，总字符受 `max-input-chars` 约束）→ 执行一次压缩（§4.2）；
   - 成功则更新 checkpoint/版本；若仍超阈值且还有可归档旧消息，进入下一轮（最多 `max-compress-rounds`）；失败立即停止并保留旧摘要；
   - 不会归档最近 K 条原始消息。
7. 组装历史：
   - 无摘要（压缩关闭/失败/尚无摘要）：若前置层改写了 legacy 窗口（最近 `max-history-messages` 条）中的工具结果，则直接返回该前置层窗口（`summary=null`、`usedSummary=false`）；否则保持既有 legacy `max-history-messages=10` 最近消息窗口行为；
   - 有摘要：加载 `id > up_to_message_id` 的原始消息；若未归档数 `> K`，在上下文估算仍不超过 `triggerTokens` 时全部注入（避免出现既未摘要又被丢弃的中间消息），否则只取最近 K 条（保留最近原始消息，剩余待下次压缩）。此规则保证“最近 K 条永不因压缩丢失”，也不会因单次未压完而无限循环；
   - `PromptAssembler.buildConversationSummarySection` 生成 `Conversation Summary` 区块（含 checkpoint `covers up to message #up_to`、version、结构化字段、pinned facts、回查提示），由 `AgentEngine` 追加到基础 system prompt 之后；基础 system prompt/安全规则/工具描述不被压缩；区块总长受 `summary-max-chars` 限制。
8. 当前用户消息仍先读历史再保存（注入历史不含当前轮）；当前 query 作为独立消息由 `AgentEngine` 追加，不进入前置层的处理范围。

### 4.2 单次压缩（`compressAndPersist`）

1. **确定性关键事实抽取**（`ContextKeyFactExtractor`，纯函数）：
   - 输入：脱敏/截断后的本次归档消息、旧摘要 `pinnedFacts` 与正文、`ConversationState.slots` 确认值；
   - 类型：`NUMBER`（数字+单位/百分比/金额/第 N 条）、`DATE`（日期/时间，带规范化 `yyyy-MM-dd`/`MM-dd` canonical）、`PERMISSION`（含权限/安全关键词的句子）、`CONSTRAINT`（口径/规则/定义/标准等句子）、`ID`（UUID/版本/订单号/长数字编号）、`PATH`（文件路径/artifact/tool/file 指针）、`SLOT`（结构化 state 的确认 slot 值）；
   - 按 `max-key-facts` 截断并按规范化值去重；**启发式边界**：纯正则/子句匹配而非语义理解，不含上述模式的描述性事实不会被强制校验。
2. **PII/secret 脱敏**（`ContextRedactor`，纯函数，参考 `EvalRedactor` 模式但位于 `core.context`，不强依赖 eval 包）：`EMAIL/PHONE/ID_CARD/BANK_CARD/SECRET/REDACTED/WECHAT/QQ`；保留业务数字（如 `12.5天`/`80元`/`50%`）。归档消息、旧摘要、state slots 在抽取/送模型前脱敏；摘要输出解析后再次脱敏；日志/trace 不打印原文或 secret。
3. **LLM 结构化摘要**：快速模型（`model` 显式、temperature=0、`summary-max-tokens`、`timeout-ms` 虚拟线程 Future 超时）；调用通过 `CostTracker` 记入伪会话 `context-compression`（不占主 Agent Loop 请求 token/cost 预算，但会进入 `cost_usage` 与用户累计成本/熔断额度；见 §9 风险）。
4. **固定 schema 严格解析**（`ContextSummaryParser`）：容忍 ```json 围栏/前后文字；要求根为 JSON object；字段类型严格；`max-summary-items`/`max-summary-item-chars` 上限；未知字段忽略、缺失列表视为空；全空摘要拒绝；`pinnedFacts` 超 `max-pinned-facts` 拒绝。错误码：`empty_response`/`invalid_json`/`invalid_field_type`/`schema_limit_exceeded`/`empty_summary`。
5. **摘要校验与关键事实保留校验**：`ContextKeyFactExtractor.validate` 把摘要正文 + 结构化 JSON + pinnedFacts 规范化后做包含匹配（日期用 canonical 等价，如 `2027年1月18号` ↔ `2027-01-18`；去空白/句读，保留小数点/百分号）。`NUMBER/DATE/PERMISSION` 任一丢失即失败；总体保留率须 ≥ `key-fact-validation-ratio`（默认 1.0 全部保留）。失败：可重试 `llm-max-retries` 次（0 次直接回退），**不推进 checkpoint、不覆盖旧摘要**，记录 `validation_failed`。
6. **版本与并发**：
   - 新版本 = 当前最新 version + 1；
   - 持有 session 锁期间完成压缩；写入 `SessionSummaryService.saveVersion` 时再次重读最新 version/up_to 做乐观校验，并且 DB 有 `UNIQUE(session_id, version)` 约束；若发现其他请求已推进（旧覆盖新）→ 不写入，返回 `lock_contended/version_conflict`；保留旧版本行。
   - 失败/超时/非法 JSON/DB 异常/锁争用/模型未解析均安全降级：本次对话继续（旧摘要或无摘要 → 既有历史窗口）。

### 4.3 摘要 schema 与渲染

```json
{
  "goal": "当前会话目标/主题或 null",
  "confirmedFacts": ["已确认事实（含数字/日期/口径）"],
  "constraints": ["约束/口径/限制"],
  "permissions": ["权限/安全规则/授权边界（原样保留）"],
  "entities": ["实体/对象/公司/部门/人名等"],
  "decisions": ["已达成的决策/结论"],
  "toolResults": [{"tool": "工具名", "summary": "结果摘要", "reference": "回查指针（消息#id/artifact/路径）"}],
  "openQuestions": ["未决问题/待澄清"],
  "pinnedFacts": ["必须精确保留的关键事实：数字+单位/日期/百分比/金额/编号/ID/版本/权限/安全约束/口径/slot"]
}
```

`summary_text` 由 `ContextSummaryRenderer.render` 渲染（`Goal`、`Pinned critical facts` 优先、`Confirmed facts`、`Constraints`、`Permissions`、`Entities`、`Decisions`、`Tool results`、`Open questions`），并按 `summary-max-chars` 截断。Prompt 注入区块示例：

```text
--- Conversation Summary (compressed; covers up to message #42; version v2) ---
Goal: ...
Pinned critical facts:
- 12.5天
...
Note: 以上摘要仅覆盖已归档的较早消息（至 message #42）；最近保留的原始消息仍完整在对话历史中。摘要外的精确细节请回查原始会话/事件，不要编造摘要中未出现的事实。
--- End Conversation Summary ---
```

`toolResults.reference` 用于“精确细节按指针回查原始事件/消息/artifact，不让模型猜”；原始消息与会话事件始终可回查。

### 4.4 Token 估算口径（`TokenEstimator`，确定性近似）

- CJK/汉字/假名/谚文/全角/CJK 标点约 **1.5 字符/token**：`ceil(cjkChars / 1.5)`；
- 其他字符（ASCII 字母/数字/标点/空格）约 **4 字符/token**：`ceil(otherChars / 4)`；
- 每条消息额外 **4 tokens** 角色/框架开销（`MESSAGE_OVERHEAD_TOKENS=4`）；
- 纯函数、无第三方 tokenizer 依赖；同一输入结果确定，便于触发/预算/测试复现。
- **近似边界**：与真实 provider tokenizer 存在误差（不同模型/语言/空格敏感度不同）；阈值与预算均按该近似口径计算，真实 usage 仍由 provider 返回并计入 AgentLoopGuard/CostTracker。最近 K 条本身超阈值时按保留 K 条处理（不会为压而丢最近消息/死循环），文档与测试覆盖该行为。

### 4.5 工具结果前置层（无损/低损）与五层治理对照

文章把成熟 Agent 的上下文治理拆成从无损到有损的五层，摘要只是最后兜底。当前实现映射与差距：

| 层级 | 文章原则 | 当前实现 | 状态 / 差距 |
|---|---|---|---|
| 1. 工具结果预算/外置 | 大体积工具输出存外部，主上下文只留预览/摘要/引用 | `ContextToolResultPreprocessor` 对较早的大工具结果做 **折叠/截断**（head+tail+关键事实+回查指针）；原始消息保留在 `harness_message #id`，不新增 DB 迁移/文件落盘 | 部分实现：回查指针指向 `harness_message #id` + `tool_call_id`，未做外部 artifact 落盘；单请求内工具循环的实时截断未接入 |
| 2. 噪声直接删除 / 确定性清理 | 低价值内容直接移除，不做摘要；已用完的工具结果可清理 | 更早的 `role=TOOL` 结果替换为简短占位（类似 `clear_tool_uses`，写明原消息 `#id`/工具名/`tool_call_id`）；占位保留关键事实与预览 | 部分实现：只做确定性工具结果清理；**未做**基于模型/启发式的“无关对话剪除”（避免误删隐性约束） |
| 3. API 层微压缩 / 剪除无关对话 | 通过服务端上下文编辑令牌移除前缀工具结果/跳过低价值对话 | 当前 provider/网关未提供可移植的上下文编辑接口 | 未做；文档明确列为后续项 |
| 4. 归档式摘要（滚动摘要） | 结构化滚动摘要，保留对话脉络与关键事实 | 既有 `harness_session_summary` 版本化滚动摘要（`up_to_message_id` checkpoint、固定 schema、关键事实校验、旧版本保留） | 已实现；本任务不推翻/不改表 |
| 5. 全量压缩兜底 + 熔断 | LLM 全量压缩最后兜底，连续失败应熔断 | 既有摘要失败/超时/非法 JSON/校验失败/锁争用/DB 异常 fail-open 回退旧摘要或 legacy 窗口；`max-compress-rounds` 限制单次轮次 | 已实现 fail-open；**未做**跨请求连续失败计数熔断器（当前只有单次轮次/锁/锁 TTL 约束） |

**前置层设计（`ContextToolResultPreprocessor`）**：

- **作用对象**：仅 `role=TOOL`（大小写不敏感）且位于“可归档前缀”的消息；最近 `keep-recent-messages` 条消息（消息数）受保护，`role=SYSTEM/USER/ASSISTANT` 一律不改；当前用户 query 由 `AgentEngine` 单独追加，不在历史列表；system prompt、权限/安全规则、工具与技能描述、结构化 `ConversationState` 均不进入前置层。
- **触发与批量**：`preLayerTriggerTokens = floor(triggerTokens() * pre-layer-trigger-ratio)`；`historyTokens = summaryTokens + Σ estimateMessage(未归档消息)`（**不含**当前 query、动态 system prompt/RAG/记忆，避免每轮查询长度/检索命中差异造成触发抖动）。仅当 `historyTokens > preLayerTriggerTokens` 时**一次批量**处理所有符合条件的工具结果；低于阈值直接不改写历史。
- **清理（CLEARED）**：在可归档区中，位于“最近 `pre-layer-clear-window-messages` 条消息”之外的较早工具结果且原内容长度 `>= pre-layer-min-tool-chars`，且生成占位更短时，替换为简短占位：

```text
[tool result cleared | tool=knowledge_search | tool_call_id=call_1 | msg #3 | original_chars=512 | pointer=harness_message #3]
re-read full original from harness_message #3 (or re-invoke tool knowledge_search) if needed.
preview:
- 年假12.5天。审批权限仅限部门经理。
key_facts:
- 审批权限仅限部门经理
- 2027年1月18号
- 12.5天
```

- **折叠/截断（FOLDED）**：仍在近期区（可归档区最新 `pre-layer-clear-window-messages` 条消息内）但字符数 `> pre-layer-fold-max-chars` 的大工具结果，折叠为受 `pre-layer-fold-max-chars` 限制的 head/tail 片段 + 关键事实 + 指针：

```text
[tool result folded | tool=read_file | tool_call_id=call_2 | msg #7 | original_chars=900 | pointer=harness_message #7]
head:
- <开头片段>
key_facts:
- 2026年12月31日前执行
- 80元
- 财务审批权限仅限财务经理
tail:
- <结尾片段>
[... folded/truncated; full original preserved in harness_message #7; re-read message #7 or re-call tool read_file if needed ...]
```

- **关键事实不丢**：占位/折叠通过 `ContextKeyFactExtractor` 确定性抽取 `NUMBER/DATE/PERMISSION/CONSTRAINT/ID/PATH` 等并按类型轮转保留（优先权限/约束/日期/数字），上限 `pre-layer-max-preserved-facts`；`key_facts` 采用逐行 `- ` 列表，避免行前缀污染权限句子。摘要链路随后仍会对“已脱敏/前置层后的归档文本”做一次关键事实抽取与校验。
- **脱敏与原文保护**：`redact-enabled=true` 时，派生出的 preview/head/tail/key_facts 先过 `ContextRedactor`（保留业务数字/日期），日志/trace 只记录数量与 token 估算、不打印原文/secret；`harness_message` 原始行与入参 `MessageEntity` 不被修改，返回的仅是用于本轮 prompt 组装的副本。
- **工具名与指针**：工具名从历史 assistant 消息的 `tool_calls_json` 按 `tool_call_id` 确定性解析（找不到时为 `unknown`，不影响回查）；占位/折叠始终带 `msg #id`、`tool_call_id`、`pointer=harness_message #id`，可按原消息 id 回查完整结果。现有工具执行链路评估：`DefaultToolExecutionService`/advisor 在单请求工具循环中没有把历史工具结果持久化到 `harness_message`，`ToolInvocationJournalService` 的 `harness_tool_invocation` 是审计/幂等用途（脱敏+截断），不作为 prompt 外置存储复用；因此前置层按任务约束不新增 DB 迁移/文件存储，使用原消息指针。
- **Prompt Cache / 确定性**：前置层是纯函数，无时间戳/随机数/共享状态；同一消息列表与配置重复组装得到完全相同的内容与统计；低于阈值不改写任何历史；触发后只产生确定性置换与批量清理/折叠，历史前缀不会因查询长度/RAG 命中差异而逐轮翻转。已知边界：(a) 未持久化“冻结的清理决策”，若不做持久化，随着历史增长，位于清理边界附近的消息可能从折叠变为占位（只在超阈值时发生，且同一原始输入确定）；(b) legacy 回退仍按 `max-history-messages` 滑动窗口（兼容旧行为）；(c) `AgentEngine` 的 memory/RAG 动态 content 追加在 system prompt 中，属于上下文压缩之外的前缀变化，后续可与静态前缀拆分。
- **异常 fail-open**：前置层计算/处理任一步异常都会被捕获、记录 `preLayerOutcome=failed` 并回退原始消息；不会因前置层异常阻断对话或破坏既有摘要/legacy 行为。

---

## 5. API（登录 + 会话归属校验）

沿用 sessions API 风格：未登录由 Spring Security 处理；未知会话或非本人会话统一返回 `404 {"error":"not_found",...}`（不泄露会话是否存在，与 knowledge/trace 一致）。重建失败返回明确 `400 {"error":"context_compression_failed","message":"..."}`，**旧摘要保持不变**。

### 5.1 `GET /api/sessions/{id}/summary`

返回最新摘要（无摘要时 `exists=false` 且 `version/text=null`）：

```json
{
  "sessionId": "s1",
  "exists": true,
  "version": 2,
  "upToMessageId": 42,
  "text": "Goal: ...",
  "structure": {"goal": "...", "confirmedFacts": ["..."], "...": []},
  "pinnedFacts": ["12.5天", "部门经理"],
  "tokenCount": 120,
  "sourceMessageCount": 30,
  "model": "deepseek-flash",
  "promptVersion": "v1",
  "durationMs": 850,
  "createdAt": "2026-01-02T03:04:05",
  "compressing": false,
  "rebuildable": true
}
```

`compressing` 表示当前 session 摘要锁被持有；`rebuildable` 表示压缩启用且会话有消息可重建。

### 5.2 `GET /api/sessions/{id}/summaries`

返回该会话全部摘要版本（newest first，最多 100 条）用于回放/审计。

### 5.3 `POST /api/sessions/{id}/summary/rebuild`

强制从原始消息重新生成摘要（不依赖旧摘要内容作为输入），创建新版本；可选 body `{"keepRecent": N}` 覆盖最近保留消息数（默认 `keep-recent-messages`）；`keepRecent` 为负 → 400；无可归档消息/压缩关闭/锁争用/LLM/校验/存储失败均返回明确错误且旧摘要不变。

```bash
curl -b cookies.txt -X POST http://localhost:9081/api/sessions/s1/summary/rebuild \
  -H 'Content-Type: application/json' -d '{"keepRecent":8}'
```

---

## 6. 可观测性

### 6.1 Trace（`harness_trace_event`，stage `context_compress`）

每次评估/压缩尝试记录一个 `context_compress` 事件（`name=session.summary`），**不包含原始消息/secret**：

| 字段 | 说明 |
|---|---|
| `outcome` | `compressed` / `skipped` / `failed` / `validation_failed` / `lock_contended` |
| `version` | 当前/新摘要版本（成功为新版本，失败/跳过为当前 active 版本） |
| `upToMessageId` / `from` / `to` | 当前 checkpoint / 压缩前 checkpoint / 压缩后 checkpoint（失败时 to=from，不推进） |
| `fromMessageId` | 本次归档段第一条消息 id（失败/成功尝试时） |
| `sourceCount` | 本次归档段消息数 |
| `tokenCount` | 新摘要估算 token 数（失败为 0） |
| `durationMs` | 本次压缩/评估耗时 |
| `model` | 实际摘要模型名（未解析为 null） |
| `promptVersion` | Prompt 版本 |
| `reason` | 机器可读原因：`below_threshold`/`no_archivable_messages`/`min_archive_not_met`/`lock_busy`/`version_conflict`/`model_unresolved`/`invalid_json`/`key_facts_missing:N`/`llm_timeout`/`store_unavailable` 等 |
| 额外（skipped/rebuild） | `estimatedTokens`/`triggerTokens`；手动重建带 `trigger=rebuild` |
| 前置层附加字段（`session.summary`） | 启用前置层时附带：`preLayerTriggered`、`preLayerOutcome`（`preprocessed|noop|skipped|failed|disabled`）、`preLayerReason`、`preLayerCleared`、`preLayerFolded`、`preLayerKeptTools`、`preLayerEligibleTools`、`preLayerBeforeTokens`、`preLayerAfterTokens`、`preLayerSavedTokens`、`preLayerTriggerTokens`、`preLayerDurationMs`；均为数量/布尔/枚举，不含原文/secret |

前置层触发时（包括 `noop`/`failed`）额外记录一个 `context_compress` 事件（`name=session.preprocess`，status `ok|skipped|error`），字段：`outcome`/`reason`/`triggered`/`triggerTokens`/`clearedCount`/`foldedCount`/`keptToolCount`/`eligibleToolCount`/`beforeTokens`/`afterTokens`/`savedTokens`/`durationMs`；低于阈值不改写历史时不单独记录该事件。

`request.complete` 额外关联 `usedSummary`（boolean）、`summaryVersion`（使用摘要时）与 `contextCompressionOutcome`；同一 trace 内可通过 `context_compress` 事件回放 summary_version 与压缩决策。

### 6.2 Metrics（`uct8086.context.compression*`）

| 指标 | 类型 | 标签 | 说明 |
|---|---|---|---|
| `uct8086.context.compression` | Counter | `outcome`, `model` | 压缩评估/尝试结果计数（outcome 归一化到 `compressed|skipped|failed|validation_failed|lock_contended`，未知值归 `unknown`；model 经安全 tag 截断/清洗，低基数） |
| `uct8086.context.compression.duration` | Timer | `outcome`, `model` | 压缩评估/尝试耗时 |
| `uct8086.context.compression.summary_tokens` | Counter | `outcome` | 成功压缩产出的摘要估算 token 数（tokenCount 累加） |
| `uct8086.context.preprocess` | Counter | `outcome` | 前置层评估结果：`preprocessed`/`noop`/`skipped`（低于阈值）/`failed`（异常 fail-open），未知归 `unknown` |
| `uct8086.context.preprocess.duration` | Timer | `outcome` | 前置层评估/处理耗时 |
| `uct8086.context.preprocess.messages` | Counter | `action` | 前置层实际转换的消息数：`cleared`（清理占位）/`folded`（折叠截断） |
| `uct8086.context.preprocess.saved_tokens` | Counter | `outcome` | 前置层节省的估算 token 数（仅 `savedTokens > 0` 时累加） |

`HarnessObservabilityMetrics` 写入为 best-effort（无 registry/异常安全 no-op）。PromQL/SQL 示例见 [observability.md](./observability.md)。

### 6.3 日志

`[CONTEXT-COMPRESS]` 记录 `userId`/`sessionId`/`version`/`upToMessageId`/`outcome`/`reason`/`sourceCount`/`tokenCount`/`durationMs`/`model`/`promptVersion`；不打印归档原文、摘要正文或 secret。低于阈值 `skipped/below_threshold` 为 DEBUG，压缩成功 INFO，失败/校验失败/锁争用 WARN。

`[CONTEXT-PREPROCESS]` 记录 `userId`/`sessionId`/`outcome`/`cleared`/`folded`/`keptTools`/`eligibleTools`/`beforeTokens`/`afterTokens`/`savedTokens`/`durationMs`；发生实际清理/折叠为 INFO，`noop`/低于阈值为 DEBUG，异常 fail-open 为 WARN（仅错误类型，不含原文/secret）。

---

## 7. 评测（长对话 / 上下文压缩）

- 套件：`src/main/resources/eval/suites/context-compression.yaml`（2 个多轮 case：早期给出数字/日期/权限口径，多轮填充后追问；断言输出保留 `12.5/2027/部门经理` 与 `80/财务经理`，并校验 trace `context_compress` 事件存在，outcome 允许 `compressed|skipped`）。
- 前置层说明：当前 eval harness 的 `input.turns` 只写入 user/assistant 轮次，无法确定性构造 `harness_message.role=TOOL` 历史，也不希望评测依赖真实工具副作用；因此未在 YAML 新增工具结果 case，前置层由 `ContextToolResultPreprocessorTest`/`ContextCompressionPreLayerTest` 单测覆盖，YAML 描述已同步说明。前置层只作用于 `role=TOOL`，对现有两个纯对话 case 不产生影响（需要时可设 `CONTEXT_COMPRESSION_PRE_LAYER_ENABLED=false` 做对照）。
- 默认 `context-window-tokens=64000` 下短套件可能只记录 `skipped`（不压缩）；要稳定触发压缩可在部署/评测环境通过环境变量或 `JAVA_OPTS -Duct8086.ai.context-compression.*` 降低窗口，例如：
  `CONTEXT_COMPRESSION_CONTEXT_WINDOW_TOKENS=1500 CONTEXT_COMPRESSION_KEEP_RECENT_MESSAGES=4 CONTEXT_COMPRESSION_MIN_ARCHIVE_MESSAGES=2`
  （未加入 P2-A `EvalRunOverrides`，因为压缩配置是进程级共享属性；并发隔离需后续设计，当前按部署/环境覆盖，文档明确此边界）。
- 评测指标建议（详见 [evaluation.md](./evaluation.md)）：
  - token/成本/P95（按 Trial 的 input/output tokens、cost、duration 与 Summary 表统计）；
  - **关键事实保留率**：对比确定性抽取期望事实与摘要 `summary_json/pinnedFacts/确认输出`；
  - **答案正确率**：长对话 case 的输出/LLM Judge/rubric；
  - **压缩前后回归**：同一 suite 在 `enabled=false` vs `enabled=true`（低窗口）下的 pass@1、tokens、cost 对比；
  - **summary_version 回放**：`GET /api/sessions/{id}/summaries` 与 `harness_trace_event(context_compress)` 对齐版本/checkpoint；
  - **A/B 摘要 prompt**：通过 `prompt-version` 标记两版 prompt/配置（修改 `SYSTEM_PROMPT_TEMPLATE` 或部署不同镜像/配置），对比事实保留率、答案正确率、压缩 token/延迟与成本；摘要行/trace/`durationMs` 均带 promptVersion 便于分组。
- 单测不依赖真实 LLM（mock ChatModel），覆盖 §8 所列场景。

---

## 8. 测试覆盖

- `TokenEstimatorTest`：中英混合口径、角色开销、确定性/单调性；
- `ContextKeyFactExtractorTest`：数字+单位/日期（含 canonical 等价）/权限/约束/ID/路径/slots、去重与上限、关键类型 100% 与比例校验；
- `ContextRedactorTest`：8 类 PII/secret 脱敏、业务数字保留、幂等；
- `ContextSummaryParserTest` / `PromptAssemblerSummaryTest`：严格 JSON/schema/长度/数量校验、渲染字段、pinned 优先、区块长度上限与提示；
- `ContextToolResultPreprocessorTest`：更早大工具结果清理占位、近期区大工具结果折叠（head/tail/关键事实/回查指针）、最近 K 条/非工具消息原样保留、原始实体不修改、脱敏（不输出 email/phone 但保留业务数字）、工具名解析/未知工具名、长度上限与确定性重复输出；
- `ContextCompressionPreLayerTest`：低于阈值不改写历史且重复组装稳定、超阈值批量清理/折叠并节省 token 后跳过摘要 LLM、最近 K/当前 query/system prompt/state slots 保留、占位指针与原始消息可回查、前置层异常 fail-open 回退既有摘要链路、超阈值仍需要摘要时前置层结果进入摘要 prompt 且关键事实校验通过、多用户/多会话隔离、前置层关闭恢复 legacy 行为；
- `ContextCompressionServiceTest`：低于阈值不调用 LLM、超阈值压最老段并保留最近 K、多轮/滚动增量合并、checkpoint/version、关键事实校验失败回退且不推进 checkpoint、非法 JSON/超时/LLM 异常、锁争用与释放恢复、乐观版本冲突、模型未解析拒绝回退、表/DB 异常降级、脱敏不进 prompt/summary/trace、state slots 纳入校验、system prompt/query 纳入触发估算、多用户/多会话隔离、重建新版本/keepRecent/失败保留旧摘要/禁用/锁/空历史；
- `SessionSummaryServiceTest`：实体映射、查询降级、乐观版本校验/唯一冲突/错误、版本列表与上限；
- `AgentEngineContextCompressionTest`：sync/stream 摘要区块注入与 summary 历史组装、无摘要/关闭/异常回退旧窗口、前置层无摘要历史可用且不注入摘要区块（保留 system prompt/安全规则/当前 query 与 `usedSummary=false`）、request.complete 关联 summaryVersion/usedSummary、区块长度上限；
- `HarnessControllerSummaryTest`：GET/列表/rebuild 权限归属/404/400、响应字段；
- `ContextSummarySqlTest`：迁移/init/migrate.sh 校验；
- `ContextCompressionSuiteTest`：长对话评测套件解析校验；
- `HarnessObservabilityMetricsTest`：压缩与前置层新指标 SimpleMeterRegistry 断言。

---

## 9. 风险、降级与未做项

- **Token 估算为近似**：触发/预算按 `TokenEstimator` 口径，真实 provider usage 可能不同；阈值需按实际模型调优。
- **摘要只覆盖已归档段**：未归档消息仍在 `harness_message`；若单次达到 `max-compress-rounds` 仍未压完，剩余旧消息留待下次（超预算时只注入最近 K 条，原始消息仍可回查）。
- **最近 K 条不压缩**：若最近 K 条本身超阈值不会继续压缩/丢失它们；可用 `keep-recent-messages`/窗口配置调整。
- **失败 fallback**：LLM 超时/非法 JSON/schema 超限/关键事实丢失/模型未解析/锁争用/版本冲突/表缺失/DB 异常均不推进 checkpoint、不覆盖旧摘要、不阻塞聊天；旧摘要或无摘要回退 `max-history-messages=10`。
- **system prompt/安全规则/工具技能描述不压缩**；结构化 state 不被摘要替代（slots 仅参与关键事实校验/提示）。
- **前置层边界**：只处理 `role=TOOL` 且超过字符阈值的较早消息；单请求内工具循环结果目前未写入 `harness_message`，因此该链路主要覆盖已持久化的工具结果与后续接入；不做“无关对话”语义剪枝/API 层微压缩（避免误删隐性约束）；未做外部文件 artifact 落盘、未持久化冻结清理决策（边界消息随历史增长可能从折叠升级为占位）、未做跨请求压缩失败熔断器；前置层节省的 token 是确定性近似估算，真实 provider usage 由实际请求决定。
- **Redis 不可用锁降级**：`RedisLockService` 退化为单实例本地锁（多副本互斥失效），写入仍由 `(session_id, version)` 唯一键 + 乐观版本校验兜底；同一用户/会话的压缩是低频后台调用，但仍建议生产保留 Redis 高可用。
- **成本归属**：压缩 LLM 调用记入 `cost_usage` 伪会话 `context-compression`，不占主 Agent Loop 单请求 token/cost 预算（不破坏 P0 限额语义），但会计入用户累计成本与熔断阈值；`pruning` 不额外收费（确定性抽取/校验/脱敏纯函数）。若需要严格计入主请求预算需后续扩展 `AgentLoopGuard`。
- **摘要质量依赖快速模型/prompt**：启发式关键事实校验可防止关键数字/日期/权限丢失，但不等价于语义正确性；通过 `prompt-version`、长对话评测与 A/B 持续回归。
- **未做**：真实长会话基准成本/P95 数据、自动摘要质量 LLM judge 指标、P2-A 运行级压缩配置覆盖、前端摘要管理页面、跨实例强一致事务、加密存储摘要（DB 访问控制与脱敏已实施）；外部工具结果 artifact 落盘、单请求内工具循环实时截断、基于模型/启发式的无关对话剪枝、API 层上下文编辑、跨请求连续失败熔断器、`EvalRunOverrides` 级前置层配置覆盖。
