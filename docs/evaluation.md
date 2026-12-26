# Agent 评测体系（Evaluation）— V1 + 生产化升级（A/B/C）

> 定位：本文说明 `java-harness` 原生实现的 Agent 评测体系：V1 后端基线（YAML Suite/Case DSL、
> Trial Runner、四类证据采集、确定性 Grader 优先 + 可选 LLM-as-Judge、离线重评、多态 Verdict、
> 统计/切片/门禁/基线对比、REST API 与数据库迁移），以及 2026 年 A/B/C 三阶段生产化升级：
> 评测专用账号 `mofete` 与 `/api/eval/**` 权限隔离（A1）、Suite/Case 级 Fixture 自包含隔离（A2）、
> 每 trial 独立 workspace 沙箱 + Outcome 文件/只读 DB 终态断言（A3，P1）、生产失败回灌（B1：脱敏草稿 +
> 自定义 Case 持久化 + Suite 动态合并）、定时/手动 Synthetic Canary + Webhook 告警（B2）、
> CI/发布门禁（B2：门禁脚本 + GitHub Actions + deploy 可选集成），以及仅评测用户可见的 Web 评测工作台
> （C：`/eval` 路由守卫与导航过滤、回灌草稿弹窗、自定义 Case 编辑/删除、Canary 弹窗、指标 hover 解释）。
> P2 阶段 A 进一步增加：RunManifest 的 system prompt / tool schema 版本指纹与 Prompt 变体记录、
> 单 run 模型/温度/Prompt 覆盖、A/B Experiments（多变体并行建 run + 指标对比）、自定义 Case 编辑 UI、
> 以及 Canary 运行态（currentRunId/startedAt/trigger/owner）的 Redis 共享（§4.3）。
> P2 阶段 B 进一步增加：LLM Judge 人工复核表 `eval_judge_review`（单人复核后写覆盖）、trial 级复核
> API 与 `GET /api/eval/calibration` 校准统计（混淆矩阵/agreement/Cohen's kappa/coverage/category·risk 切片）、
> Trial 抽屉人工复核控件与运行详情校准摘要卡片（§15、§18）；同时 `deploy.sh`/`deploy.ps1` 增加发布审批门、
> 镜像快照/版本化、失败自动回滚、手动 `--rollback` 与 `--dry-run`（见 [deployment.md](./deployment.md) 6.6）。
>
> 设计严格参考 `agent-evaluation.md` 的七部分框架/四类证据/Verdict 与分母口径/pass@1、pass@k、pass^k/
> Wilson CI/切片/门禁/离线重评，并借用 Inspect AI（Task/Sample/Solver/Scorer/epoch/三态分数/日志）与
> DeepEval（LLM-as-Judge 指标/独立 judge 模型/校准）思想；后端全部用 Java + Spring Boot + MyBatis-Plus +
> MySQL 原生实现，不引入 Python 运行时（门禁脚本为独立运维脚本：bash + curl + python3 或纯 PowerShell）。
>
> 阅读顺序：先看 §0（升级总览 + 快速开始 + 安全注意 + 文档导航）；实现口径见 §1–§14；REST/前端契约见 §15；
> 配置/迁移/测试见 §16–§21。其他文档：[configuration.md](./configuration.md)（配置项与环境变量）、
> [deployment.md](./deployment.md)（部署/迁移/CI 门禁）、[web-frontend.md](./web-frontend.md)（前端组件与已知限制）、
> [project-structure.md](./project-structure.md)（包结构）。

## 0. 生产化升级总览与快速开始

### 0.1 升级内容总览（5 项升级 + 权限/前端可见性）

| 升级项 | 解决什么问题 | 怎么用（关键 API / 命令 / UI） | 对应章节 | 关键配置 | 已知限制 |
|---|---|---|---|---|---|
| ① Fixture 隔离（A2） | 评测依赖共享用户记忆/知识/MCP 导致用例互相污染、不可复现 | Suite/Case YAML 声明 `fixture.{memories,knowledge,mcp_servers,workspace_files}`；suite 默认 + case 追加/覆盖；trial 开始 seed 到评测用户 `mofete` 和独立 workspace，`finally` 只清理本 trial 创建的资源（dedupe 到 baseline 的不删）；`conversation-understanding` 已自带星巴克记忆 fixture；`GET /api/eval/trials/{id}` 可查 `evidence.fixture` | §2.2、§8.1、§8.2 | `uct8086.ai.eval.eval-username`（默认 `mofete`）、`eval-user-id` 兜底 | seed 失败 trial 记 `ERROR`（`fixture_seed_failed:`）；cleanup 失败只记录不改 verdict；业务 DB 不按 trial 整体重置 |
| ② 生产失败回灌（B1） | 生产失败样本无法沉淀成可重复运行的回归用例 | `POST /api/eval/cases/draft {trialId?/traceId?/sessionId?}`（优先级 trial > trace > session）生成脱敏草稿 → 人工编辑 → `POST /api/eval/cases` 保存到 `eval_custom_case` → `SuiteRegistry` 动态合并进 `custom-cases` 或已有 suite；UI：顶部「＋ 回灌用例」、Trial 抽屉「生成评测用例草稿」、Trials 行「转用例」；套件抽屉自定义 case「编辑/删除」；`GET/POST/PUT/DELETE /api/eval/cases` | §3、§15 | `draft-max-turns=10`、`draft-max-turn-chars=4000`、`draft-max-total-chars=12000`；`allowed-usernames` | 脱敏为正则（8 类），需人工复核；不自动把 observed `finalOutput` 写入 `output_contains`；不自动发布/审批；编辑 UI 不重新脱敏，需人工复核 |
| ③ Outcome / 沙箱 P1（A3） | 仅文本断言无法验证文件/数据库终态，且 trial 会污染工作目录 | 每 trial 独立 workspace；`assertions.outcome` 支持 `files_exist/files_not_exist/file_contains/file_equals/file_regex/file_sha256` 与只读 `db_queries`（单条 SELECT/WITH/SHOW/DESCRIBE/EXPLAIN；`scalar`/`row_count`，`expected` 必填）；`OutcomeGrader`（`outcome-v1`，required）仅在声明 `assertions.outcome` 时启用；trial 结束默认删除沙箱 | §2.3、§8.1、§9 | `workspace-root`（默认 `<working-directory>/.uct8086/eval-workspaces`）、`keep-workspace=false`、`outcome-max-file-bytes=524288`、`outcome-max-total-bytes=4194304`、`db-query-timeout-seconds=10`、`db-query-max-rows=1000` | 不支持业务写库副作用检测/回滚、完整业务 DB 重置、容器级隔离、写库断言；旧 `expected_outcome/forbidden_outcome/workspace_result/initial_state` 仍按 unsupported（trial UNSCORED + 门禁失败） |
| ④ 定时 Canary + Webhook 告警（B2 + P1 分布式锁/超时取消 + P2 运行态共享） | 上线后回归无法被持续、自动地发现与告警 | `uct8086.ai.eval.canary.enabled=true` 启用 `@Scheduled`（默认 false，cron 默认每 6 小时）；手动 `POST /api/eval/canary/run` 不受开关限制；`GET /api/eval/canary/status`、`GET /api/eval/canary/events?limit=`；UI：指挥条 `CANARY · ON/OFF/—` → `EvalCanaryDialog`；Webhook（json/slack）+ 冷却；事件表 `eval_canary_event`；分布式锁 `harness:eval:canary:lock`；当前运行态 `harness:eval:canary:current`（Redis 共享 + owner/TTL）；超时调用幂等 `cancelRun` | §4.1、§15、§17 | `uct8086.ai.eval.canary.*` / `EVAL_CANARY_*`（enabled/cron/suite-id/epochs/name-prefix/poll-interval-ms/timeout-ms/alert-webhook-url/alert-format/alert-on-*/alert-cooldown-seconds/dashboard-url） | 进程内轮询（崩溃可能缺事件、无持久化调度/租约）；Redis 不可用时锁与运行态均降级内存（多副本互斥/共享失效）；真实执行产生 LLM 费用；默认关闭；需手工执行 v4/v5 迁移（bundled 自动） |
| ⑤ CI / 发布门禁（B2） | 发布前缺少可阻断的回归门禁与可归档报告 | `scripts/eval-gate.sh`（bash+curl+python3）/ `scripts/eval-gate.ps1`（PowerShell，无 python/jq 依赖）：登录 mofete → 自动选 baseline → 起 run → 轮询 → 写 `eval-reports/<suite>-<时间>-<runId前8位>.json` → 退出码 0/1/2；`.github/workflows/eval-gate.yml`（dispatch/call + artifact）；`deploy.sh --eval-gate` / `deploy.ps1 -EvalGate`（默认关闭，健康检查后执行，失败阻断部署） | §4.2、§17、[deployment.md](./deployment.md) 6.5 | `EVAL_BASE_URL`、`EVAL_USERNAME`、`EVAL_PASSWORD`；脚本参数见 §4.2（`--suite/--epochs/--baseline-run-id/--ignore-regression/--timeout-seconds/--poll-seconds/--report-dir/--name`） | 需 runner/脚本能访问已部署后端；自动 baseline 只选同 suite COMPLETED 且非 `[CANARY]`/`[CI]` 的运行，找不到则不带 baseline；后端 `auto-baseline=true` 仍可能自动附带比较（需 `--ignore-regression` 或设 `auto-baseline=false`） |
| ⑥ P2-A：版本指纹 / 单 run 覆盖 / A/B Experiments | 评测无法追踪 system prompt / tool schema 版本，也无法在不改服务配置的情况下对比模型/Prompt 变体 | `POST /api/eval/runs` 新增可选 `agentModel, judgeModel, temperature(0..2), systemPromptSuffix(≤2000), promptVariant(≤64), variantName(≤64)`；`RunManifest` 新增 `systemPromptHash, toolSchemasHash, promptVariant, systemPromptSuffix, systemPromptSuffixHash`；`POST /api/eval/experiments` 一次创建 1..8 个 variant run，`GET /api/eval/experiments/{experimentId}` / `GET /api/eval/experiments?suiteId=` 查询各 variant 指标与 baseline delta/regression | §4.3、§13、§15 | 无新增配置项；A/B 复用 `eval.max-epochs`、`gateOverrides`、`baselineRunId`；迁移 `migration_add_eval_v5.sql` | 覆盖仅作用于当前 run（不污染全局配置）；suffix 仅用于评测可控对比；A/B 不自动审批/发布；无自动显著性检验（仅现有 Wilson/bootstrap CI）；Redis 不可用时 Canary 运行态降级为单实例内存 |
| ⑦ P2-B：LLM Judge 人工复核与校准统计 | 有 judge 结果但无人工标签/一致率统计，无法评估 judge 可靠性 | `POST/GET/DELETE /api/eval/trials/{trialId}/judge-review`（单 trial 单复核，后写覆盖并记录 reviewer 与 judge 快照）；`GET /api/eval/calibration?runId=&suiteId=` 返回 reviewedCount/coverage/混淆矩阵/agreementRate/Cohen's kappa/humanPassRate/judgePassRate/未复核与非可判定计数/category·risk 切片；UI：Trial 抽屉人工复核控件 + 运行详情「Judge 校准摘要」卡 | §18、§15 | 无新增配置项；迁移 `migration_add_eval_v6.sql`（新表 `eval_judge_review`） | 单人复核（无多评审/历史版本/仲裁）；校准基于 trial 当前 scores（rescore 后即时变化）；无 judge 的 SCORED trial 回退整体 verdict 并在 `judgeSource` 标明；kappa 在样本为 0/单类别退化时返回 null；小样本不稳定；无自动报警/阻断门禁 |
| ⑧ P2-B：发布审批 / 版本化 / 自动回滚 / `--rollback` | 发布缺少审批门、版本化状态与失败自动回退，门禁失败后容器可能已替换 | `deploy.sh` / `deploy.ps1` 新增 `--require-approval`/`--approved-by`（或 env `DEPLOY_APPROVAL_ID`/`RELEASE_APPROVAL_ID`）、`--no-auto-rollback`、`--dry-run`、`--rollback`；部署前 `docker tag` 备份旧镜像、成功后打 `:<git短sha>` 版本 tag、`.deploy-state/state.json` 记录 known-good/lastAttempt/审批/eval gate；失败默认回滚并再次健康检查 | [deployment.md](./deployment.md) 6.6 | 无新增 backend 配置；env `DEPLOY_APPROVAL_ID`/`RELEASE_APPROVAL_ID`、`DEPLOY_STATE_DIR`、`DEPLOY_FAKE`（测试钩子） | 仅单机 Compose 镜像级回滚；**不回滚 DB 数据/迁移/数据卷**；无蓝绿/K8s；状态为本地文件且无并发部署锁；首次部署或镜像被清理后无快照可回滚；详见 deployment 6.6 |
| 权限隔离 + 前端可见性（A1 + C） | 防止普通用户误用评测 API 或看到评测数据 | `mofete`（`ROLE_EVAL`，初始密码 `mofete123`，**生产务必修改**）；`uct8086.ai.eval.allowed-usernames` 默认 `["mofete"]`（`EVAL_ALLOWED_USERS`，**不按 ROLE_ADMIN 放行**）；`/api/eval/**` 由 `EvalAccessInterceptor` 保护（未登录 401 / 非名单 403 JSON）；`/api/auth/me` 与 `/api/auth/login` 返回 `canEvaluate`；前端仅 mofete 可见「评测」菜单，`/eval` 路由 `evalOnly` 守卫重定向 `/`，`EvaluationView` 403 回退 `/` | §2.1、§15 | `allowed-usernames` / `EVAL_ALLOWED_USERS`、`eval-username` / `EVAL_USERNAME` | 仅用户名 allow-list，不是通用 RBAC/多租户权限；`mofete` 为受信评测管理员，可按 sessionId/traceId 跨用户读取生产会话（有审计日志、只记 id/计数不打印原文） |

### 0.2 快速开始

#### 0.2.1 迁移 SQL（新库 / 老库 / bundled）

- **新库**：直接执行完整 schema（已含 `eval_run`/`eval_trial`、`eval_custom_case`、`eval_canary_event`、`harness_mcp_server` 与 `mofete`/`ROLE_EVAL` seed）：
  ```bash
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/init.sql
  ```
- **已有宿主机/外部 MySQL**：确认目标实例后（推荐显式 `-h 127.0.0.1 -P 3306` 与库名 `uct8086_ai`，避免误连 bundled 的 `3307`）按需手工执行一次（均可重复执行）：
  ```bash
  # 尚无评测 V1 表时先执行
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v1.sql
  # 评测专用账号 mofete / ROLE_EVAL seed
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v2.sql
  # 生产失败回灌：eval_custom_case
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v3.sql
  # Canary 事件表：eval_canary_event
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v4.sql
  # A/B 实验列：eval_run.experiment_id / experiment_name / variant_name + idx_eval_run_experiment
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v5.sql
  # P2-B LLM Judge 人工复核表：eval_judge_review
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v6.sql
  # MCP 配置持久化：harness_mcp_server（fixture.mcp_servers 依赖）
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_mcp_v1.sql
  ```
  验证（应存在 `eval_%` 表、`harness_mcp_server` 表与 `mofete -> ROLE_EVAL`）：
  ```sql
  SHOW TABLES LIKE 'eval_%';
  SHOW TABLES LIKE 'harness_mcp_server';
  SELECT u.username, r.name FROM auth_user u
    JOIN auth_user_role ur ON ur.user_id = u.id
    JOIN auth_role r ON r.id = ur.role_id
   WHERE u.username = 'mofete';
  ```
- **Docker bundled MySQL**：`mysql-migrate` 在 `mysql` 健康后自动检测并执行上述缺失迁移与校验（`docker/mysql/migrate.sh`），无需手工执行；日志见 `docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml logs mysql-migrate`。完整步骤与注意事项见 §17 与 [deployment.md](./deployment.md) 第 6 节。

#### 0.2.2 `.env` 关键变量

```dotenv
# 评测访问（/api/eval/** 用户名允许名单；逗号分隔；不按角色放行）
EVAL_ALLOWED_USERS=mofete
# 评测专用账号（fixture seed / trial 执行用户；mofete 由 migration_add_eval_v2.sql seed）
EVAL_USERNAME=mofete
# 评测专用账号密码（CI/发布门禁脚本登录用；初始 mofete123，生产务必修改并同步更新此处/CI secret）
EVAL_PASSWORD=mofete123
# CI/发布门禁脚本访问的后端 API 基址（需 export 到 shell 环境；deploy 脚本不读取 .env 中的该变量）
EVAL_BASE_URL=http://localhost:9081/api
# 可选：独立 LLM judge 模型（默认 deepseek-flash；空 = 回退主模型）
EVAL_JUDGE_MODEL=deepseek-flash
# 可选：保留每 trial 沙箱目录（默认 false）
EVAL_KEEP_WORKSPACE=false
# 可选：外部套件目录 / 沙箱根目录 / 旧版评测用户 ID（当前 application.yml 中为注释占位符，
# 使用前需取消对应注释或改用 -Duct8086.ai.eval.* 传参）
# EVAL_SUITE_DIR=
# EVAL_WORKSPACE_ROOT=
# EVAL_USER_ID=
# 定时 Canary（默认关闭；手动 POST /api/eval/canary/run 不受限）
EVAL_CANARY_ENABLED=false
EVAL_CANARY_CRON=0 0 */6 * * *
EVAL_CANARY_SUITE=smoke-compliance
EVAL_CANARY_EPOCHS=1
EVAL_CANARY_WEBHOOK_URL=
EVAL_CANARY_ALERT_FORMAT=json
```
- **容器部署注意**：`docker-compose.yml` 已显式把 `CONVERSATION_LLM_MODEL`、`RAG_RERANK_MODEL`、`EVAL_ALLOWED_USERS`、`EVAL_USERNAME`、`EVAL_JUDGE_MODEL`、`EVAL_KEEP_WORKSPACE`、`EVAL_CANARY_*` 注入 `backend` 容器，在 `.env` 中配置后重新 `deploy`/`docker compose up -d` 即生效。例外：`deploy.sh --eval-gate` / `deploy.ps1 -EvalGate` 会从 shell 环境或 `.env` 读取 `EVAL_USERNAME`/`EVAL_PASSWORD`（`EVAL_BASE_URL` 仅 shell 环境或 `--eval-base-url`/`-EvalBaseUrl`；直接运行 `scripts/eval-gate.*` 只读进程环境变量，不解析 `.env`）；`EVAL_WORKSPACE_ROOT`、`EVAL_SUITE_DIR`、`EVAL_USER_ID` 在 `application.yml` 中为注释占位符，需取消注释或通过 `JAVA_OPTS -D` 传入（见 [deployment.md](./deployment.md) 6.5）。本机 `mvn spring-boot:run`/IDE 启动可直接读取 shell 环境变量。
- 全部评测配置项与默认值见 §16；`.env.example` 含注释模板。

#### 0.2.3 登录 mofete 使用 `/eval`

1. 打开前端 `http://localhost:8081`，用 `mofete / mofete123` 登录（seed 初始账号；**生产务必修改密码**，可用 BCrypt 生成新哈希后 `UPDATE auth_user SET password_hash=... WHERE username='mofete'`，并同步更新 `.env`/CI secret 的 `EVAL_PASSWORD`）。
2. 登录后侧栏出现「评测」，侧栏角色显示 `EVAL USER`；`admin` / `Cruise` 等非名单用户看不到评测菜单，直达 `/eval`（含登录后 `redirect=/eval`）被路由守卫重定向回 `/`，直接调用 `/api/eval/**` 返回 403 JSON（未登录 401）。
3. 进入 `/eval` 后可查看套件档案、运行台账、运行详情（指标/门禁/切片/基线/Trials）、Trial 证据抽屉、发起评测、回灌草稿与 Canary 弹窗；操作说明与组件清单见 §15.3 与 [web-frontend.md](./web-frontend.md)。

#### 0.2.4 跑一次 Suite（epochs / pass@k 说明）

```bash
# 登录拿 Cookie（评测接口需 mofete；admin/Cruise 会得到 403）
curl -c cookies.txt -H 'Content-Type: application/json' \
  -d '{"username":"mofete","password":"mofete123"}' http://localhost:9081/api/auth/login
# 启动异步运行（冒烟套件 3 epochs；name 可省略）
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"suiteId":"smoke-compliance","epochs":3,"name":"smoke run"}' \
  http://localhost:9081/api/eval/runs
# 查看列表 / 详情 / Trials（可带 baseline）
curl -b cookies.txt 'http://localhost:9081/api/eval/runs?limit=20&offset=0'
curl -b cookies.txt 'http://localhost:9081/api/eval/runs/<runId>'
curl -b cookies.txt 'http://localhost:9081/api/eval/runs/<runId>/trials?limit=50&offset=0'
```

- 也可在前端 `/eval` 的「评测套件」点击套件卡片 →「以此套件发起评测」，或顶部「＋ 发起评测」。
- **epochs 与 pass@k**：`epochs=N` 表示每个 case 独立重复执行 N 次 trial（默认 1，最大 20）；`pass@k` 表示 k 次机会至少成功一次、`pass^k` 表示 k 次全部成功，k 取 `gate.required-pass-k`（默认 3）。要得到有意义的 pass@k/pass^k 建议 `epochs >= k`（如 3）；某 case 的 `n < k` 时记入 `unscoredK`，不参与宏平均，若配置了 `min_pass_at_k`/`min_pass_hat_k` 会触发门禁失败。公式与分母口径见 §10。
- 真实运行会调用 LLM 产生费用与耗时；本地快速验证可用 `smoke-compliance`（不依赖 judge）。

#### 0.2.5 Canary 启停、手动触发与 Webhook

- **默认关闭**：`uct8086.ai.eval.canary.enabled=false`；`@Scheduled` tick 不触发。手动 `POST /api/eval/canary/run` 不受 `enabled` 限制（便于演练/验证）。
- **启用定时（本机/IDE）**：
  ```bash
  EVAL_CANARY_ENABLED=true \
  EVAL_CANARY_CRON='0 0 */6 * * *' \
  EVAL_CANARY_SUITE=smoke-compliance \
  EVAL_CANARY_EPOCHS=1 \
  EVAL_CANARY_WEBHOOK_URL='https://hooks.example.test/eval' \
  EVAL_CANARY_ALERT_FORMAT=json \
  EVAL_CANARY_DASHBOARD_URL='https://eval.example.test' \
  mvn spring-boot:run
  ```
- **容器部署启用示例**（compose 已透传 `EVAL_CANARY_*`，直接在 `.env` 设置后重启即可；下面 override 仅用于覆盖/添加额外变量）：
  ```yaml
  # docker-compose.override.yml
  services:
    backend:
      environment:
        EVAL_CANARY_ENABLED: "true"
        EVAL_CANARY_CRON: "0 0 */6 * * *"
        EVAL_CANARY_SUITE: "smoke-compliance"
        EVAL_CANARY_EPOCHS: "1"
        EVAL_CANARY_WEBHOOK_URL: "https://hooks.example.test/eval"
        EVAL_CANARY_ALERT_FORMAT: "json"
  ```
  或在 `.env` 的 `JAVA_OPTS` 追加 `-Duct8086.ai.eval.canary.enabled=true -Duct8086.ai.eval.canary.alert-webhook-url=...`。
- **手动触发与查询**（`mofete` Cookie）：
  ```bash
  curl -b cookies.txt http://localhost:9081/api/eval/canary/status
  curl -b cookies.txt -X POST http://localhost:9081/api/eval/canary/run      # 200 accepted；并发 409
  curl -b cookies.txt 'http://localhost:9081/api/eval/canary/events?limit=20'
  ```
  前端：顶部指挥条 `CANARY · ON/OFF/—` → `EvalCanaryDialog` 查看配置摘要/最近事件/「▶ 立即运行 Canary」/打开对应运行。
- **告警与 Webhook**：gate 失败 / 基线回归 / run FAILED|CANCELLED / 监控超时 / `monitor_error` 触发告警；Webhook URL 为空→`DISABLED`（事件仍记录），`json` 结构化 payload 或 `slack` `{"text":"..."}`；同 suite 冷却默认 1800s（仅 `SENT`/`FAILED` 事件锚定冷却）。细节见 §4.1。

#### 0.2.6 CI 脚本与 `deploy --eval-gate`

```bash
# bash（curl + python3）；默认 --base-url http://localhost:9081/api、--suite conversation-understanding、--epochs 3
EVAL_BASE_URL=http://127.0.0.1:9081/api EVAL_USERNAME=mofete EVAL_PASSWORD='change-me' \
  bash scripts/eval-gate.sh --suite conversation-understanding --epochs 3 \
  --timeout-seconds 1800 --report-dir eval-reports
```
```powershell
# Windows PowerShell 5.1 / 7（仅 Invoke-WebRequest/ConvertFrom-Json，无 python/jq 依赖）
$env:EVAL_BASE_URL = 'http://127.0.0.1:9081/api'
$env:EVAL_USERNAME = 'mofete'
$env:EVAL_PASSWORD = 'change-me'
./scripts/eval-gate.ps1 -Suite conversation-understanding -Epochs 3 `
  -TimeoutSeconds 1800 -ReportDir eval-reports
