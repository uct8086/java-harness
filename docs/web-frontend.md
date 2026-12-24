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
- **间距 / 圆角 / 阴影 / 动效**：`--space-1..8`、`--radius-xs/sm/radius/lg/xl/pill`、`--shadow-sm/shadow/lg/modal`、`--ease`、`--dur-fast/dur/dur-slow`；布局 `--page-max`、`--page-pad-x/y`、`--sidebar-w/collapsed`、`--z-sidebar/drawer/modal/toast`。

### 全局公共类

- 布局：`.page`（最大宽度 + 统一纵向间距 + 居中）、`.page-fill`（填满主区剩余高度，列表内部独立滚动）、`.page-shell`（独立带内边距的页面壳）、`.row/.col/.spread/.grow/.wrap/.muted/.mono/.serif/.small/.break/.scroll-y/.sr-only`。
- 页头：`.page-head/.page-head-compact`、`.page-head-main`、`.page-kicker`、`.page-title`、`.page-sub`、`.page-head-actions`、`.page-head-stats`、`.section-kicker/.section-title/.section-head`。
- 按钮：`.btn` + `.btn-primary` / `.btn-accent` / `.btn-ghost` / `.btn-danger` / `.btn-danger-solid` / `.btn-sm` / `.btn-icon`、`.icon-btn`；统一 hover、active、disabled / loading 状态。
- 表单：`.field`、`.label`、`.input`、`.textarea`、`.select`、`.field-hint`、`.required`、`.form-grid`、`.form-actions`、`.form-lead`；原生 `input/textarea/select` 也映射到同一 token 样式（复选框/单选框除外）。
- 容器 / 状态：`.card`、`.panel`、`.badge` + `.badge-success/warning/danger/info/accent` + `.badge-toggle`、`.meta-tag/.meta-tag-accent`、`.notice` + `.notice-ok/err/warn/info`、`.empty`、`.state-block`（`EmptyState` 使用）、`.toolbar/.toolbar-group/.filter-bar`、`.stat-grid/.stat-card`（含 ok/warn/danger）、`.stat-chip/.stamp-chip/.stamp-dot`、`.table`。
- 详情抽屉：`.meta-grid/.meta-cell`、`.detail-section/.detail-title`、`.code-block`。
- 动效 / 可访问性：页面切换 `.page-enter/leave` 过渡、列表 stagger `.stagger-item` + `--i` 延迟、`@keyframes rise-in/pulse-soft/spin`；`:focus-visible` 可见焦点、`prefers-reduced-motion` 全局降级、自定义细滚动条；`.markdown` 全站统一排版（含代码复制按钮）。

## 共享 UI 组件（`src/components/ui/`）

| 组件 | Props | Emits / Slots | 说明 |
|------|-------|---------------|------|
| `AppModal.vue` | `open`、`title`、`eyebrow`、`subtitle`、`size: sm/md/lg/xl`、`persistent`、`initialFocus`（CSS 选择器） | emits `close`；slots：默认、`header`（可覆盖默认标题栏）、`footer`（可选） | `Teleport to="body"` + `Transition` + `role="dialog" aria-modal="true"` + `aria-labelledby`；ESC / 点击遮罩关闭（`persistent` 禁用全部关闭入口）；body 滚动锁；打开聚焦（默认优先聚焦 `.modal-body` 首个控件，或 `initialFocus` 指定元素）、关闭恢复触发元素焦点；Tab focus trap；监听器在 `onBeforeUnmount` 清理。组件自身 scoped 样式随 Teleport 元素保留 `data-v`，slot 内使用全局 `styles.css` 类。 |
| `AppDrawer.vue` | `open`、`title`、`eyebrow`、`subtitle`、`size: md/wide/xl`、`persistent` | emits `close`；slots：默认、`header`、`footer`（可选） | 右侧详情抽屉，复用同一套 `useOverlayBehavior`（ESC、滚动锁、focus trap、焦点恢复）。替换旧 `KnowledgeDrawer.vue`（已删除，无遗留引用）。 |
| `ConfirmDialog.vue` | `open`、`title`、`eyebrow`、`message`、`confirmText`、`cancelText`、`danger`、`loading` | emits `confirm` / `cancel`；默认 slot 可替换 message | 基于 `AppModal`（size sm、`initialFocus=".confirm-cancel"` 默认聚焦取消、`loading` 时 `persistent` 禁止关闭并显示“处理中…”）；替代全部原生 `confirm()` / `alert()` / `prompt()`。 |
| `PageHeader.vue` | `kicker`、`title`（必填）、`description`、`compact` | slots：`actions`、`stats` | 统一页头（kicker + 衬线标题 + 描述 + 右侧操作 / 统计）。 |
| `EmptyState.vue` | `icon`、`eyebrow`、`title`、`description`、`tone: neutral/loading/error/info` | slots：默认（补充内容）、`action` | 统一加载 / 空 / 错误占位；loading 显示旋转指示，error 使用 `role="alert"`。 |
| `AppTabs.vue` | `items: [{ id, label, index?, hint? }]`、`ariaLabel`、`idPrefix`（默认 `tab`）；`v-model` 当前 tab id（`defineModel`） | — | 键盘可访问 tablist（←/→/Home/End 切换并移动焦点、roving tabindex、`aria-selected`/`aria-controls`/`aria-labelledby` 约定 `tab-*` 与 `panel-*`）。Knowledge 与 MCP 共用。 |

