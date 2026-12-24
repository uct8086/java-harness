# uct8086-ai-web

UCT8086-AI Agent Harness 的 Web 界面（Vue 3 + Vite），对接 `java-harness` 后端的 `HarnessController` REST API（`/api`）。

界面采用统一的 **Archive / Signal Console** editorial-tech 设计系统（深墨侧栏 + 暖纸主画布、深青/琥珀强调色、衬线标题 + 等宽元数据、纯 CSS 纹理；本地字体栈，无外链字体/图片/脚本）。公共组件与浮层可访问性行为位于 `src/components/ui/` 与 `src/composables/`，详见 `docs/web-frontend.md`。

全站提示条统一为悬浮 Toast（`useToast` + `ToastHost`，默认 2.5s 平滑关闭，支持“重试” action、悬停暂停、去重与最多 4 条）；删除/取消等确认统一为右下角悬浮 `ConfirmDialog`（保留原有 props/emits，不锁滚动）；评测页所有指标/门禁/表单字段通过共享 `AppTooltip` + `TooltipHost` 提供 hover/focus 解释（文案集中在 `src/utils/evalGlossary.js`）。

## 前置条件

- Node.js 18+（含 npm）
- 后端 `java-harness` 已启动并在 `http://localhost:9081` 提供服务

## 安装与运行

```bash
cd web
npm install
npm run dev
```

开发服务器默认在 `http://localhost:5173`。

## 与后端的联调

开发时无需处理跨域：`vite.config.js` 已配置代理，将 `/api` 转发到 `http://localhost:9081`。
直接启动后端 Spring Boot 应用，再 `npm run dev` 即可。

## 构建生产包

```bash
npm run build      # 输出到 dist/
npm run preview    # 本地预览构建产物
```

如需让 Spring Boot 直接托管前端，把 `dist/` 内容放到后端静态资源目录，并保证所有请求前缀为 `/api`。

## 功能页面

| 路由 | 对接接口 | 说明 |
|------|----------|------|
| `/` 对话 | `POST /api/chat/stream`、`POST /api/chat/stream/stop`、`POST /api/chat-with-context`、`GET /api/sessions/{id}/messages` | 聊天气泡流（按会话持久化历史）、SSE 流式输出、运行中「■ 停止生成」真取消（后端取消上游 Flux、保存已生成部分回复，刷新会话一致）、工具调用记录与 Token 消耗、参考来源引用、代码块一键复制；context 同步模式下停止为尽力取消（本地立即 abort，后端阻塞中的 `chatModel.call()` 待返回后丢弃结果，不保存助手消息） |
| `/sessions` | — | 重定向到 `/`（会话切换/新建已合并进首页对话） |
| `/tools` | `GET /api/tools` | 工具注册表（过滤 + 卡片网格） |
| `/skills` | `GET/POST /api/skills`、`PATCH /api/skills/{name}` | 技能列表与 Markdown 预览（抽屉）、新增技能弹窗（含可选分类/触发场景/排除边界）、编辑分类与路由元数据弹窗、按分类筛选 |
| `/memory` | `GET/POST/PUT/DELETE /api/memory`、`GET /api/memory/search`、`POST /api/memory/consolidate` | 持久化记忆（搜索、新增/编辑弹窗、删除确认、手动总结） |
| `/knowledge` | 知识库 v2 API（文档/检索/Wiki/迁移） | 知识档案馆工作台（四 tab、文档写入弹窗、详情抽屉、检索、LLM Wiki、旧数据迁移） |
| `/mcp` | MCP API | MCP 服务器配置（弹窗表单、启停、删除确认）与活跃工具列表 |
| `/eval` | 评测 API（`/api/eval/*`：套件/运行/ Trials/取消/恢复/重评） | 评测测量台账工作台（紧凑评测指挥条 + 列表优先全高布局、套件档案与详情抽屉、sticky 表头运行列表与自动轮询、紧凑指标/门禁/折叠切片/基线/Trials、Trial 证据抽屉、发起评测弹窗；指标/门禁/表单 hover 解释） |
| `/settings` | `GET/PUT /api/permission/mode`、`GET /api/cost/total` | 权限模式（单选卡片）与累计费用 |
| `/login` | `POST /api/auth/login` | 登录（Cookie Token 认证） |

## 技术栈

- Vue 3（`<script setup>` 组合式 API）
- Vue Router 4（登录守卫 + 重定向）
- Vite 5（含 `/api` 代理）
- Axios
- marked + DOMPurify（Markdown 渲染与消毒）
