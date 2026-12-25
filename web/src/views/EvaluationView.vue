<script setup>
import { computed, onMounted, reactive, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import AppTabs from '@/components/ui/AppTabs.vue'
import ConfirmDialog from '@/components/ui/ConfirmDialog.vue'
import EvalLedgerHeader from '@/components/eval/EvalLedgerHeader.vue'
import EvalSuitePanel from '@/components/eval/EvalSuitePanel.vue'
import EvalSuiteDrawer from '@/components/eval/EvalSuiteDrawer.vue'
import EvalRunsPanel from '@/components/eval/EvalRunsPanel.vue'
import EvalRunDetail from '@/components/eval/EvalRunDetail.vue'
import EvalRunDialog from '@/components/eval/EvalRunDialog.vue'
import EvalCaseDraftDialog from '@/components/eval/EvalCaseDraftDialog.vue'
import EvalCanaryDialog from '@/components/eval/EvalCanaryDialog.vue'
import { deleteEvalCase, getEvalCanaryStatus, listEvalCases } from '@/api/client'
import { useEvalSuites } from '@/composables/useEvalSuites'
import { useEvalRuns } from '@/composables/useEvalRuns'
import { useEvalRunActions } from '@/composables/useEvalRunActions'
import { useToast } from '@/composables/useToast'
import { apiErrorMessage, shortId } from '@/utils/display'

const toast = useToast()
const router = useRouter()
const TABS = [
  { id: 'suites', index: '01', label: '评测套件', hint: 'SUITES' },
  { id: 'runs', index: '02', label: '运行记录', hint: 'RUN LEDGER' }
]

const activeTab = shallowRef('suites')
const runDialogOpen = shallowRef(false)
const runDialogSuiteId = shallowRef('')
const draftDialogOpen = shallowRef(false)
const draftInitialSource = shallowRef(null)
const draftMode = shallowRef('create')
const draftCustomCase = shallowRef(null)
const canaryDialogOpen = shallowRef(false)
const canaryStatus = shallowRef(null)
const caseDeleteConfirm = reactive({ open: false, suiteId: '', caseId: '', caseName: '', loading: false })

const {
  suites,
  loading: suitesLoading,
  error: suitesError,
  drawerOpen: suiteDrawerOpen,
  drawerLoading: suiteDrawerLoading,
  drawerError: suiteDrawerError,
  detail: suiteDetail,
  loadSuites,
  openSuite,
  retrySuiteDetail,
  closeSuiteDrawer
} = useEvalSuites()

const runsApi = useEvalRuns()
const {
  runs,
  runsLoading,
  runsLoadingMore,
  runsHasMore,
  runsError,
  pollError,
  selectedRunId,
  detail: runDetail,
  detailLoading,
  detailError,
  selectedBaselineId,
  baselineOptions,
  liveToken,
  anyActive,
  loadRuns,
  loadMoreRuns,
  openRun,
  backToRuns,
  refreshDetail,
  refreshAll: refreshRunViews,
  onBaselineChange
} = runsApi

const {
  actionConfirm,
  busyRunId,
  busyAction,
  selectedBusyAction,
  confirmConfig,
  confirmLoading,
  askAction,
  cancelConfirm,
  confirmAction,
  onDetailCancel,
  onDetailRescore,
  onDetailResume
} = useEvalRunActions(runsApi)

watch(pollError, (message) => {
  if (!message) return
  toast.warn(message, { action: { label: '重试', onClick: refreshAll } })
})

function isForbiddenMessage(message) {
  const text = String(message || '')
  return text.includes('仅评测专用用户') || text.includes('forbidden')
}

// If eval permissions are revoked mid-session, API calls return 403; leave /eval instead of showing data.
watch([suitesError, runsError, detailError], ([suitesMsg, runsMsg, detailMsg]) => {
  const message = suitesMsg || runsMsg || detailMsg
  if (!message || !isForbiddenMessage(message)) return
  toast.err(message)
  router.replace('/')
})

const headerRefreshing = computed(
  () => suitesLoading.value || runsLoading.value || detailLoading.value
)

async function refreshAll() {
  await Promise.all([loadSuites(), refreshRunViews()])
}

function openRunDialog(suiteId = '') {
  runDialogSuiteId.value = suiteId || ''
  runDialogOpen.value = true
}

function openRunDialogFromSuite(suite) {
  openRunDialog(suite?.id || '')
}

function runFromSuiteDrawer(suite) {
  const suiteId = suite?.id || ''
  closeSuiteDrawer()
  openRunDialog(suiteId)
}

function onRunCreated(run) {
  runDialogOpen.value = false
  const label = run?.name || '未命名运行'
  toast.ok(
    `已发起评测「${label}」${run?.id ? ` · ${shortId(run.id, 8)}` : ''}；异步执行中，页面将每 2 秒自动刷新。`
  )
  activeTab.value = 'runs'
  if (!run?.id) {
    loadRuns()
    return
  }
  if (!runs.value.some((item) => item.id === run.id)) {
    runs.value = [run, ...runs.value]
  }
  openRun(run.id)
  loadRuns({ quiet: true })
}

function openDraftDialog(source = {}) {
  const src = source && typeof source === 'object' ? source : {}
  const initial = {}
  if (src.trialId) initial.trialId = String(src.trialId)
  else if (src.traceId) initial.traceId = String(src.traceId)
  else if (src.sessionId) initial.sessionId = String(src.sessionId)
  draftInitialSource.value = Object.keys(initial).length ? initial : null
  draftMode.value = 'create'
  draftCustomCase.value = null
  draftDialogOpen.value = true
}

async function openEditCaseDialog(caseDef) {
  const suiteId = suiteDetail.value?.id || ''
  const caseId = caseDef?.id || ''
  if (!suiteId || !caseId) return
  let view = null
  try {
    const rows = await listEvalCases({ suiteId })
    if (Array.isArray(rows)) {
      view = rows.find((row) => String(row?.caseId || row?.case?.id || '') === String(caseId)) || null
    }
  } catch (error) {
    toast.warn(`读取自定义用例详情失败，将按套件快照编辑：${apiErrorMessage(error, '请求失败')}`)
  }
  if (!suiteDetail.value || suiteDetail.value.id !== suiteId) return
  draftInitialSource.value = null
  draftMode.value = 'edit'
  draftCustomCase.value = view || {
    suiteId,
    caseId,
    version: caseDef?.version,
    case: caseDef
  }
  draftDialogOpen.value = true
}

function closeDraftDialog() {
  draftDialogOpen.value = false
}

async function onCaseSaved(payload) {
  const suiteId = payload?.suiteId || ''
  await loadSuites()
  if (suiteDrawerOpen.value && suiteId && suiteDetail.value?.id === suiteId) {
    retrySuiteDetail()
  }
}

function askDeleteCase(caseDef) {
  const suiteId = suiteDetail.value?.id || ''
  const caseId = caseDef?.id || ''
  if (!suiteId || !caseId) return
  caseDeleteConfirm.suiteId = String(suiteId)
  caseDeleteConfirm.caseId = String(caseId)
  caseDeleteConfirm.caseName = caseDef?.name || ''
  caseDeleteConfirm.open = true
}

function cancelDeleteCase() {
  if (caseDeleteConfirm.loading) return
  caseDeleteConfirm.open = false
}

const deleteCaseConfig = computed(() => {
  const suiteId = caseDeleteConfirm.suiteId || '—'
  const caseId = caseDeleteConfirm.caseId || '—'
  const name = caseDeleteConfirm.caseName ? `（${caseDeleteConfirm.caseName}）` : ''
  return {
    title: '删除自定义用例',
    eyebrow: 'EVAL / DELETE CUSTOM CASE',
    message: `确认删除自定义用例 ${caseId}${name}？\n套件：${suiteId}\n仅删除数据库 eval_custom_case 中的自定义用例，不影响 YAML 套件用例；操作不可撤销。`,
    confirmText: '删除用例',
    danger: true
  }
})

async function confirmDeleteCase() {
  if (caseDeleteConfirm.loading) return
  const { suiteId, caseId } = caseDeleteConfirm
  if (!suiteId || !caseId) return
  caseDeleteConfirm.loading = true
  try {
    await deleteEvalCase(caseId, suiteId)
    toast.ok(`已删除自定义用例 ${caseId}（${suiteId}）`)
    caseDeleteConfirm.open = false
    await loadSuites()
    if (suiteDrawerOpen.value && suiteDetail.value?.id === suiteId) {
      retrySuiteDetail()
    }
  } catch (error) {
    const status = error?.response?.status
    toast.err(`删除自定义用例失败：${apiErrorMessage(error, '请求失败')}`)
    caseDeleteConfirm.open = false
    if (status === 404) {
      await loadSuites()
      if (suiteDrawerOpen.value && suiteDetail.value?.id === suiteId) {
        retrySuiteDetail()
      }
    }
  } finally {
    caseDeleteConfirm.loading = false
  }
}

async function loadCanaryStatus() {
  try {
    const result = await getEvalCanaryStatus()
    canaryStatus.value = result || null
  } catch (error) {
    // Non-blocking: header shows "CANARY · —"; the canary dialog owns loading/error/retry.
  }
}

function openCanaryDialog() {
  canaryDialogOpen.value = true
}

function closeCanaryDialog() {
  canaryDialogOpen.value = false
  loadCanaryStatus()
}

async function onCanaryRan() {
  await Promise.all([loadCanaryStatus(), loadRuns({ quiet: true })])
}

function onCanaryOpenRun(runId) {
  if (!runId) return
  canaryDialogOpen.value = false
  activeTab.value = 'runs'
  openRun(runId)
  loadRuns({ quiet: true })
  loadCanaryStatus()
}

onMounted(() => {
  loadSuites()
  loadRuns()
  loadCanaryStatus()
})
</script>

<template>
  <div class="page page-fill eval-page">
    <EvalLedgerHeader
      :suites="suites"
      :runs="runs"
      :has-more="runsHasMore"
      :any-active="anyActive"
      :refreshing="headerRefreshing"
      :canary="canaryStatus"
      @refresh="refreshAll"
      @create="openRunDialog('')"
      @draft="openDraftDialog({})"
      @canary="openCanaryDialog"
    />

    <AppTabs v-model="activeTab" :items="TABS" aria-label="评测工作区" class="eval-tabs" />

    <div class="tab-stage">
      <section
        v-show="activeTab === 'suites'"
        id="panel-suites"
        role="tabpanel"
        aria-labelledby="tab-suites"
        class="tab-panel"
      >
        <EvalSuitePanel
          :suites="suites"
          :loading="suitesLoading"
          :error="suitesError"
          @open="openSuite"
          @run="openRunDialogFromSuite"
          @retry="loadSuites()"
        />
      </section>

      <section
        v-show="activeTab === 'runs'"
        id="panel-runs"
        role="tabpanel"
        aria-labelledby="tab-runs"
        class="tab-panel"
      >
        <EvalRunDetail
          v-if="selectedRunId"
          :detail="runDetail"
          :loading="detailLoading"
          :error="detailError"
          :baseline-id="selectedBaselineId"
          :baseline-options="baselineOptions"
          :live-token="liveToken"
          :action-busy="selectedBusyAction"
          @back="backToRuns"
          @refresh="refreshDetail()"
          @retry="refreshDetail()"
          @cancel="onDetailCancel"
          @rescore="onDetailRescore"
          @resume="onDetailResume"
          @baseline-change="onBaselineChange"
          @draft-case="openDraftDialog"
        />

        <EvalRunsPanel
          v-else
          :runs="runs"
          :loading="runsLoading"
          :loading-more="runsLoadingMore"
          :has-more="runsHasMore"
          :error="runsError"
          :busy-id="busyRunId"
          :busy-action="busyAction"
          @open="openRun"
          @refresh="loadRuns()"
          @load-more="loadMoreRuns"
          @cancel="askAction('cancel', $event)"
          @rescore="askAction('rescore', $event)"
          @resume="askAction('resume', $event)"
          @create="openRunDialog('')"
        />
      </section>
    </div>

    <EvalSuiteDrawer
      :open="suiteDrawerOpen"
      :loading="suiteDrawerLoading"
      :error="suiteDrawerError"
      :suite="suiteDetail"
      @close="closeSuiteDrawer"
      @retry="retrySuiteDetail"
      @run="runFromSuiteDrawer"
      @edit-case="openEditCaseDialog"
      @delete-case="askDeleteCase"
    />

    <EvalRunDialog
      :open="runDialogOpen"
      :suites="suites"
      :initial-suite-id="runDialogSuiteId"
      @close="runDialogOpen = false"
      @created="onRunCreated"
    />

    <EvalCaseDraftDialog
      :open="draftDialogOpen"
      :initial-source="draftInitialSource"
      :suites="suites"
      :mode="draftMode"
      :custom-case="draftCustomCase"
      @close="closeDraftDialog"
      @saved="onCaseSaved"
    />

    <EvalCanaryDialog
      :open="canaryDialogOpen"
      @close="closeCanaryDialog"
      @open-run="onCanaryOpenRun"
      @ran="onCanaryRan"
    />

    <ConfirmDialog
      :open="actionConfirm.open"
      :title="confirmConfig.title"
      :eyebrow="confirmConfig.eyebrow"
      :message="confirmConfig.message"
      :confirm-text="confirmConfig.confirmText"
      :danger="confirmConfig.danger"
      :loading="confirmLoading"
      @confirm="confirmAction"
      @cancel="cancelConfirm"
    />

    <ConfirmDialog
      :open="caseDeleteConfirm.open"
      :title="deleteCaseConfig.title"
      :eyebrow="deleteCaseConfig.eyebrow"
      :message="deleteCaseConfig.message"
      :confirm-text="deleteCaseConfig.confirmText"
      :danger="deleteCaseConfig.danger"
      :loading="caseDeleteConfirm.loading"
      @confirm="confirmDeleteCase"
      @cancel="cancelDeleteCase"
    />
  </div>
</template>

<style scoped>
.eval-page {
  max-width: 1360px;
  gap: 9px;
}

.eval-tabs {
  flex-shrink: 0;
  width: fit-content;
  max-width: 100%;
  gap: 2px;
  padding: 3px;
  border-radius: var(--radius-sm);
}

.eval-tabs :deep(.tab) {
  padding: 5px 10px;
  gap: 7px;
}

.eval-tabs :deep(.tab-index) {
  width: 19px;
  height: 19px;
  font-size: 8.5px;
}

.eval-tabs :deep(.tab-label) {
  font-size: 12.5px;
}

.eval-tabs :deep(.tab-hint) {
  font-size: 7.5px;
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
  animation: eval-panel-in .28s var(--ease) both;
}

.tab-panel > * {
  flex: 1 1 auto;
  min-height: 0;
}

@keyframes eval-panel-in {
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
  .eval-tabs {
    width: 100%;
  }
}
</style>
