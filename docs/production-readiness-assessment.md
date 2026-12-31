# UCT8086-AI 生产部署评估报告

> 面向公司内部大规模部署的差距分析与优化清单。
> 生成日期：2026-08-13
>
> **文档状态与当前状态注记（P1 阶段 B 更新）**：本文是 **2026-08-13 的阶段性评估快照**，保留原始问题清单、
> 严重度与修复记录作为演进档案；文中「一～七章」的部分「现状/待办」描述已落后于当前代码。截至 P1 阶段 B：
>
> - **认证/授权/多租户**已落地（Spring Security + Cookie Token + RBAC、全链路 `userId` 隔离）；问题 1/2/3/5/6/7/8/9/10/11/12 已在 2026-08-13 修复；状态外置（PostgreSQL `cost_usage`/`harness_memory`、Redis Stream 任务）已落地。
> - **安全执行**：DEFAULT 模式交互式审批（`ToolApprovalService` + SSE `approval_required`/`approval_resolved` + `POST /api/chat/approvals/{id}`，拒绝/超时/取消均不执行，同步接口默认拒绝）已落地；Bash 可插拔沙箱默认 `process` 加固、可选 `docker` 容器隔离（显式启用并需挂载 docker socket，默认 fail-closed）；文件工具 `WorkspacePathGuard`；工具错误分类/只读工具重试/Schema 校验/`harness_tool_invocation` 幂等日志/原子写已落地。**默认仍不是容器隔离**，黑名单仍非 AST 级解析。
> - **Agent Loop 与多 Agent**：`max-turns`/`max-tool-calls`/请求 token 与费用预算、模型 API 重试、请求级预算已落地；编排三原语 + 分布式 `SubagentRegistry`（Redis/内存回退）+ 深度上限 + 协作式跨实例取消已落地（跨实例取消是协作式，不是即时强杀）。
> - **可观测**：Actuator + Prometheus（`/actuator/prometheus`，受登录保护）+ P1 指标 `uct8086.tool.*`/`uct8086.agent.*`/`uct8086.subagent.events`/`uct8086.eval.canary.runs`/`uct8086.tool.invocation.stale_cleaned` + 全流程 Trace（`harness_trace_event`）+ 滚动日志 + `docs/observability.md`（指标/PromQL/PostgreSQL 报表/Trace 排障）已落地；**仍无 OpenTelemetry、Grafana 看板/Alertmanager 规则、K8s 清单**。
> - **Secret 管理**：新增通用 `*_FILE` 文件注入（`SPRING_DATASOURCE_PASSWORD_FILE` 等，显式 env > 文件 > `application.yml`，不打印 secret 值）与 Docker/K8s Secret 用法文档；**仍未集成 Vault/KMS**，默认仍为 env 注入。
> - **迁移**：仍为 PostgreSQL 手工幂等 SQL（`docker/postgres/init/01~04` + `docker/postgres/migrate.sh` 幂等校验）；经评估**本批次不引入 Flyway**（既有库无 baseline、历史迁移含非幂等 `ALTER`，风险高），规范/顺序/后续建议见 [deployment.md](./deployment.md) 第 6.1 节。
> - **仍存在的限制/未做项**：审批状态单实例内存（多副本不共享）；Canary `currentRunId` 单实例、Redis 不可用时锁降级内存（多副本互斥失效）；无自动回滚/完整 checkpoint 补偿；黑名单非 AST 级、无 seccomp/gVisor；真实 LLM 费用需预算约束等。

---

## 一、总体结论

当前项目是一个**单机、无认证、无租户隔离**的开发态应用，距可规模化的内部生产服务存在明确差距。核心问题集中在四个层次：

1. **安全红线**：无认证/授权、无沙箱隔离、无租户隔离。
2. **正确性缺陷**：并发/线程安全问题（含一个"流式切换即触发"的权限绕过漏洞）。
3. **性能与可扩展性**：同步阻塞、状态不共享、无法水平扩展。
4. **可观测性与运维**：无监控指标、无健康检查、无容器化部署。