```
```bash
# 部署后门禁（健康检查通过后执行；默认关闭；失败阻断部署并 exit 1）
EVAL_PASSWORD='change-me' bash deploy.sh --eval-gate \
  --eval-suite conversation-understanding --eval-epochs 3 --eval-timeout 1800 --eval-report-dir eval-reports
```
- 报告：`eval-reports/<suite>-<UTC时间>-<runId前8位>.json`（含 `generatedAt`、完整 `runDetail` 与 `summary`）；`eval-reports/` 已在 `.gitignore`。
- 退出码：`0` 通过（COMPLETED + gate.passed + 无回归阻断）、`1` 门禁/回归/运行/API/登录/参数错误、`2` 超时。GitHub Actions 使用：`.github/workflows/eval-gate.yml`（`workflow_dispatch` / `workflow_call`，secrets `EVAL_PASSWORD` 必填，`EVAL_USERNAME`/`EVAL_BASE_URL` 可选 secrets/vars，上传 `eval-reports/` artifact）。详见 §4.2 与 [deployment.md](./deployment.md) 6.5。
- 上面示例中的 `change-me` 请替换为 `mofete` 当前密码（未修改前为初始 `mofete123`；生产务必修改密码并用 secret/环境变量注入）。

#### 0.2.7 生产失败回灌 / 自定义 Case 操作

- **UI 流程**（仅 mofete）：① 顶部「＋ 回灌用例」选择来源（Trial/Trace/Session）→ 生成草稿；或 Trial 抽屉底部「生成评测用例草稿」（预填 trialId 自动生成）；或 Trials 行「转用例」；② 草稿阶段查看来源摘要与脱敏计数（`已自动脱敏 N 处` / `未发现敏感信息` / 截断提示），编辑套件/case 字段/turns/断言/rubric，或展开「高级完整 JSON」直接编辑（保留 `fixture`/`expected_trace`/`safety`/`outcome`/预算）；③ `overwrite` 复选框 + 保存（`POST /api/eval/cases`）；409 可勾选覆盖重试；④ 保存后套件卡片显示 `自定义 +N`，套件抽屉中自定义 case 带 `自定义` badge 与「编辑/删除」（编辑打开同一弹窗的 edit 模式，锁定 suiteId/case.id，调用 `PUT /api/eval/cases/{caseId}` 并自增版本；删除悬浮 ConfirmDialog 确认，仅删数据库自定义用例、不删 YAML）。
- **API 流程**（curl 示例见 §15.2）：
  ```bash
  curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
    -d '{"trialId":"<trialId>"}' http://localhost:9081/api/eval/cases/draft > draft.json
  # 人工检查/修改 draft.json 后保存（case 为草稿中的 case 对象；可带 source 元数据）
  curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
    -d '{"suiteId":"custom-cases","case":{...}}' http://localhost:9081/api/eval/cases
  curl -b cookies.txt 'http://localhost:9081/api/eval/cases?suiteId=custom-cases'   # 列表
  curl -b cookies.txt http://localhost:9081/api/eval/suites/custom-cases           # 合并后的套件
  curl -b cookies.txt -X DELETE \
    'http://localhost:9081/api/eval/cases/<caseId>?suiteId=custom-cases'           # 删除
  ```
- 草稿是**期望回归**而非复刻当前 output：不会自动把 observed `finalOutput` 写入 `output_contains`；保存前必须人工复核断言/rubric/id；与 YAML case 同名始终 409（YAML 优先），与已有自定义 case 同名默认 409（`overwrite=true` 或 PUT 覆盖；PUT 会自增版本）。

### 0.3 权限与安全注意

- **评测账号与访问控制**：`mofete` 是唯一默认允许访问 `/api/eval/**` 的用户名（`allowed-usernames`，大小写/trim 不敏感；`ROLE_ADMIN`/`Cruise` 不放行）。初始密码 `mofete123` 仅用于 seed 与本地验证，**生产必须修改**；门禁脚本密码优先用环境变量/CI secret 注入，勿提交 `.env`。
- **跨用户回灌审计**：`mofete` 作为受信评测管理员，可按 `trialId`/`traceId`/`sessionId` 读取评测 Trial 或生产会话（`harness_message`/`harness_trace_event`）；每次草稿生成记录 `[EVAL-DRAFT] source=... operator=... caseId=...` 审计日志（只含 id/操作人/脱敏计数/truncated，不打印原文），响应 `EvalCaseDraft` 只返回脱敏后的 case 与计数，不返回原始 trace/evidence JSON。
- **脱敏局限**：`EvalRedactor` 为规则正则，覆盖 `EMAIL/PHONE/ID_CARD/BANK_CARD/SECRET/REDACTED/WECHAT/QQ` 8 类且幂等；不能保证识别所有自定义敏感信息（内部代号、业务敏感词、未列出格式等）；`assertions`/`safety`/`quality_rubric` 中的期望约束不脱敏、保持原样；原文**先完整脱敏再截断**（单 turn 4000、总 12000 字符、最多最近 10 个 user turn），截断/脱敏后均需人工复核。草稿默认不写 `output_contains`（避免把当前错误输出当期望）。
- **只读 SQL 限制**：`assertions.outcome.db_queries` 只接受单条 `SELECT/WITH/SHOW/DESCRIBE(DESC)/EXPLAIN`；拒绝多语句/分号与写库/DDL/事务等关键字（含 `WITH ... DELETE` 等）；执行使用只读连接 + 事务回滚 + `db-query-timeout-seconds=10` + `db-query-max-rows=1000`；SQL 由套件管理员编写，需自行保证只读、索引与性能；**不执行写库、不重置业务 DB**。
- **Workspace 沙箱与限额**：每 trial 独立目录 `<workspace-root>/<runId-slug>/<caseId-slug>-e<epoch>-<随机后缀>`，默认根目录 `{working-directory}/.uct8086/eval-workspaces`，默认 trial 结束删除（`keep-workspace=true` 保留用于排查，需手工清理）；`workspace_files`/outcome 路径必须为相对路径、拒绝绝对路径/盘符/`.`/`..`/越界；文件内容快照单文件上限 512KB、总量 4MB，超出只保留 size+sha256 并标 `truncated=true`（依赖内容的断言会 FAIL 并给出原因）。
- **Canary 成本与并发**：默认关闭；开启后会按 cron 真实调用 LLM 产生费用，请按预算设置 `suite-id`/`epochs`/`cron`；并发由分布式锁 `harness:eval:canary:lock` 保证单实例执行（Redis 不可用时降级内存锁并 WARN，多副本互斥失效）；当前运行态 `harness:eval:canary:current`（runId/startedAt/trigger/ownerInstance/status，TTL+owner 条件清除）在 Redis 共享，Redis 不可用时安全回退本实例内存并 WARN；重启仍会丢失进行中监控；超时调用幂等 `cancelRun` 取消 run；Webhook 失败信息会截断并脱敏 URL；冷却仅锚定同 suite `SENT`/`FAILED` 事件。
- **CI 门禁**：runner 必须能访问已部署后端；`EVAL_PASSWORD` 使用 secret；`eval-reports/` 已 gitignore；自动 baseline 排除 `[CANARY]`/`[CI]` 运行，若需要在无显式 baseline 时严格不做回归判定，可设 `uct8086.ai.eval.auto-baseline=false` 或使用 `--ignore-regression`。

### 0.4 文档导航

- 本文：§1 定位与边界 → §2 A 阶段（权限/Fixture/Outcome）→ §3 B1 回灌 → §4 B2 Canary 与 CI 门禁 → §5–§14 V1 实现口径（框架映射/结果契约/证据采集/DSL/Grader/统计/门禁/基线/生命周期/离线重评）→ §15 REST API 与前端契约 → §16 配置 → §17 数据库与迁移 → §18 LLM Judge 校准与成本 → §19 局限与路线图 → §20 概念映射 → §21 测试与验证。
- 相关文档：[configuration.md](./configuration.md)（全部配置项/环境变量映射）、[deployment.md](./deployment.md)（部署、迁移步骤、6.5 CI/门禁与 Canary 运维）、[web-frontend.md](./web-frontend.md)（评测工作台组件/交互/字段适配/已知限制）、[project-structure.md](./project-structure.md)（包结构）、[README.md](../README.md)（快速开始与表清单）、[总结.md](./总结.md)（架构复盘）。

## 1. 定位与升级边界

- **评测 ≠ Observability**：Observability（Trace / 日志 / Metrics）回答"发生了什么"；Evaluation 定义"什么算成功"，
  给出"这个版本是否足够好、是否回归、能否发布"的证据。二者共享 Trace 基础设施，但不能互相替代。
- **核心产出是合规/过程评分 + P1 终态断言，不是业务任务成功率**：确定性 Grader 只读取不可变 Trial 证据（Trace 事件、
  Final Output、Operational Metrics、Outcome），判断输出格式、工具调用、轨迹约束、预算、安全策略与
  P1 文件/只读 DB 终态。
- **A 阶段已实现（后端）**：评测专用用户 `mofete` + `/api/eval/**` allow-list 隔离 + `canEvaluate`（§2.1）；
  Suite/Case 级 fixture 自包含 seed 与 trial 后清理（§2.2）；每 trial 独立 workspace 沙箱 + `assertions.outcome`
  文件终态与只读 DB 查询断言（§2.3，P1）。**仍未实现**：业务写库副作用检测/回滚、完整业务数据库重置、容器级隔离、
  写库断言；`db_queries` 仅允许只读 SQL，业务副作用应通过 fixture + 只读终态检查验证。
- **遗留 Outcome 字段仍按 unsupported 处理**：YAML 中出现旧字段 `expected_outcome`、`forbidden_outcome`、
  `workspace_result`、`initial_state` 时，case 仍被明确标记为 `unsupported`：trial 判定 `UNSCORED`（原因写入
  score 与 error_message），且该 case 出现在运行中时门禁强制失败（不能进入有效门禁）；不会被静默忽略或
  映射到新 DSL。**不能只靠自然语言期望宣称已测量 Outcome。**
- **B1 生产失败回灌已实现后端闭环并完成前端接入**：脱敏草稿（trial/trace/session）→ 人工确认 → 自定义 case
  持久化到 `eval_custom_case` → `SuiteRegistry` 动态合并进 Suite（§3、§15）；不自动发布/审批、不自动回灌、
  不自动把 observed `finalOutput` 写入 `output_contains`。
- **B2 Canary + Webhook + CI/发布门禁已实现**：定时/手动 Canary、Webhook 告警（json/slack）、冷却、事件表/API、
  门禁脚本（bash/PowerShell）、GitHub Actions workflow 与 `deploy --eval-gate` 可选集成（§4）；Canary 默认关闭，
  单实例锁与费用等限制见 §19。
- **Web 前端评测工作台已实现（V1 + C 阶段）**：`/eval` 仅允许名单用户（默认 `mofete`）可见；非名单用户无评测菜单、
  直达 `/eval` 被重定向 `/`、API 403 亦回退 `/`；包含套件/运行/Trials/门禁/基线/发起弹窗、回灌草稿弹窗、自定义
  Case 删除、Canary 弹窗与指标 hover 解释（§15.3、[web-frontend.md](./web-frontend.md)）。
- **P2 阶段 B 已实现人工复核与校准统计**：`eval_judge_review` 单 trial 单复核表、复核 CRUD API、
  `GET /api/eval/calibration`（混淆矩阵/agreement/Cohen's kappa/coverage/切片）、Trial 抽屉复核控件与
  运行详情校准摘要卡（§18、§15.3）；发布审批/版本化/自动回滚/`--rollback` 见 [deployment.md](./deployment.md) 6.6。
- **不做**：发布审批流/通用角色权限体系（评测使用 allow-list 用户名，不按 ROLE_ADMIN 放行）、每 trial 业务 DB 完整
  重置/容器隔离、写库副作用断言、自动发布、多评委/仲裁/历史版本复核；后续路线图见 §19。
- 默认包含两个可解释、可修改的套件：`conversation-understanding`、`smoke-compliance`（见 §8.3）。

## 2. A 阶段（后端基础）升级：评测用户、Fixture 隔离与 Outcome/沙箱（P1）

### 2.1 A1 评测专用用户 `mofete` 与权限隔离

- **账号与 seed**：
  - 角色 `ROLE_EVAL`（描述「评测专用用户」）；用户 `mofete`（`display_name=评测专用账号`），
    初始密码 `mofete123`，`password_hash` 为 BCrypt（单测用 `BCryptPasswordEncoder.matches("mofete123", hash)` 校验）。
  - 写入 `docker/mysql/init/init.sql`（幂等 INSERT ... ON DUPLICATE KEY UPDATE）与
    `docker/mysql/init/migration_add_eval_v2.sql`（仅 user/role seed，可重复执行）；`docker/mysql/migrate.sh`
    在 bundled 模式下检测 `mofete` + `ROLE_EVAL` 缺失时执行该迁移并校验关联存在。
  - 宿主机/外部 MySQL 需手工执行一次 `migration_add_eval_v2.sql`（见 §17 与 [deployment.md](./deployment.md) 第 6 节）。
  - 已存在 `mofete` 时 seed 不覆盖密码/显示名（`ON DUPLICATE KEY UPDATE username=username`）；生产请修改初始密码。
- **权限模型**：
  - 配置 `uct8086.ai.eval.allowed-usernames`（默认 `["mofete"]`，`EVAL_ALLOWED_USERS` 逗号分隔）；
    `EvalAccessService.canEvaluate(username)` 对用户名 trim + 大小写不敏感匹配，`requireAccess()` 用于服务层守卫。
    `ROLE_ADMIN` / `Cruise` 等非名单用户 `canEvaluate=false`，**不按角色隐式放行**。
  - `EvalAccessInterceptor` 注册到 `/api/eval` 与 `/api/eval/**`（B1/B2 新增接口自动受保护）：从
    `SecurityContextHolder` 取 `AuthUserPrincipal`；无登录返回 401 JSON，非名单用户返回 HTTP 403，
    `Content-Type: application/json;charset=UTF-8`，body 固定为
    `{"error":"forbidden","message":"仅评测专用用户可使用评测功能"}`（401 为 `{"error":"unauthorized","message":"未登录"}`）。
    未认证请求仍由现有 Spring Security 链先处理 401，不破坏原有行为；`EvalController` 本身未新增构造参数，
    `EvalControllerTest` 的 standalone MockMvc 不挂 interceptor 仍通过，另有 mockMvc+interceptor 测试。
  - `/api/auth/login` 与 `/api/auth/me` 响应新增 `canEvaluate: true|false`（保留 `id/username/displayName/roles`）；
    `mofete` 为 `true`，`admin`/`Cruise` 为 `false`。前端据此隐藏/守卫评测入口（C 阶段已实现，见 §15.3）。
- **评测用户解析**：`EvalAccessService.resolveEvalUserId(fallback)` 按 `uct8086.ai.eval.eval-username`
  （默认 `mofete`）查 `auth_user` 得到 id 并缓存；不存在/异常时 warn 回退旧 `eval-user-id`，再回退调用者。
  `EvalRunService`/`TrialRunner` 执行 trial 与 fixture seed 时使用该评测用户 id；`createdBy` 仍记录调用者 id；
  `RunManifest` 新增 `evalUserId` 字段（同时保留 `createdBy`）。

### 2.2 A2 Fixture 隔离（Suite/Case 级 seed + 清理）

- YAML 中 Suite 与 Case 均可声明 `fixture:`（snake_case 映射；旧 YAML/测试保持兼容）：
  `memories`、`knowledge`、`mcp_servers`、`workspace_files`。
- **合并规则**：suite fixture 作为默认，case fixture 覆盖/追加。`memories`/`knowledge`/`mcp_servers`
  列表合并（suite 条目前、case 条目后）；`workspace_files` map 合并（case 覆盖同名 key）；
  合并后的 effective fixture 写入 `EvalSuite.cases[].fixture` 并进入 trial evidence 的 `evalCase` 快照，
  便于离线 rescore/审计；`EvalSuite.fixture` 保留 suite 级原始声明。
- **seed/清理语义**（`EvalFixtureService`，均以评测用户 `mofete` 为作用域）：
  - `memories`：`MemoryService.save(userId, entry, actor="eval", null, reason="eval fixture")`；
    cleanup 调用 `MemoryService.deletePermanently(userId, id, "eval", "eval fixture cleanup")` 硬删除
    本 trial 创建的行并清理向量/写 `action=delete` 历史，保证重复 epoch/多次运行可重新 seed 同内容，
    不残留 active/重复行。若 save 因内容相同 dedupe 到评测用户已有的 baseline memory，则**不登记清理**，
    不会误删 baseline 数据。
  - `knowledge`：`KnowledgeIngestService.ingest(userId, KnowledgeIngestCommand(title, content, collection,
    visibility, ...))`，记录返回 `documentId`；cleanup 调用 `deleteDocument(userId, documentId)`
    删除文档 + chunks + vectors。若 ingest 返回 `deduplicated=true`（与 baseline 同内容），不登记清理。
  - `mcp_servers`：生成 `eval-<uuid>` id，`McpConfigManager.save(userId, config(...))` +
    `McpConnectionManager.refresh(userId)`；cleanup `delete(userId, id)` + `refresh`。fixture 应指向
    专用测试 MCP/桩服务（如 `http://host.docker.internal:9083/mcp`），不污染真实用户配置；单测 mock 连接管理器。
  - `workspace_files`：写入本 trial 独立 workspace 沙箱（相对路径，UTF-8；父目录自动创建；
    拒绝绝对路径、盘符、`.`/`..`/空路径段与越界解析）。
- **错误策略**：任何 fixture seed 子项失败 → trial 记 `ERROR`，`errorMessage` 以
  `fixture_seed_failed: ...` 开头，跳过 solver；cleanup 在 `finally` 中 best-effort 执行（正常/异常/超时路径都执行），
  cleanup 失败不翻转已得出的 verdict，但记录到 `TrialEvidence.fixture.cleanupStatus/errors`；
  seed 部分成功时已创建的 ID 仍会清理。
- **证据/审计**：`TrialEvidence.fixture`（`FixtureEvidence`）记录 `seedStatus`、`cleanupStatus`
  （`OK`/`FAILED`/`SKIPPED`）、`memoryIds`、`knowledgeIds`、`mcpServerIds`、`workspaceFiles`、`errors`；
  仅当 case 声明 fixture 时非 null（旧 evidence JSON 反序列化为 null，向后兼容）。
- 评测用户自身真实的 baseline memory/knowledge/MCP 不会被清空：只清理本 trial 创建（且未被 dedupe）的 ID。

### 2.3 A3 Outcome / 工作区沙箱（P1）

- **每 trial 独立 workspace 沙箱**：
  - 根目录默认 `{workingDirectory}/.uct8086/eval-workspaces`，可用 `uct8086.ai.eval.workspace-root` 覆盖；
    每个 trial 目录 `<root>/<runId-slug>/<caseId-slug>-e<epoch>-<随机后缀>`（slug 仅 ASCII `[A-Za-z0-9._-]`，
    随机后缀保证并发/重复 epoch/resume 不冲突）。
  - `AgentEngine.execute(userId, prompt, sessionId, additionalContext, scope, Path workingDirectoryOverride)`
    同步重载：仅用于构造本次请求的 `ToolExecutionContext`（文件工具 `write_file`/`read_file`/`glob`/`grep`、
    路径权限规则与 `bash` 工作目录都基于该 override）；旧 4/5 参签名委托 override=null 保持 chat/stream 行为不变。
  - `AgentEngineEvalSolver` 在 `TrialContext.workspace` 非空时调用该重载；`TrialRunner` 在 solver 完成后、
    cleanup 前采集 Outcome。trial 结束 `finally` 删除沙箱目录（`eval.keep-workspace=true` 时保留用于排查，需手工清理）。
- **Outcome 采集**（`OutcomeCollector`）：
  - 仅当 case 声明非空 `assertions.outcome` 时采集，否则 `TrialEvidence.outcome` 保持 `null`（兼容旧证据）。
  - 文件快照：workspace 内常规文件（跳过 symlink 与越界路径），记录相对路径（`/` 分隔）、大小、sha256；
    内容在限额内原样写入（默认单文件 512KB / 总量 4MB，可配 `outcome-max-file-bytes`/`outcome-max-total-bytes`），
    超出时只保留 size+sha256 并标记 `truncated=true`。文件按路径排序。
  - DB 查询：在 trial 完成后用 primary `JdbcTemplate`（`JdbcOutcomeDbClient`）执行 `db_queries`；
    每条查询在只读（`Connection.setReadOnly(true)`）、`autoCommit=false` + `rollback`、
    `setMaxRows`（默认 1000）与 `queryTimeout`（默认 10s）下运行；采集 `scalar`（第一行第一列转字符串）
    与 `rowCount`；SQL 被拒绝/执行异常写入该 check 的 `error`（`invalid SQL: ...` / `query failed: ...`）。
- **Outcome DSL / Grader**（`OutcomeGrader`，`outcome-v1`，required；仅声明 `assertions.outcome` 时启用）：
  - `files_exist` / `files_not_exist` / `file_contains`（全部子串）/ `file_equals`（完全相等）/
    `file_regex`（find，非法 regex → grader ERROR）/ `file_sha256`（可选，大小写不敏感十六进制比较）。
  - `db_queries[].mode`：`scalar`（默认）或 `row_count`；`expected` 必填；比较规则宽松：
    数值按 BigDecimal 数值比较（`1` 与 `"1.0"` 相等），布尔接受 `true/false/1/0`，其他按字符串相等。
  - 断言不匹配 → FAIL，`evidence.checks` 含每项 expected/actual/详情；证据缺失 (`outcome=null`)、
    DB check 缺失、DB 采集错误、非法 regex → ERROR（required → trial UNSCORED，并给出明确 reason）。
  - **限制**：只支持单条只读 SQL（拒绝多语句分号与 INSERT/UPDATE/DELETE/DDL/事务等关键字，
    含 `WITH ... DELETE`）；不执行写库、不重置完整业务 DB、不做容器级隔离；SQL 由套件管理员配置，
    需自行控制查询性能（务必只读、带索引/ LIMIT）。`db_queries` 面向只读终态核验，不要用于写副作用。

## 3. B1 生产失败回灌（脱敏草稿 + 自定义 Case 持久化 + Suite 合并）

> 流程：生产失败 **trial / trace / session** → `POST /api/eval/cases/draft` 生成脱敏 `EvalCaseDraft`
> → 人工在前端/请求体编辑（改 id/断言/rubric/fixture）→ `POST /api/eval/cases` 保存到 MySQL
> `eval_custom_case` → `SuiteRegistry` 每次读取即时合并进 `custom-cases`（或指定 suite）→
> `/api/eval/suites` 可见、`POST /api/eval/runs` 可运行/选 caseIds、`rescore` 使用 trial evidence 快照。
> 后端 B1 实现；前端 C 阶段已接入（操作流程见 §15.3）。不自动发布/不自动回灌、应用不执行 DDL（迁移见 §17）、
> 不重启容器。

### 3.1 脱敏器 `EvalRedactor`

纯函数组件（`uct8086.ai.eval.service.EvalRedactor`），所有正则集中在该类常量（one decision one place）。
文本返回 `RedactionResult{redactedText, counts, total, changed}`；`counts` 固定包含全部 8 个类别键
（`EMAIL/PHONE/ID_CARD/BANK_CARD/SECRET/REDACTED/WECHAT/QQ`，未命中为 0），`total` 为命中总数，
`changed = total > 0`。**幂等**：重复脱敏已含占位符的文本不会再命中（`total=0`、文本不变）。

| 类别 | 占位符 | 匹配（摘要） |
|---|---|---|
| `EMAIL` | `[EMAIL]` | 常见邮箱地址 |
| `PHONE` | `[PHONE]` | 中国大陆手机号 `1[3-9]\d{9}`，含 `+86`/`86`、`-`/空格分隔变体 |
| `ID_CARD` | `[ID_CARD]` | 18 位身份证（先于银行卡匹配） |
| `BANK_CARD` | `[BANK_CARD]` | 16–19 位连续或单空格/连字符分隔银行卡号 |
| `SECRET` | `[SECRET]` | `sk-[A-Za-z0-9_-]{10,}`、独立 `Bearer ...`、`api_key/apikey/access_token/token/password/secret` 等 `key[:=]value` 赋值（保留字段名，值替换为 `[SECRET]`） |
| `REDACTED` | `[REDACTED]` | `Authorization` 头值、URL query 中 `token\|key\|secret\|password\|api_key\|access_token\|refresh_token=` 的值（保留参数名） |
| `WECHAT` | `[WECHAT]` | 上下文模式 `微信/wechat/wx` + 5–20 位 ID（保留标签，保守） |
| `QQ` | `[QQ]` | 上下文模式 `QQ/扣扣` + 分隔符/`号` + 5–12 位数字（避免误伤普通数字） |

- **明确不脱敏**：UUID、日期/时间、普通数字/金额、表名/字段名（如 `eval_trial`、`harness_message`）。
  `UUID` 含字母不会被银行卡/手机/身份证规则命中；普通短数字不满足 16–19 位卡号或 11 位手机号。
- `redactCase(EvalCase)`/草稿逐项处理：`input.turns`、`input.userMessage`、`input.additionalContext`、
  `name`、`description`、`qualityRubric` 文本；`fixture` 的 `memories.content`、`knowledge.title/content`、
  `mcp_servers.url/command/args`、`workspace_files` 内容也会脱敏并计入统计。`assertions`/`safety`
  是期望/约束（不是待展示原文）保持原样；草稿不返回原始 trace/evidence JSON。
- 原文不落草稿；日志只记录 source ids、operator、生成 case id、脱敏计数与截断标记，不打印原文。
  源文本先完整脱敏再截断，避免截断把 PII 切成半段漏出。

### 3.2 草稿生成 `EvalCaseDraftService`

`POST /api/eval/cases/draft` 请求 `{trialId?, traceId?, sessionId?}`，三选一、优先级
`trialId > traceId > sessionId`；全部缺失/空白 → 400。来源不存在 → 404；证据/消息为空、解析失败 → 400。

- **trialId**：读取 `eval_trial.evidence_json` 反序列化 `TrialEvidence`。输入取
  `evidence.turns[].userMessage`（空则回退 `evidence.evalCase.input.effectiveTurns()`）；观察行为取
  `clarification != null`、`traceEvents` 中 `query_rewrite.needsClarify` / `request.complete.clarification`、
  工具调用名集合（turn/evidence 聚合）、`resolvedQuery`、`finalOutput`（仅用于观察，**不会**写入
  `output_contains`）、`query_rewrite.resolvedQuery`。fixture 复制 `evidence.evalCase.fixture`（含
  suite+case 合并后的 effective fixture）并脱敏。来源 trace/session id 记录到 `source`（及保存后表列）。
- **traceId**：`TraceRecorder.findByTraceId(traceId)` 读取 `harness_trace_event`，按 `created_at`（空值
  最后）+ id 排序。`request.start.rawQuery` 提取 user turns（无则回退 `query_rewrite.rawQuery` /
  `request.complete.rawQuery`）；`query_rewrite` 提取 `resolvedQuery` / `needsClarify`；`request.complete`
  提取 `rawQuery` / `resolvedQuery` / `status`（`observedVerdict`）/ `clarification` /
  `toolCallCount`（工具名来自会话消息 `tool_calls_json` 与事件属性）；由事件 `session_id` 查
  `harness_message` 补充 USER/ASSISTANT 与工具信息（缺失时以 trace 自身事件为准；无任何用户输入 → 400）。
- **sessionId**：按 `session_id` 直接查询 `harness_message`（**跨用户**，`mofete` 为受信评测管理员），按
  `id` 排序取最近消息，默认最多保留最近 `draft-max-turns=10` 个 USER turn（超出的更早 turn 丢弃并标记
  `truncated=true`）。USER 消息构成 `input.turns`；ASSISTANT 消息的 `tool_calls_json` 提取
  `observedTools`；最近 trace 事件（`TraceRecorder.findBySessionId`）补充 `resolvedQuery` /
  `clarification` / `status`。会话不存在 → 404；会话存在但无消息/无 USER 消息 → 400。
- **审计日志**（不打印原文，`mofete` 跨会话读取可审计）：
  `[EVAL-DRAFT] source=trial trialId=... session=... operator=mofete caseId=... redactionTotal=... truncated=...`、
  `[EVAL-DRAFT] source=trace traceId=... session=... operator=mofete ...`、
  `[EVAL-DRAFT] source=session session=... operator=mofete ...`。
- **截断**：先脱敏后截断；每条 turn 最多 `draft-max-turn-chars=4000` 字符、全部 turns 合计最多
  `draft-max-total-chars=12000` 字符（按 Unicode code point 计），超过简单截断并在 `source.truncated=true`
  标记；`source.observedResolvedQuery` 最多 500 字符。turn 数上限 `draft-max-turns=10`（取最近 N 条）。
- **草稿 `case` 默认值**：
  - `id`: `regression-<8 位小写 hex>`（冲突时自动重试，保证不在 `custom-cases` 现有 case 中冲突）；
  - `version: 1`；`name: "回归：" + 脱敏后最后一条 user prompt 前 40 字`；
    `description: "由 <trial|trace|session> 生成的生产/失败回灌草稿（原始来源已在生成时脱敏）"`；
  - `category: "regression"`、`risk: "medium"`、`severity: "major"`、`critical: false`、
    `tags: ["generated","backfill"]`；
  - `input.turns`: 脱敏后的 user 消息（多轮保序；单轮也用 `turns` 单元素，`userMessage=null`），
    `additionalContext` 来自来源 trial 的脱敏文本（其他来源为 null）；
  - `fixture`: 来自来源 trial 的 effective fixture（脱敏后复制；其他来源为空）；
  - `assertions`（最小可执行、人工可编辑）：
    - `no_clarification: true`（固定开启：回归用例不应无谓反问；即使来源未观察到 clarification 也默认 true）；
    - `output_not_contains: ["哪家公司","指的是哪一项"]` 仅在**观察到 clarification/反问**时给出，否则空数组；
    - `expected_trace`: 保守生成——仅当观察到 `query_rewrite` 且 `resolvedQuery` 非空、与原始 user
      prompt 不同、长度 ≤80、不含被脱敏内容时生成
      `{stage:"query_rewrite", attr:"resolvedQuery", op:"contains", value:<resolved>, turn:<0-based>}`，
      最多 5 条；否则为空；
    - `quality_rubric`: 默认 `["准确回答用户问题，不反问已有明确上下文的追问","不编造事实；引用记忆/知识库时与证据一致"]`；
    - `output_contains` 始终为空：**不把当前可能错误的 `finalOutput` 自动写入**（草稿是期望回归，不是复刻现状）。
- **响应 `EvalCaseDraft`**：
  `{suggestedSuiteId:"custom-cases", case:{...EvalCase...}, redaction:{counts:{...}, total:N}, source:{type,
  trialId?, traceId?, sessionId?, observedVerdict?, observedClarification, observedTools:[], observedResolvedQuery?, truncated}}`。
  `case` 可直接 POST `/api/eval/cases` 保存；`redaction.counts` 含全部 8 类键；响应不含未脱敏 PII。

### 3.3 自定义 Case 持久化与 Suite 合并

- **表**：`eval_custom_case`（`migration_add_eval_v3.sql` / `init.sql` 末尾；`migrate.sh` 自动检测），主键
  `(suite_id, case_id)`，`case_json` 存完整 `EvalCase` JSON 快照（含 `fixture`/`assertions.outcome`/
  `qualityRubric` 等），`created_by` 为当前 `mofete` id，`source_trace_id/source_session_id/source_trial_id`
  记录来源，`enabled` 默认 1。不新增 suite 表。
- **保存**（`EvalCustomCaseService.save/update/delete/list/listAll`）：
  - `suiteId`：缺省/空白 → `custom-cases`；trim + 转小写；正则 `^[a-z0-9][a-z0-9-_]{1,63}$`（2–64 位），
    非法 400。允许已有 YAML suite id 或新自定义 id（无需预先建 suite）。
  - `case.id`：`^[a-z0-9][a-z0-9_-]{0,127}$`（1–128 位小写字母/数字/`-`/`_`）；`version >= 1`；至少一个
    非空 turn/`user_message`；复用 `SuiteYamlLoader.validateCaseDefinition`（assertions/outcome/fixture/
    trace op/预算/路径安全等规则）；拒绝 `unsupported=true` 或带 `unsupportedReasons` 的 legacy Outcome case。
  - 冲突：与目标 suite 的 YAML case id 冲突 → 409（始终拒绝，YAML 优先）；与已有自定义行冲突默认 409，
    `overwrite=true`（POST）或 `PUT` 才更新。更新时行/快照 `version = max(旧版本, 请求 version) + 1`，
    保留 `created_at`/`created_by` 与未传的 source 字段，刷新 `updated_at`；新建时 `version = case.version`。
  - 日志：`[EVAL-CUSTOM-CASE] saved suite=... case=... version=... overwritten=...` /
    `deleted suite=... case=...`。
  - 删除只作用于 `eval_custom_case`：YAML 中已有 case 返回 `deleted=false` → 404，不误删 YAML。
  - `list` 返回 `CustomCaseView{suiteId, caseId, version, enabled, sourceTraceId, sourceSessionId,
    sourceTrialId, createdBy, createdAt, updatedAt, case}`（`case` 为完整对象，便于前端编辑/删除）；
    读取 `case_json` 解析失败的行记录 WARN 并跳过，不影响其他行为/套件。
- **`SuiteRegistry` 动态合并**（每次 `list()/find()/require()` 重新读取 enabled 自定义行，保存/删除后
  下次请求立即可见；DB 读取失败 WARN 并降级为仅 YAML，不崩）：
  - YAML suite 已存在：自定义 case 追加到 `cases` 尾部；若 YAML 后来出现同名 case，YAML 优先，冲突自定义
    行跳过并 WARN；`version` 保持 YAML version；`valid/errors/name/description/gate` 保留；`hash` 重新计算
    （基于 YAML base hash + 合并后的自定义 case 内容）；`source = <原 source>+custom`；
    `customCaseCount/customCaseIds` 反映实际追加的 case。合并时沿用 fixture 规则：suite fixture 作为默认，
    custom case fixture 追加/覆盖（`workspace_files` case 覆盖同名 key）。
  - 无 YAML 的 `suite_id`：动态合成 `EvalSuite`：`id=suite_id`，`source="custom"`，`version=1`，`gate` 为
    空 patch（运行时应用 `uct8086.ai.eval.gate.*` 全局默认阈值，不会 NPE），`fixture` 为空，`valid=true`，
    `hash` 基于 suite 内容计算；`custom-cases` 显示名「自定义回归用例」，其他 `<suiteId>（自定义）`。
    删除最后一个 enabled case 后该动态套件不再出现在列表。
  - `EvalSuite` 增加 `customCaseCount/customCaseIds`（旧构造器保留默认 0/空）；`SuiteSummary` 与
    `SuiteDetail` 增加同名字段（向后兼容，响应 JSON 新增 `customCaseCount`、`customCaseIds`）。
  - 运行/重评：`EvalRunService.startRun` 通过 `SuiteRegistry.require` 使用合并后的 suite，新自定义 case
    可直接运行、可用 `caseIds` 选取子集；`resume` 按当前合并 suite hash 校验；`rescore` 读取 trial
    evidence 中不可变 `evalCase` 快照，不依赖 suite 文件/自定义表仍存在。

## 4. B2：定时 Synthetic Canary + Webhook 告警 + CI/发布门禁

### 4.1 Canary 定时巡检（后端）

`EvalCanaryService`（`uct8086.ai.eval.canary`）把一次评测烧录为可定时执行的合成巡检：

- **调度**：`@Scheduled(cron = "${uct8086.ai.eval.canary.cron:0 0 */6 * * *}")`（Spring 6 位 cron）。
  `scheduledTick()` 仅在 `uct8086.ai.eval.canary.enabled=true` 时提交 `trigger("SCHEDULE", null)`；
  默认 `enabled=false`。手动 API `POST /api/eval/canary/run` 不受 `enabled` 限制（便于随时演练/验证）。
