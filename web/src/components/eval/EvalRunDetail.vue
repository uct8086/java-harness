<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import EvalVerdictBadge from './EvalVerdictBadge.vue'
import EvalMetricsGrid from './EvalMetricsGrid.vue'
import EvalGatePanel from './EvalGatePanel.vue'
import EvalSlicesTable from './EvalSlicesTable.vue'
import EvalBaselinePanel from './EvalBaselinePanel.vue'
import EvalCalibrationPanel from './EvalCalibrationPanel.vue'
import EvalTrialsTable from './EvalTrialsTable.vue'
import EvalTrialDrawer from './EvalTrialDrawer.vue'
import { listEvalTrials } from '@/api/client'
import { apiErrorMessage, shortId } from '@/utils/display'
import {
  formatDateTime,
  isActiveRunStatus,
  prettyJson,
  shortHash
} from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'
import { useToast } from '@/composables/useToast'

const TRIAL_PAGE_SIZE = 25

const props = defineProps({
  detail: { type: Object, default: null },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  baselineId: { type: String, default: '' },
  baselineOptions: { type: Array, default: () => [] },
  liveToken: { type: Number, default: 0 },
  actionBusy: { type: String, default: '' }
})

const emit = defineEmits(['back', 'refresh', 'retry', 'cancel', 'rescore', 'resume', 'baseline-change', 'draft-case'])

const toast = useToast()
const trials = ref([])
const trialsLoading = shallowRef(false)
const trialsLoadingMore = shallowRef(false)
const trialsHasMore = shallowRef(false)
const trialsError = shallowRef('')
const verdictFilter = shallowRef('')
const caseIdFilter = shallowRef('')
const trialDrawerOpen = shallowRef(false)
const selectedTrialId = shallowRef('')
const calibrationRefresh = ref(0)
let trialsSeq = 0

const run = computed(() => props.detail?.run || null)
const metrics = computed(() => props.detail?.metrics || null)
const gate = computed(() => props.detail?.gate || null)
const slices = computed(() => {
  const list = Array.isArray(props.detail?.slices) ? props.detail.slices : []
  if (list.length) return list
  return Array.isArray(metrics.value?.slices) ? metrics.value.slices : []
})
const manifestJson = computed(() => (props.detail?.manifest ? prettyJson(props.detail.manifest) : ''))
const baselineComparison = computed(() => props.detail?.baselineComparison || null)
const runStatus = computed(() => String(run.value?.status || '').toUpperCase())
const isCanaryRun = computed(() => /canary/i.test(String(run.value?.name || '')))
const isActive = computed(() => isActiveRunStatus(runStatus.value))
const canCancel = computed(() => isActiveRunStatus(runStatus.value))
const canRescore = computed(() => runStatus.value === 'COMPLETED' || runStatus.value === 'FAILED')
const canResume = computed(() => runStatus.value === 'FAILED' || runStatus.value === 'CANCELLED')
const calibrationToken = computed(() => Number(props.liveToken || 0) + calibrationRefresh.value)

const requestedBaselineTip = computed(() => {
  const id = run.value?.baselineRunId || ''
  return {
    ...glossaryTip('runDetail.baselineRunId'),
    text: `${glossaryText('runDetail.baselineRunId')}${id ? `\n${id}` : ''}`
  }
})
const suiteHashTip = computed(() => {
  const hash = run.value?.suiteHash || ''
  return {
    ...glossaryTip('runDetail.suiteHash'),
    text: `${glossaryText('runDetail.suiteHash')}${hash ? `\n${hash}` : ''}`
  }
})

watch(
  () => props.error,
  (message) => {
    if (message) {
      toast.err(message, { action: { label: '重试', onClick: () => emit('retry') } })
    }
  }
)

function trialQuery() {
  const params = {}
  if (verdictFilter.value) params.verdict = verdictFilter.value
  const caseId = caseIdFilter.value.trim()
  if (caseId) params.caseId = caseId
  return params
}

