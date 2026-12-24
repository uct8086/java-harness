<script setup>
import { reactive, shallowRef } from 'vue'
import PageHeader from '@/components/ui/PageHeader.vue'
import AppTabs from '@/components/ui/AppTabs.vue'
import KnowledgeDocumentsPanel from '@/components/knowledge/KnowledgeDocumentsPanel.vue'
import KnowledgeSearchPanel from '@/components/knowledge/KnowledgeSearchPanel.vue'
import KnowledgeWikiPanel from '@/components/knowledge/KnowledgeWikiPanel.vue'
import KnowledgeMigratorPanel from '@/components/knowledge/KnowledgeMigratorPanel.vue'

const TABS = [
  { id: 'documents', index: '01', label: '文档管理', hint: 'DOCUMENTS' },
  { id: 'search', index: '02', label: '检索', hint: 'HYBRID SEARCH' },
  { id: 'wiki', index: '03', label: 'LLM Wiki', hint: 'WIKI PAGES' },
  { id: 'migrate', index: '04', label: '旧数据迁移', hint: 'LEGACY MIGRATION' }
]

const activeTab = shallowRef('documents')
const documentsRefreshToken = shallowRef(0)
const wikiRefreshToken = shallowRef(0)
const stats = reactive({
  documents: 0,
  wiki: 0,
  collection: ''
})

function onDocumentsLoaded({ count, collection }) {
  stats.documents = count
  stats.collection = collection || ''
}

function onWikiLoaded({ count }) {
  stats.wiki = count
}

function onDocumentsMutated() {
  // Document ingest/delete/reindex can mark referencing wiki pages stale.
  wikiRefreshToken.value++
}

function onMigrated() {
  documentsRefreshToken.value++
  wikiRefreshToken.value++
}
</script>

<template>
  <div class="page page-fill knowledge-page">
    <PageHeader
      compact
      kicker="UCT8086 · KNOWLEDGE ARCHIVE / INDEX"
      title="知识库"
      description="MySQL 真相源 · 独立 pgvector 知识向量 · 混合检索 · LLM Wiki · 历史迁移"
    >
      <template #actions>
        <div class="stat-chips" aria-label="知识库概览">
          <span class="stat-chip" title="当前页文档数 · MySQL 文档真相源">
            <span class="stat-chip-index mono">01</span>
            <span class="stat-chip-label mono">DOCUMENTS</span>
            <strong class="stat-chip-value">{{ stats.documents }}</strong>
          </span>
          <span class="stat-chip" title="当前页 Wiki 页数 · LLM 预编译主题页">
            <span class="stat-chip-index mono">02</span>
            <span class="stat-chip-label mono">WIKI</span>
            <strong class="stat-chip-value">{{ stats.wiki }}</strong>
          </span>
          <span class="stat-chip" :title="`当前文档筛选集合：${stats.collection || '全部'}`">
            <span class="stat-chip-index mono">03</span>
            <span class="stat-chip-label mono">COLLECTION</span>
            <strong class="stat-chip-value">{{ stats.collection || '全部' }}</strong>
          </span>
        </div>
        <div class="stamp-chip mono" aria-label="Wiki 定时自动刷新已启用">
          <span class="stamp-dot" aria-hidden="true"></span>
          WIKI AUTO-REFRESH · ON
        </div>
      </template>
    </PageHeader>

    <AppTabs v-model="activeTab" :items="TABS" aria-label="知识库工作区" class="knowledge-tabs" />

    <div class="tab-stage">
      <section
        v-show="activeTab === 'documents'"
        id="panel-documents"
        role="tabpanel"
        aria-labelledby="tab-documents"
        class="tab-panel"
      >
        <KnowledgeDocumentsPanel
          :refresh-token="documentsRefreshToken"
          @loaded="onDocumentsLoaded"
          @mutated="onDocumentsMutated"
        />
      </section>

      <section
        v-show="activeTab === 'search'"
        id="panel-search"
        role="tabpanel"
        aria-labelledby="tab-search"
        class="tab-panel"
      >
        <KnowledgeSearchPanel />
      </section>

      <section
        v-show="activeTab === 'wiki'"
        id="panel-wiki"
        role="tabpanel"
        aria-labelledby="tab-wiki"
        class="tab-panel"
      >
        <KnowledgeWikiPanel :refresh-token="wikiRefreshToken" @loaded="onWikiLoaded" />
      </section>

      <section
        v-show="activeTab === 'migrate'"
        id="panel-migrate"
        role="tabpanel"
        aria-labelledby="tab-migrate"
        class="tab-panel"
      >
        <KnowledgeMigratorPanel @migrated="onMigrated" />
      </section>
    </div>
  </div>
</template>

<style scoped>
.knowledge-page {
  max-width: 1320px;
  gap: 12px;
}

.knowledge-tabs {
  position: sticky;
  top: 0;
  z-index: 5;
}

.stat-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
}

.tab-stage {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.tab-panel {
  flex: 1;
  min-height: 0;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  animation: panel-in .28s var(--ease) both;
}

.tab-panel > * {
  flex: 1 1 auto;
  min-height: 0;
}

@keyframes panel-in {
  from {
    opacity: 0;
    transform: translateY(4px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@media (max-width: 900px) {
  .knowledge-tabs {
    position: static;
  }
}
</style>
