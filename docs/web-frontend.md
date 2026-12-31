# Web 前端

`web/` 目录是 `uct8086-ai-web` 前端项目，基于 **Vue 3 + Vite 5** 构建，作为 java-harness 后端的图形化管理界面。

## 技术栈

| 组件 | 版本 | 说明 |
|------|------|------|
| Vue | ^3.4 | 组合式 API（`<script setup>`），全站统一 Composition API，不使用 Options API |
| Vite | ^5.2 | 开发服务器 + 构建工具 |
| Vue Router | ^4.3 | SPA 路由（保留登录守卫与 redirect 行为） |
| Axios | ^1.6 | HTTP 客户端 |
| marked + DOMPurify | — | Markdown 渲染（`v-html` 前消毒） |

不新增第三方 UI / 字体 / 图标库；所有字体、纹理、图标均为本地字体栈与纯 CSS / 文本符号，离线内网可用。

## 设计系统（`src/assets/styles.css`）

全站统一采用 **“Archive / Signal Console” editorial-tech** 视觉方向：深墨色侧栏 + 暖纸色主画布，深青 / 琥珀双强调色，衬线展示标题 + 等宽元数据标签 + 清晰无衬线正文，配合细点阵 / 网格 CSS 纹理、编号 / 印章式索引与克制的进入动效。知识库原有的 archive 风格已推广到全部页面。

### Tokens（CSS 变量）

- **颜色**：`--ink` / `--ink-soft` / `--ink-raised` / `--ink-text` / `--ink-muted`（深墨侧栏）；`--paper` / `--paper-deep` / `--panel` / `--panel-soft`（暖纸与面板）；`--border` / `--border-strong` / `--border-soft`；`--text` / `--text-muted` / `--text-faint`；`--primary`（深青）/ `--primary-hover` / `--primary-soft` / `--primary-line`；`--accent`（琥珀）/ `--accent-hover` / `--accent-soft` / `--accent-line`；`--success` / `--warning` / `--danger` / `--info` 及对应 `*-soft` / `*-line`；`--code-bg` / `--code-text`。
- **兼容旧变量**：保留 `--bg`、`--bg-soft`、`--panel`、`--panel-soft`、`--border`、`--text`、`--text-muted`、`--primary`、`--primary-hover`、`--primary-soft`、`--success`、`--warning`、`--danger`、`--code-bg`、`--code-text`、`--radius`、`--shadow`，映射到新体系，避免旧页面/内联样式崩坏。
- **字体（本地栈，无外链）**：
  - serif：`"Iowan Old Style", "Palatino Linotype", Palatino, Georgia, "Songti SC", "STSong", "Noto Serif CJK SC", "SimSun", serif`
  - mono：`"JetBrains Mono", "SFMono-Regular", "Cascadia Mono", Consolas, "Liberation Mono", monospace`
  - sans：`"Noto Sans SC", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", "Segoe UI", sans-serif`
- **间距 / 圆角 / 阴影 / 动效**：`--space-1..8`、`--radius-xs/sm/radius/lg/xl/pill`、`--shadow-sm/shadow/lg/modal`、`--ease`、`--dur-fast/dur/dur-slow`；布局 `--page-max`、`--page-pad-x/y`、`--sidebar-w/collapsed`、`--z-sidebar(1100)/drawer(1200)/modal(1300)/tooltip(1360)/confirm(1380)/toast(1400)`。

### 全局公共类

- 布局：`.page`（最大宽度 + 统一纵向间距 + 居中）、`.page-fill`（填满主区剩余高度，列表内部独立滚动）、`.page-shell`（独立带内边距的页面壳）、`.row/.col/.spread/.grow/.wrap/.muted/.mono/.serif/.small/.break/.scroll-y/.sr-only`。
- 页头：`.page-head/.page-head-compact`、`.page-head-main`、`.page-kicker`、`.page-title`、`.page-sub`、`.page-head-actions`、`.page-head-stats`、`.section-kicker/.section-title/.section-head`。
- 按钮：`.btn` + `.btn-primary` / `.btn-accent` / `.btn-ghost` / `.btn-danger` / `.btn-danger-solid` / `.btn-sm` / `.btn-icon`、`.icon-btn`；统一 hover、active、disabled / loading 状态。
- 表单：`.field`、`.label`、`.input`、`.textarea`、`.select`、`.field-hint`、`.required`、`.form-grid`、`.form-actions`、`.form-lead`；原生 `input/textarea/select` 也映射到同一 token 样式（复选框/单选框除外）。
- 容器 / 状态：`.card`、`.panel`、`.badge` + `.badge-success/warning/danger/info/accent` + `.badge-toggle`、`.meta-tag/.meta-tag-accent`、`.empty`、`.state-block`（`EmptyState` 使用）、`.toolbar/.toolbar-group/.filter-bar`、`.stat-grid/.stat-card`（含 ok/warn/danger）、`.stat-chip/.stamp-chip/.stamp-dot`、`.table`。旧 `.notice` + `.notice-ok/err/warn/info` 样式仅作历史兼容保留，模板已统一迁移为 `ToastHost` 悬浮 Toast（不再新增内联 `.notice` 提示条）。
- 详情抽屉：`.meta-grid/.meta-cell`、`.detail-section/.detail-title`、`.code-block`。
- 动效 / 可访问性：页面切换 `.page-enter/leave` 过渡、列表 stagger `.stagger-item` + `--i` 延迟、`@keyframes rise-in/pulse-soft/spin`；`:focus-visible` 可见焦点、`prefers-reduced-motion` 全局降级、自定义细滚动条；`.markdown` 全站统一排版（含代码复制按钮）。

## 共享 UI 组件（`src/components/ui/`）

| 组件 | Props | Emits / Slots | 说明 |
|------|-------|---------------|------|
| `AppModal.vue` | `open`、`title`、`eyebrow`、`subtitle`、`size: sm/md/lg/xl`、`persistent`、`initialFocus`（CSS 选择器） | emits `close`；slots：默认、`header`（可覆盖默认标题栏）、`footer`（可选） | `Teleport to="body"` + `Transition` + `role="dialog" aria-modal="true"` + `aria-labelledby`；ESC / 点击遮罩关闭（`persistent` 禁用全部关闭入口）；body 滚动锁；打开聚焦（默认优先聚焦 `.modal-body` 首个控件，或 `initialFocus` 指定元素）、关闭恢复触发元素焦点；Tab focus trap；监听器在 `onBeforeUnmount` 清理。组件自身 scoped 样式随 Teleport 元素保留 `data-v`，slot 内使用全局 `styles.css` 类。 |
| `AppDrawer.vue` | `open`、`title`、`eyebrow`、`subtitle`、`size: md/wide/xl`、`persistent` | emits `close`；slots：默认、`header`、`footer`（可选） | 右侧详情抽屉，复用同一套 `useOverlayBehavior`（ESC、滚动锁、focus trap、焦点恢复）。替换旧 `KnowledgeDrawer.vue`（已删除，无遗留引用）。 |
| `ConfirmDialog.vue` | `open`、`title`、`eyebrow`、`message`、`confirmText`、`cancelText`、`danger`、`loading` | emits `confirm` / `cancel`；默认 slot 可替换 message | **悬浮确认卡片**（`Teleport to body`，固定右下角，`z-index: --z-confirm`，无全屏遮罩、不锁 body 滚动，不与右上角 Toast 重叠；移动端底部铺开）；保留全部既有 props/emits，所有调用方无需修改。`role="alertdialog"` + `aria-modal="false"` + `aria-labelledby/aria-describedby`；Esc / 点击外部取消、`loading` 时忽略关闭并显示“处理中…”；打开聚焦取消按钮、Tab focus trap、关闭恢复焦点（复用 `useOverlayBehavior` 且 `lockScroll: false`）；`Transition` 平滑进出；不自动关闭；替代全部原生 `confirm()` / `alert()` / `prompt()`。 |
| `ToastHost.vue` | —（从 `useToast()` 读取全局单例队列；全站仅挂载一次） | — | `Teleport to body` + `TransitionGroup` 悬浮 Toast（默认右上角 `top/right: 18px`，宽度 `min(380px, calc(100vw - 24px))`，移动端左右铺开，`z-index: --z-toast` 高于 Modal/Drawer/Confirm）；淡入 + 轻微位移/缩放进入，退出 `200ms ease`；档案卡片视觉：左侧状态色条、印章式图标、等宽 eyebrow（`NOTICE / OK`、`ERROR / NOTICE` 等）、正文、可选 action 按钮、`✕` 关闭按钮、2.5s 细进度条；`role="status"/"alert"` + `aria-live`；悬停/聚焦暂停计时、离开续计；同类型同文案去重并重置计时；最多同时 4 条，超出替换最旧；每个 toast 独立 `setTimeout` 并在 dismiss/clear 时清理。 |
| `AppTooltip.vue` | `text`、`title`（可选术语名）、`placement: top/bottom/left/right`、`focusable`（默认 true）、`underline`（默认 true）、`disabled` | 默认 slot（触发内容） | 统一 hover + 键盘 focus 解释（包装 span 可聚焦、`aria-describedby`、Escape 关闭、触摸设备点击/聚焦触发）；内容由 `TooltipHost.vue` 单例渲染（`Teleport to body` + `fixed` 定位，自动上下/左右翻转并 clamp 视口；滚动/resize/失焦/鼠标离开隐藏；仅激活时挂载 window 监听并在关闭/卸载时清理）；深墨小卡片 + 等宽标题 + 正文，`z-index: --z-tooltip`（高于 Modal/Drawer，低于 Confirm/Toast）；默认显示虚线下划线提示可 hover。 |
| `PageHeader.vue` | `kicker`、`title`（必填）、`description`、`compact` | slots：`actions`、`stats` | 统一页头（kicker + 衬线标题 + 描述 + 右侧操作 / 统计）。 |
| `EmptyState.vue` | `icon`、`eyebrow`、`title`、`description`、`tone: neutral/loading/error/info` | slots：默认（补充内容）、`action` | 统一加载 / 空 / 错误占位；loading 显示旋转指示，error 使用 `role="alert"`。 |
| `AppTabs.vue` | `items: [{ id, label, index?, hint? }]`、`ariaLabel`、`idPrefix`（默认 `tab`）；`v-model` 当前 tab id（`defineModel`） | — | 键盘可访问 tablist（←/→/Home/End 切换并移动焦点、roving tabindex、`aria-selected`/`aria-controls`/`aria-labelledby` 约定 `tab-*` 与 `panel-*`）。Knowledge / MCP / 评测共用。 |

