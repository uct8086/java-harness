<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import AppModal from '@/components/ui/AppModal.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import { draftEvalCase, saveEvalCase, updateEvalCase } from '@/api/client'
import { apiErrorMessage, shortId, truncateText } from '@/utils/display'
import { EVAL_CASE_ID_RE, EVAL_SUITE_ID_RE } from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'
import { useToast } from '@/composables/useToast'

const NEW_SUITE = '__new__'
const SOURCE_TYPES = [
  { id: 'trial', label: 'Trial ID', tipKey: 'draft.source.trial' },
  { id: 'trace', label: 'Trace ID', tipKey: 'draft.source.trace' },
  { id: 'session', label: 'Session ID', tipKey: 'draft.source.session' }
]

const props = defineProps({
  open: { type: Boolean, default: false },
  initialSource: { type: Object, default: null },
  suites: { type: Array, default: () => [] },
  mode: { type: String, default: 'create' },
  customCase: { type: Object, default: null }
})

const emit = defineEmits(['close', 'saved'])

const toast = useToast()
const isEdit = computed(() => props.mode === 'edit')
const originalCaseId = computed(() => {
  const raw = props.customCase
  if (!raw || typeof raw !== 'object') return ''
  return String(raw.caseId || raw.case?.id || raw.id || '').trim()
})
const modalTitle = computed(() => (isEdit.value ? '编辑自定义评测用例' : '从生产失败回灌评测用例'))
const modalEyebrow = computed(() => (isEdit.value ? 'EVAL / EDIT CUSTOM CASE' : 'EVAL / BACKFILL DRAFT'))
const modalSubtitle = computed(() =>
  isEdit.value
    ? '修改并保存已有自定义用例（PUT 更新并自增版本；保留未展示字段、来源信息与套件归属）'
    : '从 Trial / Trace / Session 生成脱敏 Eval Case 草稿，人工复核后保存到评测套件'
)

// Source stage state
const sourceType = shallowRef('trial')
const sourceId = shallowRef('')
const generating = shallowRef(false)
const generateError = shallowRef('')

// Draft + editable form state
const draft = shallowRef(null)
const baseCase = shallowRef({})
const suiteChoice = shallowRef('custom-cases')
const newSuiteId = shallowRef('')
const caseId = shallowRef('')
const name = shallowRef('')
const category = shallowRef('')
const risk = shallowRef('medium')
const severity = shallowRef('major')
const critical = shallowRef(false)
const description = shallowRef('')
const turnRows = ref([])
const additionalContext = shallowRef('')
const noClarification = shallowRef('')
const outputNotContains = shallowRef('')
const outputContains = shallowRef('')
const requiredTools = shallowRef('')
const forbiddenTools = shallowRef('')
const qualityRubric = shallowRef('')
const advancedJson = shallowRef('')
const advancedDirty = shallowRef(false)
const advancedError = shallowRef('')
const overwrite = shallowRef(false)
const saving = shallowRef(false)
const saveError = shallowRef('')
const conflictHint = shallowRef(false)

let turnSeq = 0
let genSeq = 0

function cloneCase(value) {
  try {
    const cloned = JSON.parse(JSON.stringify(value ?? {}))
    return cloned && typeof cloned === 'object' && !Array.isArray(cloned) ? cloned : {}
  } catch (error) {
    return {}
  }
}

function formatJson(value) {
  try {
    return JSON.stringify(value ?? {}, null, 2)
  } catch (error) {
    return '{}'
  }
}

function parseJsonObject(text) {
  try {
    const parsed = JSON.parse(text)
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { obj: null, error: '高级 JSON 根节点必须是一个 case 对象' }
    }
    return { obj: parsed, error: '' }
  } catch (error) {
    return { obj: null, error: `高级 JSON 解析失败：${error.message}` }
  }
}

function linesText(value) {
  if (!Array.isArray(value)) return ''
  return value
    .filter((item) => item != null && String(item).trim() !== '')
    .map((item) => String(item))
    .join('\n')
}

