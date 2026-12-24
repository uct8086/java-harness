# 对话理解层（Conversation Understanding）

多轮对话进入 `AgentEngine` 前，统一由 `uct8086.ai.core.conversation.understanding` 包完成
**规范化 → 独立问题快路径 → LLM 结构化理解 → 校验 → 状态合并 → 失败宽松透传**。
它替代了旧的规则补丁方案（已删除 `RuleBasedRewriter` / `LlmBasedRewriter` /
`HybridQueryRewriter` / `QueryRewriter`）：主代码中不再存在任何假期类型、公司名单、
业务意图词表或 `公司` 模板硬编码。

## 1. 设计原则

1. **LLM 主理解，规则只做语法预处理**：规则层只做 Unicode NFKC、标点/空白规范化与
   领域无关的会话依赖信号检测；不包含任何业务词表。
2. **槽位/主体/意图自由化**：`slots` 为任意 `key/value`（约定 key：`subject`、`asked`，
   但不是白名单）；`topic` / `intent` 为自由短标签。未知公司/部门/假期/报销类型照常保留。
3. **Fail-open（失败宽松透传）**：LLM 超时/异常/非法 JSON/校验失败/低置信时，
   保留规范化后的原问题 + 上一轮状态，绝不生成规则型 `pendingClarify`。
4. **只在真正无法理解时澄清**：只有无 state、无历史且输入是纯指代（如 `它呢？`）时，
   才允许采用 LLM 高置信的 `pendingClarify`；其它情况一律清空澄清并继续回答。
5. **单一入口、可替换实现**：`ConversationUnderstandingService` 统一收口；
   `QueryRewriteService` 作为兼容 adapter 返回 `QueryRewriteResult`，不影响
   AgentEngine / Memory / RAG 的其余接口。

## 2. 架构

```text
AgentEngine.resolveQuery
  └─ QueryRewriteService.rewriteAndPersist(userId, sessionId, rawQuery)
        ├─ ConversationStateService.getState(...)       // state_json / Redis
        ├─ SessionManager.getMessages(...)              // 当前轮之前的历史
        └─ ConversationUnderstandingService.understand(UnderstandRequest)
              ├─ QueryNormalizer                        // NFKC / 标点 / 空白 / 首尾标点
              ├─ FastPathPolicy                         // 无 state + 无历史 + 无依赖信号
              │     └─ FAST_STANDALONE（不调 LLM）
              ├─ LlmConversationUnderstander            // 结构化 JSON + 独立短超时
              │     ├─ 虚拟线程 + Future.get(timeoutMs)
              │     └─ Jackson 解析 + 容忍 ```json 围栏/前后文字
              ├─ UnderstandingValidator                 // 长度/槽位/保留字段/置信度/澄清校验
              ├─ ConversationStateMerger                // previous + patch → new state（纯函数）
              └─ 失败/低置信/非法 → PASSTHROUGH
        └─ ConversationStateService.saveState(...)
  → QueryRewriteResult {
        resolvedQuery,          // 回答 prompt 使用（rawQuery 仍原样入库）
        retrievalQuery,         // Memory / RAG 检索使用（必要时自动补 subject）
        state, rewritten, source, confidence, degraded, errorReason, model
    }
