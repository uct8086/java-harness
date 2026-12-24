<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import { nextTooltipAnchorId, useTooltip } from '@/composables/useTooltip'

const props = defineProps({
  text: { type: String, default: '' },
  title: { type: String, default: '' },
  placement: {
    type: String,
    default: 'top',
    validator: (value) => ['top', 'bottom', 'left', 'right'].includes(value)
  },
  focusable: { type: Boolean, default: true },
  underline: { type: Boolean, default: true },
  disabled: { type: Boolean, default: false }
})

const { state, showTooltip, hideTooltip } = useTooltip()
const anchorId = nextTooltipAnchorId()
const triggerRef = ref(null)

const hasTip = computed(() => !props.disabled && !!(props.text || props.title))
const isOpen = computed(() => state.open && state.anchorId === anchorId)

function show() {
  if (!hasTip.value || !triggerRef.value) return
  showTooltip({
    anchorEl: triggerRef.value,
    anchorId,
    title: props.title,
    text: props.text,
    placement: props.placement
  })
}

function hide() {
  if (isOpen.value) hideTooltip(anchorId)
}

function onClick() {
  // Touch devices focus/click the wrapper instead of hovering.
  if (hasTip.value) show()
}

onBeforeUnmount(() => {
  if (isOpen.value) hideTooltip(anchorId)
})
</script>

<template>
  <span
    ref="triggerRef"
    class="app-tooltip-trigger"
    :class="{ 'is-open': isOpen, 'is-plain': !underline }"
    :tabindex="hasTip && focusable ? 0 : undefined"
    :aria-describedby="isOpen ? 'app-tooltip-panel' : undefined"
    @mouseenter="show"
    @mouseleave="hide"
    @focusin="show"
    @focusout="hide"
    @click="onClick"
  >
    <slot />
  </span>
</template>

<style scoped>
.app-tooltip-trigger {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  max-width: 100%;
  border-radius: 2px;
  cursor: help;
  text-decoration: underline dotted rgba(20, 26, 46, .32);
  text-underline-offset: 2px;
  text-decoration-thickness: 1px;
}

.app-tooltip-trigger.is-plain {
  text-decoration: none;
}

.app-tooltip-trigger.is-open {
  text-decoration-color: var(--accent);
}

.app-tooltip-trigger:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}
</style>
