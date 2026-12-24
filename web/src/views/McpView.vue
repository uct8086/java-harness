<script setup>
import { computed, onMounted, reactive, ref, shallowRef } from 'vue'
import {
  listMcpServers,
  listMcpTools,
  addMcpServer,
  updateMcpServer,
  toggleMcpServer,
  deleteMcpServer,
  refreshMcp
} from '@/api/client'
import { apiErrorMessage } from '@/utils/display'
import PageHeader from '@/components/ui/PageHeader.vue'
import AppTabs from '@/components/ui/AppTabs.vue'
import AppModal from '@/components/ui/AppModal.vue'
import ConfirmDialog from '@/components/ui/ConfirmDialog.vue'
import EmptyState from '@/components/ui/EmptyState.vue'

const MCP_TYPES = [
  { value: 'streamable-http', label: 'Streamable HTTP' },
  { value: 'sse', label: 'SSE（旧配置兼容）' }
]

const servers = ref([])
const mcpTools = ref([])
const loading = shallowRef(false)
const error = shallowRef('')
const notice = shallowRef('')
const tab = shallowRef('servers')
const refreshing = shallowRef(false)
const togglingId = shallowRef('')

const formOpen = shallowRef(false)
const editingId = shallowRef(null)
const saving = shallowRef(false)
const formError = shallowRef('')
const form = reactive({ name: '', type: 'streamable-http', url: '' })

const deleteOpen = shallowRef(false)
const deleteTarget = shallowRef(null)
const deleting = shallowRef(false)

const connectedCount = computed(() =>
  servers.value.filter((s) => s.status === 'connected').length
)

const headerDescription = computed(
  () => `Model Context Protocol — 管理外部工具服务器。${connectedCount.value}/${servers.value.length} 已连接。`
)

const tabItems = computed(() => [
  { id: 'servers', label: `服务器 (${servers.value.length})` },
  { id: 'tools', label: `活跃工具 (${mcpTools.value.length})` }
])

const formTitle = computed(() => (editingId.value ? '编辑服务器' : '添加服务器'))

const deleteMessage = computed(() => {
  const server = deleteTarget.value
  return server ? `确定要删除 MCP 服务器「${server.name}」？删除后将自动刷新连接。` : ''
})

async function load() {
  loading.value = true
  error.value = ''
  try {
    const [s, t] = await Promise.all([listMcpServers(), listMcpTools()])
    servers.value = Array.isArray(s) ? s : []
    mcpTools.value = Array.isArray(t) ? t : []
  } catch (e) {
    error.value = apiErrorMessage(e, '加载 MCP 配置失败')
  } finally {
    loading.value = false
  }
}

function openAdd() {
  editingId.value = null
  form.name = ''
  form.type = 'streamable-http'
  form.url = ''
  formError.value = ''
  formOpen.value = true
}

function openEdit(server) {
  editingId.value = server.id
  form.name = server.name || ''
  form.type = server.type || 'streamable-http'
  form.url = server.url || ''
  formError.value = ''
  formOpen.value = true
}

function closeForm() {
  if (saving.value) return
  formOpen.value = false
}

async function submit() {
  formError.value = ''
  if (!form.name.trim()) {
    formError.value = '名称不能为空'
    return
  }
  if ((form.type === 'streamable-http' || form.type === 'sse') && !form.url.trim()) {
    formError.value = form.type === 'sse' ? 'SSE 模式需要填写 URL' : 'Streamable HTTP 模式需要填写 URL'
    return
  }
  const name = form.name.trim()
  const type = form.type
  const url = form.url.trim()
  saving.value = true
  try {
    if (editingId.value) {
      await updateMcpServer(editingId.value, { name, type, url })
      notice.value = `已更新 MCP 服务器「${name}」`
    } else {
      await addMcpServer(name, type, url)
      notice.value = `已添加 MCP 服务器「${name}」`
    }
    formOpen.value = false
    await load()
  } catch (e) {
    formError.value = apiErrorMessage(e, '保存失败')
  } finally {
    saving.value = false
  }
}

async function doToggle(server) {
  if (togglingId.value) return
  togglingId.value = server.id
  error.value = ''
  try {
    await toggleMcpServer(server.id)
    await load()
  } catch (e) {
    error.value = apiErrorMessage(e, '切换启用状态失败')
  } finally {
    togglingId.value = ''
  }
}

