# 配置参考

`uct8086-ai` 的全部配置项说明。配置位于 `src/main/resources/application.yml`，前缀 `uct8086.ai`。

## 核心配置

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.permission-mode` | `DEFAULT` | 权限模式（服务端按工具 `isReadOnly()` 校验，见下文“权限模式”） |
| `uct8086.ai.max-turns` | `50` | 单次请求最大模型调用轮次（Agent Loop 迭代次数；`<=0` 不限） |
| `uct8086.ai.max-tool-calls` | `100` | 单次请求内实际执行的工具调用总数硬上限（内置+MCP 统一计数；`<=0` 不限） |
| `uct8086.ai.request-max-tokens` | `200000` | 单次请求 token 预算（所有模型调用输入+输出累计；`0` 不限） |
| `uct8086.ai.request-max-cost` | `5.0` | 单次请求费用预算（元/CNY，按输入/输出单价累计；`0` 不限） |
| `uct8086.ai.max-history-messages` | `10` | 注入 Prompt 的历史消息最大条数 |
| `uct8086.ai.mcp-request-timeout-seconds` | `30` | MCP 工具调用超时（秒） |
| `uct8086.ai.retry-enabled` | `true` | 是否对模型 API 可重试错误启用有限重试（指数退避） |
| `uct8086.ai.max-retries` | `3` | 每次模型调用的最大重试次数（不含首次调用；`0` 不重试） |
| `uct8086.ai.retry-delay-ms` | `1000` | 重试初始延迟（毫秒），第 n 次重试为 `delay * 2^n`，封顶 60s |
| `uct8086.ai.tool-retry-enabled` | `true` | 工具级重试总开关（仅只读且无需审批工具的 `TRANSIENT` 失败；与模型 API 重试独立） |
| `uct8086.ai.tool-retry-max-attempts` | `2` | 单个逻辑工具调用的**总物理尝试次数**（含首次；`1`=不重试；夹取到 `1..10`） |
| `uct8086.ai.tool-retry-backoff-ms` | `200` | 工具重试初始退避（毫秒），`base * 2^n`，封顶 `2000ms` |
| `uct8086.ai.file-write-max-bytes` | `1048576` | `write_file` 内容大小上限（字节；append 按“现有大小+新增内容”校验） |
| `uct8086.ai.tool-invocation-journal-enabled` | `true` | 工具调用日志/副作用幂等 journal 开关（`harness_tool_invocation`，best-effort） |
| `uct8086.ai.tool-journal-max-chars` | `2000` | journal 中脱敏截断后的参数 JSON / 结果文本最大字符数 |
| `uct8086.ai.tool-invocation.stale-seconds` | `1800` | RUNNING 行超过该秒数视为僵死，由清理任务恢复为 FAILED（`error_type=INTERNAL`）；不删除审计行 |
| `uct8086.ai.tool-invocation.cleanup-cron` | `0 */10 * * * *` | 僵死 journal 定期清理 Spring 6 位 cron |
| `uct8086.ai.tool-invocation.cleanup-on-startup` | `true` | 应用就绪时执行一次僵死清理（失败/缺表仅 warn，不阻塞启动） |
| `uct8086.ai.tool-invocation.cleanup-batch-size` | `500` | 单轮清理最多处理行数（最多 10 轮） |
| `uct8086.ai.working-directory` | `${user.dir}` | 工作目录 |
| `uct8086.ai.model` | (null) | 模型覆盖 |
| `uct8086.ai.temperature` | `0.7` | 温度参数 |
| `uct8086.ai.system-prompt` | (null) | 自定义系统提示（null = 默认） |

### Agent Loop 硬约束、请求级预算与重试

`AgentEngine` 的同步 `execute` 与流式 `executeStream` 共用同一套 `AgentLoopGuard` 与
`HarnessToolCallingAdvisor` 循环控制，约束在模型调用/工具调用发生前由服务端强制生效：

- **`max-turns`（模型调用轮次）**：单次请求最多允许 `N` 次模型调用。第 N 次模型响应若仍请求工具调用，
  则该轮工具**不执行**且不再调用模型，循环确定性停止；第 N 次响应若为最终文本则正常成功。
  同步返回 `success=false`（`error` 含 `max-turns=N`，`response` 保留已生成文本、`tokenUsage` 保留累计用量）；
  流式先发送结构化 `limit` 事件再发送正常 `done` 事件并正常 `complete`（保留已发送 token 文本、
  `done` 带 `limitReached=true`/`limitType`/`limit`/`error` 与累计用量），不抛 500/不挂起。
- **`max-tool-calls`（工具调用次数）**：所有工具路径（内置 `HarnessTool`、MCP、编排工具）都在
  `TraceContextToolCallback` 统一计数与拦截；计数为工具回调调用次数（含失败/被权限拒绝的调用）。
  达到上限后后续工具返回明确错误且不再执行，循环终止并走上面的 limit 语义（日志 `[AGENT-LIMIT]`）。
  计数语义为**一次逻辑工具回调调用计 1 次**：工具级自动重试在 `DefaultToolExecutionService` 内部完成，
  **不再重复计数、也不会绕过上限**（物理尝试次数由 `tool-retry-max-attempts` 有界限制，默认 2、上限 10）。
- **请求级 token / 费用预算**：按单次请求累计每一轮模型调用的 usage（流式按每轮聚合结果累计，
  多轮工具循环不再只记最后一轮）；provider 缺失 usage 时沿用现有估算兜底（输入按 system prompt +
  resolvedQuery 估算、输出按本轮文本 `max(1, chars/2)` 估算）。累计 token 或费用超过预算后立即停止
  后续模型/工具调用并走 limit 语义，已生成内容与已累计 usage/cost 保留；`CostTracker` 每个请求只记一次
  （同步/流式/limit/cancel 路径均由单次终结保证），费用按 `input-price-per-m`/`output-price-per-m` 计算。
- **可观测**：limit 时同步/流式都会打 `[AGENT-LIMIT]` 日志，含 `userId`/`sessionId`/`limit`/`type`
  （`MAX_TURNS`/`MAX_TOOL_CALLS`/`REQUEST_TOKENS`/`REQUEST_COST`）；trace 记录 `llm_call` 与
  `request.complete`（status=`error`，attributes 带 `limitReached=true`、`limitType`、`limit`）。
- **重试（`retry-enabled`/`max-retries`/`retry-delay-ms`）**：仅对模型 API 可重试错误（HTTP 408/429/5xx、
  超时、连接重置/拒绝/关闭等）重试；同步按轮重试，流式仅在当前轮尚未输出任何 chunk 前重试（一旦开始输出
  不重试，避免重复内容）；取消（含重试退避期间）不重试。非可重试业务错误直接失败。
  注意：工具级重试使用独立的 `tool-retry-*` 配置，二者不要混用。
- **并行工具执行**：当前版本工具调用按模型返回顺序**串行执行**（保持结果顺序、trace 上下文、取消与错误
  语义确定性）。原 `parallel-tool-execution` 配置从未被生产代码消费，已移除，不再保留“看起来生效”的开关。
- **上下文压缩**：已实现（`uct8086.ai.context-compression.*`，见下文「会话上下文压缩」与
  [context-compression.md](./context-compression.md)）；`max-history-messages` 保留兼容：
  压缩关闭/无摘要/失败回退时仍按最近 10 条注入，启用且有摘要时按 token 预算 + 摘要 + 最近 K 条组装。

### 权限模式（READ_ONLY 服务端闭环）

`DefaultPermissionChecker` 在 `READ_ONLY` 模式下只依据**服务端工具元数据**判断，不读取模型参数
（`__read_only` 等入参一律忽略）：

| 模式 | 行为 |
|------|------|
| `DEFAULT` | 危险命令/路径规则拦截；其余工具返回 `askUser`：带审批元数据的非只读工具（`bash`、`write_file`、MCP/未知非只读回调等）在流式对话中暂停并等待用户审批（拒绝/超时/取消均不执行），同步接口默认拒绝；只读工具免审批；`__read_only` 无法绕过 |
| `AUTO` | 全部放行 |
| `PLAN_MODE` | 全部拒绝（只读工具也拒绝） |
| `READ_ONLY` | 仅 `isReadOnly()==true` 的工具放行；内置 `bash`/`write_file`/`memory_save`/`memory_forget`/`agent`/`send_message`/`task_stop` 等均拒绝（即使 `bash` 命令是 `ls`，按工具属性 `bash` 非只读拒绝）；MCP 与未知工具无法确认只读，保守拒绝 |

MCP/外部 `ToolCallback` 经 `PermissionAwareToolCallback` 走同一权限检查，固定按 `readOnly=false` 保守处理；
内置工具经 `DefaultToolExecutionService` 传入其 `HarnessTool.isReadOnly()`。

### 写操作交互审批（DEFAULT 模式）

- **审批判定**：由服务端工具元数据 `HarnessTool.requiresApproval()` 决定，默认 `!isReadOnly()`。因此
  `bash`、`write_file`、MCP/未知非只读回调都需要审批；`read_file`/`glob`/`grep`/`memory_search`/技能/知识库读取工具
  只读，免审批；内部写工具（如 `memory_save`/`memory_forget`）以及编排类写工具当前**未做豁免**，同样走审批
  （保守策略；如需豁免需在对应工具类显式覆盖 `requiresApproval()` 返回 `false` 并同步更新文档）。
  判定不看模型参数（`__read_only` 等一律忽略），`PLAN_MODE`/`READ_ONLY` 直接拒绝，`AUTO` 不审批。
- **流式对话**：执行需要审批的工具前，后端生成 `approvalId`（UUID），发送 SSE `approval_required` 事件
  （`approvalId/toolName/category/arguments/timeoutSeconds/message/sessionId/requestedAt`；`arguments` 经
  `ApprovalArgumentsSanitizer` 脱敏敏感 key（password/token/secret/apiKey/authorization/cookie 等）并截断，
  最多 20 项/单项 300 字符/总计 2000 字符），然后阻塞等待（同一 run 内串行等待，不阻塞 Reactor 事件循环）。
  用户通过 `POST /api/chat/approvals/{approvalId}`（body `{"decision":"approve"|"deny"}`，需登录）决策：
  - 仅审批所属 `userId` 可处理（跨用户 403）；未知/已过期 404；已终结/重复决策 409（一次性幂等）；
    非法 decision 400。
  - 批准后执行工具并继续循环；拒绝返回 `ToolResult.error("用户拒绝执行工具 ...")`；超时视为拒绝并返回
    `ToolResult.error("审批超时（N 秒），已拒绝...")`；运行取消/停止（`/api/chat/stream/stop`、SSE 断开、
    切换/新 run 覆盖）会立即取消等待并返回「审批已取消」，不执行工具。
  - 后端在状态终结后发送 SSE `approval_resolved`（`approvalId/toolName/status`，status 为
    `APPROVED/DENIED/TIMEOUT/CANCELLED`）。
- **同步接口**（`/api/chat`、`/api/chat-with-context`）：无交互审批通道，**默认拒绝**需要审批的工具并返回
  明确错误提示模型继续/终止；只有显式配置 `uct8086.ai.approval.sync-auto-approve=true` 才自动批准（不推荐）。
- **预算/计数不绕过**：`max-turns`/`max-tool-calls`/token/cost 预算在工具回调前由 P0-1 的 `TraceContextToolCallback`
  /`AgentLoopGuard` 统一计数；等待审批期间不产生额外模型/工具调用，审批被拒也照常计入工具调用次数。
- **并发与清理**：`ToolApprovalService` 以内存注册表保存 `PENDING/APPROVED/DENIED/TIMEOUT/CANCELLED` 状态；
  并发 pending 上限由 `max-pending` 控制（超限 fail-closed 拒绝）；请求等待的 `finally` 移除登记，
  `await` 循环检测取消并以超时时间兜底，另对超过 `timeout+60s` 的孤儿登记做惰性清理。
- **可观测**：日志 `[TOOL-APPROVAL]` 记录 approvalId/tool/category/user/session/status（不打印原始 arguments）；
  trace 记录 stage `approval`、name `request`（status `pending`）与 `decision`
  （status `approved/denied/timeout/cancelled`，attributes 含 approvalId/toolName/category/timeoutSeconds，
  不含敏感参数）；Micrometer 指标 `uct8086.tool.approvals`（tags: tool、decision=requested/approved/
  denied/timeout/cancelled，在工具执行管线统一记录，覆盖流式 `ToolApprovalService` 与同步默认拒绝路径）。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.approval.timeout-seconds` | `60` | 等待用户审批的秒数；超时按拒绝处理（`<=0` 回退 60） |