### Composable

- `src/composables/useOverlayBehavior.js`：`AppModal` / `AppDrawer` 共享的浮层可访问性行为——模块级浮层栈（嵌套时仅最上层响应 ESC / Tab）、body 滚动锁计数与恢复、打开聚焦 / 关闭恢复焦点、Tab 循环 focus trap、卸载清理。`prefers-reduced-motion` 下过渡由全局 CSS 降级。
- `src/composables/useToast.js`：模块级单例 Toast store（`reactive` 队列 + `readonly` 对外视图；不依赖 provide/inject，任何组件/工具可直接 `useToast()`）。API：`show({ type, text, duration?, action? })`、`ok/err/warn/info(text, opts)`（返回 id）、`dismiss(id)`、`clear()`、`pause/resume(id, reason)`、`triggerAction(id)`。数据项 `{ id, type: 'ok'|'err'|'warn'|'info', text, duration, action?, paused }`，`action = { label, onClick, dismissOnClick? }`（例如“重试”）。默认 `duration = 2500ms`（显式 `duration: 0` 常驻；普通提示默认 2.5s）；同类型同文案合并并重置计时；最多同时 4 条；计时器集中管理并在移除/清空时清理。
- `src/composables/useTooltip.js`：Tooltip 单例控制器（激活锚点/文案/placement 的 `shallowReactive` 状态；`nextTooltipAnchorId()`、`showTooltip(...)`、`hideTooltip(anchorId?)`）。`TooltipHost.vue` 在 `App.vue` 顶层挂载一次，负责定位、滚动/resize/Escape 监听与卸载清理；`AppTooltip` 实例只挂自己的 DOM 事件并在卸载时关闭归属 tooltip。

## 应用外壳与全局布局（`App.vue`）

- 深墨色侧栏：`U8` monogram + 衬线品牌名 `UCT8086·AI` + 小字 `HARNESS / CONSOLE`；导航项按路由 `meta.title/icon/code` 生成序号 `01..08` + 标题 + 短码（`router/index.js` 保留 `icon/title` 并新增 `code`），带左侧 active 标记条与 hover 态，当前项 `aria-current="page"`；折叠按钮 `aria-expanded`（桌面收窄至 68px 只保留序号）；底部用户信息 + 退出登录。
- 主区：暖纸色 + 点阵 / 渐变纹理；`.main-scroll` 独立滚动并统一内边距；路由切换使用 `<Transition name="page" mode="out-in">` 页面过渡；登录页仍独立全屏无侧栏。
- 顶层挂载：`<ToastHost />` 与 `<TooltipHost />` 在 `App.vue` 根级各挂载一次（位于登录页 `RouterView` 与后台 `.layout` 分支之外），确保登录页与所有后台页面共享同一 Toast/Tooltip 实例，且不干扰页面 Transition/布局。
- 响应式：≤900px 侧栏转为左侧抽屉（顶部移动栏按钮打开、遮罩 / ESC / 路由切换自动关闭、`aria-expanded` / `aria-controls`），主内容不横向溢出，按钮允许换行。
- 路由保持全部现有路径与守卫逻辑（`/login` 公共页、未登录 redirect `?redirect=`、catch-all 重定向 `/`、`document.title`）；Knowledge 的 tab 保持组件本地状态，不改路由 query。
- **评测仅评测用户可见（C 阶段）**：`/eval` 路由 meta 增加 `evalOnly: true`；全局 `beforeEach` 仍以 `getCurrentUser()` 判断登录，拿到 `user` 后若 `to.meta.evalOnly && user?.canEvaluate !== true` 则重定向 `{ path: '/' }`（目标非 evalOnly，不会循环；`/login` 等 `public` 路由直接通过；`document.title` 不变）。`/api/auth/me` 与 `/api/auth/login` 返回 `canEvaluate`（mofete=true；admin/Cruise=false）。`App.vue` 的 `navRoutes` 过滤 `r.meta.icon && (!r.meta.evalOnly || user?.canEvaluate === true)`，user 未加载或非 mofete 时不显示「评测」菜单，序号按可见列表重新编号不跳号；侧栏用户块角色标记在 `canEvaluate=true` 时显示 `EVAL USER`。`EvaluationView` 对加载 API 返回 403（`仅评测专用用户可使用评测功能` / `forbidden`）的情况会 Toast 错误并 `router.replace('/')`，不向非评测用户泄露评测内容。

## 功能页面

| 路由 | 对接 API | 功能 |
|------|----------|------|
| `/login` | `POST /api/auth/login` | 登录（Cookie Token 认证）：深墨品牌分屏 + 暖纸表单卡，保留用户名/密码校验、loading、redirect 与 `autocomplete`；校验与登录失败通过全局 Toast（`toast.err`，覆盖登录页）展示；左侧品牌区标题/说明最大宽度与字号响应式调整（标题两行不异常折行、meta 单行/自适应换行），≤860px 单列堆叠并修复移动端水平溢出（卡片 `box-sizing:border-box`、`minmax(0,1fr)` 与 `overflow-x:hidden`） |
| `/` (ChatView) | `POST /api/chat/stream`, `POST /api/chat/stream/stop`, `POST /api/chat/approvals/{approvalId}`, `POST /api/chat-with-context`, `GET /api/sessions/{id}/messages` | 对话界面：SSE 流式、工具调用记录、Token 消耗、参考来源引用（`done.citations` / `AgentLoopResult.citations`）；DEFAULT 模式工具审批弹窗（SSE `approval_required` / `approval_resolved` + 允许执行/拒绝 + 倒计时/Toast）；运行中显示「■ 停止生成」按钮并真正取消后端流（保留已生成部分回复）；全高布局，消息区独立滚动、输入区固定在底部；会话切换/新建/刷新，`Ctrl/⌘+Enter` 发送；卸载时调用后端 stop 并 abort 进行中的 SSE、清理超时 |
| `/sessions` | — | 重定向到 `/`（会话切换/新建已合并进首页 ChatView） |
| `/tools` | `GET /api/tools` | 工具注册表浏览：过滤工具栏（名称/描述/类别）+ 编号卡片网格（`components/tools/ToolCard.vue`，固定高度）；卡片第一行左侧显示工具名称（无 TOOL 前缀）+ 右侧编号，第二行类别/只读可写/可选参数 badges；描述溢出渐隐 +「显示全部」打开 `AppModal` 详情窗（完整描述/参数/名称复制），底部固定水平「查看详情 / 复制名称」按钮；空/加载/错误态保留 |
| `/skills` | `GET/POST /api/skills`、`PATCH /api/skills/{name}` | 技能列表 + 详情抽屉（元数据区块 + Markdown 预览）；卡片（`components/skills/SkillCard.vue`，固定高度）第一行为名称 + 右侧编号/复制按钮，第二行为分类/子类标签（未分类弱化、子类不重复），描述溢出渐隐 +「显示全部」打开详情抽屉；底部固定水平「查看详情 / 编辑分类」按钮；支持按分类筛选；编辑走 `SkillEditDialog.vue`（`AppModal`，PATCH 只更新 description/whenToUse/whenNotToUse/category/subcategory，name 只读、content 只读保留，404 提示刷新）；「新增技能」走 `AppModal`（name/description/content + 可选 category/subcategory/whenToUse/whenNotToUse，datalist 建议 + `大类/子类` 简写拆分）；校验/保存成功与失败均以 Toast 提示（加载失败带“重试” action），成功后用返回 Skill 更新列表与抽屉 |
| `/memory` | `GET/POST/PUT/DELETE /api/memory`, `GET /api/memory/search`, `POST /api/memory/consolidate` | 记忆查看 / 搜索 / 全部重置；新增与编辑统一走 `AppModal`（category/content），删除走 `ConfirmDialog`；保留手动 consolidate（Toast 文案「总结完成：共 N 条记忆变更」），成功/失败结果统一以 Toast 展示（加载/搜索失败带“重试” action）；卡片（`components/memory/MemoryCard.vue`）固定高度、正文超出裁剪渐隐 + 「显示全部」打开 `AppModal` 详情窗（完整正文、元数据、复制 ID、编辑入口）；卡片顶部只显示分类等标签 +「复制ID」按钮（不展示 ID 文本，点击复制完整 ID）；底部固定水平放置编辑/删除按钮；**未提供 reorganize / dryRun 预览 / 合并对展示 / history / restore / 批量人工合并 UI** |
| `/tasks` | `GET/DELETE /api/tasks` | 后台任务监控（后端接口，当前侧栏未暴露独立路由） |
| `/knowledge` | 知识库 v2 API（文档/检索/Wiki/迁移，见下表） | 「知识档案馆」工作台：紧凑页头 + 统计 chips、sticky tabs、四工作区均采用全高独立滚动布局 |
| `/mcp` | MCP API | MCP 管理：`servers/tools` 共享 `AppTabs`；新增/编辑 server 走 `AppModal`（name/type/url 校验保留），删除走 `ConfirmDialog`，保留重新连接 / toggle / 工具列表；加载/校验/保存/删除/重连结果与错误统一以 Toast 展示（加载失败带“重试” action）；单个服务器连接错误 `s.error` 作为卡片内联持久状态保留（非 `.notice`），错误文案已带底层根因（如 Connection refused，token/Authorization 已脱敏）；服务器配置持久化在 PostgreSQL `harness_mcp_server`（旧 `.uct8086/mcp-servers/*.json` 后端启动时自动导入），刷新/重建容器后配置仍在 |
| `/eval` | 评测 API（`/api/eval/*`，含 B1 草稿/自定义用例、B2 Canary 与 P2-A 自定义用例编辑，见「评测工作台」小节）；仅 `canEvaluate=true`（mofete）可见，非名单用户在导航隐藏且直达 `/eval` 被重定向 `/`，API 403 亦回退 `/` | 「评测」测量台账工作台：紧凑评测指挥条 + 列表优先布局；套件档案 + Case 详情抽屉（自定义 badge/编辑/删除）、运行台账（sticky 表头/加载更多/自动轮询/CANARY 标记）、运行详情（紧凑指标/门禁/折叠切片/基线/Manifest/Trials/转用例）、Trial 详情抽屉（生成评测用例草稿）、发起评测弹窗（套件/epochs/caseIds/baseline/gateOverrides）、生产失败回灌草稿弹窗（Trial/Trace/Session → 脱敏草稿 → 编辑 → 保存自定义 case；同一弹窗 edit 模式编辑已有 case）、Canary 弹窗（状态/最近事件/手动触发）；全页指标/门禁/字段/新功能带 hover/focus 解释（`evalGlossary.js`） |
| `/settings` | `GET/PUT /api/permission/mode`, `GET /api/cost/total` | 权限模式与费用统计：四模式单选卡片（可访问 radio + `fieldset/legend`）、保存/禁用/loading/当前值；累计费用使用统一 stat 卡片 |

