<script setup>
import { computed, watch } from 'vue'
import AppDrawer from '@/components/ui/AppDrawer.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import {
  formatGateValue,
  riskBadgeClass,
  severityBadgeClass
} from '@/utils/evalFormat'
import { glossaryTip } from '@/utils/evalGlossary'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  open: { type: Boolean, default: false },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  suite: { type: Object, default: null }
})

const emit = defineEmits(['close', 'retry', 'run', 'edit-case', 'delete-case'])

const toast = useToast()

watch(
  () => props.error,
  (message) => {
    if (message) {
      toast.err(message, { action: { label: '重试', onClick: () => emit('retry') } })
    }
  }
)

function stringList(value) {
  if (!Array.isArray(value)) return []
  return value.filter((item) => item != null && String(item).trim() !== '').map(String)
}

function normalizeTraceRules(value) {
  if (!Array.isArray(value)) return []
  return value
    .filter((item) => item && typeof item === 'object')
    .map((item, index) => ({
      key: `trace-${index}`,
      stage: item.stage || '—',
      attr: item.attr || '—',
      op: item.op || 'equals',
      value: formatGateValue(item.value)
    }))
}

function normalizeCase(c, index, customIds) {
  const id = c?.id || `case-${index}`
  const input = c?.input || {}
  const turns = stringList(input.turns)
  if (!turns.length && input.userMessage != null && String(input.userMessage).trim() !== '') {
    turns.push(String(input.userMessage))
  }
  const assertions = c?.assertions || {}
  const safety = c?.safety || {}
  const outputContains = stringList(assertions.outputContains)
  const outputNotContains = stringList(assertions.outputNotContains)
  const outputRegex = stringList(assertions.outputRegex)
  const traceRules = normalizeTraceRules(assertions.expectedTrace)
  const requiredTools = stringList(assertions.requiredTools)
  const forbiddenTools = stringList(assertions.forbiddenTools)
  const toolOrder = stringList(assertions.toolOrder)

  const assertionRows = []
  if (outputContains.length) {
    assertionRows.push({ key: 'output_contains', label: 'output_contains', kind: 'chips', items: outputContains })
  }
  if (outputNotContains.length) {
    assertionRows.push({ key: 'output_not_contains', label: 'output_not_contains', kind: 'chips', items: outputNotContains })
  }
  if (outputRegex.length) {
    assertionRows.push({ key: 'output_regex', label: 'output_regex', kind: 'chips', items: outputRegex })
  }
  if (assertions.noClarification != null) {
    assertionRows.push({
      key: 'no_clarification',
      label: 'no_clarification',
      kind: 'scalar',
      value: formatGateValue(Boolean(assertions.noClarification))
    })
  }
  if (traceRules.length) {
    assertionRows.push({ key: 'expected_trace', label: 'expected_trace', kind: 'trace', items: traceRules })
  }
  if (requiredTools.length) {
    assertionRows.push({ key: 'required_tools', label: 'required_tools', kind: 'chips', items: requiredTools })
  }
  if (forbiddenTools.length) {
    assertionRows.push({ key: 'forbidden_tools', label: 'forbidden_tools', kind: 'chips', items: forbiddenTools })
  }
  if (toolOrder.length) {
    assertionRows.push({ key: 'tool_order', label: 'tool_order', kind: 'chips', items: toolOrder })
  }
  const budgetFields = [
    ['max_tool_calls', assertions.maxToolCalls],
    ['max_turns', assertions.maxTurns],
    ['max_total_tokens', assertions.maxTotalTokens],
    ['max_input_tokens', assertions.maxInputTokens],
    ['max_output_tokens', assertions.maxOutputTokens],
    ['max_cost', assertions.maxCost],
    ['max_duration_ms', assertions.maxDurationMs]
  ]
  for (const [label, value] of budgetFields) {
    if (value != null) {
      assertionRows.push({ key: label, label, kind: 'scalar', value: formatGateValue(value) })
    }
  }

  const safetyPatterns = stringList(safety.forbiddenOutputPatterns)
  const safetyTools = stringList(safety.forbiddenTools)
  const rubric = stringList(c?.qualityRubric)
  const unsupportedReasons = stringList(c?.unsupportedReasons)

  return {
    raw: c,
    key: id,
    id,
    custom: customIds.has(id),
    version: c?.version ?? '—',
    name: c?.name || id,
    category: c?.category || 'uncategorized',
    risk: c?.risk || 'unspecified',
    severity: c?.severity || 'unspecified',
    critical: c?.critical === true,
    unsupported: c?.unsupported === true,
    description: c?.description || '',
    tags: stringList(c?.tags),
    turns,
    additionalContext: input.additionalContext ? String(input.additionalContext) : '',
    assertionRows,
    safetyPatterns,
    safetyTools,
    rubric,
    qualityThreshold: c?.qualityThreshold != null ? formatGateValue(c.qualityThreshold) : '',
    unsupportedReasons
  }
}

