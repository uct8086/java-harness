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

## MCP 服务器配置持久化

MCP 服务器配置（`/api/mcp/servers*`）持久化在 MySQL 表 `harness_mcp_server`（按 `user_id` 隔离），不再读写 `.uct8086/mcp-servers/{userId}.json`，容器重建后配置保留。旧版 JSON 文件（`{workingDirectory}/.uct8086/mcp-servers/{userId}.json`）会在后端启动时只读自动导入：仅当该用户在 DB 中尚无任何 MCP 配置时逐条导入，旧文件保留不删除；若启动时表尚未迁移（宿主机未执行 `migration_add_mcp_v1.sql`），只记录 warn 不阻塞启动，并在首次 `GET /api/mcp/servers` 等读取时重试一次。

MCP 连接失败时，接口/UI 返回的 `error` 与日志 `MCP connection failed (user {}): ... — ...` 会附带底层根因（异常类型 + message，如 `ConnectException: Connection refused`）；`Authorization`/Bearer token、URL 凭据与查询串中的 token 等敏感信息会被脱敏。迁移脚本见 [deployment.md](./deployment.md) 第 6 节（`migration_add_mcp_v1.sql`）。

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
| `uct8086.ai.session-cost-hard-limit` | `10.0` | 会话成本硬上限（`application.yml` 默认 10.0；0=禁用） |
| `uct8086.ai.user-cost-hard-limit` | `10.0` | 用户总成本硬上限，超限熔断（`application.yml` 默认 10.0；0=禁用） |
| `uct8086.ai.cost-breaker-enabled` | `true` | 成本熔断开关 |

## 记忆（Memory）与自动总结