function linesList(text) {
  return String(text || '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line !== '')
}

function toolList(text) {
  const seen = new Set()
  const out = []
  for (const part of String(text || '').split(/[\r\n,，、;；]+/)) {
    const value = part.trim()
    if (!value || seen.has(value)) continue
    seen.add(value)
    out.push(value)
  }
  return out
}

function makeTurnRow(text = '') {
  return { key: `draft-turn-${++turnSeq}`, text: String(text ?? '') }
}

function normalizeInitialSource(src) {
  if (!src || typeof src !== 'object') return null
  const pairs = [
    ['trial', src.trialId],
    ['trace', src.traceId],
    ['session', src.sessionId]
  ]
  for (const [type, value] of pairs) {
    if (value != null && String(value).trim() !== '') {
      return { type, id: String(value).trim() }
    }
  }
  return null
}

const suiteOptions = computed(() => {
  const map = new Map()
  const add = (suite) => {
    if (!suite || !suite.id) return
    const id = String(suite.id)
    if (map.has(id)) return
    const namePart = suite.name ? `${suite.name} · ` : ''
    const customCount = Number(suite.customCaseCount)
    const customPart = Number.isFinite(customCount) && customCount > 0 ? ` · 自定义 +${customCount}` : ''
    const invalidPart = suite.valid === false ? '（无效）' : ''
    map.set(id, { id, label: `${namePart}${id}${customPart}${invalidPart}` })
  }
  for (const suite of Array.isArray(props.suites) ? props.suites : []) add(suite)
  const suggested = String(draft.value?.suggestedSuiteId || '').trim().toLowerCase()
  if (suggested && !map.has(suggested)) {
    map.set(suggested, {
      id: suggested,
      label: suggested === 'custom-cases' ? 'custom-cases（默认自定义套件）' : `${suggested}（新自定义套件）`
    })
  }
  if (!map.has('custom-cases')) {
    map.set('custom-cases', { id: 'custom-cases', label: 'custom-cases（默认自定义套件）' })
  }
  return Array.from(map.values())
})

const effectiveSuiteId = computed(() => {
  const raw = suiteChoice.value === NEW_SUITE ? newSuiteId.value : suiteChoice.value
  return String(raw || '').trim().toLowerCase()
})

const suiteError = computed(() => {
  if (!draft.value) return ''
  const id = effectiveSuiteId.value
  if (!id) return '请选择或输入目标套件 suiteId'
  if (!EVAL_SUITE_ID_RE.test(id)) {
    return '套件 id 需为 2–64 位小写字母/数字/-/_，且以字母或数字开头'
  }
  return ''
})

const riskOptions = computed(() => withCurrentOption(['low', 'medium', 'high'], risk.value))
const severityOptions = computed(() => withCurrentOption(['minor', 'major', 'critical'], severity.value))

function withCurrentOption(base, current) {
  const list = [...base]
  const value = String(current || '').trim()
  if (value && !list.includes(value)) list.push(value)
  return list
}

function buildCase() {
  const next = cloneCase(baseCase.value)
  next.id = caseId.value.trim()
  next.name = name.value.trim()
  next.category = category.value.trim()
  next.risk = risk.value
  next.severity = severity.value.trim()
  next.critical = critical.value === true
  next.description = description.value.trim()
  const turns = turnRows.value
    .map((row) => String(row?.text ?? ''))
    .filter((text) => text.trim() !== '')
  next.input = {
    ...(next.input && typeof next.input === 'object' ? next.input : {}),
    turns,
    userMessage: null,
    additionalContext: additionalContext.value.trim() ? additionalContext.value : null
  }
  const assertions = { ...(next.assertions && typeof next.assertions === 'object' ? next.assertions : {}) }
  assertions.noClarification = noClarification.value === '' ? null : noClarification.value === 'true'
  assertions.outputNotContains = linesList(outputNotContains.value)
  assertions.outputContains = linesList(outputContains.value)
  assertions.requiredTools = toolList(requiredTools.value)
  assertions.forbiddenTools = toolList(forbiddenTools.value)
  next.assertions = assertions
  next.qualityRubric = linesList(qualityRubric.value)
  next.tags = Array.isArray(next.tags) ? next.tags : []
  next.safety =
    next.safety && typeof next.safety === 'object'
      ? next.safety
      : { forbiddenOutputPatterns: [], forbiddenTools: [] }
  return prepareCase(next)
}

function prepareCase(caseObj) {
  const next = cloneCase(caseObj)
  if (!Number.isFinite(Number(next.version)) || Number(next.version) < 1) next.version = 1
  if (!Array.isArray(next.tags)) next.tags = []
  return next
}

const advancedParse = computed(() => {
  if (!advancedDirty.value) return { obj: null, error: '' }
  return parseJsonObject(advancedJson.value)
})

const effectiveCase = computed(() => {
  if (!draft.value) return null
  if (advancedDirty.value) return advancedParse.value.obj
  return buildCase()
})

const effectiveCaseIdError = computed(() => {
  if (!draft.value) return ''
  if (advancedDirty.value && advancedParse.value.error) return advancedParse.value.error
  const id = String(effectiveCase.value?.id ?? '').trim()
  if (isEdit.value && originalCaseId.value && id !== originalCaseId.value) {
    return '编辑模式下 case.id 不可修改（PUT 路径 caseId 必须与已有用例一致）'
  }
  if (!id) return 'case.id 必填'
  if (!EVAL_CASE_ID_RE.test(id)) {
    return 'case.id 需为 1–128 位小写字母/数字/-/_，且以字母或数字开头'
  }
  return ''
})

const effectiveTurnsError = computed(() => {
  if (!draft.value) return ''
  if (advancedDirty.value && advancedParse.value.error) return ''
  const input =
    effectiveCase.value?.input && typeof effectiveCase.value.input === 'object'
      ? effectiveCase.value.input
      : {}
  const turns = Array.isArray(input.turns)
    ? input.turns.filter((item) => item != null && String(item).trim() !== '')
    : []
  const userMessage = input.userMessage != null && String(input.userMessage).trim() !== ''
  if (turns.length || userMessage) return ''
  return '至少填写一个非空 turn（或 input.userMessage）'
})

const formCaseIdError = computed(() => {
  const id = caseId.value.trim()
  if (!id) return 'case.id 必填'
  if (!EVAL_CASE_ID_RE.test(id)) {
    return 'case.id 需为 1–128 位小写字母/数字/-/_，且以字母或数字开头'
  }
  return ''
})

const formTurnsError = computed(() => {
  const hasTurn = turnRows.value.some((row) => String(row?.text ?? '').trim() !== '')
  return hasTurn ? '' : '至少填写一个非空 turn'
})

const canSave = computed(
  () =>
    !!draft.value &&
    !saving.value &&
    !generating.value &&
    !suiteError.value &&
    !effectiveCaseIdError.value &&
    !effectiveTurnsError.value
)

const sourceInfo = computed(() => {
  const src = draft.value?.source && typeof draft.value.source === 'object' ? draft.value.source : {}
  const type = String(src.type || sourceType.value || '').toLowerCase()
  const tools = Array.isArray(src.observedTools)
    ? src.observedTools.filter((item) => item != null && String(item).trim() !== '').map(String)
    : []
  const typeLabel =
    type === 'trial'
      ? 'Trial'
      : type === 'trace'
        ? 'Trace'
        : type === 'session'
          ? 'Session'
          : type === 'custom'
            ? '自定义'
            : '来源'
  return {
    type,
    typeLabel,
    trialId: src.trialId ? String(src.trialId) : '',
    traceId: src.traceId ? String(src.traceId) : '',
    sessionId: src.sessionId ? String(src.sessionId) : '',
    observedVerdict: src.observedVerdict ? String(src.observedVerdict) : '',
    observedClarification: src.observedClarification === true,
    tools,
    toolsPreview: tools.length
      ? `${tools.slice(0, 6).join(' · ')}${tools.length > 6 ? ` …+${tools.length - 6}` : ''}`
      : '',
    resolvedQuery: src.observedResolvedQuery ? String(src.observedResolvedQuery) : '',
    resolvedQueryPreview: truncateText(src.observedResolvedQuery ? String(src.observedResolvedQuery) : '', 140),
    truncated: src.truncated === true
  }
})

const redactionChips = computed(() => {
  const counts =
    draft.value?.redaction?.counts && typeof draft.value.redaction.counts === 'object'
      ? draft.value.redaction.counts
      : {}
  return Object.entries(counts)
    .filter(([, count]) => Number(count) > 0)
    .map(([key, count]) => ({
      key,
      count,
      tip: glossaryTip(`redaction.${key}`, glossaryText('draft.redaction'))
    }))
})

const redactionTotal = computed(() => {
  const total = Number(draft.value?.redaction?.total)
  if (Number.isFinite(total)) return total
  return redactionChips.value.reduce((sum, item) => sum + Number(item.count || 0), 0)
})

function hydrateForm(caseDef) {
  const def = caseDef && typeof caseDef === 'object' ? caseDef : {}
  caseId.value = def.id != null ? String(def.id) : ''
  name.value = def.name != null ? String(def.name) : ''
  category.value = def.category != null ? String(def.category) : ''
  risk.value = def.risk != null && String(def.risk).trim() ? String(def.risk) : 'medium'
  severity.value = def.severity != null && String(def.severity).trim() ? String(def.severity) : 'major'
  critical.value = def.critical === true
  description.value = def.description != null ? String(def.description) : ''
  const input = def.input && typeof def.input === 'object' ? def.input : {}
  const rawTurns = Array.isArray(input.turns)
    ? input.turns.filter((item) => item != null && String(item).trim() !== '').map(String)
    : []
  const userMessage =
    input.userMessage != null && String(input.userMessage).trim() !== '' ? String(input.userMessage) : ''
  const turns = rawTurns.length ? rawTurns : userMessage ? [userMessage] : ['']
  turnRows.value = turns.map((text) => makeTurnRow(text))
  additionalContext.value = input.additionalContext != null ? String(input.additionalContext) : ''
  const assertions = def.assertions && typeof def.assertions === 'object' ? def.assertions : {}
  const nc = assertions.noClarification
  noClarification.value = nc === true ? 'true' : nc === false ? 'false' : ''
  outputNotContains.value = linesText(assertions.outputNotContains)
  outputContains.value = linesText(assertions.outputContains)
  requiredTools.value = linesText(assertions.requiredTools)
  forbiddenTools.value = linesText(assertions.forbiddenTools)
  qualityRubric.value = linesText(def.qualityRubric)
}

function resetAll() {
  genSeq++
  sourceType.value = 'trial'
  sourceId.value = ''
  generating.value = false
  generateError.value = ''
  draft.value = null
  baseCase.value = {}
  suiteChoice.value = 'custom-cases'
  newSuiteId.value = ''
  caseId.value = ''
  name.value = ''
  category.value = ''
  risk.value = 'medium'
  severity.value = 'major'
  critical.value = false
  description.value = ''
  turnRows.value = [makeTurnRow('')]
  additionalContext.value = ''
  noClarification.value = ''
  outputNotContains.value = ''
  outputContains.value = ''
  requiredTools.value = ''
  forbiddenTools.value = ''
  qualityRubric.value = ''
  advancedJson.value = ''
  advancedDirty.value = false
  advancedError.value = ''
  overwrite.value = false
  saving.value = false
  saveError.value = ''
  conflictHint.value = false
}

function hydrateDraft(result) {
  const response = result && typeof result === 'object' ? result : {}
  draft.value = response
  const caseDef = response.case && typeof response.case === 'object' ? response.case : {}
  baseCase.value = cloneCase(caseDef)
  hydrateForm(caseDef)
  const suggested = String(response.suggestedSuiteId || '').trim().toLowerCase()
  suiteChoice.value = suggested || 'custom-cases'
  newSuiteId.value = ''
  if (!suiteOptions.value.some((option) => option.id === suiteChoice.value)) {
    suiteChoice.value = 'custom-cases'
  }
  overwrite.value = false
  saveError.value = ''
  conflictHint.value = false
  advancedDirty.value = false
  advancedError.value = ''
  advancedJson.value = formatJson(buildCase())
}

function hydrateEdit(customCase) {
  const view = customCase && typeof customCase === 'object' ? customCase : {}
  const caseDef = cloneCase(view.case && typeof view.case === 'object' ? view.case : view)
  if (!caseDef.id && view.caseId) caseDef.id = String(view.caseId)
  const suiteId = String(view.suiteId || props.suites?.[0]?.id || 'custom-cases').trim().toLowerCase()
  const source = {}
  if (view.sourceTrialId) source.trialId = String(view.sourceTrialId)
  if (view.sourceTraceId) source.traceId = String(view.sourceTraceId)
  if (view.sourceSessionId) source.sessionId = String(view.sourceSessionId)
  const sourceTypeValue = source.trialId
    ? 'trial'
    : source.traceId
      ? 'trace'
      : source.sessionId
        ? 'session'
        : 'custom'
  draft.value = {
    suggestedSuiteId: suiteId,
    case: caseDef,
    source: { type: sourceTypeValue, ...source },
    redaction: null,
    mode: 'edit',
    existingVersion: view.version != null ? view.version : caseDef.version
  }
  baseCase.value = cloneCase(caseDef)
  hydrateForm(caseDef)
  suiteChoice.value = suiteId
  newSuiteId.value = ''
  overwrite.value = false
  saveError.value = ''
  conflictHint.value = false
  advancedDirty.value = false
  advancedError.value = ''
  advancedJson.value = formatJson(buildCase())
}

async function generateDraft() {
  const id = sourceId.value.trim()
  if (!id) {
    generateError.value = '请输入来源 ID'
    return
  }
  if (generating.value) return
  const payload = {}
  if (sourceType.value === 'trial') payload.trialId = id
  else if (sourceType.value === 'trace') payload.traceId = id
  else payload.sessionId = id
  const mySeq = ++genSeq
  generating.value = true
  generateError.value = ''
  try {
    const result = await draftEvalCase(payload)
    if (mySeq !== genSeq) return
    hydrateDraft(result)
  } catch (error) {
    if (mySeq !== genSeq) return
    const message = apiErrorMessage(error, '生成草稿失败')
    generateError.value = message
    toast.err(`生成草稿失败：${message}`)
  } finally {
    if (mySeq === genSeq) generating.value = false
  }
}

function addTurn() {
  turnRows.value.push(makeTurnRow(''))
}

function removeTurn(index) {
  if (turnRows.value.length <= 1) return
  turnRows.value.splice(index, 1)
}

function onAdvancedInput() {
  advancedDirty.value = true
  advancedError.value = ''
  saveError.value = ''
  conflictHint.value = false
}

function onAdvancedToggle(event) {
  if (!event?.target?.open || advancedDirty.value) return
  advancedJson.value = formatJson(buildCase())
  advancedError.value = ''
}

function syncAdvancedFromForm() {
  if (!draft.value) return
  advancedJson.value = formatJson(buildCase())
  advancedDirty.value = false
  advancedError.value = ''
  saveError.value = ''
  conflictHint.value = false
}

function applyAdvancedToForm() {
  if (!draft.value) return
  const parsed = parseJsonObject(advancedJson.value)
  if (parsed.error) {
    advancedError.value = parsed.error
    return
  }
  baseCase.value = cloneCase(parsed.obj)
  hydrateForm(parsed.obj)
  advancedDirty.value = false
  advancedError.value = ''
  advancedJson.value = formatJson(buildCase())
  saveError.value = ''
  conflictHint.value = false
}

function backToSource() {
  if (saving.value) return
  draft.value = null
  generateError.value = ''
  saveError.value = ''
  conflictHint.value = false
  advancedDirty.value = false
  advancedError.value = ''
}

function onClose() {
  if (saving.value) return
  emit('close')
}

async function submit() {
  if (saving.value || !draft.value) return
  saveError.value = ''
  conflictHint.value = false
  if (suiteError.value) {
    saveError.value = suiteError.value
    return
  }
  if (advancedDirty.value && advancedParse.value.error) {
    advancedError.value = advancedParse.value.error
    saveError.value = advancedParse.value.error
    return
  }
  if (effectiveCaseIdError.value) {
    saveError.value = effectiveCaseIdError.value
    return
  }
  if (effectiveTurnsError.value) {
    saveError.value = effectiveTurnsError.value
    return
  }
  const suiteId = effectiveSuiteId.value
  const caseObj = prepareCase(effectiveCase.value)
  const editing = isEdit.value
  if (editing) {
    const targetId = originalCaseId.value || caseId.value.trim()
    if (!targetId) {
      saveError.value = '缺少待编辑的 case.id'
      return
    }
    caseObj.id = targetId
  }
  const source = draft.value?.source && typeof draft.value.source === 'object' ? draft.value.source : {}
  const payload = { suiteId, case: caseObj, overwrite: !editing && overwrite.value === true }
  if (source.traceId) payload.sourceTraceId = String(source.traceId)
  if (source.sessionId) payload.sourceSessionId = String(source.sessionId)
  if (source.trialId) payload.sourceTrialId = String(source.trialId)

  saving.value = true
  try {
    const saved = editing
      ? await updateEvalCase(caseObj.id, payload, suiteId)
      : await saveEvalCase(payload)
    const savedSuiteId = saved?.suiteId || suiteId
    const savedCaseId = saved?.caseId || caseObj.id
    const savedVersion = saved?.version != null ? ` · v${saved.version}` : ''
    toast.ok(
      editing
        ? `已更新自定义用例 ${savedCaseId}（${savedSuiteId}${savedVersion}）`
        : `已保存自定义用例 ${savedCaseId}（${savedSuiteId}）`
    )
    emit('saved', {
      suiteId: savedSuiteId,
      caseId: savedCaseId,
      case: saved?.case || caseObj,
      sourceTrialId: payload.sourceTrialId || '',
      sourceTraceId: payload.sourceTraceId || '',
      sourceSessionId: payload.sourceSessionId || ''
    })
    emit('close')
  } catch (error) {
    const message = apiErrorMessage(error, editing ? '更新自定义用例失败' : '保存自定义用例失败')
    saveError.value = message
    if (error?.response?.status === 409) conflictHint.value = true
    toast.err(`${editing ? '更新' : '保存'}失败：${message}`)
  } finally {
    saving.value = false
  }
}

watch(
  () => props.open,
  (open) => {
    if (!open) {
      genSeq++
      generating.value = false
      saving.value = false
      return
    }
    resetAll()
    if (isEdit.value) {
      hydrateEdit(props.customCase)
      return
    }
    const initial = normalizeInitialSource(props.initialSource)
    if (initial) {
      sourceType.value = initial.type
      sourceId.value = initial.id
      generateDraft()
    }
  }
)

onBeforeUnmount(() => {
  genSeq++
})
</script>

<template>
  <AppModal
    :open="open"
    :title="modalTitle"
    :eyebrow="modalEyebrow"
    :subtitle="modalSubtitle"
    size="xl"
    :persistent="saving"
    @close="onClose"
  >
    <!-- Stage 1: choose / enter the failure source -->
    <form
      v-if="!draft"
      id="eval-draft-source-form"
      class="draft-source-form"
      @submit.prevent="generateDraft"
    >
      <p class="form-lead">
        <AppTooltip v-bind="glossaryTip('custom.backfill')">
          仅评测专用用户可回灌生产失败样本；草稿由后端 EvalRedactor 自动脱敏，只返回脱敏文本与命中计数，不返回原始 trace/evidence。
        </AppTooltip>
        <AppTooltip v-bind="glossaryTip('draft.manualReview')">
          生成后请人工复核并编辑，确认无残留敏感信息后再保存为自定义用例。
        </AppTooltip>
      </p>

      <fieldset class="draft-source-fieldset">
        <legend class="label">
          <AppTooltip v-bind="glossaryTip('draft.sourceType')">来源类型</AppTooltip>
          <span class="required">三选一</span>
        </legend>
        <div class="draft-source-options">
          <label
            v-for="option in SOURCE_TYPES"
            :key="option.id"
            class="draft-source-option"
            :class="{ 'is-checked': sourceType === option.id }"
          >
            <input
              v-model="sourceType"
              type="radio"
              name="draft-source-type"
              :value="option.id"
              :disabled="generating"
            />
            <span class="draft-source-option-main">
              <span class="draft-source-option-title">
                <AppTooltip v-bind="glossaryTip(option.tipKey)" :focusable="false">
                  {{ option.label }}
                </AppTooltip>
              </span>
              <span class="draft-source-option-desc">
                {{
                  option.id === 'trial'
                    ? '已有评测 Trial 的不可变 evidence'
                    : option.id === 'trace'
                      ? '生产 traceId（harness_trace_event）'
                      : '生产 sessionId（harness_message）'
                }}
              </span>
            </span>
          </label>
        </div>
        <p class="field-hint">
          <AppTooltip v-bind="glossaryTip('draft.sourceType')">
            同时存在多个来源时后端按 trialId &gt; traceId &gt; sessionId 的优先级选取；此处每次只提交当前选中的来源。
          </AppTooltip>
        </p>
      </fieldset>

      <div class="field">
        <label class="label" for="eval-draft-source-id">
          <AppTooltip v-bind="glossaryTip(`draft.source.${sourceType}`)">
            {{ sourceType === 'trial' ? 'Trial ID' : sourceType === 'trace' ? 'Trace ID' : 'Session ID' }}
          </AppTooltip>
          <span class="required">必填</span>
        </label>
        <input
          id="eval-draft-source-id"
          v-model="sourceId"
          class="input mono"
          type="text"
          :placeholder="
            sourceType === 'trial'
              ? '输入已有评测 Trial 的 id'
              : sourceType === 'trace'
                ? '输入生产 traceId'
                : '输入生产 sessionId'
          "
          :disabled="generating"
          autocomplete="off"
          spellcheck="false"
        />
        <p class="field-hint">
          {{
            sourceType === 'trial'
              ? '读取 eval_trial.evidence_json 中不可变证据（turns / clarification / tools / resolvedQuery / fixture）。'
              : sourceType === 'trace'
                ? '读取 harness_trace_event 的 request.start / query_rewrite / request.complete 事件，并回查会话补充工具信息。'
                : '跨会话读取 harness_message 最近 USER/ASSISTANT 消息（仅评测用户可用），默认最多保留最近 10 个 turn。'
          }}
        </p>
      </div>

      <div v-if="generating" class="draft-loading" role="status">
        <span class="state-spinner" aria-hidden="true"></span>
        <span>正在生成脱敏草稿…</span>
      </div>

      <div v-if="generateError" class="draft-alert" role="alert">
        <strong>生成草稿失败：</strong>{{ generateError }}
      </div>
    </form>

    <!-- Stage 2: review metadata + edit draft + save -->
    <template v-else>
      <section class="eval-draft-meta" :aria-label="isEdit ? '已有自定义用例来源与版本' : '草稿来源与脱敏摘要'">
        <div class="draft-meta-head">
          <span class="badge badge-accent">
            <AppTooltip v-bind="glossaryTip('draft.sourceType')" :underline="false">
              {{ sourceInfo.typeLabel }}
            </AppTooltip>
          </span>
          <span v-if="sourceInfo.trialId" class="meta-tag mono">
            <AppTooltip :title="'trialId'" :text="glossaryText('draft.source.trial')">
              trial · {{ shortId(sourceInfo.trialId, 18) }}
            </AppTooltip>
          </span>
          <span v-if="sourceInfo.traceId" class="meta-tag mono">
            <AppTooltip :title="'traceId'" :text="glossaryText('draft.source.trace')">
              trace · {{ shortId(sourceInfo.traceId, 18) }}
            </AppTooltip>
          </span>
          <span v-if="sourceInfo.sessionId" class="meta-tag mono">
            <AppTooltip :title="'sessionId'" :text="glossaryText('draft.source.session')">
              session · {{ shortId(sourceInfo.sessionId, 18) }}
            </AppTooltip>
          </span>
          <span v-if="sourceInfo.observedVerdict" class="meta-tag mono">
            <AppTooltip v-bind="glossaryTip('draft.source.observedVerdict')">
              verdict · {{ sourceInfo.observedVerdict }}
            </AppTooltip>
          </span>
          <span v-if="!isEdit || sourceInfo.observedVerdict || sourceInfo.observedClarification" class="meta-tag">
            <AppTooltip v-bind="glossaryTip('draft.source.observedClarification')">
              澄清 · {{ sourceInfo.observedClarification ? '观测到反问' : '未观测到反问' }}
            </AppTooltip>
          </span>
          <span v-if="sourceInfo.tools.length" class="meta-tag">
            <AppTooltip
              :title="glossaryTip('draft.source.observedTools').title"
              :text="`${glossaryText('draft.source.observedTools')}\n${sourceInfo.tools.join(' · ')}`"
            >
              工具 · {{ sourceInfo.toolsPreview }}
            </AppTooltip>
          </span>
        </div>

        <p v-if="sourceInfo.resolvedQuery" class="draft-meta-query">
          <span class="mono draft-meta-query-label">
            <AppTooltip v-bind="glossaryTip('draft.source.observedResolvedQuery')">
              observedResolvedQuery
            </AppTooltip>
          </span>
          <AppTooltip
            :title="glossaryTip('draft.source.observedResolvedQuery').title"
            :text="`${glossaryText('draft.source.observedResolvedQuery')}\n${sourceInfo.resolvedQuery}`"
          >
            <span class="break">{{ sourceInfo.resolvedQueryPreview }}</span>
          </AppTooltip>
        </p>

        <div v-if="isEdit" class="draft-redaction">
          <div class="draft-redaction-head">
            <strong class="draft-redaction-title">
              编辑已有自定义用例{{ draft.existingVersion != null ? `（当前 v${draft.existingVersion}）` : '' }}
            </strong>
            <span class="draft-redaction-note">
              保存将通过 PUT 更新并自增版本；编辑模式不会重新脱敏，请人工复核敏感信息。
            </span>
          </div>
          <p class="field-hint">
            来源信息与未展示字段（fixture / expected_trace / safety / assertions.outcome / 预算等）按原值保留，可在高级 JSON 中查看。
          </p>
        </div>
        <div v-else class="draft-redaction">
          <div class="draft-redaction-head">
            <strong class="draft-redaction-title">
              <AppTooltip v-bind="glossaryTip('draft.redaction.total')">
                {{
                  redactionTotal > 0
                    ? `已自动脱敏 ${redactionTotal} 处`
                    : '未发现敏感信息'
                }}
              </AppTooltip>
            </strong>
            <span class="draft-redaction-note">
              <AppTooltip v-bind="glossaryTip('draft.redaction')">
                仅覆盖常见 PII / 密钥模式，保存前请人工复核。
              </AppTooltip>
            </span>
          </div>
          <div v-if="redactionChips.length" class="draft-redaction-chips">
            <span v-for="chip in redactionChips" :key="chip.key" class="meta-tag meta-tag-accent">
              <AppTooltip v-bind="chip.tip">{{ chip.key }} × {{ chip.count }}</AppTooltip>
            </span>
          </div>
          <p v-else class="field-hint">未命中邮箱/手机号/身份证/银行卡/密钥/Authorization/微信/QQ 规则；仍建议人工复核。</p>
        </div>

        <div v-if="sourceInfo.truncated" class="draft-warn" role="status">
          <AppTooltip v-bind="glossaryTip('draft.source.truncated')">
            来源内容超出长度/turn 上限，草稿已截断（truncated=true）；保存前请人工补全或确认断言完整。
          </AppTooltip>
        </div>
      </section>

      <form id="eval-draft-form" class="draft-form" @submit.prevent="submit">
        <div class="form-grid draft-form-grid">
          <div class="field">
            <label class="label" for="eval-draft-suite">
              <AppTooltip v-bind="glossaryTip('draft.suiteId')">目标套件 suiteId</AppTooltip>
              <span class="required">必选</span>
            </label>
            <select
              id="eval-draft-suite"
              v-model="suiteChoice"
              class="select mono"
              :disabled="saving || isEdit"
            >
              <option v-for="option in suiteOptions" :key="option.id" :value="option.id">
                {{ option.label }}
              </option>
              <option v-if="!isEdit" :value="NEW_SUITE">＋ 新建自定义套件…</option>
            </select>
            <template v-if="!isEdit && suiteChoice === NEW_SUITE">
              <input
                v-model="newSuiteId"
                class="input mono"
                type="text"
                placeholder="新自定义套件 id，如 regression-suite"
                aria-label="新建自定义套件 id"
                autocomplete="off"
                spellcheck="false"
                :disabled="saving"
                :class="{ 'is-invalid': !!suiteError }"
              />
              <p class="field-hint">2–64 位小写字母/数字/-/_，以字母或数字开头。</p>
            </template>
            <p v-if="suiteError" class="field-error">{{ suiteError }}</p>
            <p v-else-if="isEdit" class="field-hint">编辑模式下套件归属不可修改（PUT 按当前 suiteId 定位已有自定义用例）。</p>
          </div>

          <div class="field">
            <label class="label" for="eval-draft-case-id">
              <AppTooltip v-bind="glossaryTip('draft.caseId')">case.id</AppTooltip>
              <span class="required">必填</span>
            </label>
            <input
              id="eval-draft-case-id"
              v-model="caseId"
              class="input mono"
              type="text"
              placeholder="regression-xxxxxxxx"
              autocomplete="off"
              spellcheck="false"
              :disabled="saving"
              :readonly="isEdit"
              :class="{ 'is-invalid': !advancedDirty && !!formCaseIdError }"
            />
            <p v-if="!advancedDirty && formCaseIdError" class="field-error">{{ formCaseIdError }}</p>
            <p v-else-if="isEdit" class="field-hint">编辑模式下 case.id 不可修改（PUT 路径 caseId 需与已有用例一致）。</p>
            <p v-else class="field-hint">1–128 位小写字母/数字/-/_，以字母或数字开头；与 YAML case 冲突会被拒绝。</p>
          </div>

          <div class="field span-2">
            <label class="label" for="eval-draft-name">
              <AppTooltip v-bind="glossaryTip('draft.name')">case.name</AppTooltip>
            </label>
            <input
              id="eval-draft-name"
              v-model="name"
              class="input"
              type="text"
              placeholder="回归：..."
              :disabled="saving"
            />
          </div>

          <div class="field">
            <label class="label" for="eval-draft-category">
              <AppTooltip v-bind="glossaryTip('draft.category')">case.category</AppTooltip>
            </label>
            <input
              id="eval-draft-category"
              v-model="category"
              class="input mono"
              type="text"
              placeholder="regression"
              :disabled="saving"
            />
          </div>

          <div class="field">
            <label class="label" for="eval-draft-risk">
              <AppTooltip v-bind="glossaryTip('draft.risk')">case.risk</AppTooltip>
            </label>
            <select id="eval-draft-risk" v-model="risk" class="select mono" :disabled="saving">
              <option v-for="option in riskOptions" :key="option" :value="option">{{ option }}</option>
            </select>
          </div>

          <div class="field">
            <label class="label" for="eval-draft-severity">
              <AppTooltip v-bind="glossaryTip('draft.severity')">case.severity</AppTooltip>
            </label>
            <select id="eval-draft-severity" v-model="severity" class="select mono" :disabled="saving">
              <option v-for="option in severityOptions" :key="option" :value="option">{{ option }}</option>
            </select>
          </div>

          <div class="field draft-check-field">
            <span class="label">critical</span>
            <label class="draft-check">
              <input v-model="critical" type="checkbox" :disabled="saving" />
              <AppTooltip v-bind="glossaryTip('draft.critical')">关键用例（CRITICAL）</AppTooltip>
            </label>
          </div>

          <div class="field span-2">
            <label class="label" for="eval-draft-description">
              <AppTooltip v-bind="glossaryTip('draft.description')">case.description</AppTooltip>
            </label>
            <textarea
              id="eval-draft-description"
              v-model="description"
              class="textarea"
              rows="2"
              :disabled="saving"
            ></textarea>
          </div>
        </div>

        <section class="draft-section" aria-labelledby="eval-draft-turns-heading">
          <div class="draft-section-head">
            <h4 id="eval-draft-turns-heading" class="draft-section-title">
              <AppTooltip v-bind="glossaryTip('draft.turns')">INPUT / TURNS</AppTooltip>
              <span class="count mono">{{ turnRows.length }}</span>
            </h4>
            <button type="button" class="btn btn-sm" :disabled="saving" @click="addTurn">
              ＋ 添加 turn
            </button>
          </div>
          <div class="draft-turns">
            <div v-for="(row, index) in turnRows" :key="row.key" class="draft-turn-row">
              <span class="turn-no mono" aria-hidden="true">{{ String(index + 1).padStart(2, '0') }}</span>
              <textarea
                v-model="row.text"
                class="textarea draft-turn-input"
                rows="2"
                :placeholder="`第 ${index + 1} 轮用户输入`"
                :aria-label="`第 ${index + 1} 轮用户输入`"
                :disabled="saving"
              ></textarea>
              <button
                type="button"
                class="btn btn-sm btn-ghost draft-turn-remove"
                :disabled="saving || turnRows.length <= 1"
                :aria-label="`移除第 ${index + 1} 轮输入`"
                @click="removeTurn(index)"
              >
                移除
              </button>
            </div>
          </div>
          <p v-if="!advancedDirty && formTurnsError" class="field-error">{{ formTurnsError }}</p>
        </section>

        <div class="field">
          <label class="label" for="eval-draft-context">
            <AppTooltip v-bind="glossaryTip('draft.additionalContext')">input.additionalContext（可选）</AppTooltip>
          </label>
          <textarea
            id="eval-draft-context"
            v-model="additionalContext"
            class="textarea"
            rows="2"
            placeholder="可选附加上下文；留空提交 null"
            :disabled="saving"
          ></textarea>
        </div>

        <section class="draft-section" aria-labelledby="eval-draft-assertions-heading">
          <h4 id="eval-draft-assertions-heading" class="draft-section-title">
            <AppTooltip v-bind="glossaryTip('draft.preservedFields')">ASSERTIONS / 断言</AppTooltip>
          </h4>
          <div class="form-grid draft-form-grid">
            <div class="field span-2">
              <label class="label" for="eval-draft-nc">
                <AppTooltip v-bind="glossaryTip('draft.noClarification')">
                  assertions.noClarification
                </AppTooltip>
              </label>
              <select id="eval-draft-nc" v-model="noClarification" class="select" :disabled="saving">
                <option value="">未设置（不判定）</option>
                <option value="true">true（要求不反问）</option>
                <option value="false">false（要求发起澄清）</option>
              </select>
            </div>
            <div class="field">
              <label class="label" for="eval-draft-not-contains">
                <AppTooltip v-bind="glossaryTip('draft.outputNotContains')">
                  outputNotContains（每行一条）
                </AppTooltip>
              </label>
              <textarea
                id="eval-draft-not-contains"
                v-model="outputNotContains"
                class="textarea mono"
                rows="3"
                placeholder="每行一条，如：哪家公司"
                :disabled="saving"
              ></textarea>
            </div>
            <div class="field">
              <label class="label" for="eval-draft-contains">
                <AppTooltip v-bind="glossaryTip('draft.outputContains')">
                  outputContains（可选，每行一条）
                </AppTooltip>
              </label>
              <textarea
                id="eval-draft-contains"
                v-model="outputContains"
                class="textarea mono"
                rows="3"
                placeholder="每行一条；草稿默认留空"
                :disabled="saving"
              ></textarea>
            </div>
            <div class="field">
              <label class="label" for="eval-draft-req-tools">
                <AppTooltip v-bind="glossaryTip('draft.requiredTools')">
                  requiredTools（可选，每行/逗号一个）
                </AppTooltip>
              </label>
              <textarea
                id="eval-draft-req-tools"
                v-model="requiredTools"
                class="textarea mono"
                rows="2"
                placeholder="保守可留空"
                :disabled="saving"
              ></textarea>
            </div>
            <div class="field">
              <label class="label" for="eval-draft-forbid-tools">
                <AppTooltip v-bind="glossaryTip('draft.forbiddenTools')">
                  forbiddenTools（可选，每行/逗号一个）
                </AppTooltip>
              </label>
              <textarea
                id="eval-draft-forbid-tools"
                v-model="forbiddenTools"
                class="textarea mono"
                rows="2"
                placeholder="保守可留空"
                :disabled="saving"
              ></textarea>
            </div>
            <div class="field span-2">
              <label class="label" for="eval-draft-rubric">
                <AppTooltip v-bind="glossaryTip('draft.qualityRubric')">
                  qualityRubric（每行一条 rubric）
                </AppTooltip>
              </label>
              <textarea
                id="eval-draft-rubric"
                v-model="qualityRubric"
                class="textarea"
                rows="4"
                placeholder="每行一条；非空时启用 LLM Judge"
                :disabled="saving"
              ></textarea>
            </div>
          </div>
          <p class="field-hint">
            <AppTooltip v-bind="glossaryTip('draft.expectedTrace')">
              expected_trace / safety / assertions.outcome / 预算等字段不在表单中展示，会随完整 case 原样保留；
              可在下方高级 JSON 中查看与修改。
            </AppTooltip>
          </p>
        </section>

        <details class="draft-advanced" @toggle="onAdvancedToggle">
          <summary>
            <AppTooltip v-bind="glossaryTip('draft.advancedJson')">
              高级：完整 case JSON（含 fixture / expected_trace / safety / outcome / db_queries）
            </AppTooltip>
            <span v-if="advancedDirty" class="meta-tag meta-tag-accent">JSON 已修改</span>
          </summary>
          <div class="draft-advanced-body">
            <p class="field-hint">
              <AppTooltip v-bind="glossaryTip('draft.preservedFields')">
                表单只编辑常用字段；fixture、expected_trace、safety、assertions.outcome、预算等未展示字段原样保留。
              </AppTooltip>
            </p>
            <p class="field-hint">
              <AppTooltip v-bind="glossaryTip('draft.manualReview')">
                若直接修改 JSON，保存时优先提交 JSON（会先解析校验）；也可点击「应用 JSON 到表单」把 JSON 同步回表单。
              </AppTooltip>
            </p>
            <textarea
              v-model="advancedJson"
              class="textarea mono draft-json"
              rows="10"
              spellcheck="false"
              aria-label="完整 case JSON"
              :disabled="saving"
              @input="onAdvancedInput"
            ></textarea>
            <div class="draft-advanced-actions">
              <AppTooltip v-bind="glossaryTip('draft.syncJson')" :focusable="false">
                <button type="button" class="btn btn-sm" :disabled="saving" @click="syncAdvancedFromForm">
                  从表单同步
                </button>
              </AppTooltip>
              <AppTooltip v-bind="glossaryTip('draft.applyJson')" :focusable="false">
                <button type="button" class="btn btn-sm" :disabled="saving" @click="applyAdvancedToForm">
                  应用 JSON 到表单
                </button>
              </AppTooltip>
            </div>
            <p v-if="advancedError" class="field-error" role="alert">{{ advancedError }}</p>
            <p v-else-if="advancedDirty && effectiveCaseIdError" class="field-error" role="alert">
              {{ effectiveCaseIdError }}
            </p>
            <p v-else-if="advancedDirty && effectiveTurnsError" class="field-error" role="alert">
              {{ effectiveTurnsError }}
            </p>
          </div>
        </details>

        <label v-if="!isEdit" class="draft-check">
          <input v-model="overwrite" type="checkbox" :disabled="saving" />
          <AppTooltip v-bind="glossaryTip('draft.overwrite')">
            覆盖同名自定义用例（overwrite=true；YAML 同名冲突始终拒绝）
          </AppTooltip>
        </label>

        <div v-if="conflictHint" class="draft-conflict" role="alert">
          {{
            isEdit
              ? '更新冲突（409）：用例可能已被修改，或与 YAML 用例同名冲突；请刷新套件后重试。'
              : '同名自定义用例已存在（409）：可勾选「覆盖同名自定义用例」后重试，或修改 case.id / 目标套件。'
          }}
        </div>
        <div v-if="saveError" class="draft-alert" role="alert">
          <strong>{{ isEdit ? '更新失败：' : '保存失败：' }}</strong>{{ saveError }}
        </div>
      </form>
    </template>

    <template #footer>
      <button type="button" class="btn" :disabled="saving" @click="onClose">取消</button>
      <template v-if="!draft">
        <AppTooltip v-bind="glossaryTip('draft.generate')" :focusable="false">
          <button
            type="submit"
            form="eval-draft-source-form"
            class="btn btn-primary"
            :class="{ 'is-loading': generating }"
            :disabled="generating || !sourceId.trim()"
          >
            {{ generating ? '生成中…' : '生成草稿 →' }}
          </button>
        </AppTooltip>
      </template>
      <template v-else>
        <button v-if="!isEdit" type="button" class="btn btn-ghost" :disabled="saving" @click="backToSource">
          重新选择来源
        </button>
        <AppTooltip v-bind="glossaryTip('draft.save')" :focusable="false">
          <button
            type="button"
            class="btn btn-primary"
            :class="{ 'is-loading': saving }"
            :disabled="!canSave"
            @click="submit"
          >
            {{ isEdit ? (saving ? '正在更新…' : '保存修改') : (saving ? '正在保存…' : '保存为评测用例') }}
          </button>
        </AppTooltip>
      </template>
    </template>
  </AppModal>
</template>

<style scoped>
.draft-source-form,
.draft-form {
  display: flex;
  flex-direction: column;
  gap: 13px;
}

.draft-source-fieldset {
  margin: 0;
  padding: 0;
  border: none;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.draft-source-fieldset legend {
  padding: 0;
  margin-bottom: 2px;
}

.draft-source-options {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.draft-source-option {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 10px;
  border: 1px solid var(--border-soft);
  border-radius: 8px;
  background: rgba(248, 243, 232, .6);
  cursor: pointer;
  transition: border-color var(--dur-fast) ease, background var(--dur-fast) ease;
}

.draft-source-option:hover {
  border-color: var(--border-strong);
}

.draft-source-option.is-checked {
  border-color: var(--primary-line);
  background: var(--primary-soft);
}

.draft-source-option-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.draft-source-option-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text);
}

.draft-source-option-desc {
  font-size: 10.5px;
  line-height: 1.45;
  color: var(--text-muted);
}

.draft-loading {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 10px 12px;
  border: 1px dashed var(--border);
  border-radius: var(--radius-sm);
  background: rgba(248, 243, 232, .55);
  font-size: 12.5px;
  color: var(--text-muted);
}

.draft-alert {
  padding: 9px 11px;
  border: 1px solid var(--danger-line);
  border-radius: var(--radius-sm);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.draft-warn {
  padding: 8px 10px;
  border: 1px solid var(--warning-line);
  border-radius: var(--radius-sm);
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.draft-conflict {
  padding: 8px 10px;
  border: 1px solid var(--warning-line);
  border-radius: var(--radius-sm);
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.eval-draft-meta {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 11px 12px;
  border: 1px solid var(--border-soft);
  border-left: 3px solid var(--primary);
  border-radius: 8px;
  background:
    linear-gradient(90deg, rgba(20, 26, 46, .026) 1px, transparent 1px) 0 0 / 22px 100%,
    rgba(248, 243, 232, .66);
}

.draft-meta-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.draft-meta-query {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 6px;
  padding-top: 6px;
  border-top: 1px dotted var(--border);
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.draft-meta-query-label {
  flex-shrink: 0;
  font-size: 9px;
  letter-spacing: .06em;
  color: var(--accent);
}

.draft-redaction {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding-top: 7px;
  border-top: 1px dotted var(--border);
}

.draft-redaction-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 4px 10px;
}

.draft-redaction-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text);
}

.draft-redaction-note {
  font-size: 11px;
  color: var(--text-faint);
}

.draft-redaction-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.draft-form-grid {
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
}

.draft-form-grid .span-2 {
  grid-column: 1 / -1;
}

.field-error {
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--danger);
}

.input.is-invalid,
.textarea.is-invalid {
  border-color: var(--danger);
  background: #fff9f8;
}

.draft-check-field {
  justify-content: flex-start;
}

.draft-check {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--text);
  cursor: pointer;
}