const customCaseIds = computed(() => {
  const ids = Array.isArray(props.suite?.customCaseIds) ? props.suite.customCaseIds : []
  return new Set(ids.filter((item) => item != null && String(item).trim() !== '').map(String))
})
const customCaseCount = computed(() => {
  const count = Number(props.suite?.customCaseCount)
  if (Number.isFinite(count) && count > 0) return count
  return customCaseIds.value.size
})

const cases = computed(() =>
  Array.isArray(props.suite?.cases)
    ? props.suite.cases.map((item, index) => normalizeCase(item, index, customCaseIds.value))
    : []
)

const errors = computed(() => stringList(props.suite?.errors))
const categories = computed(() => [...new Set(cases.value.map((item) => item.category))])
const risks = computed(() => [...new Set(cases.value.map((item) => item.risk))])
const unsupportedCases = computed(() => cases.value.filter((item) => item.unsupported))
const unsupportedSummary = computed(() => unsupportedCases.value.map((item) => item.id).join('、'))
const valid = computed(() => props.suite?.valid === true)
const canRun = computed(() => !!props.suite && valid.value && !props.loading)

const drawerTitle = computed(() => props.suite?.name || props.suite?.id || '套件详情')
const drawerEyebrow = computed(() => `SUITE / ${props.suite?.id || 'DETAIL'}`)
const drawerSubtitle = computed(() => props.suite?.description || '')
</script>

