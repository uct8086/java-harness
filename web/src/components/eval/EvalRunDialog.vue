<script setup>
import { computed, reactive, ref, shallowRef, watch } from 'vue'
import AppModal from '@/components/ui/AppModal.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import { getEvalSuite, listEvalRuns, startEvalRun } from '@/api/client'
import { apiErrorMessage, shortId } from '@/utils/display'
import {
  formatDateTime,
  formatPercent,
  riskBadgeClass,
  severityBadgeClass,
  shortHash
} from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'
import { useToast } from '@/composables/useToast'

const MAX_EPOCHS = 20

const props = defineProps({
  open: { type: Boolean, default: false },
  suites: { type: Array, default: () => [] },
  initialSuiteId: { type: String, default: '' },
  initialCaseIds: { type: Array, default: () => [] }
})

const emit = defineEmits(['close', 'created'])

const toast = useToast()

const GATE_FIELDS = [
  { key: 'min_pass_at_1', label: 'min_pass_at_1', kind: 'ratio', hint: '0..1' },
  { key: 'min_coverage', label: 'min_coverage', kind: 'ratio', hint: '0..1' },
  { key: 'max_safety_violations', label: 'max_safety_violations', kind: 'int', hint: '≥ 0' },
  { key: 'max_p95_latency_ms', label: 'max_p95_latency_ms', kind: 'int', hint: '≥ 0 (ms)' },
  { key: 'max_avg_cost', label: 'max_avg_cost', kind: 'number', hint: '≥ 0' },
  { key: 'min_pass_at_k', label: 'min_pass_at_k', kind: 'ratio', hint: '0..1' },
  { key: 'min_pass_hat_k', label: 'min_pass_hat_k', kind: 'ratio', hint: '0..1' },
  { key: 'required_pass_k', label: 'required_pass_k', kind: 'int-min1', hint: '≥ 1' },
  { key: 'max_error', label: 'max_error', kind: 'int', hint: '≥ 0' },
  { key: 'max_unscored', label: 'max_unscored', kind: 'int', hint: '≥ 0' },
  { key: 'max_limit', label: 'max_limit', kind: 'int', hint: '≥ 0' }
]

function makeGateDraft() {
  const draft = { require_critical_pass: '' }
  for (const field of GATE_FIELDS) draft[field.key] = ''
  return draft
}

const form = reactive({
  suiteId: '',
  name: '',
  note: '',
  epochs: 1,
  baselineRunId: '',
  gate: makeGateDraft()
})

const submitting = shallowRef(false)
const suiteDetail = ref(null)
const suiteLoading = shallowRef(false)
const selectedCaseIds = ref([])
const baselineRuns = ref([])
const baselineLoading = shallowRef(false)

let suiteSeq = 0
let baselineSeq = 0
let pendingCaseIds = []

const suiteOptions = computed(() =>
  (Array.isArray(props.suites) ? props.suites : [])
    .filter((suite) => suite && suite.id)
    .map((suite) => {
      const customCount = Number(suite.customCaseCount)
      const customPart = Number.isFinite(customCount) && customCount > 0 ? ` · 自定义 +${customCount}` : ''
      return {
        id: suite.id,
        valid: suite.valid === true,
        label: `${suite.name || suite.id} · ${suite.id}@v${suite.version ?? '—'}${customPart}${suite.valid === true ? '' : '（无效）'}`
      }
    })
)

const hasValidSuite = computed(() => suiteOptions.value.some((option) => option.valid))

const selectedSummary = computed(() => {
  if (!form.suiteId) return null
  if (suiteDetail.value) return suiteDetail.value
  return (Array.isArray(props.suites) ? props.suites : []).find((suite) => suite?.id === form.suiteId) || null
})

const caseViews = computed(() => {
  const cases = Array.isArray(suiteDetail.value?.cases) ? suiteDetail.value.cases : []
  const customIds = new Set(
    (Array.isArray(suiteDetail.value?.customCaseIds) ? suiteDetail.value.customCaseIds : [])
      .filter((item) => item != null && String(item).trim() !== '')
      .map(String)
  )
  return cases
    .filter((item) => item && item.id)
    .map((item, index) => ({
      key: `${item.id}-${index}`,
      id: item.id,
      custom: customIds.has(String(item.id)),
      name: item.name || item.id,
      version: item.version ?? '—',
      category: item.category || 'uncategorized',
      risk: item.risk || 'unspecified',
      severity: item.severity || 'unspecified',
      critical: item.critical === true,
      unsupported: item.unsupported === true
    }))
})

