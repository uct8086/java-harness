# 容器化部署指南（一键部署）

`java-harness` 支持通过 Docker Compose 一键部署完整前后端及依赖。**默认模式直连宿主机本地 MySQL（`host.docker.internal:3306`）**，容器编排只包含 `postgres`/pgvector + `redis` + `backend` + `frontend` 4 个服务；没有本地 MySQL 的机器可追加可选 override 文件，额外启动内置 `mysql` + `mysql-migrate`（映射 `127.0.0.1:3307`）。

> 存储定位：**MySQL = 业务真相源**（知识文档/chunk 原文、版本、权限、Memory 事实/历史等）；**PostgreSQL + pgvector = 派生向量索引**（只存 embedding 与必要过滤/版本字段，不存原文，可随时从 MySQL 重建）。向量索引默认写入 `public.harness_vector_index`（`docker/postgres/init/02-vector-index.sql` 幂等建表），旧 `public.vector_store` / `knowledge_chunk_vec` 不再用于新读写且不会被自动删除。
本文档覆盖一键脚本、两种 MySQL 模式、端口、配置、日志、停止/重置以及已有数据库的迁移。

## 1. 部署拓扑

默认模式（宿主机 MySQL，4 个服务，`docker-compose.yml`）：

| 服务 | 镜像 / 构建 | 容器名 | 宿主机端口（默认） | 数据卷 | 健康检查 |
|------|-------------|--------|-------------------|--------|----------|
| `frontend` | `web/Dockerfile`（Node 构建 → `nginx:1.27-alpine`） | `java-harness-frontend` | `0.0.0.0:8081`（`FRONTEND_PORT`） | 无（静态产物在镜像内） | `wget http://127.0.0.1/` |
| `backend` | 根 `Dockerfile`（Maven 构建 → `eclipse-temurin:21-jre`，非 root） | `java-harness-backend` | `127.0.0.1:9081`（`BACKEND_BIND` / `BACKEND_PORT`） | `./logs:/app/logs`（`LOG_HOST_DIR` 可改；应用日志落盘） | `curl http://127.0.0.1:9081/actuator/health` |
| `postgres` | `pgvector/pgvector:pg16` | `java-harness-postgres` | `127.0.0.1:5433`（`POSTGRES_HOST_PORT`） | `postgres-data` | `pg_isready` |
| `redis` | `redis:7-alpine`（开启 AOF） | `java-harness-redis` | `127.0.0.1:6380`（`REDIS_HOST_PORT`） | `redis-data` | `redis-cli ping` |

可选内置 MySQL override（`docker-compose.bundled-mysql.yml`，与 base 合并后共 6 个服务）：

| 服务 | 镜像 / 构建 | 容器名 | 宿主机端口（默认） | 数据卷 | 健康检查 |
|------|-------------|--------|-------------------|--------|----------|
| `mysql` | `mysql:8.0` | `java-harness-mysql` | `127.0.0.1:3307`（`MYSQL_HOST_PORT`） | `mysql-data` | `mysqladmin ping` |
| `mysql-migrate` | `mysql:8.0`（一次性迁移） | `java-harness-mysql-migrate` | 无 | 挂载 `docker/mysql/init`（只读） | 退出码 0（`service_completed_successfully`） |

- 默认拓扑：`postgres + redis → backend (host MySQL host.docker.internal:3306) → frontend`；base compose 不包含 `mysql`/`mysql-migrate`，也不声明 `mysql-data` 卷。
- 可选 bundled 拓扑：`mysql (healthy) → mysql-migrate (completed) → backend`，与 `postgres`/`redis` 一起等待就绪后启动 `frontend`。
- 自定义网络：`harness-net`（bridge）。默认模式下容器间通过服务名访问 `postgres:5432`、`redis:6379`、`backend:9081`，后端经 `extra_hosts: host.docker.internal:host-gateway` 访问宿主机 MySQL `3306`（可用 `.env` 的 `MYSQL_HOST`/`MYSQL_PORT` 覆盖）；bundled 模式下额外通过 `mysql:3306` 访问内置 MySQL。
- 依赖顺序（默认模式）：`postgres`/`redis`(healthy) → `backend`(healthy) → `frontend`。
- 依赖顺序（bundled 模式）：`mysql`(healthy) → `mysql-migrate`(completed) → `backend`(healthy) → `frontend`；`mysql`/`postgres`/`redis` 均 healthy 且迁移成功退出后后端才启动。override 将 `backend` 的 `MYSQL_HOST` 覆盖为 `mysql`、`MYSQL_PORT` 覆盖为 `"3306"`、`MYSQL_USER`/`MYSQL_PASSWORD` 覆盖为 `BUNDLED_MYSQL_USER`/`BUNDLED_MYSQL_PASSWORD`，并追加 `mysql`/`mysql-migrate` 到 `depends_on`（base 的 `postgres`/`redis` 依赖合并保留）。
- 只有前端默认对外暴露；后端与基础组件默认只绑定 `127.0.0.1`，避免把数据库/Actuator 直接暴露到公网。
- 前端所有接口走同源 `/api`（Nginx 反向代理），`web/src/api/client.js` 的 `baseURL` 与 SSE 请求 `/api/chat/stream` 均已使用相对路径，无需改代码。

## 2. 前置条件

- Docker Engine 24+ 或 Docker Desktop（含 Compose v2，`docker compose version` 可用）。
- 建议至少 4 GB 可用内存；首次构建需下载 Maven/npm 依赖与基础镜像。
- Linux 上请确保当前用户可执行 `docker`（加入 `docker` 组或使用 `sudo`）。
- **宿主机 MySQL（默认模式必选）**：
  - MySQL 8.x，监听 `3306`（或与 `.env` 的 `MYSQL_PORT` 一致），允许来自 Docker 容器的连接（不要只监听 `127.0.0.1`）。Windows/macOS Docker Desktop 由内置 DNS 解析 `host.docker.internal`；Linux 由 compose 的 `extra_hosts: host.docker.internal:host-gateway` 映射到宿主机桥接网关。
  - 已创建业务库 `uct8086_ai` 并执行 `docker/mysql/init/init.sql`；已有旧库按第 6 节按需执行 `migration_add_*.sql`。
  - 创建/授权允许容器访问的账号（宿主机 `root` 常仅允许 `localhost`，容器内访问需显式授权 `'%'` 或对应容器网段）：

    ```sql
    CREATE USER 'harness'@'%' IDENTIFIED BY 'harness.2026';
    GRANT ALL PRIVILEGES ON uct8086_ai.* TO 'harness'@'%';
    FLUSH PRIVILEGES;
    ```

    然后把 `.env` 中 `MYSQL_USER` / `MYSQL_PASSWORD` 改为本机实际（已授权的）账号信息；`MYSQL_HOST` 默认 `host.docker.internal`、`MYSQL_PORT` 默认 `3306`。
  - 若容器内 `host.docker.internal` 解析异常，可在 `.env` 把 `MYSQL_HOST` 改为宿主机桥接网关 IP（Linux 常见 `172.17.0.1`，可用 `ip addr show docker0` 或 `docker network inspect java-harness_harness-net` 确认）。
  - 本仓库根目录当前不含 `.env`，deploy 脚本首次运行会从 `.env.example` 复制生成；请按本机宿主机 MySQL 实际凭据核对 `MYSQL_*`。
- **可选内置 MySQL（没有本地 MySQL 的机器）**：无需宿主机 MySQL，通过 `-BundledMysql` / `--bundled-mysql` 或 `docker-compose.bundled-mysql.yml` 启动自带的 `mysql`（8.0）+ `mysql-migrate` 容器。
- （可选）宿主机 Ollama + `bge-m3` 模型，用于 Embedding / RAG / 记忆向量检索；未启动 Ollama 时后端仍可启动和对话，RAG 与记忆向量检索会优雅降级（日志 WARN），不会导致主流程不可用。
- 向量索引表由 `docker/postgres/init/02-vector-index.sql` 在新数据卷首次启动时幂等创建；已有数据卷可手工执行（见 §6）或依赖 `VECTOR_AUTO_CREATE_SCHEMA=true` 应用首次使用时自动建表。`VECTOR_STORE_ENABLED=false` 可完全关闭语义向量索引，仅保留 MySQL FULLTEXT/LIKE 词面检索。
- LLM API Key（DeepSeek，`SPRING_AI_OPENAI_API_KEY`）。

## 3. 一键部署

### 默认模式：连接宿主机 MySQL

#### Windows（PowerShell 5.1 / 7+）

```powershell
powershell -ExecutionPolicy Bypass -File .\deploy.ps1
# 如已允许本地脚本执行，也可直接：
.\deploy.ps1
```

#### Linux / macOS / Git Bash

```bash
chmod +x deploy.sh && ./deploy.sh
# 或
bash deploy.sh
```

### 可选模式：内置 MySQL（无本地 MySQL 时）

```powershell
# Windows PowerShell
.\deploy.ps1 -BundledMysql
# 等价手动命令
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d --build
```

```bash
# Linux / macOS / Git Bash
bash deploy.sh --bundled-mysql
# 等价手动命令
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d --build
```

脚本执行内容（可重复执行，幂等）：

1. 检查 `docker`、`docker compose` 以及 Docker daemon 是否可用。
2. `.env` 不存在时从 `.env.example` 复制；若 `SPRING_AI_OPENAI_API_KEY` 为空，交互式终端会提示输入并写回 `.env`（非交互终端则报错退出并提示手动填写）。默认模式请同时确认 `.env` 的 `MYSQL_HOST`/`MYSQL_PORT`/`MYSQL_DATABASE`/`MYSQL_USER`/`MYSQL_PASSWORD` 指向宿主机 MySQL 实际凭据。
3. 按 `.env` 的 `LOG_HOST_DIR`（默认 `./logs`）创建宿主机日志目录；Linux 下会尝试把属主调整为后端容器用户 `10001:10001`（有 sudo/root 权限时），否则回退为对该目录加 `o+wx`，保证容器内非 root 用户可写入日志。
4. 组合 compose 参数并打印当前 MySQL 模式：默认 `docker compose -f docker-compose.yml`（日志显示 `MySQL mode: host MySQL at <MYSQL_HOST>:<MYSQL_PORT>`）；`-BundledMysql` / `--bundled-mysql` 时为 `docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml`（日志显示 `bundled container`）。后续 `config`/`up`/`ps`/`logs` 全部复用这组参数。
5. 发布审批门（默认关闭）：传 `--require-approval` / `-RequireApproval` 时必须提供非空审批人/审批单号（`--approved-by` / `-ApprovedBy`，或环境变量 `DEPLOY_APPROVAL_ID` / `RELEASE_APPROVAL_ID`），否则在任何容器/镜像变更前直接拒绝并 exit 非 0（详见 6.6）。
6. 运行 `docker compose ... config -q` 校验编排文件（只读，不修改容器/镜像）。
7. 部署前快照与版本化：读取当前正在运行的 `java-harness-backend`/`java-harness-frontend` 容器镜像 ID，用 `docker tag` 备份为 `java-harness-backend:rollback-<UTC时间戳>` / `java-harness-frontend:rollback-<UTC时间戳>`；首次部署无旧镜像时明确记录并跳过回滚快照。状态写入 `.deploy-state/state.json`（已在 `.gitignore`，不含 secret）。
8. 运行 `docker compose ... up -d --remove-orphans`（默认带 `--build`，`--no-build` / `-NoBuild` 时跳过构建）。`--remove-orphans` 在从旧版内置 MySQL stack 切回宿主机模式时会清理不再属于当前编排的旧 `mysql`/`mysql-migrate` 孤儿容器，但不会删除任何数据卷。
9. 健康等待：默认模式只等待 `postgres`、`redis`、`backend`、`frontend` 全部 `healthy`（不再检查 `java-harness-mysql`/`java-harness-mysql-migrate`）；bundled 模式额外等待 `mysql` healthy 并检查 `mysql-migrate` 以 0 退出，迁移失败会打印日志并失败。默认超时 300 秒，可用 `--timeout` / `-TimeoutSeconds` 调整。
10. 可选评测门禁（默认关闭）：传 `--eval-gate` / `-EvalGate` 时，在健康等待成功后调用 `scripts/eval-gate.sh` / `scripts/eval-gate.ps1`；门禁通过继续，失败/超时打印 `[deploy] ERROR: eval gate failed ...` 并触发自动回滚（默认开启）后以退出码 1 结束（不会再输出成功摘要）。凭据优先取环境变量 `EVAL_USERNAME`/`EVAL_PASSWORD`，其次 `.env`，最后脚本默认（`mofete`/`mofete123`，上线请修改）。
11. 成功后给新运行的 backend/frontend 镜像打版本 tag（`<repo>:<git短sha>`；无 git 仓库/无提交时回退为 `<repo>:<UTC时间戳>`），并更新 `.deploy-state/state.json` 的 `knownGood`（含当前/上次成功部署的 git sha、镜像 tag/id、时间、审批信息、eval gate 结果、脚本版本）。失败/回滚只更新 `lastAttempt` 与 `rollbackSnapshot`，**不会**把失败版本写入 `knownGood`。
12. 自动回滚（默认开启）：若 `docker compose up` 失败、健康检查失败或 `--eval-gate` 失败，脚本默认把备份镜像 tag 回 compose 镜像名后执行 `docker compose ... up -d --no-build --remove-orphans` 并再次健康检查；回滚成功或失败都会明确打印并以非 0 退出（可用 `--no-auto-rollback` / `-NoAutoRollback` 关闭；详见 6.6）。**仅镜像级回滚：不删除数据卷、不回滚 DB 数据/迁移。**
13. 输出前端地址、后端健康检查地址、宿主机日志路径、状态文件、镜像版本 tag、回滚镜像与按模式区分的 Stop/Reset 命令（默认 reset 只删 PostgreSQL/Redis 卷；bundled 额外删除 `mysql-data`）。