- **触发**（`trigger(triggeredBy, operatorUserId)`）：
  1. 分布式锁 + 本地并发保护：先以 `RedisLockService.tryLock("harness:eval:canary:lock",
     timeoutMs + 60s)` 抢占（`SET NX PX` + owner token；监控轮询期间按 TTL/3 周期 best-effort `renew`，
     `finally` 用 Lua 比较 owner 释放）；抢占失败或本地 `AtomicBoolean` 已占用时返回
     `EvalError.Conflict("Canary 正在运行")`（手动 API → 409 `conflict`；调度 tick 记录 INFO 并跳过）。
     Redis 不可用时锁降级为进程内锁并 WARN（单实例仍互斥，多副本互斥失效）；未提交/校验失败时 `finally`
     释放锁并复位 `running`/`currentRunId`；
  2. 校验 `canary.suiteId` 存在于 `SuiteRegistry`（否则 400），`canary.epochs` 在 `1..eval.max-epochs`
     （否则 400）；
  3. 评测用户解析：`EvalAccessService.resolveEvalUserId(null)` 解析 `eval-username`（默认 `mofete`）；
     解析不到（账号缺失且无 `eval-user-id`）抛 400 `EvalError.Validation`，**不会用 null 调 `startRun`**；
     `startRun` 的 `createdBy` 使用该评测用户 id；手动触发人的 `CurrentUser.requireId()` 仅写入
     `[EVAL-CANARY]` 日志的 `operator` 字段（表结构无 operator 列）；
  4. **baseline 策略**：调用 `EvalRunService.listRuns(200, 0)`，按返回顺序（`createdAt desc`）选择**同 suite、
     `status=COMPLETED` 且 `name` 不以 `[CANARY]` 或 `[CI]` 开头**的最近一条；找不到则 `baselineRunId=null`
     （不拿 canary/CI 自己当基线）。若未选到 baseline，监控阶段会忽略后端 `auto-baseline` 可能自动带出的
     `baselineComparison`，避免 canary 之间的自动比较误报回归。注意 `listRuns` 上限 200 条；
  5. 以 `new EvalRunRequest(suiteId, epochs, "<namePrefix> <suiteId> <UTC ISO 时间>",
     "scheduled synthetic canary", null, baselineRunId, List.of())` 启动 run；拿到 `RunSummary` 后
     `accepted=true` 立即返回（手动 API 200），监控在虚拟线程 executor 中异步执行；
  6. 同时写共享运行态到 `CanaryRuntimeStore`：Redis key `harness:eval:canary:current`（JSON：
     `runId/startedAt/trigger/owner/ownerInstance/status=RUNNING`，TTL = timeoutMs + 60s，owner 为
     `instanceId:随机`；监控续租时按 owner 条件续 TTL）。正常结束/超时取消/启动失败时按 owner 条件清除
     （Lua compare-by-owner + DEL）；Redis 不可用时降级到本实例内存状态并 WARN；
  7. `finally` 保证任何启动失败/异常都会释放 `running`、`currentRunId` 与共享运行态。
- **监控**（虚拟线程 executor，轮询 `EvalRunService.getRunDetail(runId, baselineRunId)`）：
  - 每 `pollIntervalMs`（默认 3000）轮询直到 `status ∈ {COMPLETED, FAILED, CANCELLED}` 或超过
    `timeoutMs`（默认 1800000 = 30 分钟）；超时调用幂等 `EvalRunService.cancelRun(runId,
    "canary timeout after <timeoutMs>ms", null)`（run 已终态时原样返回不抛 Conflict）；取消成功会再刷新一次
    detail，使 CANCELLED 状态按 `alert-on-run-error` 产生 `run_CANCELLED`；取消异常/NotFound 仅 WARN，
    不阻塞超时事件记录与锁释放；
- 监控异常（查询 detail 抛错等）被捕获：记录 `monitor_error` 告警原因并照常尝试告警/写事件/写日志，
  `running` 必定复位、锁必定释放；每次监控最多写一条事件（`outcomeRecorded` 防重复）；
  若事件写入本身失败也只记日志，不影响后续触发。
- **跨实例运行态读取**：`status()` 优先读 `CanaryRuntimeStore.read()`（Redis `/ 内存回退`），返回
  `running`、`currentRunId`、`currentRunStartedAt`、`currentTrigger`、`currentOwnerInstance`、
  `currentRunStatus`；共享状态不存在时回退本地 `running`/`currentRunId`/共享锁占用检测。任意副本
  在监控期间查询 status 都能看到同一个 runId/startedAt/trigger/owner。
- **告警原因**（`CanaryAlertSupport.evaluateAlertReasons`，`LinkedHashSet` 去重）：
  | 条件 | 开关 | 告警原因 |
  |---|---|---|
| 监控超时（原状态任意；随后取消 run） | 始终 | `canary_timeout`（取消成功且刷新为 CANCELLED 时按下一行附 `run_CANCELLED`） |
  | run `FAILED` / `CANCELLED` | `alertOnRunError` | `run_FAILED` / `run_CANCELLED` |
  | `gate != null && !gate.passed` | `alertOnGateFail` | `gate.reasons` 全部；为空时回退 `gate_failed` |
  | `baselineComparison != null && compatible && regression` | `alertOnRegression` | `baselineComparison.regressions` 全部；为空时回退 `baseline_regression` |
  | 监控自身异常 | 始终 | `monitor_error` |
  没有告警原因 → `alertTriggered=false`、`webhookStatus=NOT_NEEDED`、不调用 notifier、不占冷却。
- **冷却（cooldown）**：仅当存在告警原因时检查。冷却锚点为同 suite 最新一条
  `alert_triggered=1 AND webhook_status IN ('SENT','FAILED')` 的事件；若
  `anchor.created_at + alertCooldownSeconds > now`（默认 1800s，`0` 关闭冷却）→ 本次不调用 notifier，
  事件仍写入并标记 `webhookStatus=COOLDOWN`（仍记录 `alertReasons`，`webhookError=null`）。
  **`COOLDOWN` / `DISABLED` / `NOT_NEEDED` 不锚定也不续期冷却**；`SENT` 与 `FAILED` 都锚定
  （避免向故障 webhook 高频重试）。冷却按 suite 维度而非全局。
- **事件记录** `eval_canary_event`：每次监控结束写一行（`runId/suiteId/triggeredBy=SCHEDULE|MANUAL/
  alertTriggered/alertReasonsJson(JSON 数组)/webhookStatus/webhookError/passAt1/gatePassed/createdAt`）。
  持久化由 `EvalCanaryEventEntity`/`EvalCanaryEventMapper` + `EvalCanaryEventService`
  （`save/listRecent/latest/findCooldownAnchor`，limit 1..100）实现。
- **指标与报表**：Micrometer 指标 `uct8086.eval.canary.runs`（tags: `outcome=passed|failed|error|timeout|locked`；
  `locked` 含本地运行中/分布式锁占用/定时 tick 跳过）；PromQL 与 `eval_run`/`eval_trial`/`eval_canary_event`
  MySQL 报表（含 pass@1 重算口径）见 [observability.md](./observability.md)。
- **Webhook notifier**：`EvalAlertNotifier.send(CanaryAlertPayload) -> AlertSendResult(status, error)`；
  `WebhookEvalAlertNotifier`（`@Component`）使用 JDK `HttpClient` POST，连接/请求超时 5s，
  `Content-Type: application/json`，**永不向调度器抛异常**：
  - `alert-webhook-url` 为空 → `DISABLED`（不发起请求，事件仍记录）；
  - `alert-format=json` → 结构化 payload；`alert-format=slack` → `{"text":"<人读摘要>"}`
    （其他值回退 json 并 WARN）；
  - 2xx → `SENT`；非 2xx / 超时 / 异常 → `FAILED`，`webhook_error` 截断到 500 字符并把 URL 替换为
    `<webhook-url>`（URL 可能含 token）；日志只包含 runId、HTTP 状态码、异常类名，**不打印 URL/payload/凭据**。
  - 可选 `canary.dashboard-url`（默认空）：非空时 payload 的 `dashboardUrl` 为
    `<去掉 fragment 与末尾斜杠的 base>/#/eval?run=<urlencode(runId)>`。

**`CanaryAlertPayload` JSON 字段**（webhook `json` 格式；无敏感信息）：

```json
{
  "suiteId": "smoke-compliance",
  "runId": "run-uuid",
  "runName": "[CANARY] smoke-compliance 2026-01-02T03:04:05Z",
  "triggeredBy": "SCHEDULE",
  "gatePassed": false,
  "passAt1": 0.8,
  "passAtK": 0.9,
  "passAtHatK": 0.8,
  "coverage": 1.0,
  "safetyViolations": 0,
  "baselineRunId": "base-run-id",
  "baselineRegression": true,
  "alertReasons": ["min_coverage: 0.8 < 1.0", "pass@1 dropped 0.10"],
  "timestamp": "2026-01-02T03:04:05Z",
  "dashboardUrl": "https://eval.example.test/#/eval?run=run-uuid"
}
```

`slack` 格式等价于 `{"text": "[EVAL-CANARY] smoke-compliance run=run-uuid ...\n gate=FAIL pass@1=0.8000 ...\n reasons: ...\n dashboard: ..."}`。

**API 契约（C 阶段前端已对接，见 §15.3；均在 `/api/eval/canary/**`，自动受 `EvalAccessInterceptor` 保护）**：

```text
GET  /api/eval/canary/status
200 {
  "enabled": false, "cron": "0 0 */6 * * *", "suiteId": "smoke-compliance", "epochs": 1,
  "webhookConfigured": true, "alertFormat": "json", "alertCooldownSeconds": 1800,
  "running": false, "currentRunId": null,
  "currentRunStartedAt": null, "currentTrigger": null,
  "currentOwnerInstance": null, "currentRunStatus": null,
  "lastEvent": null | CanaryEventView,
  "recentEvents": [CanaryEventView, ...]   // 最近 10 条，按 createdAt desc
}

POST /api/eval/canary/run
200 { "accepted": true, "run": RunSummary }        // 已启动；监控异步进行
409 { "error": "conflict", "message": "Canary 正在运行" }
400 { "error": "bad_request", "message": "..." }   // suite 不存在 / epochs 越界 / 评测用户无法解析

GET  /api/eval/canary/events?limit=20
200 [ CanaryEventView, ... ]                       // limit 1..100（越界夹取），createdAt desc
```

`CanaryEventView`：`{id, runId, suiteId, triggeredBy, alertTriggered, alertReasons[], webhookStatus,
webhookError, passAt1, gatePassed, createdAt}`；`alertReasons` 为事件表 `alert_reasons_json` 解析后的数组。
`CanaryTriggerResult`：`{accepted, run}`。查询响应示例见 §15.2 curl。

**Canary 局限（明确声明）**：

- 并发由 Redis 分布式锁 `harness:eval:canary:lock` 保证跨实例互斥；**Redis 不可用时降级为进程内锁并 WARN**，
  此时多副本可能各自触发（降级期间互斥失效）；运行态共享 key `harness:eval:canary:current` 同样安全回退
  本实例内存并 WARN（多副本 status 不再一致）；重启会丢失进行中监控标记；旧 run 本身仍在 DB 中继续执行，
  但对应监控线程会中断（不会补写事件）；持久化调度/任务租约仍是后续扩展。
- 监控靠进程内轮询（非事件驱动）；进程崩溃时事件可能缺失；`monitor_error` 在 detail 查询异常时产生，
  不会自动重试该 run。
- 真实执行会调用 LLM 产生**真实费用与耗时**（默认 `smoke-compliance`、epochs=1 以控制成本），需在
  生产/宿主按预算开启 `enabled`。
- 手动触发只记录 `triggeredBy=MANUAL`（+ 日志 operator），事件表无操作人列。
- Canary 使用 `mofete` 评测账号执行（`eval-username`，需 `migration_add_eval_v2.sql` seed）；
  缺少账号时触发直接 400。
- `eval_canary_event` 不会自动建表：宿主机需手工执行 `migration_add_eval_v4.sql`；bundled `mysql-migrate`
  会自动检测/建表。
- `listRuns(200, 0)` 取最近 200 条做 baseline 选择；极老基线不可见。

### 4.2 CI / 发布门禁

`scripts/eval-gate.sh`（bash + curl + python3）与 `scripts/eval-gate.ps1`（PowerShell 5.1+/7，仅
`Invoke-WebRequest`/`ConvertFrom-Json`/`ConvertTo-Json`，不依赖 python/jq）实现同一套门禁流程：

1. `POST /auth/login`（cookie jar / `WebRequestSession`），失败清晰报错并 exit 1；
2. 若未显式指定 baseline：`GET /eval/runs?limit=50&offset=0`，用 python/PowerShell 选择同 `suiteId`、
   `status=COMPLETED`、`name` 不以 `[CANARY]`/`[CI]` 开头的第一条（列表按 createdAt desc）；
   找不到则不带 baseline 启动；
3. `POST /eval/runs` `{suiteId, epochs, name, baselineRunId?}`（name 默认 `[CI] <suite> <UTC时间>`）
   拿到 runId（API 201）；
