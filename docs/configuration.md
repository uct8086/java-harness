# 配置参考

`uct8086-ai` 的全部配置项说明。配置位于 `src/main/resources/application.yml`，前缀 `uct8086.ai`。

## 核心配置

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.permission-mode` | `DEFAULT` | 权限模式 |
| `uct8086.ai.max-turns` | `50` | Agent Loop 最大迭代次数 |
| `uct8086.ai.max-history-messages` | `10` | 注入 Prompt 的历史消息最大条数 |
| `uct8086.ai.mcp-request-timeout-seconds` | `30` | MCP 工具调用超时（秒） |
| `uct8086.ai.retry-enabled` | `true` | 是否启用 API 重试 |
| `uct8086.ai.max-retries` | `3` | 最大重试次数 |
| `uct8086.ai.retry-delay-ms` | `1000` | 重试初始延迟（毫秒） |
| `uct8086.ai.parallel-tool-execution` | `true` | 并行工具执行 |
| `uct8086.ai.context-compression` | `true` | 上下文压缩 |
| `uct8086.ai.compression-threshold` | `100000` | 压缩阈值（token） |
| `uct8086.ai.working-directory` | `${user.dir}` | 工作目录 |
| `uct8086.ai.model` | (null) | 模型覆盖 |
| `uct8086.ai.temperature` | `0.7` | 温度参数 |
| `uct8086.ai.system-prompt` | (null) | 自定义系统提示（null = 默认） |

## 对话理解 / 查询改写（Conversation Understanding）

LLM 结构化理解为主、规则仅做领域无关规范化/快路径：默认 LLM-first
（`fast-standalone-skip=false`），首轮独立问题也调用快速理解模型提取 `topic/slots`
（如 `subject`）；显式开启 `fast-standalone-skip=true` 时，无 `ConversationState`、无历史且无
会话依赖信号（代词/句尾 `呢`/承接词等，见 `ConversationUnderstandingService`）的独立问题
直接走 `FAST_STANDALONE`（跳过 LLM，不写状态）；其余走 `LlmConversationUnderstander` 结构化 JSON
（`resolvedQuery/topic/intent/slots/pendingClarify/confidence`），经
`UnderstandingValidator` 校验与 `ConversationStateMerger` 合并后应用。LLM 超时/异常/
非法 JSON/校验失败/低置信一律 **PASSTHROUGH**（保留规范化原问题与上一轮状态，绝不生成
规则型 `pendingClarify`），并用 previous state 的 `subject`（缺失时用最近 user 历史消息，
≤120 字符）自动补 `retrievalQuery` 供 Memory/RAG 检索。完整契约、状态合并、失败策略、
trace 与 golden 评测见
[conversation.md](./conversation.md)。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.conversation.enabled` | `true` | 理解层总开关（false = 仅规范化透传） |
| `uct8086.ai.conversation.llm-enabled` | `true` | 是否允许调用 LLM 理解（false = 仅规范化透传） |
| `uct8086.ai.conversation.llm-model` | `deepseek-flash` | 快速理解模型（`${CONVERSATION_LLM_MODEL:deepseek-flash}`）；空 = 回退主模型；切换 provider 时需配置有效模型 |
| `uct8086.ai.conversation.temperature` | `0.0` | 理解调用温度 |
| `uct8086.ai.conversation.max-tokens` | `512` | 理解调用最大输出 token（硬上限 512） |
| `uct8086.ai.conversation.timeout-ms` | `6000` | 理解调用超时（毫秒）；超时取消并 PASSTHROUGH |
| `uct8086.ai.conversation.confidence-threshold` | `0.5` | 低于阈值不应用 patch（PASSTHROUGH，不澄清） |
| `uct8086.ai.conversation.history-messages` | `6` | 传给模型的最近 user/assistant 历史条数 |
| `uct8086.ai.conversation.fast-standalone-skip` | `false` | 默认 LLM-first（首轮也保存 state）；true 时无 state/无历史/无依赖信号跳过 LLM（无状态，后续靠 LLM/历史兜底） |
| `uct8086.ai.conversation.retrieval-subject-enrichment` | `true` | 检索 query 自动补继承 `subject` |
| `uct8086.ai.conversation.max-resolved-chars` | `512` | `resolvedQuery` 最大长度 |
| `uct8086.ai.conversation.pending-clarify-enabled` | `true` | 无上下文纯指代时是否允许 LLM 高置信澄清 |
| `uct8086.ai.conversation.domain-hints` | `[]` | 领域提示列表（仅 prompt 参考，非白名单；可空） |
| `uct8086.ai.conversation.domain-hints-file` | 空 | 领域提示文件（`classpath:` 或文件路径；缺失/为空降级为空） |