可选参数：

- 跳过重新构建：`bash deploy.sh --no-build` / `.\deploy.ps1 -NoBuild`
- 启用内置 MySQL：`bash deploy.sh --bundled-mysql` / `.\deploy.ps1 -BundledMysql`
- 自定义超时：`bash deploy.sh --timeout 600` / `.\deploy.ps1 -TimeoutSeconds 600`
- 部署后运行评测门禁（可选）：

  ```bash
  # bash：套件/epochs/base-url/超时/报告目录/忽略回归均可覆盖
  EVAL_PASSWORD='change-me' bash deploy.sh --eval-gate \
    --eval-suite conversation-understanding --eval-epochs 3 \
    --eval-base-url http://localhost:9081/api --eval-timeout 1800 \
    --eval-report-dir eval-reports
  ```

  ```powershell
  $env:EVAL_PASSWORD = 'change-me'
  .\deploy.ps1 -EvalGate -EvalSuite conversation-understanding -EvalEpochs 3 `
    -EvalBaseUrl http://localhost:9081/api -EvalTimeoutSeconds 1800 `
    -EvalReportDir eval-reports
  ```

  `--eval-ignore-regression` / `-EvalIgnoreRegression` 只忽略基线回归阻断，门禁失败仍会失败。

- 发布审批、仅预览与手动回滚（推荐生产组合 `--require-approval --eval-gate`）：

  ```bash
  # 推荐：审批门 + 部署后评测门禁 + 失败自动回滚
  DEPLOY_APPROVAL_ID=REL-2026-001 bash deploy.sh --require-approval --eval-gate
  # 或显式审批人
  bash deploy.sh --require-approval --approved-by alice --approval-id REL-2026-001 --eval-gate
  # 仅打印计划（不修改容器/镜像/状态），便于人工确认
  bash deploy.sh --require-approval --approved-by alice --eval-gate --dry-run
  # 手动恢复到最近一次回滚快照（仅镜像；DB 不回滚）
  bash deploy.sh --rollback
  ```

  PowerShell 等价参数见 6.6 对照表。完整设计、状态文件结构、限制与测试方法见 6.6。

### 手动等价命令

默认（宿主机 MySQL）：

```bash
cp .env.example .env
# 编辑 .env：至少填写 SPRING_AI_OPENAI_API_KEY，并确认 MYSQL_HOST/MYSQL_PORT/MYSQL_USER/MYSQL_PASSWORD 指向本机宿主机 MySQL
docker compose config -q
docker compose up -d --build
docker compose ps
```

可选内置 MySQL：

```bash
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml config -q
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d --build
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml ps
```

### 访问

- 前端：<http://localhost:8081>（默认账号 `admin / admin123`，首次登录后请尽快修改；另有测试账号 `Cruise / 321432`；**评测专用账号 `mofete / mofete123`**（`ROLE_EVAL`，仅该账号/允许名单可见「评测」菜单与 `/eval`，上线务必修改密码，见 6.5））。
- 后端健康检查（仅本机回环）：<http://127.0.0.1:9081/actuator/health>。
- 前端登录依赖 Cookie，经 Nginx 同源转发；浏览器直接访问前端地址即可。

### 旧版运行中的 stack 切换（旧默认包含内置 MySQL）

旧版本默认在 compose 中启动 `java-harness-mysql`（宿主机 `3307`）与 `java-harness-mysql-migrate`。升级后 base compose 不再包含这两个服务，默认改为连接宿主机 MySQL `3306`：

1. 先备份并确认数据：如宿主机 MySQL 还没有旧数据，可从旧容器导出后导入（仅作示例，请先核对旧容器状态并备份）：
   ```bash
   docker exec java-harness-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot --single-transaction --no-tablespaces uct8086_ai' > backup_uct8086_ai.sql
   mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < backup_uct8086_ai.sql
   ```
2. 按第 2、6 节在宿主机 MySQL 建库、执行 `init.sql` 或增量迁移并授权；更新 `.env` 的 `MYSQL_HOST`/`MYSQL_PORT`/`MYSQL_DATABASE`/`MYSQL_USER`/`MYSQL_PASSWORD` 为宿主机实际凭据。
3. 重新执行 `.\deploy.ps1` / `bash deploy.sh` 或 `docker compose up -d --build --remove-orphans`。`--remove-orphans` 会移除旧 `java-harness-mysql`、`java-harness-mysql-migrate` 容器；**不会**自动删除旧数据卷 `java-harness_mysql-data`（保留以便备份/回滚，确认无用后可手动 `docker volume rm java-harness_mysql-data`）。
4. 若希望保留一键自包含行为，直接使用 `-BundledMysql` / `--bundled-mysql` 或叠加 override 文件启动，继续沿用 `mysql-data` 卷与原有迁移逻辑。

注意：直接运行 `docker compose up -d`（不带 `--remove-orphans`）不会自动清理旧容器。本次配置改造未重启/停止任何正在运行的容器，实际切换请在方便窗口手动执行。

## 4. 环境变量与配置（`.env`）

`.env.example` 已包含全部可配置项；`.env` 含密钥，已被 `.gitignore` 忽略，请勿提交。

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `FRONTEND_PORT` | `8081` | 前端入口宿主机端口（对外） |
| `BACKEND_PORT` | `9081` | 后端宿主机映射端口（默认仅 `127.0.0.1`） |
| `BACKEND_BIND` | `127.0.0.1` | 后端映射绑定地址；设为 `0.0.0.0` 可局域网直连 |
| `LOG_HOST_DIR` | `./logs` | 宿主机日志目录（挂载到后端容器 `/app/logs`，文件为 `uct8086-ai.log`）；可写绝对路径 |
| `POSTGRES_HOST_PORT` | `5433` | PostgreSQL 宿主机映射端口 |
| `REDIS_HOST_PORT` | `6380` | Redis 宿主机映射端口 |
| `MYSQL_HOST` | `host.docker.internal` | 默认模式后端访问宿主机 MySQL 的主机名（容器内使用；Linux 由 `extra_hosts` 映射 `host-gateway`） |
| `MYSQL_PORT` | `3306` | 默认模式后端访问宿主机 MySQL 的端口 |
| `MYSQL_DATABASE` | `uct8086_ai` | 业务库名（两种模式共用） |
| `MYSQL_USER` | `root` | 默认模式连接宿主机 MySQL 的账号（按本机实际凭据修改；bundled 模式下 backend 改用 `BUNDLED_MYSQL_USER`） |
| `MYSQL_PASSWORD` | `root.2026` | 默认模式连接宿主机 MySQL 的密码（按本机实际凭据修改） |
| `MYSQL_HOST_PORT` | `3307` | 仅 bundled 模式：内置 MySQL 的宿主机映射端口（默认 `3307` 避开宿主机 `3306`） |
| `BUNDLED_MYSQL_ROOT_PASSWORD` | `root.2026` | 仅 bundled 模式：内置 MySQL root 密码（仅首次初始化生效） |
| `BUNDLED_MYSQL_USER` | `harness` | 仅 bundled 模式：内置 MySQL 应用账号（不能为 `root`） |
| `BUNDLED_MYSQL_PASSWORD` | `harness.2026` | 仅 bundled 模式：内置 MySQL 应用账号密码 |
| `TZ` | `Asia/Shanghai` | 容器/JVM 时区（同时影响 JDBC `serverTimezone`） |
| `MYSQL_TZ` | `+08:00` | 仅 bundled 模式：内置 MySQL 服务端默认时区 |
| `JAVA_OPTS` | `-XX:MaxRAMPercentage=75.0 -XX:InitialRAMPercentage=25.0 -XX:+UseG1GC -Dfile.encoding=UTF-8` | JVM 内存/GC 参数，例如 `-Xms512m -Xmx2g` |
| `SPRING_AI_OPENAI_API_KEY` | 空（必填） | DeepSeek API Key，仅通过环境变量注入 |
| `SPRING_AI_OPENAI_BASE_URL` | `https://api.deepseek.com` | OpenAI 兼容接口地址 |
| `SPRING_AI_MODEL` | `deepseek-v4-pro` | 对话模型 |
| `OLLAMA_BASE_URL` | `http://host.docker.internal:11434` | 宿主机 Ollama 地址（Embedding；Linux 已配置 `host-gateway`） |
| `SANDBOX_MODE` | `process` | Bash 命令沙箱模式：`process`（默认加固进程，非容器隔离）或 `docker`（可选容器隔离；需 docker CLI + daemon） |
| `SANDBOX_DOCKER_IMAGE` | `eclipse-temurin:21-jre` | docker 沙箱镜像（需含 `sh`） |
| `SANDBOX_FALLBACK_TO_PROCESS` | `false` | Docker 不可用/启动失败时是否显式降级到 process 模式；默认 `false` = fail-closed（不执行） |
| `SANDBOX_DOCKER_BINARY` | `docker` | docker CLI 可执行文件名/路径 |
| `SANDBOX_DOCKER_TIMEOUT_SECONDS` | `120` | docker 模式单命令超时上限（秒） |
| `SANDBOX_NETWORK_ENABLED` | `false` | docker 模式是否允许网络（`false` = `--network none`） |
| `SANDBOX_READ_ONLY_ROOTFS` | `true` | docker 模式只读根文件系统 + `--tmpfs /tmp` |
| `SANDBOX_MEMORY_LIMIT` / `SANDBOX_CPUS` / `SANDBOX_PIDS_LIMIT` | `512m` / `1.0` / `128` | docker 模式资源限制 |
| `APPROVAL_TIMEOUT_SECONDS` | `60` | DEFAULT 模式等待工具审批的秒数（超时视为拒绝） |
| `APPROVAL_SYNC_AUTO_APPROVE` | `false` | 同步接口无审批通道时是否自动批准（默认拒绝，不推荐开启） |
| `APPROVAL_MAX_PENDING` | `100` | 进程内并发待审批上限（超限 fail-closed；审批状态为单实例内存） |
| `AGENT_MAX_TURNS` / `AGENT_MAX_TOOL_CALLS` | `50` / `100` | 单次请求最大模型轮次 / 工具调用次数（`<=0` 不限） |
| `AGENT_REQUEST_MAX_TOKENS` / `AGENT_REQUEST_MAX_COST` | `200000` / `5.0` | 单次请求 token / 费用预算（`0` 不限） |
| `MODEL_RETRY_ENABLED` / `MODEL_MAX_RETRIES` / `MODEL_RETRY_DELAY_MS` | `true` / `3` / `1000` | 模型 API 可重试错误有限重试（指数退避封顶 60s；流式输出后不重试） |
| `TOOL_RETRY_ENABLED` / `TOOL_RETRY_MAX_ATTEMPTS` / `TOOL_RETRY_BACKOFF_MS` | `true` / `2` / `200` | 只读且免审批工具的 TRANSIENT 失败重试（总尝试 1..10，退避封顶 2000ms） |
| `FILE_WRITE_MAX_BYTES` | `1048576` | `write_file` 单次内容大小上限（字节） |
| `TOOL_INVOCATION_JOURNAL_ENABLED` / `TOOL_JOURNAL_MAX_CHARS` | `true` / `2000` | 工具调用日志/幂等 journal 开关与脱敏截断字符数 |
| `TOOL_INVOCATION_STALE_SECONDS` | `1800` | RUNNING 超时恢复阈值（秒） |
| `TOOL_INVOCATION_CLEANUP_CRON` | `0 */10 * * * *` | 僵死 journal 清理 cron（Spring 6 位） |
| `TOOL_INVOCATION_CLEANUP_ON_STARTUP` / `TOOL_INVOCATION_CLEANUP_BATCH_SIZE` | `true` / `500` | 启动清理开关 / 单轮批大小 |
| `ORCHESTRATION_MODE` | `COORDINATOR` | 多 Agent 拓扑（`LOCAL`/`COORDINATOR`/`SWARM`） |
| `ORCHESTRATION_REGISTRY_MODE` | `auto` | 子代理注册表（`auto`/`redis`/`memory`） |
| `ORCHESTRATION_MAX_SUBAGENT_DEPTH` | `2` | 递归深度上限 |
| `ORCHESTRATION_SUBAGENT_TTL_SECONDS` / `ORCHESTRATION_SUBAGENT_HEARTBEAT_SECONDS` / `ORCHESTRATION_SUBAGENT_TERMINAL_TTL_SECONDS` | `1800` / `30` / `86400` | Redis RUNNING 状态 TTL / 心跳周期 / 终态保留 TTL（秒） |
| `PERMISSION_MODE` | `DEFAULT` | 启动默认权限模式（运行时前端设置可覆盖默认值） |
| `MAX_HISTORY_MESSAGES` | `10` | 注入 Prompt 的历史消息条数上限 |
| `POSTGRES_USER` | `postgres` | pgvector/PostgreSQL 用户 |
| `POSTGRES_PASSWORD` | `321432` | PostgreSQL 密码 |
| `POSTGRES_DB` | `postgres` | PostgreSQL 数据库 |
| `VECTOR_STORE_ENABLED` | `true` | pgvector 派生向量索引总开关；`false` = 不连 PG 写向量、降级为词面/全文检索（不阻塞主链路） |
| `VECTOR_SCHEMA` / `VECTOR_TABLE` | `public` / `harness_vector_index` | 派生向量表 schema/表名（标识符校验，非法回退默认值） |
| `VECTOR_DIMENSIONS` | `1024` | 向量维度（须与 embedding 模型一致；bge-m3=1024；改变需重建表/索引并回填） |
| `VECTOR_EMBEDDING_ENABLED` / `VECTOR_EMBEDDING_MODEL` | `true` / 空 | 是否允许生成 embedding；模型名留空回退 `uct8086.ai.rag.embedding-model`（bge-m3） |
| `VECTOR_DEFAULT_TOP_K` / `VECTOR_SIMILARITY_THRESHOLD` | `20` / `0.0` | 直接调用向量层的默认 topK / 相似度阈值（RAG/Memory 仍以各自配置为准） |
| `VECTOR_AUTO_CREATE_SCHEMA` | `true` | 首次向量操作时自动幂等创建 extension/表/索引；失败只 warn 并 fail-open |
| `VECTOR_MAX_POOL_SIZE` / `VECTOR_CONNECTION_TIMEOUT_MS` | `5` / `3000` | 独立 PostgreSQL 连接池大小 / 连接超时（毫秒，避免 PG 故障拖慢主链路） |
| `VECTOR_RETRY_COUNT` / `VECTOR_RETRY_BACKOFF_MS` | `1` / `200` | 回填/重建逐项重试次数（0..5）与退避（毫秒） |
| `EVAL_ALLOWED_USERS` | `mofete` | 允许访问 `/api/eval/**` 的用户名（逗号分隔；不按角色放行） |
| `EVAL_USERNAME` | `mofete` | 评测专用账号（fixture/trial 执行；CI 门禁脚本默认用户名） |
| `EVAL_PASSWORD` | `mofete123`（仅脚本默认） | eval-gate 门禁脚本登录密码（`.env.example` 有示例；生产请改密码/用 secret，勿提交 `.env`） |
| `EVAL_BASE_URL` | `http://localhost:9081/api` | eval-gate 脚本默认 API 基址（脚本从 shell 环境读取，不解析 `.env`；`deploy --eval-gate` 用 `--eval-base-url`/`-EvalBaseUrl` 或 shell 环境，deploy 不读取 `.env` 中的该变量） |
| `EVAL_JUDGE_MODEL` | `deepseek-flash` | 独立 LLM judge 模型（空 = 主模型；compose 已注入 backend） |
| `EVAL_KEEP_WORKSPACE` | `false` | 每 trial 结束后是否保留 workspace 沙箱（默认删除） |
| `EVAL_WORKSPACE_ROOT` | 空（默认 `{working-directory}/.uct8086/eval-workspaces`） | 沙箱根目录（`application.yml` 注释占位符，需取消注释或 `-D` 传参） |
| `EVAL_CANARY_ENABLED` | `false` | 定时 synthetic canary 开关（默认关闭；手动 API 不受限） |
| `EVAL_CANARY_CRON` | `0 0 */6 * * *` | Spring 6 位 cron（每 6 小时） |
| `EVAL_CANARY_SUITE` / `EVAL_CANARY_EPOCHS` | `smoke-compliance` / `1` | canary 套件与 epochs |
| `EVAL_CANARY_WEBHOOK_URL` | 空 | Webhook 地址（空 = 仅记录事件，`webhookStatus=DISABLED`） |
| `EVAL_CANARY_ALERT_FORMAT` | `json` | `json` 结构化 payload 或 `slack`（`{"text": "..."}`） |
| `EVAL_CANARY_ALERT_COOLDOWN_SECONDS` | `1800` | 同 suite 冷却秒数（仅 SENT/FAILED 事件锚定冷却；`0` 关闭） |
| `EVAL_CANARY_DASHBOARD_URL` | 空 | 可选评测页基址（payload 中拼 `/#/eval?run=<runId>`） |
| `EVAL_CANARY_ALERT_ON_GATE_FAIL` / `_ON_REGRESSION` / `_ON_RUN_ERROR` | `true` | 告警条件开关（见 `.env.example` 注释） |
| `EVAL_CANARY_POLL_INTERVAL_MS` / `EVAL_CANARY_TIMEOUT_MS` / `EVAL_CANARY_NAME_PREFIX` | `3000` / `1800000` / `[CANARY]` | 可选监控与命名覆盖（`.env.example` 默认注释） |