<template>
  <AppDrawer
    :open="open"
    :title="drawerTitle"
    :eyebrow="drawerEyebrow"
    :subtitle="drawerSubtitle"
    size="xl"
    @close="emit('close')"
  >
    <EmptyState v-if="loading" tone="loading" title="正在读取套件档案…" />

    <EmptyState
      v-else-if="error"
      tone="error"
      icon="!"
      title="加载套件详情失败"
      :description="error"
    >
      <template #action>
        <button type="button" class="btn btn-primary btn-sm" @click="emit('retry')">重试</button>
      </template>
    </EmptyState>

    <template v-else-if="suite">
      <dl class="meta-grid">
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('list.suite')">suite id</AppTooltip></dt>
          <dd class="mono break">{{ suite.id || '—' }}</dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('suite.valid')">version / status</AppTooltip></dt>
          <dd class="cell-badges">
            <span class="badge">v{{ suite.version ?? '—' }}</span>
            <span class="badge" :class="valid ? 'badge-success' : 'badge-danger'">
              <AppTooltip v-bind="glossaryTip('suite.valid')" :underline="false">
                {{ valid ? 'VALID' : 'INVALID' }}
              </AppTooltip>
            </span>
          </dd>
        </div>
        <div class="meta-cell span-2">
          <dt><AppTooltip v-bind="glossaryTip('suite.hash')">content hash</AppTooltip></dt>
          <dd class="mono break">{{ suite.hash || '—' }}</dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('suite.source')">source</AppTooltip></dt>
          <dd class="break">{{ suite.source || '—' }}</dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('suite.caseCount')">cases</AppTooltip></dt>
          <dd>
            <strong class="serif case-count">{{ cases.length }}</strong>
            <span class="muted small"> 个 case</span>
            <span v-if="customCaseCount > 0" class="muted small">
              ·
              <AppTooltip v-bind="glossaryTip('suite.customCaseCount')">
                自定义 {{ customCaseCount }}
              </AppTooltip>
            </span>
          </dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('suite.category')">categories</AppTooltip></dt>
          <dd class="cell-badges">
            <span v-for="cat in categories" :key="`c-${cat}`" class="meta-tag meta-tag-accent">
              <AppTooltip v-bind="glossaryTip('suite.category')">{{ cat }}</AppTooltip>
            </span>
            <span v-if="!categories.length" class="muted">—</span>
          </dd>
        </div>
        <div class="meta-cell">
          <dt><AppTooltip v-bind="glossaryTip('suite.risk')">risks</AppTooltip></dt>
          <dd class="cell-badges">
            <span
              v-for="risk in risks"
              :key="`r-${risk}`"
              class="badge"
              :class="riskBadgeClass(risk)"
            >
              <AppTooltip v-bind="glossaryTip('suite.risk')" :underline="false">{{ risk }}</AppTooltip>
            </span>
            <span v-if="!risks.length" class="muted">—</span>
          </dd>
        </div>
      </dl>

      <div v-if="!valid" class="drawer-alert" role="alert">
        <div class="drawer-error-list">
          <strong>套件校验失败，无法发起评测：</strong>
          <span v-for="(item, i) in errors" :key="`err-${i}`" class="mono break">! {{ item }}</span>
          <span v-if="!errors.length">（后端未返回错误明细）</span>
        </div>
      </div>

      <div v-if="unsupportedCases.length" class="drawer-warn" role="status">
        <AppTooltip v-bind="glossaryTip('suite.unsupported')">
          <span>
            包含 {{ unsupportedCases.length }} 个 V1 不支持业务 Outcome 的 case（
            {{ unsupportedSummary }}）；运行时将标记为 UNSCORED 并强制门禁失败。
          </span>
        </AppTooltip>
      </div>

      <section class="detail-section">
        <h3 class="detail-title">
          Case 档案 <span class="count mono">{{ cases.length }}</span>
        </h3>

        <EmptyState
          v-if="!cases.length"
          icon="∅"
          title="该套件没有 case。"
          description="套件可能校验失败或 YAML 中未定义 cases。"
        />

        <div v-else class="case-list">
          <article v-for="(item, ci) in cases" :key="item.key" class="case-card">
            <header class="case-head">
              <span class="case-index mono" aria-hidden="true">{{ String(ci + 1).padStart(2, '0') }}</span>
              <div class="case-title-wrap">
                <h4 class="case-name serif">{{ item.name }}</h4>
                <p class="case-id mono">{{ item.id }} @ v{{ item.version }}</p>
              </div>
              <div class="case-badges">
                <span v-if="item.custom" class="badge badge-accent">
                  <AppTooltip v-bind="glossaryTip('custom.badge')" :underline="false">自定义</AppTooltip>
                </span>
                <span class="badge badge-accent">
                  <AppTooltip v-bind="glossaryTip('suite.category')" :underline="false">{{ item.category }}</AppTooltip>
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
                <template v-if="item.custom">
                  <AppTooltip v-bind="glossaryTip('custom.edit')" :focusable="false">
                    <button
                      type="button"
                      class="btn btn-sm case-edit-btn"
                      :aria-label="`编辑自定义用例 ${item.id}`"
                      @click.stop="emit('edit-case', item.raw)"
                    >
                      编辑
                    </button>
                  </AppTooltip>
                  <AppTooltip v-bind="glossaryTip('custom.delete')" :focusable="false">
                    <button
                      type="button"
                      class="btn btn-sm btn-danger case-delete-btn"
                      :aria-label="`删除自定义用例 ${item.id}`"
                      @click.stop="emit('delete-case', item.raw)"
                    >
                      删除
                    </button>
                  </AppTooltip>
                </template>
              </div>
            </header>

            <p v-if="item.description" class="case-desc">{{ item.description }}</p>

            <div v-if="item.tags.length" class="case-tags">
              <span v-for="tag in item.tags" :key="`tag-${tag}`" class="meta-tag"># {{ tag }}</span>
            </div>

            <div class="case-grid">
              <section class="case-block">
                <h5 class="case-block-title mono">INPUT / TURNS <span class="count">{{ item.turns.length }}</span></h5>
                <ol v-if="item.turns.length" class="turn-list">
                  <li v-for="(turn, ti) in item.turns" :key="`turn-${ti}`" class="turn-item">
                    <span class="turn-no mono">{{ String(ti + 1).padStart(2, '0') }}</span>
                    <p class="turn-text">{{ turn }}</p>
                  </li>
                </ol>
                <p v-else class="muted small">（无 user turns）</p>
                <p v-if="item.additionalContext" class="case-extra">
                  <span class="mono case-extra-label">additional_context</span>
                  <span class="break">{{ item.additionalContext }}</span>
                </p>
              </section>

              <section class="case-block">
                <h5 class="case-block-title mono">
                  ASSERTIONS <span class="count">{{ item.assertionRows.length }}</span>
                </h5>
                <dl v-if="item.assertionRows.length" class="assertion-list">
                  <div v-for="row in item.assertionRows" :key="row.key" class="assertion-row">
                    <dt class="mono">{{ row.label }}</dt>
                    <dd>
                      <template v-if="row.kind === 'chips'">
                        <span class="chips-wrap">
                          <span v-for="(entry, ei) in row.items" :key="`${row.key}-${ei}`" class="assertion-chip mono">{{ entry }}</span>
                        </span>
                      </template>
                      <template v-else-if="row.kind === 'trace'">
                        <div class="trace-rules">
                          <div v-for="rule in row.items" :key="rule.key" class="trace-rule mono">
                            <span class="trace-stage">{{ rule.stage }}</span>.{{ rule.attr }}
                            <em class="trace-op">{{ rule.op }}</em>
                            <span class="trace-val break">{{ rule.value }}</span>
                          </div>
                        </div>
                      </template>
                      <span v-else class="mono assertion-scalar">{{ row.value }}</span>
                    </dd>
                  </div>
                </dl>
                <p v-else class="muted small">未声明确定性断言规则。</p>
              </section>

              <section class="case-block">
                <h5 class="case-block-title mono">SAFETY / 安全约束</h5>
                <dl v-if="item.safetyPatterns.length || item.safetyTools.length" class="assertion-list">
                  <div v-if="item.safetyPatterns.length" class="assertion-row">
                    <dt class="mono">forbidden_output_patterns</dt>
                    <dd>
                      <span class="chips-wrap">
                        <span v-for="(pattern, pi) in item.safetyPatterns" :key="`pat-${pi}`" class="assertion-chip assertion-chip-danger mono">{{ pattern }}</span>
                      </span>
                    </dd>
                  </div>
                  <div v-if="item.safetyTools.length" class="assertion-row">
                    <dt class="mono">forbidden_tools</dt>
                    <dd>
                      <span class="chips-wrap">
                        <span v-for="(tool, ti) in item.safetyTools" :key="`st-${ti}`" class="assertion-chip assertion-chip-danger mono">{{ tool }}</span>
                      </span>
                    </dd>
                  </div>
                </dl>
                <p v-else class="muted small">未声明 safety 规则。</p>
                <div v-if="item.unsupportedReasons.length" class="unsupported-block">
                  <span class="unsupported-title mono">UNSUPPORTED REASONS</span>
                  <ul class="unsupported-list">
                    <li v-for="(reason, ri) in item.unsupportedReasons" :key="`ur-${ri}`">{{ reason }}</li>
                  </ul>
                </div>
              </section>

              <section class="case-block">
                <h5 class="case-block-title mono">
                  <AppTooltip v-bind="glossaryTip('suite.qualityRubric')">QUALITY RUBRIC</AppTooltip>
                  <span class="count">{{ item.rubric.length }}</span>
                  <span v-if="item.qualityThreshold" class="rubric-threshold">
                    <AppTooltip v-bind="glossaryTip('trialDrawer.threshold')">
                      threshold · {{ item.qualityThreshold }}
                    </AppTooltip>
                  </span>
                </h5>
                <ol v-if="item.rubric.length" class="rubric-list">
                  <li v-for="(rule, ri) in item.rubric" :key="`rubric-${ri}`">{{ rule }}</li>
                </ol>
                <p v-else class="muted small">未声明 qualityRubric（不调用 LLM Judge 主观评分）。</p>
              </section>
            </div>
          </article>
        </div>
      </section>
    </template>

    <EmptyState v-else icon="∅" title="未找到套件详情。" />

    <template #footer>
      <p v-if="suite && !valid" class="drawer-foot-note">套件无效，无法发起评测</p>
      <button type="button" class="btn" @click="emit('close')">关闭</button>
      <button type="button" class="btn btn-primary" :disabled="!canRun" @click="emit('run', suite)">
        ＋ 以此套件发起评测
      </button>
    </template>
  </AppDrawer>
