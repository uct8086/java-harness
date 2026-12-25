<script setup>
import { ref, shallowRef, computed, onMounted, onBeforeUnmount, watch, nextTick } from 'vue'
import {
  chatWithContext,
  stopChatStream,
  resolveToolApproval,
  listSessions,
  createSession,
  getSessionMessages
} from '@/api/client'
import { formatNumber, formatCost } from '@/utils/format'
import { normalizeCitations, apiErrorMessage } from '@/utils/display'
import PageHeader from '@/components/ui/PageHeader.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppModal from '@/components/ui/AppModal.vue'
import Markdown from '@/components/Markdown.vue'
import CitationsPanel from '@/components/CitationsPanel.vue'
import { useToast } from '@/composables/useToast'

const toast = useToast()
const sessions = ref([])
const sessionId = shallowRef('')
const prompt = shallowRef('')
const additionalContext = shallowRef('')
const showContext = shallowRef(false)
const loading = shallowRef(false)
const stopping = shallowRef(false)
const messages = ref([]) // AgentMessage[] { role, content, toolCalls, toolCallId }
const lastResult = ref(null) // last AgentLoopResult (tool calls + token usage)
const streamEl = ref(null)
// DEFAULT-mode tool approvals waiting for the user (SSE `approval_required`).
const approvals = ref([])
const approvalNow = ref(Date.now())
const approvalSubmitting = ref(false)
let approvalTimer = null

const currentApproval = computed(() => approvals.value[0] || null)
const approvalRemaining = computed(() => {
  const current = currentApproval.value
  if (!current) return 0
  return Math.max(0, Math.ceil((current.deadline - approvalNow.value) / 1000))
})

// Active SSE AbortController, aborted when the view unmounts.
let activeController = null
let userStopped = false
let stopNoticeShown = false
let sendSeq = 0

function scrollBottom() {
  if (streamEl.value) streamEl.value.scrollTop = streamEl.value.scrollHeight
}

async function loadSessions() {
  try {
    const list = await listSessions()
    sessions.value = Array.isArray(list) ? list : []
  } catch (e) {
    /* optional: session list unavailable should not block chat */
  }
  // 默认选中列表里的第一个会话（若存在）
  if (sessions.value.length && !sessionId.value) {
    sessionId.value = sessions.value[0].id
  }
}

async function newSession() {
  try {
    const s = await createSession('Web 会话 ' + new Date().toLocaleTimeString('zh-CN', { hour12: false }))
    sessions.value.unshift(s)
    sessionId.value = s.id
  } catch (e) {
    toast.err(apiErrorMessage(e, '新建会话失败'))
  }
}

async function loadMessages() {
  if (!sessionId.value) {
    messages.value = []
    return
  }
  try {
    const list = await getSessionMessages(sessionId.value)
    messages.value = Array.isArray(list) ? list : []
    await nextTick()
    scrollBottom()
  } catch (e) {
    messages.value = []
  }
}

watch(sessionId, (nextId, prevId) => {
  // Switching to a different existing session must close any stale approval panel.
  if (prevId && nextId !== prevId) clearApprovals()
  loadMessages()
})

async function ensureSession() {
  if (!sessionId.value) await newSession()
}