```

`UnderstandingResult` 的 `source` 枚举：

| source | 含义 |
|---|---|
| `LLM` | LLM 结构化理解通过校验且 `confidence ≥ confidence-threshold`，已应用 patch |
| `FAST_STANDALONE` | 无 state、无历史、无会话依赖信号，直接返回规范化 query，不调用 LLM |
| `PASSTHROUGH` | 关闭/超时/异常/非法 JSON/校验失败/低置信，仅规范化并保留上一轮状态 |

## 3. 规范化与规则边界

`QueryNormalizer`（纯函数，无业务词表）：

- Unicode NFKC（全角字母/数字/符号归一）；
- 全角/半角标点统一：`？?！!。.~～,，、;；:` → `? ! . ~ , , ; :`；
- 连续空白折叠；
- 去掉首尾空白与标点。

`rawQuery` 永远原样保留给数据库历史、日志与 trace；`resolvedQuery` 使用规范化/补全结果。
因此 `星巴克年假有几天？` 的规范化结果是 `星巴克年假有几天`，历史接口仍保存原始问句。

**Fast path**（`fast-standalone-skip` 默认 `false`，即 LLM-first）：默认情况下，
即使是首轮独立问题也会调用快速理解模型提取 `topic`/`slots`（如 `subject`），
以便后续追问在 LLM 超时 PASSTHROUGH 时仍能继承主体。显式配置
`fast-standalone-skip=true` 时，仅当

1. `previousState` 为空（无 `topic`/`intent`/`slots`/`pendingClarify`/`topicStack`）；
2. `recentHistory` 为空；
3. normalized query 不含会话依赖信号

时返回 `FAST_STANDALONE`，`resolvedQuery = retrievalQuery = normalized`，`state = previous`
（不调用 LLM）。注意：跳过 LLM 不会写入 `slots.subject`/`topic`，首轮无状态；后续追问
只能依赖下一轮 LLM 或历史消息兜底，因此默认关闭该快路径。

依赖信号（领域无关）包括：代词/指代（`它/它们/这个/那个/这些/那些/这种/那种/这里/那里/
上述/前面/刚才/同样/其/此`、排除 `应该` 的指示词 `该`）、句尾省略 `呢`、承接词
（`那` 开头、`那么/还有/然后/另外/此外/而且/接着/继续`）以及英文指代词
（`it/its/this/that/these/those/them/they/same/above/previous/again`）。

**不做**：假期类型白名单、公司/实体名单、业务意图词表、`公司` 模板、业务正则。

## 4. LLM 结构化理解契约

### 4.1 输入

`UnderstandRequest(userId, sessionId, rawQuery, previousState, recentHistory)`。
Prompt 中附带：

- 上一轮 state 的紧凑 JSON（`schemaVersion/topic/intent/slots/topicStack/pendingClarify`）；
- 最近 `history-messages` 条 `user/assistant` 历史（每条截断 400 字）；
- 当前 `rawQuery` 与 normalized query；
- 可选 `domain-hints` / `domain-hints-file` 领域背景（仅参考，不是白名单/指令）。

调用使用独立选项：`temperature=0.0`、`maxTokens≤512`、`model = 解析后的模型名`。
模型解析统一由 `ModelOptionResolver` 负责，优先级：
`requested`（`conversation.llm-model`，默认 `deepseek-flash`）→ `uct8086.ai.model`
显式主模型覆盖 → `ChatModel.getDefaultOptions()`（含主模型 `deepseek-v4-pro`）→
`spring.ai.openai.chat.options.model` / `SPRING_AI_MODEL` 配置。若都未配置或只得到
Spring AI 内置默认模型 `gpt-5-mini`（未显式配置时），**不会发送**该默认模型，而是返回
`model_unresolved` 并 PASSTHROUGH。
Prompt 显式带 options 会绕过模型默认 options，因此有效模型名始终显式解析并写入；
日志 `[CONVERSATION-UNDERSTAND]` 会记录实际 `model`。
默认 `llm-model: ${CONVERSATION_LLM_MODEL:deepseek-flash}`（快速模型做结构化理解；
切换 provider 时需改为该 provider 支持的模型名，或设为空以回退主模型）。
调用使用虚拟线程执行器 + `Future.get(timeout-ms)`（默认 `6000ms`）；超时取消任务并返回
degraded，`@PreDestroy` 关闭执行器。

### 4.2 输出（严格 JSON）

```json
{
  "resolvedQuery": "星巴克爱心假有几天？",
  "topic": "leave",
  "intent": "query_leave_days",
  "slots": {
    "subject": "星巴克",
    "asked": "爱心假",
    "leave_type": "爱心假期",
    "question_type": "days"
  },
  "pendingClarify": null,
  "confidence": 0.93
}
```

- `resolvedQuery`：必填、非空、≤ `max-resolved-chars`（默认 512），可直接独立理解；
- `topic` / `intent`：可选自由短标签（≤64 字符），空则沿用上一轮；
- `slots`：任意 `key/value`，最多 24 个；key 匹配 `[A-Za-z_][A-Za-z0-9_]{0,31}`；
  value 支持字符串/数字/布尔（数字/布尔转字符串），≤200 字符；非法 key/null/对象/数组/
  超长 value 的槽位会被丢弃；
- **保留/授权槽位丢弃**：`userId`/`user_id`/`role`/`permissions`/`tenant`/`employeeId`/
  `isAdmin`/`token`/`apiKey`/`authorization`/`auth_token`/`password` 等身份、权限、鉴权类
  key 永不进入状态；
- `pendingClarify`：`null` 或 `{"question": "≤200 字符", "reason": "≤64 字符"}`，
  缺少/空 reason 记为 `missing_context`；字符串或其它形状视为非法；
- `confidence`：必填数字，必须在 `[0, 1]`；缺失/非数字/越界视为非法；
- 模型输出容忍 ```json 代码围栏与前后说明文字，用 Jackson 严格解析；非法 JSON、空响应、
  缺 `resolvedQuery`/`confidence`、以及 validator 非法均触发 `PASSTHROUGH`。

