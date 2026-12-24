<script setup>
import { ref } from 'vue'
import { useOverlayBehavior } from '@/composables/useOverlayBehavior'

let modalSeq = 0

const props = defineProps({
  open: { type: Boolean, default: false },
  title: { type: String, default: '' },
  eyebrow: { type: String, default: '' },
  subtitle: { type: String, default: '' },
  size: {
    type: String,
    default: 'md',
    validator: (value) => ['sm', 'md', 'lg', 'xl'].includes(value)
  },
  persistent: { type: Boolean, default: false },
  initialFocus: { type: String, default: '' }
})

const emit = defineEmits(['close'])

const titleId = `app-modal-title-${++modalSeq}`
const panelRef = ref(null)

function resolveInitialFocus() {
  const panel = panelRef.value
  if (!panel) return null
  if (props.initialFocus) {
    const explicit = panel.querySelector(props.initialFocus)
    if (explicit) return explicit
  }
  // Prefer the first focusable control inside the modal body (forms), so the
  // header close button does not steal focus from the first input.
  const body = panel.querySelector('.modal-body')
  if (body) {
    const candidates = body.querySelectorAll(
      'input:not([disabled]):not([type="hidden"]), textarea:not([disabled]), select:not([disabled]), button:not([disabled]), a[href], [tabindex]:not([tabindex="-1"])'
    )
    const firstVisible = Array.from(candidates).find((el) => el.getClientRects().length > 0)
    if (firstVisible) return firstVisible
  }
  return null
}

useOverlayBehavior({
  open: () => props.open,
  panelRef,
  onClose: () => emit('close'),
  isPersistent: () => props.persistent,
  initialFocus: resolveInitialFocus
})

function requestClose() {
  if (props.persistent) return
  emit('close')
}
</script>

<template>
  <Teleport to="body">
    <Transition name="modal">
      <div v-if="open" class="modal-root">
        <div class="modal-backdrop" aria-hidden="true" @click="requestClose"></div>
        <div
          ref="panelRef"
          class="modal-panel"
          :class="`modal-${size}`"
          role="dialog"
          aria-modal="true"
          :aria-labelledby="titleId"
          tabindex="-1"
        >
          <header class="modal-head">
            <slot name="header">
              <div class="modal-heading">
                <p v-if="eyebrow" class="modal-eyebrow mono">{{ eyebrow }}</p>
                <h2 :id="titleId" class="modal-title">{{ title || '对话框' }}</h2>
                <p v-if="subtitle" class="modal-sub">{{ subtitle }}</p>
              </div>
              <button type="button" class="icon-btn modal-close" aria-label="关闭对话框" @click="requestClose">
                ×
              </button>
            </slot>
          </header>

          <div class="modal-body">
            <slot />
          </div>

          <footer v-if="$slots.footer" class="modal-foot">
            <slot name="footer" />
          </footer>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.modal-root {
  position: fixed;
  inset: 0;
  z-index: var(--z-modal);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 20px;
}

.modal-backdrop {
  position: absolute;
  inset: 0;
  background: rgba(13, 18, 34, .52);
  backdrop-filter: blur(3px);
}

.modal-panel {
  position: relative;
  display: flex;
  flex-direction: column;
  width: 100%;
  max-height: calc(100vh - 40px);
  max-height: calc(100dvh - 40px);
  overflow: hidden;
  color: var(--text);
  background:
    radial-gradient(rgba(20, 26, 46, .055) 0.6px, transparent 0.6px) 0 0 / 16px 16px,
    var(--panel);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-modal);
}

.modal-panel:focus {
  outline: none;
}

.modal-sm {
  width: min(440px, 100%);
}

.modal-md {
  width: min(580px, 100%);
}

.modal-lg {
  width: min(740px, 100%);
}

.modal-xl {
  width: min(960px, 100%);
}

.modal-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
  flex-shrink: 0;
  padding: 18px 22px 14px;
  border-bottom: 1px solid var(--border-soft);
  background: rgba(255, 253, 248, .8);
}

.modal-heading {
  min-width: 0;
}

.modal-eyebrow {
  margin: 0 0 5px;
  font-size: 9.5px;
  letter-spacing: .17em;
  text-transform: uppercase;
  color: var(--accent);
}

.modal-title {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 21px;
  font-weight: 600;
  line-height: 1.25;
  color: var(--text);
  overflow-wrap: anywhere;
}

.modal-sub {
  margin: 5px 0 0;
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-muted);
}

.modal-close {
  margin-top: 2px;
}

.modal-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 18px 22px 20px;
}

.modal-foot {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
  flex-shrink: 0;
  padding: 12px 22px;
  border-top: 1px solid var(--border-soft);
  background: rgba(248, 243, 232, .78);
}

.modal-enter-active,
.modal-leave-active {
  transition: opacity .18s ease;
}

.modal-enter-active .modal-panel,
.modal-leave-active .modal-panel {
  transition: transform .24s var(--ease), opacity .2s ease;
}

.modal-enter-from,
.modal-leave-to {
  opacity: 0;
}

.modal-enter-from .modal-panel,
.modal-leave-to .modal-panel {
  opacity: 0;
  transform: translateY(10px) scale(.985);
}

@media (max-width: 560px) {
  .modal-root {
    padding: 12px;
  }

  .modal-panel {
    max-height: calc(100vh - 24px);
    max-height: calc(100dvh - 24px);
  }

  .modal-head,
  .modal-body,
  .modal-foot {
    padding-left: 16px;
    padding-right: 16px;
  }
}
</style>