async function send() {
  if (!prompt.value.trim() || loading.value) return
  await ensureSession()
  loading.value = true
  stopping.value = false
  userStopped = false
  stopNoticeShown = false
  clearApprovals()
  const seq = ++sendSeq
  lastResult.value = null
  const text = prompt.value
  prompt.value = ''
  // optimistic user bubble
  messages.value.push({ role: 'USER', content: text, toolCalls: [] })
  // placeholder assistant bubble for streaming.
  // NOTE: push a reactive object so mutating it later triggers view updates.
  // (Vue wraps array elements in a reactive proxy; mutating the pre-push raw
  // object would NOT trigger reactivity, so we must reference the proxy.)
  messages.value.push({ role: 'ASSISTANT', content: '', toolCalls: [], citations: [] })
  const assistantMsg = messages.value[messages.value.length - 1]
  await nextTick()
  scrollBottom()

  // One controller per turn: shared by the SSE fetch (streaming) and axios (context mode).
  const controller = new AbortController()
  activeController = controller
  const timeoutId = setTimeout(() => {
    controller.abort()
  }, 30 * 60 * 1000) // 30 min hard timeout (aligned with server's SseEmitter 30 min)
  try {
    if (userStopped) {
      // Stop was clicked before the request started: treat as an immediate local stop.
      assistantMsg.stopped = true
      messages.value = messages.value.filter((m) => m !== assistantMsg)
      notifyStoppedOnce()
      return
    }
    const ctx = showContext.value ? additionalContext.value.trim() : ''
    if (ctx) {
      // non-stream fallback for context mode
      const data = await chatWithContext(text, sessionId.value, ctx, { signal: controller.signal })
      if (userStopped) {
        // Local stop won the race with the response: keep the stopped state, don't render an answer.
        assistantMsg.stopped = true
        if (!assistantMsg.content) {
          messages.value = messages.value.filter((m) => m !== assistantMsg)
        }
        markStoppedResult(assistantMsg)
      } else {
        finishAssistant(data)
      }
    } else {
      // streaming via SSE (fetch + ReadableStream, because EventSource only supports GET)
      await sendStream(text, assistantMsg, controller)
      if (assistantMsg.stopped) {
        if (!assistantMsg.content) {
          messages.value = messages.value.filter((m) => m !== assistantMsg)
        } else {
          markStoppedResult(assistantMsg)
        }
      }
    }
  } catch (e) {
    const isAbort =
      e?.name === 'AbortError' || e?.name === 'CanceledError' || e?.code === 'ERR_CANCELED'
    if (userStopped) {
      // User-initiated stop: never show an error, keep whatever text was already received.
      assistantMsg.stopped = true
      if (!assistantMsg.content) {
        messages.value = messages.value.filter((m) => m !== assistantMsg)
      } else {
        markStoppedResult(assistantMsg)
      }
      notifyStoppedOnce()
    } else {
      toast.err(
        isAbort
          ? '请求超时或被中断，请重试'
          : (e.response?.data?.message || e.message || '请求失败')
      )
      // remove empty placeholder if failed or aborted
      if (!assistantMsg.content) {
        messages.value = messages.value.filter((m) => m !== assistantMsg)
      }
    }
  } finally {
    clearTimeout(timeoutId)
    if (activeController === controller) activeController = null
    loading.value = false
    stopping.value = false
    userStopped = false
    clearApprovals()
    if (assistantMsg.stopped && !stopNoticeShown) {
      notifyStoppedOnce()
    }
  }
}

// ---------- DEFAULT-mode tool approval panel ----------

function startApprovalClock() {
  if (approvalTimer) return
  approvalNow.value = Date.now()
  approvalTimer = setInterval(() => {
    approvalNow.value = Date.now()
  }, 250)
}

function stopApprovalClock() {
  if (approvalTimer) {
    clearInterval(approvalTimer)
    approvalTimer = null
  }
}

function clearApprovals() {
  approvals.value = []
  approvalSubmitting.value = false
  stopApprovalClock()
}

function enqueueApproval(payload) {
  if (!payload || !payload.approvalId) return
  if (approvals.value.some((a) => a.approvalId === payload.approvalId)) return
  const timeoutSeconds = Number(payload.timeoutSeconds) > 0 ? Number(payload.timeoutSeconds) : 60
  approvals.value.push({
    approvalId: payload.approvalId,
    toolName: payload.toolName || 'tool',
    category: payload.category || 'UNKNOWN',
    arguments: payload.arguments || {},
    timeoutSeconds,
    message: payload.message || '',
    deadline: Date.now() + timeoutSeconds * 1000
  })
  startApprovalClock()
}

function takeApproval(approvalId) {
  const index = approvals.value.findIndex((a) => a.approvalId === approvalId)
  if (index < 0) return null
  const [removed] = approvals.value.splice(index, 1)
  if (!approvals.value.length) stopApprovalClock()
  else approvalNow.value = Date.now()
  return removed
}

function notifyApprovalOutcome(item, status) {
  if (!item) return
  if (status === 'APPROVED') {
    toast.ok(`已允许执行 ${item.toolName}`)
  } else if (status === 'DENIED') {
    toast.info(`已拒绝执行 ${item.toolName}`)
  } else if (status === 'TIMEOUT') {
    toast.warn(`审批超时：${item.toolName} 未执行`)
  } else if (status === 'CANCELLED') {
    toast.info(`审批已取消：${item.toolName} 未执行`)
  }
}