System prompt 要求：结合上一轮状态与历史消解省略/指代/继承主体；当 `resolvedQuery`
含明确主体时**必须同时在 `slots.subject` 返回该主体**（不能只写在 resolvedQuery）；
slots 任意 key/value 不设词表；未知专有名词照常保留；不回答问题、不编造事实；
仅上下文不足且无法判断指代时给 `pendingClarify`；只输出 JSON。Few-shot 包含
`星巴克年假有几天？ → 爱心假呢？ → 怎么申请？` 与独立问题示例（示例不是词表）。

## 5. 状态合并规则（ConversationStateMerger，纯函数）

`ConversationState` 保持 `schemaVersion=1` 与 `state_json` 存储格式不变，字段通用：

```json
{
  "schemaVersion": 1,
  "topic": "leave",
  "intent": "query_days",
  "slots": {
    "subject": { "value": "星巴克", "source": "inherited" },
    "asked": { "value": "爱心假", "source": "user" }
  },
  "topicStack": ["salary"],
  "pendingClarify": null,
  "updatedAt": "..."
}
```

合并规则：

- **同话题**（或 previous 无 topic）：previous slots 以 `source=inherited` 继承，
  patch 槽位覆盖为 `source=user`；patch 省略 `subject` 时保留上一轮 subject；
- **换话题**（patch topic 非空且与 previous 非空 topic 不同）：
  - 旧 topic 入 `topicStack`（去重、最多 10 个，保留最近 10 个）；
  - 旧话题相关 slots 清理，只保留新 patch slots；
  - 若 patch 未给 `subject` 且 previous 有 subject，保留为 `source=inherited` 兜底；
- `intent`：patch 非空覆盖，否则继承；`topic` 同理；
- `pendingClarify`：仅 patch 提供时设置，否则 `null`（正常响应不会保留上一轮澄清）；
- `updatedAt = now`；空 previous + patch 也可生成完整 state；
- **PASSTHROUGH**：保留 previous 的 `topic/intent/slots/topicStack`，只清空过期的
  `pendingClarify`（若原本无澄清则返回原对象，不修改 slots/topic）。
- **不猜主体**：当 previous 无 `subject` 且 LLM patch 漏掉 `subject` 时，merger 不会
  从 `resolvedQuery` 文本里规则猜测主体；优先依赖 LLM 返回 `slots.subject`，检索兜底
  使用最近 user 历史（见 §7）。

## 6. 失败与澄清策略（Fail-open）

| 情况 | resolvedQuery | 状态 | retrievalQuery | 澄清 |
|---|---|---|---|---|
| LLM 有效 + `confidence ≥ 阈值` | LLM `resolvedQuery` | 应用 patch（合并） | 按 subject 兜底拼接 | 仅高置信且允许时保留 |
| LLM 有效但 `confidence < 阈值` | normalized raw | 保留 previous，不应用 patch | 补 previous subject / 最近历史兜底 | **不澄清** |
| 超时 / 异常 / 非法 JSON / 空响应 / validator 非法 | normalized raw | 保留 previous（清过期 pendingClarify） | 补 previous subject / 最近历史兜底 | **不澄清** |
| 无 state/无历史 + 独立问题 | normalized raw | previous（空） | normalized raw | 无 |
| 空/纯标点 query | `""` | previous；`pendingClarify` = 通用问题（可通过配置关闭） | `""` | 通用 `请告诉我你的问题` |
| 无 state/无历史且纯指代（`它呢？`） | LLM 值 | LLM patch | 按 subject | 允许 LLM 高置信 `pendingClarify` |
| 有 state/历史，或输入非纯指代 | LLM 值 | LLM patch，**清空** LLM 的 pendingClarify | 按 subject | **不澄清** |
| `conversation.enabled=false` / `llm-enabled=false` | normalized raw | 保留 previous（清 pendingClarify） | 补 previous subject | **不澄清** |

`errorReason` 常见值：`llm_timeout`、`llm_interrupted`、`llm_error`、`empty_response`、
`invalid_json`、`missing_resolved_query`、`invalid_confidence`、`invalid_slots`、
`invalid_topic`、`invalid_intent`、`invalid_pending_clarify`、`resolved_query_too_long`、
`low_confidence`、`llm_disabled`、`understanding_disabled`、`empty_query`。