### Composable

- `src/composables/useOverlayBehavior.js`：`AppModal` / `AppDrawer` 共享的浮层可访问性行为——模块级浮层栈（嵌套时仅最上层响应 ESC / Tab）、body 滚动锁计数与恢复、打开聚焦 / 关闭恢复焦点、Tab 循环 focus trap、卸载清理。`prefers-reduced-motion` 下过渡由全局 CSS 降级。

## 应用外壳与全局布局（`App.vue`）

- 深墨色侧栏：`U8` monogram + 衬线品牌名 `UCT8086·AI` + 小字 `HARNESS / CONSOLE`；导航项按路由 `meta.title/icon/code` 生成序号 `01..08` + 标题 + 短码（`router/index.js` 保留 `icon/title` 并新增 `code`），带左侧 active 标记条与 hover 态，当前项 `aria-current="page"`；折叠按钮 `aria-expanded`（桌面收窄至 68px 只保留序号）；底部用户信息 + 退出登录。
- 主区：暖纸色 + 点阵 / 渐变纹理；`.main-scroll` 独立滚动并统一内边距；路由切换使用 `<Transition name="page" mode="out-in">` 页面过渡；登录页仍独立全屏无侧栏。
- 响应式：≤900px 侧栏转为左侧抽屉（顶部移动栏按钮打开、遮罩 / ESC / 路由切换自动关闭、`aria-expanded` / `aria-controls`），主内容不横向溢出，按钮允许换行。
- 路由保持全部现有路径与守卫逻辑（`/login` 公共页、未登录 redirect `?redirect=`、catch-all 重定向 `/`、`document.title`）；Knowledge 的 tab 保持组件本地状态，不改路由 query。

## 功能页面

| 路由 | 对接 API | 功能 |
|------|----------|------|
| `/login` | `POST /api/auth/login` | 登录（Cookie Token 认证）：深墨品牌分屏 + 暖纸表单卡，保留用户名/密码校验、错误提示、loading、redirect 与 `autocomplete` |
| `/` (ChatView) | `POST /api/chat/stream`, `POST /api/chat-with-context`, `GET /api/sessions/{id}/messages` | 对话界面：SSE 流式、工具调用记录、Token 消耗、参考来源引用（`done.citations` / `AgentLoopResult.citations`）；全高布局，消息区独立滚动、输入区固定在底部；会话切换/新建/刷新，`Ctrl/⌘+Enter` 发送；卸载时 abort 进行中的 SSE 并清理超时 |
| `/sessions` | `GET/POST/DELETE /api/sessions` | 会话增删查（分页 / 加载更多）；新建会话走 `AppModal` 表单，删除走 `ConfirmDialog` |
| `/tools` | `GET /api/tools` | 工具注册表浏览：过滤工具栏（名称/描述/类别）+ 编号卡片网格（类别、只读/可写、可选参数 badges）、空/加载/错误态 |
| `/skills` | `GET/POST /api/skills` | 技能列表 + 抽屉内 Markdown 预览；「新增技能」走 `AppModal`（name/description/content，校验与错误保留，成功后追加列表） |
| `/memory` | `GET/POST/PUT/DELETE /api/memory`, `GET /api/memory/search`, `POST /api/memory/consolidate` | 记忆查看 / 搜索 / 全部重置；新增与编辑统一走 `AppModal`（category/content），删除走 `ConfirmDialog`；保留手动 consolidate 与 notice/error |
| `/tasks` | `GET/DELETE /api/tasks` | 后台任务监控（后端接口，当前侧栏未暴露独立路由） |
| `/knowledge` | 知识库 v2 API（文档/检索/Wiki/迁移，见下表） | 「知识档案馆」工作台：紧凑页头 + 统计 chips、sticky tabs、四工作区均采用全高独立滚动布局 |
| `/mcp` | MCP API | MCP 管理：`servers/tools` 共享 `AppTabs`；新增/编辑 server 走 `AppModal`（name/type/url 校验保留），删除走 `ConfirmDialog`，保留重新连接 / toggle / 工具列表 / 加载错误 |
| `/settings` | `GET/PUT /api/permission/mode`, `GET /api/cost/total` | 权限模式与费用统计：四模式单选卡片（可访问 radio + `fieldset/legend`）、保存/禁用/loading/当前值；累计费用使用统一 stat 卡片 |

