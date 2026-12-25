import { createRouter, createWebHistory } from 'vue-router'
import { getCurrentUser } from '@/api/client'

const routes = [
  { path: '/login', name: 'login', component: () => import('@/views/LoginView.vue'), meta: { title: '登录', public: true } },
  { path: '/', name: 'chat', component: () => import('@/views/ChatView.vue'), meta: { title: '对话', icon: '💬', code: 'CHAT' } },
  // 会话管理已合并进首页对话（ChatView），保留旧路径重定向以免书签失效
  { path: '/sessions', redirect: '/' },
  { path: '/tools', name: 'tools', component: () => import('@/views/ToolsView.vue'), meta: { title: '工具', icon: '🔧', code: 'TOOL' } },
  { path: '/skills', name: 'skills', component: () => import('@/views/SkillsView.vue'), meta: { title: '技能', icon: '⚡', code: 'SKILL' } },
  { path: '/memory', name: 'memory', component: () => import('@/views/MemoryView.vue'), meta: { title: '记忆', icon: '🧠', code: 'MEM' } },
  { path: '/knowledge', name: 'knowledge', component: () => import('@/views/KnowledgeView.vue'), meta: { title: '知识库', icon: '📚', code: 'KNOW' } },
  { path: '/mcp', name: 'mcp', component: () => import('@/views/McpView.vue'), meta: { title: 'MCP', icon: '🔌', code: 'MCP' } },
  { path: '/eval', name: 'eval', component: () => import('@/views/EvaluationView.vue'), meta: { title: '评测', icon: '🧪', code: 'EVAL', evalOnly: true } },
  { path: '/settings', name: 'settings', component: () => import('@/views/SettingsView.vue'), meta: { title: '设置', icon: '⚙️', code: 'SET' } },
  // Catch-all: unknown paths redirect to home (guard still applies for auth).
  { path: '/:pathMatch(.*)*', name: 'not-found', redirect: '/' }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

// Global guard: redirect to /login when not authenticated (except public routes).
// The redirect carries the intended destination so login can return the user there.
// Routes marked `evalOnly` additionally require the backend-provided `canEvaluate`
// flag (allow-listed eval users such as mofete); other logged-in users are sent
// home instead of seeing evaluation data. The redirect target is never evalOnly,
// so the guard cannot loop.
router.beforeEach(async (to) => {
  if (to.meta.public) {
    return true
  }
  try {
    const user = await getCurrentUser()
    if (to.meta.evalOnly && user?.canEvaluate !== true) {
      return { path: '/' }
    }
    return true
  } catch (e) {
    return { path: '/login', query: to.fullPath !== '/' ? { redirect: to.fullPath } : {} }
  }
})

router.afterEach((to) => {
  document.title = `${to.meta.title || ''} · UCT8086-AI`
})

export default router
