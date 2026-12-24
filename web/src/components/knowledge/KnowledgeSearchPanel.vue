<script setup>
import { computed, reactive, ref, shallowRef } from 'vue'
import { searchKnowledge } from '@/api/client'
import { apiErrorMessage, formatScore, shortId, truncateText } from '@/utils/display'
import EmptyState from '@/components/ui/EmptyState.vue'
import { useToast } from '@/composables/useToast'

const toast = useToast()
const TOP_K_OPTIONS = [3, 5, 10, 20]
const SNIPPET_LIMIT = 420

const query = shallowRef('')
const topK = shallowRef(5)
const collection = shallowRef('')
const searching = shallowRef(false)
const searched = shallowRef(false)
const results = ref([])
const error = shallowRef('')
const expandedKeys = reactive(new Set())

const canSearch = computed(() => query.value.trim().length > 0 && !searching.value)

const resultViews = computed(() =>
  results.value.map((result, index) => {
    const content = result?.content || ''
    const metadata = result?.metadata && typeof result.metadata === 'object' ? result.metadata : {}
    const metadataKeys = Object.keys(metadata)
    const expanded = expandedKeys.has(index)
    const chunkId = result?.chunkId || metadata.chunkId || ''
    return {
      key: `${chunkId || 'result'}-${index}`,
      index,
      citationLabel: `[${result?.citationId ?? metadata.citationId ?? index + 1}]`,
      indexLabel: `R-${String(index + 1).padStart(2, '0')}`,
      title: result?.title || metadata.title || '未命名片段',
      sectionPath: result?.sectionPath || metadata.sectionPath || '',
      collection: result?.collection || metadata.collection || '',
      score: formatScore(result?.score ?? metadata.score),
      documentId: result?.documentId || metadata.documentId || '',
      chunkId,
      content,
      displayContent: expanded ? content : truncateText(content, SNIPPET_LIMIT),
      isLong: content.length > SNIPPET_LIMIT,
      expanded,
      metadataEntries: metadataKeys.map((key) => ({ key, value: metadata[key] })),
      hasMetadata: metadataKeys.length > 0
    }
  })
)

function toggleExpand(index) {
  if (expandedKeys.has(index)) expandedKeys.delete(index)
  else expandedKeys.add(index)
}

async function search() {
  if (!canSearch.value) return
  searching.value = true
  error.value = ''
  searched.value = true
  expandedKeys.clear()
  try {
    const list = await searchKnowledge(query.value.trim(), Number(topK.value), {
      collection: collection.value.trim() || undefined
    })
    results.value = Array.isArray(list) ? list : []
  } catch (e) {
    results.value = []
    const message = apiErrorMessage(e, '检索失败')
    error.value = message
    toast.err(message, { action: { label: '重试', onClick: search } })
  } finally {
    searching.value = false
  }
}

function reset() {
  query.value = ''
  collection.value = ''
  results.value = []
  searched.value = false
  error.value = ''
  expandedKeys.clear()
}
</script>

