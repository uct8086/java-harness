<script setup>
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import AppDrawer from '@/components/ui/AppDrawer.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import Markdown from '@/components/Markdown.vue'
import EvalVerdictBadge from './EvalVerdictBadge.vue'
import { getEvalTrial } from '@/api/client'
import { apiErrorMessage, shortId, truncateText } from '@/utils/display'
import {
  formatCost,
  formatDateTime,
  formatDuration,
  formatInt,
  formatScore,
  formatTokens,
  prettyJson,
  stageMeta,
  traceStatusBadgeClass
} from '@/utils/evalFormat'
import { glossaryTip } from '@/utils/evalGlossary'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  open: { type: Boolean, default: false },
  trialId: { type: String, default: '' }
})

const emit = defineEmits(['close', 'draft-case'])

const toast = useToast()
const loading = shallowRef(false)
const error = shallowRef('')
const detail = ref(null)
const expandedOutputs = reactive(new Set())
let seq = 0

const evidence = computed(() => detail.value?.evidence || null)
const traceIds = computed(() =>
  Array.isArray(detail.value?.traceIds)
    ? detail.value.traceIds.filter((item) => item != null && String(item).trim() !== '').map(String)
    : []
)

const finalOutput = computed(() => {
  const top = detail.value?.finalOutput
  if (top != null && String(top).trim() !== '') return String(top)
  const fromEvidence = evidence.value?.finalOutput
  return fromEvidence != null && String(fromEvidence).trim() !== '' ? String(fromEvidence) : ''
})
const finalOutputFromEvidence = computed(
  () => !(detail.value?.finalOutput != null && String(detail.value.finalOutput).trim() !== '') && !!finalOutput.value
)
const rawEvidenceJson = computed(() => (evidence.value ? prettyJson(evidence.value) : ''))

const scores = computed(() => {
  const list = Array.isArray(detail.value?.scores) ? detail.value.scores : []
  return list.filter((score) => score && typeof score === 'object').map((score, index) => {
    const evidenceMap = score.evidence && typeof score.evidence === 'object' ? score.evidence : null
    const hasEvidence = !!evidenceMap && Object.keys(evidenceMap).length > 0
    const promptVersion = evidenceMap?.judgePromptVersion || evidenceMap?.promptVersion || ''
    const thresholdRaw = evidenceMap?.threshold
    const tokenParts = []
    if (score.inputTokens != null) tokenParts.push(`in ${formatInt(score.inputTokens)}`)
    if (score.outputTokens != null) tokenParts.push(`out ${formatInt(score.outputTokens)}`)
    return {
      key: `score-${index}`,
      grader: score.grader || 'grader',
      version: score.version || '',
      required: score.required === true,
      verdict: score.verdict || 'UNKNOWN',
      scoreLabel: formatScore(score.score),
      safetyViolation: score.safetyViolation === true,
      reason: score.reason ? String(score.reason) : '',
      model: score.model ? String(score.model) : '',
      costLabel: score.cost != null ? formatCost(score.cost) : '',
      tokensLabel: tokenParts.join(' · '),
      promptVersion: promptVersion ? String(promptVersion) : '',
      thresholdLabel: thresholdRaw != null ? formatScore(thresholdRaw) : '',
      evidenceJson: hasEvidence ? prettyJson(evidenceMap) : '',
      hasEvidence
    }
  })
})

function normalizeToolCall(tool, key) {
  return {
    key,
    toolName: tool.toolName || 'tool',
    arguments: tool.arguments != null ? String(tool.arguments) : '',
    result: tool.result != null ? String(tool.result) : '',
    isError: tool.isError === true,
    durationLabel: formatDuration(tool.durationMs)
  }
}

function normalizeCitation(citation, key, index) {
  return {
    key,
    index: citation.citationIndex ?? index + 1,
    title: citation.title || '未命名来源',
    sectionPath: citation.sectionPath ? String(citation.sectionPath) : '',
    collection: citation.collection ? String(citation.collection) : '',
    scoreLabel: citation.score != null ? formatScore(citation.score) : '',
    wikiId: citation.wikiId ? String(citation.wikiId) : '',
    documentId: citation.documentId ? String(citation.documentId) : '',
    chunkId: citation.chunkId ? String(citation.chunkId) : '',
    sourceRefCount: Array.isArray(citation.sourceRefs) ? citation.sourceRefs.length : 0
  }
}