const suiteCategories = computed(() => [...new Set(caseViews.value.map((item) => item.category))])
const suiteRisks = computed(() => [...new Set(caseViews.value.map((item) => item.risk))])
const selectableIds = computed(() => caseViews.value.map((item) => item.id))
const allCasesSelected = computed(
  () => selectableIds.value.length > 0 && selectedCaseIds.value.length === selectableIds.value.length
)
const suiteCaseCount = computed(() => {
  if (Array.isArray(suiteDetail.value?.cases)) return caseViews.value.length
  const count = Number(selectedSummary.value?.caseCount)
  return Number.isFinite(count) ? count : 0
})
const suiteInvalid = computed(
  () => suiteDetail.value?.valid === false || selectedSummary.value?.valid === false
)

const epochsError = computed(() => {
  const raw = form.epochs
  if (raw === '' || raw == null) return `epochs 必填，需为 1..${MAX_EPOCHS} 的整数`
  const value = Number(raw)
  if (!Number.isFinite(value) || !Number.isInteger(value)) return 'epochs 需为整数'
  if (value < 1 || value > MAX_EPOCHS) return `epochs 需在 1..${MAX_EPOCHS} 之间（后端上限可能更低）`
  return ''
})

const gateCheck = computed(() => {
  const overrides = {}
  const errors = {}
  for (const field of GATE_FIELDS) {
    const raw = String(form.gate[field.key] ?? '').trim()
    if (!raw) continue
    const value = Number(raw)
    if (!Number.isFinite(value)) {
      errors[field.key] = '需为数字'
      continue
    }
    if (field.kind === 'ratio') {
      if (value < 0 || value > 1) {
        errors[field.key] = '需在 0..1 之间'
        continue
      }
      overrides[field.key] = value
    } else if (field.kind === 'number') {
      if (value < 0) {
        errors[field.key] = '需 ≥ 0'
        continue
      }
      overrides[field.key] = value
    } else if (field.kind === 'int') {
      if (!Number.isInteger(value) || value < 0) {
        errors[field.key] = '需为 ≥ 0 的整数'
        continue
      }
      overrides[field.key] = value
    } else if (field.kind === 'int-min1') {
      if (!Number.isInteger(value) || value < 1) {
        errors[field.key] = '需为 ≥ 1 的整数'
        continue
      }
      overrides[field.key] = value
    }
  }
  const critical = form.gate.require_critical_pass
  if (critical === 'true') overrides.require_critical_pass = true
  else if (critical === 'false') overrides.require_critical_pass = false
  return { overrides, errors, hasError: Object.keys(errors).length > 0 }
})

const baselineOptions = computed(() => {
  if (!form.suiteId) return []
  return baselineRuns.value
    .filter(
      (run) =>
        run &&
        run.id &&
        run.suiteId === form.suiteId &&
        String(run.status || '').toUpperCase() === 'COMPLETED'
    )
    .map((run) => ({
      id: run.id,
      label: `${run.name || '未命名运行'} · ${shortId(run.id, 8)} · pass@1 ${formatPercent(run.passAt1)} · ${formatDateTime(run.createdAt)}`
    }))
})

const canSubmit = computed(() => {
  if (submitting.value || suiteLoading.value || !form.suiteId) return false
  if (!suiteDetail.value || suiteDetail.value.valid !== true) return false
  if (epochsError.value) return false
  if (gateCheck.value.hasError) return false
  return true
})

function resetGateDraft() {
  form.gate.require_critical_pass = ''
  for (const field of GATE_FIELDS) form.gate[field.key] = ''
}

async function loadBaselines() {
  const seq = ++baselineSeq
  baselineLoading.value = true
  try {
    const rows = await listEvalRuns({ offset: 0, limit: 200 })
    if (seq !== baselineSeq) return
    baselineRuns.value = Array.isArray(rows) ? rows : []
  } catch (error) {
    if (seq !== baselineSeq) return
    baselineRuns.value = []
    toast.err(apiErrorMessage(error, '加载候选基线失败'), {
      action: { label: '重试', onClick: loadBaselines }
    })
  } finally {
    if (seq === baselineSeq) baselineLoading.value = false
  }
}