> 注（P1 阶段 B 现状）：本节「无认证/无租户隔离/无监控/无健康检查/无容器化」均指 2026-08-13 评估时点；
> 当前认证/RBAC/租户隔离、Actuator/Prometheus 指标与健康检查、Docker Compose 部署均已落地，见顶部「当前状态注记」。

---

## 二、并发与线程安全问题清单（代码级确认）

> 以下问题均已通过阅读源码（含 Spring AI 2.0 官方源码反解）逐一确认，按严重度排序。

### 🔴 问题 1：`HarnessToolCallbackAdapter` 的 ThreadLocal —— 流式切换即触发的权限绕过

**位置**：`src/main/java/uct8086/ai/core/engine/HarnessToolCallbackAdapter.java:30`

**现状**：使用 `static ThreadLocal<ToolExecutionContext> contextHolder`，在 `call(String toolInput)` 里读取 context。当 context 为 null 时，静默降级到 `PermissionMode.AUTO` + `workingDirectory=null` 的默认 context。

**证据链**（基于 Spring AI 2.0 官方源码）：

1. 项目只覆写了**单参** `call(String)`，但 Spring AI `DefaultToolCallingManager` 实际调用的是**两参** `call(String, ToolContext)`，接口默认实现兜底转调单参方法。
2. **非流式路径**（当前 `.call()`）：`ToolCallingAdvisor.adviseCall` 是同步 `do-while` 循环，工具执行在同一 HTTP 线程上，ThreadLocal 碰巧可用。
3. **流式路径**（`.stream()`）：`handleToolCallRecursion` 明确 `toolCallFlux.subscribeOn(Schedulers.boundedElastic())`，注释原文 `tool execution is blocking`——工具执行被切到 Reactor 共享线程池，ThreadLocal 中无 context，触发 AUTO 兜底。

**风险**：切换到流式模式（大规模部署的必经之路）时，`bash` 等危险工具**确定性绕过权限检查**，且丢失工作目录隔离。

**修复方案**（推荐，改动最小）：
- 弃用 `static ThreadLocal`，将 context 存入**每次请求新建的 adapter 实例字段**（`buildToolCallbacks()` 每请求调用一次，adapter 天然是请求级单例）。
- 或利用 Spring AI 2.0 官方 `ToolContext` 通道：覆写两参 `call(String, ToolContext)`，在 `AgentEngine` 里通过 `OpenAiChatOptions.toolContext(...)` 透传 context。

### 🔴 问题 2：`ToolExecutionContext` 构造签名不一致

**位置**：`AgentEngine.java:122`（三参）vs `HarnessToolCallbackAdapter.java:78`（四参）

两处构造方式混用（三参 `state=Map.of()` / 四参），语义虽一致但易埋坑。`state` 字段目前完全未被任何工具使用，属设计冗余。

### 🔴 问题 3：权限模式是全局可变状态

**位置**：`src/main/java/uct8086/ai/core/permission/DefaultPermissionChecker.java:34`

`volatile PermissionMode mode` 单例字段。`AgentEngine.executeInternal` 每次请求 `setMode(...)`，`HarnessController.setPermissionMode` 也改同一全局变量。多用户并发时权限模式互相覆盖。

**修复**：权限模式改为请求级/租户级，通过 context 传递，不存单例字段。详见第八节「权限模式来源统一」。

### 🟠 问题 4：黑名单可绕过 + `askUser` 被 auto-approve（P0-2 批次 A 已加固/落地审批）

**位置**：`DefaultPermissionChecker.java:41` + `DefaultToolExecutionService.java:50`

- `DANGEROUS_COMMANDS` 是字符串 `contains` 匹配，可用 `rm -rf /tmp/../..`、`sh -c`、变量拼接等绕过。
- `DEFAULT` 模式对写操作返回 `askUser`，但 `DefaultToolExecutionService` 里是 `// TODO: Add interactive approval callback` + `log.debug("Auto-approving...")`，**所有写操作实际被放行**，权限系统形同虚设。

**修复**：