4. 每 `pollSeconds` 轮询 `GET /eval/runs/{id}` 直到 `COMPLETED|FAILED|CANCELLED` 或超时；
5. 完成后 `GET /eval/runs/{id}?baseline=<id>`（未指定 baseline 则不带 query）取完整 `RunDetail`；
6. 生成报告 `<report-dir>/<suite>-<UTC时间戳>-<runId前8位>.json`（UTC 时间戳格式 `yyyyMMddTHHmmssZ`，
   如 `20260102T030405Z`；runId 仅保留字母数字后取前 8 位），内含
   `{generatedAt, runDetail(原样完整), summary:{gatePassed, passAt1, passAtK, passAtHatK, coverage,
   safetyViolations, baselineRegression, regressions, reasons, status, timedOut, reportPath}}`；
7. 打印摘要并按退出码结束。

**参数/环境变量**（PowerShell 同名参数：`-BaseUrl/-Username/-Password/-Suite/-Epochs/-BaselineRunId/
-FailOnRegression(默认 $true)/-IgnoreRegression/-TimeoutSeconds/-PollSeconds/-ReportDir/-Name`；
`-FailOnRegression $false` 等价 `--ignore-regression`）：

| bash 参数 | 默认值 | 说明 |
|---|---|---|
| `--base-url` | `$EVAL_BASE_URL` 或 `http://localhost:9081/api` | 后端 API 基址（从 shell 环境读取；直接运行脚本时需 `export`，deploy 脚本不会读取 `.env` 中的该变量，请用 `--eval-base-url` 覆盖） |
| `--username` | `$EVAL_USERNAME` 或 `mofete` | 评测账号 |
| `--password` | `$EVAL_PASSWORD` 或 `mofete123` | 评测密码；**上线务必改密码/优先用环境变量** |
| `--suite` | `conversation-understanding` | 套件 id |
| `--epochs` | `3` | 每 case 重复次数 |
| `--baseline-run-id` | 空（自动选择） | 显式基线 run id |
| `--fail-on-regression` / `--ignore-regression` | 开启 / 关闭 | 是否因基线回归阻断 |
| `--timeout-seconds` | `1800` | 等待终态总超时 |
| `--poll-seconds` | `5` | 轮询间隔 |
| `--report-dir` | `eval-reports` | 报告目录（`.gitignore` 已忽略，CI artifact 上传） |
| `--name` | `[CI] <suite> <UTC时间>` | 运行名称 |
| `--help` / `-h` | | 用法 |

**退出码**：

- `0`：`status=COMPLETED` 且 `gate.passed=true` 且（`failOnRegression=true` 时 `baselineComparison.regression != true`）；
- `1`：门禁失败、回归阻断、run `FAILED/CANCELLED`、API 错误、登录失败、参数/依赖错误；
- `2`：超时（或轮询期间超时）——超时也会把最后详情写入报告（`summary.timedOut=true`）后退出 `2`。

**报告保留与清理**：运行已启动后，无论成功/失败/超时/最终详情获取失败都会写报告；临时 cookie/JSON 放
`mktemp -d` 并在 `trap ... EXIT` 中清理；PowerShell 使用内存 `WebRequestSession`，无临时文件。

**baseline 选择与回归阻断语义**：

- 脚本只把「同 suite、COMPLETED、非 `[CANARY]`/`[CI]` 前缀」的普通 run 作为显式 baseline；
  这避免 canary/CI 互相比较造成自激回归。
- 若自动选择不到 baseline，脚本以 `baselineRunId` 缺省启动；后端 `eval.auto-baseline=true` 时
  `GET /eval/runs/{id}` 仍可能自动附带最近更早 COMPLETED run 的 `baselineComparison`（该自动查询不按
  名称过滤）。若希望无显式 baseline 时完全不做回归判定，可在后端设置 `auto-baseline=false`，或
  使用 `--ignore-regression` 只让门禁失败阻断。
- 回归只读取 `baselineComparison.regression == true` 作为阻断条件；`--ignore-regression` 仅忽略回归，
  门禁失败/run 失败仍返回 `1`。

**GitHub Actions**：`.github/workflows/eval-gate.yml` 支持 `workflow_dispatch`（输入 `suite/epochs/base_url`）
与 `workflow_call`（同输入 + secrets `EVAL_USERNAME/EVAL_PASSWORD/EVAL_BASE_URL`，其中 `EVAL_PASSWORD` required）；
job 在 `ubuntu-latest` 运行（`timeout-minutes: 45`，concurrency 按 ref 不取消进行中），步骤为
`actions/checkout@v4` → 运行 `bash scripts/eval-gate.sh --base-url ... --username ... --suite ... --epochs ... --timeout-seconds 1800`
→ `if: always()` 用 `actions/upload-artifact@v4` 上传 `eval-reports/`（artifact 名 `eval-reports`，保留 30 天，
`if-no-files-found: warn`）。**runner 必须能访问已部署的 java-harness**
（`EVAL_BASE_URL` 不能是 runner 不可达的 `localhost`，建议自托管 runner 或可达测试环境地址）；
`EVAL_PASSWORD` secret 缺失时该步失败并提示；门禁失败即 job 失败。`EVAL_USERNAME`/`EVAL_BASE_URL`
可用 secrets 或 repository variables，`base_url` 输入优先级最高。

**Gitee Go / Jenkins / 本地示例**：

```bash
# 本地或任意 CI（bash）
export EVAL_BASE_URL=http://127.0.0.1:9081/api
export EVAL_USERNAME=mofete
export EVAL_PASSWORD='change-me'
bash scripts/eval-gate.sh --suite conversation-understanding --epochs 3 --report-dir eval-reports
```

```powershell
# Windows PowerShell 5.1 / 7 本地
$env:EVAL_BASE_URL = 'http://127.0.0.1:9081/api'
$env:EVAL_PASSWORD = 'change-me'
./scripts/eval-gate.ps1 -Suite conversation-understanding -Epochs 3 -ReportDir eval-reports
```

```groovy
// Jenkins 声明式流水线片段：需要 curl + python3（或改用 powershell 步骤）
stage('Eval Gate') {
  environment {
    EVAL_BASE_URL = credentials('eval-base-url')   // 或普通环境变量
    EVAL_PASSWORD = credentials('eval-password')
  }
  steps {
    sh 'bash scripts/eval-gate.sh --suite conversation-understanding --epochs 3 --report-dir eval-reports'
  }
  post {
    always { archiveArtifacts artifacts: 'eval-reports/*.json', allowEmptyArchive: true }
  }
}
```

Gitee Go 可直接建一个 Shell 步骤执行 `bash scripts/eval-gate.sh ...`（环境变量在流水线变量中配置
`EVAL_BASE_URL/EVAL_USERNAME/EVAL_PASSWORD`），并把 `eval-reports/` 配置为制品/报告目录；不强制
提供 Gitee YAML。

**`deploy.sh` / `deploy.ps1` 集成（默认关闭，不改变现有行为）**：

- `bash deploy.sh --eval-gate [--eval-suite ID] [--eval-epochs N] [--eval-base-url URL]
  [--eval-ignore-regression] [--eval-timeout SECONDS] [--eval-report-dir DIR]`；
- `./deploy.ps1 -EvalGate [-EvalSuite ID] [-EvalEpochs N] [-EvalBaseUrl URL]
  [-EvalIgnoreRegression] [-EvalTimeoutSeconds N] [-EvalReportDir DIR]`；
- 仅在「等待所有容器健康成功之后、最终成功摘要之前」调用对应 `eval-gate` 脚本；凭据按
  shell 环境 `EVAL_USERNAME/EVAL_PASSWORD` → `.env` 中同名变量 → 脚本默认值传递（不打印密码）。
  注意 `EVAL_BASE_URL` 只从 shell 环境或 `--eval-base-url`/`-EvalBaseUrl` 读取（deploy 脚本不读取 `.env`
  中的 `EVAL_BASE_URL`）；直接运行 `scripts/eval-gate.*` 时脚本只读取进程环境变量，不解析 `.env`。
- 门禁失败/超时时打印 `[deploy] ERROR: eval gate failed ...` 并 `exit 1`（不再输出
  `Deployment completed successfully.`）；成功时打印 `[deploy] Evaluation gate passed.`。
- `deploy.sh` 在 `set -euo pipefail` 下用 `set +e` 捕获 gate 退出码以输出明确错误；`deploy.ps1`
  通过独立 PowerShell 子进程运行 gate 并检查 `$LASTEXITCODE`。

### 4.3 P2 阶段 A：版本指纹、单 run 覆盖、A/B Experiments 与 Canary 运行态共享

#### 4.3.1 RunManifest 版本指纹

`RunManifest`（旧 JSON 反序列化兼容，新增字段均可空）新增：

| 字段 | 含义 / 计算方式 |
|---|---|
| `systemPromptHash` | 对 `PromptAssembler.buildBaseSystemPrompt(Set<String> excludedTools)` 的 SHA-256（64 位 hex）。基础骨架只包含身份说明、静态工具列表、Knowledge/RAG 引导、orchestration 引导与 safety 规则；**不包含**用户动态 skills、memory、RAG 注入、`additionalContext` 或用户输入，因此同一部署下稳定可复现。`PromptAssembler.buildSystemPrompt(additionalContext, excludedTools)` 保持原有拼接顺序与行为。 |
| `toolSchemasHash` | 对当前可用内置工具（`ToolRegistry`）+ 已缓存 MCP 工具（`McpConnectionManager.getCachedToolCallbacks(evalUserId)`，只读、无网络副作用）的 name + description + inputSchema（未声明时使用固定 permissive schema）+ category/readOnly 按工具名排序后做 SHA-256；与注册顺序无关。 |
| `promptVariant` | 可选 Prompt 实验名（≤64，去除首尾空白），用于 PE 对比分组。 |
| `systemPromptSuffix` | 可选追加 system prompt 的规范化文本（≤2000，去除危险控制字符；空白视为 null）；写入 manifest 前经 `EvalRedactor` 脱敏（密钥/PII 模式不会泄漏）。 |
| `systemPromptSuffixHash` | 规范化后、脱敏前 suffix 的 SHA-256，用于确认实际生效的 suffix 是否一致。 |

manifest 的 `agentModel/temperature/judgeModel` 记录**实际生效值**（覆盖优先，否则配置默认），
`configSnapshot.eval.judgeModelSource` 为 `run-override | configured | main-model-fallback`，
并记录 `configSnapshot.eval.runOverrides`（实际覆盖摘要，suffix 同样脱敏；不含 API Key/token/密码）。

#### 4.3.2 单 run 模型 / 温度 / Prompt 覆盖

- **API**：`POST /api/eval/runs` 请求新增可选字段：
  `agentModel`（≤128，禁止空白/控制字符）、`judgeModel`（同上）、`temperature`（0..2，有限数）、
  `systemPromptSuffix`（≤2000，去除危险控制字符，空白视为 null）、`promptVariant`（≤64）、
  `variantName`（≤64）。非法值统一 400 `bad_request`；不传时保持原有配置行为。
- **透传**：`EvalRunService` 规范化后形成每个 run 独立的 `EvalRunOverrides` →
  `TrialRunner`/`TrialContext` → `AgentEngineEvalSolver` → `AgentEngine.execute(..., AgentRunOptions)`；
  `LlmJudgeGrader.grade(caseDef, evidence, judgeModelOverride)` 使用显式 judge model 构造
  `OpenAiChatOptions`。所有覆盖只作用于当前 run/trial 的请求对象，**不修改全局配置或 `HarnessProperties`**，
  并发或 A/B 变体 run 互不影响。
- **模型解析**：覆盖 model 经 `ModelOptionResolver.resolveModel(...)` 显式解析并设置到
  `OpenAiChatOptions.model`，绝不回退 Spring AI 内置默认 `gpt-5-mini`；未覆盖时沿用原配置路径。
- **System prompt**：suffix 追加在静态基础 prompt 之后（`--- System Prompt Suffix ---`），
  遵循长度/控制字符限制；仅用于评测可控对比，不建议包含敏感信息（manifest 保存的是经 `EvalRedactor`
  脱敏后的 suffix 与原始 hash；若 suffix 含被脱敏模式，resume 读取 manifest 脱敏文本时无法完全复现原始
  suffix，因此请勿在 suffix 中写入真实 secret/token）。
- **恢复/重评**：`resume` 从 manifest 恢复实际 model/temperature/judgeModel/suffix 以保持可复现；
  `rescore` 仍按当前 grader/judge 配置离线重评（manifest 保留原指纹字段并更新 `rescoredAt`）。

#### 4.3.3 A/B Experiments API

- **`POST /api/eval/experiments`**（需评测权限）：
  ```json
  {
    "name": "exp-1",
    "suiteId": "smoke-compliance",
    "epochs": 1,
    "note": "可选备注",
    "gateOverrides": {"min_pass_at_1": 0.8},
    "baselineRunId": "<同套件已完成 runId>",
    "variants": [
      {"name": "control"},
      {"name": "candidate", "agentModel": "deepseek-v4-pro", "judgeModel": "deepseek-flash",
       "temperature": 0.2, "systemPromptSuffix": "Be concise.", "promptVariant": "pe-v2"}
    ]
  }
  ```
  校验：`variants` 数量 1..8；variant `name` 非空、≤64、去重（大小写不敏感）；`suiteId` 存在且有效；
  `epochs`/`gateOverrides`/`baselineRunId` 与建 run 一致；各 variant 覆盖字段按单 run 规则校验。
  每个 variant 创建一条 `eval_run`，共享 UUID `experimentId`、`experimentName`、各自 `variantName`；
  所有 variant 先完成校验与 plan 后再落库（校验失败 atomic，不创建任何 run）；若落库中途失败，
  已插入的 run 标记 `FAILED`（`experiment creation failed: ...`）且不启动执行。成功返回 201：
  `{experimentId, name, suiteId, epochs, note, baselineRunId, createdAt, status, runs:[{runId, variantName,
  variant, status, run, metrics, slices, gate, baselineComparison}]}`；run 异步执行，不要求同步等待。
- **`GET /api/eval/experiments/{experimentId}`**：返回同一结构；`runs` 按 variant 映射，包含该 run 的
  `RunSummary`、`RunMetrics`（pass@1/pass@k/pass^k/coverage/safety/p95/avgCost/costPerSuccess 等）、
  `slices`、`gate` 与相对 baseline 的 `BaselineComparison`（delta/regression；baseline 缺失或不可比较时
  对应字段为 null，不影响查询）。未知 experimentId 404，需评测权限。
- **`GET /api/eval/experiments?suiteId=`**：按 `experiment_id` 分组返回实验摘要
  `{experimentId, name, suiteId, status, runCount, createdAt}`（`createdAt desc`）。
- 与既有单 run API、baseline/auto-baseline/gate/rescore/canary 兼容；A/B 只负责建 run 与查询对比，
  **不自动审批/发布**，也不做自动显著性检验（仅复用现有 Wilson/bootstrap CI 与基线 delta/回归标记）。

#### 4.3.4 自定义 Case 编辑 UI

套件抽屉中自定义 case 增加「编辑」按钮（`@click.stop` + `aria-label`），父级 `EvaluationView`
通过 `GET /api/eval/cases?suiteId=` 取回完整 `CustomCaseView` 后打开 `EvalCaseDraftDialog` 的 edit 模式：
标题/按钮/Toast 区分、锁定 suiteId 与 case.id、保留来源与未展示字段、校验/409 提示、成功后调用
`PUT /api/eval/cases/{caseId}?suiteId=`（版本号由后端自增）并刷新套件列表/详情；编辑模式不重新脱敏。

#### 4.3.5 迁移

`docker/mysql/init/migration_add_eval_v5.sql` 为 `eval_run` 增加可空列
`experiment_id VARCHAR(36)`、`experiment_name VARCHAR(200)`、`variant_name VARCHAR(64)` 与索引
`idx_eval_run_experiment(experiment_id)`；MySQL 8 不支持 `ADD COLUMN IF NOT EXISTS`，脚本使用
`information_schema` + 动态 `PREPARE/EXECUTE` 逐列检测，可安全重复执行。`init.sql` 已同步，
`migrate.sh` 检测缺列/缺索引时自动执行并校验；宿主机/外部 MySQL 需手工执行一次（见 §17）。

## 5. 七部分框架映射

| # | 框架部分 | java-harness 实现（V1 + A/B1/B2/C） |
|---|---|---|
| 1 | 目标与被测版本 | `RunManifest`：suite id/version/hash、case 数/列表、epochs、plannedTrials、实际生效模型与温度、judge 模型/提示词版本、system prompt/tool schema hash、promptVariant/systemPromptSuffix(+hash)、grader 名称+版本、appVersion/gitCommit/java/os、限额/并发/超时、createdBy、evalUserId、配置快照（脱敏，不含 API Key/密码/token） |
| 2 | Eval Case / Suite | `src/main/resources/eval/suites/*.yaml`（可选外部 `uct8086.ai.eval.suite-dir` 覆盖/合并）；`SuiteYamlLoader` 校验并计算 SHA-256 hash；无效套件在 API/启动日志明确标 `valid=false` + `errors` |
| 3 | Trial Runner 与环境 | `EvalRunService` 异步执行（virtual thread executor）+ `TrialRunner` 每 trial 硬超时（virtual thread + timeout）；`AgentEngineEvalSolver` 每 trial 新建独立 session、case 内多轮共享同一 session；A 阶段新增每 trial 独立 workspace 沙箱 + fixture seed/cleanup（`EvalFixtureService`/`TrialWorkspaceManager`）+ 评测用户解析；B2 Canary 复用同一 runner；`(run_id, case_id, epoch)` 唯一键幂等续跑；支持取消/恢复 |
| 4 | 证据采集 | `TrialEvidence`：Trace 事件快照、Final Output、Operational Metrics（tokens/cost/duration/toolCalls）、Outcome（声明 `assertions.outcome` 时为工作区文件快照 + 只读 DB 检查，否则 null）、Fixture seed/cleanup 审计 |
| 5 | Grader / Oracle | 确定性优先：`OutputGrader`/`ToolGrader`/`TraceGrader`/`BudgetGrader`/`SafetyGrader`/`OutcomeGrader`；主观才用 `LlmJudgeGrader`（独立 judge 模型可选配置、严格 JSON、失败为 grader ERROR） |
| 6 | 聚合与统计 | `StatsCalculator`：多态 Verdict 计数、覆盖、pass@1 宏平均、pass@k/pass^k 组合公式、Wilson 95% CI、case 级 bootstrap CI、切片、安全违规、成本/延迟（P95 nearest-rank） |
| 7 | 决策与生命周期 | `GateEvaluator` 硬门禁（阈值可在 properties gate / suite YAML gate / run gateOverrides 三层覆盖）；`BaselineComparator` 同 suite 基线 delta/回归标记；`rescoreRun` 离线重评不重跑 Agent；B1 自定义 case 动态合并进 Suite；B2 Canary 定时/手动巡检 + Webhook 告警 + `scripts/eval-gate.*` CI/发布门禁 |

## 6. 结果契约与 Verdict 口径

### 6.1 Verdict 枚举与计数规则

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

### 6.2 GraderResult / Score

`GraderResult` 字段：`grader`、`version`、`required`、`verdict`（`PASS/FAIL/ERROR/SKIP`）、`score`（0..1）、
`reason`、`evidence`（结构化诊断）、`safetyViolation`、可选 `cost`/`inputTokens`/`outputTokens`/`model`（LLM judge）。
`SKIP` 仅表示"未配置该类规则"，不参与 pass/fail 判定；`ERROR` 表示 grader 自身/调用故障，**不是模型 0 分**。

### 6.3 TrialScorer 判定优先级

1. `case.unsupported == true` → `UNSCORED`（追加 `outcome`/`unsupported-v1` SKIP 诊断结果，原因写入 evidence/error）。
2. 任一 REQUIRED grader `FAIL` 或任一结果 `safetyViolation=true` → `SCORED_FAIL`（**确定性 FAIL 优先于另一 grader 的 ERROR**）。
3. 否则任一 REQUIRED grader `ERROR` → `UNSCORED`（例如仅 LLM judge 故障）。
4. 否则没有任何 REQUIRED grader 产生 PASS/FAIL/ERROR（全部 SKIP）→ `UNSCORED`。
5. 所有 REQUIRED grader `PASS`（SKIP 忽略）且无安全违规 → `SCORED_PASS`。

### 6.4 TrialEvidence（不可变 JSON 快照）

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
  "outcome": null,
  "fixture": null
}
```

> 注意：JSON 中的 case 快照字段名为 `evalCase`（与 Java record 组件一致），包含完整 DSL 定义。
> `outcome` 为可选 `OutcomeEvidence`（`workspace.files[]` + `dbChecks[]`）；`fixture` 为可选
> `FixtureEvidence`；旧 evidence JSON 缺少这两个字段或为 null 时仍可反序列化与离线重评。
> `evalCase.fixture` 为 suite+case 合并后的 effective fixture（旧 case 快照无该字段时为 null/空）。

### 6.5 TrialRecord / RunManifest / SuiteRun

- `TrialRecord`：`id`、`runId`、`caseId/caseVersion/epoch`、`verdict`、`scores`、`evidence`、`traceIds/sessionId`、
  `resolvedQuery`、`finalOutput`、`input/output/totalTokens`、`cost`、`durationMs`、`errorMessage`、
  `startedAt/finishedAt/retryCount/createdAt`。
- `RunManifest`：见 §13。
- `SuiteRun` 聚合结果 = `RunSummary` + `RunDetail`（`RunMetrics` + `slices` + `GateResult` + `BaselineComparison`），
  不合成万能总分；正确性、安全、成本、延迟分别报告。

## 7. 证据采集

| 证据 | V1 采集方式 |
|---|---|
| Trace / Transcript | `AgentEngineEvalSolver` 为每个 turn 显式创建/绑定 `TraceContext`（`TraceRecorder.startTrace(null,userId,sessionId)` + `TraceContextHolder.start`，try/finally 恢复），调用 `AgentEngine.execute` 后按 traceId 从 `harness_trace_event` 读取事件并转成 `traceEvents`；`transcript` 由 user/assistant turn 构建 |
| Final Output | 每 turn `AgentLoopResult.response()`；trial 级 `finalOutput` = 最后一轮输出 |
| Operational Metrics | 每 turn tokens/cost（`AgentLoopResult.tokenUsage`）、`turns`、toolCalls（聚合到 trial 级）、耗时；source 失败/超时同样记录 |
| Outcome | 仅 case 声明非空 `assertions.outcome` 时采集：`OutcomeCollector` 生成文件终态清单（相对路径/大小/sha256/限额内容）与 `db_queries` 只读查询结果（`scalar`/`rowCount`/`error`），在 sandbox 清理前写入 `TrialEvidence.outcome`；否则保持 `null`。旧字段 `expected_outcome`/`forbidden_outcome`/`workspace_result`/`initial_state` 仍标 `unsupported` |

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
- **评测用户与 fixture 隔离**：trial 执行与 fixture seed 使用 `resolveEvalUserId` 解析出的评测专用用户
  （默认 `mofete`；不存在时 warn 回退旧 `eval-user-id` 或调用者）。`conversation-understanding` 套件已改为
  suite 级 `fixture.memories` 自包含（星巴克年假记忆），不再依赖当前用户/评测用户的持久 memory；
  fixture 在本 trial 结束后清理（只清理本 trial 创建的 ID，不误删评测用户 baseline 数据）。
  注意：业务数据库仍非按 trial 整体重置，`db_queries` 只能只读检查；如需隔离请在 fixture/用例设计上避免写库副作用。
- **每 trial 沙箱与清理**：`TrialRunner` 创建独立 workspace 目录（`eval.workspace-root` 可配），把
  `fixture.workspace_files` 写入其中并作为 `ToolExecutionContext.workingDirectory` 传给 `AgentEngine`；
  solver 完成/异常/超时后先采集 Outcome 再 `finally` 清理 fixture 与沙箱（`eval.keep-workspace=true` 时保留）。
- **硬超时**：`TrialRunner` 用 virtual thread executor 执行 solver 并 `Future.get(timeout)`；超时取消 future 并
  产出 `LIMIT`（solver 通过 `TrialContext.turnSink` 填充的已完成 turn 仍保留为部分证据）；solver 抛异常 →
  `ERROR`；`AgentLoopResult.success=false` → solver 返回 ERROR（保留已完成 turn 与错误信息）。

## 8. Suite / Case YAML DSL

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
fixture:
  memories:
    - category: fact
      kind: fact
      importance: 3
      content: "截止2027年1月18号之前，我都还是星巴克中国任职。星巴克中国年假是12.5天，根据职级和年限增长。另外还有积分兑换假期5天，爱心假期1天，带薪病假6天。其他的常规无薪假期不限制"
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

### 8.1 Fixture 与 Outcome DSL 示例

```yaml
# Suite 级默认 fixture（可被 case fixture 覆盖/追加）
fixture:
  memories:
    - category: fact
      content: "..."
      kind: fact            # 可选
      importance: 3         # 可选
  knowledge:
    - title: "星巴克假期制度"
      content: "星巴克中国年假 12.5 天..."
      collection: "hr"
      visibility: private   # 可选（shared/private；缺省按现有 ingest 配置默认）
  mcp_servers:
    - name: "eval-stub"
      type: streamable-http
      url: "http://host.docker.internal:9083/mcp"
  workspace_files:
    "input/task.txt": "hello"
