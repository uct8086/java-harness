// Pure presentation helpers for the evaluation workbench (/eval).
// One place for evaluation-specific number/CI/date formatting and label/tone mappings.
import { glossaryText } from './evalGlossary.js'

export const EVAL_PLACEHOLDER = '—'

const DATE_TIME_FORMATTER = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false
})

export function toNumber(value) {
  if (typeof value === 'number') return Number.isFinite(value) ? value : null
  if (typeof value === 'string' && value.trim() !== '') {
    const parsed = Number(value)
    return Number.isFinite(parsed) ? parsed : null
  }
  return null
}

export function formatPercent(value, digits = 1) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  return `${(n * 100).toFixed(digits)}%`
}

export function formatCi(ci, { digits = 1 } = {}) {
  const lower = toNumber(ci?.lower)
  const upper = toNumber(ci?.upper)
  if (lower == null || upper == null) return EVAL_PLACEHOLDER
  const fmt = (n) => `${(n * 100).toFixed(digits)}%`
  return `[${fmt(lower)}, ${fmt(upper)}]`
}

export function ciNote(ci) {
  if (!ci) return ''
  const parts = []
  if (ci.method) parts.push(String(ci.method))
  if (toNumber(ci.n) != null) parts.push(`n=${formatInt(ci.n)}`)
  return parts.join(' · ')
}

function signedAbs(n, formatAbs) {
  if (n === 0) return formatAbs(0)
  return `${n > 0 ? '+' : '−'}${formatAbs(Math.abs(n))}`
}

export function formatSignedPercentPoint(value, digits = 1) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  return signedAbs(n, (abs) => `${(abs * 100).toFixed(digits)} pp`)
}

export function formatSignedInt(value) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  return signedAbs(n, (abs) => formatInt(abs))
}

export function formatSignedCost(value, digits = 4) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  return signedAbs(n, (abs) => `$${abs.toFixed(digits)}`)
}

export function formatSignedDuration(value) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  const formatAbs = (abs) => {
    if (abs === 0) return '0 ms'
    if (abs < 1000) return `${Math.round(abs)} ms`
    return `${(abs / 1000).toFixed(2)} s`
  }
  return signedAbs(n, formatAbs)
}

export function deltaTone(value, { lowerIsBetter = false } = {}) {
  const n = toNumber(value)
  if (n == null) return 'none'
  if (n === 0) return 'flat'
  if (lowerIsBetter) return n < 0 ? 'good' : 'bad'
  return n > 0 ? 'good' : 'bad'
}

export function deltaArrow(value) {
  const n = toNumber(value)
  if (n == null) return '—'
  if (n > 0) return '▲'
  if (n < 0) return '▼'
  return '＝'
}

export function formatCost(value, digits = 4) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  return `$${n.toFixed(digits)}`
}

export function formatDuration(ms) {
  const n = toNumber(ms)
  if (n == null) return EVAL_PLACEHOLDER
  const abs = Math.abs(n)
  if (abs < 1000) return `${Math.round(n)} ms`
  if (abs < 60000) return `${(n / 1000).toFixed(2)} s`
  return `${(n / 60000).toFixed(2)} min`
}

export function formatInt(value) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  return Math.round(n).toLocaleString('en-US')
}

export function formatTokens(value) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  const abs = Math.abs(n)
  if (abs >= 1e6) return `${(n / 1e6).toFixed(2)}M`
  if (abs >= 1e4) return `${(n / 1e3).toFixed(1)}k`
  return formatInt(n)
}

export function formatScore(value, digits = 2) {
  const n = toNumber(value)
  if (n == null) return EVAL_PLACEHOLDER
  return n.toFixed(digits)
}

export function formatDateTime(value) {
  if (!value) return EVAL_PLACEHOLDER
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  return DATE_TIME_FORMATTER.format(date)
}

export function shortHash(value, length = 12) {
  if (value == null || value === '') return EVAL_PLACEHOLDER
  const text = String(value)
  return text.length <= length ? text : `${text.slice(0, length)}…`
}

export function formatGateValue(value) {
  if (value == null) return EVAL_PLACEHOLDER
  if (typeof value === 'boolean') return value ? 'true' : 'false'
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) return EVAL_PLACEHOLDER
    return Number.isInteger(value) ? String(value) : String(Number(value.toFixed(4)))
  }
  if (typeof value === 'string') return value || EVAL_PLACEHOLDER
  return prettyJson(value)
}

export function prettyJson(value) {
  if (value == null) return EVAL_PLACEHOLDER
  try {
    return JSON.stringify(value, null, 2)
  } catch (error) {
    return String(value)
  }
}

// ---------- Verdict / status / gate label + tone mappings ----------

export const TRIAL_VERDICTS = [
  'SCORED_PASS',
  'SCORED_FAIL',
  'LIMIT',
  'ERROR',
  'UNSCORED',
  'CANCELLED',
  'EXCLUDED',
  'ZEROED'
]