async function loadTrials({ mode = 'reset' } = {}) {
  const runId = run.value?.id
  if (!runId) return
  if (mode === 'more' && (trialsLoading.value || trialsLoadingMore.value || !trialsHasMore.value)) return
  const seq = ++trialsSeq
  if (mode === 'more') trialsLoadingMore.value = true
  else trialsLoading.value = true
  try {
    const base = trialQuery()
    let rows
    if (mode === 'more') {
      rows = await listEvalTrials(runId, {
        ...base,
        offset: trials.value.length,
        limit: TRIAL_PAGE_SIZE + 1
      })
    } else if (mode === 'refresh') {
      const loaded = trials.value.length
      const limit = Math.min(200, Math.max(loaded, TRIAL_PAGE_SIZE) + 1)
      rows = await listEvalTrials(runId, { ...base, offset: 0, limit })
    } else {
      rows = await listEvalTrials(runId, { ...base, offset: 0, limit: TRIAL_PAGE_SIZE + 1 })
    }
    if (seq !== trialsSeq) return
    const list = Array.isArray(rows) ? rows : []
    if (mode === 'more') {
      trials.value = trials.value.concat(list.slice(0, TRIAL_PAGE_SIZE))
      trialsHasMore.value = list.length > TRIAL_PAGE_SIZE
    } else if (mode === 'refresh') {
      const loaded = trials.value.length
      if (loaded === 0) {
        trialsHasMore.value = list.length > TRIAL_PAGE_SIZE
        trials.value = list.slice(0, TRIAL_PAGE_SIZE)
      } else if (list.length > loaded) {
        trialsHasMore.value = true
        trials.value = list.slice(0, loaded)
      } else {
        trialsHasMore.value = false
        trials.value = list
      }
    } else {
      trialsHasMore.value = list.length > TRIAL_PAGE_SIZE
      trials.value = list.slice(0, TRIAL_PAGE_SIZE)
    }
    trialsError.value = ''
  } catch (error) {
    if (seq !== trialsSeq) return
    trialsError.value = apiErrorMessage(error, '加载 trials 失败')
  } finally {
    if (mode === 'more') trialsLoadingMore.value = false
    else if (seq === trialsSeq) trialsLoading.value = false
  }
}

function refreshTrials() {
  if (!run.value?.id) return
  loadTrials({ mode: 'refresh' })
}

function loadMoreTrials() {
  loadTrials({ mode: 'more' })
}

function applyTrialFilter({ verdict, caseId }) {
  verdictFilter.value = verdict || ''
  caseIdFilter.value = caseId || ''
  loadTrials({ mode: 'reset' })
}

function openTrial(trial) {
  if (!trial?.id) return
  selectedTrialId.value = trial.id
  trialDrawerOpen.value = true
}

function closeTrial() {
  trialDrawerOpen.value = false
}

function onTrialDraftCase(trialOrId) {
  const id = typeof trialOrId === 'string' ? trialOrId : trialOrId?.id
  if (!id) return
  emit('draft-case', { trialId: id })
}

function onReviewSaved() {
  calibrationRefresh.value++
}

watch(
  () => run.value?.id,
  (id, previousId) => {
    if (!id || id === previousId) return
    verdictFilter.value = ''
    caseIdFilter.value = ''
    trials.value = []
    trialsHasMore.value = false
    trialsError.value = ''
    trialDrawerOpen.value = false
    selectedTrialId.value = ''
    loadTrials({ mode: 'reset' })
  },
  { immediate: true }
)

watch(
  () => props.liveToken,
  () => {
    if (!run.value?.id) return
    if (trialsLoading.value || trialsLoadingMore.value) return
    loadTrials({ mode: 'refresh' })
  }
)

onBeforeUnmount(() => {
  trialsSeq++
})
</script>