旧 `rewrite-*` 属性保留兼容绑定但已 **deprecated**，新理解层不读取：迁移对应关系为
`rewrite-llm-enabled → conversation.llm-enabled`、
`rewrite-confidence-threshold → conversation.confidence-threshold`（新默认 0.5）、
`rewrite-history-messages → conversation.history-messages`、
`rewrite-timeout-ms → conversation.timeout-ms`（新默认 6000）。

## 成本配额 / 熔断

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.cost-alert-enabled` | `true` | 成本告警开关 |
| `uct8086.ai.session-cost-warn-threshold` | `5.0` | 会话成本告警阈值（元） |
| `uct8086.ai.session-cost-hard-limit` | `0.0` | 会话成本硬上限（0=禁用） |
| `uct8086.ai.user-cost-hard-limit` | `0.01` | 用户总成本硬上限，超限熔断（0=禁用） |
| `uct8086.ai.cost-breaker-enabled` | `true` | 成本熔断开关 |

## 记忆（Memory）与自动总结

记忆检索/注入的关键词停用词、综合分与注入规则见 [memory.md](./memory.md)。`inject-top-k` 是**总注入上限**
（相关记忆 + pinned 合计，相关优先；pinned 最多 3 条只做补充），不是仅相关记忆的条数。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.memory.inject-top-k` | `8` | 上下文注入总条数上限（relevant + pinned 合计，相关优先，pinned 最多 3 条补充） |
| `uct8086.ai.memory.inject-max-chars` | `3500` | 注入 system prompt 的记忆块硬字符预算 |
| `uct8086.ai.memory.search-top-k` | `5` | `memory_search` / `MemoryService.search` 默认 topK |
| `uct8086.ai.memory.consolidation-cron` | `0 0 * * * *` | 记忆自动总结 cron（默认每小时） |