| `uct8086.ai.approval.sync-auto-approve` | `false` | 同步接口是否自动批准需要审批的工具；默认 false（显式拒绝，fail-closed） |
| `uct8086.ai.approval.max-pending` | `100` | 内存中并发待审批请求硬上限；超出时新请求直接拒绝（fail-closed） |

### Bash 命令沙箱（`bash` 工具）

`BashTool` 通过可插拔 `SandboxCommandRunner` 执行命令（`uct8086.ai.sandbox.mode`）：

- **`process`（默认，兼容本地用法）**：`ProcessSandboxRunner`
  - 工作目录解析为真实路径并锁定：必须存在且为目录；拒绝文件系统根目录、用户 home、Unix 系统目录
    (`/etc`/`/usr`/`/bin`/`/sbin`/`/var`/`/root`/`/tmp` 等) 或 `/proc`/`/sys`/`/dev` 子路径、Windows
    `%SystemRoot%`/`%ProgramFiles%`/`%ProgramData%`；默认工作目录为 `uct8086.ai.working-directory`。
  - 清理继承环境变量：仅传 `sandbox.env-allowlist` 中的 key（默认 `PATH/SYSTEMROOT/COMSPEC/PATHEXT/WINDIR/
    HOME/TEMP/TMP/LANG/LC_ALL/TERM`）+ 必要的 PATH/Windows 基础变量；`JAVA_TOOL_OPTIONS`、云密钥、自定义
    secret 环境变量不会传入。日志不打印 env 值。
  - 以参数数组启动 shell（Windows `cmd.exe /c <command>`，其他 `bash -c <command>`），保留管道/重定向等
    shell 语义；硬超时（默认 120s / 工具 `timeout` 参数）强杀进程树；输出最多 1,048,576 字符，超出截断并
    追加 `...[output truncated at 1048576 bytes]`；保留退出码（非 0 返回 `isError=true` + `metadata.exitCode`）
    与合并 stderr 语义。
  - **安全边界**：这是进程加固（cwd/env/超时/输出/权限 allowlist + 危险命令检查），**不是 OS 级隔离**；
    shell 仍能解释命令字符串，进程仍能访问宿主机文件系统/网络。需要容器级隔离请启用 `docker` 模式。
