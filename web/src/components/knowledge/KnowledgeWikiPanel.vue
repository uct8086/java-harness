<script setup>
import { computed, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import {
  listWikiPages,
  getWikiPage,
  rebuildWikiPage,
  deleteWikiPage
} from '@/api/client'
import { formatTime } from '@/utils/format'
import { apiErrorMessage, shortId, wikiStatusClass, wikiStatusNote } from '@/utils/display'
import AppModal from '@/components/ui/AppModal.vue'
import ConfirmDialog from '@/components/ui/ConfirmDialog.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import WikiBuilderForm from './WikiBuilderForm.vue'
import WikiDetailDrawer from './WikiDetailDrawer.vue'

const props = defineProps({
  refreshToken: { type: Number, default: 0 }
})
const emit = defineEmits(['loaded', 'mutated'])

const STATUS_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'active', label: 'active · 可注入' },
  { value: 'stale', label: 'stale · 待重建' },
  { value: 'archived', label: 'archived · 已归档' }
]

const statusFilter = shallowRef('')
const collectionFilter = shallowRef('')
const topicFilter = shallowRef('')
const pages = ref([])
const loading = shallowRef(false)
const listError = shallowRef('')
const feedback = shallowRef(null)
const busyId = shallowRef('')
const busyAction = shallowRef('')

const builderOpen = shallowRef(false)

const detailOpen = shallowRef(false)
const detailLoading = shallowRef(false)
const detailError = shallowRef('')
const detail = ref(null)
const detailId = shallowRef('')

const actionConfirm = reactive({ open: false, action: '', doc: null })

let listSeq = 0
let detailSeq = 0

const detailBusy = computed(() => {
  const id = detail.value?.wikiId || detail.value?.id
  return !!id && busyId.value === id
})

const confirmConfig = computed(() => {
  const page = actionConfirm.doc
  const id = pageIdOf(page)
  const title = (typeof page === 'object' && page?.title) || shortId(id)
  if (actionConfirm.action === 'archive') {
    return {
      title: '归档 Wiki 页',
      message: `确认归档 Wiki 页「${title}」？归档后不再参与自动注入与检索。`,
      confirmText: '归档',
      danger: true
    }
  }
  return {
    title: '重建 Wiki 页',
    message: `确认重建 Wiki 页「${title}」？将调用 LLM 重新编译主题页（最长约 30 秒）。`,
    confirmText: '重建',
    danger: false
  }
})

const confirmLoading = computed(() => {
  const id = pageIdOf(actionConfirm.doc)
  return !!id && busyId.value === id && busyAction.value === actionConfirm.action
})

function pageIdOf(page) {
  if (!page) return ''
  return typeof page === 'string' ? page : (page.wikiId || page.id || '')
}

async function loadPages() {
  const seq = ++listSeq
  loading.value = true
  listError.value = ''
  try {
    const params = {}
    if (statusFilter.value) params.status = statusFilter.value
    const collection = collectionFilter.value.trim()
    if (collection) params.collection = collection
    const topic = topicFilter.value.trim()
    if (topic) params.topic = topic
    const rows = await listWikiPages(params)
    if (seq !== listSeq) return
    pages.value = Array.isArray(rows) ? rows : []
    emit('loaded', { count: pages.value.length, status: statusFilter.value, collection })
  } catch (error) {
    if (seq !== listSeq) return
    listError.value = apiErrorMessage(error, '加载 Wiki 列表失败')
  } finally {
    if (seq === listSeq) loading.value = false
  }
}

function applyFilters() {
  loadPages()
}

function resetFilters() {
  statusFilter.value = ''
  collectionFilter.value = ''
  topicFilter.value = ''
  loadPages()
}

function refresh() {
  loadPages()
}

function openBuilder() {
  builderOpen.value = true
}

