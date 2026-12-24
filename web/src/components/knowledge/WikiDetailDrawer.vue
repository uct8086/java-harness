<script setup>
import { computed, watch } from 'vue'
import AppDrawer from '@/components/ui/AppDrawer.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import Markdown from '@/components/Markdown.vue'
import { formatTime } from '@/utils/format'
import { shortId, wikiStatusClass, wikiStatusNote } from '@/utils/display'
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

const emit = defineEmits(['close', 'retry', 'rebuild', 'archive'])

const detailSourceRefs = computed(() =>
  Array.isArray(props.detail?.sourceRefs) ? props.detail.sourceRefs : []
)
const drawerTitle = computed(() => props.detail?.title || 'Wiki 详情')
const detailStatusClass = computed(() => wikiStatusClass(props.detail?.status))
const detailStatusNote = computed(() => wikiStatusNote(props.detail?.status))
const rebuilding = computed(() => props.busy && props.busyAction === 'rebuild')
const archiving = computed(() => props.busy && props.busyAction === 'archive')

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
    :eyebrow="`WIKI / ${detail?.status || 'PAGE'}`"
    size="wide"
    @close="emit('close')"
  >
    <template #default>
      <EmptyState v-if="loading" tone="loading" title="正在加载 Wiki 页面…" />

      <EmptyState
        v-else-if="error"
        tone="error"
        icon="!"
        title="加载 Wiki 详情失败"
        :description="error"
      >
        <template #action>
          <button type="button" class="btn btn-primary btn-sm" @click="emit('retry')">重试</button>
        </template>
      </EmptyState>

      <template v-else-if="detail">
        <dl class="meta-grid">
          <div class="meta-cell span-2">
            <dt>wikiId</dt>
            <dd class="mono break">{{ detail.wikiId || detail.id || '—' }}</dd>
          </div>
          <div class="meta-cell">
            <dt>status / version</dt>
            <dd class="cell-badges">
              <span class="badge" :class="detailStatusClass">{{ detail.status || '-' }}</span>
              <span class="badge">v{{ detail.version ?? 1 }}</span>
            </dd>
          </div>
          <div class="meta-cell">
            <dt>collection / visibility</dt>
            <dd>{{ detail.collection || '—' }} · {{ detail.visibility || 'shared' }}</dd>
          </div>
          <div class="meta-cell">
            <dt>topic</dt>
            <dd>{{ detail.topic || '—' }}</dd>
          </div>
          <div class="meta-cell">
            <dt>owner</dt>
            <dd class="mono">{{ detail.ownerUserId ?? 'shared / legacy (null)' }}</dd>
          </div>
          <div class="meta-cell">
            <dt>lastBuiltAt</dt>
            <dd class="mono">{{ formatTime(detail.lastBuiltAt) }}</dd>
          </div>
          <div class="meta-cell">
            <dt>updatedAt</dt>
            <dd class="mono">{{ formatTime(detail.updatedAt) }}</dd>
          </div>
          <div class="meta-cell span-2">
            <dt>status note</dt>
            <dd>{{ detailStatusNote || '—' }}</dd>
          </div>
        </dl>

        <section v-if="detail.summary" class="detail-section">
          <h3 class="detail-title">摘要</h3>
          <p class="wiki-summary">{{ detail.summary }}</p>
        </section>

        <section class="detail-section">
          <h3 class="detail-title">主题页正文</h3>
          <div class="wiki-content">
            <Markdown :content="detail.content || '（空）'" />
          </div>
        </section>

        <section class="detail-section">
          <h3 class="detail-title">
            来源引用 <span class="count mono">{{ detailSourceRefs.length }}</span>
          </h3>
          <p v-if="!detailSourceRefs.length" class="muted small">该 Wiki 页没有 sourceRefs。</p>
          <ol v-else class="source-list">
            <li
              v-for="(ref, i) in detailSourceRefs"
              :key="(ref.chunkId || ref.documentId || 'ref') + '-' + i"
              class="source-item"
            >
              <span class="source-number mono">[{{ ref.citationIndex ?? i + 1 }}]</span>
              <div class="source-body">
                <div class="source-title" :title="ref.title">{{ ref.title || '未命名来源' }}</div>
                <div class="source-tags">
                  <span v-if="ref.sectionPath" class="meta-tag">§ {{ ref.sectionPath }}</span>
                  <span v-if="ref.collection" class="meta-tag">collection · {{ ref.collection }}</span>
                  <span v-if="ref.documentId" class="meta-tag" :title="ref.documentId">
                    doc · {{ shortId(ref.documentId) }}
                  </span>
                  <span v-if="ref.chunkId" class="meta-tag" :title="ref.chunkId">
                    chunk · {{ shortId(ref.chunkId) }}
                  </span>
                  <span v-if="ref.contentHash" class="meta-tag" :title="ref.contentHash">
                    hash · {{ shortId(ref.contentHash, 10) }}
                  </span>
                </div>
              </div>
            </li>
          </ol>
        </section>
      </template>

      <EmptyState v-else icon="∅" title="未找到 Wiki 页。" />
    </template>

    <template #footer>
      <button type="button" class="btn" @click="emit('close')">关闭</button>
      <button
        v-if="detail"
        type="button"
        class="btn"
        :disabled="busy"
        @click="emit('rebuild')"
      >
        {{ rebuilding ? '重建中…' : '重建页' }}
      </button>
      <button
        v-if="detail"
        type="button"
        class="btn btn-danger"
        :disabled="busy"
        @click="emit('archive')"
      >
        {{ archiving ? '归档中…' : '归档页面' }}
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

.wiki-summary {
  margin: 0;
  padding: 11px 13px;
  border-left: 3px solid var(--accent);
  border-radius: 0 8px 8px 0;
  background: rgba(251, 239, 217, .7);
  font-size: 13px;
  line-height: 1.65;
  color: var(--text-muted);
}

.wiki-content {
  padding: 14px 16px;
  border: 1px solid var(--border-soft);
  border-radius: 10px;
  background: var(--panel);
}

.source-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.source-item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 11px;
  border: 1px solid var(--border-soft);
  border-radius: 9px;
  background: rgba(255, 253, 248, .78);
}

.source-number {
  flex-shrink: 0;
  color: var(--accent);
  font-size: 12px;
  font-weight: 700;
  padding-top: 1px;
}

.source-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.source-title {
  font-size: 13px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.source-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
</style>
