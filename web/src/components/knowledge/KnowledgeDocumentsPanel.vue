<script setup>
import { computed, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import {
  listKnowledgeDocuments,
  getKnowledgeDocument,
  deleteKnowledgeDocument,
  reindexKnowledgeDocument
} from '@/api/client'
import { formatTime } from '@/utils/format'
import { apiErrorMessage, documentStatusClass, shortId } from '@/utils/display'
import AppModal from '@/components/ui/AppModal.vue'
import ConfirmDialog from '@/components/ui/ConfirmDialog.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import DocumentIngestForm from './DocumentIngestForm.vue'
import DocumentDetailDrawer from './DocumentDetailDrawer.vue'

const props = defineProps({
  refreshToken: { type: Number, default: 0 }
})
const emit = defineEmits(['loaded', 'mutated'])

const PAGE_SIZES = [10, 20, 50]

const collectionFilter = shallowRef('')
const pageSize = shallowRef(20)
const offset = shallowRef(0)
const documents = ref([])
const hasMore = shallowRef(false)
const loading = shallowRef(false)
const listError = shallowRef('')
const feedback = shallowRef(null)
const busyId = shallowRef('')
const busyAction = shallowRef('')

const ingestOpen = shallowRef(false)

const detailOpen = shallowRef(false)
const detailLoading = shallowRef(false)
const detailError = shallowRef('')
const detail = ref(null)
const detailId = shallowRef('')

const actionConfirm = reactive({ open: false, action: '', doc: null })

let listSeq = 0
let detailSeq = 0

const pageNumber = computed(() => Math.floor(offset.value / pageSize.value) + 1)
const hasPrev = computed(() => offset.value > 0)
const detailDocument = computed(() => detail.value?.document || null)
const detailBusy = computed(() => !!detailDocument.value && busyId.value === detailDocument.value.id)

const confirmConfig = computed(() => {
  const doc = actionConfirm.doc
  const id = typeof doc === 'string' ? doc : doc?.id
  const title = (typeof doc === 'object' && doc?.title) || shortId(id)
  if (actionConfirm.action === 'delete') {
    return {
      title: '删除文档',
      message: `确认删除文档「${title}」？将软删除文档并清除分块与向量。`,
      confirmText: '删除',
      danger: true
    }
  }
  return {
    title: '重建索引',
    message: `确认重建文档「${title}」的索引？将重新分块并调用 Ollama embedding。`,
    confirmText: '重建',
    danger: false
  }
})

const confirmLoading = computed(() => {
  const doc = actionConfirm.doc
  const id = typeof doc === 'string' ? doc : doc?.id
  return !!id && busyId.value === id && busyAction.value === actionConfirm.action
})

function docIdOf(doc) {
  return typeof doc === 'string' ? doc : doc?.id
}

async function loadDocuments() {
  const seq = ++listSeq
  loading.value = true
  listError.value = ''
  try {
    const collection = collectionFilter.value.trim()
    const params = { offset: offset.value, limit: pageSize.value + 1 }
    if (collection) params.collection = collection
    const rows = await listKnowledgeDocuments(params)
    if (seq !== listSeq) return
    const list = Array.isArray(rows) ? rows : []
    hasMore.value = list.length > pageSize.value
    documents.value = list.slice(0, pageSize.value)
    emit('loaded', { count: documents.value.length, collection })
  } catch (error) {
    if (seq !== listSeq) return
    listError.value = apiErrorMessage(error, '加载文档失败')
  } finally {
    if (seq === listSeq) loading.value = false
  }
}

function applyFilter() {
  offset.value = 0
  loadDocuments()
}

function clearFilter() {
  collectionFilter.value = ''
  offset.value = 0
  loadDocuments()
}

function changePage(delta) {
  const next = offset.value + delta * pageSize.value
  if (next < 0) return
  offset.value = next
  loadDocuments()
}

function changePageSize() {
  offset.value = 0
  loadDocuments()
}

function refresh() {
  loadDocuments()
}

function openIngest() {
  ingestOpen.value = true
}

function onIngested(res) {
  ingestOpen.value = false
  feedback.value = {
    type: 'ok',
    text: `已写入「${res?.title || shortId(res?.documentId)}」，文档列表已刷新`
  }
  offset.value = 0
  loadDocuments()
  emit('mutated', { action: 'ingest', documentId: res?.documentId })
}

async function openDetail(id) {
  detailId.value = id
  detailOpen.value = true
  await loadDetail(id)
}

async function loadDetail(id) {
  const seq = ++detailSeq
  detailLoading.value = true
  detailError.value = ''
  try {
    const result = await getKnowledgeDocument(id)
    if (seq !== detailSeq) return
    detail.value = result
  } catch (error) {
    if (seq !== detailSeq) return
    detail.value = null
    detailError.value = apiErrorMessage(error, '加载文档详情失败')
  } finally {
    if (seq === detailSeq) detailLoading.value = false
  }
}

function closeDetail() {
  detailSeq++
  detailOpen.value = false
  detailError.value = ''
  detailLoading.value = false
}

function askReindex(doc) {
  if (!doc || busyId.value) return
  actionConfirm.action = 'reindex'
  actionConfirm.doc = doc
  actionConfirm.open = true
}

function askRemove(doc) {
  if (!doc || busyId.value) return
  actionConfirm.action = 'delete'
  actionConfirm.doc = doc
  actionConfirm.open = true
}

function cancelConfirm() {
  if (confirmLoading.value) return
  actionConfirm.open = false
  actionConfirm.doc = null
  actionConfirm.action = ''
}

async function confirmAction() {
  if (!actionConfirm.doc || busyId.value) return
  const { action, doc } = actionConfirm
  if (action === 'delete') await removeDocument(doc)
  else if (action === 'reindex') await reindexDocument(doc)
  actionConfirm.open = false
  actionConfirm.doc = null
  actionConfirm.action = ''
}

async function reindexDocument(doc) {
  const id = docIdOf(doc)
  if (!id || busyId.value) return
  busyId.value = id
  busyAction.value = 'reindex'
  feedback.value = null
  try {
    const res = await reindexKnowledgeDocument(id)
    if (res?.success) {
      feedback.value = {
        type: 'ok',
        text: `重建完成：${res.chunks ?? 0} 个分块 · 状态 ${res.status || 'active'}`
      }
    } else {
      feedback.value = { type: 'err', text: `重建失败：${res?.error || '未知错误'}` }
    }
    await loadDocuments()
    emit('mutated', { action: 'reindex', documentId: id })
    if (detailOpen.value && detailId.value === id) await loadDetail(id)
  } catch (error) {
    feedback.value = { type: 'err', text: `重建失败：${apiErrorMessage(error, '请求失败')}` }
  } finally {
    busyId.value = ''
    busyAction.value = ''
  }
}

async function removeDocument(doc) {
  const id = docIdOf(doc)
  if (!id || busyId.value) return
  busyId.value = id
  busyAction.value = 'delete'
  feedback.value = null
  try {
    await deleteKnowledgeDocument(id)
    feedback.value = { type: 'ok', text: `已删除文档 ${shortId(id)}` }
    if (detailOpen.value && detailId.value === id) closeDetail()
    if (documents.value.length <= 1 && offset.value > 0) {
      offset.value = Math.max(0, offset.value - pageSize.value)
    }
    await loadDocuments()
    emit('mutated', { action: 'delete', documentId: id })
  } catch (error) {
    feedback.value = { type: 'err', text: `删除失败：${apiErrorMessage(error, '请求失败')}` }
  } finally {
    busyId.value = ''
    busyAction.value = ''
  }
}

watch(
  () => props.refreshToken,
  () => {
    loadDocuments()
    if (detailOpen.value && detailId.value) loadDetail(detailId.value)
  }
)

onMounted(loadDocuments)
</script>

<template>
  <section class="docs-panel" aria-labelledby="docs-list-heading">
    <header class="panel-head">
      <div class="section-heading">
        <p class="section-kicker mono">DOCUMENTS / INDEX</p>
        <h2 id="docs-list-heading" class="section-title">文档档案</h2>
      </div>
      <div class="toolbar-group">
        <button type="button" class="btn btn-primary" @click="openIngest">＋ 新增文档</button>
        <button type="button" class="btn" :disabled="loading" @click="refresh">
          {{ loading ? '刷新中…' : '↻ 刷新' }}
        </button>
      </div>
    </header>

    <form class="filter-bar" @submit.prevent="applyFilter">
      <div class="field filter-grow">
        <label class="label" for="doc-collection-filter">Collection 过滤</label>
        <input id="doc-collection-filter" v-model="collectionFilter" class="input" placeholder="全部 collection" />
      </div>
      <div class="field page-size-field">
        <label class="label" for="doc-page-size">每页</label>
        <select id="doc-page-size" v-model.number="pageSize" class="select" @change="changePageSize">
          <option v-for="size in PAGE_SIZES" :key="size" :value="size">{{ size }} 条</option>
        </select>
      </div>
      <button type="submit" class="btn btn-primary" :disabled="loading">筛选</button>
      <button v-if="collectionFilter" type="button" class="btn btn-ghost" @click="clearFilter">清除</button>
    </form>

    <div
      v-if="feedback"
      class="notice"
      :class="feedback.type === 'ok' ? 'notice-ok' : 'notice-err'"
      role="status"
      aria-live="polite"
    >
      <span>{{ feedback.text }}</span>
      <button type="button" class="notice-close" aria-label="关闭提示" @click="feedback = null">×</button>
    </div>
    <div v-if="listError" class="notice notice-err" role="alert">
      <span>{{ listError }}</span>
      <button type="button" class="btn btn-sm btn-ghost" @click="refresh">重试</button>
    </div>

    <div class="list-scroll">
      <EmptyState v-if="loading && !documents.length" tone="loading" title="正在翻找档案…" />
      <EmptyState
        v-else-if="!documents.length"
        icon="∅"
        :title="listError ? '文档列表加载失败' : '当前筛选下没有文档。'"
        :description="listError ? '请点击上方「重试」。' : '点击「新增文档」写入第一篇知识，或清除 Collection 过滤。'"
      />
      <ul v-else class="doc-list" :class="{ 'is-loading': loading }">
        <li
          v-for="(doc, i) in documents"
          :key="doc.id"
          class="doc-card stagger-item"
          :style="{ '--i': i }"
        >
          <div class="doc-index mono">{{ String(offset + i + 1).padStart(2, '0') }}</div>
          <div class="doc-body">
            <div class="doc-top">
              <h3 class="doc-title" :title="doc.title || '未命名文档'">{{ doc.title || '未命名文档' }}</h3>
              <span class="badge" :class="documentStatusClass(doc.status)">{{ doc.status || '-' }}</span>
            </div>
            <div class="doc-tags">
              <span class="meta-tag">collection · {{ doc.collection || '—' }}</span>
              <span class="meta-tag">visibility · {{ doc.visibility || '—' }}</span>
              <span class="meta-tag">chunks · {{ doc.chunkCount ?? 0 }}</span>
              <span class="meta-tag">v{{ doc.version ?? 1 }}</span>
            </div>
            <div class="doc-dates mono">
              <span :title="doc.createdAt">创建 {{ formatTime(doc.createdAt) }}</span>
              <span :title="doc.updatedAt">更新 {{ formatTime(doc.updatedAt) }}</span>
            </div>
            <div class="doc-id mono" :title="doc.id">id · {{ shortId(doc.id) }}</div>
            <div class="doc-actions">
              <button type="button" class="btn btn-sm" @click="openDetail(doc.id)">查看详情</button>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="busyId === doc.id"
                @click="askReindex(doc)"
              >
                {{ busyId === doc.id && busyAction === 'reindex' ? '重建中…' : '重建索引' }}
              </button>
              <button
                type="button"
                class="btn btn-sm btn-danger"
                :disabled="busyId === doc.id"
                @click="askRemove(doc)"
              >
                {{ busyId === doc.id && busyAction === 'delete' ? '删除中…' : '删除' }}
              </button>
            </div>
          </div>
        </li>
      </ul>
    </div>

    <footer class="pager">
      <span class="pager-info mono">第 {{ pageNumber }} 页 · 本页 {{ documents.length }} 条</span>
      <div class="pager-actions">
        <button type="button" class="btn btn-sm" :disabled="!hasPrev || loading" @click="changePage(-1)">
          ← 上一页
        </button>
        <button type="button" class="btn btn-sm" :disabled="!hasMore || loading" @click="changePage(1)">
          下一页 →
        </button>
      </div>
    </footer>

    <AppModal
      :open="ingestOpen"
      title="写入新文档"
      eyebrow="INGEST / DOCUMENT"
      size="lg"
      @close="ingestOpen = false"
    >
      <DocumentIngestForm @ingested="onIngested" @cancel="ingestOpen = false" />
    </AppModal>

    <DocumentDetailDrawer
      :open="detailOpen"
      :loading="detailLoading"
      :error="detailError"
      :detail="detail"
      :busy="detailBusy"
      :busy-action="busyAction"
      @close="closeDetail"
      @retry="loadDetail(detailId)"
      @reindex="askReindex(detailDocument)"
      @delete="askRemove(detailDocument)"
    />

    <ConfirmDialog
      :open="actionConfirm.open"
      :title="confirmConfig.title"
      :message="confirmConfig.message"
      :confirm-text="confirmConfig.confirmText"
      :danger="confirmConfig.danger"
      :loading="confirmLoading"
      @confirm="confirmAction"
      @cancel="cancelConfirm"
    />
  </section>
</template>

<style scoped>
.docs-panel {
  flex: 1 1 auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 11px;
}

.panel-head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  flex-shrink: 0;
}