说明：

- 修改 `.env` 后重新执行 `deploy` 脚本或 `docker compose up -d` 即可让 **Compose 已声明**的环境变量生效（Compose 会重建配置变化的容器）；未在 `docker-compose.yml` 声明的变量见下方「评测/Canary 环境变量透传」说明。
- 默认模式下 `.env` 的 `MYSQL_HOST`/`MYSQL_PORT`/`MYSQL_DATABASE`/`MYSQL_USER`/`MYSQL_PASSWORD` 直接驱动 backend 连接宿主机 MySQL；请确保宿主机账号允许容器来源（如 `'%'`）。内置 MySQL override 会把 backend 的 `MYSQL_HOST` 固定为 `mysql`、`MYSQL_PORT` 固定为 `"3306"`，账号密码改用 `BUNDLED_MYSQL_USER`/`BUNDLED_MYSQL_PASSWORD`，`MYSQL_DATABASE` 仍共用。
- **PostgreSQL 与内置 MySQL 的账号密码、库名只在数据卷为空时由镜像初始化生效**；已有数据卷修改 `.env` 凭据不会自动变更数据库内账号，需手动改库或重置数据卷。宿主机 MySQL 的账号/数据完全由宿主机实例管理。生产部署务必修改默认密码，并同步修改 `.env`。
- 旧版 `.env` 中的 `MYSQL_ROOT_PASSWORD` 已改为 `BUNDLED_MYSQL_ROOT_PASSWORD`（仅 bundled 模式使用）；旧变量不会影响默认宿主机模式，但请按 `.env.example` 新模板核对。
- **评测/Canary 环境变量透传**：`docker-compose.yml` 已显式把 `CONVERSATION_LLM_MODEL`、`RAG_RERANK_MODEL`、`EVAL_ALLOWED_USERS`、`EVAL_USERNAME`、`EVAL_JUDGE_MODEL`、`EVAL_KEEP_WORKSPACE`、`EVAL_CANARY_*`（ENABLED/CRON/SUITE/EPOCHS/NAME_PREFIX/POLL_INTERVAL_MS/TIMEOUT_MS/WEBHOOK_URL/ALERT_FORMAT/ALERT_ON_GATE_FAIL/ALERT_ON_REGRESSION/ALERT_ON_RUN_ERROR/ALERT_COOLDOWN_SECONDS/DASHBOARD_URL）注入 `backend` 容器；在 `.env` 中配置后执行 `deploy` 或 `docker compose up -d` 即可生效（容器配置变化会重建）。例外：`EVAL_PASSWORD` 供 `deploy.sh`/`deploy.ps1` 从 `.env` 读取用于门禁登录，直接运行 `scripts/eval-gate.*` 时需在进程环境变量提供；`EVAL_BASE_URL` 只从 shell 环境或 `--eval-base-url`/`-EvalBaseUrl` 读取（脚本不解析 `.env`）；`EVAL_WORKSPACE_ROOT`、`EVAL_SUITE_DIR`、`EVAL_USER_ID` 在 `application.yml` 中为注释占位符，需取消注释或通过 `JAVA_OPTS -D` 传入。`EVAL_USERNAME` 同时供 deploy/门禁脚本与后端容器使用。额外覆盖/其他变量仍可在 `docker-compose.override.yml` 添加；本机 `mvn spring-boot:run`/IDE 启动可直接使用环境变量。示例见 6.5。
- 后端连接串已改为环境变量驱动（`MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USER`、`MYSQL_PASSWORD`、`REDIS_HOST`、`REDIS_PORT`、`PGVECTOR_HOST`、`PGVECTOR_PORT`、`PGVECTOR_DB`、`PGVECTOR_USER`、`PGVECTOR_PASSWORD`），未设置时仍回退本机默认值（`MYSQL_HOST` 未设置时为 `127.0.0.1`），兼容本机直接 `mvn spring-boot:run` 开发；Compose 默认注入 `MYSQL_HOST=host.docker.internal`、`MYSQL_PORT=3306`。
- 向量索引连接仍由 `PGVECTOR_HOST/PORT/DB/USER/PASSWORD` 驱动（Compose 已透传到 backend，映射到独立 PostgreSQL 数据源，不影响主 MySQL DataSource/事务）；可选 `VECTOR_URL`/`VECTOR_USER`/`VECTOR_PASSWORD` 可通过 `docker-compose.override.yml` 或 `JAVA_OPTS -Duct8086.ai.vector.*` 覆盖。`VECTOR_*` 开关/表名/维度/池参数由 Compose 显式注入 backend，`.env.example` 已给出默认值；修改后重新 `deploy`/`docker compose up -d` 生效。
- 应用日志目录由 `LOG_DIR` 控制：本地默认 `./logs`（相对启动工作目录），容器内由 Dockerfile/Compose 固定为 `/app/logs`，并通过 `LOG_HOST_DIR` 挂载到宿主机（默认 `./logs`）。日志格式/级别/滚动策略见 [configuration.md](./configuration.md)。
- 如需更换 npm/maven 镜像源：前端可在构建时传 `--build-arg NPM_REGISTRY=...` / `PNPM_VERSION=...`；后端编辑 `docker/maven-settings.xml`。
- MCP 服务器配置已持久化到 MySQL 表 `harness_mcp_server`（按 `user_id` 隔离），不再写入容器内 `.uct8086/mcp-servers/{userId}.json`，容器重建后不会丢失；旧版 JSON 文件会在后端启动时只读自动导入（仅当该用户在 DB 中尚无任何 MCP 配置时导入，旧文件保留不删除）。旧库需先按第 6 节执行 `migration_add_mcp_v1.sql` 建表。
- 如需持久化 `.uct8086`（系统技能等文件资源）到宿主机，可新建 `docker-compose.override.yml` 添加 bind mount；注意后端以非 root（uid 10001）运行，Linux 宿主机目录需 `chown -R 10001:10001` 对应目录。日志目录已默认挂载，无需再写 override；如手动执行 `docker compose up`（不经 deploy 脚本），请先执行 `mkdir -p logs && sudo chown -R 10001:10001 logs`（无 root 权限时可用 `chmod o+wx logs` 让容器用户可写）：

  ```yaml
  services:
    backend:
      volumes:
        - ./.uct8086:/app/.uct8086
  ```

### Bash 沙箱与交互式工具审批（安全边界与部署注意）

- **默认部署（`SANDBOX_MODE=process`）**：`bash` 工具在加固后的进程模式运行——工作目录锁定为真实路径且拒绝
  root/home/系统目录、环境变量清空后仅传 `env-allowlist`（+ 必要 PATH/Windows 基础变量）、shell 以参数数组启动、
  硬超时与 1MB 输出截断。这是**进程加固，不是容器隔离**：命令仍运行在后端容器/宿主机用户权限内，可访问该环境
  可见的文件系统与网络。权限 allowlist/危险命令拦截与 DEFAULT 交互审批仍是必要防线。
- **启用 docker 沙箱（可选）**：需要同时满足 ① `SANDBOX_MODE=docker`（或
  `JAVA_OPTS=-Duct8086.ai.sandbox.mode=docker`）；② backend 运行环境能执行 `docker` CLI —— 当前最小化
  `eclipse-temurin:21-jre` 运行镜像**未安装 docker CLI**，需在 `Dockerfile` 中额外安装 docker CLI（或挂载
  静态二进制）；③ backend 能连接 Docker daemon —— 通常需要把宿主机 `/var/run/docker.sock` 挂载进 backend
  容器（`docker-compose.yml` 默认**未挂载**，仅保留注释示例）。
  - **风险**：挂载 `/var/run/docker.sock` 等价于把宿主机 root 级控制权交给 backend 容器（可启动特权容器、
    挂载任意宿主机目录），请仅在可信单租户环境启用，优先考虑受限 docker-socket-proxy；不要与公网暴露/多租户
    共用同一 backend。
  - 启用后每条 `bash` 命令在临时容器执行：`--rm --network none --read-only --tmpfs /tmp --cap-drop ALL
    --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 1.0`，仅把校验过的工作目录绑定到
    `/workspace`（绝不挂载宿主机敏感目录或 docker socket），命令工作目录为 `/workspace`、`sh -lc` 执行。
  - **Docker 不可用/启动失败**：默认 **fail-closed**，返回错误且不执行命令（不会静默绕过沙箱）。仅显式设置
    `SANDBOX_FALLBACK_TO_PROCESS=true` 才会降级到加固 process 模式（会在日志中记录 warn）。
  - 若实际未接入 Docker，请如实说明部署为 process 加固模式，不能宣称已实现完整容器隔离。
- **工具审批**：DEFAULT 模式下 `bash`/`write_file`/MCP 等非只读工具在流式对话中暂停并等待用户审批
  （`POST /api/chat/approvals/{approvalId}` 需登录，由 `anyRequest().authenticated()` 保护；`/api/chat/stream`
  的 `permitAll` 为精确匹配不覆盖该路径；Nginx 对 `/api/` 同源反代可直接转发审批请求，SSE 事件沿现有
  `/api/chat/stream` 连接透传）。前端 `ChatView` 复用 `AppModal` 展示审批面板（工具名/类别/参数脱敏摘要/
  倒计时/允许执行/拒绝）。
  - 审批超时默认 `uct8086.ai.approval.timeout-seconds=60`，超时视为拒绝；`max-pending=100` 超限 fail-closed；
    同步 `/api/chat`、`/api/chat-with-context` 无交互通道默认拒绝（仅显式 `sync-auto-approve=true` 自动批准，
    不推荐用于生产）。审批/沙箱配置可用 `docker-compose.override.yml` 的 `backend.environment` 或
    `JAVA_OPTS -Duct8086.ai.*` 覆盖。

### Secret 管理与 `*_FILE`（可选，默认仍为环境变量注入）

**默认行为不变**：仓库 `docker-compose.yml` 不会写入任何真实 secret，`.env`（gitignore）通过 env 注入
`SPRING_AI_OPENAI_API_KEY`、`MYSQL_PASSWORD`、`PGVECTOR_PASSWORD` 等；`docker-compose.yml` 未启用任何 `secrets:`。
生产环境若使用 Docker Compose secrets / K8s Secret，可使用通用 `*_FILE` 约定把 secret 挂载为文件，由后端启动时
读取并映射为 Spring 配置（实现：`SecretFileEnvironmentPostProcessor`，`META-INF/spring.factories` 注册）。