function askDelete(server) {
  deleteTarget.value = server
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
    await deleteMcpServer(target.id)
    notice.value = `已删除 MCP 服务器「${target.name}」`
    await load()
  } catch (e) {
    error.value = apiErrorMessage(e, '删除失败')
  } finally {
    deleting.value = false
    deleteOpen.value = false
    deleteTarget.value = null
  }
}

async function doRefresh() {
  if (refreshing.value) return
  refreshing.value = true
  error.value = ''
  try {
    await refreshMcp()
    await load()
    notice.value = `已重新连接 MCP 服务器（${connectedCount.value} 已连接）`
  } catch (e) {
    error.value = apiErrorMessage(e, '重连失败')
  } finally {
    refreshing.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="page">
    <PageHeader kicker="MCP / TOOL BRIDGE" title="MCP 管理" :description="headerDescription">
      <template #actions>
        <button type="button" class="btn" :disabled="refreshing" @click="doRefresh">
          {{ refreshing ? '重连中…' : '⇄ 重新连接' }}
        </button>
        <button type="button" class="btn" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '↻ 刷新列表' }}
        </button>
        <button type="button" class="btn btn-primary" @click="openAdd">＋ 添加服务器</button>
      </template>
    </PageHeader>

    <div v-if="notice" class="notice notice-ok" role="status" aria-live="polite">
      <span>{{ notice }}</span>
      <button type="button" class="notice-close" aria-label="关闭提示" @click="notice = ''">×</button>
    </div>
    <div v-if="error" class="notice notice-err" role="alert">
      <span>{{ error }}</span>
      <button type="button" class="btn btn-sm btn-ghost" @click="load">重试</button>
    </div>

    <AppTabs v-model="tab" :items="tabItems" aria-label="MCP 视图" />

    <section
      v-show="tab === 'servers'"
      id="panel-servers"
      role="tabpanel"
      aria-labelledby="tab-servers"
      class="mcp-panel"
    >
      <EmptyState v-if="loading && !servers.length" tone="loading" title="正在加载 MCP 服务器…" />
      <EmptyState
        v-else-if="!servers.length"
        icon="∅"
        title="暂无 MCP 服务器配置"
        description="点击「添加服务器」配置第一个 Streamable HTTP MCP 端点。"
      >
        <template #action>
          <button type="button" class="btn btn-primary" @click="openAdd">＋ 添加服务器</button>
        </template>
      </EmptyState>
      <div v-else class="server-list">
        <article
          v-for="(s, i) in servers"
          :key="s.id"
          class="server-card card stagger-item"
          :style="{ '--i': i }"
        >
          <div class="server-rail">
            <span
              class="status-dot"
              :class="`status-${s.status || 'unknown'}`"
              :title="s.status === 'connected' ? '已连接' : s.status === 'error' ? '连接失败' : s.status === 'connecting' ? '连接中' : '未连接'"
            ></span>
            <span class="server-index mono">{{ String(i + 1).padStart(2, '0') }}</span>
          </div>
          <div class="server-body">
            <div class="server-top">
              <h2 class="server-name mono" :title="s.name">{{ s.name }}</h2>
              <div class="server-badges">
                <span class="badge badge-info">{{ s.type }}</span>
                <button
                  type="button"
                  class="badge badge-toggle"
                  :class="s.enabled ? 'badge-success' : 'badge-warning'"
                  :aria-pressed="s.enabled"
                  :disabled="togglingId === s.id"
                  :title="s.enabled ? '点击禁用' : '点击启用'"
                  @click="doToggle(s)"
                >
                  {{ togglingId === s.id ? '切换中…' : (s.enabled ? '已启用' : '已禁用') }}
                </button>
              </div>
            </div>
            <div class="server-url mono" :title="s.url">{{ s.url || '—' }}</div>
            <div v-if="s.error" class="notice notice-err server-error" role="alert">{{ s.error }}</div>
            <div class="server-actions">
              <button type="button" class="btn btn-sm" @click="openEdit(s)">编辑</button>
              <button type="button" class="btn btn-sm btn-danger" @click="askDelete(s)">删除</button>
            </div>
          </div>
        </article>
      </div>
    </section>

    <section
      v-show="tab === 'tools'"
      id="panel-tools"
      role="tabpanel"
      aria-labelledby="tab-tools"
      class="mcp-panel"
    >
      <EmptyState v-if="loading && !mcpTools.length" tone="loading" title="正在加载活跃工具…" />
      <EmptyState
        v-else-if="!mcpTools.length"
        icon="∅"
        title="暂无活跃的 MCP 工具"
        description="添加服务器并点击「重新连接」后，工具会出现在这里。"
      />
      <div v-else class="tool-grid">
        <article
          v-for="(t, i) in mcpTools"
          :key="t.name"
          class="mcp-tool card stagger-item"
          :style="{ '--i': i }"
        >
          <span class="mcp-tool-index mono">{{ String(i + 1).padStart(2, '0') }}</span>
          <div class="mcp-tool-body">
            <h2 class="mcp-tool-name mono">{{ t.name }}</h2>
            <p class="mcp-tool-desc">{{ t.description || '（无描述）' }}</p>
          </div>
        </article>
      </div>
    </section>

    <div class="status-bar mono">
      <span>配置保存在 <code>.uct8086/mcp-servers/{userId}.json</code></span>
      <span aria-hidden="true">·</span>
      <span>配置变更点击「重新连接」即刻生效</span>
      <span aria-hidden="true">·</span>
      <span>{{ mcpTools.length }} 个工具可用</span>
    </div>

    <AppModal
      :open="formOpen"
      :title="formTitle"
      eyebrow="MCP / SERVER CONFIG"
      size="md"
      :persistent="saving"
      @close="closeForm"
    >
      <form id="mcp-form" class="col" @submit.prevent="submit">
        <div class="field">
          <label class="label" for="mcp-name">名称 name <span class="required">必填</span></label>
          <input
            id="mcp-name"
            v-model="form.name"
            class="input mono"
            placeholder="e.g. filesystem, github"
            :disabled="saving"
          />
        </div>
        <div class="field">
          <label class="label" for="mcp-type">类型 type</label>
          <select id="mcp-type" v-model="form.type" class="select" :disabled="saving">
            <option v-for="opt in MCP_TYPES" :key="opt.value" :value="opt.value">
              {{ opt.value }} · {{ opt.label }}
            </option>
          </select>
        </div>
        <div class="field">
          <label class="label" for="mcp-url">服务器 URL <span class="required">必填</span></label>
          <input
            id="mcp-url"
            v-model="form.url"
            class="input mono"
            placeholder="http://remote-server:8080/mcp"
            :disabled="saving"
          />
        </div>
        <div v-if="formError" class="notice notice-err" role="alert">{{ formError }}</div>
        <p class="field-hint">添加/修改服务器后，点击「重新连接」即可生效，无需重启。</p>
      </form>
      <template #footer>
        <button type="button" class="btn" :disabled="saving" @click="closeForm">取消</button>
        <button type="submit" form="mcp-form" class="btn btn-primary" :disabled="saving">
          {{ saving ? '保存中…' : (editingId ? '更新' : '添加') }}
        </button>
      </template>
    </AppModal>

    <ConfirmDialog
      :open="deleteOpen"
      title="删除 MCP 服务器"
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
.mcp-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.server-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.server-card {
  display: flex;
  gap: 12px;
  padding: 13px 14px;
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.server-card:hover {
  border-color: var(--primary-line);
  box-shadow: var(--shadow);
  transform: translateY(-1px);
}

.server-rail {
  flex-shrink: 0;
  width: 32px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}

.status-dot {
  width: 10px;
  height: 10px;
  margin-top: 5px;
  border-radius: 50%;
  background: var(--text-faint);
  box-shadow: 0 0 0 3px rgba(20, 26, 46, .06);
}

.status-connected {
  background: var(--success);
  box-shadow: 0 0 0 3px rgba(28, 122, 69, .16);
}

.status-error {
  background: var(--danger);
  box-shadow: 0 0 0 3px rgba(163, 43, 32, .15);
}

.status-connecting {
  background: var(--warning);
  box-shadow: 0 0 0 3px rgba(161, 98, 7, .16);
}

.server-index {
  font-size: 10px;
  color: var(--text-muted);
}

.server-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.server-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.server-name {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.server-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
}

.server-url {
  font-size: 11px;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.server-error {
  margin: 0;
}

.server-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.tool-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 11px;
}

.mcp-tool {
  display: flex;
  gap: 10px;
  padding: 12px 13px;
}

.mcp-tool-index {
  color: var(--accent);
  font-size: 10px;
  padding-top: 2px;
}

.mcp-tool-body {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.mcp-tool-name {
  margin: 0;
  font-size: 12.5px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.mcp-tool-desc {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.status-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 10px;
  align-items: center;
  padding: 9px 12px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .6);
  font-size: 10.5px;
  color: var(--text-muted);
}

.status-bar code {
  font-size: 10.5px;
  color: var(--accent);
}
</style>
