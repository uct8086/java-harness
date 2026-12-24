<script setup>
import { nextTick } from 'vue'

const props = defineProps({
  items: { type: Array, required: true },
  ariaLabel: { type: String, default: '选项卡' },
  idPrefix: { type: String, default: 'tab' }
})

const model = defineModel({ type: String, required: true })

const tabRefs = new Map()

function setTabRef(id, el) {
  if (el) tabRefs.set(id, el)
  else tabRefs.delete(id)
}

function selectTab(id) {
  model.value = id
}

function onKeydown(event, index) {
  const keys = ['ArrowRight', 'ArrowLeft', 'Home', 'End']
  if (!keys.includes(event.key)) return
  event.preventDefault()
  let next = index
  if (event.key === 'ArrowRight') next = (index + 1) % props.items.length
  else if (event.key === 'ArrowLeft') next = (index - 1 + props.items.length) % props.items.length
  else if (event.key === 'Home') next = 0
  else if (event.key === 'End') next = props.items.length - 1
  const target = props.items[next]
  if (!target) return
  model.value = target.id
  nextTick(() => tabRefs.get(target.id)?.focus())
}
</script>

<template>
  <div class="tabs" role="tablist" :aria-label="ariaLabel">
    <button
      v-for="(tab, index) in items"
      :id="`${idPrefix}-${tab.id}`"
      :key="tab.id"
      :ref="(el) => setTabRef(tab.id, el)"
      type="button"
      role="tab"
      class="tab"
      :class="{ active: model === tab.id }"
      :aria-selected="model === tab.id"
      :aria-controls="`panel-${tab.id}`"
      :tabindex="model === tab.id ? 0 : -1"
      @click="selectTab(tab.id)"
      @keydown="onKeydown($event, index)"
    >
      <span v-if="tab.index" class="tab-index mono">{{ tab.index }}</span>
      <span v-if="tab.hint" class="tab-text">
        <span class="tab-label">{{ tab.label }}</span>
        <span class="tab-hint mono">{{ tab.hint }}</span>
      </span>
      <span v-else class="tab-label">{{ tab.label }}</span>
    </button>
  </div>
</template>