function formatApprovalArgs(item) {
  try {
    const text = JSON.stringify(item?.arguments ?? {}, null, 2) || '{}'
    return text.length > 4000 ? text.slice(0, 4000) + '\n…' : text
  } catch (e) {
    return '{}'
  }
}

async function resolveApproval(decision) {
  const current = currentApproval.value
  if (!current || approvalSubmitting.value) return
  approvalSubmitting.value = true
  try {
    await resolveToolApproval(current.approvalId, decision)
    const removed = takeApproval(current.approvalId)
    if (removed) notifyApprovalOutcome(removed, decision === 'approve' ? 'APPROVED' : 'DENIED')
  } catch (e) {
    const status = e?.response?.status
    if (status === 404 || status === 409) {
      const removed = takeApproval(current.approvalId)
      if (removed) toast.warn('该审批已处理、已超时或已失效')
    } else {
      toast.err(apiErrorMessage(e, '提交审批失败，请重试'))
    }
  } finally {
    approvalSubmitting.value = false
  }
}

function notifyStoppedOnce() {
  if (stopNoticeShown) return
  stopNoticeShown = true
  toast.info('已停止生成')
}

function markStoppedResult(assistantMsg) {
  const previousUsage = lastResult.value?.tokenUsage || {}
  lastResult.value = {
    success: false,
    stopped: true,
    response: assistantMsg.content || '',
    turns: 0,
    toolCalls: assistantMsg.toolCalls || [],
    tokenUsage: {
      inputTokens: previousUsage.inputTokens || 0,
      outputTokens: previousUsage.outputTokens || 0,
      totalTokens: previousUsage.totalTokens || 0,
      cost: previousUsage.cost || 0
    },
    citations: assistantMsg.citations || []
  }
}

async function stop() {
  if (!loading.value || stopping.value) return
  stopping.value = true
  userStopped = true
  clearApprovals()
  const seq = sendSeq
  const sid = sessionId.value
  try {
    if (sid) {
      await stopChatStream(sid)
    }
  } catch (e) {
    // API failure must not keep the UI stuck: report the error, then abort locally below.
    stopNoticeShown = true
    toast.err(apiErrorMessage(e, '停止生成失败'))
  } finally {
    // Only abort the current turn (never a newer one started after this turn ended).
    if (seq === sendSeq && activeController) {
      try {
        activeController.abort()
      } catch (e) {
        /* already aborted */
      }
    }
  }
}