async function onBuilt(wiki) {
  builderOpen.value = false
  statusFilter.value = ''
  collectionFilter.value = ''
  topicFilter.value = ''
  feedback.value = { type: 'ok', text: 'Wiki 页已构建并加入列表' }
  await loadPages()
  emit('mutated', { action: 'build', wikiId: wiki?.wikiId || wiki?.id })
  if (wiki && (wiki.wikiId || wiki.id)) {
    detail.value = wiki
    detailId.value = wiki.wikiId || wiki.id
    detailError.value = ''
    detailLoading.value = false
    detailOpen.value = true
  }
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
    const result = await getWikiPage(id)
    if (seq !== detailSeq) return
    detail.value = result
  } catch (error) {
    if (seq !== detailSeq) return
    detail.value = null
    detailError.value = apiErrorMessage(error, '加载 Wiki 详情失败')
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

function askRebuild(page) {
  if (!pageIdOf(page) || busyId.value) return
  actionConfirm.action = 'rebuild'
  actionConfirm.doc = page
  actionConfirm.open = true
}

function askArchive(page) {
  if (!pageIdOf(page) || busyId.value) return
  actionConfirm.action = 'archive'
  actionConfirm.doc = page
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
  if (action === 'archive') await archivePage(doc)
  else if (action === 'rebuild') await rebuildPage(doc)
  actionConfirm.open = false
  actionConfirm.doc = null
  actionConfirm.action = ''
}

async function rebuildPage(page) {
  const id = pageIdOf(page)
  if (!id || busyId.value) return
  busyId.value = id
  busyAction.value = 'rebuild'
  feedback.value = null
  try {
    const result = await rebuildWikiPage(id)
    feedback.value = {
      type: 'ok',
      text: `重建完成：${result?.title || shortId(id)} · v${result?.version ?? '?'} · ${result?.status || 'active'}`
    }
    if (detailOpen.value && detailId.value === id) detail.value = result
    await loadPages()
    emit('mutated', { action: 'rebuild', wikiId: id })
  } catch (error) {
    feedback.value = { type: 'err', text: `重建失败：${apiErrorMessage(error, '请求失败')}` }
  } finally {
    busyId.value = ''
    busyAction.value = ''
  }
}

async function archivePage(page) {
  const id = pageIdOf(page)
  if (!id || busyId.value) return
  busyId.value = id
  busyAction.value = 'archive'
  feedback.value = null
  try {
    await deleteWikiPage(id)
    feedback.value = { type: 'ok', text: `已归档 Wiki 页 ${shortId(id)}` }
    if (detailOpen.value && detailId.value === id) closeDetail()
    await loadPages()
    emit('mutated', { action: 'archive', wikiId: id })
  } catch (error) {
    feedback.value = { type: 'err', text: `归档失败：${apiErrorMessage(error, '请求失败')}` }
  } finally {
    busyId.value = ''
    busyAction.value = ''
  }
}

watch(
  () => props.refreshToken,
  () => {
    loadPages()
    if (detailOpen.value && detailId.value) loadDetail(detailId.value)
  }
)

onMounted(loadPages)
</script>

<template>
  <section class="wiki-panel" aria-labelledby="wiki-list-heading">
    <div class="notice notice-info wiki-hint">
      <p>
        综合类问题（总结 / 对比 / 演变 / 关系…）会自动优先使用 <strong>active</strong> Wiki 页；
        <strong>stale</strong> 页不参与自动注入但可查看与重建；定时自动刷新默认已启用
        （每天 04:00，单次最多重建 5 个 stale 页）。
      </p>
    </div>

    <header class="panel-head">
      <div class="section-heading">
        <p class="section-kicker mono">WIKI / COMPILED PAGES</p>
        <h2 id="wiki-list-heading" class="section-title">LLM Wiki 归档</h2>
      </div>
      <div class="toolbar-group">
        <button type="button" class="btn btn-primary" @click="openBuilder">＋ 构建 Wiki 页</button>
        <button type="button" class="btn" :disabled="loading" @click="refresh">
          {{ loading ? '刷新中…' : '↻ 刷新' }}
        </button>
      </div>
    </header>

    <form class="filter-bar" @submit.prevent="applyFilters">
      <div class="field filter-fixed">
        <label class="label" for="wiki-status-filter">状态</label>
        <select id="wiki-status-filter" v-model="statusFilter" class="select">
          <option v-for="opt in STATUS_OPTIONS" :key="opt.value" :value="opt.value">{{ opt.label }}</option>
        </select>
      </div>
      <div class="field filter-fixed">
        <label class="label" for="wiki-collection-filter">Collection</label>
        <input id="wiki-collection-filter" v-model="collectionFilter" class="input" placeholder="全部" />
      </div>
      <div class="field filter-grow">
        <label class="label" for="wiki-topic-filter">主题 topic（模糊）</label>
        <input id="wiki-topic-filter" v-model="topicFilter" class="input" placeholder="如 架构" />
      </div>
      <button type="submit" class="btn btn-primary" :disabled="loading">筛选</button>
      <button
        v-if="statusFilter || collectionFilter || topicFilter"
        type="button"
        class="btn btn-ghost"
        @click="resetFilters"
      >
        清除
      </button>
    </form>

    <div
      v-if="busyId && busyAction === 'rebuild'"
      class="notice notice-warn pulse"
      role="status"
      aria-live="polite"
    >
      正在调用 LLM 重建 Wiki 页（最长约 30 秒），请稍候…
    </div>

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
      <EmptyState v-if="loading && !pages.length" tone="loading" title="正在检索 Wiki 归档…" />
      <EmptyState
        v-else-if="!pages.length"
        icon="∅"
        :title="listError ? 'Wiki 列表加载失败' : '没有符合条件的 Wiki 页。'"
        :description="listError ? '请点击上方「重试」。' : '点击「构建 Wiki 页」编译第一张主题页，或清除筛选条件。'"
      />
      <ul v-else class="wiki-list" :class="{ 'is-loading': loading }">
        <li
          v-for="(page, i) in pages"
          :key="page.wikiId || page.id"
          class="wiki-card stagger-item"
          :style="{ '--i': i }"
        >
          <div class="wiki-index mono">{{ String(i + 1).padStart(2, '0') }}</div>
          <div class="wiki-body">
            <div class="wiki-top">
              <h3 class="wiki-title" :title="page.title || '未命名 Wiki 页'">
                {{ page.title || '未命名 Wiki 页' }}
              </h3>
              <span class="badge" :class="wikiStatusClass(page.status)">{{ page.status || '-' }}</span>
            </div>
            <p v-if="page.topic" class="wiki-topic">topic · {{ page.topic }}</p>
            <div class="wiki-tags">
              <span class="meta-tag">collection · {{ page.collection || '—' }}</span>
              <span class="meta-tag">v{{ page.version ?? 1 }}</span>
              <span class="meta-tag">sources · {{ page.sourceRefs?.length ?? 0 }}</span>
              <span class="meta-tag">{{ page.visibility || 'shared' }}</span>
            </div>
            <div class="wiki-dates mono">
              <span :title="page.lastBuiltAt">构建 {{ formatTime(page.lastBuiltAt) }}</span>
              <span :title="page.updatedAt">更新 {{ formatTime(page.updatedAt) }}</span>
            </div>
            <div class="wiki-id mono">
              <span :title="page.wikiId || page.id">id · {{ shortId(page.wikiId || page.id) }}</span>
              <span class="status-note">· {{ wikiStatusNote(page.status) }}</span>
            </div>
            <div class="wiki-actions">
              <button type="button" class="btn btn-sm" @click="openDetail(page.wikiId || page.id)">
                查看详情
              </button>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="busyId === (page.wikiId || page.id)"
                @click="askRebuild(page)"
              >
                {{ busyId === (page.wikiId || page.id) && busyAction === 'rebuild' ? '重建中…' : '重建' }}
              </button>
              <button
                type="button"
                class="btn btn-sm btn-danger"
                :disabled="busyId === (page.wikiId || page.id)"
                @click="askArchive(page)"
              >
                {{ busyId === (page.wikiId || page.id) && busyAction === 'archive' ? '归档中…' : '归档' }}
              </button>
            </div>
          </div>
        </li>
      </ul>
    </div>

    <AppModal
      :open="builderOpen"
      title="编译主题 Wiki 页"
      eyebrow="LLM WIKI / BUILD"
      size="lg"
      @close="builderOpen = false"
    >
      <WikiBuilderForm @built="onBuilt" @cancel="builderOpen = false" />
    </AppModal>

    <WikiDetailDrawer
      :open="detailOpen"
      :loading="detailLoading"
      :error="detailError"
      :detail="detail"
      :busy="detailBusy"
      :busy-action="busyAction"
      @close="closeDetail"
      @retry="loadDetail(detailId)"
      @rebuild="askRebuild(detail)"
      @archive="askArchive(detail)"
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
.wiki-panel {
  flex: 1 1 auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.wiki-hint {
  flex-shrink: 0;
  font-size: 12px;
}

.wiki-hint p {
  margin: 0;
}

.wiki-hint strong {
  color: var(--accent);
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

.filter-fixed {
  width: 148px;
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

.wiki-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 9px;
  transition: opacity .15s ease;
}

.wiki-list.is-loading {
  opacity: .6;
}

.wiki-card {
  display: flex;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--panel);
  box-shadow: var(--shadow-sm);
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.wiki-card:hover {
  border-color: var(--accent-line);
  box-shadow: 0 8px 20px rgba(20, 26, 46, .08);
  transform: translateY(-1px);
}

.wiki-index {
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

.wiki-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.wiki-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}

.wiki-title {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 16px;
  line-height: 1.35;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.wiki-topic {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.wiki-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.wiki-dates {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  font-size: 10.5px;
  color: var(--text-muted);
}

.wiki-id {
  font-size: 10.5px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.status-note {
  color: var(--accent);
}

.wiki-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 2px;
}

@media (max-width: 560px) {
  .wiki-card {
    padding: 11px;
  }

  .filter-fixed {
    width: 100%;
  }
}
</style>