**优先级**：命令行参数 / JVM `-D` / 显式环境变量 **>** `*_FILE` 文件值 **>** `application.yml` 与默认值。
因此可以同时保留显式 env 覆盖能力；未设置 `*_FILE` 或值为空时完全沿用原 env 注入。**文件内容不会写入任何日志**
（warn 仅记录变量名与路径，info 仅记录 env 名与目标 key）。支持：

| `*_FILE` 变量 | 映射配置 / 属性 |
|---------------|------------------|
| `SPRING_DATASOURCE_PASSWORD_FILE` | `spring.datasource.password`（也写入 `SPRING_DATASOURCE_PASSWORD`） |
| `SPRING_DATA_REDIS_PASSWORD_FILE` | `spring.data.redis.password` |
| `SPRING_AI_OPENAI_API_KEY_FILE` / `OPENAI_API_KEY_FILE` | `spring.ai.openai.api-key` |
| `MYSQL_PASSWORD_FILE` | `MYSQL_PASSWORD`（application.yml 占位符）；无显式 env 时也映射 `spring.datasource.password` |
| `REDIS_PASSWORD_FILE` / `PGVECTOR_PASSWORD_FILE` | 对应 `REDIS_PASSWORD` / `PGVECTOR_PASSWORD` 占位符（`PGVECTOR_PASSWORD` 被 `uct8086.ai.vector.password` 的连接配置消费；无显式 env 时也映射旧 `pgvector.datasource.password`） |
| 其他 `*_FILE` | 去掉 `_FILE` 后的字面量属性（`SPRING_*` 另映射规范化 kebab 属性） |

文件读取规则：UTF-8；去除首尾空白/末尾换行（保留内部内容）；空文件、缺失、目录/非普通文件、超过 64 KiB、
无权限/读取失败均安全跳过并 warn；允许指向普通文件的符号链接（K8s Secret 卷挂载需要）。

**Docker Compose secrets 示例**（放进 `docker-compose.override.yml`，不要直接改仓库基础 compose 或提交 secret）：

```yaml
# docker-compose.override.yml
secrets:
  mysql_password:
    file: ./secrets/mysql_password.txt      # 仅文件路径，secret 内容不入库
  deepseek_api_key:
    file: ./secrets/deepseek_api_key.txt

services:
  backend:
    secrets:
      - mysql_password
      - deepseek_api_key
    environment:
      SPRING_DATASOURCE_PASSWORD_FILE: /run/secrets/mysql_password
      SPRING_AI_OPENAI_API_KEY_FILE: /run/secrets/deepseek_api_key
      # 如需覆盖 Redis/PG 密码：
      # SPRING_DATA_REDIS_PASSWORD_FILE: /run/secrets/redis_password
```

> 也可以用 Compose `configs:` 把只读文件挂到任意路径（如 `/run/configs/mysql_password`），再把对应 `*_FILE`
> 指向该路径；`docker-compose.yml` 已把上述 `*_FILE` 变量透传到 backend（默认空值 = 不启用）。

**Kubernetes Secret 示例**：

```yaml
apiVersion: v1
kind: Secret
metadata:
  name: java-harness-secrets
type: Opaque
stringData:
  mysql-password: "REPLACE_ME"
  redis-password: "REPLACE_ME"
  openai-api-key: "REPLACE_ME"
---
# Deployment 片段：挂载为只读文件并设置 *_FILE 路径
spec:
  containers:
    - name: backend
      env:
        - name: SPRING_DATASOURCE_PASSWORD_FILE
          value: /etc/java-harness-secrets/mysql-password
        - name: SPRING_DATA_REDIS_PASSWORD_FILE
          value: /etc/java-harness-secrets/redis-password
        - name: SPRING_AI_OPENAI_API_KEY_FILE
          value: /etc/java-harness-secrets/openai-api-key
      volumeMounts:
        - name: java-harness-secrets
          mountPath: /etc/java-harness-secrets
          readOnly: true
  volumes:
    - name: java-harness-secrets
      secret:
        secretName: java-harness-secrets
```

> 生产建议：优先用外部 Secret 管理器（Vault/K8s External Secrets/云 KMS）注入文件或环境变量，不要在
> `docker-compose.yml`、`.env.example`、Git 或镜像层里写入真实 secret；K8s Secret 使用 `stringData`/Base64
> 也应注意 RBAC 与 etcd 加密。`*_FILE` 只解决「secret 以文件形式进入容器」这一层，不替代密钥轮换/审计。

## 5. 日常运维

### 查看状态与健康

```bash
# 默认模式（宿主机 MySQL）
docker compose ps
docker inspect -f '{{.Name}} {{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}}' \
  java-harness-postgres java-harness-redis java-harness-backend java-harness-frontend
# bundled 模式（追加 override；再检查 mysql / mysql-migrate）
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml ps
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
docker compose logs -f postgres redis
# 仅 bundled 模式：
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml logs --tail=100 mysql-migrate   # 迁移结果
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml logs -f mysql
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
.\deploy.ps1                 # Windows PowerShell（默认宿主 MySQL）
bash deploy.sh               # Linux / Git Bash（默认宿主 MySQL）
.\deploy.ps1 -BundledMysql   # 可选内置 MySQL（Windows PowerShell）
bash deploy.sh --bundled-mysql   # 可选内置 MySQL（Linux / Git Bash）
# 仅重启某个服务（默认模式）
docker compose restart backend
# 仅重启某个服务（bundled 模式）
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml restart backend
# 仅更新基础镜像
docker compose pull && docker compose up -d

# 发布状态与手动回滚（P2 阶段 B；仅镜像级，DB 数据/迁移不回滚）
cat .deploy-state/state.json
bash deploy.sh --rollback                 # Linux / Git Bash
.\deploy.ps1 -Rollback                    # Windows PowerShell
```

`deploy.sh` / `deploy.ps1` 会在成功部署后把当前/上次成功部署的 git sha、镜像 tag/id、时间、审批信息、
eval gate 结果与脚本版本写入 `.deploy-state/state.json`（已 gitignore，不含 secret）；失败记录与回滚日志在
`.deploy-state/` 下。回滚前请确认数据库迁移/数据变更是否需要单独处理（自动/手动回滚都**不**回滚 DB）。

### 停止

```bash
docker compose stop          # 仅停止容器，保留容器/网络/数据卷（默认模式不触碰宿主机 MySQL）
docker compose down          # 停止并删除默认模式的容器/网络，保留数据卷（PG/Redis 数据保留）
# bundled 模式（注意带 override 文件）：
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml down   # 保留内置 mysql-data 数据卷
```

### 重置数据

```bash
# 默认模式：只删除 postgres-data / redis-data；宿主机 MySQL 数据不受影响
docker compose down -v
docker compose up -d --build

# bundled 模式：额外删除内置 MySQL 的 mysql-data，重新初始化时执行 init.sql 建出完整 schema
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml down -v
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d --build
```

只重置某一个组件时可先 `docker compose ... down`，再删除对应数据卷（卷名可用 `docker volume ls | grep java-harness` 查看，例如 `java-harness_postgres-data`、`java-harness_redis-data`；`java-harness_mysql-data` 仅 bundled 模式/旧版内置 MySQL 使用），然后重新启动。**此操作会清空容器数据卷，请先备份；宿主机 MySQL 的数据不会被 `down -v` 删除。**

## 6. 已有数据库升级（迁移脚本）

迁移脚本位于 `docker/mysql/init/`。`init.sql` 为完整 schema（已包含 `state_json`、记忆 v2 列与历史表、技能 v2 列、知识库 v2 表、trace 表、`eval_run`/`eval_trial` 评测表（含 A/B 实验列）、`eval_custom_case` 自定义/回灌用例表、`eval_canary_event` Canary 事件表、`eval_judge_review` Judge 人工复核表（P2 阶段 B）、`harness_mcp_server` MCP 配置表、`harness_tool_invocation` 工具调用/幂等表与 `harness_session_summary` 上下文压缩摘要表），新库直接执行即可；已有旧库按缺失情况执行增量脚本：

- `migration_add_user_id.sql`（`harness_session`/`harness_message` 的 `user_id` 列与索引）
- `migration_add_internal.sql`（`harness_session.internal` 列）
- `migration_add_session_state.sql`（`harness_session.state_json` 列，必须在 `internal` 之后）
- `migration_add_memory_v2.sql`（记忆 v2 列 + `harness_memory_history` 表）
- `migration_add_skills_v2.sql`（技能 v2 列）
- `migration_add_knowledge_v2.sql`（知识库三张表，`CREATE TABLE IF NOT EXISTS`，幂等）
- `migration_add_trace_v1.sql`（`harness_trace_event` 表，`CREATE TABLE IF NOT EXISTS`，幂等）
- `migration_add_eval_v1.sql`（`eval_run` / `eval_trial` 评测表，`CREATE TABLE IF NOT EXISTS`，幂等；宿主机/外部 MySQL 需手工执行一次）
- `migration_add_mcp_v1.sql`（`harness_mcp_server` MCP 服务器配置表，`CREATE TABLE IF NOT EXISTS`，幂等；宿主机/外部 MySQL 需手工执行一次）
- `migration_add_eval_v2.sql`（评测专用用户 `mofete` / `ROLE_EVAL` seed，幂等 INSERT ... ON DUPLICATE KEY UPDATE；宿主机/外部 MySQL 需手工执行一次；`init.sql` 已包含同内容 seed）
- `migration_add_eval_v3.sql`（B1 评测自定义/回灌用例表 `eval_custom_case`，`CREATE TABLE IF NOT EXISTS`，幂等；宿主机/外部 MySQL 需手工执行一次；`init.sql` 已包含同内容建表）
- `migration_add_eval_v4.sql`（B2 Canary 事件/告警记录表 `eval_canary_event`，`CREATE TABLE IF NOT EXISTS`，幂等；宿主机/外部 MySQL 需手工执行一次；`init.sql` 已包含同内容建表）
- `migration_add_eval_v5.sql`（P2-A `eval_run` 的 `experiment_id/experiment_name/variant_name` 列与 `idx_eval_run_experiment` 索引；MySQL 8 兼容的 `information_schema` + 动态 SQL 幂等添加；宿主机/外部 MySQL 需手工执行一次；`init.sql` 已包含同结构）
- `migration_add_eval_v6.sql`（P2-B LLM Judge 人工复核表 `eval_judge_review`，含 `human_pass/human_score/note/judge_verdict/judge_pass/judge_source` 与 `uk_eval_judge_review_trial`、`idx_eval_judge_review_run`、`idx_eval_judge_review_suite`；`CREATE TABLE IF NOT EXISTS`，幂等；宿主机/外部 MySQL 需手工执行一次；`init.sql` 已包含同结构）
- `migration_add_tool_invocation_v1.sql`（P0 batch 2B 工具调用日志/副作用幂等表 `harness_tool_invocation`，`CREATE TABLE IF NOT EXISTS`，幂等；宿主机/外部 MySQL 需手工执行一次；`init.sql` 已包含同内容建表）
- `migration_add_context_summary_v1.sql`（会话上下文压缩摘要表 `harness_session_summary`：`session_id+version` 唯一、`up_to_message_id` checkpoint、`summary_text/summary_json/pinned_facts_json`、`token_count/source_message_count/model/prompt_version/duration_ms`；`CREATE TABLE IF NOT EXISTS`，幂等；宿主机/外部 MySQL 需手工执行一次；`init.sql` 已包含同结构；详见 [context-compression.md](./context-compression.md)）

注意：MySQL 8 不支持 `ADD COLUMN IF NOT EXISTS`，`migration_add_user_id/internal/session_state/memory_v2/skills_v2` 中的 `ALTER` 只在确认缺列时执行一次，重复执行会报 `Duplicate column name`；`migration_add_eval_v5.sql` 使用 `information_schema` + 动态 `PREPARE/EXECUTE` 实现可重复执行；`knowledge_v2` / `trace_v1` / `eval_v1` / `mcp_v1` / `eval_v3` / `eval_v4` / `eval_v6` / `tool_invocation_v1` / `context_summary_v1` 为幂等建表；`eval_v2` 为幂等 seed（仅 user/role，不覆盖已存在 mofete 的密码/显示名）。

### 6.1 迁移规范、当前脚本顺序与 Flyway 评估

**当前全部迁移脚本与应用顺序**（`docker/mysql/init/`；新库直接执行 `init.sql`，旧库按缺失情况按序执行）：

1. `migration_add_user_id.sql` — `harness_session` / `harness_message` 的 `user_id` 列与索引（`ALTER`，非幂等，仅确认缺列时执行一次）
2. `migration_add_internal.sql` — `harness_session.internal` 列（`ALTER`，非幂等；必须在 `state_json` 之前）
3. `migration_add_session_state.sql` — `harness_session.state_json` 列（`ALTER`，非幂等；依赖 `internal` 已存在）
4. `migration_add_memory_v2.sql` — 记忆 v2 列 + `harness_memory_history` 表（含 `ALTER`，非幂等）
5. `migration_add_skills_v2.sql` — 技能 v2 列（`ALTER`，非幂等）
6. `migration_add_knowledge_v2.sql` — 知识库三张表（`CREATE TABLE IF NOT EXISTS`，幂等）
7. `migration_add_trace_v1.sql` — `harness_trace_event` 表（幂等）
8. `migration_add_eval_v1.sql` — `eval_run` / `eval_trial` 表（幂等）
9. `migration_add_mcp_v1.sql` — `harness_mcp_server` 表（幂等）
10. `migration_add_eval_v2.sql` — `mofete` / `ROLE_EVAL` seed（`INSERT ... ON DUPLICATE KEY UPDATE`，幂等）
11. `migration_add_eval_v3.sql` — `eval_custom_case` 表（幂等）
12. `migration_add_eval_v4.sql` — `eval_canary_event` 表（幂等）
13. `migration_add_eval_v5.sql` — `eval_run` A/B 实验列 + 索引（幂等动态 SQL）
14. `migration_add_tool_invocation_v1.sql` — `harness_tool_invocation` 表（幂等）
15. `migration_add_eval_v6.sql` — `eval_judge_review` LLM Judge 人工复核表（幂等建表）
16. `migration_add_context_summary_v1.sql` — `harness_session_summary` 会话上下文压缩摘要表（幂等建表）