- `askUser` 已落地真实交互式审批（`ToolApprovalService` + SSE `approval_required`/`approval_resolved` +
  `POST /api/chat/approvals/{approvalId}` + 前端 `AppModal`），DEFAULT 模式下 `bash`/`write_file`/MCP 等非只读
  工具需用户批准，拒绝/超时/取消均返回 `ToolResult.error` 且不执行；同步接口默认拒绝（仅显式
  `approval.sync-auto-approve=true` 自动批准）；`__read_only` 伪造无效。
- Bash 已接入可插拔 `SandboxCommandRunner`：默认 `process` 加固（工作目录锁定、env 白名单、超时/输出截断），
  可选 `docker` 容器隔离（`--network none`/`--read-only`/`--cap-drop ALL`/`--security-opt no-new-privileges`/
  仅挂载工作目录，Docker 不可用默认 fail-closed）；文件工具接入 `WorkspacePathGuard` 防 `../`/绝对路径/符号链接逃逸。
- 仍未做黑名单 AST 级命令解析；默认 process 模式不是容器隔离（需显式启用 docker 模式，并接受挂载
  `/var/run/docker.sock` 的风险）。

### 🟠 问题 5：`CostTracker.totalUsage` 非原子累加

**位置**：`CostTracker.java:36,55`

`volatile TokenUsage totalUsage` + `totalUsage = totalUsage.add(...)` 是 read-modify-write，非原子，高并发下总成本丢失更新。

**修复**：用 `AtomicLong` / `LongAdder` 拆字段，或加锁。

### 🟠 问题 6：`SessionManager.createSession()` 竞态 + 全表 count

**位置**：`SessionManager.java:89`

`sessionRepository.count()` 全表扫描 + `createSession("session-" + count)` 并发下重名。

**修复**：改用 UUID 命名或 DB 自增，去掉 count 全扫。

### 🟠 问题 7：文件并发写无锁（三处）

**位置**：`FileMemoryStore.persist()`、`McpConfigManager.persist()`、`SkillRegistry.persistSkill()`

三者都是 `ConcurrentHashMap`（保护内存）+ 无锁 `Files.writeString` / `mapper.writeValue`（不保护文件），并发写会文件交错损坏，且非原子写（应"临时文件 + rename"）。

### 🟠 问题 8：MCP 同步调用 + 每次 new ObjectMapper

**位置**：`McpClientService.java:103`

`callTool` 每次调用都 `new ObjectMapper()`，高频浪费性能；MCP 客户端同步阻塞，工具回调若阻塞会拖住整个 Agent Loop。

### 🟡 问题 9：`TaskManager` 无界线程池

**位置**：`TaskManager.java:29`

`Executors.newCachedThreadPool()` 线程数无上限，任务量大 OOM。改有界线程池 + 队列 + 拒绝策略。

### 🟡 问题 10：`BashTool` 输出无上限

**位置**：`BashTool.java:58`

`ArrayList<String>` 无限收集输出，大输出命令撑爆内存。需限制输出字节数并截断。

### 🟡 问题 11：`HarnessProperties.workingDirectory` 静态初始化

**位置**：`HarnessProperties.java:47`

`System.getProperty("user.dir")` 字段初始化，容器化部署下工作目录不确定。建议改 null + 运行时解析。

### 🟡 问题 12：DEBUG 日志泄漏敏感信息

**位置**：`application.yml` `logging.level.uct8086.ai: DEBUG`

生产环境 DEBUG 会打印用户 prompt 前 100 字符、工具调用、命令输出。改 INFO。

### 🟡 问题 13：无 Actuator / 健康检查

**位置**：`pom.xml`

无 `spring-boot-starter-actuator`，K8s 无法探活/就绪检查、无指标采集。

---

## 三、安全红线（P0）

> 注（P1 阶段 B 现状）：下表「现状/必做」为 2026-08-13 时点记录；认证/授权（Spring Security + RBAC）、
> 租户隔离（全链路 userId）、成本熔断（PostgreSQL `cost_usage` + Redis breaker）、DEFAULT 交互审批与可插拔沙箱
> （默认 process 加固、docker 需显式启用）已落地；剩余演化项为 AST 级命令解析、seccomp/gVisor、默认容器隔离等。