<template>
  <section class="run-detail" aria-label="运行详情">
    <header class="detail-head">
      <div class="detail-head-main">
        <div class="detail-title-row">
          <button type="button" class="btn btn-sm btn-ghost back-btn" @click="emit('back')">
            ← 返回运行列表
          </button>
          <h2 class="section-title serif detail-run-name">{{ run?.name || '运行详情' }}</h2>
          <EvalVerdictBadge v-if="run" kind="status" :value="run.status" />
          <EvalVerdictBadge v-if="run" kind="gate" :value="run.gatePassed ?? ''" />
          <span v-if="run && isCanaryRun" class="badge badge-accent">
            <AppTooltip v-bind="glossaryTip('run.canary')" :underline="false">CANARY</AppTooltip>
          </span>
        </div>
        <p v-if="run" class="detail-sub mono">
          <AppTooltip v-bind="glossaryTip('runDetail.runId')">
            <span>run · {{ shortId(run.id, 12) }}</span>
          </AppTooltip>
          <AppTooltip v-bind="glossaryTip('runDetail.suite')">
            <span>suite · {{ run.suiteId || '—' }}@v{{ run.suiteVersion ?? '—' }}</span>
          </AppTooltip>
          <AppTooltip v-bind="glossaryTip('runDetail.created')">
            <span>created · {{ formatDateTime(run.createdAt) }}</span>
          </AppTooltip>
        </p>
      </div>
      <div v-if="run" class="detail-actions">
        <AppTooltip v-bind="glossaryTip('runDetail.actionRefresh')" :focusable="false">
          <button
            type="button"
            class="btn btn-sm"
            :disabled="loading || !!actionBusy"
            @click="emit('refresh')"
          >
            {{ loading ? '刷新中…' : '↻ 刷新' }}
          </button>
        </AppTooltip>
        <AppTooltip v-if="canCancel" v-bind="glossaryTip('runDetail.actionCancel')" :focusable="false">
          <button
            type="button"
            class="btn btn-sm btn-danger"
            :disabled="!!actionBusy"
            @click="emit('cancel')"
          >
            {{ actionBusy === 'cancel' ? '取消中…' : '取消运行' }}
          </button>
        </AppTooltip>
        <AppTooltip v-if="canResume" v-bind="glossaryTip('runDetail.actionResume')" :focusable="false">
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="!!actionBusy"
            @click="emit('resume')"
          >
            {{ actionBusy === 'resume' ? '恢复中…' : '恢复运行' }}
          </button>
        </AppTooltip>
        <AppTooltip v-if="canRescore" v-bind="glossaryTip('runDetail.actionRescore')" :focusable="false">
          <button
            type="button"
            class="btn btn-sm"
            :disabled="!!actionBusy"
            @click="emit('rescore')"
          >
            {{ actionBusy === 'rescore' ? '重评中…' : '离线重评' }}
          </button>
        </AppTooltip>
      </div>
    </header>

    <div class="detail-scroll">
      <template v-if="detail && run">
        <div v-if="run.errorMessage" class="detail-alert" role="alert">
          <strong>运行错误 / 取消原因：</strong>{{ run.errorMessage }}
        </div>

        <div v-if="isActive" class="detail-active-note" role="status">
          <AppTooltip v-bind="glossaryTip('runDetail.activeNote')">
            运行中（{{ run.status }}）：metrics / gate 可能暂时为空，页面每 2 秒自动刷新详情与 trials。
          </AppTooltip>
        </div>

        <div v-if="run.note" class="run-note-block">
          <AppTooltip v-bind="glossaryTip('runDetail.note')">
            <span class="mono note-label">NOTE</span>
          </AppTooltip>
          <p class="run-note-text">{{ run.note }}</p>
        </div>

        <div class="run-meta-strip">
          <span class="meta-tag">
            <AppTooltip v-bind="glossaryTip('runDetail.epochs')">epochs · {{ run.epochs ?? '—' }}</AppTooltip>
          </span>
          <span class="meta-tag">
            <AppTooltip v-bind="glossaryTip('runDetail.plannedTrials')">
              plannedTrials · {{ run.plannedTrials ?? '—' }}
            </AppTooltip>
          </span>
          <span class="meta-tag">
            <AppTooltip v-bind="glossaryTip('runDetail.createdBy')">createdBy · {{ run.createdBy ?? '—' }}</AppTooltip>
          </span>
          <span class="meta-tag">
            <AppTooltip v-bind="glossaryTip('runDetail.startedAt')">
              started · {{ formatDateTime(run.startedAt) }}
            </AppTooltip>
          </span>
          <span class="meta-tag">
            <AppTooltip v-bind="glossaryTip('runDetail.finishedAt')">
              finished · {{ formatDateTime(run.finishedAt) }}
            </AppTooltip>
          </span>
          <span v-if="run.baselineRunId" class="meta-tag">
            requested baseline ·
            <AppTooltip v-bind="requestedBaselineTip">{{ shortId(run.baselineRunId, 10) }}</AppTooltip>
          </span>
          <span v-if="run.suiteHash" class="meta-tag">
            suite hash ·
            <AppTooltip v-bind="suiteHashTip">{{ shortHash(run.suiteHash, 14) }}</AppTooltip>
          </span>
        </div>

        <section class="detail-block" aria-labelledby="eval-run-metrics">
          <header class="block-head">
            <div class="block-heading">
              <p class="section-kicker mono">METRICS / RUN SUMMARY</p>
              <h3 id="eval-run-metrics" class="section-title block-title">指标总览</h3>
            </div>
            <span class="block-hint mono">
              <AppTooltip v-bind="glossaryTip('runDetail.metricsHint')">
                正确性 / 安全 / 成本 / 延迟分列 · 不合成总分
              </AppTooltip>
            </span>
          </header>
          <EvalMetricsGrid :metrics="metrics" />
        </section>

        <section class="detail-block" aria-labelledby="eval-run-gate">
          <header class="block-head">
            <div class="block-heading">
              <p class="section-kicker mono">GATE / DECISION</p>
              <h3 id="eval-run-gate" class="section-title block-title">门禁</h3>
            </div>
          </header>
          <EvalGatePanel :gate="gate" />
        </section>

        <EvalCalibrationPanel :run-id="run.id" :refresh-token="calibrationToken" />

        <section class="detail-block" aria-labelledby="eval-run-trials">
          <header class="block-head">
            <div class="block-heading">
              <p class="section-kicker mono">TRIALS / EVIDENCE LEDGER</p>
              <h3 id="eval-run-trials" class="section-title block-title">Trials</h3>
            </div>
            <span class="block-hint mono">
              <AppTooltip v-bind="glossaryTip('runDetail.trials')">点击行打开 Trial 详情抽屉</AppTooltip>
            </span>
          </header>
          <EvalTrialsTable
            :trials="trials"
            :loading="trialsLoading"
            :loading-more="trialsLoadingMore"
            :has-more="trialsHasMore"
            :error="trialsError"
            :verdict-filter="verdictFilter"
            :case-id-filter="caseIdFilter"
            @filter="applyTrialFilter"
            @load-more="loadMoreTrials"
            @refresh="refreshTrials"
            @open="openTrial"
            @draft-case="onTrialDraftCase"
          />
        </section>

        <details class="detail-block detail-collapse">
          <summary class="collapse-summary">
            <span class="section-kicker mono">SLICES / BREAKDOWN</span>
            <span class="section-title block-title">切片</span>
            <span class="block-hint mono">{{ slices.length }} 个切片 · 点击展开</span>
          </summary>
          <div class="collapse-body">
            <EvalSlicesTable :slices="slices" />
          </div>
        </details>

        <section class="detail-block" aria-labelledby="eval-run-baseline">
          <header class="block-head">
            <div class="block-heading">
              <p class="section-kicker mono">BASELINE / REGRESSION</p>
              <h3 id="eval-run-baseline" class="section-title block-title">基线对比</h3>
            </div>
          </header>
          <EvalBaselinePanel
            :comparison="baselineComparison"
            :baseline-id="baselineId"
            :baseline-options="baselineOptions"
            @baseline-change="emit('baseline-change', $event)"
          />
        </section>

        <details class="detail-block detail-collapse">
          <summary class="collapse-summary">
            <span class="section-kicker mono">MANIFEST / REPRODUCIBILITY</span>
            <span class="section-title block-title">运行清单</span>
            <span class="block-hint mono">
              <AppTooltip v-bind="glossaryTip('runDetail.manifest')">
                Run Manifest JSON（后端已脱敏的配置快照）
              </AppTooltip>
            </span>
          </summary>
          <div class="collapse-body">
            <pre v-if="manifestJson" class="code-block manifest-json">{{ manifestJson }}</pre>
            <p v-else class="muted small">无 manifest 数据。</p>
          </div>
        </details>

        <EvalTrialDrawer
          :open="trialDrawerOpen"
          :trial-id="selectedTrialId"
          @close="closeTrial"
          @draft-case="onTrialDraftCase"
          @review-saved="onReviewSaved"
        />
      </template>

      <EmptyState v-else-if="loading" tone="loading" title="正在加载运行详情…" />

      <EmptyState
        v-else-if="error"
        tone="error"
        icon="!"
        title="运行详情加载失败"
        :description="error"
      >
        <template #action>
          <button type="button" class="btn btn-primary btn-sm" @click="emit('retry')">重试</button>
          <button type="button" class="btn btn-sm" @click="emit('back')">← 返回运行列表</button>
        </template>
      </EmptyState>

      <EmptyState v-else icon="∅" title="未找到运行详情。" />
    </div>
  </section>