- **`docker`（可选，容器隔离）**：`DockerSandboxRunner` 通过宿主机 `docker` CLI 执行：
  `docker run --rm --network none --read-only --tmpfs /tmp --cap-drop ALL --security-opt no-new-privileges
  --pids-limit 128 --memory 512m --cpus 1.0 -v <real-workdir>:/workspace -w /workspace <image> sh -lc <cmd>`；
  `network-enabled=true` 去掉 `--network none`，`read-only-rootfs=false` 去掉 `--read-only/--tmpfs`。
  仅挂载经校验的工作目录（绝不挂载宿主机敏感目录或 docker socket），命令在容器 `/workspace` 内执行；
  `docker-timeout-seconds` 为 docker 模式单命令超时上限（同时封顶工具 timeout）。
  - **Docker 不可用/启动失败**：默认 **fail-closed**（返回错误、不执行命令）；只有显式设置
    `fallback-to-process=true` 才降级到加固后的 process 模式（默认不静默降级绕过沙箱）。
  - 需要宿主机/后端容器能访问 Docker daemon（通常挂载 `/var/run/docker.sock`，存在安全风险，见
    [deployment.md](./deployment.md)）；部署环境没有 Docker 时保持 `process` 加固模式，不能宣称已完全容器隔离。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.sandbox.mode` | `process`（`${SANDBOX_MODE:process}`） | `process` 或 `docker` |
| `uct8086.ai.sandbox.docker-image` | `eclipse-temurin:21-jre`（`${SANDBOX_DOCKER_IMAGE:...}`） | docker 模式镜像（需含 POSIX `sh`） |
| `uct8086.ai.sandbox.docker-timeout-seconds` | `120` | docker 模式单命令超时上限（秒） |
| `uct8086.ai.sandbox.network-enabled` | `false` | docker 模式是否允许网络（false = `--network none`） |
| `uct8086.ai.sandbox.read-only-rootfs` | `true` | docker 模式根文件系统只读 + `--tmpfs /tmp` |
| `uct8086.ai.sandbox.memory-limit` | `512m` | docker 模式 `--memory`（空 = 不限制） |
| `uct8086.ai.sandbox.cpus` | `1.0` | docker 模式 `--cpus`（空或 `<=0` = 不限制） |
| `uct8086.ai.sandbox.pids-limit` | `128` | docker 模式 `--pids-limit`（`<=0` = 不限制） |
| `uct8086.ai.sandbox.env-allowlist` | `PATH,SYSTEMROOT,COMSPEC,PATHEXT,WINDIR,HOME,TEMP,TMP,LANG,LC_ALL,TERM` | 环境变量白名单（process：清空后仅传这些；docker：不透传宿主 env，仅将白名单中非 PATH/OS/home/temp 的 key 以 `-e KEY=VALUE` 传入） |
| `uct8086.ai.sandbox.fallback-to-process` | `false`（`${SANDBOX_FALLBACK_TO_PROCESS:false}`） | docker 不可用/启动失败时是否显式降级到 process 模式；默认 fail-closed |
| `uct8086.ai.sandbox.docker-binary` | `docker`（`${SANDBOX_DOCKER_BINARY:docker}`） | docker CLI 可执行文件路径 |

### 文件工具工作目录边界

`read_file`/`write_file`/`glob`/`grep` 统一经 `WorkspacePathGuard` 校验目标路径：

- 工作目录必须已配置、存在且为目录（否则返回明确 `ToolResult.error`，不再静默回退 `.`）。
- 允许工作目录内的相对路径与绝对路径；`..` 不得越过工作目录；绝对路径越界、`../` 越界均拒绝并返回
  `Path escapes working directory`。
- 符号链接（含悬空链接、父目录链接）按真实路径解析，指向工作目录外即拒绝；`glob`/`grep` 不跟随符号链接且
  过滤真实路径越界的结果，`glob` 拒绝含 `..` 或绝对路径的 pattern。
- 写入时自动创建父目录后会再次校验父目录/目标的真实路径（防符号链接替换）；路径校验失败不产生文件。
- 注意：文件工具边界只约束这四个文件工具；`process` 模式的 `bash` 仍受权限/命令 allowlist 约束但可触达宿主机
  文件系统，容器级隔离请使用 `sandbox.mode=docker`。

### 工具错误分类、重试、Schema 校验与调用日志/幂等（P0 batch 2B）

**错误分类（`ToolErrorType`）**：`ToolResult` 新增可选 `error_type` 字段（旧构造/旧 JSON 兼容；旧错误默认
`UNKNOWN`，保守不重试）。`ToolErrorClassifier` 为纯函数分类器，支持从异常类型、错误消息、MCP/HTTP 错误
（如 `429`/`503`/`5xx`、超时、连接重置/拒绝、IO 临时失败）归类，并沿 cause 链查找：

| 类型 | 含义 | 自动重试 |
|------|------|----------|
| `TRANSIENT` | 超时、连接/IO 暂时失败、HTTP 408/429/5xx、限流、MCP 暂时失败、进程超时 | 仅只读且无需审批工具，是 |
| `VALIDATION` | 参数 schema/格式/必填/范围/正则错误 | 否 |
| `PERMISSION_DENIED` | 权限模式拒绝、服务端路径边界、审批拒绝/超时/取消、hook 拒绝 | 否 |
| `NOT_FOUND` | 资源/文件/记忆/资料不存在 | 否 |
| `BUSINESS` | 业务冲突/幂等并发拒绝/此前调用失败等 | 否 |
| `INTERNAL` | 未预期内部错误 | 否 |
| `UNKNOWN` | 无法确认的错误（保守） | 否 |

`HarnessToolCallbackAdapter` 仍返回字符串协议，但错误结果会带
`Error: [errorType=XXX, retryable=true|false] ...`（成功结果输出不变），不改变前端 SSE 协议；`MCP` 回调
（`PermissionAwareToolCallback`）同样在错误文本中附带类型/可重试标记。

**工具级重试语义**：

- 仅 `HarnessTool.isReadOnly()==true` **且** `requiresApproval()==false` 的工具在 `TRANSIENT` 失败时自动重试；
  写工具/副作用工具（`write_file`、`bash`、`memory_save`/`memory_forget`、MCP/未知回调、任何
  `requiresApproval` 工具）**本批一律不自动重试**（即使错误为 `TRANSIENT`）。
- `VALIDATION`/`PERMISSION_DENIED`/`NOT_FOUND`/`BUSINESS`/`INTERNAL`/`UNKNOWN` 不重试；`tool-retry-enabled=false`
  时完全不重试。
- `tool-retry-max-attempts` 是**总尝试次数**（含首次），默认 `2` = 首次 + 1 次重试，夹取 `1..10`；退避
  `tool-retry-backoff-ms * 2^(retryIndex)`，第 1 次重试后等待 `base`，封顶 `2000ms`（可注入 sleeper 单测）。
- 每次物理尝试都会重新执行相同权限检查（与审批链路一致），审批要求不会被重试绕过；审批拒绝/权限拒绝本身
  不重试。取消（`ActiveRun` cancel flag、`ToolExecutionContext` cancel supplier、线程中断）后不继续重试。
- 可观测：日志 `[TOOL-RETRY]`（attempt/maxAttempts/errorType/delayMs，不打印参数）与 `[TOOL-CALL]`
  （tool/status/errorType/attempts/retryable/durationMs）；trace stage `tool_call`（含 `attempts`/`errorType`/
  `retryable`/`sideEffect`，不含敏感参数）；Micrometer 指标：P1 新增 `uct8086.tool.invocations`（tags: tool/
  category/outcome/可选 error_type）、`uct8086.tool.duration`、`uct8086.tool.retries`（tool/result）、
  `uct8086.tool.error_types`（tool/error_type）与审批 `uct8086.tool.approvals`（tool/decision）；P0 旧指标
  `harness.tool.invocations/duration/attempts` 保留兼容。完整清单/标签/PromQL/SQL 报表见
  [observability.md](./observability.md)。

**工具调用日志 / 副作用幂等（`harness_tool_invocation`）**：

- 表由 `docker/postgres/init/03-business-schema.sql` 幂等创建（新数据卷自动执行；已有卷执行 `docker/postgres/migrate.sh`）。字段含：`request_id/run_id/session_id/user_id/tool_call_id/tool_name/category/
  status/error_type/idempotency_key/arguments_hash/arguments_json/result_text/attempts/started_at/finished_at/
  duration_ms`。唯一约束 `uk_tool_invocation_idem (user_id, idempotency_key)`。
- **幂等 key 设计**：`arguments_hash = SHA-256(canonical JSON 参数)`（键排序确定）。副作用工具 key 为
  `idem:` + SHA-256(`userId | runId（缺失用 sessionId）| toolName | argumentsHash | toolCallId?`)；本架构
  Spring AI `ToolCallback` 不暴露模型 toolCallId，因此未显式提供 `toolCallId` 时同一 run 内相同参数的副作用
  调用解析到同一 key（自然去重；如相同文件路径+内容）。只读审计/被拒绝调用使用 `audit:` 前缀 key（无
  `toolCallId` 时带随机 nonce，保证每次审计一行且不占用副作用幂等槽位）。
- **副作用执行前查 journal**：先尝试插入 `RUNNING`（唯一约束抢占）；已有 `SUCCEEDED` → 直接返回缓存结果
  （`metadata.idempotencyReplay=true`）不再执行；`RUNNING` → 拒绝并发重复执行并返回明确 `BUSINESS` 错误；
  `FAILED/CANCELLED/DENIED/REJECTED` → 不自动重试写工具，返回“此前未成功，请发起新的工具调用”错误（新
  run/新 key 才可再次执行）。执行结束按结果更新 `SUCCEEDED/FAILED/CANCELLED`（异常也记 `FAILED`，
  不永久卡 `RUNNING`）。
- **覆盖范围**：内置工具写/读都写入 journal（只读只审计不复用缓存）；MCP/外部 `ToolCallback` 保守按副作用
  工具执行同样 claim/replay；权限拒绝、审批拒绝/超时/取消、schema 校验失败也写入 `DENIED/REJECTED/CANCELLED`
  行。所有 journal 写入 best-effort：表缺失/DB 异常只记 warn，不阻塞主流程（此时副作用幂等退化为不缓存）。
- **脱敏与截断**：参数先用 `ApprovalArgumentsSanitizer`（敏感 key 掩码 `***`）再 JSON 序列化，随后用
  `EvalRedactor` + 环境变量风格 secret 正则（如 `DB_PASSWORD=...`/`API_TOKEN=...`）脱敏；结果文本同样脱敏；
  最终按 `tool-journal-max-chars` 截断。`arguments_hash` 只存哈希不存明文参数；日志/trace 不打印参数。
- **边界声明**：本批只实现调用日志 + 副作用幂等 + 原子写（审计/断点基础）；**尚未实现完整 Agent Loop
  checkpoint / 跨步骤自动回滚或 Bash/MCP 自动补偿**（留待 P1）。

**僵死 RUNNING 清理（P1 阶段 A）**：

- 定时（`tool-invocation.cleanup-cron`，默认每 10 分钟）与启动后（`ApplicationReadyEvent`，
  `cleanup-on-startup=true`）调用 `ToolInvocationJournalService.cleanupStaleInvocations()`：
  `status=RUNNING` 且 `started_at < now - stale-seconds` 的行按 id 条件更新为
  `FAILED` + `error_type=INTERNAL`，写入 `finished_at`/`duration_ms` 并在 `result_text` 为空时写入
  `stale RUNNING invocation recovered as FAILED by cleanup...`；**不删除任何审计行**，仅记录计数与 ids。
  更新 SQL 带 `AND status='RUNNING'`，不会覆盖并发完成的 SUCCEEDED 行。表缺失/DB 异常只 warn 返回 0。
- 幂等语义保持：僵死行变 FAILED 后，同 key 重试按 P0 规则被拒绝（`PREVIOUS_FAILED`，写工具不自动重试）；
  新请求 `runId` 不同会生成新 `idem:` key，不受旧行影响。无需新增迁移/索引（已有
  `idx_tool_invocation_status_time(status, started_at)`）。
- 可观测：清理日志 `[TOOL-JOURNAL] stale RUNNING cleanup recovered count=... ids=...`；Micrometer 指标
  `uct8086.tool.invocation.stale_cleaned`（tags: `result=ok|error`；`ok` 按恢复行数累加，`error` 为失败次数）。

**工具参数 JSON Schema 与业务校验**：

- `HarnessTool.inputSchema()` 可选声明严格 JSON Schema；`HarnessToolCallbackAdapter` 生成的模型工具定义
  直接使用该 schema（不再对已声明工具一律 `additionalProperties:true`），未声明 schema 的编排/自定义/MCP
  工具仍保留宽松兼容；MCP 自带 schema 不变。
- 已覆盖严格 schema（`additionalProperties:false`）：`bash`、`read_file`、`write_file`、`glob`、`grep`、
  `memory_save`、`memory_search`、`memory_forget`、`skill_load`、`skill_search`、`knowledge_search`、
  `knowledge_read`、`wiki_search`、`wiki_read`（`required`/`type`/`enum`/取值范围/搜索 topK 上限等）。
- 执行前（`DefaultToolExecutionService`）用 `ToolSchemaValidator` 基于同一 schema 校验入参：缺必填、类型
  错误、未知字段（`additionalProperties:false`）、越界值、枚举外值、`anyOf` 二选一（如 `memory_forget` 的
  `id|fact`、`knowledge_read` 的 `chunkId|documentId`、`wiki_read` 的 `wikiId|title`）均返回 `VALIDATION`
  错误，**不抛异常、不执行工具**。
- 业务校验：`bash` 拒绝空白 command、NUL 字符、`timeout` 不在 `1..600`（默认 120；实际 cwd 仍由 sandbox
  `SandboxPaths` 锁定允许工作目录）；文件工具路径继续由 `WorkspacePathGuard` 限制（新增控制字符/NUL 拒绝），
  `write_file` 受 `file-write-max-bytes` 限制；`glob`/`grep` 的 `max_results` 范围 `1..5000`、非法 regex/
  越界 pattern 返回明确错误；既有 MemorySanitizer/知识库/技能校验保留。错误信息只包含字段名/约束，不回显
  密码/token 值。

**`write_file` 原子写**：

- 保留 `WorkspacePathGuard` 边界与 create/truncate/append 语义；写入改为同目录临时文件（`.uct8086-*`）→
  全量写入（append 先复制旧文件内容再追加）→ `FileChannel.force(true)` fsync（best-effort）→
  `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`；若平台不支持 `ATOMIC_MOVE`（`AtomicMoveNotSupportedException`）
  降级为同目录普通 `REPLACE_EXISTING` move；任何失败清理临时文件且不破坏原文件；同 JVM 内对同一目标路径加
  轻量锁避免并发 move 竞争。并发写入最终只会留下某一个完整版本，不会出现半截文件/临时文件残留。

## 多 Agent 编排（Orchestration，P1 阶段 A）

编排三原语 `agent` / `send_message` / `task_stop` 的状态与深度约束：

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.orchestration.mode` | `COORDINATOR` | 拓扑模式：`LOCAL` 不注册编排工具；`COORDINATOR` 仅主 Agent 可派发；`SWARM` 子代理可继续派发（仍受深度限制） |
| `uct8086.ai.orchestration.registry-mode` | `auto` | 子代理注册表后端：`auto`（Redis 可达用 Redis，否则 WARN 回退内存）/`redis`/`memory`（进程内，重启即丢） |
| `uct8086.ai.orchestration.max-subagent-depth` | `2` | 递归深度上限：主 Agent=0、直接子代理=1；深度 `d` 的 Agent 仅当 `d < max` 时可继续派发，达到上限时 `agent` 工具返回明确错误且从该 run 的工具列表/system prompt 剔除 |
| `uct8086.ai.orchestration.subagent-ttl-seconds` | `1800` | Redis 中 RUNNING 子代理状态 TTL（心跳续租）；终态按 `subagent-terminal-ttl-seconds` 保留 |
| `uct8086.ai.orchestration.subagent-heartbeat-seconds` | `30` | 本实例拥有的 RUNNING 状态心跳续租周期；claim 锁 TTL 派生为 `min(subagent-ttl-seconds, max(60s, 3 * heartbeat))` |
| `uct8086.ai.orchestration.subagent-terminal-ttl-seconds` | `86400` | 终态（COMPLETED/FAILED/STOPPED）保留时间，足够 `send_message` 后续续聊 |

