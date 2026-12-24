import { nextTick, onBeforeUnmount, onMounted, watch } from 'vue'

// Shared overlay accessibility behavior for AppModal / AppDrawer / ConfirmDialog:
// - keeps a stack so nested overlays only let the topmost handle ESC / Tab
// - locks body scroll while any overlay is open (restores previous overflow)
// - moves focus into the panel on open and restores it to the trigger on close
// - traps Tab focus inside the panel
const FOCUSABLE_SELECTOR = [
  'a[href]',
  'button:not([disabled])',
  'input:not([disabled]):not([type="hidden"])',
  'select:not([disabled])',
  'textarea:not([disabled])',
  '[contenteditable="true"]',
  '[tabindex]:not([tabindex="-1"])'
].join(',')

const overlayStack = []
let scrollLockCount = 0
let previousBodyOverflow = ''

function lockBodyScroll() {
  if (scrollLockCount === 0) {
    previousBodyOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
  }
  scrollLockCount += 1
}

function unlockBodyScroll() {
  if (scrollLockCount === 0) return
  scrollLockCount -= 1
  if (scrollLockCount === 0) {
    document.body.style.overflow = previousBodyOverflow
  }
}

function readOpen(open) {
  if (typeof open === 'function') return !!open()
  return !!open?.value
}

function getFocusable(panel) {
  if (!panel) return []
  return Array.from(panel.querySelectorAll(FOCUSABLE_SELECTOR)).filter((el) => {
    if (el.hasAttribute('disabled')) return false
    if (el.getAttribute('aria-hidden') === 'true') return false
    return el.getClientRects().length > 0
  })
}

export function useOverlayBehavior({
  open,
  panelRef,
  onClose,
  isPersistent = () => false,
  initialFocus = null,
  lockScroll = true
}) {
  const token = Symbol('overlay')
  let active = false
  let restoreTarget = null
  let scrollLocked = false

  function focusInitial() {
    const panel = panelRef.value
    if (!panel) return
    const preferred = typeof initialFocus === 'function' ? initialFocus() : null
    if (preferred && typeof preferred.focus === 'function') {
      preferred.focus()
      return
    }
    const focusables = getFocusable(panel)
    if (focusables.length) focusables[0].focus()
    else panel.focus()
  }

  function onKeydown(event) {
    if (!active || overlayStack[overlayStack.length - 1] !== token) return

    if (event.key === 'Escape') {
      if (isPersistent()) return
      event.preventDefault()
      event.stopPropagation()
      onClose?.()
      return
    }

    if (event.key !== 'Tab') return
    const panel = panelRef.value
    if (!panel) return
    const focusables = getFocusable(panel)
    if (!focusables.length) {
      event.preventDefault()
      panel.focus()
      return
    }
    const first = focusables[0]
    const last = focusables[focusables.length - 1]
    const current = document.activeElement
    if (!panel.contains(current)) {
      event.preventDefault()
      ;(event.shiftKey ? last : first).focus()
      return
    }
    if (event.shiftKey && current === first) {
      event.preventDefault()
      last.focus()
    } else if (!event.shiftKey && current === last) {
      event.preventDefault()
      first.focus()
    }
  }

  function activate() {
    if (active) return
    active = true
    restoreTarget = document.activeElement instanceof HTMLElement ? document.activeElement : null
    overlayStack.push(token)
    if (lockScroll) {
      lockBodyScroll()
      scrollLocked = true
    }
    window.addEventListener('keydown', onKeydown, true)
    nextTick(focusInitial)
  }

  function deactivate() {
    if (!active) return
    active = false
    const index = overlayStack.indexOf(token)
    if (index >= 0) overlayStack.splice(index, 1)
    if (scrollLocked) {
      unlockBodyScroll()
      scrollLocked = false
    }
    window.removeEventListener('keydown', onKeydown, true)
    if (restoreTarget && document.contains(restoreTarget) && typeof restoreTarget.focus === 'function') {
      restoreTarget.focus()
    }
    restoreTarget = null
  }

  watch(
    open,
    (value) => {
      if (value) activate()
      else deactivate()
    }
  )

  onMounted(() => {
    if (readOpen(open)) activate()
  })

  onBeforeUnmount(deactivate)
}