### 知识库工作台（`/knowledge`，`KnowledgeView.vue`）

页面采用全站统一的「Archive / Signal Console」视觉，页头精简为紧凑标题 + 概览统计 chips（`DOCUMENTS / WIKI / COLLECTION`）+ `WIKI AUTO-REFRESH · ON` 印章；tab 使用共享 `AppTabs`（键盘 ←/→/Home/End 切换），各面板占满剩余高度、toolbar/筛选固定顶部、列表独立滚动。四个 tab：

| Tab | 组件 | 对接 API | 能力 |
|---|---|---|---|
| 文档管理 | `knowledge/KnowledgeDocumentsPanel.vue`、`DocumentIngestForm.vue`、`DocumentDetailDrawer.vue` | `POST /api/knowledge/ingest`、`GET /api/knowledge/documents`、`GET /api/knowledge/documents/{id}`、`POST .../reindex`、`DELETE ...` | 「新增文档」打开 `AppModal` 表单（content/title/collection/visibility/metadata key-value，校验/错误保留，成功后关闭并刷新列表）；collection 过滤与分页、刷新；卡片列表 + 固定 pager；`AppDrawer` 宽版详情（文档元数据 + 正文 + 分块内容）；重建索引 / 删除均经 `ConfirmDialog` 确认 |
| 检索 | `knowledge/KnowledgeSearchPanel.vue` | `GET /api/knowledge/search?q=&topK=&collection=` | 检索表单固定顶部；query / topK（3/5/10/20）/ collection；结果区独立滚动，展示 citationId、标题、sectionPath、collection、score、documentId/chunkId、内容（可展开长文本）、完整 metadata 折叠；兼容旧 `content/metadata` |
| LLM Wiki | `knowledge/KnowledgeWikiPanel.vue`、`WikiBuilderForm.vue`、`WikiDetailDrawer.vue` | `GET /api/knowledge/wiki`、`GET .../{id}`、`POST /api/knowledge/wiki/build`、`POST .../{id}/rebuild`、`DELETE .../{id}` | status/collection/topic 过滤；列表徽标（active/stale/archived）、版本、来源数、时间；`AppDrawer` 宽版详情（Markdown 正文 + summary + sourceRefs）；「构建 Wiki 页」打开 `AppModal`（topic/title/collection/documentIds/chunkIds/visibility，构建中 loading 与错误反馈，成功后刷新列表并打开详情）；重建（LLM 耗时提示）与归档均经 `ConfirmDialog` 确认 |
| 旧数据迁移 | `knowledge/KnowledgeMigratorPanel.vue` | `POST /api/knowledge/migrate-legacy` | limit（1..500，默认 100）与 dryRun 预演；正式迁移经 `ConfirmDialog` 确认；展示 `ok/dryRun/scanned/migrated/duplicate/skippedEmpty/failed/deletedLegacy/errors`；失败/部分失败/空错误清晰提示；迁移成功后自动刷新文档与 Wiki 列表 |