async function sendStream(text, assistantMsg, controller) {
  let reader = null

  try {
    const resp = await fetch('/api/chat/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'include',
      body: JSON.stringify({ prompt: text, sessionId: sessionId.value }),
      signal: controller.signal
    })
    if (!resp.ok) {
      // Try to extract a human-readable message from the backend JSON error body
      // (e.g. cost-limit-exceeded circuit breaker notice).
      let msg = `HTTP ${resp.status}`
      try {
        const body = await resp.json()
        if (body && body.message) msg = body.message
      } catch (e) {
        /* non-JSON body, keep default */
      }
      const err = new Error(msg)
      err.status = resp.status
      throw err
    }

    reader = resp.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    let finalInputTokens = 0
    let finalOutputTokens = 0
    let finalTotalTokens = 0
    let finalCost = 0
    let finalCitations = []
    let stoppedByEvent = false

    streamLoop: while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      // SSE events are separated by \n\n
      const parts = buffer.split('\n\n')
      buffer = parts.pop() // keep incomplete tail
      for (const part of parts) {
        const lines = part.split('\n')
        let eventName = 'message'
        let data = ''
        for (const line of lines) {
          if (line.startsWith('event:')) eventName = line.slice(6).trim()
          else if (line.startsWith('data:')) data += line.slice(5).trim()
        }
        // Backend sends JSON-encoded data (e.g. {"text":"..."}); parse it.
        let payload = data
        try {
          payload = JSON.parse(data)
        } catch (e) {
          /* keep as string */
        }

        if (eventName === 'token') {
          // payload is { text: "delta" } — append to the assistant bubble (typewriter effect)
          const delta =
            typeof payload === 'object' && payload && 'text' in payload
              ? payload.text
              : String(payload)
          assistantMsg.content += delta
          await nextTick()
          scrollBottom()
        } else if (eventName === 'tool') {
          // payload is { name: "toolName" } — show a transient status
          const toolName =
            typeof payload === 'object' && payload && 'name' in payload
              ? payload.name
              : String(payload)
          assistantMsg.toolCalls = [...(assistantMsg.toolCalls || []), { name: toolName }]
        } else if (eventName === 'session') {
          // payload is { sessionId: "..." } — remember the session id
          if (typeof payload === 'object' && payload && payload.sessionId) {
            sessionId.value = payload.sessionId
          }
        } else if (eventName === 'clarification') {
          // payload is { question, reason, options } — show the clarification question
          if (typeof payload === 'object' && payload) {
            assistantMsg.clarification = payload
            if (!assistantMsg.content && payload.question) {
              assistantMsg.content = payload.question
            }
            await nextTick()
            scrollBottom()
          }
        } else if (eventName === 'approval_required') {
          // Backend paused a side-effecting tool and waits for a user decision.
          if (typeof payload === 'object' && payload) {
            enqueueApproval(payload)
          }
        } else if (eventName === 'approval_resolved') {
          if (typeof payload === 'object' && payload && payload.approvalId) {
            const removed = takeApproval(payload.approvalId)
            if (removed) notifyApprovalOutcome(removed, payload.status)
          }
        } else if (eventName === 'done') {
          // payload is { sessionId, inputTokens, outputTokens, totalTokens, cost, citations }
          if (typeof payload === 'object' && payload) {
            finalInputTokens = payload.inputTokens || 0
            finalOutputTokens = payload.outputTokens || 0
            finalTotalTokens = payload.totalTokens || finalInputTokens + finalOutputTokens
            finalCost = payload.cost || 0
            finalCitations = normalizeCitations(payload.citations)
            assistantMsg.citations = finalCitations
            if (payload.sessionId) sessionId.value = payload.sessionId
          }
        } else if (eventName === 'cancelled') {
          // Backend confirmed true cancellation: stop reading cleanly (no error).
          assistantMsg.stopped = true
          userStopped = true
          stoppedByEvent = true
          if (typeof payload === 'object' && payload && payload.sessionId && !sessionId.value) {
            sessionId.value = payload.sessionId
          }
          break streamLoop
        } else if (eventName === 'error') {
          const msg =
            typeof payload === 'object' && payload && 'message' in payload
              ? payload.message
              : String(payload)
          throw new Error(msg)
        }
      }
    }

    // If the stream completed but no response event arrived, the placeholder stays empty.
    // The caller (send) will detect this and remove the empty placeholder.
    const wasStopped = stoppedByEvent || assistantMsg.stopped || userStopped
    lastResult.value = {
      success: !wasStopped,
      stopped: wasStopped,
      response: assistantMsg.content,
      turns: 0,
      toolCalls: assistantMsg.toolCalls || [],
      // Match the backend AgentLoopResult field name so the template (tokenUsage) works.
      tokenUsage: {
        inputTokens: finalInputTokens,
        outputTokens: finalOutputTokens,
        totalTokens: finalTotalTokens,
        cost: finalCost
      },
      citations: finalCitations
    }
  } finally {
    if (reader) {
      try {
        await reader.cancel()
      } catch (e) {
        /* already closed */
      }
    }
  }
}

function finishAssistant(data) {
  const citations = normalizeCitations(data?.citations)
  lastResult.value = { ...(data || {}), citations }
  const last = messages.value[messages.value.length - 1]
  if (data?.success) {
    if (last && last.role === 'ASSISTANT') {
      last.content = data.response || ''
      last.toolCalls = data.toolCalls || []
      last.citations = citations
    } else {
      messages.value.push({
        role: 'ASSISTANT',
        content: data.response || '',
        toolCalls: data.toolCalls || [],
        citations
      })
    }
  } else {
    toast.err(data?.error || '模型返回失败')
    if (last && last.role === 'ASSISTANT') {
      last.citations = citations
      if (!last.content) {
        messages.value.pop()
      }
    }
  }
}

function onKey(e) {
  if (e.key === 'Enter' && (e.metaKey || e.ctrlKey)) {
    e.preventDefault()
    send()
  }
}

onMounted(loadSessions)

