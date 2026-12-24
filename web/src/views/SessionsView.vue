<script setup>
import { computed, onMounted, ref, shallowRef } from 'vue'
import { listSessions, createSession, deleteSession } from '@/api/client'
import { formatTime, formatNumber } from '@/utils/format'
import { apiErrorMessage } from '@/utils/display'
import PageHeader from '@/components/ui/PageHeader.vue'
import AppModal from '@/components/ui/AppModal.vue'
import ConfirmDialog from '@/components/ui/ConfirmDialog.vue'
import EmptyState from '@/components/ui/EmptyState.vue'

const PAGE_SIZE = 20

const sessions = ref([])
const loading = shallowRef(false)
const hasMore = shallowRef(false)
const error = shallowRef('')
const notice = shallowRef('')

const createOpen = shallowRef(false)
const newName = shallowRef('')
const creating = shallowRef(false)
const createError = shallowRef('')

const deleteOpen = shallowRef(false)
const deleteTarget = shallowRef(null)
const deleting = shallowRef(false)

const deleteMessage = computed(() => {
  const target = deleteTarget.value
  if (!target) return ''
  return `确认删除会话「${target.name || '（未命名）'}」？该会话的消息历史将一并移除，操作不可撤销。`
})

async function load() {
  loading.value = true
  error.value = ''
  try {
    const rows = await listSessions(0, PAGE_SIZE)
    const list = Array.isArray(rows) ? rows : []
    sessions.value = list
    hasMore.value = list.length === PAGE_SIZE
  } catch (e) {
    error.value = apiErrorMessage(e, '加载会话失败')
  } finally {
    loading.value = false
  }
}

async function loadMore() {
  if (loading.value) return
  loading.value = true
  error.value = ''
  try {
    const rows = await listSessions(sessions.value.length, PAGE_SIZE)
    const more = Array.isArray(rows) ? rows : []
    sessions.value.push(...more)
    hasMore.value = more.length === PAGE_SIZE
  } catch (e) {
    error.value = apiErrorMessage(e, '加载更多失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  newName.value = ''
  createError.value = ''
  createOpen.value = true
}

function closeCreate() {
  if (creating.value) return
  createOpen.value = false
}

async function submitCreate() {
  createError.value = ''
  const name = newName.value.trim()
  if (!name) {
    createError.value = '会话名称不能为空'
    return
  }
  creating.value = true
  try {
    const s = await createSession(name)
    sessions.value.unshift(s)
    createOpen.value = false
    newName.value = ''
    error.value = ''
    notice.value = `已创建会话「${s?.name || name}」`
  } catch (e) {
    createError.value = apiErrorMessage(e, '创建会话失败')
  } finally {
    creating.value = false
  }
}

function askDelete(session) {
  deleteTarget.value = session
  deleteOpen.value = true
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
  error.value = ''
  try {
    await deleteSession(target.id)
    sessions.value = sessions.value.filter((s) => s.id !== target.id)
    notice.value = `已删除会话「${target.name || '（未命名）'}」`
  } catch (e) {
    error.value = apiErrorMessage(e, '删除会话失败')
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
      kicker="SESSIONS / ARCHIVE"
      title="会话"
      description="管理对话会话与消息历史；支持分页加载、新建与删除。"
    >
      <template #actions>
        <button type="button" class="btn" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '↻ 刷新' }}
        </button>
        <button type="button" class="btn btn-primary" @click="openCreate">＋ 新建会话</button>
      </template>
    </PageHeader>

    <div
      v-if="notice"
      class="notice notice-ok"
      role="status"
      aria-live="polite"
    >
      <span>{{ notice }}</span>
      <button type="button" class="notice-close" aria-label="关闭提示" @click="notice = ''">×</button>
    </div>
    <div v-if="error" class="notice notice-err" role="alert">
      <span>{{ error }}</span>
      <button type="button" class="btn btn-sm btn-ghost" @click="load">重试</button>
    </div>

    <EmptyState v-if="loading && !sessions.length" tone="loading" title="正在加载会话…" />
    <EmptyState
      v-else-if="!sessions.length"
      icon="⌕"
      title="暂无会话"
      description="新建一个会话，开始与 Agent 对话。"
    >
      <template #action>
        <button type="button" class="btn btn-primary" @click="openCreate">＋ 新建会话</button>
      </template>
    </EmptyState>
    <div v-else class="session-grid">
      <article
        v-for="(s, i) in sessions"
        :key="s.id"
        class="session-card card stagger-item"
        :style="{ '--i': i }"
      >
        <div class="session-top">
          <span class="session-index mono">{{ String(i + 1).padStart(2, '0') }}</span>
          <div class="session-heading">
            <h2 class="session-name" :title="s.name || '（未命名）'">{{ s.name || '（未命名）' }}</h2>
            <div class="session-id mono" :title="s.id">{{ s.id }}</div>
          </div>
          <button type="button" class="btn btn-sm btn-danger" @click="askDelete(s)">删除</button>
        </div>
        <div class="session-meta mono">
          <span>消息 {{ formatNumber(s.messageCount) }}</span>
          <span :title="s.createdAt">创建 {{ formatTime(s.createdAt) }}</span>
          <span :title="s.updatedAt">更新 {{ formatTime(s.updatedAt) }}</span>
        </div>
      </article>
    </div>

    <div v-if="hasMore" class="load-more">
      <button type="button" class="btn" :disabled="loading" @click="loadMore">
        {{ loading ? '加载中…' : '加载更多' }}
      </button>
    </div>

    <AppModal
      :open="createOpen"
      title="新建会话"
      eyebrow="SESSION / NEW"
      size="sm"
      :persistent="creating"
      @close="closeCreate"
    >
      <form id="session-create-form" class="col" @submit.prevent="submitCreate">
        <div class="field">
          <label class="label" for="session-name">会话名称 <span class="required">必填</span></label>
          <input
            id="session-name"
            v-model="newName"
            class="input"
            placeholder="如 架构评审 / Bug 排查"
            :disabled="creating"
          />
        </div>
        <div v-if="createError" class="notice notice-err" role="alert">{{ createError }}</div>
      </form>
      <template #footer>
        <button type="button" class="btn" :disabled="creating" @click="closeCreate">取消</button>
        <button
          type="submit"
          form="session-create-form"
          class="btn btn-primary"
          :disabled="creating || !newName.trim()"
        >
          {{ creating ? '创建中…' : '创建会话' }}
        </button>
      </template>
    </AppModal>

    <ConfirmDialog
      :open="deleteOpen"
      title="删除会话"
      :message="deleteMessage"
      confirm-text="删除"
      danger
      :loading="deleting"
      @confirm="confirmDelete"
      @cancel="cancelDelete"
    />
  </div>
</template>

<style scoped>
.session-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 12px;
}

.session-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 13px 14px;
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.session-card:hover {
  border-color: var(--primary-line);
  box-shadow: var(--shadow);
  transform: translateY(-1px);
}

.session-top {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}

.session-index {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  border: 1px solid var(--primary-line);
  border-radius: 50%;
  color: var(--primary);
  font-size: 10px;
}

.session-heading {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.session-name {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 16px;
  font-weight: 600;
  line-height: 1.35;
  color: var(--text);
  overflow-wrap: anywhere;
}

.session-id {
  font-size: 10.5px;
  color: var(--text-muted);
  word-break: break-all;
}

.session-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  padding-top: 9px;
  border-top: 1px dashed var(--border);
  font-size: 10.5px;
  color: var(--text-muted);
}

.load-more {
  display: flex;
  justify-content: center;
  padding: 2px 0 6px;
}
</style>