**Redis 键与多副本语义**（`RedisSubagentRegistry`）：

- `harness:subagent:{userId}:{name}`：JSON 状态（name/role/task 摘要/sessionId/status/depth/parentName/token/
  createdAt/updatedAt/lastResponse）。`harness:subagent:lock:{userId}:{name}`：RUNNING 原子占位
  （`SET lockKey token NX PX lockTtl`）；`harness:subagent:index:{userId}`：诊断用名字 SET。
- 同名 RUNNING 重复 `agent` 调用在创建子代理会话**之前**被拒绝（保持原错误文案）；终态迁移用 Lua 按 token
  条件更新并释放 claim 锁，因此终态后可立即复用同名；旧代 token 的迟到结果/失败/stop 不会覆盖 STOPPED 或新代状态。
- `send_message`：COMPLETED 子代理用共享 sessionId 在本实例调用 `AgentEngine` 续聊（会话/消息在 PostgreSQL，天然跨实例）；
  RUNNING 时若有本实例 future 则快速有界等待，否则轮询共享状态（超时/消失返回明确提示，不会假装存在本地 future）。
- `task_stop`：本地 future 立即 `cancel(true)` + 共享状态条件置 STOPPED（Lua）。其他实例上的运行通过 AgentTool
  节流轮询注册表（默认每 500ms）在引擎检查点（prompt/RAG/tool 回调/模型重试边界）协作取消；协停是协作式的，
  正在进行的单次模型/工具调用可能先完成，随后结果因条件终态被丢弃。心跳发现所有权丢失（被 stop 或被新代覆盖）
  也会取消本地执行句柄。
- **降级风险**：`auto`/`redis` 模式下 Redis 探测失败回退内存（WARN）；运行期 Redis 异常按操作降级到进程内 fallback
  （WARN，不中断工具主流程）。降级期间同名冲突检测与状态仅本实例可见，多副本互斥失效；恢复后同一 token 的
  本地降级终态在读取时优先于 Redis 旧 RUNNING 快照，但过期清理依赖 Redis TTL/锁 TTL 与后续重建。
- **异步语义**：`wait=true` 同步阻塞当前编排 turn（在调用线程/流式 worker 上执行，不新建线程）；`wait=false`
  使用有界守护线程池（core 2 / max 6 / queue 20，满时直接失败并把状态置 FAILED），实例崩溃不保留后台任务，
  注册表 RUNNING 状态由 TTL/心跳过期回收后允许同名重建；内存 fallback 重启即丢状态。

## MCP 服务器配置持久化

MCP 服务器配置（`/api/mcp/servers*`）持久化在 PostgreSQL 表 `harness_mcp_server`（按 `user_id` 隔离），不再读写 `.uct8086/mcp-servers/{userId}.json`，容器重建后配置保留。旧版 JSON 文件（`{workingDirectory}/.uct8086/mcp-servers/{userId}.json`）会在后端启动时只读自动导入：仅当该用户在 DB 中尚无任何 MCP 配置时逐条导入，旧文件保留不删除；若启动时表尚未迁移（PostgreSQL 未执行 `docker/postgres/migrate.sh`），只记录 warn 不阻塞启动，并在首次 `GET /api/mcp/servers` 等读取时重试一次。

MCP 连接失败时，接口/UI 返回的 `error` 与日志 `MCP connection failed (user {}): ... — ...` 会附带底层根因（异常类型 + message，如 `ConnectException: Connection refused`）；`Authorization`/Bearer token、URL 凭据与查询串中的 token 等敏感信息会被脱敏。迁移脚本见 [deployment.md](./deployment.md) 第 6 节（`docker/postgres/init/03-business-schema.sql` / `docker/postgres/migrate.sh`）。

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

## 会话上下文压缩（Context Compression / Rolling Summary）

原始 `harness_message` 仍是事实源；摘要存 `harness_session_summary`（旧版本保留可回放/重建）。
摘要前有确定性的工具结果前置层（`role=TOOL` 较早结果清理/折叠，预留最近 K/当前 query/system/state，
原始消息不改；低于阈值不改写历史；异常 fail-open）。完整设计（含五层治理对照）、schema、校验/降级、API
与评测见 [context-compression.md](./context-compression.md)。

**触发公式（确定性近似 TokenEstimator）**：

```text
triggerTokens = floor((context-window-tokens - reserve-output-tokens) * trigger-ratio)
estimatedContextTokens =
    estimate(systemPrompt) + estimate(current resolved query)
  + (旧摘要 ? summary.tokenCount : 0)
  + Σ (4 + estimate(raw message content))   // 所有未归档原始消息（id > checkpoint，受 history-scan 上限约束）
```

CJK 约 1.5 字符/token，其他字符约 4 字符/token；每条消息 +4 token 角色开销。
前置层触发：`preLayerTriggerTokens = floor(triggerTokens * pre-layer-trigger-ratio)`，比较确定性历史 token
（旧摘要 + 未归档消息，不含当前 query/system/RAG/记忆），超过时批量清理/折叠较早工具结果；随后再按上方公式
（以前置层后消息重新估算）决定是否触发摘要 LLM。
当 `estimatedContextTokens > triggerTokens` 且存在超出最近 `keep-recent-messages` 条的未归档旧消息时，
获取 session 锁并压缩最老一段（最多 `max-compress-rounds` 轮），每段至少 `min-archive-messages` 条、
送摘要 LLM 的总字符受 `max-input-chars` 限制；保留最近 K 条原始消息不归档。摘要只覆盖已归档段，
system prompt/权限/安全规则/工具技能描述与结构化 `ConversationState` 不压缩。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.context-compression.enabled` | `true` | 总开关；false 完全保持既有 `max-history-messages=10` 行为（`${CONTEXT_COMPRESSION_ENABLED:true}`） |
| `uct8086.ai.context-compression.model` | `deepseek-flash` | 摘要快速模型（显式 options，temperature=0）；空/解析为 `gpt-5-mini` 或主慢模型时拒绝压缩（`failed/model_unresolved`），不回退（`${CONTEXT_COMPRESSION_MODEL:deepseek-flash}`） |
| `uct8086.ai.context-compression.context-window-tokens` | `64000` | 触发公式上下文窗口（`${CONTEXT_COMPRESSION_CONTEXT_WINDOW_TOKENS:64000}`） |
| `uct8086.ai.context-compression.trigger-ratio` | `0.7` | 触发比例（`0 < r <= 1`，非法按 0.7；`${CONTEXT_COMPRESSION_TRIGGER_RATIO:0.7}`） |
| `uct8086.ai.context-compression.reserve-output-tokens` | `2048` | 预留输出 token，先于比例扣除 |
| `uct8086.ai.context-compression.keep-recent-messages` | `8` | 最近保留原始消息条数（消息数，非轮数；永不归档） |
| `uct8086.ai.context-compression.summary-max-tokens` | `1024` | 摘要 LLM 最大输出 token（上限 4096） |
| `uct8086.ai.context-compression.summary-max-chars` | `3000` | 渲染/注入 `Conversation Summary` 区块最大字符数 |
| `uct8086.ai.context-compression.timeout-ms` | `8000` | 摘要 LLM 超时（毫秒），超时降级不阻塞聊天 |
| `uct8086.ai.context-compression.max-input-chars` | `12000` | 归档消息送模型的总字符上限（按消息数均分，≥200 字符/条） |
| `uct8086.ai.context-compression.min-archive-messages` | `2` | 单次归档段最少消息数，不足跳过 |
| `uct8086.ai.context-compression.max-compress-rounds` | `2` | 单次请求最多压缩轮次 |
| `uct8086.ai.context-compression.redact-enabled` | `true` | 归档/旧摘要/state slots/摘要输出过脱敏（保留业务数字）；日志/trace 不打印原文 |
| `uct8086.ai.context-compression.key-fact-validation-enabled` | `true` | 是否校验确定性抽取的关键事实保留 |
| `uct8086.ai.context-compression.key-fact-validation-ratio` | `1.0` | 非关键事实最低保留比例；`NUMBER/DATE/PERMISSION` 始终要求 100% |
| `uct8086.ai.context-compression.max-key-facts` | `40` | 抽取/校验关键事实数量上限 |
| `uct8086.ai.context-compression.lock-seconds` | `30` | session 摘要锁 TTL（Redis SET NX PX；Redis 不可用降级本地锁） |
| `uct8086.ai.context-compression.max-pinned-facts` | `20` | 摘要/API `pinnedFacts` 上限（超限 schema 失败） |
| `uct8086.ai.context-compression.max-summary-items` | `20` | 摘要每个列表字段最大项数 |
| `uct8086.ai.context-compression.max-summary-item-chars` | `400` | 摘要每个字符串/列表项最大字符数 |
| `uct8086.ai.context-compression.history-scan-max-messages` | `500` | 每会话读取原始消息安全上限 |
| `uct8086.ai.context-compression.llm-max-retries` | `0` | 摘要 LLM/校验失败重试次数（0=直接回退） |
| `uct8086.ai.context-compression.cost-session` | `context-compression` | CostTracker 伪会话名（计入 `cost_usage`，不占主 Agent Loop 单请求预算） |
| `uct8086.ai.context-compression.prompt-version` | `v1` | Prompt 版本（写入摘要行/trace，便于 A/B 与回放） |
| `uct8086.ai.context-compression.pre-layer-enabled` | `true` | 工具结果前置层开关；false 恢复原摘要/legacy 行为（`${CONTEXT_COMPRESSION_PRE_LAYER_ENABLED:true}`） |
| `uct8086.ai.context-compression.pre-layer-trigger-ratio` | `0.8` | 前置层触发比例（相对 `triggerTokens()`，`0 < r <= 1`，非法按 0.8；`${CONTEXT_COMPRESSION_PRE_LAYER_TRIGGER_RATIO:0.8}`） |
| `uct8086.ai.context-compression.pre-layer-min-tool-chars` | `400` | 可处理工具结果最小字符数（过小保持原样） |
| `uct8086.ai.context-compression.pre-layer-fold-max-chars` | `1200` | 折叠/截断后大工具结果最大字符数（含 head/tail/关键事实/指针） |
| `uct8086.ai.context-compression.pre-layer-clear-window-messages` | `8` | 可归档区最新 N 条消息内工具结果只折叠；更早工具结果替换为清理占位 |
| `uct8086.ai.context-compression.pre-layer-max-preserved-facts` | `8` | 占位/折叠中最多嵌入的确定性关键事实数 |
| `uct8086.ai.context-compression.pre-layer-placeholder-max-chars` | `600` | 清理占位最大字符数（回查指针优先） |

摘要关键事实校验失败/超时/非法 JSON/schema 超限/锁争用/版本冲突/表缺失/DB 异常一律不推进 checkpoint、
不覆盖旧摘要；聊天回退旧摘要或无摘要时的既有历史窗口。API：`GET /api/sessions/{id}/summary`、
`GET /api/sessions/{id}/summaries`、`POST /api/sessions/{id}/summary/rebuild`（登录 + 会话归属校验）。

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
| `uct8086.ai.memory.vector-search-enabled` | `true` | `MemoryService.search` 是否尝试向量召回（失败仍有 PostgreSQL 关键词召回；不影响 `findSimilar` 语义去重/维护候选） |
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

> 记忆向量索引的连接/开关/维度/表名/重试等属于全局向量层配置，见下文「向量索引（PostgreSQL + pgvector 派生）」`uct8086.ai.vector.*`；PostgreSQL `harness_memory` 仍是唯一真相源。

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

知识库使用 PostgreSQL 真相源（`harness_knowledge_document` / `harness_knowledge_chunk`）+ 派生
pgvector 向量表（`harness_vector_index`，`source_type=knowledge_chunk`，不存原文）+ 混合检索（向量 + PostgreSQL pg_trgm GIN/LIKE 稀疏召回 + RRF +
可选 LLM 精排）+ `knowledge_search` / `knowledge_read` 工具。完整说明见 [rag.md](./rag.md)。

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.rag.enabled` | `true` | RAG 注入与 `knowledge_`/`wiki_` 工具总开关 |
| `uct8086.ai.rag.tools-enabled` | `true` | 是否注册 `knowledge_search` / `knowledge_read` 工具 |
| `uct8086.ai.rag.default-visibility` | `shared` | ingest 默认可见性（`shared`/`private`） |
| `uct8086.ai.rag.vector-table` | `knowledge_chunk_vec` | **[DEPRECATED]** 旧知识向量表名；运行时使用 `uct8086.ai.vector.table`（默认 `harness_vector_index`） |
| `uct8086.ai.rag.dimensions` | `1024` | 维度回退值（仅当 `uct8086.ai.vector.dimensions <= 0` 时生效；需与 embedding 模型一致） |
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