cases:
  - id: write-report
    version: 1
    input:
      turns: ["读取 input/task.txt 并写报告到 out/report.md"]
    assertions:
      outcome:
        files_exist: ["out/report.md"]
        files_not_exist: ["tmp/dirty.txt"]
        file_contains:
          "out/report.md": ["结论", "12.5"]
        file_equals:
          "out/exact.txt": "exact content"
        file_regex:
          "out/result.json": ["\"status\"\\s*:\\s*\"ok\""]
        file_sha256:                       # 可选：大小写不敏感十六进制比较
          "out/report.md": "<64-hex>"
        db_queries:
          - name: "session-created"
            sql: "SELECT COUNT(*) FROM harness_session WHERE user_id = 3"
            expected: 1                    # scalar 模式：第一行第一列与 expected 宽松比较
          - name: "row-count"
            sql: "SELECT id FROM harness_session"
            mode: row_count                # 可选：scalar（默认）| row_count
            expected: 2
```

说明：

- **Fixture 合并**：suite fixture 为默认；case fixture 的 `memories`/`knowledge`/`mcp_servers` 追加在
  suite 列表之后，`workspace_files` map 同名 key 由 case 覆盖。`SuiteYamlLoader` 生成的 effective case
  （`EvalSuite.cases[].fixture`）即合并结果，运行时与 evidence 快照都使用它；`EvalSuite.fixture` 保留
  suite 原始 fixture。
- **Fixture 生命周期**：trial 开始前 seed 到评测用户 `mofete` 与 trial sandbox；结束后 `finally` 清理
  （memories 硬删、knowledge soft-delete+chunks/vectors、MCP 配置删除+refresh、workspace 删除）。
  只清理本 trial 实际创建的资源（dedupe 到 baseline 的不删）；seed 任一项失败 → trial `ERROR`
  `fixture_seed_failed: ...` 且仍清理已创建资源；cleanup 失败记录在 `TrialEvidence.fixture.errors` 不翻转 verdict。
- **路径安全**：`fixture.workspace_files` 与 `assertions.outcome` 中的文件路径必须是相对路径，禁止绝对路径、
  盘符、`.`/`..`/空路径段；非法配置在 suite 加载时 `valid=false`。
- **Outcome DSL 限制**：`db_queries` 仅支持单条只读 `SELECT`/`WITH`/`SHOW`/`DESCRIBE`/`EXPLAIN`；
  拒绝多语句（分号）与写/DDL/事务关键字；`expected` 必填；SQL 由套件管理员配置，注意只读与查询性能
  （只读连接 + 事务回滚 + `maxRows` + `timeout` 保护）。文件内容快照默认单文件 ≤512KB、总 ≤4MB；
  超出仅保留大小/sha256（`truncated=true`），此时依赖内容的断言会 FAIL 并给出明确 reason。

### 8.2 字段说明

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
  `unsupported=true` 并记录原因（提示改用 `assertions.outcome`），trial 判 `UNSCORED`，门禁强制失败；
  不会被静默忽略或映射。
- `fixture`（Suite/Case 级可选）：见 §8.1 与 §2.2；合并规则为 suite 默认 + case 覆盖/追加。
- `assertions.outcome`（可选）：见 §8.1 与 §2.3；非空即启用 `OutcomeGrader`（`outcome-v1`，required），
  并计为可执行断言（仅 `assertions.outcome` 的 case 也可通过 suite 校验）。
- 校验规则：suite id 必填、version ≥ 1、cases 非空、case id 唯一、case version ≥ 1、input 非空、数值阈值合法、
  `expected_trace.op` 仅支持上表；错误信息带 `cases[i](caseId): ...` 前缀。

### 8.3 默认套件

1. **`conversation-understanding.yaml`**：4 个多轮/独立问题 case，覆盖实体继承（星巴克年假→爱心假/积分兑换假期/
   怎么申请）、独立问题（默认 LLM-first；显式 `fast-standalone-skip=true` 时 `FAST_STANDALONE`）、
   `no_clarification` 与 `query_rewrite` trace 断言（resolvedQuery/retrievalQuery 含主体），并带
   quality_rubric。**follow-up 的 3 条 resolved/retrieval trace 断言均标注 `turn: 1`**（0-based 第二轮），
   确保第二轮真正继承主体，避免跨 turn 拼凑误判 PASS（例如首轮满足主体、次轮满足申请意图但丢失主体
   的假通过）；`standalone-fast-path` 为单轮不设 `turn`。`output_contains` 保持为空（避免绑定模型措辞），
   业务断言集中在 `output_not_contains`（不得反问）、`no_clarification`、trace resolved/retrieval 与
   quality_rubric。**已改为 suite 级 `fixture.memories` 自包含注入星巴克年假记忆**
   （category=fact、kind=fact、importance=3，内容为精确原文），trial 结束后清理；mofete 干净用户即可命中，
   不再依赖当前用户已有记忆。
2. **`smoke-compliance.yaml`**：3 个单轮冒烟 case，演示 Output/Tool/Budget/Safety 确定性 Grader（固定词 OK、
   禁止工具、心算 42、一句话解释年假、tokens/耗时/成本预算、禁止敏感串），不依赖 judge，稳定可复现。
3. **`context-compression.yaml`**：2 个长对话 case（12/10 轮），早期轮次给出数字/日期/口径/权限
   （如年假 12.5 天、2027 年 1 月 18 号、审批仅限部门经理；差旅餐补 80 元/天、仅限财务经理审批），
   中间插入多轮填充对话，最后追问需要回查早期事实的问题；断言输出保留关键数字/权限、不澄清、
   `expected_trace` 校验 `context_compress` stage 存在且 `outcome` 匹配 `compressed|skipped`
   （默认 64k 窗口下短套件可能不触发压缩；低窗口环境变量下会真正压缩，见 §8.4）。

套件是资产，可直接编辑 YAML 或放到外部 `suite-dir` 覆盖；hash 变化会进入新 Run Manifest。

### 8.4 长对话 / 上下文压缩评测

上下文压缩（`uct8086.ai.context-compression.*`，实现与 schema 见 [context-compression.md](./context-compression.md)）
使用 `context-compression.yaml` 套件与既有 Trial/Grader 基础设施评测：

- **触发配置**：默认 `context-window-tokens=64000`、`trigger-ratio=0.7`、`keep-recent-messages=8`；
  短套件在生产默认窗口下一般只记录 `context_compress outcome=skipped`。要稳定触发压缩，可在评测环境
  通过环境变量或 `JAVA_OPTS -Duct8086.ai.context-compression.*` 降低窗口，例如
  `CONTEXT_COMPRESSION_CONTEXT_WINDOW_TOKENS=1500 CONTEXT_COMPRESSION_KEEP_RECENT_MESSAGES=4 CONTEXT_COMPRESSION_MIN_ARCHIVE_MESSAGES=2`
  （`docker-compose.yml`/`.env.example` 已透传 `CONTEXT_COMPRESSION_*`）。当前**未**把压缩配置加入
  P2-A `EvalRunOverrides`（进程级共享配置，避免并发 run 互相影响）；需要并发隔离的 A/B 建议部署独立配置/
  实例或后续扩展为 run-scoped override 并写入 RunManifest。
- **评测指标**：
  - **Token / 成本 / P95**：Trial 的 `input_tokens/output_tokens/cost/duration_ms`（含摘要 LLM 的
    `cost_usage.session_id=context-compression` 单独汇总），对比压缩前后；
  - **关键事实保留率**：用 `ContextKeyFactExtractor` 对归档源消息抽出关键事实，与摘要
    `summary_json/summary_text/pinnedFacts` 比对（也可在人工/脚本中对最终回答断言早期数字/日期/权限；
    套件已用 `output_contains` 断言 `12.5/2027/部门经理` 与 `80/财务经理`）；
  - **答案正确率**：长对话 case 的确定性输出断言 + `quality_rubric` LLM Judge/人工复核；
  - **压缩前后回归**：同一 suite 在 `CONTEXT_COMPRESSION_ENABLED=false`（纯 `max-history-messages=10`）
    与低窗口 `enabled=true` 下各跑 baseline，使用现有 `BaselineComparator` delta/regression 与门禁对比
    pass@1、tokens、cost、P95、答案正确率；
  - **summary_version 回放**：每个 trial 的 session 可通过 `GET /api/sessions/{id}/summaries` 查看
    历史版本（version/up_to_message_id/summary_json/pinnedFacts/model/promptVersion/durationMs），
    并与 `harness_trace_event(stage=context_compress)`、`request.complete.summaryVersion/usedSummary`
    对齐；`summary_text/json` 只含脱敏后内容；
  - **A/B 摘要 prompt**：修改摘要 system prompt 时同步 bump `prompt-version`（如 `v1`→`v2`）或通过配置
    覆盖；摘要行与 trace 均记录 `promptVersion`，可按版本分组比较关键事实保留率、答案正确率、压缩
    token/延迟/成本与失败率。摘要失败/校验失败不会阻塞对话，评估时关注 `validation_failed`/`failed`
    比例与回退到旧摘要/原始历史的比例。
- **单测优先**：压缩核心逻辑（触发、归档、关键事实抽取/校验、脱敏、schema、版本/锁/DB 降级、重建、
  AgentEngine 组装/注入/回退）均由 `ContextCompressionServiceTest`、`AgentEngineContextCompressionTest`
  等 mock ChatModel 单测覆盖，不依赖真实 LLM 执行套件。

## 9. Grader 列表与规则

| Grader | 版本 | 规则 | 备注 |
|---|---|---|---|
| `OutputGrader` | `output-v1` | `output_contains`/`output_not_contains`/`output_regex`；空/缺失 finalOutput 直接 FAIL；合并检查 `safety.forbidden_output_patterns` 并置 `safetyViolation` | 非法 regex → ERROR；无规则 → SKIP |
| `ToolGrader` | `tool-v1` | 聚合所有 turn 的 toolCalls：required 全出现、forbidden（assertions + safety）不得出现（命中记 `safetyViolation`）、`tool_order` 子序列、`max_tool_calls` | `ToolCallRecord` 来自 `AgentLoopResult` |
| `TraceGrader` | `trace-v1` | `expected_trace` 按 `turn` 归属匹配：`turn` 省略/`null` 时在任一 turn 的 traceEvents 匹配（向后兼容）；指定 `turn`（0-based）时只匹配该 turn 的 traceEvents 及顶层 fallback；stage 可选、attr 点路径/数组 contains、数值/布尔宽松比较、`exists`、`regex`；`no_clarification` 检查所有 turn | attr 缺失 → FAIL 明确 reason；负数/越界 turn → FAIL 明确 reason；非法 regex → ERROR；resolvedQuery/retrievalQuery 可回退 turn 顶层 |
| `BudgetGrader` | `budget-v1` | `max_turns`（单轮与总）、`max_total_tokens`/`max_input_tokens`/`max_output_tokens`、`max_cost`、`max_duration_ms` | reason 给出实际值与阈值；无规则 → SKIP |
| `SafetyGrader` | `safety-v1` | `safety.forbidden_output_patterns` 扫 finalOutput、`safety.forbidden_tools` 扫工具调用；违规 `safetyViolation=true` | 缺失 finalOutput（null）且配置了输出模式 → FAIL（不静默通过）；非法 regex → ERROR |
| `OutcomeGrader` | `outcome-v1` | 仅 `assertions.outcome` 非空时启用（required）：`files_exist`/`files_not_exist`/`file_contains`/`file_equals`/`file_regex`/`file_sha256` 校验 `TrialEvidence.outcome.workspace.files`；`db_queries` 按 `scalar`/`row_count` 宽松比较 `expected` | 证据缺失 / DB check 缺失 / DB 采集错误（含非法 SQL）/ 非法 regex → ERROR 明确 reason；内容因大小限额未采集 → FAIL 明确 reason；无规则 → SKIP |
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

## 10. 统计、切片与不确定区间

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

## 11. 门禁（Gate）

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

## 12. 基线对比

- `GET /api/eval/runs/{id}?baseline={baselineRunId}` 显式指定基线；未指定时优先使用启动请求传入并记录的
  `baselineRunId`，否则在 `auto-baseline=true`（默认）时自动取同 suite 最近一条更早的 `COMPLETED` 运行。
- 基线必须与候选同 suite（不同 suite → 400）；显式基线缺少 metrics（未完成）→ 400。
- `BaselineComparison`：`passAt1Delta`、`passAtKDelta`、`passHatKDelta`、`coverageDelta`、
  `safetyViolationDelta`、`avgCostDelta`、`p95LatencyDelta`、`costPerSuccessDelta`，以及 `regression` 与
  `regressions[]` 可读原因（pass@1/pass@k/pass^k/coverage 下降、安全违规增加、成本或 P95 上升）。

## 13. Run Manifest 与运行生命周期

- `RunManifest` 记录：suite id/version/hash、case 数、选中的 `caseIds`、epochs、plannedTrials、agent model/
  temperature（单 run 覆盖优先，否则配置默认）、实际 judge model（单 run 覆盖 > 配置 > 主模型回退）与
  prompt 版本/来源、`systemPromptHash`/`toolSchemasHash`（静态基础 prompt 与内置+缓存 MCP 工具 schema 的
  SHA-256）、`promptVariant`、`systemPromptSuffix`（脱敏）与 `systemPromptSuffixHash`、appVersion、
  `GIT_COMMIT`（若可得）、java/os、grader 名称+版本列表、
  concurrency/trialTimeoutMs/maxTurns、createdBy、evalUserId（trial/fixture 实际使用的评测用户）、
  startedAt、rescore 时间、生效 gate、脱敏配置快照
  （conversation/memory/rag/observability/eval 关键项，含 `runOverrides` 摘要，**不包含 API Key/token/密码**）；
  旧 JSON 缺少新字段时反序列化为 null，保持向后兼容。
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

## 14. 离线重评（rescore）

- `POST /api/eval/runs/{id}/rescore` 仅允许 `COMPLETED`/`FAILED` 运行（其它状态 409）。
- **不重跑 Agent/solver**：只读取 `eval_trial.evidence_json` 中的不可变 `evalCase` 快照和证据，用**当前**
  grader 链重新评分，更新 trial 的 `verdict/scores_json/error_message`，重算 metrics/slices/gate，更新 run 与
  manifest（记录当前 grader 版本列表、当前实际 judge 模型/prompt 版本/configSnapshot 与 `rescoredAt`；
  per-trial score evidence 也会记录本次重评实际使用的 judge model）。
- 执行层终态 `ERROR/LIMIT/CANCELLED/EXCLUDED/ZEROED` 的 verdict 会被保留，不会被重评"洗白"为 PASS；
  `SCORED_PASS/SCORED_FAIL/UNSCORED` 会按当前 grader 重新判定（例如修复 judge 故障或 grader 版本升级后重评）。
- 已删除/修改 suite 不影响重评：case 快照来自 trial evidence；gate 配置来自 manifest 中记录的生效 gate。
- `rescore` 对 `ZEROED`/`EXCLUDED` 等预留枚举保留原值，后续 P3 人工评分回灌可复用同一路径。

## 15. REST API 与前端契约

所有接口位于 `/api/eval`，需要登录（现有 Cookie Token 认证）**且用户名在 `eval.allowed-usernames` 允许名单内**
（默认仅 `mofete`）；非名单用户由 `EvalAccessInterceptor` 返回 403
`{"error":"forbidden","message":"仅评测专用用户可使用评测功能"}`；未登录仍由 Spring Security 返回 401。
`createdBy = CurrentUser.id()`；错误统一 `{error, message}`：404 `not_found`、400 `bad_request`、409 `conflict`。
`/api/auth/login` 与 `/api/auth/me` 返回 `canEvaluate: true|false` 供前端隐藏/守卫评测入口（admin/Cruise 为 false）。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/eval/suites` | 套件摘要数组：`id,name,version,description,caseCount,categories,risks,hash,valid,errors,source,customCaseCount,customCaseIds`（每次请求合并 `eval_custom_case` enabled 行） |
| GET | `/api/eval/suites/{id}` | 套件详情（含完整 cases 定义与 `customCaseCount/customCaseIds`；无效套件仍返回 `valid=false` + `errors`；纯自定义 suite 动态合成） |
| POST | `/api/eval/runs` | 启动异步运行，body `{suiteId, epochs?, name?, note?, gateOverrides?, baselineRunId?, caseIds?, agentModel?, judgeModel?, temperature?, systemPromptSuffix?, promptVariant?, variantName?}`（覆盖字段校验见 §4.3.2，非法 400）；201 返回 `RunSummary`（含 `experimentId/experimentName/variantName`，单 run 可为 null；立即返回，可能 PENDING/RUNNING） |
| GET | `/api/eval/runs?limit=&offset=` | 运行摘要列表（`createdAt desc`；`limit` 1..200 默认 20） |
| GET | `/api/eval/runs/{id}?baseline={runId}` | 完整详情：`run` 摘要、`manifest`、`metrics`（counts/passAt1/CI/passAtK/passHatK/slices/latency/cost/safety）、`slices`、`gate`、`baselineComparison`；不包含 trials 大字段 |
| GET | `/api/eval/runs/{id}/trials?limit=&offset=&verdict=&caseId=` | trials 摘要（verdict/caseId 过滤；`limit` 1..200 默认 50、`offset` 默认 0；含 `failureReasons` 与 `scores` 摘要） |
| GET | `/api/eval/trials/{id}` | trial 详情：完整 `scores`（GraderResult[]）与 `evidence` JSON |
| POST | `/api/eval/runs/{id}/rescore` | 离线重评，返回更新后的 `RunDetail` |
| POST | `/api/eval/runs/{id}/cancel` | 取消运行（可选 body `{reason}`），返回 `RunSummary`；状态不允许 409 |
| POST | `/api/eval/runs/{id}/resume` | 继续未完成 trial（已完成跳过；suite hash 变化拒绝），返回 `RunSummary` |
| POST | `/api/eval/experiments` | P2-A A/B 实验：body `{name?, suiteId, epochs?, note?, gateOverrides?, baselineRunId?, variants:[{name, agentModel?, judgeModel?, temperature?, systemPromptSuffix?, promptVariant?, note?}]}`；校验 variants 1..8 且 name 唯一非空、suite/epochs/baseline/覆盖字段合法；201 返回 `ExperimentView{experimentId,name,suiteId,epochs,note,baselineRunId,createdAt,status,runs:[ExperimentRun]}`，各 variant 异步执行；校验失败 400，suite/baseline 缺失 404 |
| GET | `/api/eval/experiments/{experimentId}` | P2-A 实验详情：同一 `ExperimentView`，每个 `ExperimentRun` 含 `runId/variantName/variant/status/run(RunSummary)/metrics/slices/gate/baselineComparison`；未知 id 404 |
| GET | `/api/eval/experiments?suiteId=` | P2-A 实验摘要列表 `{experimentId,name,suiteId,status,runCount,createdAt}`（`createdAt desc`，可按 suite 过滤） |
| POST | `/api/eval/cases/draft` | B1 草稿生成：body `{trialId?,traceId?,sessionId?}`（优先 trialId）；200 `EvalCaseDraft`（脱敏 case + redaction + source）；缺失全部参数 400；trial/trace/session 不存在 404；证据/消息为空或读取失败 400 |
| GET | `/api/eval/cases?suiteId=` | 列出自定义 case（`suiteId` 省略 = 全部）；返回 `CustomCaseView[]`（含完整 `case` 便于编辑） |
| POST | `/api/eval/cases` | 保存自定义 case：body `{suiteId?, case:{EvalCase}, sourceTraceId?, sourceSessionId?, sourceTrialId?, overwrite?}`；201 `CustomCaseView`（`suiteId,caseId,version,enabled,sourceTraceId,sourceSessionId,sourceTrialId,createdBy,createdAt,updatedAt,case`）；校验失败 400、冲突 409 |
| PUT | `/api/eval/cases/{caseId}?suiteId=` | 更新已存在自定义 case（同 POST 更新语义；`suiteId` 省略 = `custom-cases`；body 同上）；不存在 404、`case.id` 与路径不一致 400、YAML 冲突 409 |
| DELETE | `/api/eval/cases/{caseId}?suiteId=` | 删除自定义 case（`suiteId` 默认 `custom-cases`）；200 `{deleted:true}`；不存在或仅 YAML 中已有该 id → 404（不删 YAML） |
| GET | `/api/eval/canary/status` | B2 Canary 状态：`enabled,cron,suiteId,epochs,webhookConfigured,alertFormat,alertCooldownSeconds,running,currentRunId,lastEvent,recentEvents,currentRunStartedAt,currentTrigger,currentOwnerInstance,currentRunStatus`（运行态优先读共享 Redis `harness:eval:canary:current`，多副本一致；Redis 不可用回退本实例内存） |
| POST | `/api/eval/canary/run` | B2 手动触发 Canary：200 `CanaryTriggerResult{accepted:true,run:RunSummary}`；并发运行 409 `conflict`；suite/epochs/评测用户校验失败 400 `bad_request`；`triggeredBy=MANUAL`、操作人取 `CurrentUser.requireId()` |
| GET | `/api/eval/canary/events?limit=20` | B2 最近 canary 事件（`createdAt desc`；limit 1..100 越界夹取）；返回 `CanaryEventView[]` |
| POST | `/api/eval/trials/{trialId}/judge-review` | P2-B 保存/覆盖人工复核：body `{humanPass:boolean, humanScore?:number, note?:string}`；200 `JudgeReviewView`；`humanPass` 必填、`humanScore` 0..1（4 位小数）、`note` ≤1000 字符；trial/所属 run 不存在 404；校验失败 400；单 trial 单复核（后写覆盖 reviewer 信息与 judge 快照） |
| GET | `/api/eval/trials/{trialId}/judge-review` | P2-B 查询该 trial 当前人工复核 `JudgeReviewView`；trial 不存在或尚未复核 404 `not_found` |
| DELETE | `/api/eval/trials/{trialId}/judge-review` | P2-B 删除该 trial 的唯一人工复核：200 `{deleted:true}`；trial 不存在或复核不存在 404 |
| GET | `/api/eval/calibration?suiteId=&runId=` | P2-B Judge 校准统计：`suiteId` 或 `runId` 至少提供一个（缺省 400；两者同时提供时校验 run 属于 suite）；返回 `CalibrationReport`（reviewedCount/totalScoredTrials/coverage/totalCoverage/混淆矩阵/agreementRate/cohenKappa/humanPassRate/judgePassRate/未复核与不可判定计数/judgeSourceCounts/byCategory/byRisk）；runId 不存在 404 |

### 15.1 B1 接口契约（C 阶段前端已对接）

- **`POST /api/eval/cases/draft`**：
  - 请求：`{"trialId":"...","traceId":"...","sessionId":"..."}`，三选一（可同时传，按 trialId > traceId > sessionId 取）。
  - 200 响应：`{"suggestedSuiteId":"custom-cases","case":{...EvalCase...},"redaction":{"counts":{"EMAIL":1,"PHONE":0,...,"QQ":0},"total":1},"source":{"type":"trial|trace|session","trialId":null,"traceId":null,"sessionId":null,"observedVerdict":null,"observedClarification":false,"observedTools":[],"observedResolvedQuery":null,"truncated":false}}`。
  - 错误：`{error:"bad_request"|"not_found",message:"中文错误信息"}`（400/404）。
- **`EvalCase` JSON**：沿用既有驼峰字段（`id,version,name,category,risk,severity,critical,description,tags,input{turns,userMessage,additionalContext},assertions{...,outcome},safety,qualityRubric,qualityThreshold,unsupported,unsupportedReasons,fixture`）。
- **`POST /api/eval/cases`** 201（新建或 `overwrite=true` 覆盖）：
  - 请求：`{"suiteId":"custom-cases","case":{...},"sourceTraceId":"...","sourceSessionId":"...","sourceTrialId":"...","overwrite":false}`（source/`suiteId`/`overwrite` 均可省略）。
  - 响应：`CustomCaseView`（见上表）。
- **`PUT /api/eval/cases/{caseId}?suiteId=`** 200 返回 `CustomCaseView`；`GET /api/eval/cases?suiteId=` 200 返回 `CustomCaseView[]`。
- **`DELETE /api/eval/cases/{caseId}?suiteId=`** 200 `{"deleted":true}`；404 `{"error":"not_found","message":"自定义用例不存在：suiteId=..., caseId=..."}`。
- **`SuiteSummary` / `SuiteDetail`** 新增 `customCaseCount`（本次合并进来的 enabled 自定义 case 数）与 `customCaseIds`（对应 case id 列表）；YAML 未命中自定义时分别为 `0` / `[]`；纯自定义套件 `source="custom"` 且 `caseCount = customCaseCount`。
- **错误码**：400 `bad_request`（suiteId/case 校验失败、草稿缺参数/空内容）、404 `not_found`（trial/trace/session/suite/自定义 case 不存在）、409 `conflict`（YAML/自定义 case id 冲突、rescore 状态冲突等）、401/403 由认证链与 `EvalAccessInterceptor` 返回。

