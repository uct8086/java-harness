<script setup>
import { computed } from 'vue'
import { copyToClipboard } from '@/utils/display'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  value: { type: String, default: '' },
  label: { type: String, default: '复制' },
  title: { type: String, default: '复制' },
  ariaLabel: { type: String, default: '' },
  successText: { type: String, default: '已复制' },
  iconOnly: { type: Boolean, default: false }
})

const emit = defineEmits(['copied'])
const toast = useToast()

const copyAria = computed(() => props.ariaLabel || props.title || props.label || '复制')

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
  <button
    type="button"
    class="copy-action"
    :class="{ 'is-icon': iconOnly }"
    :title="title"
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
    <span v-if="!iconOnly" class="copy-action-label">{{ label }}</span>
    <span v-else class="sr-only">{{ label }}</span>
  </button>
</template>

<style scoped>
.copy-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  height: 24px;
  padding: 0 9px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--panel-soft);
  color: var(--text-muted);
  font-size: 10.5px;
  font-family: var(--font-mono);
  letter-spacing: .02em;
  cursor: pointer;
  white-space: nowrap;
  transition: border-color .15s ease, background .15s ease, color .15s ease;
}

.copy-action.is-icon {
  width: 24px;
  padding: 0;
  flex-shrink: 0;
}

.copy-action:hover {
  border-color: var(--primary-line);
  background: var(--primary-soft);
  color: var(--primary);
}

.copy-action:focus-visible {
  outline: 2px solid var(--primary);
  outline-offset: 2px;
}

.copy-action-label {
  line-height: 1;
}
</style>
