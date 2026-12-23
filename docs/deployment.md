# 容器化部署指南（一键部署）

`java-harness` 支持通过 Docker Compose 一键部署完整前后端及依赖：**MySQL + PostgreSQL/pgvector + Redis + 后端 + 前端（Nginx）**。
本文档覆盖一键脚本、端口、配置、日志、停止/重置以及已有数据库的 `state_json` 迁移。

## 1. 部署拓扑

| 服务 | 镜像 / 构建 | 容器名 | 宿主机端口（默认） | 数据卷 | 健康检查 |
|------|-------------|--------|-------------------|--------|----------|
| `frontend` | `web/Dockerfile`（Node 构建 → `nginx:1.27-alpine`） | `java-harness-frontend` | `0.0.0.0:8081`（`FRONTEND_PORT`） | 无（静态产物在镜像内） | `wget http://127.0.0.1/` |
| `backend` | 根 `Dockerfile`（Maven 构建 → `eclipse-temurin:21-jre`，非 root） | `java-harness-backend` | `127.0.0.1:9081`（`BACKEND_BIND` / `BACKEND_PORT`） | `./logs:/app/logs`（`LOG_HOST_DIR` 可改；应用日志落盘） | `curl http://127.0.0.1:9081/actuator/health` |
| `mysql` | `mysql:8.0` | `java-harness-mysql` | `127.0.0.1:3307`（`MYSQL_HOST_PORT`） | `mysql-data` | `mysqladmin ping` |
| `mysql-migrate` | `mysql:8.0`（一次性迁移） | `java-harness-mysql-migrate` | 无 | 挂载 `docker/mysql/init`（只读） | 退出码 0（`service_completed_successfully`） |
| `postgres` | `pgvector/pgvector:pg16` | `java-harness-postgres` | `127.0.0.1:5433`（`POSTGRES_HOST_PORT`） | `postgres-data` | `pg_isready` |
| `redis` | `redis:7-alpine`（开启 AOF） | `java-harness-redis` | `127.0.0.1:6380`（`REDIS_HOST_PORT`） | `redis-data` | `redis-cli ping` |

- 自定义网络：`harness-net`（bridge）。容器间通过服务名访问：`mysql:3306`、`postgres:5432`、`redis:6379`、`backend:9081`。
- 依赖顺序：`mysql`(healthy) → `mysql-migrate`(completed) → `backend`(healthy) → `frontend`；`mysql/postgres/redis` 均需 healthy 后后端才启动。
- 只有前端默认对外暴露；后端与基础组件默认只绑定 `127.0.0.1`，避免把数据库/Actuator 直接暴露到公网。
- 前端所有接口走同源 `/api`（Nginx 反向代理），`web/src/api/client.js` 的 `baseURL` 与 SSE 请求 `/api/chat/stream` 均已使用相对路径，无需改代码。

## 2. 前置条件

- Docker Engine 24+ 或 Docker Desktop（含 Compose v2，`docker compose version` 可用）。
- 建议至少 4 GB 可用内存；首次构建需下载 Maven/npm 依赖与基础镜像。
- Linux 上请确保当前用户可执行 `docker`（加入 `docker` 组或使用 `sudo`）。
- （可选）宿主机 Ollama + `bge-m3` 模型，用于 Embedding / RAG / 记忆向量检索；未启动 Ollama 时后端仍可启动和对话，RAG 与记忆向量检索会优雅降级（日志 WARN），不会导致主流程不可用。
- LLM API Key（DeepSeek，`SPRING_AI_OPENAI_API_KEY`）。

## 3. 一键部署

### Windows（PowerShell 5.1 / 7+）

```powershell
powershell -ExecutionPolicy Bypass -File .\deploy.ps1
# 如已允许本地脚本执行，也可直接：
.\deploy.ps1
```

### Linux / macOS / Git Bash

```bash
chmod +x deploy.sh && ./deploy.sh
# 或
bash deploy.sh
```

脚本执行内容（可重复执行，幂等）：

