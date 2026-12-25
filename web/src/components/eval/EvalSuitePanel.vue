<script setup>
import { computed, watch } from 'vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import { riskBadgeClass, shortHash } from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  suites: { type: Array, default: () => [] },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' }
})

const emit = defineEmits(['open', 'run', 'retry'])

const toast = useToast()

watch(
  () => props.error,
  (message) => {
    if (!message) return
    toast.err(message, { action: { label: '重试', onClick: () => emit('retry') } })
  }
)

function stringList(value) {
  if (!Array.isArray(value)) return []
  return value.filter((item) => item != null && String(item).trim() !== '').map(String)
}

const cards = computed(() =>
  (Array.isArray(props.suites) ? props.suites : []).map((suite, index) => {
    const errors = stringList(suite?.errors)
    const categories = stringList(suite?.categories)
    const risks = stringList(suite?.risks)
    const hash = suite?.hash || ''
    const source = suite?.source || ''
    const customCount = Number(suite?.customCaseCount)
    return {
      raw: suite,
      key: suite?.id || `suite-${index}`,
      index: String(index + 1).padStart(2, '0'),
      name: suite?.name || suite?.id || '未命名套件',
      id: suite?.id || '—',
      version: suite?.version ?? '—',
      description: suite?.description || '（无描述）',
      caseCount: Number.isFinite(Number(suite?.caseCount)) ? Number(suite.caseCount) : 0,
      customCaseCount: Number.isFinite(customCount) && customCount > 0 ? customCount : 0,
      categories,
      risks,
      hash,
      hashShort: shortHash(hash, 12),
      hashTip: hash
        ? { ...glossaryTip('suite.hash'), text: `${glossaryText('suite.hash')}\n${hash}` }
        : null,
      source,
      sourceTip: source
        ? { ...glossaryTip('suite.source'), text: `${glossaryText('suite.source')}\n${source}` }
        : null,
      valid: suite?.valid === true,
      errors
    }
  })
)
</script>

<template>
  <section class="suite-panel" aria-labelledby="eval-suite-heading">
    <header class="suite-toolbar">
      <div class="toolbar-title">
        <h2 id="eval-suite-heading" class="toolbar-kicker mono">SUITE REGISTRY / ARCHIVE</h2>
        <AppTooltip v-bind="glossaryTip('overview.suites')">
          <span class="toolbar-count mono">{{ cards.length }} 份套件</span>
        </AppTooltip>
      </div>
      <div class="toolbar-group">
        <button type="button" class="btn btn-sm" :disabled="loading" @click="emit('retry')">
          {{ loading ? '刷新中…' : '↻ 刷新' }}
        </button>
      </div>
    </header>

    <div class="list-scroll">
      <EmptyState v-if="loading && !cards.length" tone="loading" title="正在调取套件档案…" />

      <EmptyState
        v-else-if="!cards.length"
        :tone="error ? 'error' : 'neutral'"
        :icon="error ? '!' : '∅'"
        :title="error ? '套件档案加载失败' : '尚未发现评测套件。'"
        :description="error ? error : '请确认后端 src/main/resources/eval/suites 或外部 suite-dir 已配置套件 YAML。'"
      >
        <template v-if="error" #action>
          <button type="button" class="btn btn-primary btn-sm" @click="emit('retry')">重试</button>
        </template>
      </EmptyState>

      <ul v-else class="suite-list" :class="{ 'is-loading': loading }">
        <li
          v-for="(card, i) in cards"
          :key="card.key"
          class="suite-card stagger-item"
          :class="{ 'is-invalid': !card.valid }"
          :style="{ '--i': i }"
        >
          <button type="button" class="suite-main" @click="emit('open', card.raw)">
            <span class="suite-index mono" aria-hidden="true">{{ card.index }}</span>
            <span class="suite-content">
              <span class="suite-top">
                <span class="suite-title serif">{{ card.name }}</span>
                <span class="badge" :class="card.valid ? 'badge-success' : 'badge-danger'">
                  <AppTooltip v-bind="glossaryTip('suite.valid')" :underline="false">
                    {{ card.valid ? 'VALID' : 'INVALID' }}
                  </AppTooltip>
                </span>
              </span>
              <span class="suite-id mono">
                {{ card.id }}@v{{ card.version }}
                <AppTooltip v-if="card.hashTip" v-bind="card.hashTip">
                  <span class="suite-hash">hash · {{ card.hashShort }}</span>
                </AppTooltip>
              </span>
              <span class="suite-desc">{{ card.description }}</span>
              <span class="suite-tags">
                <span class="meta-tag">
                  <AppTooltip v-bind="glossaryTip('suite.caseCount')">cases · {{ card.caseCount }}</AppTooltip>
                </span>
                <span v-if="card.customCaseCount > 0" class="meta-tag meta-tag-accent">
                  <AppTooltip v-bind="glossaryTip('suite.customCaseCount')">
                    自定义 +{{ card.customCaseCount }}
                  </AppTooltip>
                </span>
                <span v-for="cat in card.categories" :key="`cat-${cat}`" class="meta-tag meta-tag-accent">
                  <AppTooltip v-bind="glossaryTip('suite.category')">category · {{ cat }}</AppTooltip>
                </span>
                <span
                  v-for="risk in card.risks"
                  :key="`risk-${risk}`"
                  class="badge"
                  :class="riskBadgeClass(risk)"
                >
                  <AppTooltip v-bind="glossaryTip('suite.risk')" :underline="false">
                    risk · {{ risk }}
                  </AppTooltip>
                </span>
                <span v-if="card.sourceTip" class="meta-tag">
                  <AppTooltip v-bind="card.sourceTip">source · {{ card.source }}</AppTooltip>
                </span>
              </span>
              <span v-if="!card.valid && card.errors.length" class="suite-errors">
                <span v-for="(item, ei) in card.errors" :key="`err-${ei}`" class="suite-error-line mono">
                  ! {{ item }}
                </span>
              </span>
            </span>
          </button>
          <div class="suite-foot">
            <span class="suite-foot-note mono">
              {{ card.valid ? 'READY TO RUN' : 'START DISABLED · INVALID SUITE' }}
            </span>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="!card.valid"
              :title="!card.valid ? '套件校验失败，无法发起评测' : '以此套件发起评测'"
              @click="emit('run', card.raw)"
            >
              ＋ 发起评测
            </button>
          </div>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped>
