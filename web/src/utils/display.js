// Pure presentation helpers shared by the knowledge workbench and chat citations.

export function apiErrorMessage(error, fallback = '请求失败') {
  return error?.response?.data?.message
    || error?.response?.data?.error
    || error?.message
    || fallback
}

export function normalizeCitations(value) {
  return Array.isArray(value) ? value : []
}

export function formatScore(score) {
  if (score == null || score === '' || Number.isNaN(Number(score))) return '-'
  return Number(score).toFixed(2)
}

export function shortId(id, length = 8) {
  if (id == null || id === '') return '-'
  const text = String(id)
  return text.length <= length ? text : `${text.slice(0, length)}…`
}

export function truncateText(text, max = 420) {
  if (!text) return ''
  const value = String(text)
  if (value.length <= max) return value
  return `${value.slice(0, max).trimEnd()}…`
}

// Copy text to clipboard with a legacy fallback for non-secure contexts.
export async function copyToClipboard(text) {
  const value = text == null ? '' : String(text)
  if (!value) return false
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(value)
      return true
    }
  } catch (e) {
    // fall through to legacy fallback
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = value
    ta.setAttribute('readonly', '')
    ta.style.position = 'fixed'
    ta.style.top = '-1000px'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch (e) {
    return false
  }
}

// Parse comma / Chinese comma / whitespace separated ids into a unique list.
export function parseIdList(raw) {
  if (typeof raw !== 'string') return []
  const seen = new Set()
  const out = []
  for (const part of raw.split(/[\s,，、;；]+/)) {
    const value = part.trim()
    if (!value || seen.has(value)) continue
    seen.add(value)
    out.push(value)
  }
  return out
}

export function documentStatusClass(status) {
  switch (String(status || '').toLowerCase()) {
    case 'active':
      return 'badge-success'
    case 'failed':
      return 'badge-danger'
    case 'indexing':
      return 'badge-warning'
    default:
      return ''
  }
}

export function wikiStatusClass(status) {
  switch (String(status || '').toLowerCase()) {
    case 'active':
      return 'badge-success'
    case 'stale':
      return 'badge-warning'
    case 'archived':
      return ''
    default:
      return 'badge-info'
  }
}

export function wikiStatusNote(status) {
  switch (String(status || '').toLowerCase()) {
    case 'active':
      return '自动注入候选'
    case 'stale':
      return '不参与自动注入 · 可重建'
    case 'archived':
      return '已归档 · 默认隐藏'
    default:
      return ''
  }
}