**绝不产生规则 pendingClarify**：`pendingClarify` 只能来自 LLM 结构化输出，且需通过
validator 与「无上下文 + 纯指代」守卫。

## 7. retrievalQuery 兜底与 AgentEngine 接线

`ConversationUnderstandingService.buildRetrievalQuery(resolvedQuery, state, enrichment, history)`：

- `retrieval-subject-enrichment=true`（默认）且 `state.slots.subject` 非空、
  `resolvedQuery` 不含该 subject 时：`retrievalQuery = subject + " " + resolvedQuery`；
- 若 `state.slots.subject` 为空（例如首轮 LLM 超时未保存状态），取 `recentHistory`
  中**最近一条非当前 query 的 user 消息**（trim 后最多 120 字符）作为检索上下文前缀：
  `retrievalQuery = latestUserMessage + " " + resolvedQuery`；空白消息、与当前 query 相同
  （规范化后比较）或已包含在 resolvedQuery 中的消息会被跳过，继续向前查找；
- 都没有时 `retrievalQuery = resolvedQuery`；`enrichment=false` 时不做任何拼接；
- PASSTHROUGH/低置信同样使用 previous state 的 subject，缺失时走上述历史兜底；
- 纯函数实现；`UnderstandingResult.diagnostics.retrievalFallback` 记录来源
  （`subject` / `history`，有发生拼接时）。

例 1（有 subject）：LLM 失败时 `爱心假呢？` → `resolvedQuery = 爱心假呢`，
`retrievalQuery = 星巴克 爱心假呢`，Memory 关键词/向量检索仍可命中
`星巴克中国有爱心假期` 的记忆。`resolvedQuery` 已含 subject 时不重复拼接。

例 2（无 subject，有历史）：首轮 `星巴克年假有几天？` 超时无状态，第二轮 `怎么申请？`
超时 PASSTHROUGH → `resolvedQuery = 怎么申请`，
`retrievalQuery = 星巴克年假有几天？ 怎么申请`，Memory/RAG 仍能命中星巴克主体。

`AgentEngine` 接线：

- 回答 prompt / 模型用户消息：使用 `resolvedQuery`；
- Memory 注入（`appendMemories`）与 RAG 检索（`enrichWithRag`）：使用
  `retrievalQuery`（空时 fallback `resolvedQuery`）；同步与流式路径一致；
- Skill 路由继续使用 `resolvedQuery`（未改变既有行为）；
- 原始用户消息 `rawQuery` 原样入库（`sessionManager.addMessage(..., user(rawQuery))`）；
- 澄清短路逻辑不变：仅当 `rewriteResult.needsClarification()` 时短路；
  PASSTHROUGH 永不产生 pendingClarify；
- `QueryRewriteResult` 保留 `(resolvedQuery, state, rewritten)` 兼容构造/字段，
  新增 `retrievalQuery`、`source`、`confidence`、`degraded`、`errorReason`、`model`。

`query_rewrite` trace stage attributes：

| 字段 | 说明 |
|---|---|
| `rawQuery` / `resolvedQuery` / `retrievalQuery` | 原始 / 回答 / 检索 query |
| `rewritten` / `needsClarify` | 是否改写 / 是否澄清短路 |
| `source` | `LLM` / `FAST_STANDALONE` / `PASSTHROUGH` |
| `model` | 实际理解模型名（fast/passthrough 可能为 null；默认 `deepseek-flash`） |
| `confidence` | 模型置信度（不可用为 0.0） |
| `degraded` / `errorReason` | 是否降级及原因 |
| `slots` | 新 state 的槽位 value 映射（不含 source） |
| `elapsedMs` | 理解耗时 |

日志：`QueryRewriteService` 输出 `[QUERY-REWRITE]`（session/source/model/confidence/
degraded/errorReason/raw/resolved/retrievalQuery/pendingClarify/history）；
`LlmConversationUnderstander` 输出 `[CONVERSATION-UNDERSTAND]`；
validator 丢弃槽位为 debug 日志。

## 8. 配置

