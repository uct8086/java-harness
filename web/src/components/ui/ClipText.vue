<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'

const props = defineProps({
  text: { type: String, default: '' },
  tone: { type: String, default: 'default' },
  showAllText: { type: String, default: '显示全部' }
})

const emit = defineEmits(['show-all'])

const viewport = ref(null)
const inner = ref(null)
const overflowing = shallowRef(false)
let resizeObserver = null

function measure() {
  const box = viewport.value
  const content = inner.value
  if (!box || !content) {
    overflowing.value = false
    return
  }
  overflowing.value = content.scrollHeight > box.clientHeight + 1
}

function observe() {
  if (resizeObserver) {
    resizeObserver.disconnect()
    resizeObserver = null
  }
  if (typeof ResizeObserver === 'undefined') return
  resizeObserver = new ResizeObserver(measure)
  if (viewport.value) resizeObserver.observe(viewport.value)
  if (inner.value) resizeObserver.observe(inner.value)
}

async function refresh() {
  await nextTick()
  measure()
}

onMounted(async () => {
  await refresh()
  observe()
})

watch(
  () => props.text,
  () => {
    refresh()
  }
)

onBeforeUnmount(() => {
  if (resizeObserver) {
    resizeObserver.disconnect()
    resizeObserver = null
  }
})
</script>

<template>
  <div class="clip-text" :class="`tone-${tone}`">
    <div ref="viewport" class="clip-text-viewport">
      <p ref="inner" class="clip-text-inner">{{ text || '（无内容）' }}</p>
      <div v-if="overflowing" class="clip-text-fade" aria-hidden="true"></div>
    </div>
    <button
      v-if="overflowing"
      type="button"
      class="clip-text-more"
      @click="emit('show-all')"
    >
      {{ showAllText }}
      <span class="mono" aria-hidden="true">↗</span>
    </button>
  </div>
</template>

<style scoped>
.clip-text {
  display: flex;
  flex-direction: column;
  flex: 1 1 auto;
  min-height: 0;
}

.clip-text-viewport {
  position: relative;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.clip-text-inner {
  margin: 0;
  font-size: 13px;
  line-height: 1.62;
  color: var(--text);
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
}

.tone-muted .clip-text-inner {
  font-size: 12.5px;
  line-height: 1.58;
  color: var(--text-muted);
}

.clip-text-fade {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  height: 28px;
  pointer-events: none;
  background: linear-gradient(180deg, transparent, var(--panel) 88%);
}

.clip-text-more {
  align-self: flex-start;
  flex-shrink: 0;
  margin-top: 2px;
  padding: 1px 0;
  border: 0;
  background: none;
  color: var(--primary);
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: .02em;
  cursor: pointer;
}

.clip-text-more:hover {
  text-decoration: underline;
}

.clip-text-more:focus-visible {
  outline: 2px solid var(--primary);
  outline-offset: 2px;
  border-radius: 3px;
}
</style>