const VERDICT_META = {
  SCORED_PASS: { label: 'SCORED_PASS', tone: 'success', cls: 'badge-success' },
  SCORED_FAIL: { label: 'SCORED_FAIL', tone: 'danger', cls: 'badge-danger' },
  LIMIT: { label: 'LIMIT', tone: 'warning', cls: 'badge-warning' },
  ERROR: { label: 'ERROR', tone: 'danger', cls: 'badge-danger' },
  UNSCORED: { label: 'UNSCORED', tone: 'neutral', cls: '' },
  CANCELLED: { label: 'CANCELLED', tone: 'neutral', cls: '' },
  EXCLUDED: { label: 'EXCLUDED', tone: 'neutral', cls: '' },
  ZEROED: { label: 'ZEROED', tone: 'warning', cls: 'badge-warning' }
}

export function verdictMeta(value) {
  const key = String(value || '').trim().toUpperCase()
  if (VERDICT_META[key]) {
    return { ...VERDICT_META[key], note: glossaryText(`verdict.${key}`) }
  }
  return {
    label: key || 'UNKNOWN',
    tone: 'neutral',
    cls: '',
    note: key ? '未知 verdict' : '无 verdict'
  }
}

const GRADER_VERDICT_META = {
  PASS: { label: 'PASS', tone: 'success', cls: 'badge-success' },
  FAIL: { label: 'FAIL', tone: 'danger', cls: 'badge-danger' },
  ERROR: { label: 'ERROR', tone: 'warning', cls: 'badge-warning' },
  SKIP: { label: 'SKIP', tone: 'neutral', cls: '' }
}

export function graderVerdictMeta(value) {
  const key = String(value || '').trim().toUpperCase()
  if (GRADER_VERDICT_META[key]) {
    return { ...GRADER_VERDICT_META[key], note: glossaryText(`grader.${key}`) }
  }
  return {
    label: key || 'UNKNOWN',
    tone: 'neutral',
    cls: '',
    note: key ? '未知 grader verdict' : '无 grader verdict'
  }
}

const RUN_STATUS_META = {
  PENDING: { label: 'PENDING', tone: 'warning', cls: 'badge-warning' },
  RUNNING: { label: 'RUNNING', tone: 'info', cls: 'badge-info' },
  COMPLETED: { label: 'COMPLETED', tone: 'success', cls: 'badge-success' },
  FAILED: { label: 'FAILED', tone: 'danger', cls: 'badge-danger' },
  CANCELLED: { label: 'CANCELLED', tone: 'neutral', cls: '' }
}

export function runStatusMeta(status) {
  const key = String(status || '').trim().toUpperCase()
  if (RUN_STATUS_META[key]) {
    return { ...RUN_STATUS_META[key], note: glossaryText(`status.${key}`) }
  }
  return {
    label: key || 'UNKNOWN',
    tone: 'neutral',
    cls: '',
    note: key ? '未知运行状态' : '无运行状态'
  }
}

export function gateMeta(passed) {
  if (passed === true) {
    return { label: 'PASS', tone: 'success', cls: 'badge-success', note: glossaryText('gate.PASS') }
  }
  if (passed === false) {
    return { label: 'FAIL', tone: 'danger', cls: 'badge-danger', note: glossaryText('gate.FAIL') }
  }
  return { label: '—', tone: 'neutral', cls: '', note: glossaryText('gate.pending') }
}

export function isActiveRunStatus(status) {
  const key = String(status || '').trim().toUpperCase()
  return key === 'PENDING' || key === 'RUNNING'
}

// ---------- B1 custom case / suite id rules (mirror EvalCustomCaseService) ----------

/** Suite id: 2..64 chars, lowercase letter/digit start, lowercase letters/digits/-/_. */
export const EVAL_SUITE_ID_RE = /^[a-z0-9][a-z0-9-_]{1,63}$/

/** Case id: 1..128 chars, lowercase letter/digit start, lowercase letters/digits/-/_. */
export const EVAL_CASE_ID_RE = /^[a-z0-9][a-z0-9_-]{0,127}$/

// ---------- B2 canary webhook status meta ----------

const WEBHOOK_STATUS_META = {
  SENT: { cls: 'badge-success', tipKey: 'canary.webhookStatus.SENT' },
  FAILED: { cls: 'badge-danger', tipKey: 'canary.webhookStatus.FAILED' },
  DISABLED: { cls: '', tipKey: 'canary.webhookStatus.DISABLED' },
  COOLDOWN: { cls: 'badge-warning', tipKey: 'canary.webhookStatus.COOLDOWN' },
  NOT_NEEDED: { cls: 'badge-info', tipKey: 'canary.webhookStatus.NOT_NEEDED' }
}

export function canaryWebhookMeta(status) {
  const key = String(status || '').trim().toUpperCase()
  if (WEBHOOK_STATUS_META[key]) {
    return { label: key, cls: WEBHOOK_STATUS_META[key].cls, tipKey: WEBHOOK_STATUS_META[key].tipKey }
  }
  return {
    label: key || EVAL_PLACEHOLDER,
    cls: '',
    tipKey: key ? 'canary.webhookStatus' : ''
  }
}

