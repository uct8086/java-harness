import { reactive, readonly } from 'vue'

// Global singleton toast store (module-scoped, no provide/inject needed).
// Any view/component/composable can call useToast() and get the same queue.

export const TOAST_DEFAULT_DURATION = 2500
export const TOAST_MAX_VISIBLE = 4

const TOAST_TYPES = ['ok', 'err', 'warn', 'info']

const state = reactive({ items: [] })
const toasts = readonly(state.items)

const timers = new Map()
const deadlines = new Map()
const remaining = new Map()
const pauseReasons = new Map()
let seq = 0

function normalizeType(type) {
  return TOAST_TYPES.includes(type) ? type : 'info'
}

function normalizeDuration(duration) {
  if (duration === undefined || duration === null) return TOAST_DEFAULT_DURATION
  const value = Number(duration)
  if (!Number.isFinite(value) || value < 0) return TOAST_DEFAULT_DURATION
  return value
}

function normalizeAction(action) {
  if (!action || typeof action !== 'object' || !action.label) return null
  return {
    label: String(action.label),
    onClick: typeof action.onClick === 'function' ? action.onClick : null,
    dismissOnClick: action.dismissOnClick !== false
  }
}

function findToast(id) {
  return state.items.find((item) => item.id === id) || null
}

function clearTimer(id) {
  const timer = timers.get(id)
  if (timer != null) {
    clearTimeout(timer)
    timers.delete(id)
  }
}

function removeToast(id) {
  clearTimer(id)
  deadlines.delete(id)
  remaining.delete(id)
  pauseReasons.delete(id)
  const index = state.items.findIndex((item) => item.id === id)
  if (index >= 0) state.items.splice(index, 1)
}

function schedule(id) {
  const item = findToast(id)
  if (!item) return
  clearTimer(id)
  const left = remaining.get(id) ?? item.duration
  if (!(left > 0)) {
    if (item.duration > 0) removeToast(id)
    return
  }
  deadlines.set(id, Date.now() + left)
  timers.set(
    id,
    setTimeout(() => {
      removeToast(id)
    }, left)
  )
}

function show(input = {}) {
  const text = input.text == null ? '' : String(input.text).trim()
  if (!text) return null
  const type = normalizeType(input.type)
  const duration = normalizeDuration(input.duration)
  const action = normalizeAction(input.action)

  // Merge identical consecutive notices: keep one card, refresh its timer/action.
  const existing = state.items.find((item) => item.type === type && item.text === text)
  if (existing) {
    existing.action = action
    existing.duration = duration
    remaining.set(existing.id, duration)
    if (duration > 0) {
      if (pauseReasons.has(existing.id)) clearTimer(existing.id)
      else schedule(existing.id)
    } else {
      clearTimer(existing.id)
      deadlines.delete(existing.id)
    }
    existing.paused = pauseReasons.has(existing.id)
    return existing.id
  }

  // Bound the stack: drop the oldest card instead of flooding the viewport.
  while (state.items.length >= TOAST_MAX_VISIBLE) {
    removeToast(state.items[0].id)
  }

  const id = `toast-${++seq}`
  const item = { id, type, text, duration, action, paused: false }
  state.items.push(item)
  remaining.set(id, duration)
  if (duration > 0) schedule(id)
  return id
}

function dismiss(id) {
  if (!id) return
  removeToast(id)
}

function clear() {
  for (const id of Array.from(timers.keys())) clearTimer(id)
  deadlines.clear()
  remaining.clear()
  pauseReasons.clear()
  state.items.splice(0, state.items.length)
}

function pause(id, reason = 'hover') {
  const item = findToast(id)
  if (!item || !(item.duration > 0)) return
  const reasons = pauseReasons.get(id) || new Set()
  if (reasons.has(reason)) return
  reasons.add(reason)
  pauseReasons.set(id, reasons)
  if (timers.has(id)) {
    const deadline = deadlines.get(id) ?? Date.now()
    remaining.set(id, Math.max(0, deadline - Date.now()))
    clearTimer(id)
  }
  item.paused = true
}

function resume(id, reason = 'hover') {
  const item = findToast(id)
  if (!item) return
  const reasons = pauseReasons.get(id)
  if (reasons) {
    reasons.delete(reason)
    if (!reasons.size) pauseReasons.delete(id)
  }
  if (pauseReasons.has(id)) return
  item.paused = false
  if (item.duration > 0 && !timers.has(id)) {
    if (!remaining.has(id)) remaining.set(id, item.duration)
    schedule(id)
  }
}

function triggerAction(id) {
  const item = findToast(id)
  if (!item?.action) return
  const { onClick, dismissOnClick } = item.action
  if (dismissOnClick) removeToast(id)
  if (typeof onClick === 'function') {
    try {
      const result = onClick()
      if (result && typeof result.catch === 'function') result.catch(() => {})
    } catch (error) {
      // Action handlers own their error handling; a broken action must not
      // take down the toast host.
    }
  }
}

function ok(text, options = {}) {
  return show({ ...options, type: 'ok', text })
}

function err(text, options = {}) {
  return show({ ...options, type: 'err', text })
}

function warn(text, options = {}) {
  return show({ ...options, type: 'warn', text })
}

function info(text, options = {}) {
  return show({ ...options, type: 'info', text })
}

export function useToast() {
  return {
    toasts,
    show,
    ok,
    err,
    warn,
    info,
    dismiss,
    clear,
    pause,
    resume,
    triggerAction
  }
}
