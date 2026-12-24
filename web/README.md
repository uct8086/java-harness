# uct8086-ai-web

UCT8086-AI Agent Harness 的 Web 界面（Vue 3 + Vite），对接 `java-harness` 后端的 `HarnessController` REST API（`/api`）。

界面采用统一的 **Archive / Signal Console** editorial-tech 设计系统（深墨侧栏 + 暖纸主画布、深青/琥珀强调色、衬线标题 + 等宽元数据、纯 CSS 纹理；本地字体栈，无外链字体/图片/脚本）。公共组件与浮层可访问性行为位于 `src/components/ui/` 与 `src/composables/`，详见 `docs/web-frontend.md`。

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
| `/` 对话 | `POST /api/chat/stream`、`POST /api/chat-with-context`、`GET /api/sessions/{id}/messages` | 聊天气泡流（按会话持久化历史）、SSE 流式输出、工具调用记录与 Token 消耗、参考来源引用、代码块一键复制 |
| `/sessions` | `GET/POST/DELETE /api/sessions` | 会话增删查（新建弹窗、删除确认） |
| `/tools` | `GET /api/tools` | 工具注册表（过滤 + 卡片网格） |
| `/skills` | `GET/POST /api/skills` | 技能列表与 Markdown 预览（抽屉）、新增技能弹窗 |
| `/memory` | `GET/POST/PUT/DELETE /api/memory`、`GET /api/memory/search`、`POST /api/memory/consolidate` | 持久化记忆（搜索、新增/编辑弹窗、删除确认、手动总结） |
| `/knowledge` | 知识库 v2 API（文档/检索/Wiki/迁移） | 知识档案馆工作台（四 tab、文档写入弹窗、详情抽屉、检索、LLM Wiki、旧数据迁移） |
| `/mcp` | MCP API | MCP 服务器配置（弹窗表单、启停、删除确认）与活跃工具列表 |
| `/settings` | `GET/PUT /api/permission/mode`、`GET /api/cost/total` | 权限模式（单选卡片）与累计费用 |
| `/login` | `POST /api/auth/login` | 登录（Cookie Token 认证） |

## 技术栈

- Vue 3（`<script setup>` 组合式 API）
- Vue Router 4（登录守卫 + 重定向）
- Vite 5（含 `/api` 代理）
- Axios
- marked + DOMPurify（Markdown 渲染与消毒）