| 项 | 现状 | 必做 |
|----|------|------|
| 认证/授权 | 无 Spring Security，所有 `/api/**` 裸奔 | 引入 Security + OAuth2/OIDC，对接公司 SSO，RBAC |
| Bash 沙箱 | 已接入可插拔 `SandboxCommandRunner`：默认 process 加固（cwd 锁定/env 白名单/超时/输出截断），可选 docker 容器隔离（默认 fail-closed，不静默降级）；非只读工具 DEFAULT 审批已落地 | 进一步做 AST 级命令解析/seccomp/gVisor；默认部署若未启用 docker 仍为进程加固而非容器隔离 |
| 租户隔离 | 全部全局单例，无 userId 维度 | 全链路加 userId/tenantId，权限模式租户化 |
| 成本滥用 | `session-cost-hard-limit: 0.0`（关闭） | 按租户/用户配额 + 超限熔断 |

---

## 四、性能与可扩展性

> 注（P1 阶段 B 现状）：SSE 流式输出、状态外置（PostgreSQL 成本/记忆/评估、Redis Stream 任务、Redis 子代理注册表）
> 已落地；下述缓存/DB 细节优化与多副本容量规划仍需按实际负载继续演进。

1. **同步阻塞**：`.call()` 长占 HTTP 线程，大并发耗尽线程池 → 改异步/流式（SSE）+ 独立线程池 + 限流背压。
2. **状态不共享**：`CostTracker`（内存）、`FileMemoryStore`（文件）、`TaskManager`（内存）无法水平扩展 → 外置到 Redis/DB。
3. **缓存粗糙**：会话列表全量缓存 + `invalidateListCache` 无 try/catch → 分页/按用户维度 + 容错降级。
4. **数据库**：`LONGTEXT` 存消息、`message_count` 手动 +1 竞态、Hikari 池默认 20、pgvector `topK=3` 每次全量 embedding → 优化。

---

## 五、可观测性与运维

> 注（P1 阶段 B 现状）：Actuator/Prometheus 指标、健康检查、全流程 Trace（`harness_trace_event`）、滚动日志、
> P1 指标（工具/重试/审批/限额/子代理/Canary/僵死清理）与 `*_FILE` Secret 文件注入已落地，详见
> [observability.md](./observability.md) 与 [configuration.md](./configuration.md)。仍无 OpenTelemetry、Grafana 看板、
> Alertmanager 规则、K8s 清单与 Vault/KMS 集成（Canary Webhook 告警已具备）。

1. 无 Micrometer/Prometheus 指标、无 OpenTelemetry 追踪、无 `/actuator/health`。
2. 敏感信息明文（PostgreSQL 密码、pgvector 密码）→ Secret 管理（Vault/K8s Secret）。
3. 无 profile 区分（dev/prod）、无应用 Dockerfile、无 K8s 清单。

---

## 六、落地优先级 Roadmap

> 注（P1 阶段 B 现状）：P0 安全（认证/审批/沙箱基础/租户隔离）、P1 正确性主要项、P2 异步流式与状态外置、
> P3 可观测基础（Actuator/Prometheus/Trace/日志）与 P4 容器化多已落地或部分落地；Flyway 经评估暂不引入
> （见 deployment.md 第 6.1 节），Secret 管理目前为 `*_FILE` + env，Vault/KMS、完整 K8s 清单、自动回滚等仍在后续排期。

| 阶段 | 内容 | 优先级 |
|------|------|--------|
| P0 安全 | 认证/授权、沙箱隔离、租户隔离 | 立即 |
| P1 正确性 | ThreadLocal 修复、权限模式租户化、Flyway 迁移、并发累加/竞态修复 | 上线前 |
| P2 可扩展 | 异步/流式、状态外置、水平扩展 | 规模化前 |
| P3 可观测 | Actuator + Prometheus + 追踪 + 健康检查 | 随 P2 |
| P4 运维/合规 | Docker/K8s、Secret 管理、审计、成本配额 | 持续 |

---

## 七、附：问题清单速查表