> **记忆页限制（当前实现）**：`MemoryView.vue` 只对接上表的 6 个接口，新增/编辑表单仅 category/content（kind/importance 等元数据不在此页编辑）；卡片与详情窗展示 category/kind/verified/status/importance/created/updated/source/sourceRef 与完整 ID；不展示 profile summary 高亮、history/restore 或整理合并结果。后端已提供 `POST /api/memory/reorganize`（`dryRun=true` 预览、`maxMerges`/`limit` 多轮收敛、返回 `merges`/`profilePreview`/`hasMore`）、`GET /api/memory/{id}/history`、`POST /api/memory/{id}/restore`，当前需通过 API/curl 调用，`web/src/api/client.js` 尚未封装；整理前建议先 dryRun 预览、误合并用 history/restore 恢复（详见 [memory.md](./memory.md) §5）。

### 知识库工作台（`/knowledge`，`KnowledgeView.vue`）

页面采用全站统一的「Archive / Signal Console」视觉，页头精简为紧凑标题 + 概览统计 chips（`DOCUMENTS / WIKI / COLLECTION`）+ `WIKI AUTO-REFRESH · ON` 印章；tab 使用共享 `AppTabs`（键盘 ←/→/Home/End 切换），各面板占满剩余高度、toolbar/筛选固定顶部、列表独立滚动。四个 tab：

| Tab | 组件 | 对接 API | 能力 |
|---|---|---|---|
| 文档管理 | `knowledge/KnowledgeDocumentsPanel.vue`、`DocumentIngestForm.vue`、`DocumentDetailDrawer.vue` | `POST /api/knowledge/ingest`、`GET /api/knowledge/documents`、`GET /api/knowledge/documents/{id}`、`POST .../reindex`、`DELETE ...` | 「新增文档」打开 `AppModal` 表单（content/title/collection/visibility/metadata key-value，校验/错误保留，成功后关闭并刷新列表）；collection 过滤与分页、刷新；卡片列表 + 固定 pager；`AppDrawer` 宽版详情（文档元数据 + 正文 + 分块内容）；重建索引 / 删除均经 `ConfirmDialog` 确认 |
| 检索 | `knowledge/KnowledgeSearchPanel.vue` | `GET /api/knowledge/search?q=&topK=&collection=` | 检索表单固定顶部；query / topK（3/5/10/20）/ collection；结果区独立滚动，展示 citationId、标题、sectionPath、collection、score、documentId/chunkId、内容（可展开长文本）、完整 metadata 折叠；兼容旧 `content/metadata` |
| LLM Wiki | `knowledge/KnowledgeWikiPanel.vue`、`WikiBuilderForm.vue`、`WikiDetailDrawer.vue` | `GET /api/knowledge/wiki`、`GET .../{id}`、`POST /api/knowledge/wiki/build`、`POST .../{id}/rebuild`、`DELETE .../{id}` | status/collection/topic 过滤；列表徽标（active/stale/archived）、版本、来源数、时间；`AppDrawer` 宽版详情（Markdown 正文 + summary + sourceRefs）；「构建 Wiki 页」打开 `AppModal`（topic/title/collection/documentIds/chunkIds/visibility，构建中 loading 与错误反馈，成功后刷新列表并打开详情）；重建（LLM 耗时提示）与归档均经 `ConfirmDialog` 确认 |
| 旧数据迁移 | `knowledge/KnowledgeMigratorPanel.vue` | `POST /api/knowledge/migrate-legacy` | limit（1..500，默认 100）与 dryRun 预演；正式迁移经 `ConfirmDialog` 确认；展示 `ok/dryRun/scanned/migrated/duplicate/skippedEmpty/failed/deletedLegacy/errors`；失败/部分失败/空错误清晰提示；迁移成功后自动刷新文档与 Wiki 列表 |

组件边界：列表/筛选/分页/操作编排留在各 panel；表单与详情分别抽为独立组件（`props` 下传 / `emits` 上抛）；详情抽屉统一使用 `AppDrawer`，`DocumentDetailDrawer.vue` 与 `WikiDetailDrawer.vue` 只负责展示与操作事件。纯展示辅助函数集中在 `src/utils/display.js`（`apiErrorMessage`、`normalizeCitations`、`formatScore`、`shortId`、`truncateText`、`parseIdList`、`documentStatusClass`、`wikiStatusClass`、`wikiStatusNote`）。

知识库各面板的保存/重建/删除/构建/迁移结果与请求失败统一通过 `useToast()` 展示（失败尽量保留“重试” action；表单字段级校验仍可显示在字段旁）；列表加载错误使用 `EmptyState` 错误态（含重试按钮）+ Toast；Wiki 重建中的耗时提示（`wiki-busy`）与迁移执行中的进度提示（`migrator-busy`）属于 loading 状态，保留为页面内联状态块而非 `.notice`；迁移结果统计/错误明细保留为结果区块，不因 toast 自动消失而丢失。

### 评测工作台（`/eval`，`EvaluationView.vue`）

页面采用「测量仪器 / 档案台账」气质的 Archive / Signal Console 视觉，并改为**列表优先布局**：顶部压缩为精炼「评测指挥条」（`EvalLedgerHeader.vue`）——kicker `EVALUATION / MEASUREMENT LEDGER` + 衬线标题「评测」+ 帮助说明 tooltip + 紧凑 inline mono 概览指标（套件数 / 已加载运行数 / 最近 COMPLETED 的 pass@1 / 最近门禁 / 最近 coverage，每项带 hover 解释）+ `CANARY · ON|OFF|—` 紧凑印章按钮（点击打开 Canary 弹窗；运行中脉冲点）+ `AUTO-POLL · 2S|STANDBY` 印章 + 刷新 / ＋回灌用例 / ＋发起评测按钮（flex-wrap，窄屏换行，桌面仍保持约 52–72px 单行指挥条）；紧邻一条紧凑 `AppTabs`（去掉 sticky 与长描述行）切换「评测套件 / 运行记录」。页面使用 `.page-fill` 全高 flex 布局，`tab-stage`/`tab-panel`/面板 `min-height: 0`，运行/套件列表在自身滚动容器内占满剩余主要高度（运行记录表头 sticky 在滚动容器内）；`EvalRunsPanel`/`EvalSuitePanel` 不再重复大 panel-head，只保留一行极简工具栏（kicker + 计数/字段说明 tooltip + 刷新）。指标格、多态 counts 分布条、`PASS/FAIL` 门禁印章与切片 / 门禁 / trials 台账表格复用 `.eval-ledger-wrap` / `.eval-table` 公共类（窄屏横向滚动）；不引入外链字体/图片/资源。