function normalizeTraceEvent(event, key) {
  const meta = stageMeta(event.stage)
  const attributes = event.attributes && typeof event.attributes === 'object' ? event.attributes : null
  const hasAttributes = !!attributes && Object.keys(attributes).length > 0
  return {
    key,
    meta,
    stageRaw: event.stage ? String(event.stage) : '',
    name: event.name ? String(event.name) : '—',
    status: event.status ? String(event.status) : '',
    statusClass: traceStatusBadgeClass(event.status),
    durationLabel: event.durationMs != null ? formatDuration(event.durationMs) : '—',
    attributesJson: hasAttributes ? prettyJson(attributes) : '',
    hasAttributes
  }
}

function normalizeTurn(turn, index) {
  const output = turn.output != null ? String(turn.output) : ''
  const tokenUsage = turn.tokenUsage && typeof turn.tokenUsage === 'object' ? turn.tokenUsage : {}
  const tokenParts = []
  if (tokenUsage.inputTokens != null) tokenParts.push(`in ${formatInt(tokenUsage.inputTokens)}`)
  if (tokenUsage.outputTokens != null) tokenParts.push(`out ${formatInt(tokenUsage.outputTokens)}`)
  if (tokenUsage.totalTokens != null) tokenParts.push(`total ${formatInt(tokenUsage.totalTokens)}`)
  if (tokenUsage.cost != null) tokenParts.push(formatCost(tokenUsage.cost))
  const clarification = turn.clarification && typeof turn.clarification === 'object' ? turn.clarification : null
  return {
    key: `turn-${index}`,
    indexLabel: String(index + 1).padStart(2, '0'),
    userMessage: turn.userMessage != null ? String(turn.userMessage) : '',
    additionalContext: turn.additionalContext != null ? String(turn.additionalContext) : '',
    resolvedQuery: turn.resolvedQuery != null ? String(turn.resolvedQuery) : '',
    retrievalQuery: turn.retrievalQuery != null ? String(turn.retrievalQuery) : '',
    retrievalQueryFromTrace:
      turn.retrievalQueryFromTrace != null ? String(turn.retrievalQueryFromTrace) : '',
    output,
    outputPreview: truncateText(output, 700),
    outputLong: output.length > 700,
    success: turn.success !== false,
    error: turn.error != null ? String(turn.error) : '',
    clarificationQuestion: clarification?.question || '',
    clarificationReason: clarification?.reason || '',
    citations: (Array.isArray(turn.citations) ? turn.citations : [])
      .filter((item) => item && typeof item === 'object')
      .map((item, i) => normalizeCitation(item, `cite-${index}-${i}`, i)),
    toolCalls: (Array.isArray(turn.toolCalls) ? turn.toolCalls : [])
      .filter((item) => item && typeof item === 'object')
      .map((item, i) => normalizeToolCall(item, `tool-${index}-${i}`)),
    tokenSummary: tokenParts.join(' · '),
    costLabel: turn.cost != null ? formatCost(turn.cost) : '',
    traceId: turn.traceId ? String(turn.traceId) : '',
    traceEvents: (Array.isArray(turn.traceEvents) ? turn.traceEvents : [])
      .filter((item) => item && typeof item === 'object')
      .map((item, i) => normalizeTraceEvent(item, `trace-${index}-${i}`)),
    durationLabel: formatDuration(turn.durationMs)
  }
}

const turnViews = computed(() => {
  const turns = Array.isArray(evidence.value?.turns) ? evidence.value.turns : []
  return turns.filter((turn) => turn && typeof turn === 'object').map(normalizeTurn)
})

const transcript = computed(() => {
  const list = Array.isArray(evidence.value?.transcript) ? evidence.value.transcript : []
  return list
    .filter((msg) => msg && typeof msg === 'object' && (msg.role || msg.content))
    .map((msg, index) => ({
      key: `transcript-${index}`,
      role: msg.role || 'unknown',
      content: msg.content != null ? String(msg.content) : ''
    }))
})

const topLevelToolCalls = computed(() => {
  const list = Array.isArray(evidence.value?.toolCalls) ? evidence.value.toolCalls : []
  return list
    .filter((item) => item && typeof item === 'object')
    .map((item, i) => normalizeToolCall(item, `top-tool-${i}`))
})

const drawerTitle = computed(() =>
  detail.value
    ? `${detail.value.caseId || 'trial'} @ v${detail.value.caseVersion ?? '—'} · e${detail.value.epoch ?? '—'}`
    : 'Trial 详情'
)
const drawerEyebrow = computed(() => `TRIAL / ${detail.value?.verdict || 'DETAIL'}`)
const drawerSubtitle = computed(() =>
  detail.value
    ? `run ${shortId(detail.value.runId, 12)} · ${formatDateTime(detail.value.createdAt)}`
    : '不可变 Trial 证据与评分明细'
)

