<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useTooltip } from '@/composables/useTooltip'

const { state, hideTooltip } = useTooltip()

const panelRef = ref(null)
const position = ref({ left: 0, top: 0, placement: 'top' })

const GAP = 8
const MARGIN = 8
let rafId = 0

function clamp(value, min, max) {
  return Math.min(Math.max(value, min), max)
}

function updatePosition() {
  const anchor = state.anchorEl
  const panel = panelRef.value
  if (!anchor || !panel) return
  const rect = anchor.getBoundingClientRect()
  const tipRect = panel.getBoundingClientRect()
  const vw = window.innerWidth
  const vh = window.innerHeight

  let placement = state.placement || 'top'
  if (placement === 'top' && rect.top - tipRect.height - GAP < MARGIN) placement = 'bottom'
  else if (placement === 'bottom' && rect.bottom + GAP + tipRect.height > vh - MARGIN) placement = 'top'
  else if (placement === 'left' && rect.left - tipRect.width - GAP < MARGIN) placement = 'right'
  else if (placement === 'right' && rect.right + GAP + tipRect.width > vw - MARGIN) placement = 'left'

  let left
  let top
  if (placement === 'left') {
    left = rect.left - tipRect.width - GAP
    top = rect.top + rect.height / 2 - tipRect.height / 2
  } else if (placement === 'right') {
    left = rect.right + GAP
    top = rect.top + rect.height / 2 - tipRect.height / 2
  } else {
    left = rect.left + rect.width / 2 - tipRect.width / 2
    top = placement === 'top' ? rect.top - tipRect.height - GAP : rect.bottom + GAP
  }

  position.value = {
    left: clamp(left, MARGIN, Math.max(MARGIN, vw - tipRect.width - MARGIN)),
    top: clamp(top, MARGIN, Math.max(MARGIN, vh - tipRect.height - MARGIN)),
    placement
  }
}

function schedulePosition() {
  if (rafId) cancelAnimationFrame(rafId)
  rafId = requestAnimationFrame(() => {
    rafId = 0
    updatePosition()
  })
}

function onDismiss() {
  hideTooltip()
}

function onScroll() {
  hideTooltip()
}

function onKeydown(event) {
  if (event.key === 'Escape' && state.open) {
    event.preventDefault()
    event.stopPropagation()
    event.stopImmediatePropagation()
    hideTooltip()
  }
}

function attachListeners() {
  window.addEventListener('scroll', onScroll, true)
  window.addEventListener('resize', onDismiss)
  window.addEventListener('keydown', onKeydown, true)
}

function detachListeners() {
  window.removeEventListener('scroll', onScroll, true)
  window.removeEventListener('resize', onDismiss)
  window.removeEventListener('keydown', onKeydown, true)
  if (rafId) {
    cancelAnimationFrame(rafId)
    rafId = 0
  }
}

watch(
  () => state.open,
  (open) => {
    if (open) {
      nextTick(() => {
        updatePosition()
        schedulePosition()
      })
    }
  }
)

watch(
  () => [state.anchorId, state.text, state.title, state.placement],
  () => {
    if (state.open) nextTick(schedulePosition)
  }
)

onMounted(attachListeners)
onBeforeUnmount(detachListeners)
</script>

<template>
  <Teleport to="body">
    <Transition name="tooltip">
      <div
        v-if="state.open"
        id="app-tooltip-panel"
        ref="panelRef"
        class="tooltip-panel"
        :class="`is-${position.placement}`"
        role="tooltip"
        :style="{ left: `${position.left}px`, top: `${position.top}px` }"
      >
        <p v-if="state.title" class="tooltip-title mono">{{ state.title }}</p>
        <p class="tooltip-text">{{ state.text }}</p>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.tooltip-panel {
  position: fixed;
  z-index: var(--z-tooltip);
  width: max-content;
  max-width: min(300px, calc(100vw - 16px));
  padding: 8px 10px 9px;
  pointer-events: none;
  color: var(--ink-text);
  background:
    radial-gradient(rgba(255, 255, 255, .055) 0.6px, transparent 0.6px) 0 0 / 14px 14px,
    var(--ink);
  border: 1px solid rgba(255, 255, 255, .16);
  border-radius: 8px;
  box-shadow: 0 12px 30px rgba(8, 12, 22, .38);
}

.tooltip-title {
  margin: 0 0 3px;
  font-size: 9px;
  font-weight: 600;
  letter-spacing: .1em;
  color: #f5c27b;
}

.tooltip-text {
  margin: 0;
  font-size: 12px;
  line-height: 1.55;
  color: #ece7d9;
  white-space: pre-line;
  overflow-wrap: anywhere;
}

.tooltip-enter-active,
.tooltip-leave-active {
  transition: opacity .12s ease;
}

.tooltip-enter-from,
.tooltip-leave-to {
  opacity: 0;
}
</style>
