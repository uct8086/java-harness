<script setup>
import { computed, shallowRef } from 'vue'
import { formatScore, normalizeCitations, shortId } from '@/utils/display'

const props = defineProps({
  citations: { type: Array, default: () => [] }
})

const COLLAPSED_LIMIT = 3
const expanded = shallowRef(false)

const list = computed(() => normalizeCitations(props.citations).filter(Boolean))
const visible = computed(() =>
  expanded.value ? list.value : list.value.slice(0, COLLAPSED_LIMIT)
)
const hiddenCount = computed(() => Math.max(0, list.value.length - COLLAPSED_LIMIT))

function isWiki(citation) {
  return !!citation?.wikiId
}

function citationTitle(citation) {
  return citation?.title || (isWiki(citation) ? 'Wiki 主题页' : '未命名来源')
}

function citationKind(citation) {
  return isWiki(citation) ? 'WIKI' : 'CHUNK'
}

function refsOf(citation) {
  return Array.isArray(citation?.sourceRefs) ? citation.sourceRefs : []
}
</script>

<template>
  <section v-if="list.length" class="citations" aria-label="参考来源">
    <header class="citations-head">
      <div class="citations-heading">
        <span class="citations-kicker mono">REFERENCES</span>
        <h3 class="citations-title">
          参考来源
          <span class="citations-count mono">{{ list.length }}</span>
        </h3>
      </div>
      <button
        v-if="list.length > COLLAPSED_LIMIT"
        type="button"
        class="btn btn-sm toggle-btn"
        :aria-expanded="expanded"
        @click="expanded = !expanded"
      >
        {{ expanded ? '收起' : `展开全部 ${list.length} 条` }}
      </button>
    </header>

    <ol class="citation-list">
      <li
        v-for="(citation, index) in visible"
        :key="(citation.chunkId || citation.wikiId || citation.documentId || 'cite') + '-' + index"
        class="citation-card stagger-item"
        :style="{ '--i': index }"
      >
        <div class="citation-rail">
          <span class="citation-num mono">[{{ citation.citationIndex ?? index + 1 }}]</span>
          <span class="citation-kind mono">{{ citationKind(citation) }}</span>
        </div>
        <div class="citation-body">
          <div class="citation-top">
            <strong class="citation-name" :title="citationTitle(citation)">{{ citationTitle(citation) }}</strong>
            <span class="meta-tag">score {{ formatScore(citation.score) }}</span>
          </div>
          <div class="citation-meta">
            <span v-if="citation.sectionPath" class="meta-tag" :title="citation.sectionPath">
              § {{ citation.sectionPath }}
            </span>
            <span v-if="citation.collection" class="meta-tag">collection · {{ citation.collection }}</span>
            <span v-if="citation.documentId" class="meta-tag" :title="citation.documentId">
              doc · {{ shortId(citation.documentId) }}
            </span>
            <span v-if="citation.chunkId" class="meta-tag" :title="citation.chunkId">
              chunk · {{ shortId(citation.chunkId) }}
            </span>
            <span v-if="citation.wikiId" class="meta-tag" :title="citation.wikiId">
              wiki · {{ shortId(citation.wikiId) }}
            </span>
          </div>

          <details v-if="isWiki(citation) && refsOf(citation).length" class="citation-refs">
            <summary>sourceRefs · {{ refsOf(citation).length }} 条来源（展开查看）</summary>
            <ul class="ref-list">
              <li
                v-for="(ref, refIndex) in refsOf(citation)"
                :key="(ref.chunkId || ref.documentId || 'ref') + '-' + refIndex"
                class="ref-item"
              >
                <span class="ref-index mono">[{{ ref.citationIndex ?? refIndex + 1 }}]</span>
                <div class="ref-body">
                  <span class="ref-title" :title="ref.title">{{ ref.title || '未命名来源' }}</span>
                  <div class="ref-meta">
                    <span v-if="ref.sectionPath" class="meta-tag" :title="ref.sectionPath">
                      § {{ ref.sectionPath }}
                    </span>
                    <span v-if="ref.collection" class="meta-tag">collection · {{ ref.collection }}</span>
                    <span v-if="ref.documentId" class="meta-tag" :title="ref.documentId">
                      doc · {{ shortId(ref.documentId) }}
                    </span>
                    <span v-if="ref.chunkId" class="meta-tag" :title="ref.chunkId">
                      chunk · {{ shortId(ref.chunkId) }}
                    </span>
                  </div>
                </div>
              </li>
            </ul>
          </details>
        </div>
      </li>
    </ol>

    <button
      v-if="list.length > COLLAPSED_LIMIT && !expanded"
      type="button"
      class="btn btn-sm more-btn"
      @click="expanded = true"
    >
      还有 {{ hiddenCount }} 条来源未显示 · 展开全部
    </button>
  </section>
