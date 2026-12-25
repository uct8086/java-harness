<script setup>
import { formatTime } from '@/utils/format'
import ClipText from '@/components/ui/ClipText.vue'
import CopyButton from '@/components/ui/CopyButton.vue'

defineProps({
  entry: { type: Object, required: true },
  index: { type: Number, default: 0 }
})

const emit = defineEmits(['edit', 'delete', 'show-all'])
</script>

<template>
  <article class="memory-card card stagger-item" :style="{ '--i': index }">
    <header class="memory-top">
      <div class="memory-tags">
        <span class="badge badge-info">{{ entry.category || 'general' }}</span>
        <span v-if="entry.kind && entry.kind !== 'fact'" class="meta-tag mono">{{ entry.kind }}</span>
        <span v-if="entry.verified" class="badge badge-success">已验证</span>
      </div>
      <div class="memory-top-right">
        <span class="memory-time mono">{{ formatTime(entry.createdAt) }}</span>
        <CopyButton
          :value="entry.id"
          label="复制ID"
          title="复制记忆 ID"
          :aria-label="`复制记忆 ID ${entry.id}`"
          success-text="已复制记忆 ID"
        />
      </div>
    </header>

    <ClipText :text="entry.content" @show-all="emit('show-all', entry)" />

    <footer class="memory-actions">
      <button type="button" class="btn btn-sm memory-action-btn" @click="emit('edit', entry)">编辑</button>
      <button type="button" class="btn btn-sm btn-danger memory-action-btn" @click="emit('delete', entry)">删除</button>
    </footer>
  </article>
</template>

<style scoped>
.memory-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  height: 242px;
  padding: 12px 14px;
  overflow: hidden;
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.memory-card:hover {
  border-color: var(--primary-line);
  box-shadow: var(--shadow);
  transform: translateY(-1px);
}

.memory-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-shrink: 0;
}

.memory-tags {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  overflow: hidden;
}

.memory-top-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.memory-time {
  flex-shrink: 0;
  font-size: 10px;
  color: var(--text-muted);
}

.memory-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: auto;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
  flex-shrink: 0;
}

.memory-action-btn {
  flex: 1;
  justify-content: center;
}
</style>