组件边界：列表/筛选/分页/操作编排留在各 panel；表单与详情分别抽为独立组件（`props` 下传 / `emits` 上抛）；详情抽屉统一使用 `AppDrawer`，`DocumentDetailDrawer.vue` 与 `WikiDetailDrawer.vue` 只负责展示与操作事件。纯展示辅助函数集中在 `src/utils/display.js`（`apiErrorMessage`、`normalizeCitations`、`formatScore`、`shortId`、`truncateText`、`parseIdList`、`documentStatusClass`、`wikiStatusClass`、`wikiStatusNote`）。

### 聊天引用展示（`ChatView.vue` + `CitationsPanel.vue`）

- 非流式 `chatWithContext`：把 `AgentLoopResult.citations` 写入对应 assistant 消息（`m.citations`）和 `lastResult.citations`；旧后端无该字段时默认为 `[]`。
- 流式 `/api/chat/stream`：从 `done` 事件读取 `payload.citations` 并挂到当前 assistant 气泡与 `lastResult.citations`（`clarification` 的 `done` 也为 `[]`）；同时兼容 `clarification` 事件（把澄清问题显示到气泡中）。
- `CitationsPanel.vue`：统一到全局 token / `meta-tag` 风格，展示 `[n]`、标题、sectionPath、collection、score、documentId/chunkId/wikiId 缩写（含完整值 tooltip）；wiki 引用通过 `sourceRefs` 折叠明细展示来源列表；默认展示前 3 条，可展开全部/收起；空列表不渲染。
- `lastResult` 详情区保留引用数量与标题摘要列表；不破坏原有 token 渲染、工具 chips、错误提示与历史消息加载；`ChatView` 卸载时中止进行中的 SSE 流并清理超时定时器。

### API Client（`src/api/client.js`）

保持原有导出与请求/数据结构不变。保留旧导出 `ingestKnowledge(content, metadata)` 与 `searchKnowledge(q, topK)` 兼容，包含：

- 文档：`ingestKnowledgeDocument(payload)`、`listKnowledgeDocuments(params)`、`getKnowledgeDocument(id)`、`deleteKnowledgeDocument(id)`、`reindexKnowledgeDocument(id)`
- 检索：`searchKnowledge(q, topK, { collection, documentId })`
- Wiki：`listWikiPages(params)`、`getWikiPage(id)`、`buildWikiPage(payload)`、`rebuildWikiPage(id, payload)`、`deleteWikiPage(id)`
- 迁移：`migrateLegacyKnowledge({ limit, dryRun })`（请求超时放宽到 10 分钟以覆盖批量 embedding）
- 记忆：`listMemory` / `addMemory` / `updateMemory` / `deleteMemory` / `searchMemory` / `consolidateMemory`（`MemoryView` 的新增表单使用 `addMemory`）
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
- **composables/useOverlayBehavior.js** — Modal / Drawer 共享的滚动锁、focus trap、ESC、焦点恢复与浮层栈
- **components/ui/** — `AppModal.vue`、`AppDrawer.vue`、`ConfirmDialog.vue`、`PageHeader.vue`、`EmptyState.vue`、`AppTabs.vue`
- **components/** — `Markdown.vue`、`CitationsPanel.vue`（聊天参考来源卡片）
- **components/knowledge/** — `KnowledgeDocumentsPanel.vue`、`DocumentIngestForm.vue`、`DocumentDetailDrawer.vue`、`KnowledgeSearchPanel.vue`、`KnowledgeWikiPanel.vue`、`WikiBuilderForm.vue`、`WikiDetailDrawer.vue`、`KnowledgeMigratorPanel.vue`
- **views/** — 页面组件（`ChatView` 对话、`KnowledgeView` 知识库工作台、`SessionsView`、`SkillsView`、`MemoryView`、`McpView`、`SettingsView`、`ToolsView`、`LoginView`）
- **utils/** — `format.js`（时间/费用等）、`display.js`（错误信息、引用/分数/ID 缩写、ID 列表解析、状态徽标与状态说明）

## 质量约定

- SFC 顺序统一 `<script setup>` → `<template>` → `<style scoped>`；Composition API；派生数据使用 `computed`（过滤/视图模型不放在模板里）；事件/副作用在 `onBeforeUnmount` 清理；不改变后端 API 契约与数据结构。
- 不引入任何外链字体 / 图片 / 脚本；构建产物输出到 `web/dist`（已被 `web/.gitignore` 忽略）。
- 已通过 `npm run build`（Vite production build）；未做真实浏览器 E2E 点击冒烟（需连接后端与登录态）。
