<script setup>
import { computed, watch } from 'vue'
import AppDrawer from '@/components/ui/AppDrawer.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import { formatTime } from '@/utils/format'
import { documentStatusClass, shortId } from '@/utils/display'
import { useToast } from '@/composables/useToast'

const toast = useToast()
const props = defineProps({
  open: { type: Boolean, default: false },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  detail: { type: Object, default: null },
  busy: { type: Boolean, default: false },
  busyAction: { type: String, default: '' }
})

const emit = defineEmits(['close', 'retry', 'reindex', 'delete'])

const detailDocument = computed(() => props.detail?.document || null)
const detailChunks = computed(() => (Array.isArray(props.detail?.chunks) ? props.detail.chunks : []))
const drawerTitle = computed(() => detailDocument.value?.title || '文档详情')
const reindexing = computed(() => props.busy && props.busyAction === 'reindex')
const deleting = computed(() => props.busy && props.busyAction === 'delete')

watch(
  () => props.error,
  (message) => {
    if (message) toast.err(message, { action: { label: '重试', onClick: () => emit('retry') } })
  }
)
</script>

<template>
  <AppDrawer
    :open="open"
    :title="drawerTitle"
    eyebrow="DOCUMENT / ARCHIVE"
    size="wide"
    @close="emit('close')"
  >
    <template #default>
      <EmptyState v-if="loading" tone="loading" title="正在加载文档详情…" />

      <EmptyState
        v-else-if="error"
        tone="error"
        icon="!"
        title="加载文档详情失败"
        :description="error"
      >
        <template #action>
          <button type="button" class="btn btn-primary btn-sm" @click="emit('retry')">重试</button>
        </template>
      </EmptyState>

      <template v-else-if="detailDocument">
        <dl class="meta-grid">
          <div class="meta-cell">
            <dt>documentId</dt>
            <dd class="mono" :title="detailDocument.id">{{ detailDocument.id }}</dd>
          </div>
          <div class="meta-cell">
            <dt>status / visibility</dt>
            <dd class="cell-badges">
              <span class="badge" :class="documentStatusClass(detailDocument.status)">
                {{ detailDocument.status || '-' }}
              </span>
              <span class="badge badge-info">{{ detailDocument.visibility || '—' }}</span>
            </dd>
          </div>
          <div class="meta-cell">
            <dt>collection</dt>
            <dd>{{ detailDocument.collection || '—' }}</dd>
          </div>
          <div class="meta-cell">
            <dt>source</dt>
            <dd>
              {{ detailDocument.sourceType || '—' }}
              <template v-if="detailDocument.sourceRef"> · {{ detailDocument.sourceRef }}</template>
            </dd>
          </div>
          <div class="meta-cell">
            <dt>chunks / version</dt>
            <dd class="mono">{{ detailDocument.chunkCount ?? 0 }} chunks · v{{ detailDocument.version ?? 1 }}</dd>
          </div>
          <div class="meta-cell">
            <dt>owner</dt>
            <dd class="mono">{{ detailDocument.ownerUserId ?? 'shared / legacy (null)' }}</dd>
          </div>
          <div class="meta-cell">
            <dt>createdAt</dt>
            <dd class="mono">{{ formatTime(detailDocument.createdAt) }}</dd>
          </div>
          <div class="meta-cell">
            <dt>updatedAt</dt>
            <dd class="mono">{{ formatTime(detailDocument.updatedAt) }}</dd>
          </div>
          <div class="meta-cell span-2">
            <dt>contentHash</dt>
            <dd class="mono break">{{ detailDocument.contentHash || '—' }}</dd>
          </div>
        </dl>

        <section class="detail-section">
          <h3 class="detail-title">正文</h3>
          <pre class="code-block detail-content">{{ detailDocument.content || '（空）' }}</pre>
        </section>

        <section class="detail-section">
          <h3 class="detail-title">
            分块 <span class="count mono">{{ detailChunks.length }}</span>
          </h3>
          <p v-if="!detailChunks.length" class="muted small">暂无分块记录。</p>
          <ul v-else class="chunk-list">
            <li v-for="chunk in detailChunks" :key="chunk.id" class="chunk-item">
              <div class="chunk-head">
                <span class="badge" :class="chunk.level === 'parent' ? 'badge-info' : 'badge-success'">
                  {{ chunk.level || 'child' }}
                </span>
                <span class="chunk-index mono">#{{ chunk.chunkIndex ?? '-' }}</span>
                <span class="chunk-title" :title="chunk.title">{{ chunk.title || '—' }}</span>
              </div>
              <div class="chunk-meta mono">
                <span :title="chunk.id">id {{ shortId(chunk.id) }}</span>
                <span v-if="chunk.parentId" :title="chunk.parentId">parent {{ shortId(chunk.parentId) }}</span>
                <span v-if="chunk.sectionPath">§ {{ chunk.sectionPath }}</span>
                <span>{{ chunk.charCount ?? (chunk.content || '').length }} chars</span>
              </div>
              <pre class="code-block chunk-content">{{ chunk.content }}</pre>
            </li>
          </ul>
        </section>
      </template>

      <EmptyState v-else icon="∅" title="未找到文档。" />
    </template>

    <template #footer>
      <button type="button" class="btn" @click="emit('close')">关闭</button>
      <button
        v-if="detailDocument"
        type="button"
        class="btn"
        :disabled="busy"
        @click="emit('reindex')"
      >
        {{ reindexing ? '重建中…' : '重建索引' }}
      </button>
      <button
        v-if="detailDocument"
        type="button"
        class="btn btn-danger"
        :disabled="busy"
        @click="emit('delete')"
      >
        {{ deleting ? '删除中…' : '删除文档' }}
      </button>
    </template>
  </AppDrawer>
</template>

<style scoped>
.cell-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.detail-content {
  max-height: 280px;
}

.chunk-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.chunk-item {
  padding: 11px;
  border: 1px solid var(--border-soft);
  border-radius: 10px;
  background: rgba(255, 253, 248, .78);
}

.chunk-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.chunk-index {
  font-size: 11px;
  color: var(--accent);
}

.chunk-title {
  font-size: 12.5px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.chunk-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
  margin: 6px 0;
  font-size: 10.5px;
  color: var(--text-muted);
}

.chunk-content {
  max-height: 190px;
}
</style>