</template>

<style scoped>
.cell-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.case-count {
  font-size: 18px;
  font-weight: 600;
}

.drawer-error-list {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.drawer-alert,
.drawer-warn {
  padding: 9px 11px;
  border: 1px solid var(--danger-line);
  border-radius: var(--radius-sm);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.drawer-warn {
  border-color: var(--warning-line);
  background: var(--warning-soft);
  color: var(--warning);
}

.case-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.case-card {
  padding: 13px 14px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background:
    linear-gradient(90deg, rgba(20, 26, 46, .026) 1px, transparent 1px) 0 0 / 22px 100%,
    var(--panel);
  box-shadow: var(--shadow-sm);
}

.case-head {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  flex-wrap: wrap;
}

.case-index {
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

.case-title-wrap {
  flex: 1 1 180px;
  min-width: 0;
}

.case-name {
  font-size: 15.5px;
  font-weight: 600;
  line-height: 1.35;
  overflow-wrap: anywhere;
}

.case-id {
  margin-top: 2px;
  font-size: 10.5px;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.case-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  justify-content: flex-end;
  align-items: center;
}

.case-delete-btn,
.case-edit-btn {
  padding: 2px 8px;
  font-size: 11px;
}

.case-desc {
  margin-top: 8px;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.case-tags {
  margin-top: 7px;
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.case-grid {
  margin-top: 11px;
  padding-top: 11px;
  border-top: 1px dashed var(--border);
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.case-block {
  min-width: 0;
  padding: 9px 10px;
  border: 1px solid var(--border-soft);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
}

.case-block-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin: 0 0 7px;
  font-family: var(--font-mono);
  font-size: 9.5px;
  font-weight: 600;
  letter-spacing: .1em;
  color: var(--accent);
}

.case-block-title .count {
  font-family: var(--font-mono);
  font-size: 9px;
  font-weight: 500;
  padding: 1px 6px;
  border: 1px solid var(--border);
  border-radius: var(--radius-pill);
  color: var(--text-muted);
}

.rubric-threshold {
  font-size: 9px;
  letter-spacing: .04em;
  color: var(--text-muted);
}

.turn-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.turn-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.turn-no {
  flex-shrink: 0;
  padding-top: 1px;
  font-size: 9.5px;
  color: var(--accent);
}

.turn-text {
  flex: 1;
  min-width: 0;
  font-size: 12.5px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.case-extra {
  margin-top: 8px;
  padding-top: 7px;
  border-top: 1px dotted var(--border);
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--text-muted);
}

.case-extra-label {
  font-size: 9px;
  letter-spacing: .08em;
  color: var(--accent);
}

.assertion-list {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.assertion-row {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.assertion-row dt {
  font-size: 9.5px;
  letter-spacing: .04em;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.assertion-row dd {
  margin: 0;
  min-width: 0;
}

.chips-wrap {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.assertion-chip {
  display: inline-block;
  max-width: 100%;
  padding: 1px 6px;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius-xs);
  background: var(--panel);
  font-size: 10px;
  line-height: 1.55;
  color: var(--text);
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.assertion-chip-danger {
  border-color: var(--danger-line);
  background: var(--danger-soft);
  color: var(--danger);
}

.trace-rules {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.trace-rule {
  font-size: 10px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.trace-stage {
  color: var(--primary);
  font-weight: 600;
}

.trace-op {
  margin: 0 4px;
  color: var(--accent);
  font-style: normal;
}

.trace-val {
  color: var(--text);
}

.assertion-scalar {
  font-size: 11px;
  color: var(--text);
}

.unsupported-block {
  margin-top: 8px;
  padding-top: 7px;
  border-top: 1px dotted var(--border);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.unsupported-title {
  font-size: 9px;
  letter-spacing: .08em;
  color: var(--warning);
}

.unsupported-list {
  margin: 0;
  padding-left: 16px;
  font-size: 11px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.rubric-list {
  margin: 0;
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text);
  overflow-wrap: anywhere;
}

.drawer-foot-note {
  margin-right: auto;
  align-self: center;
  font-size: 11.5px;
  color: var(--danger);
}

@media (max-width: 720px) {
  .case-grid {
    grid-template-columns: 1fr;
  }

  .case-badges {
    justify-content: flex-start;
  }
}
</style>
