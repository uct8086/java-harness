<script setup>
import { computed, onMounted, ref, shallowRef } from 'vue'
import { listTools } from '@/api/client'
import { apiErrorMessage } from '@/utils/display'
import PageHeader from '@/components/ui/PageHeader.vue'
import AppModal from '@/components/ui/AppModal.vue'
import CopyPill from '@/components/ui/CopyPill.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import ToolCard from '@/components/tools/ToolCard.vue'
import { useToast } from '@/composables/useToast'

const toast = useToast()
const tools = ref([])
const loading = shallowRef(false)
const filter = shallowRef('')
const detailOpen = shallowRef(false)
const detailTool = shallowRef(null)

// Defensive: the current backend ToolDescriptor has no parameter list, but keep
// rendering parameter badges if a future descriptor includes one.
function extractParamLabels(tool) {
  const raw = tool?.parameters ?? tool?.params ?? tool?.args ?? tool?.inputSchema?.properties
  if (!raw) return []
  if (Array.isArray(raw)) {
    return raw.map((item) => (typeof item === 'string' ? item : item?.name)).filter(Boolean)
  }
  if (typeof raw === 'object') return Object.keys(raw)
  return []
}

const filteredTools = computed(() => {
  const q = filter.value.trim().toLowerCase()
  if (!q) return tools.value
  return tools.value.filter((tool) =>
    [tool?.name, tool?.description, tool?.category].some((field) =>
      String(field || '').toLowerCase().includes(q)
    )
  )
})

const toolViews = computed(() =>
  filteredTools.value.map((tool, index) => ({
    ...tool,
    key: tool?.name || `tool-${index}`,
    order: index,
    indexLabel: String(index + 1).padStart(2, '0'),
    paramLabels: extractParamLabels(tool)
  }))
)

async function load() {
  loading.value = true
  try {
    const list = await listTools()
    tools.value = Array.isArray(list) ? list : []
  } catch (e) {
    toast.err(apiErrorMessage(e, '加载工具失败'), {
      action: { label: '重试', onClick: load }
    })
  } finally {
    loading.value = false
  }
}

function clearFilter() {
  filter.value = ''
}

function openDetail(tool) {
  if (!tool) return
  detailTool.value = tool
  detailOpen.value = true
}

function closeDetail() {
  detailOpen.value = false
}

onMounted(load)
</script>

<template>
  <div class="page">
    <PageHeader
      kicker="TOOLS / CAPABILITY REGISTRY"
      title="工具"
      description="Agent 可调用的工具注册表；按名称、描述或类别过滤。"
    >
      <template #actions>
        <button type="button" class="btn" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '↻ 刷新' }}
        </button>
      </template>
    </PageHeader>

    <div class="toolbar card filter-toolbar">
      <div class="toolbar-group grow">
        <label class="sr-only" for="tool-filter">过滤工具</label>
        <input
          id="tool-filter"
          v-model="filter"
          class="input filter-input"
          placeholder="过滤名称 / 描述 / 类别…"
        />
        <button v-if="filter" type="button" class="btn btn-sm btn-ghost" @click="clearFilter">
          清除
        </button>
      </div>
      <span class="meta-tag">显示 {{ toolViews.length }} / {{ tools.length }}</span>
    </div>

    <EmptyState v-if="loading && !tools.length" tone="loading" title="正在加载工具…" />
    <EmptyState v-else-if="!tools.length" icon="∅" title="暂无工具" description="工具注册表为空。" />
    <EmptyState
      v-else-if="!toolViews.length"
      icon="⌕"
      title="无匹配工具"
      :description="`当前过滤「${filter}」没有匹配项。`"
    >
      <template #action>
        <button type="button" class="btn" @click="clearFilter">清除过滤</button>
      </template>
    </EmptyState>
    <div v-else class="tool-grid">
      <ToolCard
        v-for="t in toolViews"
        :key="t.key"
        :tool="t"
        :index="t.order"
        @view="openDetail"
        @show-all="openDetail"
      />
    </div>

    <AppModal
      :open="detailOpen"
      :title="detailTool?.name || '工具详情'"
      eyebrow="TOOL / CAPABILITY RECORD"
      size="lg"
      @close="closeDetail"
    >
      <div v-if="detailTool" class="tool-detail">
        <div class="tool-detail-tags">
          <span v-if="detailTool.category" class="badge badge-info">{{ detailTool.category }}</span>
          <span class="badge" :class="detailTool.isReadOnly ? 'badge-success' : 'badge-warning'">
            {{ detailTool.isReadOnly ? '只读' : '可写' }}
          </span>
          <span class="mono tool-detail-index">#{{ detailTool.indexLabel }}</span>
        </div>
        <CopyPill
          :value="detailTool.name"
          prefix="TOOL"
          copy-title="复制工具名称"
          :aria-label="`复制工具名称 ${detailTool.name}`"
          success-text="已复制工具名称"
        />
        <div v-if="detailTool.paramLabels?.length" class="tool-detail-params">
          <span class="tool-detail-label mono">PARAMS</span>
          <span v-for="p in detailTool.paramLabels" :key="p" class="meta-tag">param · {{ p }}</span>
        </div>
        <div class="tool-detail-desc">{{ detailTool.description || '（无描述）' }}</div>
      </div>
      <template #footer>
        <button type="button" class="btn" @click="closeDetail">关闭</button>
      </template>
    </AppModal>
  </div>
</template>

<style scoped>
.filter-toolbar {
  align-items: center;
  padding: 10px 12px;
}

.filter-toolbar .toolbar-group {
  align-items: center;
}

.filter-input {
  flex: 1 1 240px;
  width: auto;
  max-width: 100%;
}

.tool-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(300px, 1fr));
  gap: 11px;
}

.tool-detail {
  display: flex;
  flex-direction: column;
  gap: 11px;
  min-width: 0;
}

.tool-detail-tags {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.tool-detail-index {
  font-size: 10px;
  color: var(--text-faint);
}

.tool-detail-params {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.tool-detail-label {
  font-size: 9px;
  letter-spacing: .1em;
  color: var(--text-faint);
}

.tool-detail-desc {
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--panel-soft);
  color: var(--text);
  font-size: 13.5px;
  line-height: 1.75;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 56vh;
  overflow: auto;
  user-select: text;
}
</style>