| # | 问题 | 严重度 | 类别 | 位置 |
|---|------|--------|------|------|
| 1 | ThreadLocal 流式切换即触发权限绕过 | 🔴 严重 | 安全 | `HarnessToolCallbackAdapter` |
| 2 | context 构造签名不一致 | 🔴 严重 | 正确性 | `AgentEngine` vs Adapter |
| 3 | 权限模式全局可变 | 🔴 严重 | 正确性 | `DefaultPermissionChecker` |
| 4 | 黑名单可绕过 + askUser auto-approve（P0-2 批次 A 已落地交互审批/可插拔沙箱/文件路径边界；剩余 AST/seccomp 等演化见问题 4 修复说明） | 🟠 中等 → 已缓解 | 安全 | `DefaultPermissionChecker`/`DefaultToolExecutionService`/`ToolApprovalService`/`sandbox` |
| 5 | totalUsage 非原子累加 | 🟠 中等 | 正确性 | `CostTracker` |
| 6 | createSession 竞态 + count 全扫 | 🟠 中等 | 正确性 | `SessionManager` |
| 7 | 三处文件并发写无锁 | 🟠 中等 | 正确性 | Memory/MCP/Skill |
| 8 | MCP 同步调用 + 每次 new ObjectMapper | 🟠 中等 | 性能 | `McpClientService` |
| 9 | 无界线程池 | 🟡 轻微 | 性能 | `TaskManager` |
| 10 | Bash 输出无上限 | 🟡 轻微 | 性能 | `BashTool` |
| 11 | workingDirectory 静态初始化 | 🟡 轻微 | 设计 | `HarnessProperties` |
| 12 | DEBUG 日志泄漏敏感信息 | 🟡 轻微 | 安全 | `application.yml` |
| 13 | 无 Actuator/健康检查 | 🟡 轻微 | 可观测 | `pom.xml` |

---

## 八、修复记录（已完成，2026-08-13）

以下 11 项已修复并通过 `mvn -o compile` 编译验证。

| # | 问题 | 修复方式 |
|---|------|---------|
| 1 | ThreadLocal 权限绕过 | 弃用 `static ThreadLocal`，改为构造注入实例字段 `context`；`AgentEngine` 删 `setContext`/`clearContext`/`finally`，改为 `buildToolCallbacks(context)` |
| 2 | context 构造签名不一致 | `ToolExecutionContext` 删除未使用的 `state` 字段 + `withState`/`getState` 死代码 + 四参构造器，只保留三参 `(sessionId, workingDirectory, permissionMode)`；`HarnessToolCallbackAdapter` 里四参 `Map.of()` 调用改三参 |
| 3 | 权限模式全局可变 | `volatile PermissionMode mode` → `AtomicReference<PermissionMode> defaultMode`；`check()` 改为从 `context.permissionMode()` 读取（per-request）；`AgentEngine` 删 `setMode(...)`，改读 `getMode()`；构造注入 `HarnessProperties` 用配置作初始默认值（详见「权限模式来源统一」） |
| 5 | `CostTracker` 非原子累加 | `volatile TokenUsage totalUsage` → `LongAdder totalInputTokens` + `LongAdder totalOutputTokens` + `DoubleAdder totalCostAdder` |
| 6 | `createSession` 竞态 + count 全扫 | `session-<count>` → `session-<UUID 前 8 位>` |
| 7 | 三处文件并发写无锁 | `FileMemoryStore`/`McpConfigManager`/`SkillRegistry` 的 persist 加 `synchronized` + 原子写（`.tmp` 临时文件 + `ATOMIC_MOVE`，回退 `REPLACE_EXISTING`） |
| 8 | MCP 每次 `new ObjectMapper` | 改为共享 `static final OBJECT_MAPPER` |
| 9 | `TaskManager` 无界线程池 | `newCachedThreadPool()` → 有界 `ThreadPoolExecutor(4, 16, 60s, LinkedBlockingQueue(1000))` + daemon 线程 + 拒绝策略记日志 |
| 10 | `BashTool` 输出无上限 | 限制 1MB，超限截断并追加 `...[output truncated at 1048576 bytes]` |
| 11 | `workingDirectory` 静态初始化 | `System.getProperty("user.dir")` 字段初始化 → null + getter 懒解析 |
| 12 | DEBUG 日志泄漏 | `application.yml` 的 `uct8086.ai: DEBUG` → `INFO` |