onBeforeUnmount(() => {
  clearApprovals()
  if (loading.value) {
    // Ask the backend to stop the in-flight run as well, so it does not keep generating.
    // Suppress any error/stop toast since the view is going away.
    userStopped = true
    stopNoticeShown = true
    if (sessionId.value) {
      stopChatStream(sessionId.value).catch(() => {})
    }
  }
  if (activeController) {
    activeController.abort()
    activeController = null
  }
})
</script>

<template>
  <div class="page page-fill chat-page">
    <PageHeader
      compact
      kicker="DIALOGUE / SESSION STREAM"
      title="对话"
      description="按会话持久化的对话历史 · SSE 流式输出 · 工具调用与参考来源"
    >
      <template #actions>
        <div class="chat-toolbar">
          <select v-model="sessionId" class="select session-select" aria-label="选择会话">
            <option value="">（选择会话）</option>
            <option v-for="s in sessions" :key="s.id" :value="s.id">
              {{ s.name || s.id.slice(0, 8) }}
            </option>
          </select>
          <button type="button" class="btn" @click="newSession">＋ 新建</button>
          <button type="button" class="btn" :disabled="!sessionId" @click="loadMessages">↻ 刷新</button>
        </div>
      </template>
    </PageHeader>

    <div ref="streamEl" class="stream card" aria-label="对话消息流">
      <EmptyState
        v-if="!messages.length && !loading"
        icon="⌕"
        title="选择或新建一个会话开始对话"
        description="输入提示词后按 Ctrl/⌘ + Enter 发送；回复会流式输出，并附带工具调用与参考来源。"
      />

      <template v-for="(m, i) in messages" :key="i">
        <article v-if="m.role === 'USER'" class="bubble bubble-user">
          <span class="bubble-role mono">YOU</span>
          <div class="bubble-body">{{ m.content }}</div>
        </article>

        <article v-else-if="m.role === 'ASSISTANT'" class="bubble bubble-assistant">
          <span class="bubble-role mono">ASSISTANT</span>
          <div class="bubble-surface">
            <Markdown v-if="m.content" :content="m.content" />
            <div v-else class="muted small typing">思考中…</div>
            <div v-if="m.toolCalls?.length" class="tool-chips">
              <span v-for="(tc, j) in m.toolCalls" :key="j" class="badge badge-info">
                🔧 {{ tc.name }}
              </span>
            </div>
            <div v-if="m.stopped" class="stopped-mark mono">■ 已停止</div>
            <CitationsPanel v-if="m.citations?.length" :citations="m.citations" />
          </div>
        </article>

        <article v-else-if="m.role === 'TOOL'" class="bubble bubble-tool">
          <span class="badge">工具结果</span>
          <pre class="code-block">{{ m.content }}</pre>
        </article>

        <details v-else class="bubble bubble-system">
          <summary class="muted small">系统消息</summary>
          <pre class="code-block">{{ m.content }}</pre>
        </details>
      </template>
    </div>

    <details v-if="lastResult" class="card last-result" open>
      <summary>
        本轮详情：{{ lastResult.success ? '成功' : (lastResult.stopped ? '已停止' : '失败') }} · 轮次 {{ lastResult.turns }} ·
        合计 {{ formatNumber(lastResult.tokenUsage?.totalTokens) }} tokens ·
        {{ formatCost(lastResult.tokenUsage?.cost) }} · 引用 {{ lastResult.citations?.length || 0 }}
      </summary>
      <div v-if="lastResult.error" class="last-error" role="alert">{{ lastResult.error }}</div>
      <div v-if="lastResult.citations?.length" class="last-citations">
        <div class="last-citations-title mono">REFERENCES · {{ lastResult.citations.length }}</div>
        <ul class="last-citations-list">
          <li v-for="(citation, i) in lastResult.citations" :key="i">
            <span class="mono citation-index">[{{ citation.citationIndex ?? i + 1 }}]</span>
            {{ citation.title || '未命名来源' }}
            <span v-if="citation.wikiId" class="badge badge-info wiki-badge">wiki</span>
          </li>
        </ul>
      </div>
      <details v-if="lastResult.toolCalls?.length" class="last-tools">
        <summary>工具调用 ({{ lastResult.toolCalls.length }})</summary>
        <div v-for="(t, i) in lastResult.toolCalls" :key="i" class="tool-item">
          <div class="spread">
            <span class="mono tool-name">{{ t.toolName }}</span>
            <span class="badge" :class="t.isError ? 'badge-danger' : 'badge-success'">
              {{ t.isError ? '错误' : '成功' }} · {{ t.durationMs }}ms
            </span>
          </div>
          <pre class="code-block tool-args">{{ t.arguments }}</pre>
          <pre class="code-block tool-result">{{ t.result }}</pre>
        </div>
      </details>
    </details>

    <section class="card composer" aria-label="输入区">
      <textarea
        v-model="prompt"
        class="textarea composer-input"
        placeholder="输入提示词…（Ctrl/⌘ + Enter 发送）"
        rows="3"
        @keydown="onKey"
      ></textarea>
      <div class="composer-bar">
        <button
          type="button"
          class="btn btn-sm btn-ghost"
          :aria-expanded="showContext"
          @click="showContext = !showContext"
        >
          {{ showContext ? '▾' : '▸' }} 附加上下文
        </button>
        <span class="composer-hint mono">CTRL/⌘ + ENTER</span>
        <span class="grow"></span>
        <button
          v-if="loading"
          type="button"
          class="btn btn-danger-solid stop-btn"
          :disabled="stopping"
          aria-label="停止生成"
          @click="stop"
        >
          {{ stopping ? '停止中…' : '■ 停止生成' }}
        </button>
        <button type="button" class="btn btn-primary" :disabled="loading || !prompt.trim()" @click="send">
          {{ loading ? '运行中…' : '发送' }}
        </button>
      </div>
      <textarea
        v-if="showContext"
        v-model="additionalContext"
        class="textarea composer-context"
        placeholder="附加上下文（可选）…"
        rows="3"
      ></textarea>
    </section>

    <AppModal
      :open="!!currentApproval"
      persistent
      size="md"
      eyebrow="TOOL APPROVAL"
      :title="currentApproval ? `允许执行工具 ${currentApproval.toolName}？` : '工具执行审批'"
      :subtitle="currentApproval?.message || '该工具具有外部副作用，需要你的明确批准后才会执行。'"
    >
      <div v-if="currentApproval" class="approval-body">
        <div class="approval-meta">
          <div class="approval-meta-item">
            <span class="mono approval-label">TOOL</span>
            <span class="mono approval-value">{{ currentApproval.toolName }}</span>
          </div>
          <div class="approval-meta-item">
            <span class="mono approval-label">CATEGORY</span>
            <span class="badge badge-info">{{ currentApproval.category }}</span>
          </div>
          <div class="approval-meta-item">
            <span class="mono approval-label">TIMEOUT</span>
            <span
              class="mono approval-value"
              :class="{ 'approval-expired': approvalRemaining <= 0 }"
            >
              {{ approvalRemaining > 0 ? `剩余 ${approvalRemaining} 秒` : '已超时，等待服务端结束…' }}
            </span>
          </div>
        </div>
        <div>
          <div class="mono approval-label approval-section-label">参数摘要（已脱敏/截断）</div>
          <pre class="code-block approval-args">{{ formatApprovalArgs(currentApproval) }}</pre>
        </div>
        <p class="muted small approval-hint">
          批准仅对本次工具调用生效一次；拒绝、超时或取消都不会执行该工具。如需终止整轮对话，请使用「停止生成」。
        </p>
      </div>
      <template #footer>
        <button
          type="button"
          class="btn btn-danger-solid"
          :disabled="approvalSubmitting || approvalRemaining <= 0"
          @click="resolveApproval('deny')"
        >
          {{ approvalSubmitting ? '处理中…' : '拒绝' }}
        </button>
        <button
          type="button"
          class="btn btn-primary"
          :disabled="approvalSubmitting || approvalRemaining <= 0"
          @click="resolveApproval('approve')"
        >
          {{ approvalSubmitting ? '处理中…' : '允许执行' }}
        </button>
      </template>
    </AppModal>
  </div>