记忆检索/注入的关键词停用词、综合分与注入规则见 [memory.md](./memory.md)。`inject-top-k` 是**总注入上限**
（profile summary + 相关记忆 + pinned 合计，profile summary 始终最优先，其次相关，pinned 最多 3 条补充），
不是仅相关记忆的条数。整理操作语义、语义去重、用户档案聚合与维护/重建逻辑见
[memory.md](./memory.md) 第 4.7–4.12 节与第 5 节。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.memory.enabled` | `true` | 记忆总开关：控制工具注册/上下文注入/定时整理/维护/profile 生成；不拦截 `MemoryService` 的 API 写入 |
| `uct8086.ai.memory.tools-enabled` | `true` | 是否注册 `memory_save`/`memory_search`/`memory_forget` 工具 |
| `uct8086.ai.memory.inject-max-chars` | `3500` | 注入 system prompt 的记忆块硬字符预算 |
| `uct8086.ai.memory.inject-top-k` | `8` | 上下文注入总条数上限（profile summary + relevant + pinned 合计；summary 优先，pinned 最多 3 条补充） |
| `uct8086.ai.memory.search-top-k` | `5` | `memory_search` / `MemoryService.search` 默认 topK |
| `uct8086.ai.memory.tool-search-max-top-k` | `20` | 模型请求 `memory_search` 的 topK 上限 |
| `uct8086.ai.memory.default-importance` | `3` | 写入未提供 importance 时的默认值（clamp 1–5） |
| `uct8086.ai.memory.dedupe-enabled` | `true` | `MemoryService.save` 同 user 同 active `content_hash` 合并（exact 去重） |
| `uct8086.ai.memory.vector-search-enabled` | `true` | `MemoryService.search` 是否尝试向量召回（失败仍有 MySQL 关键词召回；不影响 `findSimilar` 语义去重/维护候选） |
| `uct8086.ai.memory.consolidation-min-messages` | `4` | 定时整理最少新消息数（手动 `consolidateNow` 恒为 1） |
| `uct8086.ai.memory.consolidation-batch-size` | `200` | 单次整理最多读取消息数 |
| `uct8086.ai.memory.consolidation-batch-chars` | `10000` | 单次 transcript 字符上限 |
| `uct8086.ai.memory.consolidation-existing-max` | `60` | 整理 prompt 中现有 active 记忆清单最多条数（≤0 不注入） |
| `uct8086.ai.memory.consolidation-existing-chars` | `8000` | 现有记忆清单 JSON 字符预算（≤0 不注入） |
| `uct8086.ai.memory.consolidation-max-operations` | `30` | 单次整理最多应用的 LLM 操作数（ADD/UPDATE/MERGE/SUPERSEDE/SKIP） |
| `uct8086.ai.memory.consolidation-lock-seconds` | `120` | 整理 Redis 锁 TTL（秒） |
| `uct8086.ai.memory.consolidation-cron` | `0 0 * * * *` | 记忆自动总结 cron（默认每小时） |
| `uct8086.ai.memory.maintenance-enabled` | `true` | 定时维护与手动 `reorganize` 维护阶段总开关（关闭时定时/手动整理均返回空统计） |
| `uct8086.ai.memory.maintenance-cron` | `0 30 3 * * *` | 定时维护 cron |
| `uct8086.ai.memory.profile-summary-enabled` | `true` | 是否生成/更新/维护 `category in profile-categories, kind=summary` 的聚合用户档案（关闭不影响已有 active summary 的注入） |
| `uct8086.ai.memory.profile-categories` | `profile` | 逗号分隔的档案分类列表（大小写不敏感；同属档案的分类语义上互相视为同主题） |
| `uct8086.ai.memory.profile-summary-max-facts` | `40` | 档案合成/整理最多纳入的 profile 事实数，也限制 `sourceMemoryIds` 数量 |
| `uct8086.ai.memory.semantic-dedupe-enabled` | `true` | `MemoryService.save` 新增路径是否做向量相似度语义去重/合并（不控制维护语义阶段，后者由 `maintenance-semantic-enabled` 控制） |
| `uct8086.ai.memory.semantic-dedupe-llm-enabled` | `true` | save 与维护语义合并是否调用 LLM 合并决策（关闭后确定性包含合并仍生效；consolidation/profile 合成不受影响） |
| `uct8086.ai.memory.consolidation-model` | `${MEMORY_CONSOLIDATION_MODEL:}`（默认空） | 记忆整理 LLM 模型；空 = 回落主模型（`uct8086.ai.model`/`SPRING_AI_MODEL`），显式设置时连同 temperature=0/maxTokens=2000 一起传入 `OpenAiChatOptions`，避免落到 Spring AI 内置默认模型 |
| `uct8086.ai.memory.semantic-dedupe-model` | `${MEMORY_MERGE_MODEL:deepseek-flash}` | 语义合并决策 + 用户档案合成使用的快速模型；空 = 回落主模型；通过 `ModelOptionResolver` 解析并以 `OpenAiChatOptions(model, temperature=0, maxTokens=500/1200)` 显式传给 ChatModel，不会落到 `gpt-5-mini` 库默认值 |
| `uct8086.ai.memory.semantic-dedupe-similarity-threshold` | `0.86` | pgvector 相似度阈值（0–1，clamp；save 与维护共用） |
| `uct8086.ai.memory.semantic-dedupe-top-k` | `5` | 语义去重/维护召回的相似候选数量上限 |
| `uct8086.ai.memory.semantic-dedupe-llm-timeout-ms` | `8000` | 语义合并 LLM 决策超时（毫秒），超时回落新增（快速模型偶发慢请求留出余量） |
| `uct8086.ai.memory.maintenance-semantic-enabled` | `true` | 维护任务是否执行语义合并（向量 + 词面候选 + 包含/LLM，跨类别允许） |
| `uct8086.ai.memory.maintenance-semantic-max-memories` | `80` | 维护语义阶段每用户最多检查的 active 记忆数 |
| `uct8086.ai.memory.maintenance-semantic-max-merges` | `20` | 维护语义阶段每用户每轮最多合并次数（`POST /api/memory/reorganize?maxMerges=N` 可按次覆盖；达到上限时响应 `hasMore/remainingMergeable` 供继续调用收敛） |
| `uct8086.ai.memory.maintenance-reindex-vectors-enabled` | `true` | 维护/reorganize 真实运行开始时是否补齐 active 记忆缺失的 pgvector 向量（dryRun 不写向量） |
| `uct8086.ai.memory.maintenance-semantic-lexical-threshold` | `0.25` | 维护词面候选补充阈值（中文 bigram + 英文 token Dice 相似度，0–1；超出范围回落 0.25） |
| `uct8086.ai.memory.maintenance-semantic-max-candidate-pairs` | `35` | 维护词面相似候选对按分数取前 N（扫描最多 500 条 active 记忆） |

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

## Agent 评测（Evaluation V1 + 生产化升级 A/B/C）

原生 Java 评测体系：V1 基线（YAML Suite/Case DSL、Trial Runner、四类证据、确定性 Grader + 可选 LLM-as-Judge、
离线重评、pass@1/pass@k/pass^k/Wilson/bootstrap、切片、门禁与基线对比）以及 A/B/C 生产化升级（评测专用
账号 `mofete` 与 `/api/eval/**` allow-list 隔离、Fixture 自包含隔离、每 trial workspace 沙箱与 Outcome
文件/只读 DB 终态断言、生产失败回灌草稿/自定义 Case、定时/手动 Canary + Webhook 告警、CI/发布门禁、仅评测
用户可见的 `/eval` 工作台）。完整口径、升级总览/快速开始、DSL、API 与迁移见
[evaluation.md](./evaluation.md)（建议先读 §0）。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.eval.enabled` | `true` | 评测总开关（关闭后拒绝启动/重评） |
| `uct8086.ai.eval.suite-dir` | 空 | 可选外部套件目录；同 id 套件覆盖 classpath `eval/suites/*.yaml`，新 id 合并；`${EVAL_SUITE_DIR:}` 在 `application.yml` 中为注释占位符（需取消注释或 `-Duct8086.ai.eval.suite-dir=...`） |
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
| `uct8086.ai.eval.eval-user-id` | 空 | 可选旧版评测专用用户 ID（不存在回退调用者）；`${EVAL_USER_ID:}` 在 `application.yml` 中为注释占位符（需取消注释或 `-Duct8086.ai.eval.eval-user-id=...`）；优先使用 `eval-username` |
| `uct8086.ai.eval.allowed-usernames` | `["mofete"]` | 允许访问 `/api/eval/**` 的用户名列表（大小写/trim 安全，`EVAL_ALLOWED_USERS` 逗号分隔）；不按角色放行；非名单用户返回 403 `forbidden` |
| `uct8086.ai.eval.eval-username` | `mofete` | 评测专用用户名（fixture seed / trial 执行用户解析，查 `auth_user` 并缓存；找不到 warn 回退 `eval-user-id`/调用者）；`EVAL_USERNAME` |
| `uct8086.ai.eval.workspace-root` | 空 | 每 trial 独立 workspace 沙箱根目录；空 = `{working-directory}/.uct8086/eval-workspaces`；`${EVAL_WORKSPACE_ROOT:}` 在 `application.yml` 中为注释占位符（需取消注释或 `-Duct8086.ai.eval.workspace-root=...`） |
| `uct8086.ai.eval.keep-workspace` | `false` | trial 结束后是否保留沙箱目录（默认删除；`true` 保留用于排查需手工清理；`${EVAL_KEEP_WORKSPACE:false}`） |
| `uct8086.ai.eval.outcome-max-file-bytes` | `524288` | Outcome 文件内容快照单文件字节上限（超出只记录 size+sha256） |
| `uct8086.ai.eval.outcome-max-total-bytes` | `4194304` | 单次 Outcome 证据中文件内容总字节上限 |
| `uct8086.ai.eval.db-query-timeout-seconds` | `10` | Outcome 只读 DB 查询超时（秒） |
| `uct8086.ai.eval.db-query-max-rows` | `1000` | Outcome 只读 DB 查询最大行数（`row_count` 也被截断到该上限） |
| `uct8086.ai.eval.auto-baseline` | `true` | run 详情未显式传 baseline 时自动对比同 suite 最近更早 COMPLETED 运行 |
| `uct8086.ai.eval.draft-max-turns` | `10` | B1 草稿生成保留的最近 USER turn 数（超出丢弃并标记 `source.truncated`） |
| `uct8086.ai.eval.draft-max-turn-chars` | `4000` | B1 草稿单条脱敏 turn 最大字符数（超出简单截断） |
| `uct8086.ai.eval.draft-max-total-chars` | `12000` | B1 草稿全部 turn 总字符上限（超出截断） |
| `uct8086.ai.eval.canary.enabled` | `false` | B2 定时 synthetic canary 开关（`EVAL_CANARY_ENABLED`）；手动 `POST /api/eval/canary/run` 不受影响 |
| `uct8086.ai.eval.canary.cron` | `0 0 */6 * * *` | Spring 6 位 cron（`EVAL_CANARY_CRON`） |
| `uct8086.ai.eval.canary.suite-id` | `smoke-compliance` | canary 套件 id（`EVAL_CANARY_SUITE`；必须存在于 `SuiteRegistry`） |
| `uct8086.ai.eval.canary.epochs` | `1` | canary epochs（`EVAL_CANARY_EPOCHS`；校验 1..`max-epochs`） |
| `uct8086.ai.eval.canary.name-prefix` | `[CANARY]` | run 名前缀（`EVAL_CANARY_NAME_PREFIX`），最终名 `<prefix> <suiteId> <UTC ISO>` |
| `uct8086.ai.eval.canary.poll-interval-ms` | `3000` | 监控轮询间隔（毫秒；`EVAL_CANARY_POLL_INTERVAL_MS`） |
| `uct8086.ai.eval.canary.timeout-ms` | `1800000` | 监控总超时（毫秒，默认 30 分钟；超时告警 `canary_timeout`；`EVAL_CANARY_TIMEOUT_MS`） |
| `uct8086.ai.eval.canary.alert-webhook-url` | 空 | Webhook URL（空 = 不发送但记录事件/`DISABLED`；`EVAL_CANARY_WEBHOOK_URL`） |
| `uct8086.ai.eval.canary.dashboard-url` | 空 | 可选评测页基址，payload 中拼 `/#/eval?run=<runId>`（`EVAL_CANARY_DASHBOARD_URL`） |
| `uct8086.ai.eval.canary.alert-format` | `json` | `json`（结构化 payload）或 `slack`（`{"text":"..."}`；`EVAL_CANARY_ALERT_FORMAT`） |
| `uct8086.ai.eval.canary.alert-on-gate-fail` | `true` | 门禁失败告警（`EVAL_CANARY_ALERT_ON_GATE_FAIL`） |
| `uct8086.ai.eval.canary.alert-on-regression` | `true` | 兼容基线回归告警（`EVAL_CANARY_ALERT_ON_REGRESSION`） |
| `uct8086.ai.eval.canary.alert-on-run-error` | `true` | run FAILED/CANCELLED 告警（`EVAL_CANARY_ALERT_ON_RUN_ERROR`；超时始终告警） |
| `uct8086.ai.eval.canary.alert-cooldown-seconds` | `1800` | 同 suite Webhook 冷却秒数（`EVAL_CANARY_ALERT_COOLDOWN_SECONDS`；`0`=关闭；仅 SENT/FAILED 锚定冷却） |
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