function displayedOutput(turn) {
  if (!turn.outputLong || expandedOutputs.has(turn.key)) return turn.output
  return turn.outputPreview
}

function toggleOutput(turn) {
  if (expandedOutputs.has(turn.key)) expandedOutputs.delete(turn.key)
  else expandedOutputs.add(turn.key)
}

async function loadTrial(id) {
  if (!id) return
  const mySeq = ++seq
  loading.value = true
  error.value = ''
  expandedOutputs.clear()
  try {
    const result = await getEvalTrial(id)
    if (mySeq !== seq) return
    detail.value = result
  } catch (cause) {
    if (mySeq !== seq) return
    detail.value = null
    const message = apiErrorMessage(cause, '加载 trial 详情失败')
    error.value = message
    toast.err(message, { action: { label: '重试', onClick: () => loadTrial(props.trialId) } })
  } finally {
    if (mySeq === seq) loading.value = false
  }
}

watch(
  [() => props.open, () => props.trialId],
  ([open, id]) => {
    if (open && id) {
      loadTrial(id)
    } else if (!open) {
      seq++
      loading.value = false
      error.value = ''
      detail.value = null
      expandedOutputs.clear()
    }
  },
  { immediate: true }
)

onBeforeUnmount(() => {
  seq++
})
</script>

