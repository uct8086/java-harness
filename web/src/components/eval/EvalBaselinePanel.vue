<script setup>
import { computed } from 'vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import { shortId } from '@/utils/display'
import {
  deltaArrow,
  deltaTone,
  formatSignedCost,
  formatSignedDuration,
  formatSignedInt,
  formatSignedPercentPoint,
} from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'

const props = defineProps({
  comparison: { type: Object, default: null },
  baselineId: { type: String, default: '' },
  baselineOptions: { type: Array, default: () => [] }
})

const emit = defineEmits(['baseline-change'])

const options = computed(() => {
  const list = (Array.isArray(props.baselineOptions) ? props.baselineOptions : []).filter(
    (item) => item && item.id
  )
  const current = props.baselineId || ''
  if (current && !list.some((item) => item.id === current)) {
    return [{ id: current, label: `当前基线 · ${shortId(current, 12)}` }, ...list]
  }
  return list
})

const compatible = computed(() => props.comparison?.compatible !== false)
const regression = computed(() => props.comparison?.regression === true)
const baselineIdTip = computed(() => {
  const id = props.comparison?.baselineRunId || ''
  return {
    ...glossaryTip('baseline.baselineRunId'),
    text: `${glossaryText('baseline.baselineRunId')}${id ? `\n${id}` : ''}`
  }
})
const deltaTip = glossaryTip('baseline.delta')
const regressions = computed(() =>
  Array.isArray(props.comparison?.regressions)
    ? props.comparison.regressions.filter((item) => item != null && String(item).trim() !== '').map(String)
    : []
)

const deltas = computed(() => {
  const c = props.comparison
  if (!c) return []
  const defs = [
    { key: 'passAt1', label: 'pass@1 Δ', raw: c.passAt1Delta, format: formatSignedPercentPoint, lowerIsBetter: false },
    { key: 'passAtK', label: 'pass@k Δ', raw: c.passAtKDelta, format: formatSignedPercentPoint, lowerIsBetter: false },
    { key: 'passHatK', label: 'pass^k Δ', raw: c.passHatKDelta, format: formatSignedPercentPoint, lowerIsBetter: false },
    { key: 'coverage', label: 'coverage Δ', raw: c.coverageDelta, format: formatSignedPercentPoint, lowerIsBetter: false },
    { key: 'safety', label: '安全违规 Δ', raw: c.safetyViolationDelta, format: formatSignedInt, lowerIsBetter: true },
    { key: 'avgCost', label: 'avg cost Δ', raw: c.avgCostDelta, format: formatSignedCost, lowerIsBetter: true },
    { key: 'p95Latency', label: 'p95 latency Δ', raw: c.p95LatencyDelta, format: formatSignedDuration, lowerIsBetter: true },
    { key: 'costPerSuccess', label: 'cost / success Δ', raw: c.costPerSuccessDelta, format: formatSignedCost, lowerIsBetter: true }
  ]
  return defs.map((def) => ({
    ...def,
    value: def.format(def.raw),
    tone: deltaTone(def.raw, { lowerIsBetter: def.lowerIsBetter }),
    arrow: deltaArrow(def.raw),
    tip: glossaryTip(`baseline.delta.${def.key}`)
  }))
})

function onSelect(event) {
  emit('baseline-change', event.target.value || '')
}
</script>