评测专用账号与迁移：`mofete` / 初始密码 `mofete123`（`ROLE_EVAL`，`display_name=评测专用账号`）由
`docker/mysql/init/init.sql` 与 `docker/mysql/init/migration_add_eval_v2.sql` 幂等 seed；宿主机 MySQL 需手工执行
一次 `migration_add_eval_v2.sql`。`/api/auth/login` 与 `/api/auth/me` 返回 `canEvaluate` 供前端守卫。
B1 自定义/回灌用例表 `eval_custom_case` 由 `docker/mysql/init/migration_add_eval_v3.sql` 幂等建表（`init.sql`
已包含；bundled `migrate.sh` 自动检测/执行；宿主机 MySQL 需手工执行一次 `migration_add_eval_v3.sql`）；
B1 脱敏规则集中在 `EvalRedactor` 常量（非配置项），草稿截断/轮次上限见上表 `draft-*` 配置。
B2 Canary 事件表 `eval_canary_event` 由 `docker/mysql/init/migration_add_eval_v4.sql` 幂等建表（`init.sql`
已包含；bundled `migrate.sh` 自动检测/执行；宿主机 MySQL 需手工执行一次 `migration_add_eval_v4.sql`）。
Canary 告警与冷却口径、Webhook payload 及 CI 门禁脚本说明见 [evaluation.md](./evaluation.md) §4；
部署/迁移步骤（含 bundled 自动执行）见 [deployment.md](./deployment.md) 第 6 节与 6.5。