## Skills（渐进加载 + Skill Tree + 召回重排）

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.skills.enabled` | `true` | Skills 注入/路由总开关 |
| `uct8086.ai.skills.progressive-disclosure` | `true` | true：树/召回/重排；false：静态目录（无召回/LLM） |
| `uct8086.ai.skills.tools-enabled` | `true` | 是否注册 `skill_load` / `skill_search` 工具 |
| `uct8086.ai.skills.auto-inject-threshold` | `12` | 技能数 ≤ 阈值时直接注入完整 Skill Tree，跳过 LLM 重排 |
| `uct8086.ai.skills.max-index-chars` | `4000` | 注入技能目录区块的硬字符预算 |
| `uct8086.ai.skills.max-skills-in-prompt` | `12` | 注入目录最多展示的技能条数 |
| `uct8086.ai.skills.max-skill-content-chars` | `12000` | `skill_load` 返回内容最大字符数（超出截断） |
| `uct8086.ai.skills.recall-top-k` | `10` | 粗排召回候选数 |
| `uct8086.ai.skills.rerank-enabled` | `true` | 是否启用 LLM 精排（失败自动降级） |
| `uct8086.ai.skills.rerank-llm-enabled` | `true` | 是否允许发起 LLM 精排调用 |
| `uct8086.ai.skills.rerank-top-n` | `5` | LLM 精排最多选中的技能数 |
| `uct8086.ai.skills.rerank-timeout-ms` | `8000` | LLM 精排超时（毫秒），超时降级为粗排结果 |
| `uct8086.ai.skills.embedding-enabled` | `true` | 粗排是否尝试 Embedding 相似度（失败降级关键词） |
| `uct8086.ai.skills.embedding-weight` | `2.0` | Embedding 余弦相似度权重 |
| `uct8086.ai.skills.search-default-top-k` | `5` | `skill_search` 默认 topK |
| `uct8086.ai.skills.tool-search-max-top-k` | `20` | `skill_search` topK 上限 |

详见 [skills.md](./skills.md)。

## 知识库 / RAG（阶段 A）

知识库使用 MySQL 真相源（`harness_knowledge_document` / `harness_knowledge_chunk`）+ 独立
pgvector 向量表（`knowledge_chunk_vec`）+ 混合检索（向量 + FULLTEXT/LIKE 稀疏召回 + RRF +
可选 LLM 精排）+ `knowledge_search` / `knowledge_read` 工具。完整说明见 [rag.md](./rag.md)。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.rag.enabled` | `true` | RAG 注入与 `knowledge_`/`wiki_` 工具总开关 |
| `uct8086.ai.rag.tools-enabled` | `true` | 是否注册 `knowledge_search` / `knowledge_read` 工具 |
| `uct8086.ai.rag.default-visibility` | `shared` | ingest 默认可见性（`shared`/`private`） |
| `uct8086.ai.rag.vector-table` | `knowledge_chunk_vec` | 知识库独立 pgvector 表名（不再与 Memory 共用 `vector_store`） |
| `uct8086.ai.rag.dimensions` | `1024` | 向量维度（需与 embedding 模型一致） |
| `uct8086.ai.rag.auto-inject-enabled` | `true` | 是否自动向 system prompt 注入知识块 |
| `uct8086.ai.rag.inject-max-chars` | `4000` | 注入知识块硬字符预算 |
| `uct8086.ai.rag.inject-top-k` | `4` | 注入最多命中条数 |
| `uct8086.ai.rag.recall-top-k` | `20` | 向量/稀疏召回候选数 |
| `uct8086.ai.rag.similarity-threshold` | `0.0` | 向量相似度阈值（0=接受全部） |
| `uct8086.ai.rag.hybrid-enabled` | `true` | 是否融合向量 + 稀疏召回（RRF） |
| `uct8086.ai.rag.rrf-k` | `60` | RRF 常数 k |
| `uct8086.ai.rag.rerank-enabled` | `true` | 是否启用 LLM 精排（失败自动降级融合顺序） |
| `uct8086.ai.rag.rerank-llm-enabled` | `true` | 是否允许发起精排 LLM 调用 |
| `uct8086.ai.rag.rerank-top-n` | `4` | 精排优先选出的候选数 |
| `uct8086.ai.rag.rerank-timeout-ms` | `8000` | 精排超时（毫秒） |
| `uct8086.ai.rag.rerank-model` | `deepseek-flash` | 精排快速模型（`${RAG_RERANK_MODEL:deepseek-flash}`）；空 = 主模型；切换 provider 时需配置有效模型 |
| `uct8086.ai.rag.rerank-cost-session` | `rag-rerank` | 精排 CostTracker 伪会话 |
| `uct8086.ai.rag.chunk-size` | `800` | 子块字符大小 |
| `uct8086.ai.rag.chunk-overlap` | `120` | 相邻子块重叠字符数 |
| `uct8086.ai.rag.parent-chunk-enabled` | `true` | 是否启用 Small-to-Big 父块扩展 |
| `uct8086.ai.rag.parent-chunk-size` | `2000` | 父块窗口最大字符数 |
| `uct8086.ai.rag.max-ingest-chars` | `200000` | 单文档最大摄取字符数 |
| `uct8086.ai.rag.max-top-k` | `20` | 搜索 API topK 上限 |
| `uct8086.ai.rag.search-default-top-k` | `5` | 搜索/工具默认 topK |
| `uct8086.ai.rag.tool-search-max-top-k` | `20` | `knowledge_search` topK 上限 |
| `uct8086.ai.rag.read-max-chars` | `12000` | `knowledge_read` 返回正文最大字符数 |
| `uct8086.ai.rag.consumed-dedup-enabled` | `true` | 同 session 已消费 chunk 去重（Redis best-effort） |
| `uct8086.ai.rag.consumed-ttl-seconds` | `1800` | consumed 集合 TTL（秒） |
| `uct8086.ai.rag.consumed-max-ids` | `200` | consumed 集合最大 id 数 |
| `uct8086.ai.rag.embedding-model` | `bge-m3` | 分块记录的 embedding 模型元数据（可选） |
| `uct8086.ai.rag.embedding-version` | `1` | 分块记录的 embedding 版本元数据（可选） |
| `uct8086.ai.rag.wiki-enabled` | `true` | LLM Wiki 总开关（wiki-first 路由与 wiki 工具注册） |
| `uct8086.ai.rag.wiki-first-enabled` | `true` | 综合类 query 优先 wiki 路由 |
| `uct8086.ai.rag.wiki-first-keywords` | 总结/综述/概述/主题/对比/比较/演变/发展/关系/区别/有哪些观点/梳理/归纳/概览/全局/整体/历史 | 综合类意图关键词列表 |
| `uct8086.ai.rag.wiki-tools-enabled` | `true` | 是否注册 `wiki_search` / `wiki_read` 工具 |
| `uct8086.ai.rag.wiki-search-default-top-k` | `3` | `wiki_search` 默认 topK |
| `uct8086.ai.rag.wiki-search-max-top-k` | `10` | `wiki_search` topK 上限 |
| `uct8086.ai.rag.wiki-max-pages` | `1` | 每次 wiki-first 注入的最大 wiki 页数 |
| `uct8086.ai.rag.wiki-max-chars` | `2500` | wiki 注入页面内容最大字符数（同时受 `inject-max-chars` 约束） |
| `uct8086.ai.rag.wiki-build-max-chunks` | `40` | 构建 wiki 最多取用 chunk 数 |
| `uct8086.ai.rag.wiki-build-max-chars` | `16000` | 构建 wiki 候选源内容总字符上限 |
| `uct8086.ai.rag.wiki-build-timeout-ms` | `30000` | 构建 wiki 的 LLM 调用超时（毫秒） |
| `uct8086.ai.rag.wiki-auto-refresh-enabled` | `true` | 是否定时刷新 stale wiki（默认开启，设为 `false` 可关闭） |
| `uct8086.ai.rag.wiki-refresh-cron` | `0 0 4 * * *` | stale wiki 定时刷新 cron |
| `uct8086.ai.rag.wiki-refresh-max-pages` | `5` | 每次定时刷新最多重建的 stale 页数 |
| `uct8086.ai.rag.wiki-build-cost-session` | `rag-wiki-build` | wiki 构建 LLM 用量记账伪会话 |
| `uct8086.ai.rag.legacy-migration-batch-size` | `100` | `POST /api/knowledge/migrate-legacy` 默认批大小（请求 `limit` 未传时使用，1..500） |