| 组件（`src/components/eval/`） | 职责 | 对接 API |
|---|---|---|
| `EvalLedgerHeader.vue` | 精简评测指挥条：kicker / 衬线「评测」/ 帮助 tooltip + 紧凑 inline mono 概览（套件数 / 已加载运行数 / 最近 COMPLETED pass@1 / 最近 gate / 最近 coverage，随列表数据 computed 派生，每项 `AppTooltip`）+ `CANARY · ON/OFF/—` 印章按钮（emits `canary`，running 时脉冲点）+ `AUTO-POLL · 2S / STANDBY` 印章 + 刷新 / ＋回灌用例（emits `draft`）/ ＋发起评测 | — |
| `EvalSuitePanel.vue` | 极简工具栏（`SUITE REGISTRY` + 套件计数 tooltip + 刷新）+ 紧凑套件卡片：name / id@version / 描述（2 行截断）/ caseCount / **自定义 +N**（`customCaseCount`，安全 `Number` 读取，有值才显示）/ categories·risks badges / hash 短码 / VALID·INVALID + errors，tags 均带 hover 解释；invalid 禁用发起；点击打开套件抽屉；列表滚动占满 | `GET /api/eval/suites` |
| `EvalSuiteDrawer.vue` | `AppDrawer` xl：套件元信息（带解释 tooltip，cases 含自定义数量）+ 无效 errors / unsupported 状态块（非 `.notice`）；case 档案（id/name/category/risk/severity/critical、编号 turns、断言摘要、safety、rubric、unsupportedReasons，安全可选链）；**`customCaseIds` 命中的 case 显示 `自定义` badge 与「编辑」「删除」按钮（`@click.stop`、清晰 `aria-label`），`edit-case` emit 由父级打开编辑弹窗，`delete-case` 由父级 `ConfirmDialog` 确认**；加载失败使用 `EmptyState` + Toast 重试；底部「以此套件发起评测」 | `GET /api/eval/suites/{id}` |
| `EvalRunsPanel.vue` | 极简工具栏（`RUN LEDGER` + 条数 + 字段说明 tooltip + 刷新）+ sticky 表头运行台账（`RunSummary`）：状态 badge、名称/备注（名称含 canary 时显示 `CANARY` badge + tooltip）、套件 id@version、epochs×planned、pass@1、coverage、counts 逐缩写 chips、gate、创建/完成时间；操作：详情 / 取消（PENDING/RUNNING）/ 恢复（FAILED/CANCELLED）/ 重评（COMPLETED/FAILED）；表头/数值/状态/时间均有 hover 解释；每批 20 条「加载更多」；加载失败 Toast 带重试 | `GET /api/eval/runs?offset=&limit=` |
| `EvalRunDetail.vue` | 紧凑运行头（返回列表、名称、suite@version、状态、gate、CANARY badge、刷新/取消/恢复/重评、操作 tooltip）+ 内部滚动详情：指标（紧凑）→ 门禁（结论可见、checks 可折叠）→ **Judge 校准摘要（`EvalCalibrationPanel`，随复核保存/liveToken 刷新）** → Trials（直接可见可滚动，含「转用例」）→ 切片（`<details>` 默认折叠）→ 基线对比（含 Canary 基线口径提示）→ Manifest（`<details>` 折叠）；运行错误/运行中说明为专用内联状态块（非 `.notice`）；own trials 过滤/分页/加载状态与 Trial 抽屉开关；`@draft-case` 统一上抛 `{ trialId }` 给 `EvaluationView` 打开回灌草稿弹窗；`@review-saved` 触发校准摘要刷新；详情加载失败 Toast 重试 | `GET /api/eval/runs/{id}?baseline=`、`GET /api/eval/runs/{id}/trials?offset=&limit=&verdict=&caseId=`、`GET /api/eval/calibration?runId=` |
| `EvalMetricsGrid.vue` | 紧凑 10 个指标格（pass@1 + bootstrap CI、trial pass rate + Wilson CI、pass@k、pass^k、coverage、safety violations/rate/denom、cost 分列 total/avg/per success/judge、P95 nearest-rank、tokens、eligible/skipped/unsupported/bootstrap）；每个 label、数值与子项（CI/比率/成本分列等）都有 `AppTooltip`；多态 counts 分布条/图例/ratio chips 逐项 hover 解释；unsupportedCases 使用专用 warning 状态块；不合成总分 | `RunMetrics` |
| `EvalCalibrationPanel.vue` | P2-B 运行详情校准摘要卡（`detail-block`）：紧凑 6 格指标（REVIEWED `reviewedCount/totalScoredTrials`、COVERAGE `coverage/totalCoverage`、AGREEMENT + `decisiveReviewedCount`、COHEN κ + human/judge pass rate、UNREVIEWED `unreviewedScoredCount/excludedFromAgreementCount`、混淆矩阵 TP/TN/FP/FN）+ judge 口径来源 chips（`judgeSourceCounts`）+ 可折叠 category 切片表；loading/error 重试/空态齐全；所有指标带 glossary tooltip；随 `runId`/`refreshToken` 重新拉取 | `GET /api/eval/calibration?runId=` |
| `EvalGatePanel.vue` | gate 结论印章 + `AppTooltip` + PASS/FAIL badge、reasons 列表、`<details>` checks 表格（失败时默认展开；名称/阈值/实际/结果均带解释；所有门禁 check 名映射 glossary）、`gate.config` JSON 折叠 | `GateResult` |
| `EvalSlicesTable.vue` | 按 dimension/value 的切片表（sampleSize/caseCount/trialCount、EXPLORATORY、pass@1、pass@k、pass^k、coverage、counts、unsupportedCases）；列头与单元格均有 hover 解释，counts 悬停展开各缩写含义与当前值 | `SliceMetrics[]` |
| `EvalBaselinePanel.vue` | 同套件 COMPLETED 基线下拉（选择后传 `?baseline=`；空 = 后端默认/自动基线）、baselineRunId/compatible/REGRESSION 标记、8 项 delta（正负着色 + 箭头，成本/延迟/安全违规越低越好，方向含义来自 glossary tooltip）、regressions 列表；不兼容提示为专用状态块；加载失败不覆盖已有数据 | `BaselineComparison` |
| `EvalTrialsTable.vue` | trials 台账：verdict 下拉 / caseId 输入过滤（应用后重置 offset 重查）、case@version、epoch、verdict、安全标记、duration、tokens、cost、resolvedQuery 截断、failureReasons/错误；操作列为「详情 / 转用例」（`@click.stop` emits `draft-case(trial)`，不挤压表格，最小宽度 1180）；表头与关键单元格带 hover 解释（含完整 query/原因/精确 tokens）；每批 25 条「加载更多」；点击行打开 Trial 抽屉；错误 Toast 重试 + `EmptyState` | `GET /api/eval/runs/{id}/trials` |
| `EvalTrialDrawer.vue` | `AppDrawer` xl：trial 头部元信息（带解释）；Scores/Graders 卡（grader+version+prompt、REQUIRED/optional、verdict、score、safety 标记、reason、model/cost/tokens/threshold、evidence 折叠 JSON）；**人工复核 Judge Review 区块（P2-B：当前复核摘要 badge/judge 快照/一致性与 judgeSource/reviewer/时间/note；通过/不通过切换 + 可选 humanScore(0..1) + 备注(≤1000) + 保存；删除二次确认；loading/错误内联/Toast；404 视为未复核；保存/删除 emit `review-saved`）**；Final Output（现有 `Markdown` 消毒渲染）；Turns/Transcript（userMessage、resolvedQuery/retrievalQuery/retrievalQueryFromTrace、output 截断可展开、clarification、citations、toolCalls、tokenUsage、traceId、traceEvents 时间线按 stage 着色 + stage tooltip + attributes 折叠）；`evidence.turns` 为空时安全降级 transcript + 顶层 finalOutput/toolCalls；原始 Evidence JSON 折叠；底部「生成评测用例草稿」按钮 emits `draft-case(trialId)`（由页面级弹窗预填 trialId 自动生成）；加载失败 Toast 重试 + `EmptyState` | `GET /api/eval/trials/{id}`、`GET/POST/DELETE /api/eval/trials/{id}/judge-review` |
| `EvalRunDialog.vue` | `AppModal` lg 发起评测：套件选择（invalid 不可选；列表含纯自定义/混合套件，label 追加 `· 自定义 +N`）并加载详情显示 caseCount/categories/risks（自定义 case 带 `自定义` badge）；名称/备注/epochs(1..20)/baseline（同套件 COMPLETED）/caseIds 多选（全选/清空，空 = 全部）；`<details>` 高级 gateOverrides（12 个 snake_case 字段，空不发送，客户端 0..1 / 非负校验，label 均有 hover 解释）；费用/耗时提示与无效套件为专用状态块；提交/加载失败 Toast（加载失败带重试 action）；成功后 emit `created(run)` | `POST /api/eval/runs`、`GET /api/eval/suites/{id}`、`GET /api/eval/runs` |
| `EvalCaseDraftDialog.vue` | `AppModal` xl 回灌草稿 + 自定义用例编辑弹窗：create 模式两阶段（来源选择 Trial ID/Trace ID/Session ID + 输入并「生成草稿」；草稿阶段来源摘要 + 脱敏提示 + 可编辑表单 + 高级完整 JSON + 覆盖选项）；edit 模式（`mode="edit"` + `customCase` 来自 `GET /api/eval/cases` 的完整视图，直接进入表单、标题/按钮/Toast 区分、锁定 suiteId/case.id、展示来源与版本摘要并提示「不重新脱敏」、隐藏 overwrite、保留未展示字段与高级 JSON、409 冲突文案适配）；支持 `initialSource`（有 trialId/traceId/sessionId 时打开即自动生成，loading/错误可重试）；表单编辑 suiteId（create 现有套件/新建）、case.id、name/category/risk/severity/critical/description、多轮 turns（可增删）、additionalContext、noClarification 三态、outputNotContains/outputContains/requiredTools/forbiddenTools、qualityRubric；`details` 高级 JSON 可编辑（解析校验 + 从表单同步 / 应用 JSON 到表单，修改后保存优先使用 JSON）；保留 draft 的 fixture/expectedTrace/safety/outcome/预算等未展示字段；`overwrite` 复选框（仅 create）+ 409 冲突内联提示；create 保存调用 `POST /api/eval/cases`，edit 保存调用 `PUT /api/eval/cases/{caseId}?suiteId=`；成功 Toast `已保存/已更新自定义用例 ...` → emit `saved({suiteId,caseId,case})` → 关闭；错误持久内联块 + Toast 可重试 | `POST /api/eval/cases/draft`、`POST /api/eval/cases`、`PUT /api/eval/cases/{caseId}` |
| `EvalCanaryDialog.vue` | `AppModal` lg Canary 弹窗：配置摘要（ON/OFF 印章、cron、suiteId、epochs、webhook 已配置/未配置、alertFormat、cooldown、running、currentRunId 可打开运行、lastEvent 摘要）；「▶ 立即运行 Canary」（loading、409/其他错误 Toast、刷新状态与事件、成功展示本次 run 并可「打开运行详情」emit `open-run(runId)`）；最近事件表（时间/triggeredBy、run 短码可打开、gate badge、alertTriggered + alertReasons 截断 tooltip、webhookStatus 着色 badge + webhookError、pass@1）；空态/加载/错误重试；打开时刷新，触发后刷新 | `GET /api/eval/canary/status`、`POST /api/eval/canary/run`、`GET /api/eval/canary/events?limit=20` |
| `EvalVerdictBadge.vue` | verdict / grader verdict / run status / gate 四类 badge 复用（标签与 tone 来自 `evalFormat.js`，`note`/tooltip 文案来自 `evalGlossary.js`，未知值有 fallback 样式与文案）；内置 `AppTooltip` | — |
| `src/utils/evalGlossary.js` | 评测指标/门禁/基线/切片/trials/表单解释的**单一数据源**：导出 `EVAL_GLOSSARY`、`glossaryEntry(key)`、`glossaryText(key, fallback)`、`glossaryTip(key, fallback)`（返回 `{ title, text }` 供 `AppTooltip` 绑定）；`evalFormat.js` 的 verdict/status/grader/gate 说明文案也从这里读取，避免重复/冲突。C 阶段在原有 238 条基础上新增 84 条（合计 322 条，保留全部旧 key 与引用）：自定义用例/回灌（`suite.customCaseCount`、`custom.*`、`draft.*`）、脱敏 8 类（`redaction.EMAIL/PHONE/ID_CARD/BANK_CARD/SECRET/REDACTED/WECHAT/QQ`）、草稿字段与高级 JSON（`draft.caseId/suiteId/overwrite/fixture/outcome/workspace/dbQueries/expectedTrace/...`）、Canary（`canary.*` 含 `webhookStatus.SENT/FAILED/DISABLED/COOLDOWN/NOT_NEEDED`）、运行/基线 Canary 提示（`run.canary`、`baseline.canary`）与 Trial 转用例（`trial.actionDraft`）；P2-A 新增 `custom.edit`；P2-B 新增 18 条（人工复核 `trialDrawer.review.*` 8 条 + 校准摘要 `calibration.*` 10 条），当前共 341 条 | — |