模型解析说明：理解 / LLM judge / RAG rerank / 记忆整理 / 记忆语义合并与档案合成均显式构造 `OpenAiChatOptions`，统一通过
`ModelOptionResolver` 解析模型（请求模型 → `uct8086.ai.model` → ChatModel 默认选项 →
`spring.ai.openai.chat.options.model` / `SPRING_AI_MODEL`）。Spring AI 内置默认模型
`gpt-5-mini` 不会在未显式配置时被发送；无法解析时理解层返回 `model_unresolved`
PASSTHROUGH，judge/rerank 分别记为 ERROR/降级，记忆整理降级为空 plan（仍推进水位线），
记忆语义合并回落 ADD/不合并，档案合成 no-op。默认 `deepseek-flash` 假设当前 provider
支持该模型，切换 provider 时请覆盖上述配置或设为空回退主模型（记忆相关变量：
`MEMORY_MERGE_MODEL`、`MEMORY_CONSOLIDATION_MODEL`）。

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
| `CONVERSATION_LLM_MODEL` | `deepseek-flash` | 对话理解（query rewrite）快速模型；空 = 回退主模型（`uct8086.ai.conversation.llm-model`） |
| `RAG_RERANK_MODEL` | `deepseek-flash` | RAG 精排快速模型；空 = 回退主模型（`uct8086.ai.rag.rerank-model`） |
| `MEMORY_MERGE_MODEL` | `deepseek-flash` | 记忆语义合并决策 + 用户档案合成快速模型；空 = 回退主模型（`uct8086.ai.memory.semantic-dedupe-model`）；Compose 已透传 |
| `MEMORY_CONSOLIDATION_MODEL` | 空 | 记忆整理（consolidation）模型；空 = 回退主模型（`uct8086.ai.memory.consolidation-model`）；Compose 已透传 |
| `TZ` | `Asia/Shanghai` | 容器/JVM 时区（同时用于 JDBC `serverTimezone`） |
| `LOG_DIR` | `logs`（容器内 `/app/logs`） | 应用日志目录（`logging.file.path` 占位符；本地开发可覆盖，容器内默认 `/app/logs`） |
| `LOG_HOST_DIR` | `./logs` | Docker Compose 宿主机日志目录（挂载到后端容器 `/app/logs`，仅部署脚本/Compose 使用） |
| `JAVA_OPTS` | `MaxRAMPercentage=75%` 等 | 容器运行时 JVM 参数（Dockerfile/Compose） |
| `EVAL_ALLOWED_USERS` | `mofete` | 允许访问 `/api/eval/**` 的用户名（逗号分隔；`uct8086.ai.eval.allowed-usernames`） |
| `EVAL_USERNAME` | `mofete` | 评测专用账号（fixture/trial 执行用户 + CI 门禁登录默认用户名） |
| `EVAL_PASSWORD` | `mofete123`（仅脚本默认） | eval-gate CI/发布门禁脚本登录密码（建议用 secret/环境变量；上线务必修改） |
| `EVAL_BASE_URL` | `http://localhost:9081/api` | eval-gate 脚本默认 API 基址（`deploy --eval-gate` 亦可用 `--eval-base-url`/`-EvalBaseUrl` 覆盖） |
| `EVAL_JUDGE_MODEL` | `deepseek-flash` | 独立 LLM judge 模型（`uct8086.ai.eval.judge-model`；空 = 回退主模型；切换 provider 时需配置有效模型） |
| `EVAL_KEEP_WORKSPACE` | `false` | trial 结束后是否保留 workspace 沙箱（`uct8086.ai.eval.keep-workspace`） |
| `EVAL_WORKSPACE_ROOT` | 空 | 沙箱根目录（`uct8086.ai.eval.workspace-root`；**`application.yml` 中为注释占位符**，需取消注释或 `-Duct8086.ai.eval.workspace-root=...`） |
| `EVAL_SUITE_DIR` | 空 | 外部套件目录（`uct8086.ai.eval.suite-dir`；**`application.yml` 中为注释占位符**，需取消注释或 `-Duct8086.ai.eval.suite-dir=...`） |
| `EVAL_USER_ID` | 空 | 旧版评测专用用户 ID（`uct8086.ai.eval.eval-user-id`；**`application.yml` 中为注释占位符**，需取消注释或 `-D` 传参；优先使用 `EVAL_USERNAME`） |
| `EVAL_CANARY_*` | 见上表 canary 配置 | `EVAL_CANARY_ENABLED/CRON/SUITE/EPOCHS/NAME_PREFIX/POLL_INTERVAL_MS/TIMEOUT_MS/WEBHOOK_URL/ALERT_FORMAT/ALERT_ON_GATE_FAIL/ALERT_ON_REGRESSION/ALERT_ON_RUN_ERROR/ALERT_COOLDOWN_SECONDS/DASHBOARD_URL` 对应 `uct8086.ai.eval.canary.*` |

