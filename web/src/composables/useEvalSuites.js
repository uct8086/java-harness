import { onBeforeUnmount, ref, shallowRef } from 'vue'
import { getEvalSuite, listEvalSuites } from '@/api/client'
import { apiErrorMessage } from '@/utils/display'

// Evaluation suite registry + suite detail drawer state.
export function useEvalSuites() {
  const suites = ref([])
  const loading = shallowRef(false)
  const error = shallowRef('')

  const drawerOpen = shallowRef(false)
  const drawerLoading = shallowRef(false)
  const drawerError = shallowRef('')
  const detail = ref(null)

  let listSeq = 0
  let detailSeq = 0
  let drawerSuiteId = ''

  async function loadSuites() {
    const seq = ++listSeq
    loading.value = true
    try {
      const rows = await listEvalSuites()
      if (seq !== listSeq) return
      suites.value = Array.isArray(rows) ? rows : []
      error.value = ''
    } catch (cause) {
      if (seq !== listSeq) return
      error.value = apiErrorMessage(cause, '加载评测套件失败')
    } finally {
      if (seq === listSeq) loading.value = false
    }
  }

  async function loadDetail(id) {
    if (!id) return
    const seq = ++detailSeq
    drawerLoading.value = true
    drawerError.value = ''
    try {
      const result = await getEvalSuite(id)
      if (seq !== detailSeq) return
      detail.value = result || null
    } catch (cause) {
      if (seq !== detailSeq) return
      detail.value = null
      drawerError.value = apiErrorMessage(cause, '加载套件详情失败')
    } finally {
      if (seq === detailSeq) drawerLoading.value = false
    }
  }

  async function openSuite(suite) {
    if (!suite?.id) return
    drawerSuiteId = suite.id
    drawerOpen.value = true
    drawerError.value = ''
    detail.value = null
    await loadDetail(suite.id)
  }

  function retrySuiteDetail() {
    if (drawerSuiteId) loadDetail(drawerSuiteId)
  }

  function closeSuiteDrawer() {
    detailSeq++
    drawerOpen.value = false
    drawerLoading.value = false
    drawerError.value = ''
    detail.value = null
    drawerSuiteId = ''
  }

  onBeforeUnmount(() => {
    listSeq++
    detailSeq++
  })

  return {
    suites,
    loading,
    error,
    drawerOpen,
    drawerLoading,
    drawerError,
    detail,
    loadSuites,
    openSuite,
    retrySuiteDetail,
    closeSuiteDrawer
  }
}