`EvaluationView.vue` 作为页面协调器组合指挥条/面板/抽屉/弹窗并编排刷新、发起与对话框开关，状态职责拆给 composable：`useEvalSuites.js`（套件列表 + 套件详情抽屉）、`useEvalRuns.js`（运行列表/加载更多/选中运行详情/基线/轮询，内部使用 `useEvalPolling.js`）、`useEvalRunActions.js`（取消/恢复/重评流程 + `ConfirmDialog` 状态 + Toast 反馈）；`EvalLedgerHeader.vue` 负责紧凑指挥条概览统计。纯展示辅助函数集中在 `src/utils/evalFormat.js`（百分比/CI/成本/耗时/tokens/时间、verdict/grader/status/gate 标签与 tone、risk/severity badge、counts 分布、trace stage 元数据、delta 箭头/着色、gate 值格式化），解释文案集中在 `src/utils/evalGlossary.js`，复用 `src/utils/display.js` 的 `apiErrorMessage` / `shortId` / `truncateText`。

状态与交互：

- **轮询**：`src/composables/useEvalPolling.js` 在存在 PENDING/RUNNING 运行（列表或当前详情）时每 2s 触发；`document.hidden` 时跳过 tick，tick 间不重叠；只刷新已加载数量的运行列表（保留已加载更多页），当前详情活跃时同时刷新详情并递增 `liveToken` 让 `EvalRunDetail` 刷新 trials；全部 run 结束后自动停止；`onBeforeUnmount` 清理 interval，序列号（seq）忽略过期响应。刷新失败保留现有数据并通过 `watch(pollError)` 弹出 warn Toast（带“重试” action，2.5s 自动关闭/悬停暂停），不会紧密重试。
- **取消/恢复/重评**：均经共享悬浮 `ConfirmDialog`（无原生 `confirm/alert/prompt`，`loading` 时禁止关闭并显示“处理中…”）；取消仅 PENDING/RUNNING，恢复仅 FAILED/CANCELLED，重评仅 COMPLETED/FAILED（与后端 `EvalRunService` 状态校验一致，其余状态不显示入口）；成功后刷新列表/详情与 trials 并以 `toast.ok` 提示，失败以 `toast.err` 展示 `apiErrorMessage`。
- **抽屉/弹窗**：`EvalSuiteDrawer`、`EvalTrialDrawer`、`EvalRunDialog` 复用现有 `AppDrawer` / `AppModal`（复用 `useOverlayBehavior` 的焦点陷阱、ESC、滚动锁、焦点恢复）；Teleport 组件样式使用自身 scoped 样式与全局 token，slot 内容使用全局公共类。Toast 层（`--z-toast`）高于 Modal/Drawer，弹窗内提交/校验失败仍可见；Confirm 悬浮层（`--z-confirm`）高于 Modal/Drawer、低于 Toast，页面不被遮罩锁死；Tooltip 层（`--z-tooltip`）高于 Modal/Drawer，抽屉/弹窗内指标解释不被裁切。
- **错误/空/加载**：列表/详情统一使用 `EmptyState`（错误态可重试）与 Toast；页面/弹窗/抽屉内不再有 `.notice` 内联提示条；数组可为 null、数字/CI 可为 null，统一安全格式化（无数据显示 `—`）；后端 `{error,message}` 由 `apiErrorMessage` 解析。持久实体状态（运行 `errorMessage`、运行中说明、unsupportedCases、无效套件、门禁 reasons、迁移结果、服务器连接错误）保留为页面内专用状态块（`.detail-alert`/`.unsupported-note`/`.run-alert` 等，非 `.notice`），不因 toast 自动消失而丢失。
- **指标 hover 解释（Tooltip）**：`AppTooltip` + `TooltipHost` 单例（`Teleport to body` + fixed 自动翻转/clamp，滚动/resize/失焦/离开/Escape 隐藏；触发元素聚焦可用、`aria-describedby`），解释文案全部来自 `evalGlossary.js` 单一来源，覆盖：顶部概览（suites/runs/pass@1/gate/coverage/轮询/帮助）；运行列表（状态、epochs×planned、pass@1、coverage、counts 各缩写含当前值、gate、时间/完成时间、操作）；运行详情指标（pass@1 + bootstrap CI、trial pass rate + Wilson CI、pass@k、pass^k、eligible/skipped/unscored、coverage/scoredRatio/validRatio、多态 counts 与分母/门禁口径、safety violations/rate/denominator、cost 分列 total/avg/per success/judge、tokens、P95 nearest-rank/avg、bootstrap samples/seed、unsupportedCases）；门禁（PASS/FAIL 结论、全部 check 名、threshold/actual、critical/unsupported/reasons/config）；切片（dimension/value/sampleSize/caseCount/trialCount/exploratory/各指标/counts）；基线（baselineRunId/compatible/regression/8 项 delta 方向/选择提示）；Trials 表（verdict/epoch/resolvedQuery/duration/tokens/cost/safety/failureReasons/case）；Trial 抽屉（verdict/scores/grader/required/score/reason/safetyViolation/judge model/prompt/threshold/cost/usage/resolvedQuery/retrievalQuery/turns/toolCalls/citations/trace stages/原始 evidence）；发起弹窗（epochs/caseIds/baselineRunId/gateOverrides 全部字段/suite risk·severity·critical·category）。
- **生产失败回灌（B1，前端 C 阶段）**：
  - 入口三处：① 顶部指挥条「＋ 回灌用例」（无预填来源，弹窗内选择 Trial/Trace/Session 并输入 id）；② `EvalTrialDrawer` 底部「生成评测用例草稿」（预填 `trialId`，打开后自动调用草稿接口）；③ `EvalTrialsTable` 行操作「转用例」（`@click.stop`，经 `EvalRunDetail @draft-case` 上抛 `{ trialId }`）。
  - `EvalCaseDraftDialog` 两阶段：来源选择/输入（radio 三选一 + 对应 id 输入，说明 Trial 不可变 evidence、Trace/Session 生产来源，提示仅评测用户可回灌且生成时自动脱敏、需人工复核）→ 调用 `POST /api/eval/cases/draft`（loading/错误可重试）→ 草稿阶段：来源摘要（type、trialId/traceId/sessionId 短码、observedVerdict/observedClarification/observedTools/observedResolvedQuery，均带 `AppTooltip`）、脱敏提示块（`已自动脱敏 N 处` + 非 0 类别 chips（`EMAIL × 1` 等，各自 tooltip）；`total=0` 显示「未发现敏感信息」；`source.truncated` 显示截断提示）、可编辑表单（目标套件 select 现有 suites + `custom-cases` + 「新建自定义套件…」输入；case.id/name/category/risk/severity/critical/description；可增删多轮 turns；additionalContext；noClarification 三态（未设置/null、true、false）；outputNotContains/outputContains 按行转数组；requiredTools/forbiddenTools 按行/逗号；qualityRubric 按行转数组）；`<details>` 高级完整 case JSON 可编辑（`JSON.parse` 校验；「从表单同步」以当前表单重建 JSON；「应用 JSON 到表单」解析后回填表单与基准字段；直接修改 JSON 后保存优先提交 JSON，避免双向同步陷阱）；提交前保留 draft 其余字段（`fixture`、`expectedTrace`、`safety`、`assertions.outcome`、预算、`qualityThreshold`、`unsupported*` 等）不丢失；`overwrite` 复选框（默认 false）；客户端校验 suiteId 正则 `^[a-z0-9][a-z0-9-_]{1,63}$`、case.id 正则 `^[a-z0-9][a-z0-9_-]{0,127}$`、至少一个非空 turn（校验规则集中在 `evalFormat.js` 的 `EVAL_SUITE_ID_RE` / `EVAL_CASE_ID_RE`）；保存调用 `POST /api/eval/cases`（附带 `sourceTrialId/sourceTraceId/sourceSessionId` 与 `overwrite`），成功 Toast「已保存自定义用例 caseId（suite）」→ emit `saved` → 关闭；409 显示冲突提示（可勾选覆盖重试），400/404 等以 `apiErrorMessage` 持久内联块 + Toast 展示并保留表单可重试。
  - `EvaluationView` 收到 `saved` 后刷新 `suites`（`loadSuites`）；若套件详情抽屉正打开且属于该套件则同步重载详情。编辑成功走同一 `onCaseSaved` 刷新链路并保留当前抽屉。
