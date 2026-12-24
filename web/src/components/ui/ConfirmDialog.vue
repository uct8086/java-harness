<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useOverlayBehavior } from '@/composables/useOverlayBehavior'

let confirmSeq = 0

const props = defineProps({
  open: { type: Boolean, default: false },
  title: { type: String, default: '确认操作' },
  eyebrow: { type: String, default: 'CONFIRM / ACTION' },
  message: { type: String, default: '' },
  confirmText: { type: String, default: '确认' },
  cancelText: { type: String, default: '取消' },
  danger: { type: Boolean, default: false },
  loading: { type: Boolean, default: false }
})

const emit = defineEmits(['confirm', 'cancel'])

const titleId = `confirm-dialog-title-${++confirmSeq}`
const messageId = `confirm-dialog-message-${++confirmSeq}`
const panelRef = ref(null)
const cancelRef = ref(null)

const confirmClass = computed(() => (props.danger ? 'btn btn-danger-solid' : 'btn btn-primary'))

function onClose() {
  if (props.loading) return
  emit('cancel')
}

function onOutsidePointer(event) {
  if (!props.open || props.loading) return
  const panel = panelRef.value
  if (!panel) return
  const target = event.target
  if (target instanceof Node && panel.contains(target)) return
  // Another stacked confirm panel is not an "outside" click for this one.
  if (target instanceof Element && target.closest('[data-confirm-dialog]')) return
  emit('cancel')
}

useOverlayBehavior({
  open: () => props.open,
  panelRef,
  onClose,
  isPersistent: () => props.loading,
  initialFocus: () => cancelRef.value,
  lockScroll: false
})

watch(
  () => props.open,
  (open) => {
    if (open) document.addEventListener('pointerdown', onOutsidePointer, true)
    else document.removeEventListener('pointerdown', onOutsidePointer, true)
  },
  { immediate: true }
)

onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', onOutsidePointer, true)
})
</script>

<template>
  <Teleport to="body">
    <Transition name="confirm">
      <section
        v-if="open"
        ref="panelRef"
        class="confirm-panel"
        :class="{ 'is-danger': danger, 'is-loading': loading }"
        role="alertdialog"
        aria-modal="false"
        :aria-labelledby="titleId"
        :aria-describedby="messageId"
        tabindex="-1"
        data-confirm-dialog
      >
        <span class="confirm-rail" aria-hidden="true"></span>

        <header class="confirm-head">
          <span class="confirm-stamp serif" aria-hidden="true">{{ danger ? '!' : '?' }}</span>
          <div class="confirm-heading">
            <p class="confirm-eyebrow mono">{{ eyebrow }}</p>
            <h2 :id="titleId" class="confirm-title">{{ title }}</h2>
          </div>
          <button
            type="button"
            class="confirm-close"
            aria-label="取消并关闭"
            :disabled="loading"
            @click="onClose"
          >
            ×
          </button>
        </header>

        <div :id="messageId" class="confirm-body">
          <slot>
            <p v-if="message" class="confirm-message">{{ message }}</p>
          </slot>
        </div>

        <footer class="confirm-foot">
          <span class="confirm-hint mono" aria-hidden="true">ESC · 待确认</span>
          <button ref="cancelRef" type="button" class="btn confirm-cancel" :disabled="loading" @click="onClose">
            {{ cancelText }}
          </button>
          <button type="button" :class="confirmClass" :disabled="loading" @click="emit('confirm')">
            {{ loading ? '处理中…' : confirmText }}
          </button>
        </footer>
      </section>
    </Transition>
  </Teleport>
</template>

<style scoped>
.confirm-panel {
  --confirm-accent: var(--primary);
  --confirm-soft: var(--primary-soft);
  --confirm-line: var(--primary-line);
  position: fixed;
  right: 18px;
  bottom: 18px;
  z-index: var(--z-confirm);
  width: min(420px, calc(100vw - 24px));
  max-height: calc(100vh - 36px);
  max-height: calc(100dvh - 36px);
  overflow: hidden auto;
  color: var(--text);
  background:
    radial-gradient(rgba(20, 26, 46, .055) 0.6px, transparent 0.6px) 0 0 / 16px 16px,
    var(--panel);
  border: 1px solid var(--border);
  border-left: 4px solid var(--confirm-accent);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-modal);
}

.confirm-panel.is-danger {
  --confirm-accent: var(--danger);
  --confirm-soft: var(--danger-soft);
  --confirm-line: var(--danger-line);
}

.confirm-panel:focus {
  outline: none;
}

.confirm-rail {
  position: absolute;
  inset: 0 auto 0 0;
  width: 4px;
  background: linear-gradient(180deg, var(--confirm-accent), rgba(255, 255, 255, .08));
  opacity: .28;
  pointer-events: none;
}

.confirm-head {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 13px 14px 10px 16px;
  border-bottom: 1px solid var(--border-soft);
  background: rgba(255, 253, 248, .72);
}

.confirm-stamp {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  border: 1px solid var(--confirm-accent);
  border-radius: 6px;
  background: var(--confirm-soft);
  color: var(--confirm-accent);
  font-size: 15px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 0 0 2px rgba(255, 253, 248, .68);
}

.confirm-heading {
  flex: 1;
  min-width: 0;
}

.confirm-eyebrow {
  margin: 0 0 3px;
  font-size: 8.5px;
  font-weight: 600;
  letter-spacing: .16em;
  color: var(--confirm-accent);
}

.confirm-title {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 19px;
  font-weight: 600;
  line-height: 1.28;
  color: var(--text);
  overflow-wrap: anywhere;
}

.confirm-close {
  flex-shrink: 0;
  display: inline-grid;
  place-items: center;
  width: 24px;
  height: 24px;
  margin: -2px -3px 0 0;
  padding: 0;
  border: none;
  border-radius: 50%;
  background: transparent;
  color: var(--text-faint);
  font-size: 18px;
  line-height: 1;
  transition: background var(--dur-fast) ease, color var(--dur-fast) ease;
}

.confirm-close:hover:not(:disabled) {
  background: rgba(20, 26, 46, .07);
  color: var(--text);
}

.confirm-body {
  min-width: 0;
  padding: 11px 16px 12px;
}

.confirm-message {
  margin: 0;
  font-size: 13px;
  line-height: 1.65;
  color: var(--text);
  white-space: pre-line;
  overflow-wrap: anywhere;
}

.confirm-foot {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
  padding: 10px 14px 11px 16px;
  border-top: 1px solid var(--border-soft);
  background: rgba(248, 243, 232, .74);
}

.confirm-hint {
  margin-right: auto;
  font-size: 8.5px;
  letter-spacing: .12em;
  color: var(--text-faint);
}

.confirm-enter-active {
  transition: opacity .2s ease, transform .26s var(--ease);
}

.confirm-leave-active {
  transition: opacity .18s ease, transform .18s ease;
}

.confirm-enter-from,
.confirm-leave-to {
  opacity: 0;
  transform: translateY(14px) scale(.97);
}

@media (max-width: 560px) {
  .confirm-panel {
    right: 12px;
    bottom: 12px;
    left: 12px;
    width: auto;
    max-height: calc(100vh - 24px);
    max-height: calc(100dvh - 24px);
  }
}
</style>
