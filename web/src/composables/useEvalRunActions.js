import { computed, reactive, shallowRef } from 'vue'
import { cancelEvalRun, rescoreEvalRun, resumeEvalRun } from '@/api/client'
import { apiErrorMessage, shortId } from '@/utils/display'
import { isActiveRunStatus } from '@/utils/evalFormat'
import { useToast } from '@/composables/useToast'

const ACTION_LABELS = { cancel: '取消运行', rescore: '离线重评', resume: '恢复运行' }

// Run lifecycle actions (cancel / resume / rescore) + ConfirmDialog state.
// `runs` is the capability object returned by useEvalRuns.
export function useEvalRunActions(runs) {
  const toast = useToast()
  const actionConfirm = reactive({ open: false, action: '', run: null })
  const busyRunId = shallowRef('')
  const busyAction = shallowRef('')

  const selectedBusyAction = computed(() =>
    busyRunId.value && busyRunId.value === runs.selectedRunId.value ? busyAction.value : ''
  )
  const confirmConfig = computed(() => {
    const run = actionConfirm.run
    const label = run?.name || shortId(run?.id, 8)
    if (actionConfirm.action === 'cancel') {
      return {
        title: '取消运行',
        eyebrow: 'EVAL / CANCEL RUN',
        message: `确认取消运行「${label}」？\n进行中的 trial 将被中止并记录为 CANCELLED，已完成的 trial 结果保留。`,
        confirmText: '取消运行',
        danger: true
      }
    }
    if (actionConfirm.action === 'resume') {
      return {
        title: '恢复运行',
        eyebrow: 'EVAL / RESUME RUN',
        message: `确认恢复运行「${label}」？\n将跳过已完成 trial 并继续未完成 trial；suite 内容变更（hash 不一致）时会被后端拒绝。恢复可能继续调用 LLM 产生费用。`,
        confirmText: '恢复运行',
        danger: false
      }
    }
    return {
      title: '离线重评',
      eyebrow: 'EVAL / RESCORE RUN',
      message: `确认对运行「${label}」执行离线重评？\n将基于不可变 Trial 证据用当前 grader 链重新评分，不重跑 Agent；LLM Judge 重评可能产生费用并耗时。`,
      confirmText: '开始重评',
      danger: false
    }
  })
  const confirmLoading = computed(
    () =>
      actionConfirm.open &&
      !!actionConfirm.run &&
      busyRunId.value === actionConfirm.run.id &&
      busyAction.value === actionConfirm.action
  )

  function askAction(action, run) {
    if (!run?.id || busyRunId.value) return
    const status = String(run.status || '').toUpperCase()
    if (action === 'cancel' && !isActiveRunStatus(status)) return
    if (action === 'resume' && !['FAILED', 'CANCELLED'].includes(status)) return
    if (action === 'rescore' && !['COMPLETED', 'FAILED'].includes(status)) return
    actionConfirm.action = action
    actionConfirm.run = run
    actionConfirm.open = true
  }

  function cancelConfirm() {
    if (confirmLoading.value) return
    actionConfirm.open = false
    actionConfirm.action = ''
    actionConfirm.run = null
  }

  function onDetailCancel() {
    askAction('cancel', runs.detail.value?.run)
  }

  function onDetailRescore() {
    askAction('rescore', runs.detail.value?.run)
  }

  function onDetailResume() {
    askAction('resume', runs.detail.value?.run)
  }

  async function confirmAction() {
    const { action, run } = actionConfirm
    if (!run?.id || busyRunId.value) return
    busyRunId.value = run.id
    busyAction.value = action
    const label = run.name || shortId(run.id, 8)
    try {
      let result = null
      if (action === 'cancel') {
        result = await cancelEvalRun(run.id)
        toast.ok(`已取消运行「${label}」`)
      } else if (action === 'resume') {
        result = await resumeEvalRun(run.id)
        toast.ok(`已恢复运行「${label}」，将重新开始轮询`)
      } else {
        result = await rescoreEvalRun(run.id)
        toast.ok(`离线重评完成「${label}」`)
      }
      actionConfirm.open = false
      actionConfirm.action = ''
      actionConfirm.run = null
      if (runs.selectedRunId.value === run.id) {
        if (action === 'rescore' && result?.run) runs.replaceDetail(result)
        else await runs.refreshDetail({ silent: true })
      }
      runs.loadRuns({ quiet: true })
    } catch (error) {
      toast.err(`${ACTION_LABELS[action] || '操作'}失败：${apiErrorMessage(error, '请求失败')}`)
      actionConfirm.open = false
      actionConfirm.action = ''
      actionConfirm.run = null
    } finally {
      busyRunId.value = ''
      busyAction.value = ''
    }
  }

  return {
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
  }
}