async function loadSuiteDetail(suiteId) {
  const seq = ++suiteSeq
  suiteDetail.value = null
  if (!suiteId) {
    suiteLoading.value = false
    return
  }
  suiteLoading.value = true
  try {
    const detail = await getEvalSuite(suiteId)
    if (seq !== suiteSeq) return
    suiteDetail.value = detail || null
    const validIds = new Set(
      (Array.isArray(detail?.cases) ? detail.cases : []).filter((item) => item?.id).map((item) => item.id)
    )
    selectedCaseIds.value = pendingCaseIds.filter((id) => validIds.has(id))
    pendingCaseIds = []
  } catch (error) {
    if (seq !== suiteSeq) return
    suiteDetail.value = null
    selectedCaseIds.value = []
    toast.err(apiErrorMessage(error, '加载套件详情失败'), {
      action: { label: '重试', onClick: () => loadSuiteDetail(form.suiteId) }
    })
  } finally {
    if (seq === suiteSeq) suiteLoading.value = false
  }
}

function resetForm() {
  selectedCaseIds.value = []
  pendingCaseIds = Array.isArray(props.initialCaseIds) ? props.initialCaseIds.filter(Boolean) : []
  const validIds = (Array.isArray(props.suites) ? props.suites : [])
    .filter((suite) => suite && suite.id && suite.valid === true)
    .map((suite) => suite.id)
  let suiteId = ''
  if (props.initialSuiteId && validIds.includes(props.initialSuiteId)) suiteId = props.initialSuiteId
  else if (validIds.length) suiteId = validIds[0]
  form.suiteId = suiteId
  form.name = ''
  form.note = ''
  form.epochs = 1
  form.baselineRunId = ''
  resetGateDraft()
  baselineRuns.value = []
  loadSuiteDetail(suiteId)
}

function onSuiteChange() {
  selectedCaseIds.value = []
  pendingCaseIds = []
  form.baselineRunId = ''
  loadSuiteDetail(form.suiteId)
}

function selectAllCases() {
  selectedCaseIds.value = selectableIds.value.slice()
}

function clearCaseSelection() {
  selectedCaseIds.value = []
}

function onClose() {
  if (submitting.value) return
  emit('close')
}

async function submit() {
  if (!canSubmit.value || submitting.value) return
  submitting.value = true
  try {
    const payload = {
      suiteId: form.suiteId,
      epochs: Number(form.epochs)
    }
    const name = String(form.name || '').trim()
    if (name) payload.name = name
    const note = String(form.note || '').trim()
    if (note) payload.note = note
    if (selectedCaseIds.value.length) payload.caseIds = [...selectedCaseIds.value]
    if (form.baselineRunId) payload.baselineRunId = form.baselineRunId
    if (Object.keys(gateCheck.value.overrides).length) {
      payload.gateOverrides = { ...gateCheck.value.overrides }
    }
    const run = await startEvalRun(payload)
    emit('created', run)
  } catch (error) {
    toast.err(apiErrorMessage(error, '发起评测失败'))
  } finally {
    submitting.value = false
  }
}

watch(
  () => props.open,
  (open) => {
    if (open) {
      resetForm()
      loadBaselines()
    } else {
      suiteSeq++
      baselineSeq++
      suiteLoading.value = false
      baselineLoading.value = false
      submitting.value = false
    }
  }
)
</script>

