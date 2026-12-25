<script setup>
import { computed, onMounted, reactive, ref, shallowRef } from 'vue'
import {
  listMemory,
  addMemory,
  updateMemory,
  deleteMemory,
  consolidateMemory,
  searchMemory
} from '@/api/client'
import { formatTime } from '@/utils/format'
import { apiErrorMessage, copyToClipboard, truncateText } from '@/utils/display'
import PageHeader from '@/components/ui/PageHeader.vue'
import AppModal from '@/components/ui/AppModal.vue'
import ConfirmDialog from '@/components/ui/ConfirmDialog.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import MemoryCard from '@/components/memory/MemoryCard.vue'
import { useToast } from '@/composables/useToast'

const toast = useToast()
const entries = ref([])
const loading = shallowRef(false)
const keyword = shallowRef('')
const consolidating = shallowRef(false)

const formOpen = shallowRef(false)
const editingId = shallowRef(null)
const form = reactive({ category: '', content: '' })
const saving = shallowRef(false)

const deleteOpen = shallowRef(false)
const deleteTarget = shallowRef(null)
const deleting = shallowRef(false)

const detailOpen = shallowRef(false)
const detailEntry = shallowRef(null)

const formTitle = computed(() => (editingId.value ? '编辑记忆' : '新增记忆'))
const formEyebrow = computed(() => (editingId.value ? 'MEMORY / EDIT' : 'MEMORY / NEW'))
const deleteMessage = computed(() => {
  const entry = deleteTarget.value
  if (!entry) return ''
  return `确认删除这条记忆？\n[${entry.category || 'general'}] ${truncateText(entry.content || '', 100)}`
})

async function load() {
  loading.value = true
  try {
    const list = await listMemory()
    entries.value = Array.isArray(list) ? list : []
  } catch (e) {
    toast.err(apiErrorMessage(e, '加载记忆失败'), {
      action: { label: '重试', onClick: load }
    })
  } finally {
    loading.value = false
  }
}

async function search() {
  loading.value = true
  try {
    const key = keyword.value.trim()
    const list = key ? await searchMemory(key) : await listMemory()
    entries.value = Array.isArray(list) ? list : []
  } catch (e) {
    toast.err(apiErrorMessage(e, '搜索记忆失败'), {
      action: { label: '重试', onClick: search }
    })
  } finally {
    loading.value = false
  }
}

async function showAll() {
  keyword.value = ''
  await load()
}

async function doConsolidate() {
  if (consolidating.value) return
  consolidating.value = true
  try {
    const r = await consolidateMemory()
    toast.ok(`总结完成：共 ${r?.saved ?? 0} 条记忆变更（新增/更新/合并/归档）`)
    await load()
  } catch (e) {
    toast.err(apiErrorMessage(e, '总结失败'))
  } finally {
    consolidating.value = false
  }
}

function openCreate() {
  editingId.value = null
  form.category = ''
  form.content = ''
  formOpen.value = true
}

function openEdit(entry) {
  editingId.value = entry.id
  form.category = entry.category || ''
  form.content = entry.content || ''
  formOpen.value = true
}

function closeForm() {
  if (saving.value) return
  formOpen.value = false
}

async function submitForm() {
  if (!form.content.trim()) {
    toast.err('内容为必填')
    return
  }
  saving.value = true
  const category = form.category.trim() || 'general'
  try {
    if (editingId.value) {
      const updated = await updateMemory(editingId.value, category, form.content)
      const idx = entries.value.findIndex((x) => x.id === editingId.value)
      if (idx >= 0) entries.value[idx] = updated
      toast.ok('记忆已更新')
    } else {
      const created = await addMemory(category, form.content)
      entries.value.unshift(created)
      toast.ok('已新增记忆')
    }
    formOpen.value = false
    form.category = ''
    form.content = ''
  } catch (e) {
    toast.err(apiErrorMessage(e, '保存失败'))
  } finally {
    saving.value = false
  }
}

function askDelete(entry) {
  deleteTarget.value = entry
  deleteOpen.value = true
}

function openDetail(entry) {
  detailEntry.value = entry
  detailOpen.value = true
}

function closeDetail() {
  detailOpen.value = false
}

function editFromDetail() {
  const entry = detailEntry.value
  if (!entry) return
  detailOpen.value = false
  openEdit(entry)
}

async function copyDetailId() {
  const ok = await copyToClipboard(detailEntry.value?.id)
  if (ok) toast.ok('已复制记忆 ID')
  else toast.err('复制失败，请手动选择 ID')
}

function cancelDelete() {
  if (deleting.value) return
  deleteOpen.value = false
  deleteTarget.value = null
}

async function confirmDelete() {
  const target = deleteTarget.value
  if (!target || deleting.value) return
  deleting.value = true
  try {
    await deleteMemory(target.id)
    entries.value = entries.value.filter((x) => x.id !== target.id)
    toast.ok('已删除记忆')
  } catch (e) {
    toast.err(apiErrorMessage(e, '删除失败'))
  } finally {
    deleting.value = false
    deleteOpen.value = false
    deleteTarget.value = null
  }
}

onMounted(load)
</script>