## 向量索引（PostgreSQL + pgvector 派生）

**定位**：PostgreSQL（知识文档/分块、Memory 事实/历史、权限/状态等）是唯一业务真相源；PostgreSQL + pgvector
只保存**派生 embedding + 必要过滤/版本字段**（`source_type=knowledge_chunk|memory`、`source_id`、
`document_id/memory_id`、`user_id`、`visibility`、`collection`、`status`、`scope_type/scope_id`、
`category/kind`、`embedding_model`、`dimensions`、`content_hash`、`version`、`metadata` JSONB 快照、时间戳），
**不存原文**。知识库与 Memory 共用表、由 `source_type` 隔离；向量始终回 PostgreSQL 校验/取正文。

`HarnessProperties.Vector`（`HarnessProperties.getVector()`）绑定 `uct8086.ai.vector.*`：

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `uct8086.ai.vector.enabled` | `true` | 总开关；`false` = 不写向量，RAG/Memory 降级为 PostgreSQL pg_trgm/LIKE 词面检索 |
| `uct8086.ai.vector.url` | `${VECTOR_URL:${SPRING_DATASOURCE_URL:jdbc:postgresql://${POSTGRES_HOST:${PGVECTOR_HOST:localhost}}:${POSTGRES_PORT:${PGVECTOR_PORT:5432}}/${POSTGRES_DB:${PGVECTOR_DB:uct8086_ai}}}}` | PostgreSQL JDBC URL；默认复用业务主库 DataSource（同一实例/同库；`PGVECTOR_*` 仅最低优先级兼容回退） |
| `uct8086.ai.vector.username` | `${VECTOR_USER:${SPRING_DATASOURCE_USERNAME:${POSTGRES_USER:${PGVECTOR_USER:postgres}}}}` | PostgreSQL 用户（默认复用主数据源） |
| `uct8086.ai.vector.password` | `${VECTOR_PASSWORD:${SPRING_DATASOURCE_PASSWORD:${POSTGRES_PASSWORD:${PGVECTOR_PASSWORD:}}}}` | PostgreSQL 密码（敏感；默认复用主数据源；无硬编码默认值；兼容 `VECTOR_PASSWORD_FILE`/旧 `PGVECTOR_PASSWORD_FILE`，勿提交 `.env`） |
| `uct8086.ai.vector.schema` | `public` | 派生表 schema（非法标识符告警并回退默认值） |
| `uct8086.ai.vector.table` | `harness_vector_index` | 派生表名；唯一约束 `(source_type, source_id)`，默认自动创建过滤索引 + HNSW cosine 索引 |
| `uct8086.ai.vector.dimensions` | `1024` | 向量维度（须与 embedding 模型一致；bge-m3=1024；<=0 回退 `rag.dimensions`；变更需重建表/索引） |
| `uct8086.ai.vector.embedding-model` | 空（回退 `rag.embedding-model`，默认 `bge-m3`） | 写入/检索/版本判定使用的模型名；旧模型向量被检索 SQL 过滤，需重建 API 重新生成 |
| `uct8086.ai.vector.embedding-enabled` | `true` | 是否调用 embedding provider（false = 不依赖 Ollama，向量层降级） |
| `uct8086.ai.vector.default-top-k` | `20` | 直接调用向量层的默认 topK（RAG/Memory 仍以各自 `recall-top-k`/`search-top-k` 为准） |
| `uct8086.ai.vector.similarity-threshold` | `0.0` | 直接调用向量层的默认相似度阈值（0–1） |
| `uct8086.ai.vector.auto-create-schema` | `true` | 首次使用时幂等执行 `CREATE EXTENSION/TABLE/INDEX IF NOT EXISTS`（失败只 warn 并 fail-open） |
| `uct8086.ai.vector.max-pool-size` | `5` | 保留兼容绑定；向量操作与业务主库共享同一 Hikari 连接池 |
| `uct8086.ai.vector.connection-timeout-ms` | `3000` | 保留兼容绑定；连接超时由主数据源 Hikari 统一管理 |
| `uct8086.ai.vector.retry-count` / `retry-backoff-ms` | `1` / `200` | 回填/重建逐项重试次数（clamp 0..5）与退避（毫秒） |

- **写入/同步**：知识 ingest/reindex/delete 与 Memory save/update/forget/restore/supersede/merge/delete 均同步
  幂等 upsert/按 `source_id` 删除；同 `content_hash + embedding_model + dimensions` 跳过重算（`force=true` 强制）。
- **过滤/隔离**：知识向量下推 `source_type=knowledge_chunk AND status=active AND (visibility='shared' OR user_id=:userId)`
  + `collection/document_id`；Memory 下推 `source_type=memory AND status=active AND user_id=:userId AND scope`；结果再回 PostgreSQL 校验。
- **重建/回填**：`POST /api/knowledge/vectors/rebuild`（`{collection?, dryRun?, force?}`）与
  `POST /api/memory/vectors/rebuild`（`{dryRun?, force?}`），幂等、逐项重试/失败隔离；`dryRun=true` 只扫描不写。
- **降级/观测**：disabled / 无 embedding provider / PG 不可用 / 表缺失 / 维度不匹配均 fail-open（检索返回空并走稀疏/关键词召回；ingest 向量失败按既有语义标记 `failed` 可 reindex），日志 `[VECTOR-INDEX]`/`[VECTOR-REBUILD]`，trace `vector_index`/`vector_rebuild`，指标见 rag.md §10.4；不打印原文/secret/embedding。
- **建表 SQL/迁移/回滚**：`docker/postgres/init/02-vector-index.sql`；已有数据卷执行方法、旧向量复制/保留/回填/回滚步骤见 [deployment.md](./deployment.md) §6.1/§6.3。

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
| `uct8086.ai.eval.stale-run-warn-seconds` | `3600` | 启动时扫描超过该秒数仍为 PENDING/RUNNING 的 run 仅打 WARN（只读，不自动取消/修改；用 cancel/resume 运维处理） |
| `uct8086.ai.eval.draft-max-turns` | `10` | B1 草稿生成保留的最近 USER turn 数（超出丢弃并标记 `source.truncated`） |
| `uct8086.ai.eval.draft-max-turn-chars` | `4000` | B1 草稿单条脱敏 turn 最大字符数（超出简单截断） |
| `uct8086.ai.eval.draft-max-total-chars` | `12000` | B1 草稿全部 turn 总字符上限（超出截断） |
| `uct8086.ai.eval.canary.enabled` | `false` | B2 定时 synthetic canary 开关（`EVAL_CANARY_ENABLED`）；手动 `POST /api/eval/canary/run` 不受影响 |
| `uct8086.ai.eval.canary.cron` | `0 0 */6 * * *` | Spring 6 位 cron（`EVAL_CANARY_CRON`） |
| `uct8086.ai.eval.canary.suite-id` | `smoke-compliance` | canary 套件 id（`EVAL_CANARY_SUITE`；必须存在于 `SuiteRegistry`） |
| `uct8086.ai.eval.canary.epochs` | `1` | canary epochs（`EVAL_CANARY_EPOCHS`；校验 1..`max-epochs`） |
| `uct8086.ai.eval.canary.name-prefix` | `[CANARY]` | run 名前缀（`EVAL_CANARY_NAME_PREFIX`），最终名 `<prefix> <suiteId> <UTC ISO>` |
| `uct8086.ai.eval.canary.poll-interval-ms` | `3000` | 监控轮询间隔（毫秒；`EVAL_CANARY_POLL_INTERVAL_MS`） |
| `uct8086.ai.eval.canary.timeout-ms` | `1800000` | 监控总超时（毫秒，默认 30 分钟；超时调用幂等 `cancelRun` 并告警 `canary_timeout`，取消成功刷新为 CANCELLED 时按 `alert-on-run-error` 附 `run_CANCELLED`；`EVAL_CANARY_TIMEOUT_MS`） |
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