- **自定义 Case 展示/编辑/删除（B1 + P2-A）**：`SuiteSummary` 与 `SuiteDetail` 均返回 `customCaseCount` 与 `customCaseIds`（已核对 `EvalApiModels.java` 与 `EvalRunService.listSuites`）；`EvalSuitePanel` 卡片追加 `自定义 +N` 小标记；`EvalSuiteDrawer` 对 `customCaseIds.includes(case.id)` 的 case 显示 `自定义` badge 与「编辑」「删除」按钮（`@click.stop`、清晰 `aria-label`）：编辑 emit `edit-case(case)`，`EvaluationView.openEditCaseDialog` 调用 `GET /api/eval/cases?suiteId=` 找到完整 `CustomCaseView`（来源字段 + 未合并 suite fixture 的原始 case；请求失败则提示并按套件快照降级）后以 `mode="edit"` 打开 `EvalCaseDraftDialog`，保存 `PUT /api/eval/cases/{caseId}?suiteId=` 自增版本；删除 emit `delete-case(case)` 交由 `EvaluationView` 用共享悬浮 `ConfirmDialog`（标题「删除自定义用例」，说明 suiteId/caseId 与「仅删除数据库自定义用例、不影响 YAML、不可撤销」）确认后调用 `DELETE /api/eval/cases/{caseId}?suiteId=`；成功 Toast + 刷新 `loadSuites()` 与当前套件详情（`retrySuiteDetail()`），404 等失败 Toast 并按需刷新；`EvalRunDialog` 的套件下拉与 case 列表展示自定义套件/用例标记（对缺失 `customCaseIds/customCaseCount` 做 `Number(...)`/数组安全回退）；纯自定义 suite `source="custom"`、混合 `source` 形如 `classpath+custom`，`source` tooltip 已更新说明。
- **Canary UI（B2）**：顶部指挥条 `CANARY · ON|OFF|—` 印章按钮（`canaryStatus` 在 `EvaluationView` mount 时静默拉取 `GET /api/eval/canary/status`，失败不阻塞页面，仅显示 `—`；打开/关闭弹窗及触发后刷新）；`EvalCanaryDialog`（`AppModal` lg）展示配置摘要（ON/OFF 印章、cron、suiteId、epochs、webhook 已配置/未配置、alertFormat、cooldown、running、currentRunId 可点开运行、lastEvent 摘要）。「▶ 立即运行 Canary」调用 `POST /api/eval/canary/run`（loading 期间 `persistent` 禁止误关；成功 Toast 并显示本次 run 摘要与「打开运行详情」，emit `ran` 让父级静默刷新 runs 与 header 状态；并发 409 与其他错误用 `apiErrorMessage` Toast 并刷新状态/事件）；最近事件表来自 `GET /api/eval/canary/events?limit=20`（失败时回退 `status.recentEvents`），列为时间/triggeredBy、runId 短码（可打开运行详情）、gate badge、alertTriggered + alertReasons（截断 + tooltip）、webhookStatus 着色 badge（SENT/FAILED/DISABLED/COOLDOWN/NOT_NEEDED）+ webhookError（截断 + tooltip）、pass@1；空态/加载/错误重试齐全；`open-run` 会关闭弹窗、切到「运行记录」并打开该 run。运行列表与运行详情对名称含 canary 的运行显示 `CANARY` badge；基线面板补充 Canary 基线/告警口径提示（后端触发时选同套件 COMPLETED 且名称不以 `[CANARY]`/`[CI]` 开头的最新运行作基线，找不到则无基线并忽略自动基线对比；告警原因含 canary_timeout / run_FAILED / run_CANCELLED / gate_failed / baseline_regression / monitor_error）。
- **人工复核与校准摘要 UI（P2-B）**：`EvalTrialDrawer` 在 Scores 与 Final Output 之间新增「人工复核 Judge Review」区块：打开抽屉时并行调用 `GET /api/eval/trials/{id}/judge-review`（404 静默视为尚未复核；其它错误内联 + 不清空表单）；已有复核展示人工判定 badge（通过/不通过）、judge 快照 verdict/pass（不可判定显示提示）、与 judge 一致/不一致/不可判定、`judgeSource`、reviewer/用户 id/updatedAt/humanScore/note；表单提供「通过 / 不通过」二选一按钮、可选 `humanScore`（0..1 客户端校验）、可选 `note`（maxlength 1000）与「保存人工复核」（POST，成功后更新摘要并 emit `review-saved`）；已有复核时显示「删除复核」→ 二次确认「确认删除/取消」（DELETE）；loading 禁用、失败内联错误 + Toast。`EvalRunDetail` 在门禁下渲染 `EvalCalibrationPanel`（`GET /api/eval/calibration?runId=<runId>`）：6 格指标（reviewedCount/totalScoredTrials、coverage/totalCoverage、agreement/decisiveReviewedCount、Cohen κ/human·judge pass rate、unreviewed/excluded、混淆矩阵 TP/TN/FP/FN）、judgeSourceCounts chips、可折叠 category 切片表；loading/错误重试/空态齐全；`review-saved` 与 `liveToken` 变化触发重新拉取。`EvaluationView` 无需额外状态/弹窗；按 suite 的校准仅提供 API，未做独立界面。
- **新 API 映射（`src/api/client.js`）**：`draftEvalCase(payload)` → `POST /eval/cases/draft`（仅发送非空 trialId/traceId/sessionId）；`listEvalCases(params)` → `GET /eval/cases`；`saveEvalCase(payload)` → `POST /eval/cases`；`updateEvalCase(caseId, payload, suiteId?)` → `PUT /eval/cases/{caseId}?suiteId=`（`suiteId` 取第三参或 payload.suiteId）；`deleteEvalCase(caseId, suiteId='custom-cases')` → `DELETE /eval/cases/{caseId}?suiteId=`；`getEvalCanaryStatus()` → `GET /eval/canary/status`；`runEvalCanary()` → `POST /eval/canary/run`；`listEvalCanaryEvents(params)` → `GET /eval/canary/events`；P2-B 新增 `getEvalJudgeReview(trialId)` → `GET /eval/trials/{id}/judge-review`、`saveEvalJudgeReview(trialId, payload)` → `POST /eval/trials/{id}/judge-review`（body `{humanPass, humanScore?, note?}`，空 humanScore 不发送）、`deleteEvalJudgeReview(trialId)` → `DELETE /eval/trials/{id}/judge-review`、`getEvalCalibration(params)` → `GET /eval/calibration`（params `suiteId`/`runId`）。全部复用现有 axios `http` 实例与 401 拦截器，错误体 `{error,message}` 继续由 `apiErrorMessage` 解析；`evalFormat.js` 新增 `EVAL_SUITE_ID_RE`、`EVAL_CASE_ID_RE`、`canaryWebhookMeta(status)`。
- **字段适配（以实际 DTO / 后端代码为准）**：`SuiteDetail` 仅返回 `id/name/version/description/cases/hash/valid/errors/source/customCaseCount/customCaseIds`（不含 `SuiteSummary` 的 `caseCount/categories/risks` 与套件级 `gate`），套件抽屉/运行弹窗从 `cases` 派生 caseCount/categories/risks，弹窗明确标注「留空继承套件/全局默认（SuiteDetail 不返回 gate 字段）」；`SuiteSummary` 与 `SuiteDetail` 均已含 `customCaseCount/customCaseIds`（前端仍 `Number(...)`/数组安全读取）；`RunSummary` 不含 `passAtK/passHatK/safety`，运行列表仅展示 `pass@1/coverage/counts/gate` 等摘要字段，pass@k、安全、成本、延迟在运行详情展示；`SliceMetrics` 无切片安全字段；运行列表接口无 total，顶部 RUNS 统计为已加载数量（`N+` 表示仍有更多）；`CanaryStatus.lastEvent/recentEvents` 与 `CanaryEventView` 字段按 `EvalCanaryModels` 安全读取（`alertReasons` 默认 `[]`、`webhookStatus/webhookError/passAt1/gatePassed` 可空）。

已知限制：`RunSummary` / `SliceMetrics` 字段缺失如上；自定义 case 编辑锁定原 suiteId 与 case.id（不支持跨套件移动或改 id），编辑模式不重新脱敏；P2-A A/B Experiments 目前仅后端 API（本前端未新增 A/B 实验创建/对比页面）；P2-B 人工复核为单 trial 单条（后写覆盖，无历史/多评审/仲裁 UI）；校准摘要卡只针对当前 run、未做按 suite 选择器/自动轮询/导出/图表，Cohen κ 为 null 时显示 `—`（小样本/单类别退化不可判定）；Canary 事件表最长 20 条（`limit=20`，后端支持 1..100），不做自动轮询（打开弹窗/手动刷新/触发后刷新）；Canary 的 `running` 反映本实例监控、共享 Redis 锁或共享运行态 `harness:eval:canary:current`（`currentRunId/startedAt/trigger/ownerInstance/status` 可跨副本读取；重启本地监控仍会丢失进行中标记；Redis 不可用时锁与运行态降级内存），前端仅反映打开/刷新时的快照；未做真实浏览器 E2E 点击冒烟（需连接后端、登录态与真实 LLM 运行），仅通过 `npm run build` 与静态检查；标签页隐藏时轮询暂停，恢复后下一次 2s tick 继续。建议 owner 重启前端后点验：① mofete 登录侧栏出现「评测」且用户角色 `EVAL USER`、可访问 `/eval`；admin/Cruise 无评测菜单、直达 `/eval` 被重定向 `/`、登录后 `redirect=/eval` 亦回到 `/`；② 顶部指挥条「＋ 回灌用例」/ Trial 抽屉「生成评测用例草稿」/ Trials 行「转用例」打开草稿弹窗，Trial 来源自动生成、Trace/Session 输入后生成，脱敏提示与来源摘要展示，编辑表单/高级 JSON 后保存 → Toast 成功 → 套件列表出现自定义套件/case（`自定义 +N`），套件抽屉看到 `自定义` badge 并「编辑」（修改后 Toast 更新、版本递增并刷新列表/详情）与删除（悬浮 Confirm 确认后列表/详情刷新），再用该套件发起评测可在 `EvalRunDialog` 选择自定义 case 并运行；③ `CANARY · ON/OFF` 状态、打开 Canary 弹窗查看配置/事件、点「立即运行 Canary」成功（或并发 409 提示）并打开对应运行详情；④ 打开 Trial 抽屉查看/保存/覆盖/删除人工复核（通过/不通过、humanScore、note），观察运行详情「Judge 校准摘要」的 reviewedCount/coverage/agreement/κ/混淆矩阵更新与空态/错误态；⑤ hover/focus 查看新字段/按钮/印章解释（脱敏类别、草稿字段、Canary 字段、自定义用例、baseline Canary 提示、人工复核/校准指标）与 Tooltip 翻转/clamp；⑥ Toast 2.5s 平滑消失/悬停暂停/错误重试、Confirm 悬浮卡片（Esc/点击外部/loading）、评测列表在桌面视口内的主要高度。

### 聊天引用展示（`ChatView.vue` + `CitationsPanel.vue`）

