<script setup>
import { ref } from 'vue'
import { useOverlayBehavior } from '@/composables/useOverlayBehavior'

let drawerSeq = 0

const props = defineProps({
  open: { type: Boolean, default: false },
  title: { type: String, default: '' },
  eyebrow: { type: String, default: '' },
  subtitle: { type: String, default: '' },
  size: {
    type: String,
    default: 'md',
    validator: (value) => ['md', 'wide', 'xl'].includes(value)
  },
  persistent: { type: Boolean, default: false }
})

const emit = defineEmits(['close'])

const titleId = `app-drawer-title-${++drawerSeq}`
const panelRef = ref(null)

useOverlayBehavior({
  open: () => props.open,
  panelRef,
  onClose: () => emit('close'),
  isPersistent: () => props.persistent
})

function requestClose() {
  if (props.persistent) return
  emit('close')
}
</script>

<template>
  <Teleport to="body">
    <Transition name="drawer">
      <div v-if="open" class="drawer-root">
        <div class="drawer-backdrop" aria-hidden="true" @click="requestClose"></div>
        <aside
          ref="panelRef"
          class="drawer-panel"
          :class="`drawer-${size}`"
          role="dialog"
          aria-modal="true"
          :aria-labelledby="titleId"
          tabindex="-1"
        >
          <header class="drawer-head">
            <slot name="header">
              <div class="drawer-heading">
                <p v-if="eyebrow" class="drawer-eyebrow mono">{{ eyebrow }}</p>
                <h2 :id="titleId" class="drawer-title">{{ title || '详情' }}</h2>
                <p v-if="subtitle" class="drawer-sub">{{ subtitle }}</p>
              </div>
              <button type="button" class="icon-btn drawer-close" aria-label="关闭详情" @click="requestClose">
                ×
              </button>
            </slot>
          </header>

          <div class="drawer-body">
            <slot />
          </div>

          <footer v-if="$slots.footer" class="drawer-foot">
            <slot name="footer" />
          </footer>
        </aside>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.drawer-root {
  position: fixed;
  inset: 0;
  z-index: var(--z-drawer);
  display: flex;
  justify-content: flex-end;
}

.drawer-backdrop {
  position: absolute;
  inset: 0;
  background: rgba(13, 18, 34, .48);
  backdrop-filter: blur(2px);
}

.drawer-panel {
  position: relative;
  display: flex;
  flex-direction: column;
  width: min(560px, 100vw);
  height: 100%;
  overflow: hidden;
  color: var(--text);
  background:
    radial-gradient(rgba(20, 26, 46, .065) 0.6px, transparent 0.6px) 0 0 / 16px 16px,
    var(--paper);
  border-left: 1px solid var(--border-strong);
  box-shadow: -18px 0 48px rgba(15, 20, 35, .24);
}

.drawer-panel:focus {
  outline: none;
}

.drawer-panel.drawer-wide {
  width: min(780px, 100vw);
}

.drawer-panel.drawer-xl {
  width: min(960px, 100vw);
}

.drawer-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-shrink: 0;
  padding: 22px 24px 16px;
  border-bottom: 1px solid var(--border-soft);
  background: rgba(255, 253, 248, .76);
}

.drawer-heading {
  min-width: 0;
}

.drawer-eyebrow {
  margin: 0 0 6px;
  font-size: 10px;
  letter-spacing: .16em;
  text-transform: uppercase;
  color: var(--accent);
}

.drawer-title {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 22px;
  font-weight: 600;
  line-height: 1.28;
  color: var(--text);
  overflow-wrap: anywhere;
}

.drawer-sub {
  margin: 6px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.drawer-close {
  margin-top: 2px;
}

.drawer-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 20px 24px 24px;
}

.drawer-foot {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
  flex-shrink: 0;
  padding: 14px 24px;
  border-top: 1px solid var(--border-soft);
  background: rgba(255, 253, 248, .84);
}

.drawer-enter-active,
.drawer-leave-active {
  transition: opacity .18s ease;
}

.drawer-enter-active .drawer-panel,
.drawer-leave-active .drawer-panel {
  transition: transform .26s var(--ease);
}

.drawer-enter-from,
.drawer-leave-to {
  opacity: 0;
}

.drawer-enter-from .drawer-panel,
.drawer-leave-to .drawer-panel {
  transform: translateX(36px);
}

@media (max-width: 640px) {
  .drawer-panel,
  .drawer-panel.drawer-wide,
  .drawer-panel.drawer-xl {
    width: 100vw;
  }

  .drawer-head,
  .drawer-body,
  .drawer-foot {
    padding-left: 16px;
    padding-right: 16px;
  }

  .drawer-head {
    padding-top: 18px;
  }
}
</style>
