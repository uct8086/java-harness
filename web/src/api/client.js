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

export const chatWithContext = (prompt, sessionId, additionalContext, options = {}) =>
  http.post('/chat-with-context', { prompt, sessionId, additionalContext }, options).then(r => r.data)

// Stop an in-flight chat run on the backend (true cancellation of the SSE stream).
export const stopChatStream = (sessionId) =>
  http.post('/chat/stream/stop', { sessionId }).then(r => r.data)

// Resolve a pending DEFAULT-mode tool approval.
// decision: 'approve' | 'deny'
export const resolveToolApproval = (approvalId, decision) =>
  http.post(`/chat/approvals/${encodeURIComponent(approvalId)}`, { decision }).then(r => r.data)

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

// Backwards-compatible: addSkill(name, description, content, extra?)
// `extra` may carry optional structured fields: whenToUse/whenNotToUse/category/subcategory.
export const addSkill = (name, description, content, extra = {}) => {
  const payload = { name, description, content }
  if (extra && typeof extra === 'object') {
    for (const key of ['whenToUse', 'whenNotToUse', 'category', 'subcategory']) {
      if (extra[key] !== undefined && extra[key] !== null) payload[key] = extra[key]
    }
  }
  return http.post('/skills', payload).then(r => r.data)
}

export const getSkill = (name) =>
  http.get(`/skills/${encodeURIComponent(name)}`).then(r => r.data)

// Partially update skill metadata (only the fields present in `payload` are sent):
// description / whenToUse / whenNotToUse / category / subcategory.
export const updateSkillMeta = (name, payload = {}) => {
  const body = {}
  for (const key of ['description', 'whenToUse', 'whenNotToUse', 'category', 'subcategory']) {
    if (payload[key] !== undefined && payload[key] !== null) body[key] = payload[key]
  }
  return http.patch(`/skills/${encodeURIComponent(name)}`, body).then(r => r.data)
}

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

// ---------- Evaluation (Agent evaluation V1: suites / runs / trials) ----------
export const listEvalSuites = () =>
  http.get('/eval/suites').then(r => r.data)

export const getEvalSuite = (id) =>
  http.get(`/eval/suites/${encodeURIComponent(id)}`).then(r => r.data)

export const listEvalRuns = (params = {}) =>
  http.get('/eval/runs', { params }).then(r => r.data)

export const getEvalRun = (id, params = {}) =>
  http.get(`/eval/runs/${encodeURIComponent(id)}`, { params }).then(r => r.data)

export const listEvalTrials = (runId, params = {}) =>
  http.get(`/eval/runs/${encodeURIComponent(runId)}/trials`, { params }).then(r => r.data)

export const getEvalTrial = (id) =>
  http.get(`/eval/trials/${encodeURIComponent(id)}`).then(r => r.data)

export const startEvalRun = (payload) =>
  http.post('/eval/runs', payload).then(r => r.data)

export const cancelEvalRun = (id, reason) => {
  const body = reason && String(reason).trim() ? { reason: String(reason).trim() } : {}
  return http.post(`/eval/runs/${encodeURIComponent(id)}/cancel`, body).then(r => r.data)
}

export const rescoreEvalRun = (id) =>
  http.post(`/eval/runs/${encodeURIComponent(id)}/rescore`, null, { timeout: 300000 }).then(r => r.data)

export const resumeEvalRun = (id) =>
  http.post(`/eval/runs/${encodeURIComponent(id)}/resume`).then(r => r.data)

// ---------- Evaluation B1: draft backfill + custom cases ----------
// POST /eval/cases/draft body { trialId?, traceId?, sessionId? } (priority trial > trace > session)
export const draftEvalCase = (payload = {}) => {
  const body = {}
  for (const key of ['trialId', 'traceId', 'sessionId']) {
    const value = payload?.[key]
    if (value != null && String(value).trim() !== '') body[key] = String(value).trim()
  }
  return http.post('/eval/cases/draft', body).then(r => r.data)
}

// GET /eval/cases?suiteId= -> CustomCaseView[] (suiteId omitted = all custom cases)
export const listEvalCases = (params = {}) =>
  http.get('/eval/cases', { params }).then(r => r.data)

// POST /eval/cases body { suiteId?, case, sourceTraceId?, sourceSessionId?, sourceTrialId?, overwrite? }
export const saveEvalCase = (payload = {}) =>
  http.post('/eval/cases', payload).then(r => r.data)

// PUT /eval/cases/{caseId}?suiteId= body same as saveEvalCase (case.id must match path caseId)
export const updateEvalCase = (caseId, payload = {}, suiteId) => {
  const effectiveSuiteId = suiteId || payload?.suiteId
  const params = effectiveSuiteId ? { suiteId: effectiveSuiteId } : {}
  return http.put(`/eval/cases/${encodeURIComponent(caseId)}`, payload, { params }).then(r => r.data)
}

// DELETE /eval/cases/{caseId}?suiteId= -> { deleted: true } (never deletes YAML cases)
export const deleteEvalCase = (caseId, suiteId = 'custom-cases') =>
  http
    .delete(`/eval/cases/${encodeURIComponent(caseId)}`, { params: { suiteId: suiteId || 'custom-cases' } })
    .then(r => r.data)

// ---------- Evaluation B2: synthetic canary ----------
export const getEvalCanaryStatus = () =>
  http.get('/eval/canary/status').then(r => r.data)

// POST /eval/canary/run -> { accepted: true, run: RunSummary }; concurrent run returns 409
export const runEvalCanary = () =>
  http.post('/eval/canary/run').then(r => r.data)

export const listEvalCanaryEvents = (params = {}) =>
  http.get('/eval/canary/events', { params }).then(r => r.data)

// ---------- Evaluation P2-B: LLM judge human review + calibration ----------
// GET /eval/trials/{trialId}/judge-review -> JudgeReviewView (404 when not reviewed yet)
export const getEvalJudgeReview = (trialId) =>
  http.get(`/eval/trials/${encodeURIComponent(trialId)}/judge-review`).then(r => r.data)

// POST /eval/trials/{trialId}/judge-review body { humanPass, humanScore?, note? }
// Single review per trial: the latest write overwrites reviewer info and judge snapshot.
export const saveEvalJudgeReview = (trialId, payload = {}) => {
  const body = { humanPass: payload?.humanPass === true }
  if (payload?.humanScore !== undefined && payload.humanScore !== null && payload.humanScore !== '') {
    body.humanScore = Number(payload.humanScore)
  }
  if (payload?.note !== undefined && payload.note !== null) {
    body.note = String(payload.note)
  }
  return http.post(`/eval/trials/${encodeURIComponent(trialId)}/judge-review`, body).then(r => r.data)
}

// DELETE /eval/trials/{trialId}/judge-review -> { deleted: true }
export const deleteEvalJudgeReview = (trialId) =>
  http.delete(`/eval/trials/${encodeURIComponent(trialId)}/judge-review`).then(r => r.data)

// GET /eval/calibration?runId= or ?suiteId= -> CalibrationReport (one filter required)
export const getEvalCalibration = (params = {}) =>
  http.get('/eval/calibration', { params }).then(r => r.data)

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