### 关键组件说明

**`BashTool`（是什么）**：Agent 的「执行 Shell 命令」工具。Agent 在对话中需要运行脚本、构建、测试等时，通过该工具把 `command` 交给可插拔 `SandboxCommandRunner`（默认 `ProcessSandboxRunner`：cwd 锁定/env 白名单/超时/1MB 输出截断/退出码语义；可选 `DockerSandboxRunner`：无网络/只读根文件系统/cap-drop/仅挂载工作目录的容器沙箱）执行，并把输出读回模型。它**非只读、有副作用、能执行任意系统命令**，是项目权限系统（`DefaultPermissionChecker`）与 DEFAULT 交互审批主要拦截的对象；默认 process 模式属进程加固而非容器隔离。

**`CostTracker`（改动意义）**：成本统计器——把每次模型调用的 token 换算成人民币，累计「会话成本」和「全局总成本」，并驱动超预算告警（`checkBudget` 依赖 `totalCost` 判断阈值）。

- **原问题**：`volatile TokenUsage totalUsage` + `totalUsage = totalUsage.add(...)` 是**非原子「读-改-写」**。`volatile` 只保证可见性、不保证原子性，高并发下多线程同时记账会「丢失更新」，总成本越算越少。
- **修复后**：改用 `LongAdder`/`DoubleAdder`，`add()` 原子累加，并发下计数精确。
- **价值**：让「全局成本统计」在多人并发使用时**算得准**，否则 `totalCostWarnThreshold`（总成本预警）形同虚设，可能不知不觉多烧 API 费用。

**`HarnessToolCallbackAdapter`（改动意义）**：这是本次修复中**最关键、最危险的一项**（问题 1）。原实现用 `static ThreadLocal<ToolExecutionContext>` 传上下文，`AgentEngine` 在请求线程 `setContext`、工具回调里 `getContext`。

- **原问题**：ThreadLocal 依赖「set 和 get 在同一线程」。Spring AI 2.0 源码佐证——**非流式** `.call()` 路径工具执行同线程、碰巧可用；但**流式** `.stream()` 路径会把工具执行切到 `Schedulers.boundedElastic()` 线程池（源码注释 `tool execution is blocking`），此时 `contextHolder.get()` 返回 null，触发 `PermissionMode.AUTO` + `workingDirectory=null` 兜底 → **危险命令绕过权限检查**。
- **修复后**：弃用 ThreadLocal，把 `context` 改为**构造注入的实例字段**。因 `buildToolCallbacks()` 每次请求都 new 一批 adapter（每个实例只服务一个请求），context 跟着实例走、与执行线程无关，彻底消除跨线程失效。
- **价值**：为将来切换流式模式扫清一个会引发安全漏洞的定时炸弹。

**`FileMemoryStore`（改动意义）**：记忆功能的文件存储实现，把记忆写到一个 `MEMORY.md`（默认 `<工作目录>/.uct8086/MEMORY.md`）。它是「内存 `ConcurrentHashMap`（快速查询）+ 文件（持久化）」双份存储，`persist()` 在每次增删改记忆时被调用。

- **原问题**：`persist()` 直接 `Files.writeString` 覆盖写，无锁、非原子。多线程同时保存记忆会写交错/损坏，写一半进程崩溃会读到半截内容。
- **修复后**：加 `synchronized`（串行化写）+ 原子写（临时文件 `.tmp` + `ATOMIC_MOVE`，文件系统不支持时回退 `REPLACE_EXISTING`）。
- **架构提醒**：项目的「记忆」用本地文件（`FileMemoryStore`），而「会话/消息」已用 PostgreSQL（`SessionManager` + `SessionRepository`）。文件式记忆在大规模部署时无法水平扩展，是需迁移到 Redis/DB 的点。

**`McpClientService`（改动意义）**：`callTool` 原本每次调用都 `new ObjectMapper()`。

