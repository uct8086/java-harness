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

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `MYSQL_HOST` / `MYSQL_PORT` | `127.0.0.1` / `3306` | MySQL 主机与端口 |
| `MYSQL_DATABASE` | `uct8086_ai` | 业务库名 |
| `MYSQL_USER` / `MYSQL_PASSWORD` | `root` / `root.2026` | MySQL 账号密码 |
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