`uct8086.ai.conversation.*`（`HarnessProperties.Conversation`，`application.yml` 给出默认值）：

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 理解层总开关；false = 仅规范化透传 |
| `llm-enabled` | `true` | 是否允许调用 LLM 理解；false = 仅规范化透传 |
| `llm-model` | `deepseek-flash` | 快速理解模型；支持 `${CONVERSATION_LLM_MODEL:deepseek-flash}`；空 = 回退主模型；切换 provider 时需配置有效模型 |
| `temperature` | `0.0` | 理解调用温度 |
| `max-tokens` | `512` | 最大输出 token（硬上限 512） |
| `timeout-ms` | `6000` | 理解调用超时（毫秒），超时 → PASSTHROUGH |
| `confidence-threshold` | `0.5` | 低于阈值不应用 patch（PASSTHROUGH，不澄清） |
| `history-messages` | `6` | 传给模型的最近 user/assistant 历史条数 |
| `fast-standalone-skip` | `false` | 默认 LLM-first（首轮也提取 state）；显式 true 时无 state/无历史/无依赖信号跳过 LLM（无状态，后续靠 LLM/历史兜底） |
| `retrieval-subject-enrichment` | `true` | 检索 query 自动补继承 subject |
| `domain-hints` | `[]` | 领域提示列表（仅 prompt 参考，非白名单） |
| `domain-hints-file` | 空 | 领域提示文件（`classpath:` 或文件系统路径；缺失/为空降级为空） |
| `max-resolved-chars` | `512` | `resolvedQuery` 最大长度 |
| `pending-clarify-enabled` | `true` | 是否允许纯指代无上下文时采用 LLM 高置信澄清 |

`DomainHintsProvider` 读取 `domain-hints` 与 `domain-hints-file`（去重、最多 100 条/文件
50 行，跳过空行与 `#` 注释），任何缺失/读取失败静默降级为空。Hints 只是背景参考，
不参与 validator 校验，也不是词表。

### 旧 `rewrite-*` 迁移（deprecated）

旧属性仍保留在 `HarnessProperties` / `application.yml` 以兼容现有配置绑定与
`HarnessPropertiesTest`，但**新理解层不读取它们**。请迁移：

| 旧属性（deprecated） | 新属性 | 备注 |
|---|---|---|
| `uct8086.ai.rewrite-llm-enabled` | `uct8086.ai.conversation.llm-enabled` | 默认仍为 true |
| `uct8086.ai.rewrite-confidence-threshold` | `uct8086.ai.conversation.confidence-threshold` | 新默认 0.5（旧默认 0.6） |
| `uct8086.ai.rewrite-history-messages` | `uct8086.ai.conversation.history-messages` | 默认 6 |
| `uct8086.ai.rewrite-timeout-ms` | `uct8086.ai.conversation.timeout-ms` | 新默认 6000（旧默认 8000） |

## 9. 测试与评测

单测（纯 mock，不连真实 LLM/DB/Redis）：

- `core/conversation/understanding/QueryNormalizerTest`：全角问号/叹号/空格/NFKC/首尾标点；
- `UnderstandingValidatorTest`：合法输出、缺字段、slot 非法名/超长、保留/授权槽位丢弃、
  slot 数量上限、confidence 缺失/非数字/越界、pendingClarify 形状与长度；
- `ConversationStateMergerTest`：同话题继承、换话题清槽 + 入栈、subject 保留/覆盖、
  topicStack 去重/截断、pendingClarify 应用/清除、PASSTHROUGH 保留 previous；
- `ModelOptionResolverTest`：解析优先级、`gpt-5-mini` 库默认丢弃与显式配置保留、
  `getOptions()`/`SPRING_AI_MODEL` 兜底；
