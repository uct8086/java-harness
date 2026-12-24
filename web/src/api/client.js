import axios from 'axios'

// All requests go through the Vite dev proxy (/api -> http://localhost:9081),
// so the same origin is used in both dev and production (if served by the backend).
const http = axios.create({
  baseURL: '/api',
  timeout: 120000,
  withCredentials: true, // send/receive the auth_token cookie
  headers: { 'Content-Type': 'application/json' }
})

// On 401 (unauthenticated), redirect to the login page.
http.interceptors.response.use(
  (response) => response,
  (error) => {
    if (error.response && error.response.status === 401) {
      const current = window.location.pathname
      if (current !== '/login') {
        window.location.href = '/login'
      }
    }
    return Promise.reject(error)
  }
)

// ---------- Auth ----------
export const login = (username, password) =>
  http.post('/auth/login', { username, password }).then(r => r.data)

export const logout = () =>
  http.post('/auth/logout').then(r => r.data)

export const getCurrentUser = () =>
  http.get('/auth/me').then(r => r.data)

// ---------- Agent Engine ----------
export const chat = (prompt, sessionId) =>
  http.post('/chat', { prompt, sessionId }).then(r => r.data)

export const chatWithContext = (prompt, sessionId, additionalContext) =>
  http.post('/chat-with-context', { prompt, sessionId, additionalContext }).then(r => r.data)

// ---------- Sessions ----------
export const listSessions = (offset = 0, limit = 20) =>
  http.get('/sessions', { params: { offset, limit } }).then(r => r.data)

export const createSession = (name) =>
  http.post('/sessions', null, { params: name ? { name } : {} }).then(r => r.data)

export const deleteSession = (id) =>
  http.delete(`/sessions/${id}`).then(r => r.data)

export const getSessionMessages = (id) =>
  http.get(`/sessions/${id}/messages`).then(r => r.data)

// ---------- Tools ----------
export const listTools = () =>
  http.get('/tools').then(r => r.data)

// ---------- Permission ----------
export const getPermissionMode = () =>
  http.get('/permission/mode').then(r => r.data.mode)

export const setPermissionMode = (mode) =>
  http.put('/permission/mode', null, { params: { mode } }).then(r => r.data.mode)

// ---------- Cost ----------
export const getTotalCost = () =>
  http.get('/cost/total').then(r => r.data)

export const getSessionCost = (sessionId) =>
  http.get(`/cost/session/${sessionId}`).then(r => r.data)

// ---------- Skills ----------
export const listSkills = () =>
  http.get('/skills').then(r => r.data)

export const addSkill = (name, description, content) =>
  http.post('/skills', { name, description, content }).then(r => r.data)

export const getSkill = (name) =>
  http.get(`/skills/${name}`).then(r => r.data)

// ---------- Memory ----------
export const listMemory = () =>
  http.get('/memory').then(r => r.data)

export const addMemory = (category, content) =>
  http.post('/memory', { category, content }).then(r => r.data)

export const updateMemory = (id, category, content) =>
  http.put(`/memory/${id}`, { category, content }).then(r => r.data)

export const deleteMemory = (id) =>
  http.delete(`/memory/${id}`).then(r => r.data)

export const consolidateMemory = () =>
  http.post('/memory/consolidate').then(r => r.data)

export const searchMemory = (keyword) =>
  http.get('/memory/search', { params: { keyword } }).then(r => r.data)

// ---------- Knowledge (RAG v2: MySQL truth source + isolated vector table) ----------
export const ingestKnowledgeDocument = (payload) =>
  http.post('/knowledge/ingest', payload).then(r => r.data)

// Backwards-compatible legacy signature: ingestKnowledge(content, metadata).
export const ingestKnowledge = (content, metadata = {}, extra = {}) =>
  ingestKnowledgeDocument({ content, metadata, ...extra })

export const searchKnowledge = (q, topK = 5, options = {}) => {
  const params = { q, topK }
  if (options?.collection) params.collection = options.collection
  if (options?.documentId) params.documentId = options.documentId
  return http.get('/knowledge/search', { params }).then(r => r.data)
}

export const listKnowledgeDocuments = (params = {}) =>
  http.get('/knowledge/documents', { params }).then(r => r.data)

export const getKnowledgeDocument = (id) =>
  http.get(`/knowledge/documents/${encodeURIComponent(id)}`).then(r => r.data)

export const deleteKnowledgeDocument = (id) =>
  http.delete(`/knowledge/documents/${encodeURIComponent(id)}`).then(r => r.data)

export const reindexKnowledgeDocument = (id) =>
  http.post(`/knowledge/documents/${encodeURIComponent(id)}/reindex`).then(r => r.data)

// ---------- Knowledge Wiki (LLM Wiki) ----------
export const listWikiPages = (params = {}) =>
  http.get('/knowledge/wiki', { params }).then(r => r.data)

export const getWikiPage = (id) =>
  http.get(`/knowledge/wiki/${encodeURIComponent(id)}`).then(r => r.data)

export const buildWikiPage = (payload) =>
  http.post('/knowledge/wiki/build', payload, { timeout: 180000 }).then(r => r.data)

export const rebuildWikiPage = (id, payload = {}) =>
  http.post(`/knowledge/wiki/${encodeURIComponent(id)}/rebuild`, payload ?? {}, { timeout: 180000 })
    .then(r => r.data)

export const deleteWikiPage = (id) =>
  http.delete(`/knowledge/wiki/${encodeURIComponent(id)}`).then(r => r.data)

// ---------- Legacy knowledge migration (public.vector_store -> knowledge base) ----------
export const migrateLegacyKnowledge = (payload = {}) =>
  http.post('/knowledge/migrate-legacy', payload ?? {}, { timeout: 600000 }).then(r => r.data)

// ---------- MCP (Model Context Protocol) ----------
export const listMcpServers = () =>
  http.get('/mcp/servers').then(r => r.data)

export const listMcpTools = () =>
  http.get('/mcp/tools').then(r => r.data)

export const addMcpServer = (name, type, url) =>
  http.post('/mcp/servers', { name, type, url }).then(r => r.data)

export const updateMcpServer = (id, data) =>
  http.put(`/mcp/servers/${id}`, data).then(r => r.data)

export const toggleMcpServer = (id) =>
  http.put(`/mcp/servers/${id}/toggle`).then(r => r.data)

export const deleteMcpServer = (id) =>
  http.delete(`/mcp/servers/${id}`).then(r => r.data)

export const refreshMcp = () =>
  http.post('/mcp/refresh').then(r => r.data)

export default http