</template>

<style scoped>
.run-detail {
  flex: 1 1 auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.detail-head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px 12px;
  flex-wrap: wrap;
  padding: 6px 10px;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius);
  background:
    linear-gradient(90deg, rgba(20, 26, 46, .026) 1px, transparent 1px) 0 0 / 22px 100%,
    rgba(255, 253, 248, .72);
}

.detail-head-main {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.detail-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px 7px;
}

.back-btn {
  margin-left: -4px;
  color: var(--text-muted);
}

.detail-run-name {
  font-size: 18px;
  line-height: 1.2;
  overflow-wrap: anywhere;
}

.detail-sub {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 2px 12px;
  font-size: 9.5px;
  color: var(--text-muted);
}

.detail-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
}

.detail-alert {
  padding: 8px 10px;
  border: 1px solid var(--danger-line);
  border-radius: var(--radius-sm);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.detail-active-note {
  padding: 7px 10px;
  border: 1px solid var(--primary-line);
  border-radius: var(--radius-sm);
  background: var(--primary-soft);
  color: var(--primary);
  font-size: 12px;
  line-height: 1.55;
}

.detail-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  padding-right: 4px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.run-note-block {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 7px 9px;
  border-left: 3px solid var(--accent);
  border-radius: 0 8px 8px 0;
  background: rgba(251, 239, 217, .6);
}

.note-label {
  flex-shrink: 0;
  padding-top: 1px;
  font-size: 9px;
  letter-spacing: .1em;
  color: var(--accent);
}

.run-note-text {
  flex: 1;
  min-width: 0;
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.run-meta-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.detail-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px 9px;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius);
  background: rgba(248, 243, 232, .38);
}

.detail-collapse {
  display: block;
  padding: 0;
}

.collapse-summary {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 10px;
  cursor: pointer;
  list-style: none;
}

.collapse-summary::-webkit-details-marker {
  display: none;
}

.collapse-summary::before {
  content: "▸";
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--accent);
}

.detail-collapse[open] .collapse-summary::before {
  content: "▾";
}

.detail-collapse[open] .collapse-summary {
  border-bottom: 1px dashed var(--border-soft);
}

.collapse-body {
  padding: 8px 10px 9px;
}

.block-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 5px 10px;
  flex-wrap: wrap;
}

.block-heading {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.block-title {
  font-size: 16px;
}

.block-hint {
  font-size: 9px;
  letter-spacing: .04em;
  color: var(--text-faint);
}

.manifest-json {
  max-height: 380px;
}
</style>