.section-heading {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.page-size-field {
  width: 112px;
  flex: 0 0 auto;
}

.list-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding-right: 4px;
  display: flex;
  flex-direction: column;
}

.list-scroll .state-block {
  margin-block: auto;
}

.doc-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 9px;
  transition: opacity .15s ease;
}

.doc-list.is-loading {
  opacity: .6;
}

.doc-card {
  display: flex;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--panel);
  box-shadow: var(--shadow-sm);
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.doc-card:hover {
  border-color: var(--accent-line);
  box-shadow: 0 8px 20px rgba(20, 26, 46, .08);
  transform: translateY(-1px);
}

.doc-index {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border: 1px solid var(--accent-line);
  border-radius: 50%;
  color: var(--accent);
  font-size: 10.5px;
}

.doc-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.doc-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}

.doc-title {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 16px;
  line-height: 1.35;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.doc-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.doc-dates {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  font-size: 10.5px;
  color: var(--text-muted);
}

.doc-id {
  font-size: 10.5px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.doc-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 2px;
}

.pager {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding-top: 10px;
  border-top: 1px dashed var(--border);
}

.pager-info {
  font-size: 11px;
  color: var(--text-muted);
}

.pager-actions {
  display: flex;
  gap: 6px;
}

@media (max-width: 560px) {
  .doc-card {
    padding: 11px;
  }

  .page-size-field {
    width: 100%;
  }
}
</style>
