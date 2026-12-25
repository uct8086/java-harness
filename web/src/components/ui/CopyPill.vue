<script setup>
import { computed } from 'vue'
import { copyToClipboard } from '@/utils/display'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  value: { type: String, default: '' },
  prefix: { type: String, default: '' },
  copyTitle: { type: String, default: '复制' },
  ariaLabel: { type: String, default: '' },
  successText: { type: String, default: '已复制' }
})

const emit = defineEmits(['copied'])
const toast = useToast()

const displayValue = computed(() => props.value || '—')
const copyAria = computed(
  () => props.ariaLabel || `${props.copyTitle} ${displayValue.value}`
)

async function copy() {
  const ok = await copyToClipboard(props.value)
  if (ok) {
    toast.ok(props.successText || '已复制')
    emit('copied', props.value)
  } else {
    toast.err('复制失败，请手动选择内容')
  }
}
</script>

<template>
  <div class="copy-pill">
    <span v-if="prefix" class="copy-pill-prefix mono">{{ prefix }}</span>
    <span class="copy-pill-value mono" :title="value">{{ displayValue }}</span>
    <button
      type="button"
      class="copy-pill-btn"
      :title="copyTitle"
      :aria-label="copyAria"
      @click.stop="copy"
    >
      <svg viewBox="0 0 16 16" width="13" height="13" aria-hidden="true" focusable="false">
        <rect x="5.5" y="5.5" width="8" height="8" rx="1.6" fill="none" stroke="currentColor" stroke-width="1.3" />
        <path
          d="M3.6 10.4H3.1A1.6 1.6 0 0 1 1.5 8.8V3.1a1.6 1.6 0 0 1 1.6-1.6h5.7a1.6 1.6 0 0 1 1.6 1.6v.5"
          fill="none"
          stroke="currentColor"
          stroke-width="1.3"
          stroke-linecap="round"
        />
      </svg>
      <span class="sr-only">{{ copyTitle }}</span>
    </button>
  </div>
</template>

<style scoped>
.copy-pill {
  display: flex;
  align-items: stretch;
  min-width: 0;
  flex: 1;
  height: 25px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--panel-soft);
  overflow: hidden;
}

.copy-pill-prefix {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  padding: 0 2px 0 10px;
  font-size: 9px;
  letter-spacing: .08em;
  color: var(--text-faint);
}

.copy-pill-value {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  padding: 0 4px 0 8px;
  font-size: 10px;
  letter-spacing: .01em;
  color: var(--text-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  user-select: all;
}

.copy-pill-prefix + .copy-pill-value {
  padding-left: 5px;
}

/* Half-round copy button attached to the right end of the pill. */
.copy-pill-btn {
  flex-shrink: 0;
  width: 30px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 0;
  border-left: 1px solid var(--border);
  border-radius: 0 999px 999px 0;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
  transition: background .15s ease, color .15s ease;
}

.copy-pill-btn:hover {
  background: var(--primary-soft);
  color: var(--primary);
}

.copy-pill-btn:focus-visible {
  outline: 2px solid var(--primary);
  outline-offset: -2px;
}
</style>