<template>
  <div class="baseline">
    <div class="baseline-picker">
      <div class="field baseline-select-field">
        <label class="label" for="eval-baseline-select">
          <AppTooltip v-bind="glossaryTip('baseline.select')">基线运行（同套件 COMPLETED）</AppTooltip>
        </label>
        <select
          id="eval-baseline-select"
          class="select"
          :value="baselineId || ''"
          @change="onSelect"
        >
          <option value="">自动（后端默认：run.baselineRunId 或自动基线）</option>
          <option v-for="opt in options" :key="opt.id" :value="opt.id">
            {{ opt.label || opt.id }}
          </option>
        </select>
      </div>
      <p class="field-hint baseline-hint">
        <AppTooltip v-bind="glossaryTip('baseline.select')">
          选择后以 <code>?baseline=</code> 重新拉取详情；后端仅接受同套件且已有 metrics 的基线运行。
        </AppTooltip>
        <span class="baseline-hint-sep"> · </span>
        <AppTooltip v-bind="glossaryTip('canary.baseline')">
          Canary 运行同样只选同套件 COMPLETED 基线。
        </AppTooltip>
      </p>
    </div>

    <div v-if="!comparison" class="baseline-empty">
      <p class="baseline-empty-title serif">
        <AppTooltip v-bind="glossaryTip('baseline.empty')">暂无基线对比</AppTooltip>
      </p>
      <p class="muted small">
        <AppTooltip v-bind="glossaryTip('baseline.empty')">
          尚未选择基线，或后端自动基线未启用 / 没有更早的 COMPLETED 同套件运行。可在上方选择一个 COMPLETED 运行作为基线。
        </AppTooltip>
      </p>
    </div>

    <template v-else>
      <div v-if="!compatible" class="baseline-warn" role="status">
        <AppTooltip v-bind="glossaryTip('baseline.compatible')">
          基线套件与当前运行套件不一致（incompatible），以下 delta 仅供参考。
        </AppTooltip>
      </div>

      <div class="baseline-head">
        <div class="baseline-meta">
          <span class="meta-tag">
            baseline run ·
            <AppTooltip v-bind="baselineIdTip">
              <span>{{ shortId(comparison.baselineRunId, 12) }}</span>
            </AppTooltip>
          </span>
          <span v-if="comparison.baselineSuiteId" class="meta-tag">
            <AppTooltip v-bind="glossaryTip('list.suite')">suite · {{ comparison.baselineSuiteId }}</AppTooltip>
          </span>
          <span class="badge" :class="compatible ? 'badge-success' : 'badge-danger'">
            <AppTooltip v-bind="glossaryTip('baseline.compatible')" :underline="false">
              {{ compatible ? 'COMPATIBLE' : 'INCOMPATIBLE' }}
            </AppTooltip>
          </span>
          <span class="badge" :class="regression ? 'badge-danger' : 'badge-success'">
            <AppTooltip v-bind="glossaryTip('baseline.regression')" :underline="false">
              {{ regression ? 'REGRESSION' : 'NO REGRESSION' }}
            </AppTooltip>
          </span>
        </div>
        <p class="field-hint">
          <AppTooltip v-bind="deltaTip">
            delta = 当前运行 − 基线；pass / coverage 单位为百分点（pp），成本、延迟、安全违规越低越好。
          </AppTooltip>
        </p>
      </div>

      <div class="delta-grid">
        <div
          v-for="item in deltas"
          :key="item.key"
          class="delta-tile"
          :class="`delta-${item.tone}`"
        >
          <AppTooltip v-bind="item.tip" class="delta-label-tip">
            <span class="delta-label mono">{{ item.label }}</span>
          </AppTooltip>
          <AppTooltip v-bind="item.tip" class="delta-value-tip">
            <span class="delta-value serif">
              <span class="delta-arrow" aria-hidden="true">{{ item.arrow }}</span>
              {{ item.value }}
            </span>
          </AppTooltip>
        </div>
      </div>

      <div v-if="regression || regressions.length" class="regression-block" role="alert">
        <p class="regression-title mono">
          <AppTooltip v-bind="glossaryTip('baseline.regression')">
            REGRESSIONS / 回归项
          </AppTooltip>
          <span class="count">{{ regressions.length }}</span>
        </p>
        <ul v-if="regressions.length" class="regression-list">
          <li v-for="(item, i) in regressions" :key="`reg-${i}`">{{ item }}</li>
        </ul>
        <p v-else class="small">
          后端标记 regression=true，但未返回具体 regressions 明细。
        </p>
      </div>
    </template>
  </div>
</template>

<style scoped>
.baseline {
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.baseline-picker {
  display: flex;
  align-items: flex-end;
  gap: 10px 14px;
  flex-wrap: wrap;
}

.baseline-select-field {
  flex: 1 1 340px;
  min-width: 0;
}

.baseline-hint {
  flex: 1 1 240px;
  padding-bottom: 2px;
}

.baseline-hint-sep {
  color: var(--text-faint);
}

.baseline-warn {
  padding: 7px 9px;
  border: 1px solid var(--warning-line);
  border-radius: var(--radius-sm);
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 12px;
  line-height: 1.55;
}

.baseline-empty {
  padding: 12px 13px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.baseline-empty-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--text);
}

.baseline-head {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.baseline-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.delta-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: 7px;
}

.delta-tile {
  min-width: 0;
  padding: 7px 9px;
  border: 1px solid var(--border-soft);
  border-left: 3px solid var(--border-strong);
  border-radius: 8px;
  background: var(--panel);
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.delta-label {
  font-size: 9px;
  letter-spacing: .06em;
  color: var(--text-muted);
  text-transform: uppercase;
}

.delta-value {
  font-size: 17px;
  font-weight: 600;
  line-height: 1.25;
  color: var(--text);
  white-space: nowrap;
  overflow-wrap: anywhere;
}

.delta-arrow {
  font-family: var(--font-mono);
  font-size: 11px;
  vertical-align: middle;
}

.delta-good {
  border-left-color: var(--success);
  background: rgba(230, 244, 234, .55);
}

.delta-good .delta-value {
  color: var(--success);
}

.delta-bad {
  border-left-color: var(--danger);
  background: rgba(252, 236, 235, .6);
}

.delta-bad .delta-value {
  color: var(--danger);
}

.delta-flat {
  border-left-color: var(--border-strong);
}

.delta-none {
  opacity: .72;
}

.regression-block {
  padding: 9px 11px;
  border: 1px solid var(--danger-line);
  border-radius: 8px;
  background: var(--danger-soft);
  color: var(--danger);
}

.regression-title {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0 0 4px;
  font-size: 9.5px;
  font-weight: 600;
  letter-spacing: .08em;
}

.regression-title .count {
  font-size: 9px;
  padding: 1px 6px;
  border: 1px solid currentColor;
  border-radius: var(--radius-pill);
}

.regression-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
</style>