- 非流式 `chatWithContext`：把 `AgentLoopResult.citations` 写入对应 assistant 消息（`m.citations`）和 `lastResult.citations`；旧后端无该字段时默认为 `[]`。
- 流式 `/api/chat/stream`：从 `done` 事件读取 `payload.citations` 并挂到当前 assistant 气泡与 `lastResult.citations`（`clarification` 的 `done` 也为 `[]`）；同时兼容 `clarification` 事件（把澄清问题显示到气泡中）。
- `CitationsPanel.vue`：统一到全局 token / `meta-tag` 风格，展示 `[n]`、标题、sectionPath、collection、score、documentId/chunkId/wikiId 缩写（含完整值 tooltip）；wiki 引用通过 `sourceRefs` 折叠明细展示来源列表；默认展示前 3 条，可展开全部/收起；空列表不渲染。
- `lastResult` 详情区保留引用数量与标题摘要列表；不破坏原有 token 渲染、工具 chips、错误提示与历史消息加载；`ChatView` 卸载时中止进行中的 SSE 流并清理超时定时器。

### 停止生成（`ChatView.vue` + `client.js`）

- 运行中 `composer bar` 在发送按钮旁显示显眼的 danger「■ 停止生成」按钮（`aria-label="停止生成"`，`stopping` 时禁用并显示「停止中…」）；发送按钮运行中仍显示禁用的「运行中…」。`Ctrl/⌘+Enter` 发送不变。
- `stop()` 防重入：置 `stopping=true` / `userStopped=true`，调用 `stopChatStream(sessionId)`（`POST /api/chat/stream/stop`，body `{sessionId}`）；`sessionId` 为空时跳过 API 直接本地 abort；无论 API 成功/失败都会 abort 当前 `AbortController`（仅 abort 当前轮次，避免误伤下一轮），API 失败以 `toast.err` 提示但仍本地停止。
- `send()` 每轮使用一个 `AbortController` 同时覆盖流式 fetch 与 context 模式 axios（`chatWithContext(..., { signal })`）；流式 reader 收到后端 `cancelled` SSE 事件（`{sessionId, cancelled:true}`）时标记 `assistantMsg.stopped=true` 并干净结束循环（不抛错）；`AbortError/CanceledError` 在 `userStopped` 时不再弹「请求失败」，保留已生成部分文本（空内容则移除占位助手气泡），并用一次 `toast.info('已停止生成')`（2.5s 悬浮、去重）提示。
- 已停止的 assistant 气泡显示克制的小标记「■ 已停止」；`lastResult` 标记 `stopped=true`，详情摘要显示「已停止」而非「失败」，不显示大红色错误块（若已收到统计则保留 token/cost，未收到则为 0）。
- `finally` 统一清理：`clearTimeout`、`loading=false`、`stopping=false`、`userStopped=false`、`activeController=null`，用户可立即发送下一条；卸载时若仍在运行会先调用 `stopChatStream(sessionId)` 再 abort，避免后端继续生成。
- 部分回复持久化：后端取消时若已有流式 `partialText` 会保存一条 assistant 消息（仅一次）并记录一次 cancelled trace 与估算成本；空部分不保存 assistant（保留已保存的 user 消息）。刷新会话（`GET /api/sessions/{id}/messages`）看到的文本与停止时前端已显示内容一致，不会重复追加。
- 后端契约：`POST /api/chat/stream/stop`（需登录，`/api/chat/stream` 为精确匹配不覆盖 `/stop`；SecurityConfig 无需改动），body `{"sessionId":"..."}`；空 `sessionId` → 400 `{error:"bad_request", message:"sessionId 不能为空"}`；命中活跃 run → 200 `{stopped:true, sessionId}`（标记 cancelled、向 SSE 发 `cancelled` 事件并完成 emitter、`Disposable.dispose()` 取消上游 Flux、保存部分回复/记录 trace/清理 registry，仅一次终结）；无活跃 run/已完成/非本人 → 200 `{stopped:false, sessionId}`（幂等）。
- Agent Loop 硬约束事件：后端达到 `max-turns` / `max-tool-calls` / 请求 token 或费用预算时，流式先发 `limit` 事件（`{sessionId, type, limit, message}`），再发正常 `done` 事件（带 `limitReached=true`、`limitType`、`limit`、`error` 及累计 tokens/cost）并正常 complete，已生成 token 文本保留；当前 `ChatView` 尚未单独渲染 `limit` 事件（未知事件被忽略，流会将该轮视为正常结束并保留部分文本）。
- 限制：流式 `POST /api/chat/stream` 为完整真取消（dispose 上游 Reactor Flux、停止后续 token/工具与 done）。`showContext` 打开的同步 `POST /api/chat-with-context` 走 `AgentEngine.execute` 的可取消句柄（标记 cancelled + 中断执行线程 + 检查点中止，取消后不再保存/计费），但已经进入阻塞的同步 `chatModel.call()` 或正在执行的同步工具无法瞬时中断；前端会立刻 abort 并恢复输入，后端待调用返回后丢弃结果、不保存助手消息（若停止请求早于同步 run 注册或调用已完成，则可能已保存完整回复）。正在执行的流式工具回调同样无法瞬时打断，但取消后不会继续后续工具/回答。

### 工具执行审批弹窗（`ChatView.vue` + `AppModal`）

- **触发**：DEFAULT 权限模式下，后端执行需要审批的工具前会在同一 SSE 流发送 `approval_required` 事件
  （payload：`approvalId/toolName/category/arguments(脱敏截断)/timeoutSeconds/message/sessionId/requestedAt`），
  并在该 SSE 流上暂停等待（不阻塞前端读取循环，也不阻塞其他事件处理）。`ChatView` 把请求加入 `approvals`
  队列（按 `approvalId` 去重；同一 run 后端串行等待，因此通常仅一条），当前队首通过 `AppModal`（`persistent`）
  展示：标题含工具名、metadata 显示 `TOOL/CATEGORY/TIMEOUT`（250ms 定时器驱动剩余秒数倒计时，到 0 显示
  「已超时，等待服务端结束…」且禁用按钮）、脱敏参数摘要 `JSON.stringify` 截断展示、说明文字、
  `允许执行`/`拒绝` 按钮。
- **决策提交**：点击调用 `resolveToolApproval(approvalId, decision)` → `POST /api/chat/approvals/{approvalId}`
  body `{decision:'approve'|'deny'}`；`approvalSubmitting` 防重复点击并显示「处理中…」。成功即移除当前审批并
  按结果 Toast（允许 `toast.ok` / 拒绝 `toast.info`）；404/409（已处理/超时/失效）移除并 `toast.warn`；
  其他错误 `toast.err` 并保留弹窗可重试。后端状态终结后也会在同条 SSE 发送 `approval_resolved`
  （`approvalId/toolName/status`），前端按 `approvalId` 幂等移除并提示 `TIMEOUT`（`toast.warn`）/
  `CANCELLED`（`toast.info`）等结果，避免与点击反馈重复。
- **清理**：点击「停止生成」、`send()` 结束/异常 `finally`、SSE `done`/`cancelled`/`error` 后流结束、
  切换到不同会话、组件卸载时均调用 `clearApprovals()` 关闭弹窗并清理倒计时定时器；后端在停止/取消/SSE
  断开时同步取消审批等待并清理 pending 登记。同步 `chatWithContext` 无审批通道，后端默认拒绝需要审批的工具
  并在最终结果中体现错误，不弹审批面板。
- **验证说明**：仓库无前端单元测试基础设施，本次通过 `npm run build`（Vite 构建通过）与产物静态检查
  （`dist` 中包含 `approval_required`/`approval_resolved`/`resolveToolApproval` 与审批文案）验证；
  未做连接真实后端/LLM 的浏览器 E2E 点击冒烟。

### 工具错误分类 / 工具级重试 / 幂等日志对前端的影响（P0 batch 2B）

- **无需前端改动**：SSE 事件协议保持不变（`token`/`tool`/`session`/`limit`/`done`/`approval_required`/
  `approval_resolved`/`cancelled`/`error`），`tool` 事件仍只含 `{name}`；`ToolResult` 新增的 `error_type`
  与适配器错误文本标记 `Error: [errorType=..., retryable=...]` 仅进入模型上下文/后端日志/trace/journal，
  不改变前端解析逻辑与现有展示。`ChatView` 的审批弹窗、停止生成、token 统计与工具 chips 行为不变。
- **后端行为变化（用户可感知但不改前端契约）**：只读工具（`read_file`/`glob`/`grep`/`memory_search`/
  技能/知识检索等）遇到 `TRANSIENT` 失败会自动重试（默认总共 2 次尝试，退避 200ms 起指数封顶 2s），
  成功后模型继续；写工具/副作用工具（`write_file`/`bash`/MCP/需审批工具）不会自动重试，失败后由模型
  决定是否重新发起；相同写调用在同一 run 内重复执行会命中幂等 journal 返回缓存结果或被拒绝（并发
  `RUNNING`/此前 `FAILED` 会返回明确错误给模型），不会再产生重复副作用。
- **审批交互**：重试仅对免审批只读工具生效，审批拒绝/超时/取消永不重试；每次物理重试仍会经过相同权限
  检查，不会绕过审批。审批弹窗仍只对需要审批的工具弹出。
- **Schema 校验失败**：模型传入缺失必填/类型错误/未知字段/越界参数时，工具不会被执行，模型收到
  `Error: [errorType=VALIDATION, retryable=false] ...` 并在下一轮自行修正；前端无需展示额外 UI。
- **新增可观测数据**：后端写入 `harness_tool_invocation`（每次工具调用状态/尝试次数/错误类型/脱敏参数与
  结果）与 `tool_call` trace 事件；P1 起新增 Micrometer 指标 `uct8086.tool.invocations`（tool/category/
  outcome/可选 error_type）、`uct8086.tool.duration`、`uct8086.tool.retries`、`uct8086.tool.approvals`、
  `uct8086.tool.error_types`，以及 Agent 限额 `uct8086.agent.limits`、模型重试 `uct8086.agent.model_retries`、
  子代理 `uct8086.subagent.events`、Canary `uct8086.eval.canary.runs`、僵死清理
  `uct8086.tool.invocation.stale_cleaned`（P0 的 `harness.tool.*` 保留兼容）；指标清单/PromQL/PostgreSQL SQL 报表与
  Trace 排障见 [observability.md](./observability.md)。前端目前无 journal 查询页面（可留待后续管理台/审计 UI）。