> `docker/mysql/init/init.sql` 是新库完整 schema（包含以上全部表/列/seed）；`docker/mysql/migrate.sh` 在 bundled
> MySQL 模式下按 `information_schema` 检测缺列/缺表并只执行缺失迁移，最后校验关键表/列/seed 存在，否则非 0 退出。
> `migration_add_memory_v2.sql` / `migration_add_skills_v2.sql` 若旧数据卷缺失需手动补执行（`migrate.sh` 不自动执行）。

**新增迁移规范（后续变更请遵循）**：

- 只追加新文件，不修改已发布迁移脚本的语义/文件名；命名 `migration_add_<feature>_<version>.sql`，并同步更新
  `init.sql`（新库完整 schema）、`migrate.sh`（检测 + 执行 + 最终校验 + 完成提示）、[README](../README.md)、本节列表。
- 建表/seed 尽量幂等（`CREATE TABLE IF NOT EXISTS`、`INSERT ... ON DUPLICATE KEY UPDATE`）；MySQL 8 的 `ALTER TABLE`
  不支持 `IF NOT EXISTS`，必须依赖 `migrate.sh` 的 `column_exists` 分支或在脚本注释中明确「确认缺列后执行一次」。
- 应用不自动执行 DDL（`spring.sql.init.mode: never`）；宿主机/外部 MySQL 升级前先 `mysqldump` 备份，显式指定
  `-h/-P/库名` 避免误连实例；新迁移需在「全新库 + 模拟旧库」两种场景验证幂等/顺序（尤其是 `internal` → `state_json`）。
- 脚本中不得写入真实密钥/生产账号；`eval_v2` 的默认密码 `mofete123` 上线后必须修改。

**Flyway 评估结论：本批次不引入 Flyway（保持手工 SQL + `migrate.sh` 检测）**。

- **原因**：当前既有库已由 `init.sql` + 手工脚本建出完整 schema，但没有 `flyway_schema_history` 表；直接引入
  Flyway 必须处理 baseline（既有库需 `baseline-on-migrate` 且 baseline 版本要覆盖已应用的全部对象），否则首次启动
  会尝试执行历史迁移。历史迁移中 `migration_add_user_id/internal/session_state/memory_v2/skills_v2` 含**非幂等
  `ALTER TABLE ... ADD COLUMN`**，对已有列的库会直接报 `Duplicate column name` 导致迁移失败/启动失败；把历史脚本
  改写成幂等又可能改变已部署环境的 checksum 校验。`init.sql` 与迁移脚本双轨、bundled `mysql-migrate` 容器一次性
  任务、CI/部署文档/宿主机手工流程都依赖现有机制，强行替换影响面大且对本批次目标无收益。
- **建议的未来方案**：在测试环境用生产库快照演练后，一次性为既有 schema 建立 baseline（`baseline-on-migrate=true`
  且 `baselineVersion` 对应最新初始化版本），仅把**之后的新变更**改为 `V<timestamp>__<desc>.sql`（幂等或可重复校验），
  保留/替换 `migrate.sh` 为 Flyway 一次性任务并保留最终 schema 校验；在未完成 baseline 演练与回滚方案前不要切换。
- **本批次替代保障**：`migrate.sh` 缺列/缺表检测与最终校验保留；本节列出全部脚本与顺序；README/deployment 迁移
  步骤同步更新；新库/旧库升级路径均有明确文档与验证 SQL。迁移脚本无破坏性删除/重命名操作。

### 6.1.1 PostgreSQL + pgvector 派生向量索引（迁移 / 回填 / 回滚）

**原则**：MySQL 业务表结构**不迁移、不修改**（知识文档/chunk、Memory 真相表/历史表等继续留在 MySQL）；PostgreSQL 仅承载派生向量索引，且可随时删除并从 MySQL 重建。

1. **幂等建表 SQL**：`docker/postgres/init/02-vector-index.sql`（`CREATE EXTENSION IF NOT EXISTS vector`、`CREATE TABLE IF NOT EXISTS public.harness_vector_index`、唯一约束 `(source_type, source_id)`、过滤索引、HNSW `vector_cosine_ops` 索引；默认 `vector(1024)`）。
   - 新数据卷：`postgres` 容器首次初始化自动执行 `docker/postgres/init/*.sql`，无需手工操作。
   - 已有数据卷：init 脚本不会自动重跑，手工执行（可重复、幂等）：

     ```bash
     docker exec -i java-harness-postgres psql -U postgres -d postgres \
       < docker/postgres/init/02-vector-index.sql
     ```

     或保持默认 `VECTOR_AUTO_CREATE_SCHEMA=true`，应用首次向量操作时自动幂等建表/建索引（失败只 warn 并 fail-open，不阻断启动）。
2. **升级后回填/重建**（任选其一或都执行，均幂等、可重复）：
   - 应用 API（需登录，当前用户维度）：
     - `POST /api/knowledge/vectors/rebuild`，可选 body `{collection?, dryRun?, force?}`：扫描当前用户自有 + 历史无 owner 共享知识文档的 active child chunks，跳过未变内容（`content_hash/model/dimensions` 一致），失败逐文档隔离并重试；`dryRun=true` 只统计不写。
     - `POST /api/memory/vectors/rebuild`，可选 body `{dryRun?, force?}`：扫描当前用户 active 记忆，幂等 upsert/重建；`force=true` 强制重算。
   - 历史知识向量（仅旧 `public.vector_store` 中无 `type=knowledge` 的行）：`POST /api/knowledge/migrate-legacy`（支持 `{limit, dryRun}` 分批）迁移到 MySQL 真相源 + 新派生表，成功后删除旧行；旧记忆向量无需迁移，直接调用 memory rebuild 从 MySQL 重建即可。
   - 旧 `public.vector_store` / `knowledge_chunk_vec` 保留不删，可作为回滚/对照数据；新检索不再读取它们。
3. **变更 embedding 模型或维度**：
   - 同步更新 `VECTOR_DIMENSIONS` / `VECTOR_EMBEDDING_MODEL`（或 `uct8086.ai.rag.embedding-model`）与 Ollama 模型；`vector(N)` 列不可原地变更，需要重建表：

     ```bash
     # 确认已备份/可重建后（只影响派生索引，不影响 MySQL 真相源）
     docker exec -i java-harness-postgres psql -U postgres -d postgres \
       -c "DROP TABLE IF EXISTS public.harness_vector_index;"
     ```

   - 重启/等待应用自动建表或再次执行 `02-vector-index.sql`（按新维度调整 `vector(N)`/脚本注释），然后按用户调用 `POST /api/knowledge/vectors/rebuild` 与 `POST /api/memory/vectors/rebuild` 重新生成向量。旧模型/维度的向量在检索 SQL 中会被过滤掉（不会误召回），重建期间词面/全文检索仍可用。
4. **回滚**：
   - 一级回滚：`.env` 设置 `VECTOR_STORE_ENABLED=false` 并 `docker compose up -d backend`，应用不创建 PG 向量池/不写向量，RAG/Memory 自动降级为 MySQL 词面/全文检索，主链路不受影响。
   - 二级回滚：确认无需语义检索后可 `DROP TABLE public.harness_vector_index;`（仅删除派生索引）；MySQL 业务表与旧 `public.vector_store`/`knowledge_chunk_vec` 均不受影响。恢复时重新开启开关并执行回填/重建即可。

### 默认模式：宿主机 MySQL 手动升级（推荐路径）

全新库（幂等，可重复执行）：

```bash
mysql -h 127.0.0.1 -P 3306 -u root -p -e "CREATE DATABASE IF NOT EXISTS uct8086_ai DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/init.sql
```

已有旧库先备份，再按需依次执行增量脚本：

```bash
mysqldump -h 127.0.0.1 -P 3306 -u root -p --single-transaction --no-tablespaces uct8086_ai > backup_uct8086_ai.sql

# 按旧库实际缺失情况按需执行（缺 user_id/internal/state_json 时）
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_user_id.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_internal.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_session_state.sql
# 记忆/技能 v2 与知识库/trace 表
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_memory_v2.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_skills_v2.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_knowledge_v2.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_trace_v1.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v1.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_mcp_v1.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v2.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v3.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v4.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v5.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v6.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_tool_invocation_v1.sql
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_context_summary_v1.sql

# 验证关键列/表已存在
mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai -e "SHOW COLUMNS FROM harness_session LIKE 'state_json'; SHOW TABLES LIKE 'harness_knowledge_%'; SHOW TABLES LIKE 'harness_trace_event'; SHOW TABLES LIKE 'eval_%'; SHOW TABLES LIKE 'harness_mcp_server'; SHOW TABLES LIKE 'harness_tool_invocation'; SHOW TABLES LIKE 'harness_session_summary'; SELECT u.username, r.name FROM auth_user u JOIN auth_user_role ur ON ur.user_id=u.id JOIN auth_role r ON r.id=ur.role_id WHERE u.username='mofete';"
```

> SQL 执行到哪个库由连接参数与命令行指定的库名决定：请显式使用 `-h 127.0.0.1 -P 3306` 与 `uct8086_ai`，避免误连旧的容器 MySQL（`127.0.0.1:3307`）。执行前可用 `SELECT DATABASE();` 或 `SHOW VARIABLES LIKE 'port';` 确认目标实例。
>
> MCP 旧配置导入：建好 `harness_mcp_server` 后，若用户在该表中尚无任何配置且后端工作目录下存在 `.uct8086/mcp-servers/{userId}.json`（容器内默认 `/app/.uct8086/mcp-servers/{userId}.json`），后端启动时会自动逐条导入（`[MCP-MIGRATE] imported ...` 日志）；旧文件只读保留不删除。若旧 JSON 文件不在容器工作目录中（未挂载），可手工把其中的配置通过 `INSERT INTO harness_mcp_server ...` 或临时挂载到 `/app/.uct8086/mcp-servers` 后重启后端导入。注意检查 `url` 在容器内是否可达（容器内 `localhost` 指向容器自身，访问宿主机服务通常需 `host.docker.internal`）。

账号授权（允许容器经 `host.docker.internal` 访问）：

```bash
mysql -h 127.0.0.1 -P 3306 -u root -p -e "CREATE USER IF NOT EXISTS 'harness'@'%' IDENTIFIED BY 'harness.2026'; GRANT ALL PRIVILEGES ON uct8086_ai.* TO 'harness'@'%'; FLUSH PRIVILEGES;"
```

### 可选模式：本 Compose 内置 MySQL 数据卷（自动升级）

使用 `-BundledMysql` / `--bundled-mysql` 或叠加 override 文件启动时，`mysql-migrate` 服务会在 `mysql` 健康后运行 `docker/mysql/migrate.sh`：

1. 查询 `information_schema.COLUMNS` / `TABLES` 判断缺列、缺表；
2. 按顺序执行缺失的迁移：`migration_add_user_id.sql` → `migration_add_internal.sql` → `migration_add_session_state.sql` → `migration_add_knowledge_v2.sql` → `migration_add_trace_v1.sql` → `migration_add_eval_v1.sql` → `migration_add_mcp_v1.sql` → `migration_add_eval_v2.sql` → `migration_add_eval_v3.sql` → `migration_add_eval_v4.sql` → `migration_add_eval_v5.sql` → `migration_add_tool_invocation_v1.sql` → `migration_add_eval_v6.sql` → `migration_add_context_summary_v1.sql`（`state_json` 建在 `internal` 之后）；`migration_add_memory_v2.sql` / `migration_add_skills_v2.sql` 若旧卷缺失需手动执行；
3. 已存在则打印 `skip ...`，全部存在时不做 DDL，幂等；
4. 校验 `harness_session.state_json`、知识库三表、`harness_trace_event`、`eval_run`/`eval_trial`（含 A/B 实验列与 `idx_eval_run_experiment`）、`harness_mcp_server`、`eval_custom_case`、`eval_canary_event`、`eval_judge_review`、`harness_tool_invocation`、`harness_session_summary` 与 `mofete`/`ROLE_EVAL` 关联最终存在，否则以非 0 退出，后端不会在 schema 不完整时启动。

```bash
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml logs mysql-migrate
# 期望看到 skip 或 applying 日志，以及 "schema is up to date ..."
```

`docker/mysql/init` 目录在 compose 中只把 `init.sql` 挂载为 `/docker-entrypoint-initdb.d/01-init.sql`，其余 `migration_*.sql` 由 `mysql-migrate` 按需执行，避免新库重复执行 `ALTER TABLE` 报 Duplicate column。

也可通过内置 MySQL 容器客户端手动执行脚本（适用于旧数据卷补执行 memory_v2/skills_v2 等）：

```bash
# Git Bash / Linux
docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml exec -T mysql \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot uct8086_ai' \
  < docker/mysql/init/migration_add_session_state.sql
```

```powershell
# Windows PowerShell
Get-Content -Raw docker/mysql/init/migration_add_session_state.sql |
  docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot uct8086_ai'
```

### 场景 C：把旧外部/内置 MySQL 数据迁入（可选）