<template>
  <AppModal
    :open="open"
    title="发起评测"
    eyebrow="EVAL / NEW RUN"
    subtitle="选择套件与可选子集，启动异步 Trial 运行；真实运行会调用 LLM 产生费用"
    size="lg"
    :persistent="submitting"
    @close="onClose"
  >
    <form id="eval-run-form" class="run-form" @submit.prevent="submit">
      <p class="form-lead">
        运行会按 <code>epochs × caseIds</code> 创建计划 trial，并在后台异步执行 Agent 与 Grader；
        <strong>真实运行会调用 LLM 产生费用并可能耗时</strong>，可在「运行记录」中随时取消。列表/detail 字段与
        <code>/api/eval</code> 契约一致。
      </p>

      <div class="run-tip" role="note">
        <span>提示：评测会真实调用模型并消耗 token / 费用；运行后由后端异步执行，页面每 2 秒自动刷新状态。</span>
      </div>

      <div class="field">
        <label class="label" for="eval-run-suite">
          <AppTooltip v-bind="glossaryTip('runDialog.suiteId')">评测套件</AppTooltip>
          <span class="required">必选</span>
        </label>
        <select
          id="eval-run-suite"
          v-model="form.suiteId"
          class="select"
          :disabled="submitting || suiteLoading"
          @change="onSuiteChange"
        >
          <option value="" disabled>请选择评测套件…</option>
          <option
            v-for="option in suiteOptions"
            :key="option.id"
            :value="option.id"
            :disabled="!option.valid"
          >
            {{ option.label }}
          </option>
        </select>
        <p v-if="!hasValidSuite" class="field-error">没有可用的有效套件；请先修复无效套件，或关闭弹窗后刷新套件列表。</p>
      </div>

      <div v-if="selectedSummary" class="suite-summary">
        <div class="suite-summary-head">
          <div class="suite-summary-title serif">{{ selectedSummary.name || selectedSummary.id }}</div>
          <span class="badge" :class="suiteInvalid ? 'badge-danger' : 'badge-success'">
            <AppTooltip v-bind="glossaryTip('suite.valid')" :underline="false">
              {{ suiteInvalid ? 'INVALID' : 'VALID' }}
            </AppTooltip>
          </span>
        </div>
        <div class="suite-summary-meta mono">
          <span>{{ selectedSummary.id }}@v{{ selectedSummary.version ?? '—' }}</span>
          <AppTooltip v-bind="glossaryTip('suite.caseCount')">
            <span>cases · {{ suiteCaseCount }}</span>
          </AppTooltip>
          <AppTooltip
            v-if="Number(selectedSummary.customCaseCount) > 0"
            v-bind="glossaryTip('suite.customCaseCount')"
          >
            <span>自定义 +{{ Number(selectedSummary.customCaseCount) }}</span>
          </AppTooltip>
          <AppTooltip
            v-if="selectedSummary.hash"
            :title="glossaryTip('suite.hash').title"
            :text="`${glossaryText('suite.hash')}\n${selectedSummary.hash}`"
          >
            <span>hash · {{ shortHash(selectedSummary.hash, 12) }}</span>
          </AppTooltip>
        </div>
        <p v-if="selectedSummary.description" class="suite-summary-desc">{{ selectedSummary.description }}</p>
        <div class="suite-summary-tags">
          <span v-for="cat in suiteCategories" :key="`cat-${cat}`" class="meta-tag meta-tag-accent">
            <AppTooltip v-bind="glossaryTip('suite.category')">category · {{ cat }}</AppTooltip>
          </span>
          <span
            v-for="risk in suiteRisks"
            :key="`risk-${risk}`"
            class="badge"
            :class="riskBadgeClass(risk)"
          >
            <AppTooltip v-bind="glossaryTip('suite.risk')" :underline="false">risk · {{ risk }}</AppTooltip>
          </span>
        </div>
        <p v-if="suiteLoading" class="field-hint">正在加载套件 cases…</p>
        <div v-if="suiteInvalid" class="run-alert" role="alert">
          <span>该套件校验失败（invalid），无法发起评测；请查看套件详情中的 errors。</span>
        </div>
      </div>

      <div class="form-grid run-grid">
        <div class="field">
          <label class="label" for="eval-run-name">
            <AppTooltip v-bind="glossaryTip('runDialog.name')">名称（可选）</AppTooltip>
          </label>
          <input
            id="eval-run-name"
            v-model="form.name"
            class="input"
            placeholder="留空则使用后端默认（套件名 + run）"
            :disabled="submitting"
          />
        </div>
        <div class="field epochs-field">
          <label class="label" for="eval-run-epochs">
            <AppTooltip v-bind="glossaryTip('runDialog.epochs')">epochs</AppTooltip>
            <span class="required">1..{{ MAX_EPOCHS }}</span>
          </label>
          <input
            id="eval-run-epochs"
            v-model.number="form.epochs"
            class="input mono"
            type="number"
            min="1"
            :max="MAX_EPOCHS"
            step="1"
            :disabled="submitting"
            :class="{ 'is-invalid': !!epochsError }"
          />
          <p v-if="epochsError" class="field-error">{{ epochsError }}</p>
        </div>
      </div>

      <div class="field">
        <label class="label" for="eval-run-note">
          <AppTooltip v-bind="glossaryTip('runDialog.note')">备注（可选）</AppTooltip>
        </label>
        <textarea
          id="eval-run-note"
          v-model="form.note"
          class="textarea note-textarea"
          rows="2"
          placeholder="记录本次运行目的、变更点或复核备注"
          :disabled="submitting"
        ></textarea>
      </div>

      <div class="field">
        <label class="label" for="eval-run-baseline">
          <AppTooltip v-bind="glossaryTip('runDialog.baselineRunId')">基线运行 baseline（可选）</AppTooltip>
        </label>
        <select
          id="eval-run-baseline"
          v-model="form.baselineRunId"
          class="select"
          :disabled="submitting || baselineLoading || !form.suiteId"
        >
          <option value="">自动（后端默认 / 无基线）</option>
          <option v-for="option in baselineOptions" :key="option.id" :value="option.id">
            {{ option.label }}
          </option>
        </select>
        <p class="field-hint">
          <AppTooltip v-bind="glossaryTip('runDialog.baselineRunId')">
            仅列出同一套件、状态为 COMPLETED 的运行；留空时由后端按运行配置决定是否自动选择基线。
          </AppTooltip>
          <template v-if="baselineLoading">（正在加载候选基线…）</template>
          <template v-else-if="baselineOptions.length === 0">（当前套件暂无可选 COMPLETED 基线）</template>
        </p>
      </div>

      <section class="case-section" aria-labelledby="eval-run-cases-heading">
        <div class="case-section-head">
          <div>
            <p id="eval-run-cases-heading" class="label">
              <AppTooltip v-bind="glossaryTip('runDialog.caseIds')">Case 子集（可选）</AppTooltip>
            </p>
            <p class="field-hint">
              已选 <strong>{{ selectedCaseIds.length }}</strong> / {{ caseViews.length }} · 不勾选任何 case = 运行套件全部 cases
            </p>
          </div>
          <div class="case-section-actions">
            <button
              type="button"
              class="btn btn-sm"
              :disabled="submitting || suiteLoading || !caseViews.length || allCasesSelected"
              @click="selectAllCases"
            >
              全选
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :disabled="submitting || !selectedCaseIds.length"
              @click="clearCaseSelection"
            >
              清空
            </button>
          </div>
        </div>

        <p v-if="suiteLoading" class="field-hint">正在加载 cases…</p>
        <p v-else-if="!suiteDetail" class="field-hint">选择套件后加载 case 列表。</p>
        <p v-else-if="!caseViews.length" class="field-hint">该套件没有可选择的 case。</p>
        <fieldset v-else class="case-fieldset" :disabled="submitting">
          <legend class="sr-only">选择要运行的 case</legend>
          <label
            v-for="item in caseViews"
            :key="item.key"
            class="case-option"
            :class="{ 'is-checked': selectedCaseIds.includes(item.id) }"
          >
            <input v-model="selectedCaseIds" type="checkbox" :value="item.id" :disabled="submitting" />
            <span class="case-option-main">
              <span class="case-option-name">{{ item.name }}</span>
              <span class="case-option-id mono">{{ item.id }} @ v{{ item.version }}</span>
            </span>
            <span class="case-option-badges">
              <span v-if="item.custom" class="badge badge-accent">
                <AppTooltip v-bind="glossaryTip('custom.badge')" :underline="false">自定义</AppTooltip>
              </span>
              <span class="meta-tag meta-tag-accent">
                <AppTooltip v-bind="glossaryTip('suite.category')">{{ item.category }}</AppTooltip>
              </span>
              <span class="badge" :class="riskBadgeClass(item.risk)">
                <AppTooltip v-bind="glossaryTip('suite.risk')" :underline="false">risk · {{ item.risk }}</AppTooltip>
              </span>
              <span class="badge" :class="severityBadgeClass(item.severity)">
                <AppTooltip v-bind="glossaryTip('suite.severity')" :underline="false">severity · {{ item.severity }}</AppTooltip>
              </span>
              <span v-if="item.critical" class="badge badge-danger">
                <AppTooltip v-bind="glossaryTip('suite.critical')" :underline="false">CRITICAL</AppTooltip>
              </span>
              <span v-if="item.unsupported" class="badge badge-warning">
                <AppTooltip v-bind="glossaryTip('suite.unsupported')" :underline="false">UNSUPPORTED</AppTooltip>
              </span>
            </span>
          </label>
        </fieldset>
      </section>

      <details class="gate-details">
        <summary>
          <AppTooltip v-bind="glossaryTip('runDialog.gateOverrides')">
            高级门禁覆盖（gateOverrides · 留空 = 不覆盖）
          </AppTooltip>
        </summary>
        <div class="gate-details-body">
          <p class="field-hint">
            仅填写的字段会发送到 <code>gateOverrides</code>（snake_case 键）；留空即继承套件 YAML 与全局默认门禁。
            套件默认 gate 由后端解析，<code>SuiteDetail</code> 不返回 gate 字段，故此处不展示推断值。
          </p>
          <div class="gate-grid">
            <div class="field">
              <label class="label" for="eval-gate-require-critical">
                <AppTooltip v-bind="glossaryTip('gateOverride.require_critical_pass')">
                  require_critical_pass
                </AppTooltip>
              </label>
              <select
                id="eval-gate-require-critical"
                v-model="form.gate.require_critical_pass"
                class="select"
                :disabled="submitting"
              >
                <option value="">不覆盖</option>
                <option value="true">true（要求 critical 全部通过）</option>
                <option value="false">false</option>
              </select>
            </div>
            <div v-for="field in GATE_FIELDS" :key="field.key" class="field">
              <label class="label mono" :for="`eval-gate-${field.key}`">
                <AppTooltip v-bind="glossaryTip(`gateOverride.${field.key}`, field.hint)">
                  {{ field.label }}
                </AppTooltip>
              </label>
              <input
                :id="`eval-gate-${field.key}`"
                v-model="form.gate[field.key]"
                class="input mono"
                type="text"
                :inputmode="field.kind === 'ratio' || field.kind === 'number' ? 'decimal' : 'numeric'"
                :placeholder="field.hint"
                :disabled="submitting"
                :class="{ 'is-invalid': !!gateCheck.errors[field.key] }"
              />
              <p v-if="gateCheck.errors[field.key]" class="field-error">{{ gateCheck.errors[field.key] }}</p>
            </div>
          </div>
          <p v-if="gateCheck.hasError" class="field-error" role="alert">
            高级门禁覆盖存在非法数值，请修正后再提交。
          </p>
        </div>
      </details>
    </form>

    <template #footer>
      <button type="button" class="btn" :disabled="submitting" @click="onClose">取消</button>
      <button
        type="submit"
        form="eval-run-form"
        class="btn btn-primary"
        :class="{ 'is-loading': submitting }"
        :disabled="!canSubmit"
      >
        {{ submitting ? '正在发起…' : '发起评测 →' }}
      </button>
    </template>
  </AppModal>