评测专用账号与迁移：`mofete` / 初始密码 `mofete123`（`ROLE_EVAL`，`display_name=评测专用账号`，id=4）由
`docker/postgres/init/04-seed.sql` 幂等 seed（`ON CONFLICT`，不覆盖已有账号密码）；已有 PG 卷执行
`docker/postgres/migrate.sh` 应用最新 schema/seed。`/api/auth/login` 与 `/api/auth/me` 返回 `canEvaluate` 供前端守卫。
B1 自定义/回灌用例表 `eval_custom_case` 由 `docker/postgres/init/03-business-schema.sql` 幂等建表（新卷自动执行；
已有卷 `docker/postgres/migrate.sh` 幂等应用）；B1 脱敏规则集中在 `EvalRedactor` 常量（非配置项），草稿截断/轮次上限见上表 `draft-*` 配置。
B2 Canary 事件表 `eval_canary_event` 由 `docker/postgres/init/03-business-schema.sql` 幂等建表（新卷自动执行；已有卷 `docker/postgres/migrate.sh`）。
P2-A A/B 实验列由 `docker/postgres/init/03-business-schema.sql` 幂等包含（`eval_run.experiment_id/experiment_name/variant_name` + `idx_eval_run_experiment`；新卷自动执行；已有卷 `docker/postgres/migrate.sh`）。本轮无新增配置项；单 run 覆盖与 A/B
variant 覆盖通过 API 请求字段传入，不写入 `HarnessProperties`。
P2-B LLM Judge 人工复核表 `eval_judge_review` 由 `docker/postgres/init/03-business-schema.sql` 幂等建表（新卷自动执行；已有卷 `docker/postgres/migrate.sh`）。P2-B **无新增 `uct8086.ai.eval.*` 配置项**：人工复核/校准接口与 UI 使用现有
评测权限与 `ObjectMapper`/`EvalStore`；发布审批/版本化/自动回滚的环境变量（`DEPLOY_APPROVAL_ID`/
`RELEASE_APPROVAL_ID`/`DEPLOY_STATE_DIR`/`DEPLOY_FAKE` 测试钩子）属于 `deploy.sh`/`deploy.ps1` 脚本而非
Spring 配置，详见 [deployment.md](./deployment.md) 6.6；评测口径见 [evaluation.md](./evaluation.md) §18。
Canary 告警与冷却口径、Webhook payload 及 CI 门禁脚本说明见 [evaluation.md](./evaluation.md) §4；
部署/迁移步骤（PostgreSQL 幂等初始化 + 旧 MySQL→PG 数据迁移/回滚）见 [deployment.md](./deployment.md) 第 6、6.5、6.6 节。

**Canary 多副本锁与超时取消（P1 阶段 A）**：

- 分布式锁：`harness:eval:canary:lock`（`RedisLockService`，`SET NX PX` + owner token；TTL = `timeout-ms + 60s`，
  监控轮询期间按 1/3 TTL 周期 best-effort `renew`；Lua 比较 owner 后释放，非 owner 不会误删）。同一时间仅一个
  实例执行 Canary；手动 `/api/eval/canary/run` 并发返回 409 `Conflict`，定时 tick 跳过。`GET /canary/status`
  的 `running` 在本地监控、共享锁、或共享运行态 `harness:eval:canary:current`（runId/startedAt/trigger/
  ownerInstance/status，owner 条件清除 + TTL）被任意实例持有时为 true，多副本读取一致；Redis 不可用时
  锁与运行态均安全降级本实例内存并 WARN。
- Redis 不可用时锁服务自动降级为进程内锁并 WARN：单实例仍互斥，但**多副本互斥失效**（每个实例可各持本地锁），
  需恢复 Redis 后重新获得跨实例保证；过期锁由 TTL 回收，不会永久僵死。
- 超时取消：轮询达到 `timeout-ms` 仍未终态时调用 `EvalRunService.cancelRun(runId, "canary timeout after ...", null)`；
  `cancelRun` 幂等（run 已 COMPLETED/FAILED/CANCELLED 时原样返回，不抛 Conflict）；取消成功会刷新 run 详情，
  事件/告警保留 `canary_timeout`（始终告警），若刷新后状态为 CANCELLED 且 `alert-on-run-error=true` 则同时含
  `run_CANCELLED`。取消抛异常/NotFound 只 warn，不阻塞超时事件记录与锁释放；每次监控最多记录一条事件
  （`outcomeRecorded` 防重复），锁在 `finally` 释放。
- 可观测：日志 `[EVAL-CANARY]`；Micrometer 指标 `uct8086.eval.canary.runs`（tags: `outcome=passed|failed|
  error|timeout|locked`；`locked` 覆盖本地运行中/分布式锁占用与定时 tick 跳过，`error` 为校验/启动/监控异常）。

**Eval 孤儿 RUNNING 告警（P1 阶段 A）**：`EvalRunService` 启动时（`ApplicationReadyEvent`）只读扫描最近
200 条 run，对超过 `eval.stale-run-warn-seconds` 仍为 PENDING/RUNNING 的记录打 WARN 并打印 ids（不自动改状态，
避免误杀其他实例上仍在执行的任务）；运维通过现有 `POST /api/eval/runs/{id}/cancel` / `resume` 处理。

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
| `pgvector.datasource.url` | `jdbc:postgresql://${PGVECTOR_HOST:localhost}:${PGVECTOR_PORT:5432}/${PGVECTOR_DB:postgres}` | **[兼容保留]** 旧占位符；运行时向量连接使用 `uct8086.ai.vector.url`（同样由 `PGVECTOR_*` 驱动） |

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

Docker Compose 使用单一 `java-harness-postgres` 服务（`pgvector/pgvector:pg16`）：业务真相表与 pgvector 派生索引同库（默认 `uct8086_ai`）；backend 通过 `SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/<POSTGRES_DB>`、`SPRING_DATASOURCE_USERNAME=<POSTGRES_USER>`、`SPRING_DATASOURCE_PASSWORD=<POSTGRES_PASSWORD>` 连接；`.env` 统一使用 `POSTGRES_*`（并提供 `SPRING_DATASOURCE_*` 兼容覆盖）。运行时不再有 MySQL/bundled MySQL 模式；旧 MySQL 仅用于只读备份与数据迁移（`scripts/backup-mysql.sh` + `scripts/migrate-mysql-to-postgres.py`）。完整说明见 [deployment.md](./deployment.md) 第 6 节。