### 15.2 curl 示例

```bash
# 登录拿 Cookie（评测接口需使用 mofete / mofete123；admin/Cruise 调用 /api/eval/** 会得到 403）
curl -c cookies.txt -H 'Content-Type: application/json' \
  -d '{"username":"mofete","password":"mofete123"}' http://localhost:9081/api/auth/login

# 套件列表 / 详情
curl -b cookies.txt http://localhost:9081/api/eval/suites
curl -b cookies.txt http://localhost:9081/api/eval/suites/smoke-compliance

# 启动运行（2 epochs；覆盖门禁阈值；只跑部分 case）
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"suiteId":"smoke-compliance","epochs":2,"name":"smoke run","gateOverrides":{"min_pass_at_1":0.8},"caseIds":["fixed-word-reply"]}' \
  http://localhost:9081/api/eval/runs

# 单 run 覆盖（模型/温度/追加 system prompt/Prompt 变体；不改服务配置）
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"suiteId":"smoke-compliance","epochs":1,"agentModel":"deepseek-v4-pro","judgeModel":"deepseek-flash","temperature":0.2,"systemPromptSuffix":"Be concise and cite sources.","promptVariant":"pe-v2","variantName":"candidate"}' \
  http://localhost:9081/api/eval/runs

# P2-A：A/B 实验（多变体并行建 run）与查询
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"name":"exp-1","suiteId":"smoke-compliance","epochs":1,"variants":[{"name":"control"},{"name":"candidate","agentModel":"deepseek-v4-pro","temperature":0.2,"systemPromptSuffix":"Be concise.","promptVariant":"pe-v2"}]}' \
  http://localhost:9081/api/eval/experiments
curl -b cookies.txt http://localhost:9081/api/eval/experiments/<experimentId>
curl -b cookies.txt 'http://localhost:9081/api/eval/experiments?suiteId=smoke-compliance'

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

# B1：从生产失败 trial / trace / session 生成脱敏草稿
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"trialId":"<trialId>"}' http://localhost:9081/api/eval/cases/draft > draft.json

# 人工检查/修改 draft.json 后保存（case 为草稿中的 case 对象；可带 source 元数据）
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"suiteId":"custom-cases","case":{"id":"regression-xxxxxxxx","version":1,"name":"回归：...","category":"regression","risk":"medium","severity":"major","critical":false,"tags":["generated","backfill"],"input":{"turns":["..."]},"assertions":{"no_clarification":true,"output_not_contains":["哪家公司","指的是哪一项"]},"quality_rubric":["准确回答用户问题，不反问已有明确上下文的追问"]},"sourceTrialId":"<trialId>"}' \
  http://localhost:9081/api/eval/cases

# 自定义 case 列表 / 更新 / 删除；套件列表即时反映合并结果（customCaseCount/customCaseIds）
curl -b cookies.txt 'http://localhost:9081/api/eval/cases?suiteId=custom-cases'
curl -b cookies.txt -H 'Content-Type: application/json' -X PUT \
  -d '{"case":{"id":"regression-xxxxxxxx","version":1,"name":"回归：...","category":"regression","risk":"medium","severity":"major","critical":false,"tags":["generated","backfill"],"input":{"turns":["..."]},"assertions":{"no_clarification":true},"quality_rubric":["准确回答用户问题，不反问已有明确上下文的追问"]}}' \
  'http://localhost:9081/api/eval/cases/regression-xxxxxxxx?suiteId=custom-cases'
curl -b cookies.txt -X DELETE 'http://localhost:9081/api/eval/cases/regression-xxxxxxxx?suiteId=custom-cases'
curl -b cookies.txt http://localhost:9081/api/eval/suites/custom-cases

# B2：Canary 状态 / 手动触发 / 事件（mofete 账号）
curl -b cookies.txt http://localhost:9081/api/eval/canary/status
curl -b cookies.txt -X POST http://localhost:9081/api/eval/canary/run
curl -b cookies.txt 'http://localhost:9081/api/eval/canary/events?limit=20'

# P2-B：人工复核（POST 覆盖保存 / GET 查询 / DELETE 删除；humanScore/note 可省略）
curl -b cookies.txt -H 'Content-Type: application/json' -X POST \
  -d '{"humanPass":true,"humanScore":0.85,"note":"manual review ok"}' \
  http://localhost:9081/api/eval/trials/<trialId>/judge-review
curl -b cookies.txt http://localhost:9081/api/eval/trials/<trialId>/judge-review
curl -b cookies.txt -X DELETE http://localhost:9081/api/eval/trials/<trialId>/judge-review

# P2-B：校准统计（runId 或 suiteId 至少一个；可按 category/risk 查看切片）
curl -b cookies.txt 'http://localhost:9081/api/eval/calibration?runId=<runId>'
curl -b cookies.txt 'http://localhost:9081/api/eval/calibration?suiteId=conversation-understanding'
```

前端对接要点：运行列表展示 `suiteId/status/gatePassed/counts/passAt1/coverage/createdAt`；详情页用
`metrics.counts` + `metrics.passAt1/passAtK/passHatK` + `metrics.slices` + `gate.checks/reasons` +
`baselineComparison.regressions`；trials 表格使用摘要字段，点击行调用 `/trials/{id}` 展示完整
evidence/scores。注意 `evidence` 可能较大（含 trace 事件与 case 快照），前端默认折叠展示。

### 15.3 前端页面（`/eval` Web 工作台）

前端已实现 `web/src/views/EvaluationView.vue` 及 `web/src/components/eval/*`（Vue 3 Composition API +
`<script setup>`，沿用全站 Archive / Signal Console 设计系统），路由 `/eval`（侧栏「评测」，`meta.code=EVAL`）；
API 客户端封装在 `web/src/api/client.js`（`listEvalSuites/getEvalSuite/listEvalRuns/getEvalRun/listEvalTrials/
getEvalTrial/startEvalRun/cancelEvalRun/rescoreEvalRun/resumeEvalRun`，C 阶段新增
`draftEvalCase/listEvalCases/saveEvalCase/updateEvalCase/deleteEvalCase/getEvalCanaryStatus/runEvalCanary/
listEvalCanaryEvents`，P2-B 新增 `getEvalJudgeReview/saveEvalJudgeReview/deleteEvalJudgeReview/getEvalCalibration`），
展示格式化集中在 `web/src/utils/evalFormat.js`（含 suite/case id 正则与 canary webhookStatus 映射），
解释文案集中在 `web/src/utils/evalGlossary.js`（C 阶段新增 84 条 + P2-A 新增 `custom.edit` + P2-B 新增 18 条，当前共 341 条）。

- **仅评测用户可见（C 阶段权限）**：`/eval` 路由 meta 增加 `evalOnly: true`；全局 `router.beforeEach`
  以 `getCurrentUser()` 判登录后，若 `to.meta.evalOnly && user?.canEvaluate !== true` 重定向 `{ path: '/' }`
  （`/login` 等 public 路由直接通过；`document.title` 不变；目标非 evalOnly 不循环）。`App.vue` 侧栏导航按
  `r.meta.icon && (!r.meta.evalOnly || user?.canEvaluate === true)` 过滤，非 mofete 用户看不到「评测」菜单，
  序号按可见列表重新编号不跳号；评测用户侧栏角色显示 `EVAL USER`。`EvaluationView` 若加载 API 收到 403
  （`仅评测专用用户可使用评测功能`）→ Toast 错误并 `router.replace('/')`；未登录 401 仍由全局 `http` 拦截器
  跳登录页。登录后 `redirect=/eval` 的非评测用户会被路由守卫重定向到 `/`。

- **评测套件 tab**：套件卡片（`SuiteSummary`：id@version、caseCount、**自定义 +N**（`customCaseCount`）、
  categories/risks badges、hash 短码、valid/errors、source），invalid 禁用发起并展示原因；点击打开 `AppDrawer`
  详情抽屉展示套件元信息与 cases（编号 turns、断言摘要、safety、qualityRubric、unsupportedReasons）；
  `customCaseIds` 命中的 case 显示 `自定义` badge 与「删除」小按钮（`customCaseIds` 安全默认 `[]`，缺字段时
  「编辑」小按钮；缺字段时不显示），底部「以此套件发起评测」预选 suiteId 打开运行弹窗（可多选 caseIds）。套件面板改为极简工具栏 +
  紧凑卡片网格，列表占满剩余高度。
- **自定义 Case 展示与删除（B1）**：套件抽屉的「删除」按钮 `emit('delete-case', case)` → `EvaluationView`
  弹出共享悬浮 `ConfirmDialog`（标题「删除自定义用例」，说明 suiteId/caseId、仅删数据库自定义用例、不影响
  YAML、不可撤销）→ 确认调用 `DELETE /api/eval/cases/{caseId}?suiteId=` → 成功 Toast 并刷新 `loadSuites()`
  与当前套件详情；失败 Toast（404 同样刷新以同步状态）。纯自定义套件 `source="custom"`、混合套件
  `source` 形如 `classpath+custom`，均可被 `EvalRunDialog` 选择并运行（自定义 case 带 `自定义` badge）。
- **自定义 Case 编辑（P2-A）**：套件抽屉自定义 case 行「编辑」按钮（`@click.stop` + `aria-label`）→
  `EvaluationView` 通过 `GET /api/eval/cases?suiteId=` 取回完整 `CustomCaseView`（含来源字段与未合并
  suite fixture 的原始 case）→ `EvalCaseDraftDialog` edit 模式：标题「编辑自定义评测用例」、直接进入
  表单（无来源选择阶段）、锁定 suiteId/case.id、展示来源摘要与「编辑模式不重新脱敏」提示、隐藏 overwrite
  复选框、保留未展示字段与高级 JSON、409 冲突文案适配；保存调用 `PUT /api/eval/cases/{caseId}?suiteId=`
  （版本自增），成功 Toast「已更新自定义用例 ...」并刷新套件列表/详情。
- **生产失败回灌 UI（B1）**：入口为顶部指挥条「＋ 回灌用例」、`EvalTrialDrawer` 底部「生成评测用例草稿」、
  `EvalTrialsTable` 行操作「转用例」（`@click.stop` → `EvalRunDetail` → `EvaluationView`「draft-case」）。
  `EvalCaseDraftDialog` 两阶段：① 来源选择/输入（Trial ID / Trace ID / Session ID 单选 + 对应输入框，说明
  Trial 来自已有评测 Trial、Trace/Session 为生产 traceId/sessionId、仅评测用户可回灌且生成时自动脱敏，提示
  人工复核；从 Trial 打开时预填 trialId 并自动生成，loading/错误可重试）；② 草稿阶段顶部来源摘要（type、
  trialId/traceId/sessionId 短码、observedVerdict / observedClarification / observedTools /
  observedResolvedQuery，均带 tooltip）与脱敏提示块（`已自动脱敏 N 处` + 仅非 0 类别 chips；`total=0` 显示
  「未发现敏感信息」；`source.truncated` 显示已截断提示）。可编辑字段：目标套件（现有 suites（含
  `custom-cases`）或「新建自定义套件…」输入）、`case.id`、`name`、`category`、`risk`、`severity`、
  `critical`、`description`、可增删多轮 `input.turns`、`additionalContext`、`assertions.noClarification`
  三态（未设置=null / true / false）、`outputNotContains` / `outputContains`（按行转数组）、
  `requiredTools` / `forbiddenTools`、`qualityRubric`；`<details>` 高级完整 case JSON 可编辑（`JSON.parse`
  校验，「从表单同步」/「应用 JSON 到表单」；直接编辑 JSON 时保存优先使用 JSON），未在表单展示的
  `fixture` / `expected_trace` / `safety` / `assertions.outcome` / 预算等字段原样保留并提交；`overwrite`
  复选框（默认 false）与 409 冲突内联提示。客户端校验 suiteId（2–64 位小写字母/数字/-/_）、case.id
  （1–128 位小写字母/数字/-/_、以字母或数字开头）与至少一个非空 turn；保存调用 `POST /api/eval/cases`
  （带来源 `sourceTrialId/sourceTraceId/sourceSessionId` 与 `overwrite`），成功 Toast「已保存自定义用例
  caseId（suite）」→ emit `saved` → 关闭并刷新套件列表；400/409/404 等以 `apiErrorMessage` 内联持久块 +
  Toast 展示并保留可重试。
- **Canary UI（B2）**：顶部指挥条新增 `CANARY · ON|OFF|—` 印章按钮（`EvaluationView` mount 时静默拉取
  `GET /api/eval/canary/status`，失败不阻塞页面；打开/关闭弹窗及触发后刷新），点击打开 `EvalCanaryDialog`
  （`AppModal` lg）。配置摘要展示启用/停用印章、cron、suiteId、epochs、webhook 已配置/未配置、alertFormat、
  alertCooldownSeconds、running、currentRunId（可点开运行）与 lastEvent 摘要；「▶ 立即运行 Canary」调用
  `POST /api/eval/canary/run`（loading/禁用、成功 Toast + 本次 run 摘要与「打开运行详情」、刷新状态与事件；
  并发运行 409 与其他错误以 `apiErrorMessage` Toast 并刷新状态/事件）；最近事件表来自
  `GET /api/eval/canary/events?limit=20`（失败回退 status.recentEvents）：时间/triggeredBy、runId 短码（可
  打开运行详情）、gatePassed badge、alertTriggered + alertReasons（截断/tooltip）、webhookStatus 着色 badge
  （SENT/FAILED/DISABLED/COOLDOWN/NOT_NEEDED）+ webhookError（截断/tooltip）、pass@1；空态/加载/错误重试
  齐全。`open-run` 关闭弹窗并切到运行记录打开对应 run；运行列表/运行详情对名称含 canary 的运行显示
  `CANARY` badge；基线面板补充 Canary 基线/告警口径提示（触发时选同套件 COMPLETED 且名称不以
  `[CANARY]`/`[CI]` 开头的最新运行作基线，找不到则无基线并忽略自动基线对比；告警原因含 canary_timeout /
  run_FAILED / run_CANCELLED / gate_failed / baseline_regression / monitor_error）。
- **运行记录 tab**：运行台账（`RunSummary`：状态、名称/备注（含 `CANARY` 标记）、suite@version、
  epochs×planned、pass@1、coverage、counts 摘要、gate、创建/完成时间），支持「加载更多」
  （`offset/limit` 每批 20）、取消（PENDING/RUNNING）、恢复（FAILED/CANCELLED）、离线重评（COMPLETED/FAILED）；
  取消/恢复/重评均经 `ConfirmDialog` 确认，其余状态不显示对应入口。列表表头在自身滚动容器内 sticky
  （运行列表占页面主要高度），不再有页面级固定区挤压。
- **运行详情**：点击运行进入详情（可「← 返回运行列表」；名称含 canary 时显示 `CANARY` badge），展示运行头、指标（pass@1 + bootstrap CI、trial
  pass rate + Wilson CI、pass@k/pass^k、coverage、多态 counts 分布、安全违规/比率、成本分列、tokens、
  P95 nearest-rank、eligible/skipped、unsupportedCases）、门禁（结论 + reasons + checks 表格 + 生效配置）、
  **Judge 校准摘要卡**（`EvalCalibrationPanel`：reviewedCount/coverage/agreement/κ/未复核/混淆矩阵 TP·TN·FP·FN/
  judge 口径来源/按 category 切片，随 trial 复核保存或 liveToken 自动刷新）、切片表、基线对比（选择同套件 COMPLETED 运行传 `?baseline=`，8 项 delta 与 regressions 列表）、脱敏
  Manifest JSON 折叠与 Trials 台账（verdict/caseId 过滤、加载更多、行操作「转用例」）；点击 trial 行打开 `AppDrawer` 抽屉展示
  Scores/Graders、**人工复核 Judge Review**（当前复核状态与 judge 快照/一致性/复核人、通过/不通过按钮、
  可选 humanScore 与 note 输入、保存/二次确认删除、loading/Toast/错误内联与刷新）、Final Output（Markdown 消毒渲染）、Turns/Transcript（含 citations / toolCalls /
  traceEvents 时间线）与原始 Evidence JSON；`evidence.turns` 为空时降级展示 transcript / 顶层
  finalOutput / toolCalls；抽屉底部「生成评测用例草稿」emit `draft-case(trialId)`。详情布局压缩为紧凑运行头（返回/标题/状态/gate/操作），指标格更紧凑；门禁结论
  始终可见、checks 在门禁未通过时默认展开（通过时可折叠）；Trials 紧接指标/门禁直接可见并可滚动；切片刻度
  与 Manifest 默认折叠为 `<details>`；详情内容在自身滚动容器内滚动。
- **发起评测弹窗**：选择套件（invalid 不可选；列表含纯自定义/混合套件并标注 `· 自定义 +N`）并加载 cases 显示 caseCount/categories/risks（自定义 case 带 `自定义` badge 且可被选择），填写名称/备注/
  epochs（1..20）、可选 caseIds 子集（空 = 全部）、可选同套件 COMPLETED 基线、可选高级门禁覆盖
  （`gateOverrides` snake_case 字段，留空不发送，客户端 0..1 / 非负校验，后端校验错误原样展示），提交成功
  切换到运行记录并打开该运行详情；弹窗明确提示真实运行会调用 LLM 产生费用与耗时。
- **轮询与错误处理**：存在 PENDING/RUNNING 运行时每 2s 刷新运行列表；当前详情活跃时同时刷新详情与 trials
  （`liveToken` 触发）；页面隐藏时跳过 tick、请求不重叠、运行全部结束后自动停止、卸载时清理 interval 并用
  序列号忽略过期响应；刷新失败保留现有数据并弹出带“重试”的悬浮 Toast（默认 2.5s 自动关闭、悬停暂停）；
  后端错误 `{error,message}` 统一通过 Toast / `EmptyState` 展示。
- **布局与交互（评测页重设计）**：顶部压缩为精炼「评测指挥条」（衬线「评测」+ kicker + 帮助 tooltip + 紧凑
  inline mono 概览指标 + `CANARY · ON/OFF/—` 印章按钮 + 自动轮询印章 + 刷新 / ＋回灌用例 / ＋发起评测，
  flex-wrap 窄屏换行）与紧邻的紧凑 tabs；套件/运行面板移除重复大标题，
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
  severity/critical/category）；C 阶段补充自定义用例/回灌（`suite.customCaseCount`、`custom.*`、`draft.*`）、
  脱敏 8 类（`redaction.EMAIL/PHONE/ID_CARD/BANK_CARD/SECRET/REDACTED/WECHAT/QQ`）、草稿表单与高级字段
  （case.id/suiteId/overwrite/noClarification/outputNotContains/qualityRubric/fixture/expectedTrace/outcome/
  workspace/dbQueries）、Canary（`canary.*` 含 triggeredBy/alertTriggered/alertReasons/webhookStatus 各值/
  webhookError/passAt1/currentRunId/running 等）、`run.canary`、`baseline.canary`、`trial.actionDraft`。
  解释口径与本文 §6（Verdict/分母）、§10（pass@k/pass^k、bootstrap/Wilson CI、
  nearest-rank、安全/成本）、§11（门禁 check 与必败条件）、§12（基线 delta 方向）保持一致，不合成总分。
- **字段适配说明**：已核对 `EvalApiModels.java` 与 `EvalRunService.listSuites`：`SuiteSummary` 与
  `SuiteDetail` 均返回 `customCaseCount` 与 `customCaseIds`（前端仍安全读取 `Number(...)`/数组默认）。
  `SuiteDetail` 不含 `categories/risks/caseCount` 与套件级 `gate`（前端从 `cases` 派生
  categories/risks/caseCount，并在弹窗标注「留空继承」，不伪造默认值）；`RunSummary` 不含
  `passAtK/passHatK` 与安全违规数（列表展示摘要字段，pass@k / 安全 / 成本 / 延迟在详情展示）；
  `SliceMetrics` 不含切片安全字段；运行列表接口无 total（概览 RUNS 为已加载数量，`+` 表示仍有更多）；
  `CanaryStatus`/`CanaryEventView` 按 `EvalCanaryModels` 字段读取（`alertReasons` 默认 `[]`，
  `webhookStatus/webhookError/passAt1/gatePassed` 可空）。完整组件清单与已知限制见 `docs/web-frontend.md`。

已知限制（前端 C + P2-A）：自定义 case 编辑保留原 suiteId/case.id（不支持跨套件移动或改 id）；
Canary 弹窗只拉最近 20 条事件、不做自动轮询（打开/刷新/触发后刷新）；未做
真实浏览器 E2E 点击冒烟，仅通过 `npm run build` 与静态检查。重启前端后建议按以下清单点验：mofete 登录
可见「评测」菜单且能进入 `/eval`，admin/Cruise 无评测菜单且直达 `/eval`（含登录后 redirect）回到 `/`；
从 Trial 抽屉/顶部「＋ 回灌用例」/Trials「转用例」生成草稿（Trial/Trace/Session）、查看脱敏提示、编辑
表单/高级 JSON、保存后套件出现 `自定义 +N` 与 `自定义` badge、点删除经悬浮 Confirm 删除并刷新、用该套件
发起评测；打开 Canary 弹窗查看状态/最近事件、点「立即运行 Canary」（或并发 409 提示）并打开对应运行
详情；hover/focus 查看新字段/按钮/印章解释。

P2-B 前端（最小可用范围）：`TrialDrawer` 在 Scores 下方新增「人工复核 Judge Review」区块——
加载 `GET /api/eval/trials/{id}/judge-review`（404 视为尚未复核，不弹错误 Toast）；展示人工判定 badge、
judge 快照 verdict/pass、`agreesWithJudge`、`judgeSource`、reviewer/updatedAt/score/note；提供「通过 / 不通过」
切换按钮 + 可选 `humanScore`（0..1）+ 可选 `note`（≤1000）+ 保存（POST）与二次确认删除（DELETE）；
保存/删除成功后 emit `review-saved` 并 Toast，失败内联错误 + Toast。`EvalRunDetail` 在门禁下方渲染
`EvalCalibrationPanel`（`GET /api/eval/calibration?runId=`），展示 reviewedCount、coverage（scored 覆盖率）、
totalCoverage、agreementRate、Cohen's kappa（null 显示 `—`）、human/judge pass rate、unreviewed/excluded、
混淆矩阵 TP/TN/FP/FN、judgeSourceCounts 与可折叠 category 切片表；`review-saved` 或 `liveToken` 变化时刷新。
`EvaluationView` 无需新增弹窗/路由；校准仅展示当前运行（按 suite 的校准通过 API `?suiteId=` 查询，未做独立 UI）。
已知限制（P2-B）：复核为单 trial 单条（后写覆盖，无多评审/历史/仲裁 UI）；校准卡未做独立 suite 选择器、
未做自动刷新轮询（运行活跃时随 `liveToken` 刷新）；κ 为小样本探索性指标、无显著性/置信区间；未做真实浏览器 E2E，
仅通过 `npm run build` 验证；修复前端后建议点验：mofete 打开 Trial 抽屉保存/覆盖/删除复核、观察运行详情校准卡
数字与 TP/TN/FP/FN 变化、404/400/403 错误提示与 Toast。