- **原问题**：`ObjectMapper` 是重量级、但线程安全的对象，每次 new 都重复做模块注册/序列化器初始化，纯浪费且增加 GC 压力。
- **修复后**：提取为 `static final OBJECT_MAPPER` 共享实例。属纯性能优化，不改变行为。
- **未处理**：`callTool` 仍是**同步阻塞**调用 MCP 工具，MCP 响应慢会拖住整个 Agent Loop，属更大规模的并发优化，暂未动。

**`SkillRegistry`（改动意义）**：技能注册时 `persistSkill()` 写文件（每个技能一个 `.md` 文件）。

- **原问题**：无锁写文件，与 `FileMemoryStore`/`McpConfigManager` 同属「内存 ConcurrentHashMap + 无锁写文件」模式，存在并发写交错风险。
- **修复后**：加 `synchronized` 串行化。因每个技能写独立文件（非多条目写同一文件），故未做原子 rename，避免过度设计。

**`TaskManager`（改动意义）**：后台任务线程池。

- **原问题**：`Executors.newCachedThreadPool()` 线程数无上限（最大 `Integer.MAX_VALUE`），任务激增时线程爆炸 → 内存耗尽 OOM。
- **修复后**：换成有界 `ThreadPoolExecutor(4, 16, 60s, LinkedBlockingQueue(1000))` + daemon 线程 + 拒绝策略记日志。
- **注意**：当前拒绝策略是「丢弃任务 + 记日志」，队列满时新任务会被直接丢弃（`submit` 抛 `RejectedExecutionException`）。如需「调用方感知重试」或「阻塞等待」，可改用 `CallerRunsPolicy`。

**`HarnessProperties`（改动意义）**：`workingDirectory` 字段。

- **原问题**：字段初始化器 `= System.getProperty("user.dir")` 在 Bean 构造时执行，值被「冻结」在实例化时刻。容器化部署（Docker/K8s）下进程启动工作目录常为 `/` 或不确定目录，导致 Agent 文件操作、`.uct8086/MEMORY.md`、`.uct8086/skills` 写到错误位置。
- **修复后**：字段改 null，getter 懒解析——yml 配了用配置值，没配才运行时取 `user.dir`，保证读到的始终是「当前」工作目录。

**`SessionManager`（改动意义）**：`createSession()` 命名。

- **原问题**：`sessionRepository.count()`（全表扫描）+ `createSession("session-" + count)`，并发下重名、且有性能隐患。
- **修复后**：改为 `session-<UUID 前 8 位>`，去掉 count 全扫、消除竞态。

### 权限模式来源统一（问题 3 修复的完整链路）

修复前权限模式有**两个互相打架的来源**：配置文件 `uct8086.ai.permission-mode` 和运行时 `setMode`（前端设置），且 `AgentEngine` 每次请求都 `setMode(properties.getPermissionMode())`，导致前端设置经常被配置文件默认值覆盖回去。

修复后的链路（前端设置**完全生效且稳定**）：

```
前端 SettingsView
  → PUT /api/permission/mode?mode=xxx
  → HarnessController.setPermissionMode
  → permissionChecker.setMode(mode)          // 写入 AtomicReference<PermissionMode> defaultMode
                                              //（只改默认值，不影响在途请求）
  → AgentEngine 每次请求 permissionChecker.getMode()  // 读当前默认模式（只读，不再写）
  → 构建 ToolExecutionContext（携带该 mode）
  → 工具执行时 check() 从 context.permissionMode() 读取
```

关键变化：

| 维度 | 修复前 | 修复后 |
|------|--------|--------|
| 前端设置是否生效 | 生效但**不可靠**（会被下个请求覆盖） | 生效且**稳定** |
| 设置写入位置 | 全局 `volatile` 字段 | `AtomicReference` 默认模式 |
| 请求是否写全局状态 | 是（`setMode` 覆盖） | 否（只 `getMode` 读） |
| 配置项与运行时关系 | 打架 | 统一：配置作**初始默认值**，运行时设置**优先** |

**结论**：前端权限模式设置代码无需任何改动，修复后才是真正「改一次、一直生效」。运行时前端设置优先于配置文件，配置文件只在启动时作为初始默认值。

---

## 九、遗留项（未处理，需单独排期）

