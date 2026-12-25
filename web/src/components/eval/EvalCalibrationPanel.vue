<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import { getEvalCalibration } from '@/api/client'
import { apiErrorMessage } from '@/utils/display'
import { formatInt, formatPercent, toNumber } from '@/utils/evalFormat'
import { glossaryTip } from '@/utils/evalGlossary'

const props = defineProps({
  runId: { type: String, default: '' },
  refreshToken: { type: Number, default: 0 }
})

const loading = shallowRef(false)
const error = shallowRef('')
const report = ref(null)
let seq = 0

const matrix = computed(() => report.value?.confusionMatrix || null)
const judgeSources = computed(() => {
  const map = report.value?.judgeSourceCounts || {}
  return Object.entries(map).map(([key, count]) => ({ key, count: toNumber(count) ?? 0 }))
})
const categorySlices = computed(() => {
  const list = Array.isArray(report.value?.byCategory) ? report.value.byCategory : []
  return list.filter((item) => item && typeof item === 'object')
})
const kappaLabel = computed(() => {
  const value = toNumber(report.value?.cohenKappa)
  return value == null ? '—' : value.toFixed(3)
})

async function load() {
  const runId = props.runId
  if (!runId) {
    report.value = null
    return
  }
  const mySeq = ++seq
  loading.value = true
  error.value = ''
  try {
    const result = await getEvalCalibration({ runId })
    if (mySeq !== seq) return
    report.value = result || null
  } catch (cause) {
    if (mySeq !== seq) return
    error.value = apiErrorMessage(cause, '加载校准摘要失败')
  } finally {
    if (mySeq === seq) loading.value = false
  }
}

watch(
  [() => props.runId, () => props.refreshToken],
  (values, oldValues) => {
    const runId = values?.[0] || ''
    const previousRunId = oldValues?.[0] || ''
    if (!runId) {
      seq++
      report.value = null
      error.value = ''
      loading.value = false
      return
    }
    if (runId !== previousRunId) report.value = null
    load()
  },
  { immediate: true }
)

onBeforeUnmount(() => {
  seq++
})
</script>