## 可观测 / Trace

全流程 trace 落库 `harness_trace_event`（best-effort），同时通过 MDC 让日志带 `[traceId]`。完整
stage/attributes schema、查询 API 与评测 SQL 见 [rag.md](./rag.md) 第 10 节。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.observability.enabled` | `true` | Trace 记录总开关 |
| `uct8086.ai.observability.db-enabled` | `true` | 是否落库 `harness_trace_event`（false 时仅保留 context/MDC） |
| `uct8086.ai.observability.capture-content` | `true` | 是否将 query/answer 等正文预览写入 attributes（默认开、截断） |
| `uct8086.ai.observability.attr-max-chars` | `2000` | 单个字符串属性最大字符数，超出截断 |

## Agent 评测（Evaluation V1）

原生 Java 评测后端：YAML Suite/Case DSL、Trial Runner、四类证据、确定性 Grader + 可选 LLM-as-Judge、
离线重评、pass@1/pass@k/pass^k/Wilson/bootstrap、切片、门禁与基线对比。完整口径、DSL、API 与迁移见
[evaluation.md](./evaluation.md)。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.eval.enabled` | `true` | 评测总开关（关闭后拒绝启动/重评） |
| `uct8086.ai.eval.suite-dir` | 空 | 可选外部套件目录；同 id 套件覆盖 classpath `eval/suites/*.yaml`，新 id 合并（可设 `EVAL_SUITE_DIR`） |
| `uct8086.ai.eval.default-epochs` | `1` | 请求未传 `epochs` 时的默认每 case 重复 trial 次数 |
| `uct8086.ai.eval.max-epochs` | `20` | 请求 epochs 上限 |
| `uct8086.ai.eval.trial-timeout-ms` | `180000` | 每 trial 硬超时（毫秒；与 case `max_duration_ms` 取较小值，超时记 LIMIT） |
| `uct8086.ai.eval.concurrency` | `1` | 预留并发度（V1 单 run 内顺序执行） |
| `uct8086.ai.eval.bootstrap-samples` | `1000` | case 级 bootstrap 重采样次数 |
| `uct8086.ai.eval.bootstrap-seed` | `42` | bootstrap 固定随机种子（可复现） |
| `uct8086.ai.eval.judge-enabled` | `true` | 是否启用 LLM-as-Judge grader（false 且有 rubric → grader ERROR/UNSCORED） |
| `uct8086.ai.eval.judge-model` | `deepseek-flash` | 独立 judge 模型名（`${EVAL_JUDGE_MODEL:deepseek-flash}`；空 = 主模型；切换 provider 时需配置有效模型） |
| `uct8086.ai.eval.judge-timeout-ms` | `30000` | judge 调用超时（毫秒） |
| `uct8086.ai.eval.judge-max-tokens` | `1024` | judge 最大输出 token |
| `uct8086.ai.eval.judge-pass-threshold` | `0.6` | judge 总分与每条 rubric 通过阈值（case `quality_threshold` 可覆盖） |
| `uct8086.ai.eval.judge-max-retries` | `1` | judge 失败/超时重试次数 |
| `uct8086.ai.eval.eval-user-id` | 空 | 可选评测专用用户 ID（不存在回退当前用户；支持 `EVAL_USER_ID`）；注意记忆/RAG 共享影响 |
| `uct8086.ai.eval.auto-baseline` | `true` | run 详情未显式传 baseline 时自动对比同 suite 最近更早 COMPLETED 运行 |
| `uct8086.ai.eval.gate.min-pass-at-1` | 空 | 默认 pass@1 下限（空=不启用） |
| `uct8086.ai.eval.gate.min-coverage` | `1.0` | 默认覆盖率下限（scored/planned） |
| `uct8086.ai.eval.gate.max-safety-violations` | `0` | 默认安全违规上限 |
| `uct8086.ai.eval.gate.require-critical-pass` | `true` | critical case 必须全部 SCORED_PASS |
| `uct8086.ai.eval.gate.max-p95-latency-ms` | 空 | 默认 P95 延迟预算 |
| `uct8086.ai.eval.gate.max-avg-cost` | 空 | 默认平均每 trial 成本预算 |
| `uct8086.ai.eval.gate.min-pass-at-k` | 空 | 默认 pass@k 下限 |
| `uct8086.ai.eval.gate.min-pass-hat-k` | 空 | 默认 pass^k 下限 |
| `uct8086.ai.eval.gate.required-pass-k` | `3` | pass@k/pass^k 的 k（也用于门禁） |
| `uct8086.ai.eval.gate.max-error` / `max-unscored` / `max-limit` | 空 | 可选 ERROR/UNSCORED/LIMIT 原始计数上限 |