- **问题 4**（安全红线 P0，部分完成）：`askUser` 已落地交互审批、Bash 已接入可插拔沙箱与文件路径防护；剩余演化项为黑名单 AST 级解析、默认启用容器沙箱（需 Docker 环境）与审批状态多实例共享/独立审计表。
- 认证/授权、沙箱隔离、租户隔离、异步流式、状态外置、Actuator 监控等（详见文档第三至五节）。

---

## 十、状态外置改造（已完成，2026-08-14）

针对「第四节 · 性能与可扩展性 · 第 2 点：状态不共享」的落地，将三个内存/文件态组件外置为共享存储：

| 组件 | 改造前 | 改造后 |
|------|--------|--------|
| `CostTracker` | 内存 `ConcurrentHashMap` + `LongAdder`/`DoubleAdder`（重启清零、多实例不共享） | PostgreSQL `cost_usage` 明细表，`record()` 插明细、`getSessionUsage`/`getTotalUsage` 用 SQL `SUM` 聚合 |
| `FileMemoryStore` | 本地文件 `.uct8086/memory/{userId}/MEMORY.md`（多实例不共享） | PostgreSQL `harness_memory` 表（`MySqlMemoryStore` 实现 `MemoryStore` 接口），按用户/分类/关键字查询 |
| `TaskManager` | 内存 `ConcurrentHashMap`（重启丢任务、多实例不共享） | Redis Stream + 消费组（`harness:task:stream` / `harness-task-consumers`），任务状态存 Redis Hash `harness:task:{userId}`，任务体改可序列化 `TaskDefinition` + 注册式 `TaskHandler` |

### 关键设计决策

1. **CostTracker / FileMemoryStore 放 PostgreSQL**：成本与记忆都是「长期持久化 + 跨实例共享 + 可查询追溯」的业务数据，与会话/消息同套路，迁移到 PostgreSQL 最自然。
2. **TaskManager 放 Redis Stream（MQ）而非业务数据库**：任务执行体是 JVM `Callable`，无法序列化进 DB。改为「任务描述（type + payload）」入队，消费者按 `taskType` 分发到注册的 `TaskHandler` 执行，实现 at-least-once 跨实例分发。任务状态存 Redis Hash，重启可恢复、多实例可见。
3. **`FileMemoryStore` 保留但不再注册为 Bean**：移除 `@Component`，避免与 `MySqlMemoryStore` 双实现注入冲突，留作历史参考/本地回退。

### 需要手动执行的 SQL（`spring.sql.init.mode: never`）

新增两张表（已包含在 `docker/postgres/init/03-business-schema.sql`）：

```sql
-- 记忆表
CREATE TABLE IF NOT EXISTS `harness_memory` (
    `id` VARCHAR(64) NOT NULL, `user_id` BIGINT NOT NULL,
    `category` VARCHAR(64) NOT NULL, `content` LONGTEXT NULL,
    `created_at` DATETIME(3) NULL, `updated_at` DATETIME(3) NULL,
    PRIMARY KEY (`id`), KEY `idx_user_id` (`user_id`),
    KEY `idx_user_category` (`user_id`, `category`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 成本明细表
CREATE TABLE IF NOT EXISTS `cost_usage` (
    `id` BIGINT NOT NULL AUTO_INCREMENT, `user_id` BIGINT NOT NULL,
    `session_id` VARCHAR(64) NOT NULL,
    `input_tokens` BIGINT NOT NULL DEFAULT 0, `output_tokens` BIGINT NOT NULL DEFAULT 0,
    `total_tokens` BIGINT NOT NULL DEFAULT 0, `cost` DECIMAL(20,6) NOT NULL DEFAULT 0,
    `created_at` DATETIME(3) NULL,
    PRIMARY KEY (`id`), KEY `idx_user_id` (`user_id`),
    KEY `idx_user_session` (`user_id`, `session_id`), KEY `idx_created_at` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
```

> 注：`TaskManager` 依赖 Redis Stream（`opsForStream()`），需 Redis 5.0+（项目当前 Redis 版本满足）。若 Redis 不可用，任务创建/查询会降级失败——与 `SessionManager` 的 Redis 缓存依赖一致。