<template>
  <div class="page">
    <PageHeader
      kicker="MEMORY / LONG-TERM CONTEXT"
      title="记忆"
      description="记忆由系统从你的对话中自动总结，可新增、编辑或删除纠正。"
    >
      <template #actions>
        <form class="memory-search" @submit.prevent="search">
          <label class="sr-only" for="memory-search-input">搜索关键词</label>
          <input
            id="memory-search-input"
            v-model="keyword"
            class="input memory-search-input"
            placeholder="搜索关键词…"
          />
          <button type="submit" class="btn" :disabled="loading">搜索</button>
          <button type="button" class="btn btn-ghost" @click="showAll">全部</button>
        </form>
        <button type="button" class="btn btn-primary" @click="openCreate">＋ 新增记忆</button>
        <button type="button" class="btn btn-accent" :disabled="consolidating" @click="doConsolidate">
          {{ consolidating ? '总结中…' : '立即总结' }}
        </button>
      </template>
    </PageHeader>

    <EmptyState v-if="loading && !entries.length" tone="loading" title="正在加载记忆…" />
    <EmptyState
      v-else-if="!entries.length"
      icon="∅"
      title="暂无记忆"
      description="系统会在你对话后自动总结你的偏好与事实；也可以点击「立即总结」，或手动新增一条。"
    />
    <div v-else class="memory-grid">
      <MemoryCard
        v-for="(e, i) in entries"
        :key="e.id"
        :entry="e"
        :index="i"
        @edit="openEdit"
        @delete="askDelete"
        @show-all="openDetail"
      />
    </div>

    <AppModal
      :open="formOpen"
      :title="formTitle"
      :eyebrow="formEyebrow"
      size="md"
      :persistent="saving"
      @close="closeForm"
    >
      <form id="memory-form" class="col" @submit.prevent="submitForm">
        <div class="field">
          <label class="label" for="memory-category">分类 category</label>
          <input
            id="memory-category"
            v-model="form.category"
            class="input"
            placeholder="留空默认 general"
            :disabled="saving"
          />
        </div>
        <div class="field">
          <label class="label" for="memory-content">内容 content <span class="required">必填</span></label>
          <textarea
            id="memory-content"
            v-model="form.content"
            class="textarea memory-textarea"
            rows="4"
            placeholder="记忆内容…"
            :disabled="saving"
          ></textarea>
        </div>
      </form>
      <template #footer>
        <button type="button" class="btn" :disabled="saving" @click="closeForm">取消</button>
        <button type="submit" form="memory-form" class="btn btn-primary" :disabled="saving">
          {{ saving ? '保存中…' : '保存' }}
        </button>
      </template>
    </AppModal>

    <ConfirmDialog
      :open="deleteOpen"
      title="删除记忆"
      :message="deleteMessage"
      confirm-text="删除"
      danger
      :loading="deleting"
      @confirm="confirmDelete"
      @cancel="cancelDelete"
    />

    <AppModal
      :open="detailOpen"
      title="记忆详情"
      eyebrow="MEMORY / INSPECT"
      size="lg"
      @close="closeDetail"
    >
      <div v-if="detailEntry" class="memory-detail">
        <div class="memory-detail-tags">
          <span class="badge badge-info">{{ detailEntry.category || 'general' }}</span>
          <span v-if="detailEntry.kind" class="meta-tag mono">{{ detailEntry.kind }}</span>
          <span v-if="detailEntry.verified" class="badge badge-success">已验证</span>
          <span class="meta-tag mono">status · {{ detailEntry.status || 'active' }}</span>
          <span class="meta-tag mono">P{{ detailEntry.importance ?? '-' }}</span>
        </div>
        <div class="memory-detail-id">
          <span class="memory-detail-id-label mono">ID</span>
          <span class="memory-detail-id-value mono">{{ detailEntry.id }}</span>
          <button type="button" class="btn btn-sm memory-detail-copy" @click="copyDetailId">
            复制 ID
          </button>
        </div>
        <div class="memory-detail-meta mono">
          <span>created · {{ formatTime(detailEntry.createdAt) }}</span>
          <span v-if="detailEntry.updatedAt">updated · {{ formatTime(detailEntry.updatedAt) }}</span>
          <span v-if="detailEntry.sourceType">source · {{ detailEntry.sourceType }}</span>
          <span v-if="detailEntry.sourceRef">ref · {{ detailEntry.sourceRef }}</span>
        </div>
        <div class="memory-detail-content">{{ detailEntry.content || '（空）' }}</div>
      </div>
      <template #footer>
        <button type="button" class="btn" @click="closeDetail">关闭</button>
        <button v-if="detailEntry" type="button" class="btn btn-primary" @click="editFromDetail">
          编辑
        </button>
      </template>
    </AppModal>
  </div>
</template>

<style scoped>
.memory-search {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.memory-search-input {
  width: 210px;
  max-width: 100%;
}

.memory-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(300px, 1fr));
  gap: 11px;
}

.memory-textarea {
  min-height: 110px;
}

.memory-detail {
  display: flex;
  flex-direction: column;
  gap: 11px;
  min-width: 0;
}

.memory-detail-tags {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.memory-detail-id {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 7px 8px 7px 11px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--panel-soft);
}

.memory-detail-id-label {
  flex-shrink: 0;
  font-size: 10px;
  letter-spacing: .1em;
  color: var(--text-faint);
}

.memory-detail-id-value {
  flex: 1;
  min-width: 0;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--text-muted);
  word-break: break-all;
  user-select: all;
}

.memory-detail-copy {
  flex-shrink: 0;
}

.memory-detail-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 5px 14px;
  font-size: 10px;
  color: var(--text-faint);
}

.memory-detail-content {
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--panel-soft);
  color: var(--text);
  font-size: 14px;
  line-height: 1.75;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 56vh;
  overflow: auto;
  user-select: text;
}

@media (max-width: 560px) {
  .memory-search {
    width: 100%;
  }

  .memory-search-input {
    flex: 1 1 140px;
    width: auto;
  }
}
</style>