</template>

<style scoped>
.chat-page {
  max-width: 1020px;
  gap: 11px;
}

.chat-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.session-select {
  width: 220px;
  max-width: 100%;
}

.stream {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 13px;
  padding: 16px 18px;
  background:
    radial-gradient(rgba(20, 26, 46, .04) 0.6px, transparent 0.6px) 0 0 / 16px 16px,
    var(--panel);
}

.stream .state-block {
  margin-block: auto;
}

.bubble {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-width: 90%;
  min-width: 0;
}

.bubble-role {
  font-size: 9px;
  letter-spacing: .14em;
  color: var(--text-muted);
  padding-inline: 3px;
}

.bubble-user {
  align-self: flex-end;
  align-items: flex-end;
}

.bubble-user .bubble-role {
  color: var(--accent);
}

.bubble-user .bubble-body {
  max-width: 100%;
  padding: 9px 13px;
  border-radius: 13px 13px 4px 13px;
  background: var(--primary);
  color: #fbf8f0;
  font-size: 14px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
  box-shadow: 0 6px 16px rgba(14, 106, 99, .16);
}

.bubble-assistant {
  align-self: flex-start;
  width: min(820px, 90%);
}

.bubble-surface {
  width: 100%;
  min-width: 0;
  padding: 11px 14px;
  border: 1px solid var(--border);
  border-radius: 4px 13px 13px 13px;
  background: var(--panel-soft);
}

