<script setup>
import { computed, onMounted, shallowRef, watch } from 'vue'
import AppTabs from '@/components/ui/AppTabs.vue'
import ConfirmDialog from '@/components/ui/ConfirmDialog.vue'
import EvalLedgerHeader from '@/components/eval/EvalLedgerHeader.vue'
import EvalSuitePanel from '@/components/eval/EvalSuitePanel.vue'
import EvalSuiteDrawer from '@/components/eval/EvalSuiteDrawer.vue'
import EvalRunsPanel from '@/components/eval/EvalRunsPanel.vue'
import EvalRunDetail from '@/components/eval/EvalRunDetail.vue'
import EvalRunDialog from '@/components/eval/EvalRunDialog.vue'
import { useEvalSuites } from '@/composables/useEvalSuites'
import { useEvalRuns } from '@/composables/useEvalRuns'
import { useEvalRunActions } from '@/composables/useEvalRunActions'
import { useToast } from '@/composables/useToast'
import { shortId } from '@/utils/display'

const toast = useToast()
const TABS = [
  { id: 'suites', index: '01', label: '评测套件', hint: 'SUITES' },
  { id: 'runs', index: '02', label: '运行记录', hint: 'RUN LEDGER' }
]

const activeTab = shallowRef('suites')
const runDialogOpen = shallowRef(false)
const runDialogSuiteId = shallowRef('')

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

onMounted(() => {
  loadSuites()
  loadRuns()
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
      @refresh="refreshAll"
      @create="openRunDialog('')"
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
    />

    <EvalRunDialog
      :open="runDialogOpen"
      :suites="suites"
      :initial-suite-id="runDialogSuiteId"
      @close="runDialogOpen = false"
      @created="onRunCreated"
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