<template>
  <AppDrawer
    :open="open"
    :title="drawerTitle"
    :eyebrow="drawerEyebrow"
    :subtitle="drawerSubtitle"
    size="xl"
    @close="emit('close')"
  >
    <EmptyState v-if="loading && !detail" tone="loading" title="正在读取 trial 证据与评分…" />

    <EmptyState
      v-else-if="error"
      tone="error"
      icon="!"
      title="加载 trial 详情失败"
      :description="error"
    >
      <template #action>
        <button type="button" class="btn btn-primary btn-sm" @click="loadTrial(trialId)">重试</button>
      </template>
    </EmptyState>

    <template v-else-if="detail">
      <dl class="meta-grid">
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('trial.case')">case @ version</AppTooltip></dt>
          <dd class="mono break">{{ detail.caseId || '—' }} @ v{{ detail.caseVersion ?? '—' }}</dd>
        </div>
        <div class="meta-cell">
          <dt>
            <AppTooltip v-bind="glossaryTip('trial.epoch')">epoch</AppTooltip>
            /
            <AppTooltip v-bind="glossaryTip('trialDrawer.verdict')">verdict</AppTooltip>
          </dt>
          <dd class="cell-badges">
            <span class="badge">e{{ detail.epoch ?? '—' }}</span>
            <EvalVerdictBadge kind="verdict" :value="detail.verdict" />
          </dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('runDetail.runId')">run id</AppTooltip></dt>
          <dd class="mono break">{{ detail.runId || '—' }}</dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('trialDrawer.trialId')">trial id</AppTooltip></dt>
          <dd class="mono break">{{ detail.id || trialId || '—' }}</dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('trialDrawer.createdAt')">createdAt</AppTooltip></dt>
          <dd class="mono">{{ formatDateTime(detail.createdAt) }}</dd>
        </div>
        <div class="meta-cell">
          <dt>
            <AppTooltip v-bind="glossaryTip('trialDrawer.startedFinished')">startedAt → finishedAt</AppTooltip>
          </dt>
          <dd class="mono break">
            {{ formatDateTime(detail.startedAt) }} → {{ formatDateTime(detail.finishedAt) }}
          </dd>
        </div>
        <div class="meta-cell">
          <dt>
            <AppTooltip v-bind="glossaryTip('trialDrawer.durationMs')">duration</AppTooltip>
            /
            <AppTooltip v-bind="glossaryTip('trialDrawer.retryCount')">retry</AppTooltip>
          </dt>
          <dd class="mono">{{ formatDuration(detail.durationMs) }} · retry {{ detail.retryCount ?? 0 }}</dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('trialDrawer.tokensCost')">tokens / cost</AppTooltip></dt>
          <dd class="mono break">
            in {{ formatInt(detail.inputTokens) }} · out {{ formatInt(detail.outputTokens) }} · total
            {{ formatTokens(detail.totalTokens) }} · {{ formatCost(detail.cost) }}
          </dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('trialDrawer.sessionId')">sessionId</AppTooltip></dt>
          <dd class="mono break">{{ detail.sessionId || '—' }}</dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('trialDrawer.traceId')">traceIds</AppTooltip></dt>
          <dd class="mono break">{{ traceIds.length ? traceIds.join(' · ') : '—' }}</dd>
        </div>
        <div class="meta-cell span-2">
          <dt><AppTooltip v-bind="glossaryTip('trialDrawer.resolvedQuery')">resolvedQuery</AppTooltip></dt>
          <dd class="break">
            <AppTooltip v-bind="glossaryTip('trialDrawer.resolvedQuery')">
              {{ detail.resolvedQuery || '—' }}
            </AppTooltip>
          </dd>
        </div>
        <div v-if="detail.errorMessage" class="meta-cell span-2 error-cell">
          <dt><AppTooltip v-bind="glossaryTip('trialDrawer.errorMessage')">errorMessage</AppTooltip></dt>
          <dd class="break">{{ detail.errorMessage }}</dd>
        </div>
      </dl>

      <section class="detail-section">
        <h3 class="detail-title">
          <AppTooltip v-bind="glossaryTip('trialDrawer.scores')">Scores / Graders</AppTooltip>
          <span class="count mono">{{ scores.length }}</span>
        </h3>
        <p v-if="!scores.length" class="muted small">该 trial 没有 grader 结果。</p>
        <div v-else class="score-list">
          <article
            v-for="score in scores"
            :key="score.key"
            class="score-card"
            :class="{ 'is-safety': score.safetyViolation }"
          >
            <header class="score-head">
              <div class="score-title-wrap">
                <AppTooltip v-bind="glossaryTip('trialDrawer.grader')">
                  <span class="score-grader serif">{{ score.grader }}</span>
                </AppTooltip>
                <span v-if="score.version" class="meta-tag mono">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.promptVersion')">
                    {{ score.version }}
                  </AppTooltip>
                </span>
                <span v-if="score.promptVersion" class="meta-tag mono">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.promptVersion')">
                    prompt · {{ score.promptVersion }}
                  </AppTooltip>
                </span>
                <span class="badge" :class="score.required ? 'badge-info' : ''">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.required')" :underline="false">
                    {{ score.required ? 'REQUIRED' : 'optional' }}
                  </AppTooltip>
                </span>
              </div>
              <div class="score-badges">
                <span v-if="score.safetyViolation" class="badge badge-danger">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.safetyViolation')" :underline="false">
                    SAFETY VIOLATION
                  </AppTooltip>
                </span>
                <EvalVerdictBadge kind="grader" :value="score.verdict" />
                <AppTooltip v-bind="glossaryTip('trialDrawer.score')">
                  <span class="score-value mono">score {{ score.scoreLabel }}</span>
                </AppTooltip>
              </div>
            </header>
            <p class="score-reason">
              <AppTooltip v-bind="glossaryTip('trialDrawer.reason')" :underline="false">
                <span class="reason-label mono">REASON</span>
              </AppTooltip>
              {{ score.reason || '（无 reason）' }}
            </p>
            <div v-if="score.model || score.costLabel || score.tokensLabel || score.thresholdLabel" class="score-meta mono">
              <AppTooltip v-if="score.model" v-bind="glossaryTip('trialDrawer.judgeModel')">
                <span>model · {{ score.model }}</span>
              </AppTooltip>
              <AppTooltip v-if="score.costLabel" v-bind="glossaryTip('trialDrawer.judgeCost')">
                <span>cost · {{ score.costLabel }}</span>
              </AppTooltip>
              <AppTooltip v-if="score.tokensLabel" v-bind="glossaryTip('trialDrawer.usage')">
                <span>{{ score.tokensLabel }}</span>
              </AppTooltip>
              <AppTooltip v-if="score.thresholdLabel" v-bind="glossaryTip('trialDrawer.threshold')">
                <span>threshold · {{ score.thresholdLabel }}</span>
              </AppTooltip>
            </div>
            <details v-if="score.hasEvidence" class="json-details">
              <summary>
                <AppTooltip v-bind="glossaryTip('trialDrawer.evidence')">evidence（结构化诊断）</AppTooltip>
              </summary>
              <pre class="code-block">{{ score.evidenceJson }}</pre>
            </details>
          </article>
        </div>
      </section>

      <section class="detail-section">
        <h3 class="detail-title">
          <AppTooltip v-bind="glossaryTip('trialDrawer.finalOutput')">Final Output</AppTooltip>
          <span v-if="finalOutputFromEvidence" class="count mono">evidence.finalOutput</span>
        </h3>
        <div v-if="finalOutput" class="final-output-card">
          <Markdown :content="finalOutput" />
        </div>
        <p v-else class="muted small">（该 trial 没有 finalOutput）</p>
      </section>

      <section class="detail-section">
        <h3 class="detail-title">
          <AppTooltip v-bind="glossaryTip('trialDrawer.turns')">Turns / Transcript</AppTooltip>
          <span class="count mono">{{ turnViews.length }}</span>
        </h3>

        <div v-if="turnViews.length" class="turn-list">
          <article v-for="turn in turnViews" :key="turn.key" class="turn-card">
            <header class="turn-head">
              <span class="turn-index mono">TURN {{ turn.indexLabel }}</span>
              <span class="badge" :class="turn.success ? 'badge-success' : 'badge-danger'">
                {{ turn.success ? 'SUCCESS' : 'ERROR' }}
              </span>
              <span class="meta-tag mono">
                <AppTooltip v-bind="glossaryTip('trialDrawer.durationMs')">duration · {{ turn.durationLabel }}</AppTooltip>
              </span>
              <span v-if="turn.tokenSummary" class="meta-tag mono">
                <AppTooltip v-bind="glossaryTip('trialDrawer.usage')">{{ turn.tokenSummary }}</AppTooltip>
              </span>
              <span v-if="turn.costLabel" class="meta-tag mono">
                <AppTooltip v-bind="glossaryTip('trial.cost')">cost · {{ turn.costLabel }}</AppTooltip>
              </span>
              <span v-if="turn.traceId" class="meta-tag mono" :title="turn.traceId">
                trace · {{ shortId(turn.traceId, 10) }}
              </span>
            </header>

            <div class="turn-grid">
              <div class="turn-field">
                <span class="turn-label mono">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.userMessage')">USER MESSAGE</AppTooltip>
                </span>
                <p class="turn-text">{{ turn.userMessage || '—' }}</p>
                <p v-if="turn.additionalContext" class="turn-context">
                  <span class="mono turn-context-label">
                    <AppTooltip v-bind="glossaryTip('trialDrawer.additionalContext')">
                      additional_context
                    </AppTooltip>
                  </span>
                  <span class="break">{{ turn.additionalContext }}</span>
                </p>
              </div>

              <div
                v-if="turn.resolvedQuery || turn.retrievalQuery || turn.retrievalQueryFromTrace"
                class="turn-field"
              >
                <span class="turn-label mono">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.resolvedQuery')">QUERY RESOLUTION</AppTooltip>
                </span>
                <p v-if="turn.resolvedQuery" class="turn-query">
                  <span class="mono q-label">
                    <AppTooltip v-bind="glossaryTip('trialDrawer.resolvedQuery')">resolvedQuery</AppTooltip>
                  </span>
                  <span class="break">{{ turn.resolvedQuery }}</span>
                </p>
                <p v-if="turn.retrievalQuery" class="turn-query">
                  <span class="mono q-label">
                    <AppTooltip v-bind="glossaryTip('trialDrawer.retrievalQuery')">retrievalQuery</AppTooltip>
                  </span>
                  <span class="break">{{ turn.retrievalQuery }}</span>
                </p>
                <p
                  v-if="
                    turn.retrievalQueryFromTrace &&
                    turn.retrievalQueryFromTrace !== turn.retrievalQuery
                  "
                  class="turn-query"
                >
                  <span class="mono q-label">
                    <AppTooltip v-bind="glossaryTip('trialDrawer.retrievalQueryFromTrace')">
                      retrievalQueryFromTrace
                    </AppTooltip>
                  </span>
                  <span class="break">{{ turn.retrievalQueryFromTrace }}</span>
                </p>
              </div>

              <div class="turn-field turn-field-full">
                <div class="output-head">
                  <span class="turn-label mono">
                    <AppTooltip v-bind="glossaryTip('trialDrawer.output')">OUTPUT</AppTooltip>
                  </span>
                  <button
                    v-if="turn.outputLong"
                    type="button"
                    class="btn btn-sm btn-ghost"
                    @click="toggleOutput(turn)"
                  >
                    {{ expandedOutputs.has(turn.key) ? '收起' : '展开全文' }}
                  </button>
                </div>
                <pre v-if="turn.output" class="eval-output">{{ displayedOutput(turn) }}</pre>
                <p v-else class="muted small">（空输出）</p>
              </div>

              <div v-if="turn.error" class="turn-field turn-field-full">
                <div class="turn-error" role="alert">
                  <span>{{ turn.error }}</span>
                </div>
              </div>

              <div
                v-if="turn.clarificationQuestion || turn.clarificationReason"
                class="turn-field turn-field-full"
              >
                <span class="turn-label mono">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.clarification')">CLARIFICATION</AppTooltip>
                </span>
                <div class="clarification-box">
                  <p v-if="turn.clarificationQuestion">
                    <strong>问题：</strong>{{ turn.clarificationQuestion }}
                  </p>
                  <p v-if="turn.clarificationReason">
                    <strong>原因：</strong>{{ turn.clarificationReason }}
                  </p>
                </div>
              </div>

              <div v-if="turn.citations.length" class="turn-field turn-field-full">
                <span class="turn-label mono">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.citations')">
                    CITATIONS · {{ turn.citations.length }}
                  </AppTooltip>
                </span>
                <ul class="citation-list">
                  <li v-for="citation in turn.citations" :key="citation.key" class="citation-item">
                    <span class="citation-no mono">[{{ citation.index }}]</span>
                    <div class="citation-body">
                      <div class="citation-title">{{ citation.title }}</div>
                      <div class="citation-tags">
                        <span v-if="citation.sectionPath" class="meta-tag">§ {{ citation.sectionPath }}</span>
                        <span v-if="citation.collection" class="meta-tag">collection · {{ citation.collection }}</span>
                        <span v-if="citation.scoreLabel" class="meta-tag">score · {{ citation.scoreLabel }}</span>
                        <span v-if="citation.wikiId" class="meta-tag" :title="citation.wikiId">
                          wiki · {{ shortId(citation.wikiId, 8) }}
                        </span>
                        <span v-if="citation.documentId" class="meta-tag" :title="citation.documentId">
                          doc · {{ shortId(citation.documentId, 8) }}
                        </span>
                        <span v-if="citation.chunkId" class="meta-tag" :title="citation.chunkId">
                          chunk · {{ shortId(citation.chunkId, 8) }}
                        </span>
                        <span v-if="citation.sourceRefCount" class="meta-tag">
                          sourceRefs · {{ citation.sourceRefCount }}
                        </span>
                      </div>
                    </div>
                  </li>
                </ul>
              </div>

              <div v-if="turn.toolCalls.length" class="turn-field turn-field-full">
                <span class="turn-label mono">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.toolCalls')">
                    TOOL CALLS · {{ turn.toolCalls.length }}
                  </AppTooltip>
                </span>
                <div class="tool-list">
                  <article
                    v-for="tool in turn.toolCalls"
                    :key="tool.key"
                    class="tool-card"
                    :class="{ 'is-error': tool.isError }"
                  >
                    <header class="tool-head">
                      <span class="tool-name mono">{{ tool.toolName }}</span>
                      <span class="badge" :class="tool.isError ? 'badge-danger' : 'badge-success'">
                        {{ tool.isError ? 'ERROR' : 'OK' }}
                      </span>
                      <span class="meta-tag mono">duration · {{ tool.durationLabel }}</span>
                    </header>
                    <details v-if="tool.arguments" class="json-details">
                      <summary>arguments</summary>
                      <pre class="code-block">{{ tool.arguments }}</pre>
                    </details>
                    <details v-if="tool.result" class="json-details">
                      <summary>result</summary>
                      <pre class="code-block">{{ tool.result }}</pre>
                    </details>
                  </article>
                </div>
              </div>

              <div v-if="turn.traceEvents.length" class="turn-field turn-field-full">
                <span class="turn-label mono">
                  <AppTooltip v-bind="glossaryTip('trialDrawer.traceStages')">
                    TRACE EVENTS · {{ turn.traceEvents.length }}
                  </AppTooltip>
                </span>
                <ol class="trace-timeline">
                  <li
                    v-for="ev in turn.traceEvents"
                    :key="ev.key"
                    class="trace-item"
                    :class="`stage-tone-${ev.meta.tone}`"
                  >
                    <span class="trace-icon mono" aria-hidden="true">{{ ev.meta.icon }}</span>
                    <div class="trace-main">
                      <div class="trace-head">
                        <span class="trace-stage">
                          <AppTooltip
                            v-bind="glossaryTip(`stage.${ev.stageRaw || ev.meta.label}`, ev.meta.label)"
                          >
                            {{ ev.meta.label }}
                          </AppTooltip>
                          <span class="trace-stage-raw mono">{{ ev.stageRaw || 'trace' }}</span>
                        </span>
                        <span class="trace-name mono">{{ ev.name }}</span>
                        <span v-if="ev.status" class="badge" :class="ev.statusClass">{{ ev.status }}</span>
                        <span class="meta-tag mono">{{ ev.durationLabel }}</span>
                      </div>
                      <details v-if="ev.hasAttributes" class="json-details trace-attrs">
                        <summary>attributes</summary>
                        <pre class="code-block">{{ ev.attributesJson }}</pre>
                      </details>
                    </div>
                  </li>
                </ol>
              </div>
            </div>
          </article>
        </div>

        <div v-else class="turn-fallback">
          <div class="turn-info" role="status">
            <span>evidence.turns 为空，以下为顶层 finalOutput / transcript 安全降级展示。</span>
          </div>
          <div v-if="transcript.length" class="transcript-list">
            <div v-for="msg in transcript" :key="msg.key" class="transcript-item">
              <span class="badge" :class="msg.role === 'assistant' ? 'badge-info' : ''">{{ msg.role }}</span>
              <pre class="eval-output">{{ msg.content }}</pre>
            </div>
          </div>
          <p v-else-if="!evidence?.finalOutput" class="muted small">
            没有可降级展示的 transcript / finalOutput 证据。
          </p>
          <div v-if="topLevelToolCalls.length" class="turn-field">
            <span class="turn-label mono">
              <AppTooltip v-bind="glossaryTip('trialDrawer.toolCalls')">
                EVIDENCE TOOL CALLS · {{ topLevelToolCalls.length }}
              </AppTooltip>
            </span>
            <div class="tool-list">
              <article
                v-for="tool in topLevelToolCalls"
                :key="tool.key"
                class="tool-card"
                :class="{ 'is-error': tool.isError }"
              >
                <header class="tool-head">
                  <span class="tool-name mono">{{ tool.toolName }}</span>
                  <span class="badge" :class="tool.isError ? 'badge-danger' : 'badge-success'">
                    {{ tool.isError ? 'ERROR' : 'OK' }}
                  </span>
                  <span class="meta-tag mono">duration · {{ tool.durationLabel }}</span>
                </header>
                <details v-if="tool.arguments" class="json-details">
                  <summary>arguments</summary>
                  <pre class="code-block">{{ tool.arguments }}</pre>
                </details>
                <details v-if="tool.result" class="json-details">
                  <summary>result</summary>
                  <pre class="code-block">{{ tool.result }}</pre>
                </details>
              </article>
            </div>
          </div>
        </div>
      </section>

      <section class="detail-section">
        <details class="json-details raw-evidence">
          <summary>
            <AppTooltip v-bind="glossaryTip('trialDrawer.evidence')">
              原始 Evidence JSON（不可变快照）
            </AppTooltip>
          </summary>
          <pre v-if="rawEvidenceJson" class="code-block raw-json">{{ rawEvidenceJson }}</pre>
          <p v-else class="muted small">无 evidence 数据。</p>
        </details>
      </section>
    </template>

    <EmptyState v-else icon="∅" title="未找到 trial 详情。" />

    <template #footer>
      <AppTooltip v-bind="glossaryTip('trial.actionDraft')" :focusable="false">
        <button
          type="button"
          class="btn"
          aria-label="生成评测用例草稿"
          :disabled="!detail"
          @click="emit('draft-case', detail?.id || trialId)"
        >
          生成评测用例草稿
        </button>
      </AppTooltip>
      <button type="button" class="btn" @click="emit('close')">关闭</button>
    </template>
  </AppDrawer>
