<script setup>
import { computed } from 'vue'

const props = defineProps({
  icon: { type: String, default: '∅' },
  eyebrow: { type: String, default: '' },
  title: { type: String, default: '' },
  description: { type: String, default: '' },
  tone: {
    type: String,
    default: 'neutral',
    validator: (value) => ['neutral', 'loading', 'error', 'info'].includes(value)
  }
})

const role = computed(() => (props.tone === 'error' ? 'alert' : 'status'))
const blockClass = computed(() => [
  'state-block',
  props.tone === 'loading' ? 'state-block-loading' : '',
  props.tone === 'error' ? 'state-block-err' : ''
])
</script>

<template>
  <div :class="blockClass" :role="role">
    <span v-if="tone === 'loading'" class="state-spinner" aria-hidden="true"></span>
    <span v-else-if="icon" class="state-icon" aria-hidden="true">{{ icon }}</span>
    <p v-if="eyebrow" class="state-eyebrow mono">{{ eyebrow }}</p>
    <p v-if="title" class="state-title">{{ title }}</p>
    <p v-if="description" class="state-desc">{{ description }}</p>
    <div v-if="$slots.default" class="state-extra">
      <slot />
    </div>
    <div v-if="$slots.action" class="state-action">
      <slot name="action" />
    </div>
  </div>
</template>