1. 检查 `docker`、`docker compose` 以及 Docker daemon 是否可用。
2. `.env` 不存在时从 `.env.example` 复制；若 `SPRING_AI_OPENAI_API_KEY` 为空，交互式终端会提示输入并写回 `.env`（非交互终端则报错退出并提示手动填写）。
3. 按 `.env` 的 `LOG_HOST_DIR`（默认 `./logs`）创建宿主机日志目录；Linux 下会尝试把属主调整为后端容器用户 `10001:10001`（有 sudo/root 权限时），否则回退为对该目录加 `o+wx`，保证容器内非 root 用户可写入日志。
4. 运行 `docker compose config -q` 校验编排文件。
5. 运行 `docker compose up -d --build` 构建并启动全部服务。
6. 轮询各容器健康状态，等待全部 `healthy` 且 `mysql-migrate` 以 0 退出（默认超时 300 秒，可用 `--timeout` / `-TimeoutSeconds` 调整）。
7. 输出前端地址、后端健康检查地址、宿主机日志路径与常用命令。

可选参数：

- 跳过重新构建：`bash deploy.sh --no-build` / `.\deploy.ps1 -NoBuild`
- 自定义超时：`bash deploy.sh --timeout 600` / `.\deploy.ps1 -TimeoutSeconds 600`

### 手动等价命令

```bash
cp .env.example .env
# 编辑 .env，至少填写 SPRING_AI_OPENAI_API_KEY
docker compose config -q
docker compose up -d --build
docker compose ps
```

### 访问

- 前端：<http://localhost:8081>（默认账号 `admin / admin123`，首次登录后请尽快修改；另有测试账号 `Cruise / 321432`）。
- 后端健康检查（仅本机回环）：<http://127.0.0.1:9081/actuator/health>。
- 前端登录依赖 Cookie，经 Nginx 同源转发；浏览器直接访问前端地址即可。

## 4. 环境变量与配置（`.env`）

`.env.example` 已包含全部可配置项；`.env` 含密钥，已被 `.gitignore` 忽略，请勿提交。

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `FRONTEND_PORT` | `8081` | 前端入口宿主机端口（对外） |
| `BACKEND_PORT` | `9081` | 后端宿主机映射端口（默认仅 `127.0.0.1`） |
| `BACKEND_BIND` | `127.0.0.1` | 后端映射绑定地址；设为 `0.0.0.0` 可局域网直连 |
| `LOG_HOST_DIR` | `./logs` | 宿主机日志目录（挂载到后端容器 `/app/logs`，文件为 `uct8086-ai.log`）；可写绝对路径 |
| `MYSQL_HOST_PORT` | `3307` | MySQL 宿主机映射端口（默认 `3307` 避开本机 3306） |
| `POSTGRES_HOST_PORT` | `5433` | PostgreSQL 宿主机映射端口 |
| `REDIS_HOST_PORT` | `6380` | Redis 宿主机映射端口 |
| `TZ` | `Asia/Shanghai` | 容器/JVM 时区（同时影响 JDBC `serverTimezone`） |
| `MYSQL_TZ` | `+08:00` | MySQL 服务端默认时区 |
| `JAVA_OPTS` | `-XX:MaxRAMPercentage=75.0 -XX:InitialRAMPercentage=25.0 -XX:+UseG1GC -Dfile.encoding=UTF-8` | JVM 内存/GC 参数，例如 `-Xms512m -Xmx2g` |
| `SPRING_AI_OPENAI_API_KEY` | 空（必填） | DeepSeek API Key，仅通过环境变量注入 |
| `SPRING_AI_OPENAI_BASE_URL` | `https://api.deepseek.com` | OpenAI 兼容接口地址 |
| `SPRING_AI_MODEL` | `deepseek-v4-pro` | 对话模型 |
| `OLLAMA_BASE_URL` | `http://host.docker.internal:11434` | 宿主机 Ollama 地址（Embedding；Linux 已配置 `host-gateway`） |
| `MYSQL_ROOT_PASSWORD` | `root.2026` | MySQL root 密码（仅首次初始化生效） |
| `MYSQL_DATABASE` | `uct8086_ai` | 业务库名 |
| `MYSQL_USER` | `harness` | 应用数据库账号（不能为 `root`） |
| `MYSQL_PASSWORD` | `harness.2026` | 应用数据库密码 |
| `POSTGRES_USER` | `postgres` | pgvector/PostgreSQL 用户 |
| `POSTGRES_PASSWORD` | `321432` | PostgreSQL 密码 |
| `POSTGRES_DB` | `postgres` | PostgreSQL 数据库 |