</template>

<style scoped>
.citations {
  margin-top: 10px;
  padding: 12px 13px;
  border: 1px solid var(--border);
  border-radius: 11px;
  background:
    radial-gradient(rgba(20, 26, 46, .07) 0.6px, transparent 0.6px) 0 0 / 15px 15px,
    linear-gradient(180deg, rgba(255, 253, 248, .96), rgba(248, 243, 232, .9));
  max-width: 100%;
}

.citations-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 9px;
}

.citations-heading {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
}

.citations-kicker {
  font-size: 9px;
  letter-spacing: .16em;
  color: var(--accent);
}

.citations-title {
  margin: 0;
  font-family: var(--font-serif);
  font-size: 14px;
  font-weight: 600;
  color: var(--text);
}

.citations-count {
  display: inline-grid;
  place-items: center;
  min-width: 20px;
  height: 18px;
  padding: 0 5px;
  margin-left: 3px;
  border-radius: var(--radius-pill);
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 10px;
}

.toggle-btn {
  border-radius: var(--radius-pill);
}

.citation-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.citation-card {
  display: flex;
  gap: 9px;
  padding: 8px 9px;
  border: 1px solid var(--border-soft);
  border-radius: 8px;
  background: rgba(255, 253, 248, .84);
  transition: border-color .15s ease, box-shadow .15s ease;
}

.citation-card:hover {
  border-color: var(--accent-line);
  box-shadow: 0 6px 14px rgba(20, 26, 46, .07);
}

.citation-rail {
  flex-shrink: 0;
  width: 42px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  padding-right: 7px;
  border-right: 1px dashed var(--border);
}

.citation-num {
  color: var(--accent);
  font-size: 11px;
  font-weight: 700;
}

.citation-kind {
  font-size: 8px;
  letter-spacing: .08em;
  color: var(--text-muted);
}

.citation-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.citation-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.citation-name {
  font-family: var(--font-serif);
  font-size: 13.5px;
  line-height: 1.35;
  font-weight: 600;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}

.citation-meta,
.ref-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.citation-refs {
  font-size: 11px;
  color: var(--text-muted);
}

.citation-refs summary {
  cursor: pointer;
  font-weight: 600;
  padding: 2px 0;
}

.ref-list {
  list-style: none;
  margin: 5px 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.ref-item {
  display: flex;
  gap: 7px;
  padding: 6px 7px;
  border: 1px dashed var(--border);
  border-radius: 6px;
  background: rgba(255, 253, 248, .64);
}

.ref-index {
  flex-shrink: 0;
  color: var(--accent);
  font-size: 10px;
  font-weight: 700;
}

.ref-body {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.ref-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text);
  overflow-wrap: anywhere;
}

.more-btn {
  display: block;
  margin: 9px auto 0;
}

@media (max-width: 640px) {
  .citations {
    padding: 10px;
  }

  .citation-card {
    flex-direction: column;
    gap: 6px;
  }

  .citation-rail {
    width: auto;
    flex-direction: row;
    align-items: center;
    justify-content: flex-start;
    gap: 8px;
    padding: 0 0 6px;
    border-right: none;
    border-bottom: 1px dashed var(--border);
  }
}
</style>