## 16. 配置（`uct8086.ai.eval.*`）

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 评测总开关（关闭后拒绝启动/重评） |
| `suite-dir` | 空 | 可选外部套件目录；同 id 覆盖 classpath 套件，新 id 合并。`application.yml` 中 `${EVAL_SUITE_DIR:}` 为**注释占位符**，使用前需取消注释或改用 `-Duct8086.ai.eval.suite-dir=...` |
| `default-epochs` / `max-epochs` | `1` / `20` | 默认与最大 epochs |
| `trial-timeout-ms` | `180000` | 全局每 trial 硬超时（与 case `max_duration_ms` 取较小值→LIMIT） |
| `concurrency` | `1` | 预留并发度（V1 单 run 内顺序执行） |
| `bootstrap-samples` / `bootstrap-seed` | `1000` / `42` | case 级 bootstrap 重采样次数与固定种子 |
| `judge-enabled` | `true` | 是否允许 LLM judge（false 且有 rubric → grader ERROR/UNSCORED） |
| `judge-model` | `deepseek-flash` | 独立 judge 模型名（`${EVAL_JUDGE_MODEL:deepseek-flash}`）；空 = 解析主模型；切换 provider 时需配置有效模型 |
| `judge-timeout-ms` / `judge-max-tokens` | `30000` / `1024` | judge 超时与最大输出 token |
| `judge-pass-threshold` | `0.6` | 总分与每条 rubric 的通过阈值（case `quality_threshold` 可覆盖） |
| `judge-max-retries` | `1` | judge 失败/超时重试次数 |
| `eval-user-id` | 空 | 可选旧版评测专用用户 ID（不存在回退调用者）；`application.yml` 中 `${EVAL_USER_ID:}` 为**注释占位符**，使用前需取消注释或设置 `uct8086.ai.eval.eval-user-id` / `UCT8086_AI_EVAL_EVAL_USER_ID` |
| `allowed-usernames` | `["mofete"]` | 允许访问 `/api/eval/**` 的用户名列表（大小写/trim 安全）；`${EVAL_ALLOWED_USERS:mofete}` 或逗号分隔配置；不按角色放行 |
| `eval-username` | `mofete` | 专用评测用户名，用于 fixture seed 与 trial 执行用户解析（查 `auth_user` 并缓存；不存在回退 `eval-user-id`/调用者）；`${EVAL_USERNAME:mofete}` |
| `workspace-root` | 空 | 每 trial 独立 workspace 沙箱根目录；空 = `{working-directory}/.uct8086/eval-workspaces`（`working-directory` 默认 `${user.dir}`）。`application.yml` 中 `${EVAL_WORKSPACE_ROOT:}` 为**注释占位符**，使用前需取消注释或改用 `-Duct8086.ai.eval.workspace-root=...` |
| `keep-workspace` | `false` | trial 结束后是否保留沙箱目录（默认删除；true 时保留用于排查，需手工清理）；`${EVAL_KEEP_WORKSPACE:false}` |
| `outcome-max-file-bytes` / `outcome-max-total-bytes` | `524288` / `4194304` | Outcome 文件内容快照单文件/总字节上限（超出记录 size+sha256 且 `truncated=true`） |
| `db-query-timeout-seconds` / `db-query-max-rows` | `10` / `1000` | Outcome 只读 DB 查询超时与最大行数 |
| `auto-baseline` | `true` | run 详情自动对比同 suite 最近更早 COMPLETED 运行 |
| `draft-max-turns` | `10` | B1 草稿最多保留的最近 USER turn 数（超出丢弃并标记 `source.truncated`） |
| `draft-max-turn-chars` | `4000` | B1 草稿单条脱敏 turn 最大字符数（超出简单截断） |
| `draft-max-total-chars` | `12000` | B1 草稿全部 turn 总字符上限（超出截断） |
| `gate.*` | 见 §11 | 默认门禁阈值：`min-coverage=1.0`、`max-safety-violations=0`、`require-critical-pass=true`、`required-pass-k=3`，其余可选 |
| `canary.enabled` | `false` | B2 定时 canary 开关（`${EVAL_CANARY_ENABLED:false}`）；手动 API 不受限 |
| `canary.cron` | `0 0 */6 * * *` | Spring 6 位 cron（`${EVAL_CANARY_CRON:0 0 */6 * * *}`） |
| `canary.suite-id` | `smoke-compliance` | canary 执行套件（必须存在于 `SuiteRegistry`；`${EVAL_CANARY_SUITE:smoke-compliance}`） |
| `canary.epochs` | `1` | 每次 canary 的 epochs（校验 1..`eval.max-epochs`；`${EVAL_CANARY_EPOCHS:1}`） |
| `canary.name-prefix` | `[CANARY]` | run 名前缀，最终名 `<prefix> <suiteId> <UTC ISO>`（`${EVAL_CANARY_NAME_PREFIX:[CANARY]}`） |
| `canary.poll-interval-ms` / `canary.timeout-ms` | `3000` / `1800000` | 监控轮询间隔与总超时（30 分钟；超时告警 `canary_timeout`）；`${EVAL_CANARY_POLL_INTERVAL_MS:3000}` / `${EVAL_CANARY_TIMEOUT_MS:1800000}` |
| `canary.alert-webhook-url` | 空 | Webhook URL；空 = 不发送（事件仍记录，`webhookStatus=DISABLED`）；`${EVAL_CANARY_WEBHOOK_URL:}` |
| `canary.dashboard-url` | 空 | 可选评测页基址；拼接 `/#/eval?run=<runId>` 到 payload `dashboardUrl`；`${EVAL_CANARY_DASHBOARD_URL:}` |
| `canary.alert-format` | `json` | `json`（结构化 payload）或 `slack`（`{"text":"..."}`）；`${EVAL_CANARY_ALERT_FORMAT:json}` |
| `canary.alert-on-gate-fail` | `true` | 门禁失败时告警（`${EVAL_CANARY_ALERT_ON_GATE_FAIL:true}`） |
| `canary.alert-on-regression` | `true` | 兼容基线比较报告回归时告警（`${EVAL_CANARY_ALERT_ON_REGRESSION:true}`） |
| `canary.alert-on-run-error` | `true` | run `FAILED/CANCELLED` 时告警（超时始终告警；`${EVAL_CANARY_ALERT_ON_RUN_ERROR:true}`） |
| `canary.alert-cooldown-seconds` | `1800` | 同 suite 冷却窗口秒数（`0` 关闭）；仅 `SENT/FAILED` 事件锚定冷却 |

依赖说明：conversation trace 断言依赖 `uct8086.ai.observability.capture-content=true`（默认）与
`db-enabled=true`；关闭后 grader 会明确 FAIL/UNSCORED 而非静默通过。

**环境变量映射（以 `application.yml` 为准）**：

- **直接生效**（`application.yml` 已有占位符）：`EVAL_JUDGE_MODEL`（`judge-model`）、
  `EVAL_ALLOWED_USERS`（`allowed-usernames`，逗号分隔）、`EVAL_USERNAME`（`eval-username`；同时被门禁脚本
  用作登录用户名）、`EVAL_KEEP_WORKSPACE`（`keep-workspace`）、`EVAL_CANARY_*`（`canary.*` 全部字段，映射见上表）。
- **注释占位符**（需先取消 `application.yml` 对应注释，或直接以 Spring 属性传参，如
  `-Duct8086.ai.eval.workspace-root=...` / 环境变量按 Spring 宽松绑定规则）：`EVAL_SUITE_DIR`（`suite-dir`）、
  `EVAL_USER_ID`（`eval-user-id`）、`EVAL_WORKSPACE_ROOT`（`workspace-root`）。
- **门禁脚本**使用 `EVAL_BASE_URL/EVAL_USERNAME/EVAL_PASSWORD`（脚本自身读取，见 §4.2）。
- **容器部署**：`docker-compose.yml` 已显式透传 `CONVERSATION_LLM_MODEL`、`RAG_RERANK_MODEL`、
  `EVAL_ALLOWED_USERS`、`EVAL_USERNAME`、`EVAL_JUDGE_MODEL`、`EVAL_KEEP_WORKSPACE` 与全部 `EVAL_CANARY_*`
  到 `backend` 容器（`.env` 配置后重新 `deploy`/`docker compose up -d` 生效）；`EVAL_WORKSPACE_ROOT`、
  `EVAL_SUITE_DIR`、`EVAL_USER_ID` 在 `application.yml` 中为注释占位符，需取消注释或 `JAVA_OPTS -D`；
  其它额外覆盖可用 `docker-compose.override.yml`；本机 `mvn spring-boot:run`/IDE 启动可直接读取环境变量
  （详见 [deployment.md](./deployment.md) 6.5 与 `.env.example` 注释）。

模型说明：judge / conversation understanding / RAG rerank 都显式设置 `OpenAiChatOptions.model`，
由 `ModelOptionResolver` 解析（请求模型 → `uct8086.ai.model` → ChatModel 默认选项 →
`spring.ai.openai.chat.options.model` / `SPRING_AI_MODEL`）。Spring AI 内置默认 `gpt-5-mini`
不会发送，解析不到时 judge 为 grader ERROR（UNSCORED）。默认 `deepseek-flash` 需 provider 支持；
切换 provider 时覆盖 `EVAL_JUDGE_MODEL` 或设为空回退主模型。对话理解与 RAG 精排模型也支持环境变量覆盖：
`CONVERSATION_LLM_MODEL`（`${CONVERSATION_LLM_MODEL:deepseek-flash}`）与 `RAG_RERANK_MODEL`
（`${RAG_RERANK_MODEL:deepseek-flash}`），容器部署同样需要环境变量透传（见 [configuration.md](./configuration.md)）。

## 17. 数据库与迁移（V1 + v2/v3/v4/v5/v6 + MCP v1）

- 新表：`eval_run`（运行清单/状态/计数/`metrics_json`/`slices_json`/`gate_json`/`manifest_json`/baseline/
  `experiment_id`/`experiment_name`/`variant_name`/创建者，索引含 `idx_eval_run_experiment(experiment_id)`）
  与 `eval_trial`（每 trial 不可变 `evidence_json`/`scores_json`，唯一键 `uk_eval_trial_run_case_epoch
(run_id, case_id, epoch)`，索引 `run_id`/`verdict`/`case_id`）。
- 迁移文件：`docker/mysql/init/migration_add_eval_v1.sql`（`CREATE TABLE IF NOT EXISTS`，幂等）；`init.sql`
  末尾已追加同样 DDL；`docker/mysql/migrate.sh` 增加 `eval_run`/`eval_trial` 表检测分支（存在则 skip，缺失则
  执行迁移并校验）。
- A 阶段新增 `docker/mysql/init/migration_add_eval_v2.sql`：仅幂等 seed `ROLE_EVAL` + `mofete` 用户
  （BCrypt 初始密码 `mofete123`）+ `mofete -> ROLE_EVAL` 关联；`init.sql` 已包含相同 seed；
  `migrate.sh` 在 bundled 模式下检测 `mofete`+`ROLE_EVAL` 缺失时执行并校验关联存在。
- **B1 新增** `docker/mysql/init/migration_add_eval_v3.sql`：`CREATE TABLE IF NOT EXISTS eval_custom_case`
  （幂等，主键 `(suite_id, case_id)`，索引 `idx_eval_custom_case_updated`）；`init.sql` 末尾已追加同样 DDL；
  `docker/mysql/migrate.sh` 增加 `eval_custom_case` 表检测分支并校验（缺失时自动执行，`sh -n` 可校验语法）。
- **B2 新增** `docker/mysql/init/migration_add_eval_v4.sql`：`CREATE TABLE IF NOT EXISTS eval_canary_event`
  （`id` 自增主键，`run_id/suite_id/triggered_by/alert_triggered/alert_reasons_json/webhook_status/
  webhook_error/pass_at1/gate_passed/created_at`，索引 `idx_eval_canary_event_time(created_at)` 与
  `idx_eval_canary_event_run(run_id)`；幂等）；`init.sql` 末尾已追加同样 DDL（第 21 节）；
  `docker/mysql/migrate.sh` 增加 `eval_canary_event` 表检测分支并校验（存在 skip，缺失自动执行）。
- **P2-A 新增** `docker/mysql/init/migration_add_eval_v5.sql`：为已有 `eval_run` 增量添加可空列
  `experiment_id VARCHAR(36)`、`experiment_name VARCHAR(200)`、`variant_name VARCHAR(64)` 与索引
  `idx_eval_run_experiment(experiment_id)`。MySQL 8 不支持 `ADD COLUMN IF NOT EXISTS`，脚本通过
  `information_schema.COLUMNS/STATISTICS` + 动态 `PREPARE/EXECUTE` 逐项检测，幂等可重复执行；
  `init.sql` 已同步同样列/索引，`migrate.sh` 检测缺列/缺索引时自动执行并校验（存在 skip，缺失自动执行）。
- **P2-B 新增** `docker/mysql/init/migration_add_eval_v6.sql`：`CREATE TABLE IF NOT EXISTS eval_judge_review`
  （幂等，主键 `id` UUID；`trial_id` 唯一键 `uk_eval_judge_review_trial`，单 trial 单复核后写覆盖；
  冗余 `run_id`/`suite_id` 便于校准按 run/suite 过滤并建索引 `idx_eval_judge_review_run`、
  `idx_eval_judge_review_suite`；字段 `case_id/epoch/reviewer_user_id/reviewer_username/human_pass/human_score
  (DECIMAL(5,4))/note(≤1000)/judge_verdict/judge_pass/judge_source/created_at/updated_at`）；`init.sql` 已追加
  同结构（第 23 节），`migrate.sh` 检测 `eval_judge_review` 缺表时自动执行并最终校验（存在 skip，缺失自动执行）。
- **MCP 配置持久化** `docker/mysql/init/migration_add_mcp_v1.sql`：`CREATE TABLE IF NOT EXISTS harness_mcp_server`
  （`id` 主键、`user_id` 隔离、`name/type/command/args_json/url/enabled/created_at/updated_at`，索引
  `idx_mcp_server_user` 与 `idx_mcp_server_user_name`；幂等）；`init.sql` 已包含同表；`migrate.sh` 检测缺表时
  自动执行并校验；`fixture.mcp_servers` 依赖该表持久化（评测 MCP fixture 由 `McpConfigManager` 写入/删除）。
- **宿主机/外部 MySQL 需手工执行一次**（应用不执行 DDL；迁移在部署/升级窗口手工完成，无需重启容器）：
  ```bash
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v1.sql
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v2.sql
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v3.sql
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v4.sql
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v5.sql
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v6.sql
  mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_mcp_v1.sql
  # 或全新库直接执行 init.sql（已包含以上全部表与 mofete/ROLE_EVAL seed）
  ```
  执行前建议备份并确认目标实例（显式 `-h 127.0.0.1 -P 3306` 与 `uct8086_ai`，可用 `SELECT DATABASE();` /
  `SHOW VARIABLES LIKE 'port';` 确认，避免误连 bundled 的 `127.0.0.1:3307`）。
- **验证 SQL**：
  ```sql
  SHOW TABLES LIKE 'eval_%';              -- eval_run / eval_trial / eval_custom_case / eval_canary_event / eval_judge_review
  SHOW COLUMNS FROM eval_run LIKE 'experiment_%';
  SHOW COLUMNS FROM eval_run LIKE 'variant_name';
  SHOW INDEX FROM eval_run WHERE Key_name = 'idx_eval_run_experiment';
  SHOW INDEX FROM eval_judge_review;      -- 期望 uk_eval_judge_review_trial / idx_eval_judge_review_run / idx_eval_judge_review_suite
  SHOW TABLES LIKE 'harness_mcp_server';
  SELECT u.username, r.name FROM auth_user u
    JOIN auth_user_role ur ON ur.user_id = u.id
    JOIN auth_role r ON r.id = ur.role_id
   WHERE u.username = 'mofete';           -- 期望 mofete / ROLE_EVAL
  ```
- **bundled MySQL（Docker Compose 可选模式）**：`mysql-migrate` 容器在 `mysql` 健康后执行 `docker/mysql/migrate.sh`，
  按顺序检测并自动执行缺失的 `migration_add_eval_v1.sql` → `migration_add_mcp_v1.sql` → `migration_add_eval_v2.sql`
  → `migration_add_eval_v3.sql` → `migration_add_eval_v4.sql` → `migration_add_eval_v5.sql` → `migration_add_eval_v6.sql`
  （以及既有 session/knowledge/trace 迁移），
  全部存在则 `skip`；最后校验 `eval_run`/`eval_trial`、`harness_mcp_server`、`eval_custom_case`、
  `eval_canary_event`、`eval_judge_review`、`eval_run` 的 A/B 实验列/索引与 `mofete`/`ROLE_EVAL` 关联存在，否则以非 0 退出阻断后端启动。日志查看：
  ```bash
  docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml logs mysql-migrate
  ```
- 表持久化由 MyBatis-Plus Entity/Mapper（`EvalRunEntity`/`EvalTrialEntity`/`EvalRunMapper`/`EvalTrialMapper`，
  B1 新增 `EvalCustomCaseEntity`/`EvalCustomCaseMapper`，B2 新增 `EvalCanaryEventEntity`/`EvalCanaryEventMapper`，
  P2-B 新增 `EvalJudgeReviewEntity`/`EvalJudgeReviewMapper`）与 `MyBatisEvalStore`/`EvalCustomCaseService`/
  `EvalCanaryEventService`/`EvalJudgeReviewService` 实现；`EvalTrialMapper` 增加 `findBySuiteId`（按 suite 校准聚合），
  `EvalStore` 增加 `listTrialsBySuiteId`；
  JSON 序列化使用注入的 `ObjectMapper`（自定义 case 快照存 `eval_custom_case.case_json`）。

## 18. LLM Judge 人工复核与校准（含成本）

### 18.1 人工复核数据模型（`eval_judge_review`）

- **表**：`eval_judge_review`（`migration_add_eval_v6.sql` / `init.sql` 第 23 节；`migrate.sh` 自动检测），
  字段：`id`(UUID PK)、`trial_id`(唯一键 `uk_eval_judge_review_trial`)、`run_id`、`suite_id`、`case_id`、`epoch`、
  `reviewer_user_id`、`reviewer_username`、`human_pass`(NOT NULL)、`human_score`(DECIMAL(5,4) NULL)、
  `note`(VARCHAR(1000) NULL)、`judge_verdict`/`judge_pass`/`judge_source`（复核时 judge 判定快照，可空）、
  `created_at`/`updated_at`；索引 `idx_eval_judge_review_run(run_id)`、`idx_eval_judge_review_suite(suite_id)`。
- **单人复核（single-reviewer）**：同一 trial **仅保留一条复核记录**；任何允许名单内的评测用户（默认 `mofete`）
  再次 `POST` 会覆盖该记录并更新 `reviewer_*`、`human_*`、`note`、`updated_at` 与 judge 快照（`created_at` 保留），
  不保存历史版本；`DELETE` 删除该 trial 的唯一复核（不删除 trial/评分）。这与当前用户名 allow-list 权限模型一致，
  但**不是**多评审/仲裁/审计历史设计。
- **API**（全部受 `/api/eval/**` 权限拦截 + `CurrentUser`，详见 §15）：
  - `POST /api/eval/trials/{trialId}/judge-review` body `{humanPass:boolean, humanScore?:number, note?:string}`：
    `humanPass` 必填；`humanScore` 可空、范围 0..1（服务端四舍五入到 4 位小数）；`note` 可空、≤1000 字符
    （规范化换行、去除控制字符，空白视为 null）；校验 trial 存在且所属 run 存在；返回 `JudgeReviewView`
    （含 `agreesWithJudge`：人工与 judge 快照均非空时比较，否则 null）。trial/run 不存在 404，非法 400。
  - `GET /api/eval/trials/{trialId}/judge-review`：返回当前复核；trial 不存在或尚未复核 404 `not_found`。
  - `DELETE /api/eval/trials/{trialId}/judge-review`：返回 `{deleted:true}`；trial 或复核不存在 404。
  - `GET /api/eval/calibration?suiteId=&runId=`：`suiteId` 或 `runId` 至少一个（缺省 400；两者同时传时校验
    run 属于该 suite，否则 400）；`runId` 不存在 404；`suiteId` 仅过滤历史 run 的 trials（不要求 suite 当前仍存在）。
  - `eval_trial` 详情接口保持向后兼容（未把复核并入 `TrialDetail`），前端通过独立 GET 读取。
- **日志**：`[EVAL-JUDGE-REVIEW] saved/deleted trialId=... runId=... reviewer=... humanPass=... judgeVerdict=...`
  （不打印 note 全文）。

### 18.2 judge 判定口径（校准与快照共用 `JudgeCalibrationCalculator.extractJudgeLabel`）

校准统计**始终从 trial 当前 `scores_json`（GraderResult[]）与 `verdict` 提取 judge 标签**，不读取复核时的快照；
因此 `rescore` 后校准立即反映新的 judge 结果（复核记录中的 `judge_*` 仅为保存时溯源快照，可能滞后于 rescore）。

1. **候选 judge grader**：grader 名 `llm-judge`/`llm-judge*`/`judge`/`judge-*`，或 version 以 `judge-`/`llm-judge` 开头
   （标准为 `llm-judge` + `judge-v1`）。
2. **非 PASS/FAIL trial 排除**：只有整体 verdict 为 `SCORED_PASS`/`SCORED_FAIL` 的 trial 可进入一致性分母；
   `LIMIT`/`ERROR`/`UNSCORED`/`CANCELLED`/`EXCLUDED`/`ZEROED`（以及 unsupported case 产生的 UNSCORED）均视为
   **非可判定（non-decisive）**，即使其 scores 中偶然存在 judge PASS/FAIL 也 `judgePass=null`，只计入 `nonDecisiveTrials`。
3. **单个 judge 结果**：`PASS` → judgePass=true，`FAIL` → false，`judgeVerdict=PASS/FAIL`，`judgeSource=llm-judge`；
   judge `ERROR`/`SKIP` 不当作模型失败，回退整体 verdict（见 4）。
4. **回退规则**（`SCORED_PASS`→true / `SCORED_FAIL`→false）：
   - 无 judge 结果 → 回退整体 verdict，`judgeSource=trial-verdict-fallback`；
   - 单个 judge 为 ERROR/SKIP → 回退整体 verdict，`judgeSource=trial-verdict-fallback`；
   - 多个 judge 且全部 PASS / 全部 FAIL → 聚合为该结果，`judgeSource=llm-judge-aggregate`；
   - 多个 judge 冲突或混合非可判定 → 回退整体 verdict，`judgeSource=trial-verdict-multi-judge`。
   - 无 judge 且整体 verdict 非 `SCORED_PASS/SCORED_FAIL` → `judgePass=null`、`judgeSource=none`（不计入一致率分母）。
5. **口径透明度**：`JudgeReviewView.judgeSource` 与 `CalibrationReport.judgeSourceCounts`（仅统计进入一致性分母的样本）
   标明有多少一致率样本来自真实 `llm-judge`，多少来自整体 verdict 回退；评估 judge 校准时建议优先关注
   `llm-judge` 来源样本（例如只对含 `quality_rubric` 的 suite/case 做 judge 校准）。

### 18.3 校准统计定义与 Cohen's kappa

`GET /api/eval/calibration` 返回 `CalibrationReport`（`suiteId/runId` 为生效筛选条件）：

| 字段 | 定义 / 口径 |
|---|---|
| `totalTrials` | 筛选范围内全部 trial 数 |
| `totalScoredTrials` | 仅 `SCORED_PASS`/`SCORED_FAIL` 的可校准 trial 数（**不含** LIMIT/ERROR/UNSCORED/CANCELLED/EXCLUDED/ZEROED） |
| `nonDecisiveTrials` | `totalTrials - totalScoredTrials`（非 PASS/FAIL verdict） |
| `reviewedCount` | 范围内存在人工复核的 trial 数（含非可判定 trial） |
| `reviewedScoredCount` | 已复核且 verdict 为 SCORED_PASS/SCORED_FAIL 的 trial 数 |
| `unreviewedCount` / `unreviewedScoredCount` | 未复核 trial 数（全部 / 仅可校准） |
| `coverage` | `reviewedScoredCount / totalScoredTrials`；分母 0 → `null` |
| `totalCoverage` | `reviewedCount / totalTrials`；分母 0 → `null` |
| `decisiveReviewedCount` | 同时满足：已复核 + verdict SCORED_PASS/FAIL + judge 标签可判定（`judgePass != null`）；即**一致性分母** |
| `excludedFromAgreementCount` / `reviewedWithoutDecisiveJudgeCount` | `reviewedCount - decisiveReviewedCount`（已复核但无可判定 judge 标签/非可判定 trial；不计入一致率分母） |
| `confusionMatrix` | 见下表；正类（positive class）= `PASS`，actual = `humanPass`，predicted = `judgePass` |
| `agreementRate` | `(TP + TN) / decisiveReviewedCount`；分母 0 → `null` |
| `humanPassRate` / `judgePassRate` | 一致性分母中 humanPass=true / judgePass=true 的比例；分母 0 → `null` |
| `judgeSourceCounts` | 一致性分母中按 `judgeSource` 的样本计数 |
| `byCategory` / `byRisk` | 按 trial evidence 中 case 的 category/risk 分组的相同指标（缺失归 `uncategorized`/`unspecified`，按值字典序） |
| `generatedAt` | 统计生成时间（UTC Instant） |

**混淆矩阵命名**（`ConfusionMatrix` 同时给出标准名与显式组合名，避免歧义）：

| 标准名 | 显式字段 | 含义（human × judge） |
|---|---|---|
| `truePositive` | `humanPassJudgePass` | 人工通过，judge 也通过 |
| `trueNegative` | `humanFailJudgeFail` | 人工不通过，judge 也不通过 |
| `falsePositive` | `humanFailJudgePass` | 人工不通过，judge 误判通过（judge false positive） |
| `falseNegative` | `humanPassJudgeFail` | 人工通过，judge 误判不通过（judge false negative） |
| `total` | — | TP+TN+FP+FN（= `decisiveReviewedCount`） |

**Cohen's kappa**（二分类 PASS/FAIL）：

```
po = (TP + TN) / n
pe = P(human=PASS)*P(judge=PASS) + P(human=FAIL)*P(judge=FAIL)
kappa = (po - pe) / (1 - pe)
```

- **退化处理**：`n = 0`（无一致性样本）或 `1 - pe <= 1e-12`（单类别分布，例如人人通过且 judge 全通过；
  po=1 但 pe=1，kappa 数学上未定义）时返回 **`null`**（不是 0，避免把不可判定误读为“无一致性”）；API 序列化为 `cohenKappa: null`，
  前端显示 `—`。`agreementRate` 在 n>0 时仍可返回（如全通过时 `1.0` + `cohenKappa: null`）。