说明：

- 修改 `.env` 后重新执行 `deploy` 脚本或 `docker compose up -d` 即可让环境变量生效（Compose 会重建配置变化的容器）。
- **MySQL / PostgreSQL 的账号密码、库名只在数据卷为空时由镜像初始化生效**；已有数据卷修改 `.env` 凭据不会自动变更数据库内账号，需手动改库或重置数据卷。生产部署务必修改默认密码，并同步修改 `.env`。
- `.env` 中的 `MYSQL_USER` / `MYSQL_PASSWORD` 同时驱动后端连接串（`MYSQL_HOST=mysql`、`MYSQL_PORT=3306`）与 `mysql-migrate`。
- 后端连接串已改为环境变量驱动（`MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USER`、`MYSQL_PASSWORD`、`REDIS_HOST`、`REDIS_PORT`、`PGVECTOR_HOST`、`PGVECTOR_PORT`、`PGVECTOR_DB`、`PGVECTOR_USER`、`PGVECTOR_PASSWORD`），未设置时仍回退本机默认值，兼容本机直接 `mvn spring-boot:run` 开发。
- 应用日志目录由 `LOG_DIR` 控制：本地默认 `./logs`（相对启动工作目录），容器内由 Dockerfile/Compose 固定为 `/app/logs`，并通过 `LOG_HOST_DIR` 挂载到宿主机（默认 `./logs`）。日志格式/级别/滚动策略见 [configuration.md](./configuration.md)。
- 如需更换 npm/maven 镜像源：前端可在构建时传 `--build-arg NPM_REGISTRY=...` / `PNPM_VERSION=...`；后端编辑 `docker/maven-settings.xml`。
- 如需持久化 `.uct8086`（系统技能 / MCP 文件配置）到宿主机，可新建 `docker-compose.override.yml` 添加 bind mount；注意后端以非 root（uid 10001）运行，Linux 宿主机目录需 `chown -R 10001:10001` 对应目录。日志目录已默认挂载，无需再写 override；如手动执行 `docker compose up`（不经 deploy 脚本），请先执行 `mkdir -p logs && sudo chown -R 10001:10001 logs`（无 root 权限时可用 `chmod o+wx logs` 让容器用户可写）：

  ```yaml
  services:
    backend:
      volumes:
        - ./.uct8086:/app/.uct8086
  ```

## 5. 日常运维

### 查看状态与健康

```bash
docker compose ps
docker inspect -f '{{.Name}} {{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}}' \
  java-harness-mysql java-harness-mysql-migrate java-harness-postgres java-harness-redis java-harness-backend java-harness-frontend
curl -fsS http://127.0.0.1:9081/actuator/health
```

### 查看日志

后端同时输出到控制台（Docker 日志）与文件（应用日志）。应用日志默认写入容器内 `/app/logs/uct8086-ai.log`，并通过 bind mount 映射到宿主机 `LOG_HOST_DIR`（默认 `./logs/uct8086-ai.log`），可直接在宿主机查看：

```bash
# 宿主机查看应用日志（默认 ./logs/uct8086-ai.log；LOG_HOST_DIR 可改）
tail -f logs/uct8086-ai.log
ls -lh logs/                            # 当前文件 + 滚动历史 uct8086-ai.yyyy-MM-dd.i.log
```