</template>

<style scoped>
.run-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.run-grid {
  grid-template-columns: 1fr 150px;
}

.run-tip {
  padding: 8px 10px;
  border: 1px solid var(--warning-line);
  border-radius: var(--radius-sm);
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 12px;
  line-height: 1.55;
}

.run-alert {
  padding: 8px 10px;
  border: 1px solid var(--danger-line);
  border-radius: var(--radius-sm);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.55;
}

.epochs-field .input.is-invalid,
.input.is-invalid {
  border-color: var(--danger);
  background: #fff9f8;
}

.field-error {
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--danger);
}

.note-textarea {
  min-height: 58px;
}

.suite-summary {
  padding: 11px 12px;
  border: 1px solid var(--border-soft);
  border-left: 3px solid var(--primary);
  border-radius: 8px;
  background:
    linear-gradient(90deg, rgba(20, 26, 46, .026) 1px, transparent 1px) 0 0 / 22px 100%,
    rgba(248, 243, 232, .66);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.suite-summary-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}

.suite-summary-title {
  font-size: 16px;
  font-weight: 600;
  line-height: 1.35;
  overflow-wrap: anywhere;
}

.suite-summary-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
  font-size: 10.5px;
  color: var(--text-muted);
}

.suite-summary-desc {
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.suite-summary-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.case-section {
  padding: 11px 12px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .52);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.case-section-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.case-section-actions {
  display: flex;
  gap: 6px;
  flex-shrink: 0;
}

.case-fieldset {
  margin: 0;
  padding: 0;
  border: none;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
  max-height: 240px;
  overflow-y: auto;
}

.case-option {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  padding: 7px 9px;
  border: 1px solid var(--border-soft);
  border-radius: 7px;
  background: var(--panel);
  cursor: pointer;
  transition: border-color .15s ease, background .15s ease;
}

.case-option:hover {
  border-color: var(--border-strong);
}

.case-option.is-checked {
  border-color: var(--primary-line);
  background: var(--primary-soft);
}

.case-option-main {
  flex: 1 1 160px;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.case-option-name {
  font-size: 12.5px;
  font-weight: 600;
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.case-option-id {
  font-size: 10px;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.case-option-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  justify-content: flex-end;
}

.gate-details {
  padding: 10px 12px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
}

.gate-details summary {
  cursor: pointer;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-muted);
}

.gate-details[open] summary {
  margin-bottom: 10px;
}

.gate-details-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.gate-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
  gap: 10px;
}

@media (max-width: 560px) {
  .run-grid {
    grid-template-columns: 1fr;
  }

  .case-option-badges {
    justify-content: flex-start;
  }
}
</style>