> **容器环境透传注意**：`docker-compose.yml` 的 `backend.environment` 已显式注入 `SPRING_AI_*`、`OLLAMA_BASE_URL`、`MYSQL_*` 以及 `CONVERSATION_LLM_MODEL`、`RAG_RERANK_MODEL`、`MEMORY_MERGE_MODEL`、`MEMORY_CONSOLIDATION_MODEL`、`EVAL_ALLOWED_USERS`、`EVAL_USERNAME`、`EVAL_JUDGE_MODEL`、`EVAL_KEEP_WORKSPACE`、`EVAL_CANARY_*`（修改 `.env` 后重新 `deploy`/`docker compose up -d` 生效）。`.env` 中 `EVAL_USERNAME`/`EVAL_PASSWORD` 供 `deploy.sh`/`deploy.ps1` 门禁登录读取（`EVAL_BASE_URL` 只从 shell 环境或 `--eval-base-url`/`-EvalBaseUrl` 读取；`scripts/eval-gate.*` 直接运行时只读进程环境变量，不解析 `.env`）。`EVAL_WORKSPACE_ROOT`、`EVAL_SUITE_DIR`、`EVAL_USER_ID` 在 `application.yml` 中为注释占位符，需取消注释或通过 `JAVA_OPTS -D` 传入；其它记忆开关/阈值（`semantic-dedupe-enabled`、`semantic-dedupe-llm-enabled`、`maintenance-semantic-enabled`、`profile-summary-enabled` 等）未单独映射为环境变量，可用 `application.yml`、`JAVA_OPTS -Duct8086.ai.memory.*=...` 或 `docker-compose.override.yml` 覆盖；其它额外变量/覆盖仍可在 `docker-compose.override.yml` 的 `backend.environment` 添加。本机 `mvn spring-boot:run`/IDE 启动可直接读取环境变量。详见 [deployment.md](./deployment.md) 第 4、6.5 节。

容器部署的完整 `.env` 说明见 [deployment.md](./deployment.md)。
