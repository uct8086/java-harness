import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { getEvalRun, listEvalRuns } from '@/api/client'
import { useEvalPolling } from '@/composables/useEvalPolling'
import { apiErrorMessage, shortId } from '@/utils/display'
import { formatDateTime, formatPercent, isActiveRunStatus } from '@/utils/evalFormat'

const RUN_PAGE_SIZE = 20
const BASELINE_LIMIT = 200

// Evaluation run ledger + selected run detail + baseline selection + polling.
export function useEvalRuns() {
  const runs = ref([])
  const runsLoading = shallowRef(false)
  const runsLoadingMore = shallowRef(false)
  const runsHasMore = shallowRef(false)
  const runsError = shallowRef('')
  const pollError = shallowRef('')
  let runsSeq = 0
  let runsPollInFlight = false

  const selectedRunId = shallowRef('')
  const detail = ref(null)
  const detailLoading = shallowRef(false)
  const detailError = shallowRef('')
  const selectedBaselineId = shallowRef('')
  const baselineRuns = ref([])
  const liveToken = shallowRef(0)
  let detailSeq = 0
  let detailPollInFlight = false

  const anyActive = computed(
    () =>
      runs.value.some((run) => isActiveRunStatus(run?.status)) ||
      isActiveRunStatus(detail.value?.run?.status)
  )

  const baselineOptions = computed(() => {
    const current = detail.value?.run
    if (!current) return []
    const source = baselineRuns.value.length ? baselineRuns.value : runs.value
    return source
      .filter(
        (run) =>
          run &&
          run.id &&
          run.id !== current.id &&
          run.suiteId === current.suiteId &&
          String(run.status || '').toUpperCase() === 'COMPLETED'
      )
      .map((run) => ({
        id: run.id,
        label: `${run.name || '未命名运行'} · ${shortId(run.id, 8)} · pass@1 ${formatPercent(run.passAt1)} · ${formatDateTime(run.createdAt)}`
      }))
  })

  async function loadRuns({ quiet = false } = {}) {
    const seq = ++runsSeq
    if (!quiet) runsLoading.value = true
    try {
      const rows = await listEvalRuns({ offset: 0, limit: RUN_PAGE_SIZE + 1 })
      if (seq !== runsSeq) return
      const list = Array.isArray(rows) ? rows : []
      runsHasMore.value = list.length > RUN_PAGE_SIZE
      runs.value = list.slice(0, RUN_PAGE_SIZE)
      runsError.value = ''
      pollError.value = ''
    } catch (cause) {
      if (seq !== runsSeq) return
      const message = apiErrorMessage(cause, '加载运行记录失败')
      if (quiet && runs.value.length) pollError.value = message
      else runsError.value = message
    } finally {
      if (seq === runsSeq) runsLoading.value = false
    }
  }

  async function loadMoreRuns() {
    if (runsLoading.value || runsLoadingMore.value || !runsHasMore.value) return
    const seq = ++runsSeq
    runsLoadingMore.value = true
    try {
      const rows = await listEvalRuns({ offset: runs.value.length, limit: RUN_PAGE_SIZE + 1 })
      if (seq !== runsSeq) return
      const list = Array.isArray(rows) ? rows : []
      runs.value = runs.value.concat(list.slice(0, RUN_PAGE_SIZE))
      runsHasMore.value = list.length > RUN_PAGE_SIZE
      runsError.value = ''
      pollError.value = ''
    } catch (cause) {
      if (seq !== runsSeq) return
      pollError.value = apiErrorMessage(cause, '加载更多运行记录失败')
    } finally {
      runsLoadingMore.value = false
    }
  }

  async function refreshRunsSilent() {
    if (runsPollInFlight || runsLoading.value || runsLoadingMore.value) return
    runsPollInFlight = true
    const seq = runsSeq
    try {
      const loaded = runs.value.length
      const limit = Math.min(200, Math.max(loaded, RUN_PAGE_SIZE) + 1)
      const rows = await listEvalRuns({ offset: 0, limit })
      if (seq !== runsSeq) return
      const list = Array.isArray(rows) ? rows : []
      if (loaded === 0) {
        runsHasMore.value = list.length > RUN_PAGE_SIZE
        runs.value = list.slice(0, RUN_PAGE_SIZE)
      } else if (list.length > loaded) {
        runsHasMore.value = true
        runs.value = list.slice(0, loaded)
      } else {
        runsHasMore.value = false
        runs.value = list
      }
      runsError.value = ''
      pollError.value = ''
    } catch (cause) {
      pollError.value = apiErrorMessage(cause, '自动刷新运行列表失败')
    } finally {
      runsPollInFlight = false
    }
  }

  async function loadBaselineRuns() {
    try {
      const rows = await listEvalRuns({ offset: 0, limit: BASELINE_LIMIT })
      baselineRuns.value = Array.isArray(rows) ? rows : []
    } catch (cause) {
      baselineRuns.value = []
    }
  }

  async function refreshDetail({ silent = false } = {}) {
    const id = selectedRunId.value
    if (!id) return false
    const seq = ++detailSeq
    if (!silent) detailLoading.value = true
    try {
      const params = {}
      const baseline = selectedBaselineId.value.trim()
      if (baseline) params.baseline = baseline
      const result = await getEvalRun(id, params)
      if (seq !== detailSeq || selectedRunId.value !== id) return false
      detail.value = result
      detailError.value = ''
      liveToken.value++
      return true
    } catch (cause) {
      if (seq !== detailSeq || selectedRunId.value !== id) return false
      detailError.value = apiErrorMessage(cause, '加载运行详情失败')
      return false
    } finally {
      if (seq === detailSeq) detailLoading.value = false
    }
  }

  async function openRun(runOrId) {
    const id = typeof runOrId === 'string' ? runOrId : runOrId?.id
    if (!id) return
    selectedRunId.value = id
    selectedBaselineId.value = ''
    detail.value = null
    detailError.value = ''
    detailLoading.value = true
    liveToken.value = 0
    loadBaselineRuns()
    await refreshDetail()
  }

  function backToRuns() {
    detailSeq++
    selectedRunId.value = ''
    detail.value = null
    detailError.value = ''
    detailLoading.value = false
    selectedBaselineId.value = ''
    liveToken.value = 0
  }

  async function onBaselineChange(nextId) {
    const previous = selectedBaselineId.value
    selectedBaselineId.value = typeof nextId === 'string' ? nextId : ''
    if (selectedBaselineId.value === previous) return
    const ok = await refreshDetail({ silent: true })
    if (!ok) selectedBaselineId.value = previous
  }

  function replaceDetail(result) {
    if (!result?.run) return
    detailSeq++
    detail.value = result
    detailError.value = ''
    liveToken.value++
    loadBaselineRuns()
  }

  async function pollTick() {
    await refreshRunsSilent()
    const activeRunId = selectedRunId.value
    const run = detail.value?.run
    if (!activeRunId || !run || !isActiveRunStatus(run.status) || detailPollInFlight) return
    detailPollInFlight = true
    try {
      await refreshDetail({ silent: true })
    } finally {
      detailPollInFlight = false
    }
  }

  useEvalPolling({ active: () => anyActive.value, intervalMs: 2000, onTick: pollTick })

  async function refreshAll() {
    const tasks = [loadRuns()]
    if (selectedRunId.value) tasks.push(refreshDetail({ silent: true }))
    await Promise.all(tasks)
  }

  onBeforeUnmount(() => {
    runsSeq++
    detailSeq++
  })

  return {
    runs,
    runsLoading,
    runsLoadingMore,
    runsHasMore,
    runsError,
    pollError,
    selectedRunId,
    detail,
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
    refreshAll,
    onBaselineChange,
    replaceDetail
  }
}