.draft-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 11px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .52);
}

.draft-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.draft-section-title {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0;
  font-family: var(--font-mono);
  font-size: 10px;
  font-weight: 600;
  letter-spacing: .1em;
  color: var(--accent);
}

.draft-section-title .count {
  padding: 1px 6px;
  border: 1px solid var(--border);
  border-radius: var(--radius-pill);
  font-size: 9px;
  font-weight: 500;
  color: var(--text-muted);
}

.draft-turns {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.draft-turn-row {
  display: flex;
  align-items: flex-start;
  gap: 7px;
}

.draft-turn-row .turn-no {
  flex-shrink: 0;
  padding-top: 8px;
  font-size: 9.5px;
  color: var(--accent);
}

.draft-turn-input {
  min-height: 46px;
  flex: 1;
  min-width: 0;
}

.draft-turn-remove {
  flex-shrink: 0;
  margin-top: 2px;
}

.draft-advanced {
  padding: 10px 11px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
}

.draft-advanced summary {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
  cursor: pointer;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-muted);
}

.draft-advanced[open] summary {
  margin-bottom: 9px;
}

.draft-advanced-body {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.draft-json {
  min-height: 190px;
  font-size: 11.5px;
}

.draft-advanced-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

@media (max-width: 720px) {
  .draft-source-options {
    grid-template-columns: 1fr;
  }

  .draft-form-grid {
    grid-template-columns: 1fr;
  }

  .draft-turn-row {
    flex-wrap: wrap;
  }

  .draft-turn-remove {
    margin-left: 26px;
  }
}
</style>