.bubble-tool {
  align-self: flex-start;
  max-width: 75%;
}

.bubble-tool .code-block {
  margin-top: 6px;
  max-height: 160px;
}

.bubble-system {
  align-self: center;
  width: 100%;
  max-width: 92%;
}

.bubble-system summary {
  cursor: pointer;
  text-align: center;
}

.bubble-system .code-block {
  margin-top: 6px;
}

.tool-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}

.stopped-mark {
  margin-top: 8px;
  font-size: 10px;
  letter-spacing: .08em;
  color: var(--text-muted);
}

.typing {
  animation: pulse-soft 1.2s ease-in-out infinite;
}

.last-result {
  flex-shrink: 0;
  padding: 11px 14px;
  max-height: 34vh;
  overflow-y: auto;
}

.last-result summary {
  cursor: pointer;
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
}

.last-error {
  margin-top: 9px;
  padding: 9px 12px;
  border: 1px solid var(--danger-line);
  border-radius: var(--radius-sm);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12.5px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.last-citations {
  margin-top: 10px;
  padding: 9px 11px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: var(--panel-soft);
}

.last-citations-title {
  margin-bottom: 5px;
  font-size: 9.5px;
  letter-spacing: .12em;
  color: var(--accent);
}

.last-citations-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 3px;
  font-size: 12.5px;
}

.last-citations-list li {
  overflow-wrap: anywhere;
}

.citation-index {
  margin-right: 4px;
  color: var(--accent);
  font-size: 11px;
}

.wiki-badge {
  margin-left: 6px;
}

.last-tools {
  margin-top: 10px;
}

.last-tools summary {
  cursor: pointer;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-muted);
}

.tool-item {
  padding: 10px 0;
  border-bottom: 1px dashed var(--border);
}

.tool-item:last-child {
  padding-bottom: 0;
  border-bottom: none;
}

.tool-name {
  font-size: 12.5px;
  font-weight: 600;
}

.tool-args {
  margin: 7px 0 5px;
  max-height: 120px;
}

.tool-result {
  max-height: 200px;
}

.composer {
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 14px;
}

.composer-input {
  min-height: 72px;
}

.composer-context {
  min-height: 64px;
}

.composer-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.composer-hint {
  font-size: 9px;
  letter-spacing: .1em;
  color: var(--text-faint);
}

.stop-btn {
  min-width: 104px;
}

.approval-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.approval-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 10px 18px;
  padding: 10px 12px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: var(--panel-soft);
}

.approval-meta-item {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
}

.approval-label {
  font-size: 9px;
  letter-spacing: .12em;
  color: var(--text-muted);
}

.approval-value {
  font-size: 12.5px;
  color: var(--text);
  overflow-wrap: anywhere;
}

.approval-expired {
  color: var(--danger);
}

.approval-section-label {
  margin-bottom: 6px;
}

.approval-args {
  max-height: 220px;
  margin: 0;
  overflow: auto;
}

.approval-hint {
  margin: 0;
  line-height: 1.55;
}

@media (max-width: 640px) {
  .session-select {
    width: 100%;
  }

  .stream {
    padding: 12px;
  }

  .bubble,
  .bubble-assistant {
    width: 100%;
    max-width: 100%;
  }

  .bubble-tool {
    max-width: 100%;
  }
}
</style>