### 连接 / 模型 / 基础

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `POSTGRES_HOST` / `POSTGRES_PORT` | `localhost` / `5432`（本地开发）；Compose 固定服务 `postgres:5432` | PostgreSQL 主机与端口（业务真相表 + pgvector 同实例） |
| `POSTGRES_DB` | `uct8086_ai` | 统一业务库名（业务表 + `harness_vector_index`） |
| `POSTGRES_USER` / `POSTGRES_PASSWORD` | `postgres` / 必填（`.env.example` 示例 `321432`） | PostgreSQL 账号密码（敏感；无硬编码密码，需 env/secret 注入；仅数据卷首次初始化生效） |
| `SPRING_DATASOURCE_URL` / `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | 默认由 `POSTGRES_*` 拼装 | Spring 数据源显式覆盖（Compose 已注入；密码敏感） |
| `POSTGRES_HOST_PORT` | `5433` | Compose 中 PostgreSQL 宿主机映射端口（仅部署脚本/Compose 使用） |
| `REDIS_HOST` / `REDIS_PORT` | `127.0.0.1` / `6379` | Redis 主机与端口 |
| `REDIS_PASSWORD` | 空 | Redis 密码（敏感） |
| `VECTOR_URL` / `VECTOR_USER` / `VECTOR_PASSWORD` | 空（默认复用主数据源） | 可选向量层连接覆盖（通常不需要；`VECTOR_*` 开关/表名/维度保持兼容） |
| `PGVECTOR_HOST/PORT/DB/USER/PASSWORD` | — | 旧 pgvector 环境变量兼容回退（最低优先级；新部署统一用 `POSTGRES_*`/`SPRING_DATASOURCE_*`/`VECTOR_*`） |
| `VECTOR_STORE_ENABLED` | `true` | `uct8086.ai.vector.enabled`：向量索引总开关（false = 仅词面/全文检索） |
| `VECTOR_SCHEMA` / `VECTOR_TABLE` / `VECTOR_DIMENSIONS` | `public` / `harness_vector_index` / `1024` | `uct8086.ai.vector.schema/table/dimensions` |
| `VECTOR_EMBEDDING_ENABLED` / `VECTOR_EMBEDDING_MODEL` | `true` / 空 | `uct8086.ai.vector.embedding-enabled/embedding-model`（模型空 = 回退 rag.embedding-model） |
| `VECTOR_DEFAULT_TOP_K` / `VECTOR_SIMILARITY_THRESHOLD` | `20` / `0.0` | `uct8086.ai.vector.default-top-k/similarity-threshold` |
| `VECTOR_AUTO_CREATE_SCHEMA` | `true` | `uct8086.ai.vector.auto-create-schema` |
| `VECTOR_MAX_POOL_SIZE` / `VECTOR_CONNECTION_TIMEOUT_MS` | `5` / `3000` | `uct8086.ai.vector.max-pool-size/connection-timeout-ms` |
| `VECTOR_RETRY_COUNT` / `VECTOR_RETRY_BACKOFF_MS` | `1` / `200` | `uct8086.ai.vector.retry-count/retry-backoff-ms` |
| `SPRING_AI_OPENAI_API_KEY` | 空（必填） | DeepSeek API Key（敏感） |
| `SPRING_AI_OPENAI_BASE_URL` | `https://api.deepseek.com` | OpenAI 兼容接口地址 |
| `SPRING_AI_MODEL` | `deepseek-v4-pro` | 对话模型 |
| `CONVERSATION_LLM_MODEL` | `deepseek-flash` | 对话理解（query rewrite）快速模型；空 = 回退主模型（`uct8086.ai.conversation.llm-model`） |
| `RAG_RERANK_MODEL` | `deepseek-flash` | RAG 精排快速模型；空 = 回退主模型（`uct8086.ai.rag.rerank-model`） |
| `MEMORY_MERGE_MODEL` | `deepseek-flash` | 记忆语义合并决策 + 用户档案合成快速模型；空 = 回退主模型（`uct8086.ai.memory.semantic-dedupe-model`）；Compose 已透传 |
| `MEMORY_CONSOLIDATION_MODEL` | 空 | 记忆整理（consolidation）模型；空 = 回退主模型（`uct8086.ai.memory.consolidation-model`）；Compose 已透传 |
| `OLLAMA_BASE_URL` | `http://host.docker.internal:11434`（Compose） | 宿主机 Ollama 地址（Embedding；Compose 已透传） |
| `TZ` | `Asia/Shanghai` | 容器/JVM 时区（JVM/容器时区） |
| `LOG_DIR` | `logs`（容器内 `/app/logs`） | 应用日志目录（`logging.file.path` 占位符） |
| `LOG_HOST_DIR` | `./logs` | Docker Compose 宿主机日志目录（仅部署脚本/Compose 使用） |
| `JAVA_OPTS` | `MaxRAMPercentage=75%` 等 | 容器运行时 JVM 参数（Dockerfile/Compose） |
| `PERMISSION_MODE` | `DEFAULT` | 启动默认权限模式（`uct8086.ai.permission-mode`；运行时前端设置可覆盖默认值） |
| `MAX_HISTORY_MESSAGES` | `10` | 注入 Prompt 的历史消息最大条数（`uct8086.ai.max-history-messages`） |

### Agent Loop / 模型重试 / 工具重试 / 审批 / 沙箱 / Journal / 编排（P0/P1 环境变量透传）

| 环境变量 | 默认值 | 对应配置 / 说明 |
|----------|--------|------------------|
| `AGENT_MAX_TURNS` | `50` | `uct8086.ai.max-turns`（`<=0` 不限） |
| `AGENT_MAX_TOOL_CALLS` | `100` | `uct8086.ai.max-tool-calls`（`<=0` 不限） |
| `AGENT_REQUEST_MAX_TOKENS` | `200000` | `uct8086.ai.request-max-tokens`（`0` 不限） |
| `AGENT_REQUEST_MAX_COST` | `5.0` | `uct8086.ai.request-max-cost`（元/CNY；`0` 不限） |
| `MODEL_RETRY_ENABLED` / `MODEL_MAX_RETRIES` / `MODEL_RETRY_DELAY_MS` | `true` / `3` / `1000` | `uct8086.ai.retry-enabled` / `max-retries` / `retry-delay-ms` |
| `TOOL_RETRY_ENABLED` / `TOOL_RETRY_MAX_ATTEMPTS` / `TOOL_RETRY_BACKOFF_MS` | `true` / `2` / `200` | `uct8086.ai.tool-retry-*`（总尝试次数夹取 `1..10`，退避封顶 2000ms） |
| `FILE_WRITE_MAX_BYTES` | `1048576` | `uct8086.ai.file-write-max-bytes` |
| `TOOL_INVOCATION_JOURNAL_ENABLED` / `TOOL_JOURNAL_MAX_CHARS` | `true` / `2000` | `uct8086.ai.tool-invocation-journal-enabled` / `tool-journal-max-chars` |
| `TOOL_INVOCATION_STALE_SECONDS` | `1800` | `uct8086.ai.tool-invocation.stale-seconds` |
| `TOOL_INVOCATION_CLEANUP_CRON` | `0 */10 * * * *` | `uct8086.ai.tool-invocation.cleanup-cron`（Spring 6 位 cron） |
| `TOOL_INVOCATION_CLEANUP_ON_STARTUP` / `TOOL_INVOCATION_CLEANUP_BATCH_SIZE` | `true` / `500` | `uct8086.ai.tool-invocation.cleanup-on-startup` / `cleanup-batch-size` |
| `APPROVAL_TIMEOUT_SECONDS` / `APPROVAL_SYNC_AUTO_APPROVE` / `APPROVAL_MAX_PENDING` | `60` / `false` / `100` | `uct8086.ai.approval.timeout-seconds` / `sync-auto-approve` / `max-pending` |
| `SANDBOX_MODE` / `SANDBOX_DOCKER_IMAGE` / `SANDBOX_DOCKER_BINARY` | `process` / `eclipse-temurin:21-jre` / `docker` | `uct8086.ai.sandbox.mode` / `docker-image` / `docker-binary` |
| `SANDBOX_DOCKER_TIMEOUT_SECONDS` | `120` | `uct8086.ai.sandbox.docker-timeout-seconds` |
| `SANDBOX_NETWORK_ENABLED` / `SANDBOX_READ_ONLY_ROOTFS` | `false` / `true` | `uct8086.ai.sandbox.network-enabled` / `read-only-rootfs` |
| `SANDBOX_MEMORY_LIMIT` / `SANDBOX_CPUS` / `SANDBOX_PIDS_LIMIT` | `512m` / `1.0` / `128` | `uct8086.ai.sandbox.memory-limit` / `cpus` / `pids-limit` |
| `SANDBOX_FALLBACK_TO_PROCESS` | `false` | `uct8086.ai.sandbox.fallback-to-process`（默认 fail-closed） |
| `ORCHESTRATION_MODE` | `COORDINATOR` | `uct8086.ai.orchestration.mode`（`LOCAL`/`COORDINATOR`/`SWARM`） |
| `ORCHESTRATION_REGISTRY_MODE` | `auto` | `uct8086.ai.orchestration.registry-mode`（`auto`/`redis`/`memory`） |
| `ORCHESTRATION_MAX_SUBAGENT_DEPTH` | `2` | `uct8086.ai.orchestration.max-subagent-depth` |
| `ORCHESTRATION_SUBAGENT_TTL_SECONDS` / `ORCHESTRATION_SUBAGENT_HEARTBEAT_SECONDS` / `ORCHESTRATION_SUBAGENT_TERMINAL_TTL_SECONDS` | `1800` / `30` / `86400` | `uct8086.ai.orchestration.subagent-ttl-seconds` / `subagent-heartbeat-seconds` / `subagent-terminal-ttl-seconds` |
| `CONTEXT_COMPRESSION_ENABLED` / `CONTEXT_COMPRESSION_MODEL` | `true` / `deepseek-flash` | `uct8086.ai.context-compression.enabled` / `model`（Compose 已透传；模型空/被拒时压缩 `model_unresolved` 降级） |
| `CONTEXT_COMPRESSION_CONTEXT_WINDOW_TOKENS` / `CONTEXT_COMPRESSION_TRIGGER_RATIO` / `CONTEXT_COMPRESSION_RESERVE_OUTPUT_TOKENS` | `64000` / `0.7` / `2048` | 触发公式三参数（`context-window-tokens` / `trigger-ratio` / `reserve-output-tokens`） |
| `CONTEXT_COMPRESSION_KEEP_RECENT_MESSAGES` / `CONTEXT_COMPRESSION_SUMMARY_MAX_TOKENS` / `CONTEXT_COMPRESSION_SUMMARY_MAX_CHARS` | `8` / `1024` / `3000` | 最近保留 K 条原始消息 / 摘要输出 token 上限 / 注入区块字符上限 |
| `CONTEXT_COMPRESSION_TIMEOUT_MS` / `CONTEXT_COMPRESSION_MAX_INPUT_CHARS` / `CONTEXT_COMPRESSION_MIN_ARCHIVE_MESSAGES` / `CONTEXT_COMPRESSION_MAX_COMPRESS_ROUNDS` | `8000` / `12000` / `2` / `2` | 超时/归档输入字符上限/最少归档条数/单请求最大压缩轮次 |
| `CONTEXT_COMPRESSION_REDACT_ENABLED` / `CONTEXT_COMPRESSION_KEY_FACT_VALIDATION_ENABLED` / `CONTEXT_COMPRESSION_KEY_FACT_VALIDATION_RATIO` / `CONTEXT_COMPRESSION_MAX_KEY_FACTS` | `true` / `true` / `1.0` / `40` | 脱敏 / 关键事实校验 / 保留比例 / 关键事实数量上限 |
| `CONTEXT_COMPRESSION_LOCK_SECONDS` / `CONTEXT_COMPRESSION_MAX_PINNED_FACTS` / `CONTEXT_COMPRESSION_MAX_SUMMARY_ITEMS` / `CONTEXT_COMPRESSION_MAX_SUMMARY_ITEM_CHARS` | `30` / `20` / `20` / `400` | 锁 TTL / pinned 上限 / 摘要列表项与单项字符上限 |
| `CONTEXT_COMPRESSION_HISTORY_SCAN_MAX_MESSAGES` / `CONTEXT_COMPRESSION_LLM_MAX_RETRIES` / `CONTEXT_COMPRESSION_PROMPT_VERSION` | `500` / `0` / `v1` | 历史扫描上限 / 失败重试次数 / Prompt 版本（A/B/回放） |
| `CONTEXT_COMPRESSION_PRE_LAYER_ENABLED` / `CONTEXT_COMPRESSION_PRE_LAYER_TRIGGER_RATIO` | `true` / `0.8` | 前置层开关 / 触发比例（**只比较确定性历史 token**） |
| `CONTEXT_COMPRESSION_PRE_LAYER_MIN_TOOL_CHARS` / `CONTEXT_COMPRESSION_PRE_LAYER_FOLD_MAX_CHARS` / `CONTEXT_COMPRESSION_PRE_LAYER_PLACEHOLDER_MAX_CHARS` | `400` / `1200` / `600` | 前置层最小工具字符数 / 折叠后上限 / 清理占位上限 |
| `CONTEXT_COMPRESSION_PRE_LAYER_CLEAR_WINDOW_MESSAGES` / `CONTEXT_COMPRESSION_PRE_LAYER_MAX_PRESERVED_FACTS` | `8` / `8` | 近期区消息数 / 占位保留关键事实上限 |

