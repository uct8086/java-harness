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

## 查询改写（Query Rewrite）

规则快路径优先；当上一轮 `ConversationState` 为空、无历史消息、规则结果无澄清且未改写、
且 query 不含会话依赖信号（指代/省略/承接词，见 `HybridQueryRewriter.looksStandalone`）时，
独立完整问题直接返回规则结果并跳过 LLM（日志 `[QUERY-REWRITE-LLM] skipped ...
reason=standalone_query`）。有上下文/依赖信号时仍走 LLM 兜底；LLM 调用超时/异常/非法 JSON
回退到规则结果，不阻断对话。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.rewrite-llm-enabled` | `true` | 是否启用 LLM query rewrite 兜底（false = 仅规则改写，永不调用模型） |
| `uct8086.ai.rewrite-confidence-threshold` | `0.6` | LLM 改写最低置信度；低于阈值保留原 query/状态并生成 `pendingClarify` |
| `uct8086.ai.rewrite-history-messages` | `6` | 传给 LLM 改写的最近 user/assistant 历史消息条数（每条会截断） |
| `uct8086.ai.rewrite-timeout-ms` | `8000` | LLM 改写调用超时（毫秒），使用虚拟线程执行器 + `Future.get(timeout)`；超时/异常/非法 JSON 回退规则结果 |

## 成本配额 / 熔断

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.cost-alert-enabled` | `true` | 成本告警开关 |
| `uct8086.ai.session-cost-warn-threshold` | `5.0` | 会话成本告警阈值（元） |
| `uct8086.ai.session-cost-hard-limit` | `0.0` | 会话成本硬上限（0=禁用） |
| `uct8086.ai.user-cost-hard-limit` | `0.01` | 用户总成本硬上限，超限熔断（0=禁用） |
| `uct8086.ai.cost-breaker-enabled` | `true` | 成本熔断开关 |

## 记忆自动总结

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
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