### P1 阶段 B 对前端的影响（无代码改动）

- **审批 UI 不变**：`ChatView` 仍使用 `AppModal` 展示 `approval_required` / `approval_resolved` 与允许/拒绝按钮；
  审批状态为后端单实例内存，前端按 `approvalId` 幂等清理，失败/超时/取消仍以 Toast 提示。
- **错误类型展示不变**：`ToolResult.error_type` 与适配器错误文本 `Error: [errorType=..., retryable=...]` 只进入
  模型上下文/后端日志/trace/journal，不改变 SSE 协议或前端 `tool` 事件；工具级别的自动重试仅对免审批只读工具生效。
- **新指标不新增前端页面**：P1 指标通过 `/actuator/prometheus` 与 PostgreSQL 报表消费，本文档与
  [observability.md](./observability.md) 记录指标口径；`ChatView` 的 `limit` 事件展示仍为后续项（当前忽略未知事件，
  保留部分文本并正常结束流）。

### API Client（`src/api/client.js`）

保持原有导出与请求/数据结构不变。保留旧导出 `ingestKnowledge(content, metadata)` 与 `searchKnowledge(q, topK)` 兼容，包含：

- 文档：`ingestKnowledgeDocument(payload)`、`listKnowledgeDocuments(params)`、`getKnowledgeDocument(id)`、`deleteKnowledgeDocument(id)`、`reindexKnowledgeDocument(id)`
- 检索：`searchKnowledge(q, topK, { collection, documentId })`
- Wiki：`listWikiPages(params)`、`getWikiPage(id)`、`buildWikiPage(payload)`、`rebuildWikiPage(id, payload)`、`deleteWikiPage(id)`
- 迁移：`migrateLegacyKnowledge({ limit, dryRun })`（请求超时放宽到 10 分钟以覆盖批量 embedding）
- 评测：`listEvalSuites()`、`getEvalSuite(id)`、`listEvalRuns(params)`、`getEvalRun(id, params)`、`listEvalTrials(runId, params)`、`getEvalTrial(id)`、`startEvalRun(payload)`、`cancelEvalRun(id, reason?)`、`rescoreEvalRun(id)`（超时放宽到 5 分钟）、`resumeEvalRun(id)`（GET 参数用 `params`，POST body；错误统一由 `apiErrorMessage` 解析）；B1/B2 新增：`draftEvalCase(payload)`、`listEvalCases(params)`、`saveEvalCase(payload)`、`updateEvalCase(caseId, payload, suiteId?)`、`deleteEvalCase(caseId, suiteId?)`、`getEvalCanaryStatus()`、`runEvalCanary()`、`listEvalCanaryEvents(params)`；P2-B 新增：`getEvalJudgeReview(trialId)`、`saveEvalJudgeReview(trialId, payload)`、`deleteEvalJudgeReview(trialId)`、`getEvalCalibration(params)`
- 记忆：`listMemory` / `addMemory` / `updateMemory` / `deleteMemory` / `searchMemory` / `consolidateMemory`（`MemoryView` 的新增表单使用 `addMemory`；后端 `POST /api/memory/reorganize`、`GET /api/memory/{id}/history`、`POST /api/memory/{id}/restore` 尚未在前端 client/UI 接入）
- 对话停止：`stopChatStream(sessionId)` → `POST /chat/stream/stop`；`chatWithContext(prompt, sessionId, additionalContext, options?)` 支持传入 `{ signal }` 以便 context 模式本地中止
- 工具审批：`resolveToolApproval(approvalId, decision)` → `POST /chat/approvals/{approvalId}`（body `{decision}`，`decision` 为 `'approve'|'deny'`）
- 错误提示统一使用 `e.response?.data?.message || e.response?.data?.error || e.message`（`apiErrorMessage`）

## 启动

**前置条件：** Node.js 18+（Windows 建议用 nvm-windows 管理版本）

```bash
# 进入 web 目录
cd web

# 安装依赖
npm install

# 启动开发服务器（端口 5173）
npm run dev
```

访问 `http://localhost:5173`。Vite 自动将 `/api` 请求代理到 `http://localhost:9081`（后端），开发环境无跨域问题。

## 生产构建

```bash
cd web
npm run build     # 输出到 dist/
```

生产部署推荐使用容器化方案：`web/Dockerfile` 使用 Node + pnpm 构建静态资源，再由 `nginx:1.27-alpine` 托管，并通过 `web/nginx.conf` 实现 SPA fallback 与 `/api` 反向代理（含 SSE `/api/chat/stream` 的关闭缓冲、长超时透传）。前端 `src/api/client.js` 的 `baseURL` 为相对路径 `/api`，SSE 请求也使用相对路径 `/api/chat/stream`，因此生产环境无需写死 `localhost`，同源经 Nginx 访问即可。详见 [deployment.md](./deployment.md)。

## 目录结构

- **assets/styles.css** — 全站设计系统（tokens、字体栈、纹理、公共类、动效、可访问性、Markdown 样式）
- **router/index.js** — 路由、登录守卫、`document.title`、导航元数据（`title/icon/code`）
- **api/client.js** — Axios 封装，所有请求走 `/api` 代理到后端 9081 端口（知识库文档/检索/Wiki/迁移 API 已全部接入）
- **composables/useOverlayBehavior.js** — Modal / Drawer / Confirm 共享的浮层栈、focus trap、ESC、焦点恢复与可选滚动锁（`lockScroll`，Confirm 传 `false`）
- **composables/useToast.js** — 全局单例 Toast store（默认 2.5s、去重、最多 4 条、悬停暂停/续计、action、定时器清理）
- **composables/useTooltip.js** — 全局单例 Tooltip 控制器（激活锚点状态，由 `TooltipHost` 统一渲染/定位/监听）
- **composables/useEvalPolling.js** — 评测工作台固定间隔轮询（active 开关、页面隐藏跳过、防重叠、卸载清理）
- **composables/useEvalSuites.js / useEvalRuns.js** — 评测套件/详情抽屉与运行台账/详情/基线状态（序列号忽略过期响应、轮询编排、卸载清理）
- **composables/useEvalRunActions.js** — 运行取消/恢复/重评流程与 `ConfirmDialog` 状态、loading、Toast 反馈
- **components/ui/** — `AppModal.vue`、`AppDrawer.vue`、`ConfirmDialog.vue`、`ToastHost.vue`、`AppTooltip.vue`、`TooltipHost.vue`、`PageHeader.vue`、`EmptyState.vue`、`AppTabs.vue`
- **components/** — `Markdown.vue`、`CitationsPanel.vue`（聊天参考来源卡片）
- **components/skills/** — `SkillEditDialog.vue`（技能分类/路由元数据编辑弹窗：只读 name、content 保留、PATCH 部分更新、404 刷新动作）
- **components/knowledge/** — `KnowledgeDocumentsPanel.vue`、`DocumentIngestForm.vue`、`DocumentDetailDrawer.vue`、`KnowledgeSearchPanel.vue`、`KnowledgeWikiPanel.vue`、`WikiBuilderForm.vue`、`WikiDetailDrawer.vue`、`KnowledgeMigratorPanel.vue`
- **components/eval/** — `EvalLedgerHeader.vue`、`EvalSuitePanel.vue`、`EvalSuiteDrawer.vue`、`EvalRunsPanel.vue`、`EvalRunDetail.vue`、`EvalMetricsGrid.vue`、`EvalGatePanel.vue`、`EvalSlicesTable.vue`、`EvalBaselinePanel.vue`、`EvalTrialsTable.vue`、`EvalTrialDrawer.vue`、`EvalRunDialog.vue`、`EvalCaseDraftDialog.vue`（B1 回灌草稿弹窗 + P2-A 自定义用例 edit 模式）、`EvalCanaryDialog.vue`（B2 Canary 状态/事件/手动触发）、`EvalVerdictBadge.vue`
- **views/** — 页面组件（`ChatView` 对话、`KnowledgeView` 知识库工作台、`EvaluationView` 评测工作台、`SkillsView`、`MemoryView`、`McpView`、`SettingsView`、`ToolsView`、`LoginView`）
- **utils/** — `format.js`（时间/费用等）、`display.js`（错误信息、引用/分数/ID 缩写、ID 列表解析、状态徽标与状态说明）、`skills.js`（技能分类展示 token / `大类/子类` 简写拆分）、`evalFormat.js`（评测格式化 / verdict·status·gate·trace 映射 / counts 分布 / delta / 自定义 suite·case id 正则 / canary webhook status 映射）、`evalGlossary.js`（评测指标/门禁/基线/表单/回灌/脱敏/Canary/自定义用例编辑/人工复核/校准解释单一来源，341 条）

## 质量约定

- SFC 顺序统一 `<script setup>` → `<template>` → `<style scoped>`；Composition API；派生数据使用 `computed`（过滤/视图模型不放在模板里）；事件/副作用在 `onBeforeUnmount` 清理；不改变后端 API 契约与数据结构。
- 不引入任何外链字体 / 图片 / 脚本；构建产物输出到 `web/dist`（已被 `web/.gitignore` 忽略）。
- 已通过 `npm run build`（Vite production build）与 `git diff --check` 静态检查；未做真实浏览器 E2E 点击冒烟（需连接后端与登录态）。全站未引入原生 `confirm()/alert()/prompt()`（Confirm 自身实现除外），无外链字体/图片/资源；模板无 `.notice` 内联提示条残留（旧 `.notice` CSS 仅历史兼容保留）。C 阶段新增 `EvalCaseDraftDialog.vue` / `EvalCanaryDialog.vue` 均复用 `AppModal`/`AppTooltip`/`ConfirmDialog`/`useToast`/`EmptyState`，未引入新 UI 库或外链资源；`evalGlossary.js` 新 key 引用经 Node 脚本校验无缺失。