```powershell
# Windows PowerShell 查看应用日志
Get-Content -Wait -Tail 100 .\logs\uct8086-ai.log
Get-ChildItem .\logs
```

```bash
# Docker 控制台日志（与文件内容一致，可用于不挂载宿主机目录的排障）
docker compose logs -f backend         # 后端（含 Agent 调用/工具执行日志）
docker compose logs -f frontend        # Nginx 访问/代理日志
docker compose logs --tail=100 mysql-migrate   # 迁移结果
docker compose logs -f mysql postgres redis
```

日志滚动与保留（`src/main/resources/logback-spring.xml`）：当前文件 `uct8086-ai.log` 达到 50MB 或跨天滚动为 `uct8086-ai.yyyy-MM-dd.i.log`（不压缩），最多保留 30 天、历史文件总大小上限 5GB。日志级别与输出格式在 `application.yml` 的 `logging.level` / `logging.pattern` 中配置。

清理日志（宿主机文件，`docker compose down` 不会删除 bind mount 中的日志）：

```bash
# 仅删除历史滚动文件（容器运行中通常可直接执行）
rm -f logs/uct8086-ai.20*.log
# 清空当前日志：建议先停后端再删除/截断，避免 Windows 文件占用
docker compose stop backend
rm -f logs/uct8086-ai*.log
docker compose start backend
```

### 更新 / 重启

```bash
# 代码变更后重新构建并滚动重建（幂等，可反复执行）
.\deploy.ps1                 # Windows PowerShell
bash deploy.sh               # Linux / Git Bash
# 仅重启某个服务
docker compose restart backend
# 仅更新基础镜像
docker compose pull && docker compose up -d
```

### 停止

```bash
docker compose stop          # 仅停止容器，保留容器/网络/数据卷
docker compose down          # 停止并删除容器/网络，保留数据卷（MySQL/PG/Redis 数据保留）
```

### 重置数据

```bash
docker compose down -v       # 删除容器、网络以及 mysql-data / postgres-data / redis-data 数据卷
docker compose up -d --build # 重新初始化：MySQL 首次启动执行 init.sql 建出完整 schema（含 state_json）
```

只重置某一个组件时可先 `docker compose down`，再删除对应数据卷（卷名可用 `docker volume ls | grep java-harness` 查看，例如 `java-harness_mysql-data`），然后重新启动。**此操作会清空数据库，请先备份。**

## 6. 已有数据库升级（`state_json` 迁移）

背景：多轮会话改写功能为 `harness_session` 增加了 `state_json LONGTEXT NULL` 列。新库由 `docker/mysql/init/init.sql` 一次建出完整 schema（已包含 `state_json`）；旧库需要执行 `docker/mysql/init/migration_add_session_state.sql`（以及更早版本缺少的 `migration_add_internal.sql`、`migration_add_user_id.sql`）。

### 场景 A：本 Compose 管理的已有 `mysql-data` 数据卷（自动升级）

`docker compose up -d` 时，`mysql-migrate` 服务会在 `mysql` 健康后运行 `docker/mysql/migrate.sh`：

1. 查询 `information_schema.COLUMNS` 判断缺列；
2. 按顺序执行缺失的迁移：`migration_add_user_id.sql` → `migration_add_internal.sql` → `migration_add_session_state.sql`（注意 `state_json` 建在 `internal` 之后）；
3. 已存在则打印 `skip ... (column already exists)`，全部存在时不做任何 DDL，幂等；
4. 校验 `harness_session.state_json` 最终存在，否则以非 0 退出，后端不会在 schema 不完整时启动。

```bash
docker compose up -d
docker compose logs mysql-migrate
# 期望看到 skip 或 applying 日志，以及 "schema is up to date (harness_session.state_json present)."
```

`docker/mysql/init` 目录在 compose 中只把 `init.sql` 挂载为 `/docker-entrypoint-initdb.d/01-init.sql`，其余 `migration_*.sql` 由 `mysql-migrate` 按需执行，避免新库重复执行 `ALTER TABLE` 报 Duplicate column。