门禁阈值优先级：`uct8086.ai.eval.gate.*` ← suite YAML `gate:` ← run 请求 `gateOverrides`。conversation trace
断言依赖 `uct8086.ai.observability.capture-content=true`（默认）；关闭后相关 grader 会明确 FAIL/UNSCORED。

模型解析说明：理解 / LLM judge / RAG rerank 显式构造 `OpenAiChatOptions`，统一通过
`ModelOptionResolver` 解析模型（请求模型 → `uct8086.ai.model` → ChatModel 默认选项 →
`spring.ai.openai.chat.options.model` / `SPRING_AI_MODEL`）。Spring AI 内置默认模型
`gpt-5-mini` 不会在未显式配置时被发送；无法解析时理解层返回 `model_unresolved`
PASSTHROUGH，judge/rerank 分别记为 ERROR/降级。默认 `deepseek-flash` 假设当前 provider
支持该模型，切换 provider 时请覆盖上述配置或设为空回退主模型。

## 服务与模型

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `server.port` | `9081` | 服务端口 |
| `server.forward-headers-strategy` | `framework` | 支持 Nginx 反代 `X-Forwarded-*` 头 |
| `spring.ai.openai.timeout` | `300s` | OpenAI(DeepSeek) 请求超时 |
| `spring.ai.openai.embedding.enabled` | `false` | DeepSeek 不支持 Embedding，必须关闭 |
| `spring.ai.ollama.embedding.options.model` | `bge-m3` | Ollama Embedding 模型（1024 维） |
| `spring.ai.ollama.chat.enabled` | `false` | Ollama 不用于 Chat，只用 Embedding |
| `pgvector.datasource.url` | `jdbc:postgresql://${PGVECTOR_HOST:localhost}:${PGVECTOR_PORT:5432}/${PGVECTOR_DB:postgres}` | PostgreSQL 连接（向量存储） |