<template>
  <section class="detail-block" aria-labelledby="eval-run-calibration">
    <header class="block-head">
      <div class="block-heading">
        <p class="section-kicker mono">JUDGE / CALIBRATION</p>
        <h3 id="eval-run-calibration" class="section-title block-title">Judge 校准摘要</h3>
      </div>
      <span class="block-hint mono">
        <AppTooltip v-bind="glossaryTip('calibration.panel')">
          人工复核 vs judge 判定 · 小样本仅供参考
        </AppTooltip>
      </span>
    </header>

    <p v-if="loading && !report" class="muted small">正在计算校准指标…</p>

    <div v-else-if="error && !report" class="calibration-error" role="alert">
      <span>{{ error }}</span>
      <button type="button" class="btn btn-sm" @click="load">重试</button>
    </div>

    <template v-else-if="report">
      <div class="calibration-grid">
        <div class="calibration-cell">
          <span class="cal-label mono">
            <AppTooltip v-bind="glossaryTip('calibration.reviewedCount')">REVIEWED</AppTooltip>
          </span>
          <strong class="cal-value mono">{{ formatInt(report.reviewedCount) }}</strong>
          <span class="cal-sub mono">/ {{ formatInt(report.totalScoredTrials) }} scored</span>
        </div>
        <div class="calibration-cell">
          <span class="cal-label mono">
            <AppTooltip v-bind="glossaryTip('calibration.coverage')">COVERAGE</AppTooltip>
          </span>
          <strong class="cal-value mono">{{ formatPercent(report.coverage) }}</strong>
          <span class="cal-sub mono">total {{ formatPercent(report.totalCoverage) }}</span>
        </div>
        <div class="calibration-cell">
          <span class="cal-label mono">
            <AppTooltip v-bind="glossaryTip('calibration.agreementRate')">AGREEMENT</AppTooltip>
          </span>
          <strong class="cal-value mono">{{ formatPercent(report.agreementRate) }}</strong>
          <span class="cal-sub mono">n={{ formatInt(report.decisiveReviewedCount) }}</span>
        </div>
        <div class="calibration-cell">
          <span class="cal-label mono">
            <AppTooltip v-bind="glossaryTip('calibration.cohenKappa')">COHEN κ</AppTooltip>
          </span>
          <strong class="cal-value mono">{{ kappaLabel }}</strong>
          <span class="cal-sub mono">human {{ formatPercent(report.humanPassRate, 0) }} · judge {{ formatPercent(report.judgePassRate, 0) }}</span>
        </div>
        <div class="calibration-cell">
          <span class="cal-label mono">
            <AppTooltip v-bind="glossaryTip('calibration.unreviewed')">UNREVIEWED</AppTooltip>
          </span>
          <strong class="cal-value mono">{{ formatInt(report.unreviewedScoredCount) }}</strong>
          <span class="cal-sub mono">excluded {{ formatInt(report.excludedFromAgreementCount) }}</span>
        </div>
        <div class="calibration-cell">
          <span class="cal-label mono">
            <AppTooltip v-bind="glossaryTip('calibration.confusionMatrix')">MATRIX TP/TN/FP/FN</AppTooltip>
          </span>
          <strong class="cal-value mono">
            {{ formatInt(matrix?.truePositive) }}/{{ formatInt(matrix?.trueNegative) }}/{{ formatInt(matrix?.falsePositive) }}/{{ formatInt(matrix?.falseNegative) }}
          </strong>
          <span class="cal-sub mono">human × judge</span>
        </div>
      </div>

      <div v-if="judgeSources.length" class="calibration-sources mono">
        <AppTooltip v-bind="glossaryTip('calibration.judgeSourceCounts')">
          <span>judge 口径来源</span>
        </AppTooltip>
        <span v-for="source in judgeSources" :key="source.key" class="meta-tag">
          {{ source.key }} · {{ formatInt(source.count) }}
        </span>
      </div>

      <details v-if="categorySlices.length" class="calibration-slices">
        <summary>
          <AppTooltip v-bind="glossaryTip('calibration.slices')">
            按 category 切片（{{ categorySlices.length }}）
          </AppTooltip>
        </summary>
        <div class="calibration-slice-wrap">
          <table class="calibration-table">
            <thead>
              <tr>
                <th>category</th>
                <th>reviewed</th>
                <th>n</th>
                <th>agreement</th>
                <th>κ</th>
                <th>TP/TN/FP/FN</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="slice in categorySlices" :key="slice.value">
                <td class="mono">{{ slice.value }}</td>
                <td class="mono">{{ formatInt(slice.reviewedCount) }}</td>
                <td class="mono">{{ formatInt(slice.decisiveReviewedCount) }}</td>
                <td class="mono">{{ formatPercent(slice.agreementRate) }}</td>
                <td class="mono">{{ slice.cohenKappa == null ? '—' : Number(slice.cohenKappa).toFixed(3) }}</td>
                <td class="mono">
                  {{ formatInt(slice.confusionMatrix?.truePositive) }}/{{ formatInt(slice.confusionMatrix?.trueNegative) }}/{{ formatInt(slice.confusionMatrix?.falsePositive) }}/{{ formatInt(slice.confusionMatrix?.falseNegative) }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </details>
    </template>

    <p v-else class="muted small">
      <AppTooltip v-bind="glossaryTip('calibration.empty')">暂无校准数据</AppTooltip>
    </p>
  </section>
</template>

<style scoped>
.detail-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px 9px;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius);
  background: rgba(248, 243, 232, .38);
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

.calibration-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(148px, 1fr));
  gap: 6px;
}

.calibration-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 7px 8px;
  border: 1px solid var(--border-soft);
  border-radius: 7px;
  background: var(--panel);
}

.cal-label {
  font-size: 8.5px;
  font-weight: 600;
  letter-spacing: .08em;
  color: var(--accent);
}

.cal-value {
  font-size: 15px;
  line-height: 1.2;
  color: var(--text);
}

.cal-sub {
  font-size: 8.5px;
  color: var(--text-muted);
}

.calibration-sources {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
  font-size: 9px;
  color: var(--text-muted);
}

.calibration-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px;
  border: 1px solid var(--danger-line);
  border-radius: var(--radius-sm);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
}

.calibration-slices {
  font-size: 11px;
}

.calibration-slices summary {
  cursor: pointer;
  color: var(--text-muted);
  font-family: var(--font-mono);
  font-size: 10px;
}

.calibration-slices[open] summary {
  margin-bottom: 6px;
}

.calibration-slice-wrap {
  overflow-x: auto;
}

.calibration-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 10.5px;
}

.calibration-table th,
.calibration-table td {
  padding: 4px 7px;
  border: 1px solid var(--border-soft);
  text-align: left;
  white-space: nowrap;
}

.calibration-table th {
  color: var(--text-muted);
  font-weight: 600;
  background: rgba(248, 243, 232, .55);
}
</style>