### 场景 B：已有外部 / 宿主机 MySQL（手动升级）

先备份：

```bash
mysqldump -h 127.0.0.1 -P 3306 -u root -p --single-transaction --no-tablespaces uct8086_ai > backup_uct8086_ai.sql
```

执行迁移（旧库若同时缺少 `internal` / `user_id`，请先依次执行对应迁移脚本）：

```bash
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_session_state.sql
# 验证列已存在
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai -e "SHOW COLUMNS FROM harness_session LIKE 'state_json';"
```

也可通过容器内的 MySQL 客户端执行（适用于已有 Compose 数据卷但想手工补执行）：

```bash
# Git Bash / Linux
docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot uct8086_ai' \
  < docker/mysql/init/migration_add_session_state.sql
```

```powershell
# Windows PowerShell
Get-Content -Raw docker/mysql/init/migration_add_session_state.sql |
  docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot uct8086_ai'
```

注意：MySQL 8 不支持 `ADD COLUMN IF NOT EXISTS`，手动迁移脚本只在确认缺列时执行一次；重复执行会报 `Duplicate column name`。`migrate.sh` 已做前置检查，可安全重复运行。

### 场景 C：把旧外部库数据迁入 Compose 的 MySQL

1. 旧库先备份并执行上述迁移（或迁移后再导入均可，导入后 `mysql-migrate` 会补齐缺列）；
2. 启动容器 MySQL：`docker compose up -d mysql mysql-migrate`，等待健康；
3. 导出旧库：`mysqldump -h <old-host> -P <old-port> -u <user> -p --single-transaction --no-tablespaces uct8086_ai > old_uct8086_ai.sql`；
4. 导入容器库：
   ```bash
   docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot uct8086_ai' < old_uct8086_ai.sql
   ```
   （PowerShell 用 `Get-Content -Raw old_uct8086_ai.sql | docker compose exec -T ...`）
5. 启动全栈：`docker compose up -d`，`mysql-migrate` 会校验/补齐 `state_json`。

## 7. 镜像与关键实现说明

### 后端（根 `Dockerfile`）

- 多阶段：`maven:3.9-eclipse-temurin-21` 构建 → `eclipse-temurin:21-jre` 运行。
- 依赖缓存：先复制 `pom.xml` 执行 `dependency:go-offline`，并使用 BuildKit cache mount `/root/.m2/repository`；`docker/maven-settings.xml` 使用阿里云 Maven 镜像（可按需修改）。
- 运行时：非 root 用户 `harness`（uid/gid 10001），`/app/logs`、`/app/.uct8086` 可写；`LOG_DIR=/app/logs` 为默认日志目录（Compose 挂载到宿主机 `LOG_HOST_DIR`，默认 `./logs`）；`TZ` 可配置（默认 `Asia/Shanghai`），`LANG/LC_ALL=C.UTF-8`，JVM `-Dfile.encoding=UTF-8`，`JAVA_OPTS` 可配置（默认 `MaxRAMPercentage=75%`、G1GC）。
- 日志：`logback-spring.xml` 同时挂载 `CONSOLE` 与滚动文件 `FILE`（`${LOG_DIR}/uct8086-ai.log`，50MB/30 天/5GB，不压缩），根级别 `INFO`，控制台/文件格式分别由 `logging.pattern.console` / `logging.pattern.file` 控制。
- 健康检查：`/actuator/health`（`SecurityConfig` 已 `permitAll`），Dockerfile 与 Compose 均配置 `HEALTHCHECK`。
- 运行时包含 `bash`、`curl` 等基础工具，但为最小化 JRE 镜像，未安装 Python/Node/Maven/Git；Agent 的 `bash` 工具只能使用镜像内已有命令，如需扩展请自行在 Dockerfile 增加。

### 前端（`web/Dockerfile` + `web/nginx.conf`）