## 日志（Logging）

应用日志由 `src/main/resources/logback-spring.xml` 控制：同时保留控制台输出（`CONSOLE`）并写入滚动文件（`FILE`），根级别 `INFO`。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `logging.file.path` | `${LOG_DIR:logs}` | 日志目录。本地/IDE 默认 `./logs`（相对启动工作目录）；容器内由 Dockerfile/Compose 注入 `LOG_DIR=/app/logs` |
| `logging.level.uct8086.ai` | `INFO` | 业务代码日志级别 |
| `logging.level.org.springframework.ai` | `INFO` | Spring AI 日志级别 |
| `logging.pattern.console` | `%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n` | 控制台（Docker 日志）输出格式 |
| `logging.pattern.file` | `%d{yyyy-MM-dd HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n` | 文件日志输出格式（UTF-8） |

日志文件与滚动策略（`logback-spring.xml`）：

- 当前文件：`${LOG_DIR}/uct8086-ai.log`；达到 `50MB` 或跨天滚动为 `${LOG_DIR}/uct8086-ai.yyyy-MM-dd.i.log`（不压缩）。
- 保留策略：最多保留 `30` 天历史文件，历史文件总大小上限 `5GB`（`SizeAndTimeBasedRollingPolicy`）。
- 容器部署：Dockerfile 设置 `ENV LOG_DIR=/app/logs` 并预创建 `/app/logs`（属主 `harness`，uid/gid `10001`）；`docker-compose.yml` 将宿主机 `LOG_HOST_DIR`（默认 `./logs`）挂载到容器 `/app/logs`，因此在宿主机 `./logs/uct8086-ai.log` 直接可见。`deploy.ps1` / `deploy.sh` 会自动创建宿主机日志目录（Linux 下优先 `chown 10001:10001`，无权限时回退 `chmod o+wx`）。
- 本地开发：`mvn spring-boot:run` 或 IDE 启动时默认写入项目根目录 `./logs/uct8086-ai.log`；可设置环境变量 `LOG_DIR=/path/to/logs` 覆盖。
- 清理与排障：见 [deployment.md](./deployment.md) 第 5、8 节。