// ---------- Suite case metadata ----------

export function riskBadgeClass(risk) {
  const key = String(risk || '').toLowerCase()
  if (['low', 'lowest', 'minor'].includes(key)) return 'badge-success'
  if (['medium', 'moderate', 'major'].includes(key)) return 'badge-warning'
  if (['high', 'critical', 'severe'].includes(key)) return 'badge-danger'
  return ''
}

export function severityBadgeClass(severity) {
  const key = String(severity || '').toLowerCase()
  if (['minor', 'low', 'lowest'].includes(key)) return 'badge-info'
  if (['major', 'medium', 'moderate'].includes(key)) return 'badge-warning'
  if (['critical', 'high', 'severe'].includes(key)) return 'badge-danger'
  return ''
}

// ---------- Counts (multi-state verdict distribution) ----------

const COUNT_FIELDS = [
  ['pass', 'pass'],
  ['fail', 'fail'],
  ['limit', 'limit'],
  ['error', 'error'],
  ['unscored', 'unscored'],
  ['cancelled', 'cancelled'],
  ['excluded', 'excluded'],
  ['zeroed', 'zeroed']
]

export function buildCountSegments(counts) {
  const source = counts || {}
  const entries = COUNT_FIELDS.map(([key, label]) => {
    const raw = toNumber(source?.[key])
    return { key, label, value: raw == null ? null : Math.max(0, raw) }
  })
  const sum = entries.reduce((acc, item) => acc + (item.value || 0), 0)
  const planned = toNumber(source?.planned)
  const total = planned != null && planned > 0 ? planned : sum
  return entries.map((item) => {
    const ratio = item.value != null && total > 0 ? item.value / total : null
    return {
      ...item,
      displayValue: item.value == null ? EVAL_PLACEHOLDER : formatInt(item.value),
      pct: ratio == null ? 0 : Math.min(100, Math.max(0, ratio * 100)),
      pctLabel: formatPercent(ratio)
    }
  })
}

export function formatCountsBrief(counts) {
  if (!counts) return EVAL_PLACEHOLDER
  const parts = []
  for (const key of ['pass', 'fail', 'limit', 'error', 'unscored']) {
    const value = toNumber(counts[key])
    if (value != null) parts.push(`${key} ${formatInt(value)}`)
  }
  for (const key of ['cancelled', 'excluded', 'zeroed']) {
    const value = toNumber(counts[key])
    if (value != null && value > 0) parts.push(`${key} ${formatInt(value)}`)
  }
  return parts.length ? parts.join(' · ') : EVAL_PLACEHOLDER
}

// Compact count chips for the run ledger; each item carries its own tooltip key.
export function buildCountItems(counts, { includeZeroExtras = false } = {}) {
  if (!counts) return []
  const items = []
  for (const [key, label] of COUNT_FIELDS) {
    const value = toNumber(counts[key])
    if (value == null) continue
    const isExtra = key === 'cancelled' || key === 'excluded' || key === 'zeroed'
    if (isExtra && value <= 0 && !includeZeroExtras) continue
    items.push({ key, label, value: formatInt(value), tipKey: `counts.${key}` })
  }
  return items
}

// Multi-line tooltip describing each count abbreviation and its current value.
export function countsTip(counts) {
  const items = buildCountItems(counts)
  const header = glossaryText('counts.rule')
  if (!items.length) return header
  const lines = items.map((item) => `${item.label} ${item.value} — ${glossaryText(item.tipKey)}`)
  return `${header}\n${lines.join('\n')}`
}

// ---------- Trace timeline helpers ----------

const STAGE_META = {
  query_rewrite: { label: '查询改写', icon: '⇄', tone: 'accent' },
  memory_retrieve: { label: '记忆检索', icon: '◈', tone: 'primary' },
  rag_route: { label: 'RAG 路由', icon: '⌖', tone: 'info' },
  rag_retrieve: { label: 'RAG 检索', icon: '⌕', tone: 'info' },
  context_build: { label: '上下文构建', icon: '▤', tone: 'primary' },
  llm_call: { label: 'LLM 调用', icon: '✦', tone: 'accent' },
  tool: { label: '工具调用', icon: '⚙', tone: 'warning' }
}

export function stageMeta(stage) {
  const key = String(stage || '').trim().toLowerCase()
  const base = STAGE_META[key]
  if (base) return { stage: stage || key, ...base }
  return { stage: stage || 'trace', label: stage || 'trace', icon: '·', tone: 'neutral' }
}

export function traceStatusBadgeClass(status) {
  const key = String(status || '').trim().toLowerCase()
  if (!key) return ''
  if (['ok', 'success', 'completed', 'done', 'pass'].includes(key)) return 'badge-success'
  if (['error', 'failed', 'fail', 'timeout'].includes(key)) return 'badge-danger'
  if (['skip', 'skipped', 'cancelled'].includes(key)) return ''
  return 'badge-info'
}