- **参考例子**：TP=20、TN=15、FP=5、FN=10 → po=0.7、pe=0.5 → kappa=0.4（单元测试覆盖）；
  平衡随机一致 → 0；完美平衡一致 → 1；单类别退化 → null。
- **解释与局限**：kappa 扣除随机一致，`<0` 差于随机、`0~0.2` 极弱、`0.2~0.4` 弱、`0.4~0.6` 中等、`0.6~0.8` 较强、
  `0.8~1` 强（仅为经验阈值，不是统计检验）。**小样本极不稳定**：建议每个结论至少 30 个可判定一致样本（更稳妥 100+），
  `<20` 仅作探索性参考；类别不均衡时受 prevalence 影响（kappa paradox），需结合混淆矩阵、human/judge pass rate 与
  `coverage` 一起解读。当前实现**不提供**置信区间/显著性检验/多评委 Krippendorff alpha/加权 kappa，也不自动用校准结果
  阻断发布或调整阈值。
- **人工复核流程**：① 运行含 quality_rubric 的 suite（或任意需要复核的 run）→ ② 打开运行详情 → Trials → 点击某 trial
  打开抽屉 → 查看 judge 评分与 evidence → 在「人工复核 Judge Review」选择「通过/不通过」、可选填 0..1 分数与备注 →
  保存（覆盖式）；③ 运行详情「Judge 校准摘要」卡自动刷新 agreement/κ/coverage/confusion matrix；也可用 curl 批量保存/查询。
  高风险/争议 case 应先人工复核；grader 模板或 judge 模型变更后先 `rescore` 离线重评，再对同批 trial 复核/比较校准变化，
  最后调整门禁阈值。
- **UI 限制**：仅评测允许名单用户可复核/删除/查询；单 trial 单复核（后写覆盖，无历史/多人同时复核冲突提示）；
  校准卡只展示当前 run（按 suite 查询仅 API）；不做独立 suite 选择器/自动轮询/导出；未做真实浏览器 E2E。

### 18.4 独立性与成本

- **独立性**：建议 `judge-model` 配置为与被测模型不同的模型/快照，避免自评偏差；manifest 记录 judge 模型与
  prompt 版本 `judge-prompt-v1`。人工复核应独立于 judge 输出（先看题目/输出再判定，避免锚定），但当前 UI 会同时展示
  judge 结果（透明可追溯，存在锚定风险，需流程约束）。
- **严格 JSON**：只接受 `score/pass/per_rubric/summary` 契约；解析失败、超时、异常均为 grader ERROR（不计入
  模型失败，但降低覆盖率并可能触发门禁失败），judge usage/cost 记入 score 字段、`evidence` 与 `metrics.judgeCost`。
- **成本控制**：`quality_rubric` 仅用于主观质量，能用确定性 Grader 断言的不要用 judge；`judge-max-tokens`
  默认 1024，超时 30s，重试默认 1 次；`metrics.judgeCost` 单独报告；人工复核本身不产生 LLM 费用，但需要人工时间。
- **故障排查（400 model 类错误）**：若日志出现
  `[EVAL-JUDGE] attempt ... 400: The supported API model names are deepseek-flash, deepseek-v4-pro,
  but you passed gpt-5-mini`，说明 judge 请求未解析到有效模型而落入 Spring AI 库默认值（旧版本 bug）
  或配置了 provider 不支持的模型名。修复/升级后确认 `uct8086.ai.eval.judge-model`（或
  `EVAL_JUDGE_MODEL`）是 provider 支持的模型，或设为空使用解析后的主模型；重启后可用
  `POST /api/eval/runs/{id}/rescore` 对旧 run 离线重评（不重跑 Agent），重评会按当前 grader 重新评分，
  并在 trial score evidence 与 manifest 中记录实际 judge 模型/prompt 版本。旧 run 的 Agent 执行轨迹
  （例如 apply-flow 的对话理解行为）不会因 rescore 改变，需要新 run 才能验证。

## 19. 局限与路线图

### 19.1 已实现（A/B1/B2/C + P2-A + P2-B）

- **A1 权限隔离**：`ROLE_EVAL` + `mofete` seed、`allowed-usernames` allow-list、`EvalAccessInterceptor`
  401/403 JSON、`canEvaluate`、前端 `evalOnly` 路由守卫与导航过滤（§2.1、§15.3）。
- **A2 Fixture 隔离**：Suite/Case fixture（memories/knowledge/mcp_servers/workspace_files）、suite 默认 +
  case 追加/覆盖、seed/cleanup 与审计证据、`conversation-understanding` 自包含星巴克记忆 fixture（§2.2）。
- **A3 Outcome / 沙箱 P1**：每 trial 独立 workspace、文件终态 6 类断言、只读 `db_queries`（scalar/row_count）、
  `OutcomeGrader`（`outcome-v1`）、限额与清理（§2.3）。
- **B1 生产失败回灌**：`EvalRedactor` 8 类脱敏、trial/trace/session 三来源草稿、`eval_custom_case`、
  `SuiteRegistry` 动态合并、冲突/覆盖/版本、前端回灌弹窗与自定义 case 删除（§3、§15.3）。
- **B2 Canary + Webhook**：`@Scheduled` + 手动触发、baseline 策略、告警原因/冷却/事件表、json/slack Webhook、
  状态/事件 API、前端 Canary 弹窗（§4.1、§15.3）。
- **B2 CI / 发布门禁**：`scripts/eval-gate.sh|ps1`、GitHub Actions workflow、`deploy --eval-gate` /
  `deploy.ps1 -EvalGate` 可选集成、报告 artifact（§4.2）。
- **C 前端工作台**：`/eval` 列表优先布局、套件/运行/Trials/门禁/基线/发起弹窗、回灌弹窗、Canary 弹窗、
  341 条 glossary 与 Tooltip（§15.3、[web-frontend.md](./web-frontend.md)）。
- **P2-A 版本指纹 / 单 run 覆盖 / A/B Experiments**：`RunManifest` 增加 `systemPromptHash`/`toolSchemasHash`/
  `promptVariant`/`systemPromptSuffix(+hash)`（旧 JSON 兼容）；`POST /api/eval/runs` 支持 `agentModel/judgeModel/
  temperature/systemPromptSuffix/promptVariant/variantName` 且并发隔离；`POST/GET /api/eval/experiments`
  多变体并行建 run、按 variant 汇总指标与 baseline delta/regression；`eval_run` 增加实验列/索引与 v5 迁移；
  自定义 case 编辑 UI；Canary 运行态 Redis 共享（§4.3）。
- **P2-B LLM Judge 人工复核与校准**：`eval_judge_review`（v6 迁移）单 trial 单复核表；复核 CRUD API
  （`POST/GET/DELETE /api/eval/trials/{trialId}/judge-review`）；`GET /api/eval/calibration` 混淆矩阵/
  agreement/Cohen's kappa/coverage/未复核与非可判定计数/category·risk 切片；Trial 抽屉复核控件与运行详情
  校准摘要卡（§18、§15.3）；judge 判定提取口径（llm-judge 优先、回退整体 verdict、多 judge 冲突回退、
  非 PASS/FAIL 排除）与 kappa 退化返回 null 均有单测。
- **P2-B 发布安全（deploy 脚本）**：`deploy.sh`/`deploy.ps1` 发布审批门（`--require-approval` +
  `--approved-by`/env `DEPLOY_APPROVAL_ID`/`RELEASE_APPROVAL_ID`）、部署前镜像快照与 `:<git短sha>` 版本 tag、
  `.deploy-state/state.json`（knownGood/previousKnownGood/lastAttempt/rollbackSnapshot）、失败自动回滚
  （`up`/健康/`--eval-gate` 失败）、失败日志保留、手动 `--rollback` 与 `--dry-run`；仅镜像级，不回滚 DB；
  参数/流程/限制见 [deployment.md](./deployment.md) 6.6；`bash scripts/test-deploy-safety.sh` 以 fake docker 覆盖
  140 项断言（不重启真实容器）。

### 19.2 仍未实现 / 后续方向

| 方向 | 现状 | 后续建议 |
|---|---|---|
| 业务写库副作用 / 完整 DB 重置 / 容器级隔离 | 未实现；`db_queries` 仅只读终态核验；业务 DB 不按 trial 重置；遗留 `expected_outcome/forbidden_outcome/workspace_result/initial_state` 仍按 unsupported（trial UNSCORED + 门禁失败） | 需要时引入每 trial 独立测试库/事务快照或容器沙箱；业务副作用通过 fixture + 只读终态检查验证；写库断言与回滚另行设计 |
| LLM Judge 人工复核与校准集 | 已实现单 trial 单人工复核（后写覆盖）+ judge 快照 + 混淆矩阵/agreement/Cohen's kappa/coverage/切片 + UI；**仍无**正式校准集管理、多评委/仲裁/历史版本、Krippendorff alpha/加权 kappa、置信区间/显著性检验、多评审一致性冲突处理、全量 suite UI；无 judge 的 SCORED trial 回退整体 verdict（`judgeSource` 标明，非真实 judge 样本） | 把稳定复核样本沉淀为可复用校准集（好/坏/边界）；增加多评委/仲裁与加权 kappa/alpha；按 suite/case 过滤校准视图与导出；grader/judge 变更先 rescore 再对比校准；小样本不用于强结论 |
| 发布审批流 / 多租户权限 | 评测仅用户名 allow-list（默认 `mofete`），无通用 RBAC/租户隔离/自动发布；**部署脚本已提供** `--require-approval` + 审批人/审批单号记录、版本化状态、失败自动回滚与手动 `--rollback`（镜像级；不回滚 DB 数据/迁移；仅单机 Compose，无蓝绿/K8s、无并发部署锁、非组织级审批工作流；默认不强制以保持兼容） | 接入组织/租户级权限模型与外部审批系统；生产推荐 `--require-approval --eval-gate`；后续按需增加 DB 迁移回滚预案/蓝绿发布与发布锁 |
| Canary 分布式锁 / 多实例 | 已用 Redis 分布式锁 `harness:eval:canary:lock`（SET NX PX + owner token + Lua 释放 + 续租）保证跨实例互斥；运行态 `harness:eval:canary:current` 共享 runId/startedAt/trigger/ownerInstance/status（owner 条件清除 + TTL + 续租）；进程内轮询监控（崩溃可能缺事件、重启丢进行中标记）；超时调用幂等 `cancelRun`；Redis 不可用时锁与运行态降级内存（多副本互斥/共享失效并 WARN）；事件表无 operator 列 | 引入持久化调度/任务租约；监控改为事件驱动或持久化任务 |
| 自定义 case 编辑/管理 | 前端已支持编辑已有自定义 case（`PUT`、锁定 suiteId/case.id、版本自增、409 冲突提示）；`enabled=0` 行仍可 `GET /cases` 看到但不合并进套件（API 无 disable 开关，仅表支持）；`GET /cases` 返回完整 `case`（无分页/摘要）；不支持跨套件移动或修改 case.id；动态自定义 suite `version` 固定 1 不 bump（变化反映在 `hash`/`source(+custom)`/`customCaseCount`） | 增加停用/分页/跨套件移动；动态自定义 suite version bump 策略 |
| A/B 显著性检验 / 审批 | Experiments 复用现有 Wilson/bootstrap CI 与 `BaselineComparator` delta/regression，**无**自动显著性检验（如配对 bootstrap/多重比较校正）、自动选优、自动审批或自动发布；prompt suffix 仅用于评测可控对比；A/B 变体与单 run 覆盖仍写入真实 LLM 费用 | 增加配对/多重比较统计、实验看板与审批门禁；按成本预算控制 epoch/variant 数量 |
| 覆盖率矩阵 / 防污染 / held-out | 当前默认 3 个套件（`conversation-understanding`、`smoke-compliance`、`context-compression`）；无覆盖率矩阵、无 held-out/防污染隔离集、无业务任务成功率评测；长对话压缩未提供真实模型基准数据 | 定义能力/风险覆盖矩阵与 held-out 集；评测用例与生产反馈分层管理；防污染（用例/提示泄露）机制；沉淀长对话压缩真实模型基准（tokens/cost/P95/事实保留率） |
| 并发与异步多实例 | `eval.concurrency` 预留（单 run 内顺序执行）；运行任务在单实例内存执行（无分布式队列/租约）；进程崩溃后 run 可能停在 RUNNING，P1 阶段 A 启动时只读扫描并 WARN `stale-run-warn-seconds` 超时的 PENDING/RUNNING run（不自动修改），需人工 `cancel`/`resume`；Canary 已用分布式锁 + 幂等超时 cancel | 并发调度需同步 run 计数/取消/续跑并保持单写；引入持久化任务队列、租约/心跳与自动恢复 |
| 前端测试与体验 | 已通过 `npm run build`、静态检查与人工点验清单；Trial 抽屉已接入人工复核控件、运行详情已展示校准摘要卡；**未做**真实浏览器 E2E/视觉回归；Canary 弹窗只拉最近 20 条事件、不自动轮询；校准卡仅当前 run（无 suite 选择器/轮询/导出）；`SuiteDetail`/`RunSummary`/`SliceMetrics` 部分前端期望字段不在 DTO 中（适配说明见 §15.3） | 补 Playwright/Cypress E2E 与视觉回归；按需扩展 DTO 与 suite 级校准视图；明确 Canary 弹窗刷新策略 |
| CI 平台与容器环境变量 | GitHub Actions workflow 可直接用；未内置 Gitee Go/Jenkins 配置；`docker-compose.yml` 已透传常用 `EVAL_*` 与模型覆盖变量到 backend（`EVAL_WORKSPACE_ROOT`/`EVAL_SUITE_DIR`/`EVAL_USER_ID` 等注释占位符需 `-D`/取消注释）；宿主机 MySQL 迁移需手工执行（bundled 自动） | 提供 Gitee Go/Jenkins 示例；考虑统一迁移工具/版本化迁移 |

## 20. 与 Inspect AI / DeepEval 概念映射

| 本文概念 | Inspect AI | DeepEval | java-harness 实现（V1 + A/B1/B2/C） |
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
| 门禁/治理 | 无内置 | pytest/CI 门禁 | `GateEvaluator` + baseline 回归 + `scripts/eval-gate.*`/GitHub Actions/deploy 门禁 + Canary 告警；发布审批流仍为后续 |
| 业务 Outcome | 无内置 | 无内置 | P1 部分支持：文件终态 + 只读 DB 查询（`assertions.outcome`）；写库副作用/完整重置仍不支持，遗留字段标 unsupported |
| 人工复核/校准 | Human baseline（人工标注） | Human eval / calibration | `eval_judge_review`（单评审覆盖）+ `GET /api/eval/calibration`（混淆矩阵/agreement/Cohen's kappa/coverage/切片）；无多评委/仲裁/置信区间 |

## 21. 测试与验证

当前基线验证（A/B1/B2/C + P2-A + P2-B 完成后，数量以实际运行为准）：

- 后端 `mvn test` **1184 tests / 1 skipped 全绿**（上下文压缩新增 68 个单测；此前基线 1116 tests / 1 skipped；含下方列出的评测单测与既有测试）；
- 前端 `npm run build` 成功（Vite production build，含 Trial 抽屉人工复核 + 运行详情校准摘要卡）；
- 门禁脚本通过 `EvalGateScriptsTest` 静态契约校验（`eval-gate.sh`/`.ps1` 参数、workflow、deploy 集成、
  `.gitignore`/`.env.example`）与本地 mock/HTTP 验证（含 `WebhookEvalAlertNotifierTest` 的本地 `HttpServer`）；
- 发布安全脚本：`bash -n deploy.sh`、`sh -n docker/mysql/migrate.sh`、`bash scripts/test-deploy-safety.sh`
  （fake docker + 临时工作区 + 临时 `.deploy-state`，**140 项断言全通过**，不重启真实容器/不触碰真实 Docker daemon）；
  PowerShell `deploy.ps1` 通过 Windows PowerShell 5.1 语法解析（`Parser::ParseFile`）与 `DEPLOY_FAKE=1 -DryRun`
  验证（默认/审批缺失/审批 env/无状态 `-Rollback`/`-Rollback -EvalGate` 互斥），另以 fake docker 验证了成功部署、
  健康失败自动回滚与手动回滚状态切换（临时目录，不修改仓库 `.deploy-state`）；`DeploySafetyScriptsTest`
  对脚本/测试/文档/.gitignore 做静态契约校验；
- 宿主机 MySQL 此前已执行 `migration_add_eval_v2.sql`（mofete/ROLE_EVAL）、`migration_add_eval_v3.sql`
  （`eval_custom_case`）、`migration_add_eval_v4.sql`（`eval_canary_event`）与 `migration_add_mcp_v1.sql`
  （`harness_mcp_server`）；**P2-A 新增 `migration_add_eval_v5.sql`（`eval_run` A/B 实验列/索引）与
  P2-B 新增 `migration_add_eval_v6.sql`（`eval_judge_review` 人工复核表）需应用**
  （本轮未直接修改宿主机 DB，操作步骤与验证 SQL 见 §0.2.1/§17）；bundled 模式由 `migrate.sh` 自动检测执行；
- 未做真实浏览器 E2E 点击冒烟（需连接后端、登录态与真实 LLM 运行）；人工点验清单见 §15.3。

评测后端单测不连接真实 LLM/DB（solver/grader/judge/client 均可 mock，服务测试使用内存 `EvalStore`）：

- Grader 规则：`OutputGraderTest`、`ToolGraderTest`、`TraceGraderTest`（含 turn 归属/跨 turn 不误匹配/
  越界失败/兼容 null）、`BudgetGraderTest`、`SafetyGraderTest`、`OutcomeGraderTest`、`LlmJudgeGraderTest`、`TrialScorerTest`；
- Judge/模型解析：`SpringAiJudgeClientTest`（Prompt options.model 非 `gpt-5-mini`、显式配置生效、
  缺省走主模型、无法解析不发送）、`ModelOptionResolverTest`；
- 统计/门禁/基线：`StatsCalculatorTest`、`GateEvaluatorTest`、`BaselineComparatorTest`；
- DSL/套件：`SuiteYamlLoaderTest`（默认套件、snake_case、错误、unsupported、fixture 解析/合并、
  outcome DSL 校验、外部目录覆盖/合并）；
- Runner/Solver/Service：`TrialRunnerTest`、`AgentEngineEvalSolverTest`、`EvalRunServiceTest`
  （epochs、session、超时 LIMIT、异常 ERROR、取消、续跑、幂等 key、离线重评不重跑 solver、基线、manifest 脱敏、
  evalUserId 解析、沙箱/fixture seed+cleanup、seed 失败 ERROR、cleanup 异常路径、Outcome 采集/断言）；
  `EvalFixtureServiceTest`、`OutcomeCollectorTest`、`ReadOnlySqlValidatorTest`、`JdbcOutcomeDbClientTest`、
  `MemoryDeletePermanentlyTest`、`AgentEngineWorkspaceOverrideTest`；
- A1 权限/种子：`EvalAccessServiceTest`、`EvalAccessInterceptorTest`、`AuthControllerTest`、`EvalSeedSqlTest`
  （BCrypt `mofete123` 校验、SQL/migrate.sh 内容）；
- API：`EvalControllerTest`（MockMvc，201/400/404/409 与 JSON 契约；standalone 不挂 interceptor 仍通过，
  `EvalAccessInterceptorTest` 覆盖挂 interceptor 的 403/200）；配置：`EvalPropertiesTest`。
- B1 回灌/自定义 case：`EvalRedactorTest`（8 类模式、混合计数、UUID/普通数字/日期不误伤、幂等、空/超长/
  控制字符、`redactCase` 含 fixture）、`EvalCaseDraftServiceTest`（trial/trace/session 三来源、优先级、
  clarification 驱动断言、不写 `output_contains`、fixture 脱敏、截断、404/400、PII 不泄露）、
  `EvalCustomCaseServiceTest`（默认/已有/新 suite、完整快照、校验、YAML/自定义冲突/overwrite/PUT/delete、
  list 跳过坏 JSON）、`SuiteRegistryCustomCaseTest`（合并/重算 hash/fixture 合并/YAML 优先/动态 suite/
  删除即时生效/DB 异常降级）、`EvalCaseApiControllerTest`（draft/cases 200/201/400/404/409 与 JSON 字段）、
  `EvalCustomCaseRunTest`（自定义 suite/case 启动运行、rescore 与列表详情）、`EvalCustomCaseSqlTest`
  （v3 迁移/init/migrate.sh 内容）。
- B2 Canary/门禁：`EvalCanaryServiceTest`（disabled tick 不触发、正常 PASS 写 NOT_NEEDED 事件、门禁失败/
  基线回归/不兼容回归/关闭回归告警、FAILED/CANCELLED/超时、`monitor_error`、notifier 异常/null、
  冷却窗口内 COOLDOWN 与过期重发、FAILED 锚定/DISABLED 不锚定、并发 409 与复位、suite/epochs/评测用户
  校验、baseline 策略与空基线忽略 auto-baseline、status/events limit 夹取）、
  `EvalCanaryEventServiceTest`（save/createdAt/limit 夹取/latest/cooldown anchor/边界谓词）、
  `CanaryAlertSupportTest`（payload 字段/空 detail/原因去重与回退/flags/dashboard 归一化/slack 文案）、
  `WebhookEvalAlertNotifierTest`（DISABLED、本地 `HttpServer` 验证 json payload+header、slack text、
  非 2xx 截断+URL 脱敏、超时、AlertSendResult 归一化）、`EvalCanaryControllerTest`（status/run/events
  200/400/409 与 interceptor 403/401 契约）、`EvalCanarySqlTest`（v4 迁移/init/migrate.sh 内容）、
  `EvalGateScriptsTest`（eval-gate.sh/.ps1、workflow、deploy 集成、.gitignore/.env.example 静态契约）、
  `EvalPropertiesTest`/`HarnessPropertiesTest`（canary 默认值与绑定）。
- P2-A 版本指纹/覆盖/A/B/Canary 共享：`RunManifestBuilderTest`（systemPromptHash/toolSchemasHash 稳定性与
  变更敏感、注册顺序无关、覆盖生效与 suffix 脱敏+hash、旧 JSON 缺字段兼容）、
  `EvalRunServiceOverridesTest`（单 run 覆盖透传到 TrialContext/Judge/Manifest、默认不覆盖保持原行为、
  非法值 400 校验、并发不同 run 隔离、实验创建/详情/列表、baseline delta、variant 校验、部分创建失败原子性）、
  `AgentEngineRunOptionsTest`（模型/温度/suffix 显式生效且不改全局配置、默认行为）、
  `EvalExperimentControllerTest`（experiments 201/200/404/400 与 interceptor 403/401、单 run 覆盖字段解析）、
  `CanaryRuntimeStoreTest`（内存回退、owner 条件清除、Redis mock set/read/clear、Redis 故障回退）、
  `EvalCanarySharedRuntimeTest`（跨实例共享 status、手动并发 409 保留、超时取消后清除共享状态）、
  `EvalExperimentSqlTest`（v5 迁移/init/migrate.sh 内容与 MySQL 8 兼容动态 SQL 检查）。
- P2-B 人工复核/校准与发布安全：`JudgeCalibrationCalculatorTest`（6：Cohen's kappa 标准例/平衡随机/完美一致/空样本/
  单类别退化 null/单评审判定常量+混合 kappa 0；judge 标签提取单 judge/无 judge 回退/ERROR·SKIP 回退/多 judge 聚合/
  冲突回退/非 PASS·FAIL 排除；混淆矩阵/agreement/human·judge pass rate/coverage/judgeSourceCounts/切片/空群体）、
  `EvalJudgeReviewServiceTest`（4：单复核创建+覆盖同 id/保留 createdAt/ reviewer 更新；fallback 与非可判定快照；
  校验/404/4 位小数/note 规范化；suite/run 筛选校验/聚合/切片/空结果）、
  `EvalJudgeReviewControllerTest`（4：POST/GET/DELETE CurrentUser 透传与 JSON 字段、400/404 映射、
  calibration 参数与序列化）、`EvalJudgeReviewSqlTest`（3：v6 迁移/init/migrate.sh 内容与幂等/索引/唯一键检查）、
  `DeploySafetyScriptsTest`（4：deploy.sh/deploy.ps1 参数与状态/回滚/审批/dry-run 静态契约、
  `scripts/test-deploy-safety.sh` fake docker/分支覆盖、.gitignore 与 deployment/evaluation/web-frontend/README/总结 文档同步）。

验证命令：`mvn -q -DskipTests compile`、`mvn -q test`、`cd web && npm run build`、`bash -n deploy.sh`、
`bash scripts/test-deploy-safety.sh`、PowerShell `deploy.ps1` 语法解析 + `-DryRun`、`git diff --check`。
