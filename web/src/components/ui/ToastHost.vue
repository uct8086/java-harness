<script setup>
import { useToast } from '@/composables/useToast'

const { toasts, dismiss, pause, resume, triggerAction } = useToast()

const TYPE_META = {
  ok: { eyebrow: 'NOTICE / OK', icon: '✓' },
  err: { eyebrow: 'ERROR / NOTICE', icon: '!' },
  warn: { eyebrow: 'WARN / NOTICE', icon: '!' },
  info: { eyebrow: 'NOTICE / INFO', icon: 'i' }
}

function metaFor(type) {
  return TYPE_META[type] || TYPE_META.info
}

function onFocusOut(event, id) {
  if (event.currentTarget && event.currentTarget.contains(event.relatedTarget)) return
  resume(id, 'focus')
}
</script>

<template>
  <Teleport to="body">
    <div class="toast-viewport" role="region" aria-label="系统通知">
      <TransitionGroup name="toast">
        <article
          v-for="toast in toasts"
          :key="toast.id"
          class="toast-item"
          :class="[`toast-${toast.type}`, { 'is-paused': toast.paused }]"
          :role="toast.type === 'err' ? 'alert' : 'status'"
          :aria-live="toast.type === 'err' ? 'assertive' : 'polite'"
          :aria-atomic="true"
          @mouseenter="pause(toast.id, 'hover')"
          @mouseleave="resume(toast.id, 'hover')"
          @focusin="pause(toast.id, 'focus')"
          @focusout="onFocusOut($event, toast.id)"
        >
          <span class="toast-stamp serif" aria-hidden="true">{{ metaFor(toast.type).icon }}</span>

          <div class="toast-main">
            <p class="toast-eyebrow mono">{{ metaFor(toast.type).eyebrow }}</p>
            <p class="toast-text">{{ toast.text }}</p>
            <div v-if="toast.action" class="toast-actions">
              <button type="button" class="btn btn-sm toast-action" @click="triggerAction(toast.id)">
                {{ toast.action.label }}
              </button>
            </div>
          </div>

          <button type="button" class="toast-close" aria-label="关闭提示" @click="dismiss(toast.id)">
            ×
          </button>

          <span
            v-if="toast.duration > 0"
            class="toast-progress"
            :style="{ animationDuration: `${toast.duration}ms` }"
            aria-hidden="true"
          ></span>
        </article>
      </TransitionGroup>
    </div>
  </Teleport>
</template>

<style scoped>
.toast-viewport {
  position: fixed;
  top: 18px;
  right: 18px;
  z-index: var(--z-toast);
  width: min(380px, calc(100vw - 24px));
  display: flex;
  flex-direction: column;
  gap: 10px;
  pointer-events: none;
}

.toast-item {
  --toast-accent: var(--info);
  --toast-soft: var(--info-soft);
  --toast-line: var(--info-line);
  position: relative;
  pointer-events: auto;
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 11px 12px 13px 13px;
  overflow: hidden;
  color: var(--text);
  background:
    radial-gradient(rgba(20, 26, 46, .05) 0.6px, transparent 0.6px) 0 0 / 16px 16px,
    var(--panel);
  border: 1px solid var(--border);
  border-left: 4px solid var(--toast-accent);
  border-radius: var(--radius);
  box-shadow: var(--shadow-lg);
}

.toast-ok {
  --toast-accent: var(--success);
  --toast-soft: var(--success-soft);
  --toast-line: var(--success-line);
}

.toast-err {
  --toast-accent: var(--danger);
  --toast-soft: var(--danger-soft);
  --toast-line: var(--danger-line);
}

.toast-warn {
  --toast-accent: var(--warning);
  --toast-soft: var(--warning-soft);
  --toast-line: var(--warning-line);
}

.toast-info {
  --toast-accent: var(--primary);
  --toast-soft: var(--primary-soft);
  --toast-line: var(--primary-line);
}

.toast-stamp {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  border: 1px solid var(--toast-accent);
  border-radius: 6px;
  background: var(--toast-soft);
  color: var(--toast-accent);
  font-size: 15px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 0 0 2px rgba(255, 253, 248, .68);
}

.toast-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.toast-eyebrow {
  margin: 0;
  font-size: 8.5px;
  font-weight: 600;
  letter-spacing: .16em;
  color: var(--toast-accent);
}

.toast-text {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--text);
  white-space: pre-line;
  overflow-wrap: anywhere;
}

.toast-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 5px;
}

.toast-action {
  border-color: var(--toast-line);
  background: var(--toast-soft);
  color: var(--toast-accent);
}

.toast-action:hover:not(:disabled) {
  border-color: var(--toast-accent);
  background: var(--toast-soft);
  color: var(--toast-accent);
}

.toast-close {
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

.toast-close:hover {
  background: rgba(20, 26, 46, .07);
  color: var(--text);
}

.toast-progress {
  position: absolute;
  left: 0;
  bottom: 0;
  width: 100%;
  height: 2px;
  background: var(--toast-accent);
  opacity: .55;
  transform-origin: left center;
  animation: toast-progress linear forwards;
}

.toast-item.is-paused .toast-progress {
  animation-play-state: paused;
}

@keyframes toast-progress {
  from {
    transform: scaleX(1);
  }
  to {
    transform: scaleX(0);
  }
}

.toast-enter-active {
  transition: opacity .22s ease, transform .28s var(--ease);
}

.toast-leave-active {
  transition: opacity .2s ease, transform .2s ease;
}

.toast-move {
  transition: transform .24s var(--ease);
}

.toast-enter-from {
  opacity: 0;
  transform: translateX(22px) scale(.98);
}

.toast-leave-to {
  opacity: 0;
  transform: translateX(18px) scale(.97);
}

@media (max-width: 560px) {
  .toast-viewport {
    top: 10px;
    right: 10px;
    left: 10px;
    width: auto;
  }
}
</style>