<template>
  <div class="search-panel">
    <form class="search-card card" @submit.prevent="search">
      <div class="search-head">
        <div class="section-heading">
          <p class="section-kicker mono">RETRIEVAL / HYBRID RRF</p>
          <h2 class="section-title">检索知识片段</h2>
        </div>
        <span class="meta-tag">vector + fulltext</span>
      </div>
      <p class="search-lead">
        向量召回与 MySQL FULLTEXT/LIKE 稀疏召回经 RRF 融合（可叠加 LLM 精排），结果按可见性/状态过滤。
      </p>
      <div class="query-row">
        <div class="field query-field">
          <label class="label" for="search-query">查询语句</label>
          <input
            id="search-query"
            v-model="query"
            class="input"
            placeholder="用自然语言描述你想找的知识…"
            :disabled="searching"
          />
        </div>
        <div class="field topk-field">
          <label class="label" for="search-topk">topK</label>
          <select id="search-topk" v-model.number="topK" class="select" :disabled="searching">
            <option v-for="k in TOP_K_OPTIONS" :key="k" :value="k">{{ k }}</option>
          </select>
        </div>
        <div class="field collection-field">
          <label class="label" for="search-collection">Collection（可选）</label>
          <input
            id="search-collection"
            v-model="collection"
            class="input"
            placeholder="全部"
            :disabled="searching"
          />
        </div>
        <button type="submit" class="btn btn-primary" :disabled="!canSearch">
          {{ searching ? '检索中…' : '检索 →' }}
        </button>
        <button
          v-if="searched || query"
          type="button"
          class="btn btn-ghost"
          :disabled="searching"
          @click="reset"
        >
          重置
        </button>
      </div>
    </form>

    <div class="results-scroll">
      <EmptyState v-if="searching" tone="loading" title="正在融合召回结果…" />

      <EmptyState
        v-else-if="error"
        tone="error"
        icon="!"
        title="检索失败"
        :description="error"
      >
        <template #action>
          <button type="button" class="btn btn-primary btn-sm" @click="search">重试</button>
        </template>
      </EmptyState>

      <EmptyState
        v-else-if="searched && !resultViews.length && !error"
        icon="∅"
        title="没有命中可检索的知识片段。"
        description="尝试更短的关键词、放宽 Collection 过滤，或确认文档 status 为 active。"
      />

      <ol v-else-if="resultViews.length" class="result-list">
        <li
          v-for="r in resultViews"
          :key="r.key"
          class="result-card stagger-item"
          :style="{ '--i': r.index }"
        >
          <div class="result-rail">
            <span class="citation-number mono">{{ r.citationLabel }}</span>
            <span class="result-index mono">{{ r.indexLabel }}</span>
          </div>
          <div class="result-body">
            <header class="result-head">
              <h3 class="result-title" :title="r.title">{{ r.title }}</h3>
              <span class="meta-tag">score {{ r.score }}</span>
            </header>
            <div class="result-tags">
              <span v-if="r.sectionPath" class="meta-tag" :title="r.sectionPath">§ {{ r.sectionPath }}</span>
              <span v-if="r.collection" class="meta-tag">collection · {{ r.collection }}</span>
              <span v-if="r.documentId" class="meta-tag" :title="r.documentId">
                doc · {{ shortId(r.documentId) }}
              </span>
              <span v-if="r.chunkId" class="meta-tag" :title="r.chunkId">
                chunk · {{ shortId(r.chunkId) }}
              </span>
            </div>
            <pre class="code-block result-content">{{ r.displayContent }}</pre>
            <button
              v-if="r.isLong"
              type="button"
              class="link-btn"
              :aria-expanded="r.expanded"
              @click="toggleExpand(r.index)"
            >
              {{ r.expanded ? '收起内容' : `展开全文（${r.content.length} 字符）` }}
            </button>
            <details v-if="r.hasMetadata" class="metadata-details">
              <summary>metadata · {{ r.metadataEntries.length }} 项</summary>
              <dl class="metadata-list">
                <template v-for="entry in r.metadataEntries" :key="entry.key">
                  <dt>{{ entry.key }}</dt>
                  <dd class="mono">{{ entry.value }}</dd>
                </template>
              </dl>
            </details>
          </div>
        </li>
      </ol>

      <EmptyState
        v-else
        icon="⌕"
        title="输入查询语句开始检索。"
        description="结果会保留旧版 content/metadata 并附带 title、sectionPath、collection、score 与 citationId。"
      />
    </div>
  </div>
</template>

<style scoped>
.search-panel {
  flex: 1 1 auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.search-card {
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px 16px;
}

.search-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.section-heading {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.search-lead {
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-muted);
}

.query-row {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  flex-wrap: wrap;
}

.query-field {
  flex: 1 1 240px;
}

.topk-field {
  width: 88px;
  flex: 0 0 auto;
}

.collection-field {
  width: 190px;
  flex: 0 0 auto;
}

.results-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding-right: 4px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.results-scroll .state-block {
  margin-block: auto;
}

.result-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.result-card {
  display: flex;
  gap: 13px;
  padding: 13px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--panel);
  box-shadow: var(--shadow-sm);
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.result-card:hover {
  border-color: var(--accent-line);
  box-shadow: 0 8px 20px rgba(20, 26, 46, .08);
  transform: translateY(-1px);
}

.result-rail {
  flex-shrink: 0;
  width: 54px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding-top: 2px;
  border-right: 1px dashed var(--border);
}

.citation-number {
  display: inline-grid;
  place-items: center;
  min-width: 36px;
  padding: 3px 5px;
  border: 1px solid var(--accent-line);
  border-radius: 6px;
  color: var(--accent);
  font-size: 12px;
  font-weight: 700;
}

.result-index {
  font-size: 9.5px;
  letter-spacing: .08em;
  color: var(--text-muted);
}

.result-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.result-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}

.result-title {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 16px;
  line-height: 1.35;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.result-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.result-content {
  max-height: 300px;
}

.link-btn {
  align-self: flex-start;
  border: none;
  background: none;
  color: var(--accent);
  font-size: 12px;
  font-weight: 600;
  padding: 2px 0;
  text-decoration: underline;
  text-underline-offset: 3px;
}

.metadata-details {
  font-size: 11.5px;
  color: var(--text-muted);
}

.metadata-details summary {
  cursor: pointer;
  font-weight: 600;
}

.metadata-list {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  gap: 4px 10px;
  margin: 8px 0 0;
  padding: 8px 10px;
  border: 1px dashed var(--border);
  border-radius: 8px;
}

.metadata-list dt {
  color: var(--accent);
  overflow-wrap: anywhere;
}

.metadata-list dd {
  margin: 0;
  overflow-wrap: anywhere;
}

@media (max-width: 620px) {
  .collection-field,
  .topk-field {
    width: 100%;
  }

  .result-card {
    flex-direction: column;
    gap: 10px;
  }

  .result-rail {
    width: auto;
    flex-direction: row;
    align-items: center;
    border-right: none;
    border-bottom: 1px dashed var(--border);
    padding: 0 0 8px;
  }
}
</style>