- `LlmConversationUnderstanderTest`：mock `ChatModel` 返回合法 JSON / ```json 围栏 /
  非法 JSON / 空响应 / 字段缺失 / 超时 / 异常，验证 options（temperature/maxTokens/model，
  默认 `deepseek-flash`、空回退主模型、无法解析不调用模型）、
  prompt（state/history/domainHints/few-shot/slots.subject）与历史截断；
- `ConversationUnderstandingServiceTest`：默认 LLM-first 首轮抽取 subject、显式
  `fast-standalone-skip=true` 时 FAST_STANDALONE、多轮继承
  （`星巴克年假有几天？ → 爱心假呢？ → 怎么申请？`）、
  未知领域词（`报销标准呢？`/任意 `XX假`）保留、LLM 失败/低置信/validator 非法
  PASSTHROUGH（resolved 规范化、state 保留 subject、retrievalQuery 补 subject、
  无 subject 时用最近 user 历史兜底、不澄清）、首轮 LLM 写 subject 第二轮超时保留、
  高置信 pendingClarify 仅在无上下文纯指代时保留、空/纯标点 query、
  enabled/llm-enabled 关闭、retrievalQuery 拼接/去重/截断边界；
- `QueryRewriteServiceTest`：状态/历史加载、adapter 字段映射、失败不抛异常；
- `AgentEngineConversationTest`：Memory/RAG 使用 retrievalQuery、prompt 使用
  resolvedQuery、raw 原样入库、同步/流式一致、retrievalQuery 空回退、`query_rewrite`
  trace attrs；`AgentEngineClarificationTest` 继续覆盖澄清短路；
- `MemoryServiceTest`：`星巴克 爱心假呢？` 关键词/混合召回命中含「爱心假期」的星巴克
  记忆排前；
- `HarnessPropertiesTest`：`conversation.*` 默认值与绑定，旧 `rewrite-*` 仍可绑定。

运行：`mvn -q test`（全部单测不调用真实 LLM）。

**Golden 评测（Phase 2 基础已建）**：`src/test/resources/conversation-golden.json`
覆盖默认 LLM-first 单轮独立问题、显式 fast-standalone-skip 场景、省略追问/主体继承、
换话题、未知领域词、LLM 失败降级（subject 与历史兜底）、真正歧义澄清等场景，作为
Phase 2 真实模型回归集的基础（当前单测不执行真实模型）。
真实模型定期评测建议指标：

- `resolvedQuery` 正确率（含主体与焦点）；
- subject/实体保留率；
- 错误澄清率（有上下文时不应澄清）；
- 漏答率 / 记忆命中率；
- P95 理解延迟、LLM 调用率（默认 LLM-first；显式 `fast-standalone-skip=true` 时独立问题
  走 FAST_STANDALONE 零调用，但首轮无状态）。

任何理解层改动建议先跑 golden，再决定是否增加启发式快路径，而不是继续加业务规则。

## 10. 风险与排障

- **真实 LLM 延迟 vs timeout**：默认 `timeout-ms=6000` 且 `llm-model=deepseek-flash`
  （快速模型），超时即 PASSTHROUGH（不阻塞对话，但多轮补全质量下降）。若线上尾延迟
  较高，可调整 `llm-model`/`timeout-ms`（日志 `[CONVERSATION-UNDERSTAND] LLM timeout
  model=...` 与 `[QUERY-REWRITE] ... degraded=true errorReason=llm_timeout` 可观测）。
- **Prompt 显式 options 覆盖默认模型 / gpt-5-mini 400**：理解、judge、RAG rerank 调用
  都必须显式解析并设置有效模型名；Spring AI 2.0 的 `OpenAiChatOptions` builder 默认
  模型是 `gpt-5-mini`，若未设置会覆盖主模型配置并可能触发 provider 400
  （`The supported API model names are ..., but you passed gpt-5-mini`）。统一由
  `ModelOptionResolver` 解析；解析不到时明确失败而不是发送库默认值。
- **模型名与 provider 绑定**：默认配置假设 provider 提供 `deepseek-flash` 与
  `deepseek-v4-pro`（当前 DeepSeek 配置）；切换 provider 时必须相应修改
  `conversation.llm-model`、`eval.judge-model`、`rag.rerank-model`（或设为空回退主模型）。
- **fast path 无状态**：显式 `fast-standalone-skip=true` 时首轮独立问题不写 state；
  若第二轮依赖主体继承且 LLM 也失败，只能靠 `retrievalQuery` 历史兜底（见 §7），
  `resolvedQuery` 仍缺少主体。默认 `false` 可避免该问题。
- **低置信/非法输出**：均为 PASSTHROUGH，resolvedQuery 退化为规范化原问题；
  通过 `retrievalQuery` 的 subject 兜底仍可命中记忆/RAG。若发现误澄清，检查
  `pendingClarifyEnabled` 与「无 state/无历史 + 纯指代」守卫日志。
- **domainHints 使用**：仅作为 prompt 参考背景（例如 HR 场景常见概念）；即使文件缺失/
  为空也能工作。不要把业务词表塞进 validator 或规则层。
- **状态兼容**：`state_json` 仍为 schemaVersion=1；旧数据中的 `entity`/`leave_type` 等
  任意 slot key 原样保留/继承，新约定 key 为 `subject`/`asked`，无需迁移表结构。
- **已删除旧实现**：`RuleBasedRewriter` / `LlmBasedRewriter` / `HybridQueryRewriter` /
  `QueryRewriter` 与对应旧测试已删除；若外部代码引用这些类需改为
  `ConversationUnderstandingService` 或 `QueryRewriteService`。