</template>

<style scoped>
.cell-badges {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.error-cell {
  border-color: var(--danger-line);
  background: var(--danger-soft);
}

.error-cell dd {
  color: var(--danger);
}

.score-list {
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.score-card {
  padding: 11px 12px;
  border: 1px solid var(--border);
  border-left: 3px solid var(--primary);
  border-radius: var(--radius);
  background:
    linear-gradient(90deg, rgba(20, 26, 46, .026) 1px, transparent 1px) 0 0 / 22px 100%,
    var(--panel);
  box-shadow: var(--shadow-sm);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.score-card.is-safety {
  border-left-color: var(--danger);
  background:
    linear-gradient(90deg, rgba(163, 43, 32, .04) 1px, transparent 1px) 0 0 / 22px 100%,
    var(--danger-soft);
}

.score-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.score-title-wrap,
.score-badges {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.score-grader {
  font-size: 15.5px;
  font-weight: 600;
  line-height: 1.3;
}

.score-value {
  font-size: 11px;
  font-weight: 600;
  color: var(--text);
}

.score-reason {
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text);
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.turn-error {
  padding: 8px 10px;
  border: 1px solid var(--danger-line);
  border-radius: var(--radius-sm);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.turn-info {
  padding: 8px 10px;
  border: 1px solid var(--info-line);
  border-radius: var(--radius-sm);
  background: var(--info-soft);
  color: var(--info);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.reason-label {
  margin-right: 5px;
  font-size: 8.5px;
  letter-spacing: .1em;
  color: var(--accent);
}

.score-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
  font-size: 9.5px;
  color: var(--text-muted);
}

.json-details {
  font-size: 11.5px;
}

.json-details summary {
  cursor: pointer;
  font-family: var(--font-mono);
  font-size: 10px;
  letter-spacing: .04em;
  color: var(--text-muted);
}

.json-details[open] summary {
  margin-bottom: 6px;
}

.json-details .code-block {
  max-height: 260px;
}

.final-output-card {
  padding: 13px 15px;
  border: 1px solid var(--border-soft);
  border-radius: 10px;
  background: var(--panel);
}

.turn-list {
  display: flex;
  flex-direction: column;
  gap: 11px;
}

.turn-card {
  padding: 11px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--panel);
  box-shadow: var(--shadow-sm);
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.turn-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding-bottom: 7px;
  border-bottom: 1px dashed var(--border);
}

.turn-index {
  font-size: 10px;
  font-weight: 600;
  letter-spacing: .08em;
  color: var(--accent);
}

.turn-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 9px;
}

.turn-field {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 8px 9px;
  border: 1px solid var(--border-soft);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
}

.turn-field-full {
  grid-column: 1 / -1;
}

.turn-label {
  font-family: var(--font-mono);
  font-size: 9px;
  font-weight: 600;
  letter-spacing: .1em;
  color: var(--accent);
}

.turn-text {
  font-size: 12.5px;
  line-height: 1.65;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.turn-context {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding-top: 5px;
  border-top: 1px dotted var(--border);
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--text-muted);
}

.turn-context-label,
.q-label {
  font-size: 9px;
  letter-spacing: .06em;
  color: var(--accent);
}

.turn-query {
  display: flex;
  flex-direction: column;
  gap: 1px;
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.output-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.eval-output {
  margin: 0;
  padding: 10px 12px;
  max-height: 420px;
  overflow: auto;
  background: var(--code-bg);
  color: var(--code-text);
  border-radius: 8px;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-word;
}

.clarification-box {
  padding: 8px 10px;
  border-left: 3px solid var(--warning);
  border-radius: 0 6px 6px 0;
  background: var(--warning-soft);
  font-size: 12px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.citation-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.citation-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 7px 8px;
  border: 1px solid var(--border-soft);
  border-radius: 7px;
  background: var(--panel);
}

.citation-no {
  flex-shrink: 0;
  font-size: 11px;
  font-weight: 700;
  color: var(--accent);
  padding-top: 1px;
}

.citation-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.citation-title {
  font-size: 12.5px;
  font-weight: 600;
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.citation-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.tool-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.tool-card {
  padding: 8px 9px;
  border: 1px solid var(--border-soft);
  border-left: 3px solid var(--primary);
  border-radius: 7px;
  background: var(--panel);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.tool-card.is-error {
  border-left-color: var(--danger);
  background: var(--danger-soft);
}

.tool-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.tool-name {
  font-size: 11.5px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.trace-timeline {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.trace-item {
  --stage-color: var(--border-strong);
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 7px 9px;
  border: 1px solid var(--border-soft);
  border-left: 3px solid var(--stage-color);
  border-radius: 7px;
  background: var(--panel);
}

.stage-tone-accent {
  --stage-color: var(--accent);
}

.stage-tone-primary {
  --stage-color: var(--primary);
}

.stage-tone-info {
  --stage-color: var(--info);
}

.stage-tone-warning {
  --stage-color: var(--warning);
}

.stage-tone-neutral {
  --stage-color: var(--border-strong);
}

.trace-icon {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 22px;
  height: 22px;
  border: 1px solid var(--stage-color);
  border-radius: 50%;
  color: var(--stage-color);
  font-size: 11px;
  line-height: 1;
}

.trace-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.trace-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.trace-stage {
  font-size: 12px;
  font-weight: 600;
  color: var(--text);
}

.trace-stage-raw {
  margin-left: 3px;
  font-size: 9.5px;
  font-weight: 400;
  color: var(--text-muted);
}

.trace-name {
  font-size: 10.5px;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.turn-fallback {
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.transcript-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.transcript-item {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.transcript-item .badge {
  align-self: flex-start;
}

.raw-evidence {
  padding: 10px 11px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
}

.raw-json {
  max-height: 420px;
}

@media (max-width: 720px) {
  .turn-grid {
    grid-template-columns: 1fr;
  }
}
</style>