.suite-panel {
  flex: 1 1 auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.suite-toolbar {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px 12px;
  flex-wrap: wrap;
  padding: 0 2px;
}

.toolbar-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.toolbar-kicker {
  margin: 0;
  font-size: 9px;
  font-weight: 600;
  letter-spacing: .15em;
  color: var(--accent);
}

.toolbar-count {
  font-size: 10px;
  color: var(--text-muted);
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

.suite-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 8px;
  transition: opacity .15s ease;
}

.suite-list.is-loading {
  opacity: .6;
}

.suite-card {
  display: flex;
  flex-direction: column;
  min-width: 0;
  border: 1px solid var(--border);
  border-left: 3px solid var(--primary);
  border-radius: var(--radius);
  background:
    linear-gradient(90deg, rgba(20, 26, 46, .028) 1px, transparent 1px) 0 0 / 22px 100%,
    var(--panel);
  box-shadow: var(--shadow-sm);
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.suite-card:hover {
  border-color: var(--accent-line);
  border-left-color: var(--accent);
  box-shadow: 0 8px 20px rgba(20, 26, 46, .08);
  transform: translateY(-1px);
}

.suite-card.is-invalid {
  border-left-color: var(--danger);
}

.suite-main {
  flex: 1;
  display: flex;
  align-items: flex-start;
  gap: 9px;
  width: 100%;
  padding: 9px 11px 8px;
  border: none;
  background: transparent;
  color: inherit;
  text-align: left;
  font: inherit;
}

.suite-index {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border: 1px solid var(--accent-line);
  border-radius: 50%;
  color: var(--accent);
  font-size: 9.5px;
}

.suite-content {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.suite-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.suite-title {
  font-size: 15px;
  font-weight: 600;
  line-height: 1.3;
  overflow-wrap: anywhere;
}

.suite-id {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 3px 10px;
  font-size: 10px;
  color: var(--text-muted);
}

.suite-hash {
  color: var(--text-faint);
}

.suite-desc {
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-muted);
  overflow-wrap: anywhere;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.suite-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.suite-errors {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 10.5px;
  line-height: 1.5;
  color: var(--danger);
  overflow-wrap: anywhere;
}

.suite-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px;
  border-top: 1px dashed var(--border-soft);
}

.suite-foot-note {
  font-size: 8.5px;
  letter-spacing: .08em;
  color: var(--text-faint);
}

@media (max-width: 720px) {
  .suite-list {
    grid-template-columns: 1fr;
  }
}
</style>