1. 旧库先备份并按上述迁移（或迁移后再导入均可）；
2. 导出旧库：`mysqldump -h <old-host> -P <old-port> -u <user> -p --single-transaction --no-tablespaces uct8086_ai > old_uct8086_ai.sql`；
3. 导入宿主机 MySQL（默认模式）：`mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < old_uct8086_ai.sql`，然后启动默认模式；
4. 或导入 bundled MySQL（映射 `127.0.0.1:3307`）：先 `docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml up -d mysql` 等待健康，再执行
   ```bash
   docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml exec -T mysql \
     sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot uct8086_ai' < old_uct8086_ai.sql
   ```
   然后启动全栈。

## 6.5 CI / 发布门禁（B2）

评测门禁脚本位于 `scripts/`，可直接用于本地、GitHub Actions、Gitee Go 或 Jenkins；完整告警/基线语义见
[evaluation.md](./evaluation.md) §4。依赖：bash 版需要 `curl` + `python3`；PowerShell 版仅依赖
`Invoke-WebRequest`（Windows PowerShell 5.1 / PowerShell 7 均可）。

```bash
# bash（默认连接 http://localhost:9081/api、suite=conversation-understanding、epochs=3）
EVAL_USERNAME=mofete EVAL_PASSWORD='change-me' \
  bash scripts/eval-gate.sh --suite conversation-understanding --epochs 3 \
  --timeout-seconds 1800 --report-dir eval-reports
```

```powershell
# Windows PowerShell 5.1 / 7
$env:EVAL_USERNAME = 'mofete'
$env:EVAL_PASSWORD = 'change-me'
.\scripts\eval-gate.ps1 -Suite conversation-understanding -Epochs 3 `
  -TimeoutSeconds 1800 -ReportDir eval-reports
```

- **参数**：`--base-url/--username/--password/--suite/--epochs/--baseline-run-id/--fail-on-regression/
  --ignore-regression/--timeout-seconds/--poll-seconds/--report-dir/--name`（PowerShell 同名参数
  `-BaseUrl/-Username/-Password/-Suite/-Epochs/-BaselineRunId/-FailOnRegression/-IgnoreRegression/
  -TimeoutSeconds/-PollSeconds/-ReportDir/-Name`）；环境变量 `EVAL_BASE_URL/EVAL_USERNAME/EVAL_PASSWORD`
  作为默认值。**生产务必修改默认密码 `mofete123` 并优先用环境变量/secret 注入。**
- **退出码**：`0` = COMPLETED 且门禁通过且无回归阻断；`1` = 门禁/回归/运行失败或 API/登录/参数错误；
  `2` = 超时。只要 run 已启动，失败/超时/最终详情获取失败都会保留 JSON 报告。
- **报告**：`eval-reports/<suite>-<UTC时间>-<runId前8位>.json`，含 `generatedAt`、完整 `runDetail` 与
  `summary{gatePassed,passAt1,passAtK,passAtHatK,coverage,safetyViolations,baselineRegression,
  regressions,reasons,status,timedOut,reportPath}`。`eval-reports/` 已加入 `.gitignore`。
- **baseline 选择**：未显式传 `--baseline-run-id` 时，脚本 `GET /eval/runs?limit=50&offset=0` 选择同 suite、
  COMPLETED 且名称不以 `[CANARY]`/`[CI]` 开头的最近 run；找不到则不带 baseline 启动。注意后端
  `auto-baseline=true` 时详情接口仍可能自动附带最近更早 COMPLETED run 的比较；若要严格“无显式基线
  即不判回归”，请设置 `uct8086.ai.eval.auto-baseline=false` 或使用 `--ignore-regression`（仅忽略回归，
  门禁失败仍失败）。
- **GitHub Actions**：`.github/workflows/eval-gate.yml` 提供 `workflow_dispatch` 与 `workflow_call`
  （inputs：`suite/epochs/base_url`；secrets：`EVAL_USERNAME/EVAL_PASSWORD/EVAL_BASE_URL`，缺失
  `EVAL_PASSWORD` 时 fail fast），运行 `bash scripts/eval-gate.sh` 并以 `if: always()` 上传
  `eval-reports/` artifact；门禁失败即 job 失败。**runner 必须能访问已部署的 java-harness
  （`EVAL_BASE_URL` 不可为 hosted runner 无法访问的 localhost；建议自托管 runner 或可达测试环境 URL）。**
- **Gitee Go / Jenkins**：Shell 步骤执行同一 `bash scripts/eval-gate.sh ...`，配置
  `EVAL_BASE_URL/EVAL_USERNAME/EVAL_PASSWORD` 环境变量或凭据，归档 `eval-reports/` 目录即可；
  Jenkins 片段见 [evaluation.md](./evaluation.md) §4.2。
- **部署脚本联动**：`deploy.sh --eval-gate` / `deploy.ps1 -EvalGate` 在健康检查通过后自动运行门禁，
  失败打印 `[deploy] ERROR: eval gate failed (timeout, exit 2)` 或 `[deploy] ERROR: eval gate failed (exit N)`，
  **默认自动回滚**到部署前的镜像并再次健康检查（除非传 `--no-auto-rollback` / `-NoAutoRollback` 或没有可用快照），
  随后以部署脚本退出码 1 结束（不再输出成功摘要）；回滚成功/失败与 DB 不回滚提示会打印到日志/状态文件。
  成功打印 `[deploy] Evaluation gate passed.`。默认关闭，未传 `--eval-gate`/`-EvalGate` 时保持原有部署行为不变
  （但仍会执行发布快照/状态记录与失败自动回滚，见 6.6）。可选参数及默认值：

  | bash（`deploy.sh`） | PowerShell（`deploy.ps1`） | 默认值 | 说明 |
  |---|---|---|---|
  | `--eval-gate` | `-EvalGate` | 关闭 | 健康检查后运行门禁；失败阻断部署 |
  | `--eval-suite ID` | `-EvalSuite ID` | `conversation-understanding` | 门禁套件 |
  | `--eval-epochs N` | `-EvalEpochs N` | `3` | 每 case 重复次数 |
  | `--eval-base-url URL` | `-EvalBaseUrl URL` | `$EVAL_BASE_URL` 或 `http://localhost:9081/api` | 后端 API 基址 |
  | `--eval-ignore-regression` | `-EvalIgnoreRegression` | 关闭 | 只忽略基线回归阻断（门禁失败仍失败） |
  | `--eval-timeout SECONDS` | `-EvalTimeoutSeconds N` | `1800` | 等待终态总超时 |
  | `--eval-report-dir DIR` | `-EvalReportDir DIR` | `eval-reports` | JSON 报告目录（`eval-reports/` 已 gitignore） |

  凭据按 shell 环境 `EVAL_USERNAME`/`EVAL_PASSWORD` → `.env` 同名变量 → 脚本默认（`mofete`/`mofete123`）传递（不打印密码）。
  `EVAL_BASE_URL` 只从 shell 环境或 `--eval-base-url`/`-EvalBaseUrl` 读取（deploy 脚本不读取 `.env` 中的该变量）；
  直接运行 `scripts/eval-gate.*` 时脚本只读取进程环境变量（不解析 `.env`）。
  **推荐生产组合**：`--require-approval --eval-gate`（或 PowerShell `-RequireApproval -EvalGate`）；启用审批门时需同时提供
  `--approved-by`/`-ApprovedBy` 或环境变量 `DEPLOY_APPROVAL_ID`/`RELEASE_APPROVAL_ID`，否则部署在任何容器/镜像变更前被拒绝。

  示例（部署 + 门禁 + 查看报告）：
  ```bash
  EVAL_PASSWORD='change-me' bash deploy.sh --eval-gate \
    --eval-suite conversation-understanding --eval-epochs 3 \
    --eval-timeout 1800 --eval-report-dir eval-reports
  ls -lh eval-reports/          # <suite>-<UTC时间>-<runId前8位>.json
  ```
  ```powershell
  $env:EVAL_PASSWORD = 'change-me'
  .\deploy.ps1 -EvalGate -EvalSuite conversation-understanding -EvalEpochs 3 `
    -EvalTimeoutSeconds 1800 -EvalReportDir eval-reports
  ```
- **mofete 初始密码与允许名单**：`mofete` / `mofete123` 由 `migration_add_eval_v2.sql`（或 `init.sql`）幂等 seed，
  seed 不覆盖已存在账号的密码/显示名；**生产务必修改密码**（BCrypt 哈希 `UPDATE auth_user SET password_hash=... WHERE username='mofete'`）
  并同步更新 `.env`/CI secret 的 `EVAL_PASSWORD`。允许名单由 `EVAL_ALLOWED_USERS`（`uct8086.ai.eval.allowed-usernames`，默认 `mofete`，
  逗号分隔，不按 `ROLE_ADMIN` 放行）控制；`admin`/`Cruise` 无评测菜单且 `/api/eval/**` 返回 403 JSON。
- **Canary 运维**：默认关闭（`EVAL_CANARY_ENABLED=false`）；手动 `POST /api/eval/canary/run` 不受开关限制。
  生产启用需同时设置 `EVAL_CANARY_ENABLED=true`、`EVAL_CANARY_CRON`（Spring 6 位 cron，默认 `0 0 */6 * * *`）、
  `EVAL_CANARY_SUITE`（默认 `smoke-compliance`）、`EVAL_CANARY_EPOCHS`（默认 1）、`EVAL_CANARY_WEBHOOK_URL`、
  `EVAL_CANARY_ALERT_FORMAT=json|slack`、`EVAL_CANARY_ALERT_COOLDOWN_SECONDS`（默认 1800）、`EVAL_CANARY_DASHBOARD_URL` 等。
  默认 compose 已把常用 `EVAL_*`（含全部 `EVAL_CANARY_*`）从 `.env` 注入 backend，通常只需在 `.env` 设置 `EVAL_CANARY_ENABLED=true`、cron、suite/epochs、webhook 等后重新 `deploy`/`docker compose up -d` 即可。下面 override 仅用于覆盖/添加基座未声明的额外变量（例如 `EVAL_WORKSPACE_ROOT` 等注释占位符或自定义配置）：

  ```yaml
  # docker-compose.override.yml（与 base compose 自动合并；无需改仓库内 docker-compose.yml）
  services:
    backend:
      environment:
        EVAL_ALLOWED_USERS: "mofete"
        EVAL_USERNAME: "mofete"
        EVAL_CANARY_ENABLED: "true"
        EVAL_CANARY_CRON: "0 0 */6 * * *"
        EVAL_CANARY_SUITE: "smoke-compliance"
        EVAL_CANARY_EPOCHS: "1"
        EVAL_CANARY_WEBHOOK_URL: "https://hooks.example.test/eval"
        EVAL_CANARY_ALERT_FORMAT: "json"
        EVAL_CANARY_DASHBOARD_URL: "https://eval.example.test"
  ```
  或等价地在 `.env` 的 `JAVA_OPTS` 追加 `-Duct8086.ai.eval.canary.enabled=true -Duct8086.ai.eval.canary.alert-webhook-url=...`
  （其他键同理），然后重新 `deploy` / `docker compose up -d` 使环境生效。
  `GET /api/eval/canary/status`、`POST /api/eval/canary/run`、`GET /api/eval/canary/events?limit=20`
  需 `mofete` cookie；前端 `/eval` 顶部指挥条 `CANARY · ON/OFF/—` 可打开 Canary 弹窗查看配置/最近事件并手动触发。
  Canary 事件表建表脚本为 `docker/mysql/init/migration_add_eval_v4.sql`（宿主机手工执行一次；bundled `mysql-migrate` 自动执行）；
  P2-A A/B 实验列迁移为 `migration_add_eval_v5.sql`（同样可自动/手工执行）。
  并发由 Redis 分布式锁 `harness:eval:canary:lock` 保证单实例执行；当前运行态（runId/startedAt/trigger/
  ownerInstance/status）写入 `harness:eval:canary:current` 供多副本 status 一致读取（owner 条件清除 + TTL）；
  Redis 不可用时锁与运行态均 WARN 并降级本实例内存（多副本互斥/共享失效）；超时调用幂等 `cancelRun` 取消 run；
  真实 LLM 费用等限制见 [evaluation.md](./evaluation.md) §4.1/§4.3/§19。

## 6.6 发布审批、版本化、自动回滚与 `--rollback`（P2 阶段 B）

`deploy.sh` / `deploy.ps1` 在保持原有默认用法兼容的前提下，新增发布安全能力：
**发布前镜像快照与版本化 tag、部署状态文件、发布审批门、失败自动回滚、手动 `--rollback` 与 `--dry-run`**。
本批只在 fake docker / 临时目录 / `--dry-run` / 语法解析下验证，**未真实重启当前运行容器**。

### 参数与环境变量

| bash（`deploy.sh`） | PowerShell（`deploy.ps1`） | 环境变量 | 默认 | 说明 |
|---|---|---|---|---|
| `--require-approval` | `-RequireApproval` | — | 关闭 | 开启后必须提供非空审批人/审批单号，否则拒绝部署（exit 非 0，且不修改容器/镜像/状态） |
| `--approved-by NAME` | `-ApprovedBy NAME` | `DEPLOY_APPROVED_BY` | 空 | 审批人姓名（写入状态与日志，不含敏感信息） |
| `--approval-id ID` | `-ApprovalId ID` | `DEPLOY_APPROVAL_ID` / `RELEASE_APPROVAL_ID` | 空 | 审批单号/变更单 ID（与 `--approved-by` 至少提供一个；`DEPLOY_APPROVAL_ID` 优先于 `RELEASE_APPROVAL_ID`） |
| `--no-auto-rollback` | `-NoAutoRollback` | — | 自动回滚开启 | 失败时不回滚（保留新容器，需人工处理） |
| `--dry-run` | `-DryRun` | — | 关闭 | 打印审批校验/快照/部署/门禁/回滚计划；不创建 `.env`/日志目录，不修改容器、镜像或状态文件 |
| `--rollback` | `-Rollback` | — | 关闭 | 恢复到最近一次回滚快照（上一版 known-good 镜像）；无状态/无快照明确失败 |
| — | — | `DEPLOY_STATE_DIR` | `.deploy-state` | 状态/失败日志目录（已 `.gitignore`） |
| — | — | `DEPLOY_TIMESTAMP` | 当前 UTC 时间 | 可选的确定性时间戳（用于 `rollback-<timestamp>` 与版本 tag，测试/演练用） |
| — | — | `DEPLOY_FAKE=1` | 关闭 | **仅测试钩子**：跳过 Docker daemon 可达性、LLM Key 与日志目录检查（配合 PATH 中 fake docker 使用，禁止真实部署启用） |

**参数组合校验**：

- `--require-approval` 与 `--approved-by`/`--approval-id` 均缺失（含 env）→ 在任何 docker 变更前 exit 1；
  审批字段长度 ≤200 且不允许控制字符/换行。
- `--rollback` 与 `--eval-gate` 互斥（回滚不跑门禁）→ exit 1。
- `--rollback --dry-run` 合法：只打印将执行的 retag/up/health/state 步骤并校验回滚镜像存在，不修改任何内容。
- `--dry-run` 与其它部署参数（`--bundled-mysql`/`--eval-gate`/`--require-approval` 等）可组合，用于人工确认与自动化测试。

### 1) 部署前快照与版本化

- **镜像名确认**：`docker compose config --images` 输出 `java-harness-backend:latest`、`java-harness-frontend:latest`
  （以及 `pgvector/pgvector:pg16`、`redis:7-alpine`），脚本按此镜像名回滚/打 tag。
- **快照**：部署前读取当前 `java-harness-backend` / `java-harness-frontend` 容器镜像 ID
  （`docker inspect -f '{{.Image}}'`，容器不存在时回退 `docker image inspect`，再回退状态文件中的 knownGood image id），
  用 `docker tag` 备份为 `java-harness-backend:rollback-<UTC时间戳>` / `java-harness-frontend:rollback-<UTC时间戳>`；
  任一 tag 失败只记录 WARN 并把快照标记为不可用（不阻塞部署，但无自动回滚能力）。
- **首次部署**：旧容器/旧镜像都不存在时明确打印
  `First deployment or previous image not found: skipping rollback snapshot (no rollback image will be available).`
  且不创建回滚 tag；状态中 `rollbackSnapshot` 为空；后续 `--rollback` 会明确失败。
- **版本 tag**：部署健康（且门禁通过）后，给新运行的 backend/frontend 镜像打 `<repo>:<git短sha>`
  （如 `java-harness-backend:47c680f`）；无 git 信息时回退为 `<repo>:<UTC时间戳>`；记录 git dirty 标记。
- **状态文件 `.deploy-state/state.json`**（已加入 `.gitignore`，**不保存任何 secret**，只记录审批人/审批单号、git/镜像 tag/id、结果）：

  ```json
  {
    "scriptVersion": "deploy-v2",
    "updatedAt": "2026-01-01T00:00:00Z",
    "knownGood": {
      "deployedAt": "...", "gitCommit": "...", "gitCommitShort": "47c680f", "gitDirty": "true",
      "backendImageTag": "java-harness-backend:latest", "backendImageId": "sha256:...",
      "backendVersionTag": "java-harness-backend:47c680f",
      "frontendImageTag": "java-harness-frontend:latest", "frontendImageId": "sha256:...",
      "frontendVersionTag": "java-harness-frontend:47c680f",
      "approvalRequired": true, "approvedBy": "alice", "approvalId": "REL-2026-001",
      "evalGateEnabled": true, "evalGatePassed": true, "evalGateSuite": "conversation-understanding"
    },
    "previousKnownGood": { "prevDeployedAt": "...", "prevGitCommit": "...", "prevBackendImageId": "...", "...": "..." },
    "lastAttempt": {
      "attemptStartedAt": "...", "attemptFinishedAt": "...", "attemptMode": "deploy|rollback",
      "attemptStatus": "success|failed|rolled-back|rollback-failed|in-progress",
      "attemptFailureStage": "compose-up|health|eval-gate", "attemptFailureReason": "...",
      "attemptFailureLog": ".deploy-state/logs/<ts>-failed-<stage>.log",
      "attemptApprovalRequired": true, "attemptApprovedBy": "alice", "attemptApprovalId": "REL-2026-001",
      "attemptEvalGateEnabled": true, "attemptEvalGatePassed": false, "attemptEvalGateExitCode": "1",
      "attemptRolledBack": true, "attemptRollbackSuccess": true, "attemptRollbackMessage": "..."
    },
    "rollbackSnapshot": {
      "rollbackCapturedAt": "...", "rollbackGitCommit": "...", "rollbackGitCommitShort": "...",
      "rollbackBackendTag": "java-harness-backend:rollback-<ts>",
      "rollbackBackendImageId": "sha256:...",
      "rollbackFrontendTag": "java-harness-frontend:rollback-<ts>",
      "rollbackFrontendImageId": "sha256:..."
    }
  }
  ```

- **known-good 只在成功后更新**：成功部署写入 `knownGood` = 新版本、`previousKnownGood` = 旧 knownGood、
  `rollbackSnapshot` = 本次部署前快照；`lastAttempt.status=success`。失败/回滚只更新 `lastAttempt`
  （且 `knownGood` 保持原值，`rollbackSnapshot` 保存本次部署前捕获的快照供手动 `--rollback`）。
  状态文件通过临时文件 + 原子 `mv`/`Move-Item` 写入。

### 2) 自动回滚

- **触发条件**：`docker compose up` 非 0 退出、健康检查失败（unhealthy / mysql-migrate 失败 / 超时）、
  `--eval-gate` 失败（EXIT 1/2）。默认自动回滚；`--no-auto-rollback` / `-NoAutoRollback` 关闭。
- **回滚动作**：
  1. 保留失败现场：把 backend/frontend 容器 `status`/`exit`/`health`、`docker compose ps` 与 `logs --tail=120`
     写入 `.deploy-state/logs/<UTC时间戳>-failed-<stage>.log`（路径记录在 `lastAttempt.attemptFailureLog`）；
  2. `docker tag <rollbackTag> java-harness-backend:latest` 与 `docker tag <rollbackTag> java-harness-frontend:latest`；
  3. `docker compose ... up -d --no-build --remove-orphans` 重建 backend/frontend（**不删数据卷、不执行 DB 回滚**）；
  4. 再次执行健康检查（同一 `--timeout` 逻辑），输出明确结果：
     - 回滚成功：`ROLLED BACK to previous known-good images and rollback health check passed`，状态 `lastAttempt.status=rolled-back`、
       `attemptRolledBack=true`、`attemptRollbackSuccess=true`；部署脚本仍以非 0 退出（部署失败）。
     - 回滚失败：`automatic rollback failed`，状态 `rollback-failed`、`attemptRollbackSuccess=false`；脚本以非 0 退出，
       需人工介入（可重试 `--rollback` 或 `docker compose logs` 排查）。
     - 无可快照/关闭自动回滚：状态 `failed`，明确提示 `cannot auto-rollback` / `Auto-rollback disabled`。
- **重要限制**：自动回滚**仅恢复镜像到上一 known-good 并重建 backend/frontend 容器**；
  **不删除数据卷、不回滚数据库数据变更、不回滚已执行的 DB 迁移**（例如本仓库需手工/迁移脚本升级的
  `migration_add_eval_v6.sql`）。若新版本已执行不兼容迁移，回滚镜像后应用可能与数据库 schema 不匹配，
  需按数据库升级流程单独评估/回退（先备份、显式确认实例）。脚本在回滚日志中会明确打印
  `Database volumes, data changes and DB migrations are NOT rolled back`。

### 3) 手动 `--rollback`

```bash
# Linux / Git Bash
bash deploy.sh --rollback              # 恢复 rollbackSnapshot 镜像并健康检查
bash deploy.sh --rollback --dry-run    # 只校验并打印将执行的步骤（不修改容器/镜像/状态）
```

```powershell
# Windows PowerShell 5.1 / 7
.\deploy.ps1 -Rollback
.\deploy.ps1 -Rollback -DryRun
```

- 读取 `.deploy-state/state.json` 的 `rollbackSnapshot.rollbackBackendTag`/`rollbackFrontendTag`；
  状态文件不存在或无快照 → 明确失败并 exit 1；回滚镜像不存在 → 失败并打印缺失镜像名。
- 成功流程与自动回滚一致（retag + `up -d --no-build --remove-orphans` + 健康检查），成功后把
  `knownGood` 更新为恢复版本（优先使用 `previousKnownGood` 元数据，否则用快照中的 git/image 信息重建），
  旧 knownGood 移入 `previousKnownGood`，`lastAttempt.attemptMode=rollback`、`status=rolled-back`。
  失败时 `lastAttempt.status=rollback-failed`、`knownGood` 不更新，exit 1。
- 同样**仅镜像级回滚，不回滚 DB 数据/迁移**；重复执行 `--rollback` 幂等恢复到同一快照。

### 4) `--dry-run` / `-DryRun`

- 打印：脚本版本与时间戳、审批校验结果（required/approvedBy/approvalId）、git commit/dirty、将创建的
  rollback tag 与当前镜像 ID、自动回滚是否可用、将执行的 `docker compose ... up` 命令、健康检查、
  eval gate 计划、成功后版本 tag 计划、状态文件路径与手动回滚入口。
- **不修改**：不创建/修改 `.env`、不创建宿主机日志目录、不执行 `docker tag`/`docker compose up`、
  不写 `.deploy-state` 或失败日志；可安全用于人工确认与自动化测试。
- 若同时传 `--require-approval` 且缺少审批信息，`--dry-run` 也会先拒绝（exit 非 0），便于验证审批门。

### 5) 测试与验证（不触碰真实容器）

```bash
# bash 语法与 fake docker 自动化测试（关键分支：审批/快照/版本化/自动回滚/门禁失败/up 失败/
# 回滚失败/手动 --rollback/--dry-run/首次部署无快照/二次部署 previousKnownGood）
bash -n deploy.sh
bash scripts/test-deploy-safety.sh