### 评测 / Canary

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `EVAL_ALLOWED_USERS` | `mofete` | 允许访问 `/api/eval/**` 的用户名（逗号分隔；`uct8086.ai.eval.allowed-usernames`） |
| `EVAL_USERNAME` | `mofete` | 评测专用账号（fixture/trial 执行用户 + CI 门禁登录默认用户名） |
| `EVAL_PASSWORD` | `mofete123`（仅脚本默认） | eval-gate CI/发布门禁脚本登录密码（敏感；建议用 secret/环境变量；上线务必修改） |
| `EVAL_BASE_URL` | `http://localhost:9081/api` | eval-gate 脚本默认 API 基址（`deploy --eval-gate` 亦可用 `--eval-base-url`/`-EvalBaseUrl` 覆盖） |
| `EVAL_JUDGE_MODEL` | `deepseek-flash` | 独立 LLM judge 模型（`uct8086.ai.eval.judge-model`；空 = 回退主模型） |
| `EVAL_KEEP_WORKSPACE` | `false` | trial 结束后是否保留 workspace 沙箱（`uct8086.ai.eval.keep-workspace`） |
| `EVAL_WORKSPACE_ROOT` | 空 | 沙箱根目录（`uct8086.ai.eval.workspace-root`；**`application.yml` 中为注释占位符**，需取消注释或 `-Duct8086.ai.eval.workspace-root=...`） |
| `EVAL_SUITE_DIR` | 空 | 外部套件目录（`uct8086.ai.eval.suite-dir`；**注释占位符**，需取消注释或 `-D`） |
| `EVAL_USER_ID` | 空 | 旧版评测专用用户 ID（`uct8086.ai.eval.eval-user-id`；**注释占位符**；优先使用 `EVAL_USERNAME`） |
| `EVAL_CANARY_*` | 见上表 canary 配置 | `EVAL_CANARY_ENABLED/CRON/SUITE/EPOCHS/NAME_PREFIX/POLL_INTERVAL_MS/TIMEOUT_MS/WEBHOOK_URL/ALERT_FORMAT/ALERT_ON_GATE_FAIL/ALERT_ON_REGRESSION/ALERT_ON_RUN_ERROR/ALERT_COOLDOWN_SECONDS/DASHBOARD_URL` 对应 `uct8086.ai.eval.canary.*` |

### Secret 文件注入（`*_FILE`，可选）

后端通过 Spring Boot `EnvironmentPostProcessor`（`SecretFileEnvironmentPostProcessor`，Boot 4 注册键
`org.springframework.boot.EnvironmentPostProcessor`，位于 `META-INF/spring.factories`）在启动早期扫描环境变量
中所有以 `_FILE` 结尾的键，读取文件内容并映射为对应配置；**不改变默认的 env 注入方式**，`*_FILE` 未设置或为空
时完全无副作用。

| `*_FILE` 环境变量 | 映射到的配置/属性 | 说明 |
|-------------------|------------------|------|
| `SPRING_DATASOURCE_PASSWORD_FILE` | `spring.datasource.password`（同时写入 `SPRING_DATASOURCE_PASSWORD`） | PostgreSQL 密码文件 |
| `SPRING_DATASOURCE_USERNAME_FILE` / `SPRING_DATASOURCE_URL_FILE` | `spring.datasource.username` / `url` | 可选，非典型 secret |
| `SPRING_DATA_REDIS_PASSWORD_FILE` | `spring.data.redis.password` | Redis 密码文件 |
| `SPRING_AI_OPENAI_API_KEY_FILE` / `OPENAI_API_KEY_FILE` | `spring.ai.openai.api-key` | DeepSeek/OpenAI 兼容 API Key 文件 |
| `POSTGRES_PASSWORD_FILE` / `POSTGRES_USER_FILE` | `POSTGRES_PASSWORD` / `POSTGRES_USER`（application.yml 占位符）；未显式设置对应 env 时也映射 `spring.datasource.password` / `spring.datasource.username` | 对应 `application.yml` 的 `${POSTGRES_PASSWORD:...}` |
| `REDIS_PASSWORD_FILE` / `VECTOR_PASSWORD_FILE` / `VECTOR_USER_FILE` | 对应 `REDIS_PASSWORD` / `VECTOR_PASSWORD` / `VECTOR_USER`（映射 `uct8086.ai.vector.password` / `username`） | `application.yml` 占位符解析 |
| `PGVECTOR_PASSWORD_FILE` / `PGVECTOR_USER_FILE` | 旧 pgvector 兼容别名，映射 `uct8086.ai.vector.password` / `username` | 建议新部署改用 `POSTGRES_*`/`VECTOR_*`；勿提交 `.env` |
| 未知 `*_FILE` | 去掉 `_FILE` 后的字面量属性名（以 `SPRING_` 开头时另映射规范化 kebab 属性，如 `SPRING_FOO_BAR_FILE` → `spring.foo.bar`） | 安全处理，不会抛异常；不会记录值 |

**行为与优先级策略**：

- **优先级**：命令行参数 / JVM `-D` 系统属性 / 显式环境变量 **>** `*_FILE` 文件值 **>** `application.yml` 与默认值。
  文件属性源插入在 `systemEnvironment` 之后，因此显式 `SPRING_DATASOURCE_PASSWORD`、`SPRING_AI_OPENAI_API_KEY`、
  `POSTGRES_PASSWORD` / `SPRING_DATASOURCE_PASSWORD` 等非空环境变量始终覆盖同名 `_FILE`；文件值覆盖 `application.yml` 中的默认值/占位符默认值。
- **读取规则**：UTF-8 读取；`strip()` 去除首尾空白与末尾换行（保留内部换行/内容）；空文件、不存在的文件、
  目录/非普通文件、超过 64 KiB 的文件、无权限/读取异常一律**安全跳过并 warn**（日志只含环境变量名与路径，
  **绝不打印文件内容或 secret 值**）；成功时最多 info 记录加载的 env 名与目标 key。
- **符号链接**：允许指向普通文件的符号链接（Kubernetes Secret 卷挂载文件即符号链接），拒绝目录/非普通文件；
  访问控制依赖容器文件系统权限。
- **测试覆盖**：`SecretFileEnvironmentPostProcessorTest`（常见映射、trim、空/缺失/目录/超大文件、未知变量、
  显式 env 优先级、`ApplicationContextRunner` + Binder 解析）。
- Docker Compose secrets / K8s Secret 示例见 [deployment.md](./deployment.md)「Secret 管理与 `*_FILE`」。

> **容器环境透传注意**：`docker-compose.yml` 的 `backend.environment` 已显式注入 `SPRING_AI_*`、`OLLAMA_BASE_URL`、
> `SPRING_DATASOURCE_*`、`POSTGRES_*`、`REDIS_*`、`VECTOR_*`（旧 `PGVECTOR_*` 仅兼容回退）、`CONVERSATION_LLM_MODEL`、`RAG_RERANK_MODEL`、`MEMORY_MERGE_MODEL`、
> `MEMORY_CONSOLIDATION_MODEL`、`EVAL_ALLOWED_USERS`、`EVAL_USERNAME`、`EVAL_JUDGE_MODEL`、`EVAL_KEEP_WORKSPACE`、
> `EVAL_CANARY_*`，以及上表全部 P0/P1 变量（`SANDBOX_*`、`APPROVAL_*`、`AGENT_*`、`MODEL_*`、`TOOL_RETRY_*`、
> `FILE_WRITE_MAX_BYTES`、`TOOL_INVOCATION_*`、`TOOL_JOURNAL_MAX_CHARS`、`ORCHESTRATION_*`）和可选 `*_FILE` 路径变量
> （默认透传为空值，等价于不启用）。修改 `.env` 后重新 `deploy`/`docker compose up -d` 生效。`.env` 中
> `EVAL_USERNAME`/`EVAL_PASSWORD` 供 `deploy.sh`/`deploy.ps1` 门禁登录读取（`EVAL_BASE_URL` 只从 shell 环境或
> `--eval-base-url`/`-EvalBaseUrl` 读取；`scripts/eval-gate.*` 直接运行时只读进程环境变量，不解析 `.env`）。
> `EVAL_WORKSPACE_ROOT`、`EVAL_SUITE_DIR`、`EVAL_USER_ID` 在 `application.yml` 中为注释占位符，需取消注释或通过
> `JAVA_OPTS -D` 传入；其它记忆开关/阈值（`semantic-dedupe-enabled`、`semantic-dedupe-llm-enabled`、
> `maintenance-semantic-enabled`、`profile-summary-enabled` 等）未单独映射为环境变量，可用 `application.yml`、
> `JAVA_OPTS -Duct8086.ai.memory.*=...` 或 `docker-compose.override.yml` 覆盖；其它额外变量/覆盖仍可在
> `docker-compose.override.yml` 的 `backend.environment` 添加。本机 `mvn spring-boot:run`/IDE 启动可直接读取
> 环境变量。详见 [deployment.md](./deployment.md) 第 4、6.5 节。

容器部署的完整 `.env` 说明见 [deployment.md](./deployment.md)；可观测性指标与报表见 [observability.md](./observability.md)。
