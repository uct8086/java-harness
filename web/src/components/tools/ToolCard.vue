<script setup>
import { copyToClipboard } from '@/utils/display'
import { useToast } from '@/composables/useToast'
import ClipText from '@/components/ui/ClipText.vue'

const props = defineProps({
  tool: { type: Object, required: true },
  index: { type: Number, default: 0 }
})

const emit = defineEmits(['view', 'show-all'])
const toast = useToast()

async function copyName() {
  const ok = await copyToClipboard(props.tool?.name)
  if (ok) toast.ok('已复制工具名称')
  else toast.err('复制失败，请在详情中手动选择')
}
</script>

<template>
  <article class="tool-card card stagger-item" :style="{ '--i': index }">
    <header class="tool-top">
      <h2 class="tool-name mono" :title="tool.name">{{ tool.name }}</h2>
      <span class="tool-index mono">{{ tool.indexLabel }}</span>
    </header>

    <div class="tool-badges">
      <span v-if="tool.category" class="badge badge-info">{{ tool.category }}</span>
      <span class="badge" :class="tool.isReadOnly ? 'badge-success' : 'badge-warning'">
        {{ tool.isReadOnly ? '只读' : '可写' }}
      </span>
      <span v-for="p in tool.paramLabels" :key="p" class="meta-tag">param · {{ p }}</span>
    </div>

    <ClipText
      :text="tool.description || '（无描述）'"
      tone="muted"
      @show-all="emit('show-all', tool)"
    />

    <footer class="tool-actions">
      <button type="button" class="btn btn-sm tool-action-btn" @click="emit('view', tool)">
        查看详情
      </button>
      <button type="button" class="btn btn-sm tool-action-btn" @click="copyName">
        复制名称
      </button>
    </footer>
  </article>
</template>

<style scoped>
.tool-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  height: 242px;
  padding: 12px 14px;
  overflow: hidden;
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.tool-card:hover {
  border-color: var(--accent-line);
  box-shadow: 0 8px 20px rgba(20, 26, 46, .08);
  transform: translateY(-1px);
}

.tool-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-shrink: 0;
  min-width: 0;
}

.tool-name {
  margin: 0;
  min-width: 0;
  flex: 1;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text);
  letter-spacing: .01em;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.tool-index {
  flex-shrink: 0;
  color: var(--accent);
  font-size: 10px;
}

.tool-badges {
  display: flex;
  flex-wrap: nowrap;
  gap: 5px;
  min-width: 0;
  overflow: hidden;
  flex-shrink: 0;
}

.tool-badges .badge,
.tool-badges .meta-tag {
  flex-shrink: 0;
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tool-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: auto;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
  flex-shrink: 0;
}

.tool-action-btn {
  flex: 1;
  justify-content: center;
}
</style>