- 构建：`node:22-alpine` + `pnpm@12.29.0`（可通过 build args `NPM_REGISTRY` / `PNPM_VERSION` 覆盖；默认使用 npmmirror），`pnpm install --frozen-lockfile` 后 `pnpm build`。
- 运行：`nginx:1.27-alpine` 托管 `dist/`。
- 关键 Nginx 配置：
  - SPA fallback：`try_files $uri $uri/ /index.html;`（Vue Router history 模式）。
  - `/api/` 反向代理到 `http://backend:9081`，`Host` 使用 `$http_host`（保留端口，保证与浏览器 `Origin` 同源，避免 Spring CORS 拦截）。
  - SSE `/api/chat/stream`：`proxy_http_version 1.1`、`proxy_set_header Connection ""`、`proxy_buffering off`、`proxy_request_buffering off`、`proxy_cache off`、`proxy_read_timeout/proxy_send_timeout/send_timeout 3600s`、`chunked_transfer_encoding on`，保证 token 级流式输出不被缓冲或超时掐断（后端 `SseEmitter` 超时 30 分钟）。
  - `/assets/`（Vite 带 hash 产物）长缓存；`index.html` 不缓存。

## 8. 故障排查与已知局限

- **Docker daemon 不可用**：脚本会提示 `Docker daemon is not reachable`；请先启动 Docker Desktop 或 `dockerd`。`docker compose config -q` 本身不依赖 daemon，可在无 daemon 时做静态校验。
- **端口占用**：修改 `.env` 中 `FRONTEND_PORT` / `MYSQL_HOST_PORT` / `POSTGRES_HOST_PORT` / `REDIS_HOST_PORT` 等。默认宿主机端口已避开常见占用：前端 `8081`、MySQL `3307`、PostgreSQL `5433`、Redis `6380`、后端 `9081`（仅回环）；如宿主机无冲突可自行改回常用端口。
- **后端一直不健康**：`docker compose logs backend` 查看；常见原因为未填写 `SPRING_AI_OPENAI_API_KEY`、MySQL 初始化失败或凭据与已有数据卷不一致。
- **宿主机 `./logs` 没有日志或容器报权限错误**：确认 `.env` 的 `LOG_HOST_DIR` 指向的目录存在且可写；后端以 uid/gid `10001` 运行，Linux 下执行 `sudo chown -R 10001:10001 logs`（或 `chmod o+wx logs`）后重启后端（`docker compose restart backend`）。若通过 `docker compose up` 手动启动且目录不存在，Docker 可能以 root 创建该目录，同样需要处理权限。也可用 `docker compose logs backend` / `docker compose exec backend ls -l /app/logs` 进一步确认。
- **日志占用磁盘过多**：日志保留 30 天且历史总大小上限 5GB；可删除历史滚动文件 `logs/uct8086-ai.20*.log`，或按需调小 `src/main/resources/logback-spring.xml` 的 `maxHistory` / `totalSizeCap`。
- **`mysql-migrate` 失败**：查看 `docker compose logs mysql-migrate`；确认 `harness_session` 表存在；若使用已有数据卷且数据卷内的 MySQL 账号与 `.env` 不一致，需要用 root 登录容器手动同步账号或重置数据卷。
- **Ollama**：未在 Compose 中启动；默认通过 `host.docker.internal:11434` 访问宿主机 Ollama。未运行 Ollama 时对话主流程可用，但知识库 RAG / 记忆向量检索不可用（相关异常捕获后降级）。
- **前端 `dist` / `node_modules`**：已通过 `.dockerignore` 排除，镜像内始终重新构建。
- **Windows 脚本**：`deploy.ps1` 仅使用 ASCII 输出以兼容 Windows PowerShell 5.1；`deploy.sh` 为 LF 行尾，可在 Git Bash / WSL / Linux 运行。
- **未在本环境实际启动容器**：若开发机 Docker daemon 未启动，只能做 `docker compose config` 与静态校验；请在具备 Docker daemon 的机器上执行首次 `deploy` 验证镜像构建与健康状态。
