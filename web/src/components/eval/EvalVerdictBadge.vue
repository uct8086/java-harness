<script setup>
import { computed } from 'vue'
import { gateMeta, graderVerdictMeta, runStatusMeta, verdictMeta } from '@/utils/evalFormat'
import AppTooltip from '@/components/ui/AppTooltip.vue'

const props = defineProps({
  kind: {
    type: String,
    default: 'verdict',
    validator: (value) => ['verdict', 'grader', 'status', 'gate'].includes(value)
  },
  value: { type: [String, Boolean], default: '' }
})

const meta = computed(() => {
  if (props.kind === 'status') return runStatusMeta(props.value)
  if (props.kind === 'gate') return gateMeta(props.value === true ? true : props.value === false ? false : null)
  if (props.kind === 'grader') return graderVerdictMeta(props.value)
  return verdictMeta(props.value)
})
</script>

<template>
  <AppTooltip :text="meta.note" :underline="false">
    <span class="badge eval-verdict-badge" :class="[meta.cls, { 'is-live': kind === 'status' && meta.tone === 'info' }]">
      <span v-if="kind === 'status' && meta.tone === 'info'" class="live-dot" aria-hidden="true"></span>
      {{ meta.label }}
    </span>
  </AppTooltip>
</template>

<style scoped>
.eval-verdict-badge {
  white-space: nowrap;
}

.live-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
  animation: pulse-soft 1.4s ease-in-out infinite;
}
</style>