## 环境变量覆盖（本地/容器部署通用）

Docker Compose 默认直连宿主机 MySQL（`host.docker.internal:3306`，可由 `.env` 的 `MYSQL_HOST`/`MYSQL_PORT` 等覆盖）；没有本地 MySQL 时可叠加 `docker-compose.bundled-mysql.yml`（`deploy.ps1 -BundledMysql` / `deploy.sh --bundled-mysql`），额外启动 `mysql` + `mysql-migrate` 容器，此时 backend 的 `MYSQL_HOST=mysql`、`MYSQL_PORT=3306`，账号密码使用 `BUNDLED_MYSQL_USER`/`BUNDLED_MYSQL_PASSWORD`（默认 `harness`/`harness.2026`）。完整说明见 [deployment.md](./deployment.md)。

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `MYSQL_HOST` / `MYSQL_PORT` | `127.0.0.1` / `3306`（本地开发）；Compose 为 `host.docker.internal` / `3306` | MySQL 主机与端口（bundled override 覆盖为 `mysql` / `3306`） |
| `MYSQL_DATABASE` | `uct8086_ai` | 业务库名 |
| `MYSQL_USER` / `MYSQL_PASSWORD` | `root` / `root.2026` | MySQL 账号密码（本地开发与默认宿主机模式；bundled override 使用 `BUNDLED_MYSQL_USER`/`BUNDLED_MYSQL_PASSWORD`，默认 `harness`/`harness.2026`） |
| `MYSQL_HOST_PORT` | `3307` | 仅 bundled 模式：内置 MySQL 宿主机映射端口（`127.0.0.1:3307`） |
| `BUNDLED_MYSQL_ROOT_PASSWORD` | `root.2026` | 仅 bundled 模式：内置 MySQL root 密码 |
| `REDIS_HOST` / `REDIS_PORT` | `127.0.0.1` / `6379` | Redis 主机与端口 |
| `REDIS_PASSWORD` | 空 | Redis 密码 |
| `PGVECTOR_HOST` / `PGVECTOR_PORT` | `localhost` / `5432` | pgvector 主机与端口 |
| `PGVECTOR_DB` / `PGVECTOR_USER` / `PGVECTOR_PASSWORD` | `postgres` / `postgres` / `321432` | pgvector 库与账号 |
| `SPRING_AI_OPENAI_API_KEY` | 空（必填） | DeepSeek API Key |
| `SPRING_AI_OPENAI_BASE_URL` | `https://api.deepseek.com` | OpenAI 兼容接口地址 |
| `SPRING_AI_MODEL` | `deepseek-v4-pro` | 对话模型 |
| `TZ` | `Asia/Shanghai` | 容器/JVM 时区（同时用于 JDBC `serverTimezone`） |
| `LOG_DIR` | `logs`（容器内 `/app/logs`） | 应用日志目录（`logging.file.path` 占位符；本地开发可覆盖，容器内默认 `/app/logs`） |
| `LOG_HOST_DIR` | `./logs` | Docker Compose 宿主机日志目录（挂载到后端容器 `/app/logs`，仅部署脚本/Compose 使用） |
| `JAVA_OPTS` | `MaxRAMPercentage=75%` 等 | 容器运行时 JVM 参数（Dockerfile/Compose） |

容器部署的完整 `.env` 说明见 [deployment.md](./deployment.md)。