# PowerShell：语法解析 + dry-run（更完整的 fake docker 流程可在 Windows/PowerShell 环境按同一思路验证）
powershell -NoProfile -Command "$t=$null;$e=$null;[System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path 'deploy.ps1').Path,[ref]$t,[ref]$e)|Out-Null; if($e.Count){$e|%{$_.Message}; exit 1}else{'PARSE_OK'}"
$env:DEPLOY_FAKE='1'; .\deploy.ps1 -DryRun
```

`scripts/test-deploy-safety.sh` 使用 `PATH` 指向 fake `docker`、临时工作区、`DEPLOY_FAKE=1` 与临时
`DEPLOY_STATE_DIR`，不调用真实 Docker daemon、不改仓库 `.deploy-state`、不重启任何容器。

### 6) 已知限制

- **仅单机 Docker Compose 镜像级回滚**：不支持蓝绿/金丝雀发布、K8s/多副本滚动、跨主机编排；
  无分布式部署锁/租约，并发执行两个 deploy 可能互相覆盖状态与 tag，需在发布窗口人工串行。
- **不回滚 DB**：不删除数据卷、不回滚数据变更/DB 迁移、不恢复业务库快照；数据回滚需按数据库备份/迁移流程单独处理。
- **状态文件是本地文件**：`.deploy-state/` 不随 git 提交、不跨机器同步；换机器/清理目录会失去回滚快照索引
  （镜像 tag 可能仍在本地 Docker 中，可用 `docker images | grep rollback` 手工恢复）。
- **磁盘占用**：回滚/版本 tag 是本地镜像引用，长期运行会累积历史镜像；需按需清理旧 tag（`docker image prune`/手工 `docker rmi`）。
- **首次部署/镜像被清理**：无旧镜像或被 `docker rmi`/prune 清理后无法自动/手动回滚；回滚前脚本会校验 tag 存在。
- **审批门是部署脚本级**：要求显式审批人/审批单号并写入状态/日志，但不是组织级 RBAC/审批工作流（不接入外部审批系统）；
  默认不强制以保持兼容，生产推荐 `--require-approval --eval-gate`。
- **端口/环境变更不随镜像回滚**：`.env`/compose 配置变更若已生效，回滚镜像不会回退 `.env`；
  需要连同配置快照一并管理。

## 7. 镜像与关键实现说明

### 后端（根 `Dockerfile`）

- 多阶段：`maven:3.9-eclipse-temurin-21` 构建 → `eclipse-temurin:21-jre` 运行。
- 依赖缓存：先复制 `pom.xml` 执行 `dependency:go-offline`，并使用 BuildKit cache mount `/root/.m2/repository`；`docker/maven-settings.xml` 使用阿里云 Maven 镜像（可按需修改）。
- 运行时：非 root 用户 `harness`（uid/gid 10001），`/app/logs`、`/app/.uct8086` 可写；`LOG_DIR=/app/logs` 为默认日志目录（Compose 挂载到宿主机 `LOG_HOST_DIR`，默认 `./logs`）；`TZ` 可配置（默认 `Asia/Shanghai`），`LANG/LC_ALL=C.UTF-8`，JVM `-Dfile.encoding=UTF-8`，`JAVA_OPTS` 可配置（默认 `MaxRAMPercentage=75%`、G1GC）。
- 日志：`logback-spring.xml` 同时挂载 `CONSOLE` 与滚动文件 `FILE`（`${LOG_DIR}/uct8086-ai.log`，50MB/30 天/5GB，不压缩），根级别 `INFO`，控制台/文件格式分别由 `logging.pattern.console` / `logging.pattern.file` 控制。
- 健康检查：`/actuator/health`（`SecurityConfig` 已 `permitAll`），Dockerfile 与 Compose 均配置 `HEALTHCHECK`。
- 运行时包含 `bash`、`curl` 等基础工具，但为最小化 JRE 镜像，未安装 Python/Node/Maven/Git/docker CLI；Agent 的 `bash` 工具（process 模式）只能使用镜像内已有命令，如需扩展请自行在 Dockerfile 增加。启用 `sandbox.mode=docker` 还需额外安装 docker CLI 并让容器访问 Docker daemon（见第 4 节沙箱说明）。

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
- **端口占用**：修改 `.env` 中 `FRONTEND_PORT` / `POSTGRES_HOST_PORT` / `REDIS_HOST_PORT`（bundled 模式还有 `MYSQL_HOST_PORT`）等。默认宿主机端口已避开常见占用：前端 `8081`、PostgreSQL `5433`、Redis `6380`、后端 `9081`（仅回环）；宿主机 MySQL 默认保持 `3306`，bundled 内置 MySQL 默认 `127.0.0.1:3307`。
- **默认模式后端连不上宿主机 MySQL / `Access denied` / 超时**：
  - 确认 `.env` 的 `MYSQL_HOST`（默认 `host.docker.internal`）、`MYSQL_PORT`（默认 `3306`）、`MYSQL_DATABASE`、`MYSQL_USER`、`MYSQL_PASSWORD` 与宿主机 MySQL 实际一致。
  - Linux 下 `host.docker.internal` 依赖 compose 的 `extra_hosts: host.docker.internal:host-gateway`；若解析或连通异常，可改为宿主机桥接网关 IP（`docker network inspect java-harness_harness-net` 的 Gateway，或 `ip addr show docker0` 所示地址）。
  - 确认宿主机 MySQL 监听地址不是仅 `127.0.0.1`（`bind-address` 需允许容器来源，如 `0.0.0.0` 或桥接网卡地址），并检查宿主机防火墙放行 `3306`。
  - `Access denied for user`：确认账号密码正确且账号 host 允许容器来源（如 `'harness'@'%'`；仅 `'harness'@'localhost'` 无法从容器连接）；用 `SELECT user,host FROM mysql.user;` 检查并按第 2 节授权。
  - 排查命令：`docker compose logs backend | grep -i -E "mysql|jdbc|access denied"`；容器内解析检查 `docker compose exec backend getent hosts host.docker.internal`；也可临时用带 `--add-host=host.docker.internal:host-gateway` 的 `mysql:8.0` 容器复测连通性。
- **SQL 执行到了哪个库 / 两套 MySQL 数据不一致**：默认模式只连宿主机 `3306`（`uct8086_ai` 所在的本地 MySQL）；`127.0.0.1:3307` 仅在 bundled 模式或旧版运行中的 `java-harness-mysql` 容器中存在。先通过 `docker compose ps`、`docker ps` 与 `.env` 确认当前实际端口映射和 `MYSQL_HOST`/`MYSQL_PORT`/`MYSQL_DATABASE`；手工执行 SQL 时显式带 `-h 127.0.0.1 -P 3306` 并在命令中指定 `uct8086_ai`，用 `SELECT DATABASE();` / `SHOW VARIABLES LIKE 'port';` 确认目标实例。旧运行中 stack 切换步骤见第 3 节末尾。
- **后端一直不健康**：`docker compose logs backend` 查看；默认模式常见原因为未填写 `SPRING_AI_OPENAI_API_KEY`、宿主机 MySQL 未启动/未建库/未授权/凭据不符/端口或 host 不通；bundled 模式还需确认 `mysql` 健康且 `mysql-migrate` 成功退出（凭据与已有数据卷不一致也会失败）。
- **宿主机 `./logs` 没有日志或容器报权限错误**：确认 `.env` 的 `LOG_HOST_DIR` 指向的目录存在且可写；后端以 uid/gid `10001` 运行，Linux 下执行 `sudo chown -R 10001:10001 logs`（或 `chmod o+wx logs`）后重启后端（`docker compose restart backend`）。若通过 `docker compose up` 手动启动且目录不存在，Docker 可能以 root 创建该目录，同样需要处理权限。也可用 `docker compose logs backend` / `docker compose exec backend ls -l /app/logs` 进一步确认。
- **日志占用磁盘过多**：日志保留 30 天且历史总大小上限 5GB；可删除历史滚动文件 `logs/uct8086-ai.20*.log`，或按需调小 `src/main/resources/logback-spring.xml` 的 `maxHistory` / `totalSizeCap`。
- **`mysql-migrate` 失败（仅 bundled 模式）**：查看 `docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml logs mysql-migrate`；确认 `harness_session` 表存在；若使用已有数据卷且数据卷内账号与 `.env` 的 `BUNDLED_MYSQL_*` 不一致，需用 root 登录容器手动同步账号或重置 `mysql-data`（默认宿主 MySQL 模式不运行 `mysql-migrate`，迁移脚本需按第 6 节手动执行）。
- **Ollama / pgvector**：Ollama 未在 Compose 中启动；默认通过 `host.docker.internal:11434` 访问。未运行 Ollama、`VECTOR_STORE_ENABLED=false` 或 PG 不可用时，对话主流程与 MySQL 词面/全文检索仍可用，向量召回 fail-open 降级为空（日志 WARN + `harness_vector_fallback_total` 指标），不会阻塞聊天/知识库/RAG。向量表缺失可执行 `docker/postgres/init/02-vector-index.sql` 或开启 `VECTOR_AUTO_CREATE_SCHEMA=true`。
- **前端 `dist` / `node_modules`**：已通过 `.dockerignore` 排除，镜像内始终重新构建。
- **Windows 脚本**：`deploy.ps1` 仅使用 ASCII 输出以兼容 Windows PowerShell 5.1；`deploy.sh` 为 LF 行尾，可在 Git Bash / WSL / Linux 运行。
- **评测菜单不可见 / `/eval` 被重定向 / 评测 API 403**：确认当前登录账号在 `EVAL_ALLOWED_USERS`（默认 `mofete`）名单内、`/api/auth/me` 返回 `canEvaluate=true`；`admin`/`Cruise` 无评测权限（不按 `ROLE_ADMIN` 放行）。若名单修改后仍未生效，检查变量是否真正进入 backend 容器（见第 4 节透传说明）。
- **`.env` 里的 `EVAL_*` / `EVAL_CANARY_*` 在容器中不生效**：`docker-compose.yml` 已透传常用变量到 `backend`；请确认修改 `.env` 后已执行 `deploy`/`docker compose up -d` 重建容器，并用 `docker exec java-harness-backend printenv | grep -E 'EVAL_|CONVERSATION_LLM_MODEL|RAG_RERANK_MODEL'` 核对。注意例外：`EVAL_PASSWORD` 只供 deploy/门禁脚本读取（直接运行 `scripts/eval-gate.*` 时需在进程环境提供）；`EVAL_BASE_URL` 只从 shell 环境或 `--eval-base-url`/`-EvalBaseUrl` 读取（脚本不解析 `.env`）；`EVAL_WORKSPACE_ROOT`/`EVAL_SUITE_DIR`/`EVAL_USER_ID` 在 `application.yml` 中为注释占位符，需取消注释或 `JAVA_OPTS -D`；未声明的额外变量可通过 `docker-compose.override.yml` 或 `JAVA_OPTS -D` 注入。
- **评测接口 500 / 表不存在（`eval_custom_case`、`eval_canary_event`、`eval_judge_review`、`harness_mcp_server` 等）**：宿主机 MySQL 未执行对应 `migration_add_*.sql`（Judge 人工复核需 `migration_add_eval_v6.sql`）；按第 6 节与 `docs/evaluation.md` §17 执行并验证（bundled 模式查看 `mysql-migrate` 日志）。
- **部署被拒绝（`--require-approval`）**：确认提供非空 `--approved-by`/`-ApprovedBy` 或 `DEPLOY_APPROVAL_ID`/`RELEASE_APPROVAL_ID`（或 `DEPLOY_APPROVED_BY`）；该检查发生在任何容器/镜像变更前，不会影响正在运行的服务。
- **部署失败后容器/版本状态**：查看 `.deploy-state/state.json` 的 `lastAttempt`（`attemptFailureStage`/`attemptRolledBack`/`attemptRollbackSuccess`/`attemptFailureLog`）与 `.deploy-state/logs/<ts>-failed-*.log`；自动回滚成功仍会以非 0 退出；若 `attemptStatus=rollback-failed` 或使用了 `--no-auto-rollback`，确认镜像 tag（`docker images | grep -E 'rollback|java-harness'`）后手工执行 `bash deploy.sh --rollback` / `.\deploy.ps1 -Rollback`。注意自动/手动回滚都不回滚数据库数据或迁移。
- **`--rollback` 失败（No rollback snapshot found / rollback image not found）**：首次部署或快照 tag 被清理时无回滚快照；先成功部署一次（或确认 `docker images` 中仍存在 `java-harness-backend:rollback-*`/`java-harness-frontend:rollback-*`），必要时手工 `docker tag` 恢复镜像名后执行 `docker compose up -d --no-build`。部署前请确认 DB 迁移/数据是否需要单独回退。
- **Canary 没有按 cron 触发**：确认 `EVAL_CANARY_ENABLED=true` 且已进入 backend（或直接 `-Duct8086.ai.eval.canary.enabled=true`）、cron 为 Spring 6 位且时区正确（容器 `TZ` 默认 `Asia/Shanghai`）、`eval-username`（默认 `mofete`）账号存在（`migration_add_eval_v2.sql`）、当前没有其它 Canary 在运行（分布式锁 `harness:eval:canary:lock`，Redis 不可用时降级内存锁并 WARN）；可在前端 Canary 弹窗或 `POST /api/eval/canary/run` 手动触发，并查看 `eval_canary_event` 的 `webhook_status`/`webhook_error`（`WEBHOOK_URL` 为空时状态为 `DISABLED` 属正常）。
- **多副本/Redis 相关（P1 阶段 A）**：
  - 子代理注册表默认 `registry-mode=auto`：启动日志 `[SUBAGENT] registry backend=redis|memory`；若看到
    `Redis unreachable ... falling back to in-memory` 或运行期 `[SUBAGENT] Redis ... failed ... degrading`，说明
    多副本状态共享/同名冲突检测已降级为单实例（仅本实例可见，重启丢状态）；恢复 Redis 后重启实例可回到 Redis 后端。
  - Canary 锁在 Redis 不可用时同样降级为进程内锁并 WARN（多副本可能重复触发）；日志关键字 `[LOCK] Redis acquire failed`。
  - 子代理 RUNNING 态的 Redis 键为 `harness:subagent:{userId}:{name}`、claim 锁
    `harness:subagent:lock:{userId}:{name}`、诊断索引 `harness:subagent:index:{userId}`；TTL 与心跳由
    `uct8086.ai.orchestration.subagent-ttl-seconds`/`subagent-heartbeat-seconds`/`subagent-terminal-ttl-seconds` 控制。
    `task_stop` 跨实例为协作式取消（共享 STOPPED 标记 + 运行实例节流检查点），正在进行的模型/工具调用可能先完成。
  - 工具调用僵死清理（`harness_tool_invocation` RUNNING 超时转 FAILED/INTERNAL）由
    `uct8086.ai.tool-invocation.*` 控制（默认 1800s、每 10 分钟 cron + 启动一次）；无新表/新索引/迁移需求
    （沿用已有 `idx_tool_invocation_status_time`）。
  - Eval 启动孤儿告警：查看日志 `[EVAL] startup found N stale PENDING/RUNNING run(s)`，只读提示，
    用 `POST /api/eval/runs/{id}/cancel` 或 `resume` 运维处理，不自动误杀其他实例任务。
- **`eval-gate` 登录失败 / 门禁失败 / 超时**：确认门禁脚本使用的 `EVAL_BASE_URL` 从 runner/宿主机可达、`mofete` 密码已按生产修改并与 `EVAL_PASSWORD` 一致、`mofete` 在 `EVAL_ALLOWED_USERS` 名单内；退出码 `2` 表示等待超时（可调大 `--eval-timeout`/`--timeout-seconds` 或 `-EvalTimeoutSeconds`），报告仍会写入 `eval-reports/`；若 `baselineComparison.regression=true` 导致阻断，可检查基线与 gate 重跑，或使用 `--ignore-regression`/`-EvalIgnoreRegression`（仅忽略回归）。
- **MCP 配置/评测 fixture 找不到**：确认已执行 `migration_add_mcp_v1.sql`（`harness_mcp_server` 表存在）且旧 `.uct8086/mcp-servers/*.json` 已导入（见 `docs/configuration.md` MCP 小节）；评测 `fixture.mcp_servers` 指向容器内可达的测试 MCP 地址（如 `http://host.docker.internal:9083/mcp`）。
- **未在本环境实际启动容器**：若开发机 Docker daemon 未启动，只能做 `docker compose config` 与静态校验；请在具备 Docker daemon 的机器上执行首次 `deploy` 验证镜像构建与健康状态。
- **Bash 沙箱报 Docker 不可用 / 命令被拒绝**：默认 `SANDBOX_MODE=process` 不依赖 Docker，属正常加固模式（非容器隔离）；若显式启用 `SANDBOX_MODE=docker`，查看日志 `[SANDBOX] Docker 沙箱不可用...fail-closed`，确认 backend 容器内 `docker version` 可执行且能访问 daemon（socket 挂载/权限）；未配置 `SANDBOX_FALLBACK_TO_PROCESS=true` 时命令不会执行（fail-closed，预期行为）。
- **审批弹窗一直等待/点击后提示已失效**：确认登录态有效且审批未超过 `approval.timeout-seconds`（默认 60s，超时后端返回 `approval_resolved` TIMEOUT 并拒绝工具）；重复点击/其他标签页已处理会得到 409，未知/已过期 404，跨用户 403；停止生成、SSE 断开或切换会话会取消等待并清理弹窗；同步接口（附加上下文/非流式）默认拒绝需要审批的工具属预期行为。
