<script setup>
import { computed, onMounted, ref, shallowRef } from 'vue'
import { listTools } from '@/api/client'
import { apiErrorMessage } from '@/utils/display'
import PageHeader from '@/components/ui/PageHeader.vue'
import EmptyState from '@/components/ui/EmptyState.vue'

const tools = ref([])
const loading = shallowRef(false)
const filter = shallowRef('')
const error = shallowRef('')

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
  error.value = ''
  try {
    const list = await listTools()
    tools.value = Array.isArray(list) ? list : []
  } catch (e) {
    error.value = apiErrorMessage(e, '加载工具失败')
  } finally {
    loading.value = false
  }
}

function clearFilter() {
  filter.value = ''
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

    <div v-if="error" class="notice notice-err" role="alert">
      <span>{{ error }}</span>
      <button type="button" class="btn btn-sm btn-ghost" @click="load">重试</button>
    </div>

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
      <article
        v-for="t in toolViews"
        :key="t.key"
        class="tool-card card stagger-item"
        :style="{ '--i': t.order }"
      >
        <div class="tool-top">
          <span class="tool-index mono">{{ t.indexLabel }}</span>
          <div class="tool-badges">
            <span v-if="t.category" class="badge badge-info">{{ t.category }}</span>
            <span class="badge" :class="t.isReadOnly ? 'badge-success' : 'badge-warning'">
              {{ t.isReadOnly ? '只读' : '可写' }}
            </span>
            <span v-for="p in t.paramLabels" :key="p" class="meta-tag">param · {{ p }}</span>
          </div>
        </div>
        <h2 class="tool-name mono">{{ t.name }}</h2>
        <p class="tool-desc">{{ t.description || '（无描述）' }}</p>
      </article>
    </div>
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
  gap: 12px;
}

.tool-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 13px 14px;
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.tool-card:hover {
  border-color: var(--accent-line);
  box-shadow: 0 8px 20px rgba(20, 26, 46, .08);
  transform: translateY(-1px);
}

.tool-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.tool-index {
  color: var(--accent);
  font-size: 10px;
  padding-top: 2px;
}

.tool-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  justify-content: flex-end;
}

.tool-name {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text);
  overflow-wrap: anywhere;
}

.tool-desc {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}
</style>
