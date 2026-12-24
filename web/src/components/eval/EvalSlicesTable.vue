<script setup>
import { computed } from 'vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import { countsTip, formatCountsBrief, formatInt, formatPercent } from '@/utils/evalFormat'
import { glossaryTip } from '@/utils/evalGlossary'

const props = defineProps({
  slices: { type: Array, default: () => [] }
})

const rows = computed(() => {
  const list = Array.isArray(props.slices) ? props.slices : []
  return list.map((slice, index) => {
    const counts = slice?.counts || null
    const passAtK = slice?.passAtK || {}
    const passHatK = slice?.passHatK || {}
    const unsupported = Array.isArray(slice?.unsupportedCases)
      ? slice.unsupportedCases.filter((item) => item != null && String(item).trim() !== '')
      : []
    return {
      key: `${slice?.dimension || 'dim'}-${slice?.value || index}-${index}`,
      index: String(index + 1).padStart(2, '0'),
      dimension: slice?.dimension || '—',
      value: slice?.value || '—',
      sampleLabel: formatInt(slice?.sampleSize),
      caseCountLabel: formatInt(slice?.caseCount),
      trialCountLabel: formatInt(slice?.trialCount),
      exploratory: slice?.exploratory === true,
      passAt1: formatPercent(slice?.passAt1),
      passAtKLabel: `pass@${passAtK.k ?? '—'}`,
      passAtK: formatPercent(passAtK.value),
      passHatKLabel: `pass^${passHatK.k ?? '—'}`,
      passHatK: formatPercent(passHatK.value),
      coverage: formatPercent(counts?.coverage),
      countsBrief: formatCountsBrief(counts),
      countsTip: countsTip(counts),
      unsupported
    }
  })
})
</script>

<template>
  <div class="slices">
    <p class="slice-note mono">
      <AppTooltip v-bind="glossaryTip('slice.note')">
        SLICE NOTE · 切片返回 counts / pass@1 / pass@k / pass^k；安全、成本、延迟为运行级指标（SliceMetrics 无对应字段）
      </AppTooltip>
    </p>

    <p v-if="!rows.length" class="muted small slice-empty">没有切片数据（运行未完成或 metrics 为空）。</p>

    <div v-else class="eval-ledger-wrap">
      <table class="eval-table slices-table">
        <thead>
          <tr>
            <th scope="col">#</th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.dimension')">dimension</AppTooltip></th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.value')">value</AppTooltip></th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.sampleSize')">sample</AppTooltip></th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.exploratory')">标记</AppTooltip></th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.passAt1')">pass@1</AppTooltip></th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.passAtK')">pass@k</AppTooltip></th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.passHatK')">pass^k</AppTooltip></th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.coverage')">coverage</AppTooltip></th>
            <th scope="col"><AppTooltip v-bind="glossaryTip('slice.counts')">counts</AppTooltip></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.key">
            <td class="num seq-cell">{{ row.index }}</td>
            <td class="mono dim-cell">
              <AppTooltip v-bind="glossaryTip('slice.dimension')">{{ row.dimension }}</AppTooltip>
            </td>
            <td class="value-cell">
              <AppTooltip v-bind="glossaryTip('slice.value')">{{ row.value }}</AppTooltip>
            </td>
            <td class="num">
              <AppTooltip v-bind="glossaryTip('slice.sampleSize')">{{ row.sampleLabel }}</AppTooltip>
              <div class="cell-sub mono">
                <AppTooltip v-bind="glossaryTip('slice.caseCount')">
                  cases {{ row.caseCountLabel }}
                </AppTooltip>
                ·
                <AppTooltip v-bind="glossaryTip('slice.trialCount')">
                  trials {{ row.trialCountLabel }}
                </AppTooltip>
              </div>
            </td>
            <td>
              <span v-if="row.exploratory" class="badge badge-warning">
                <AppTooltip v-bind="glossaryTip('slice.exploratory')" :underline="false">
                  EXPLORATORY
                </AppTooltip>
              </span>
              <span v-else class="muted">—</span>
            </td>
            <td class="num">
              <AppTooltip v-bind="glossaryTip('slice.passAt1')">{{ row.passAt1 }}</AppTooltip>
            </td>
            <td>
              <div class="cell-kv">
                <AppTooltip v-bind="glossaryTip('slice.passAtK')">
                  <span class="num">{{ row.passAtK }}</span>
                </AppTooltip>
                <span class="k-tag mono">
                  <AppTooltip v-bind="glossaryTip('slice.passAtK')">{{ row.passAtKLabel }}</AppTooltip>
                </span>
              </div>
            </td>
            <td>
              <div class="cell-kv">
                <AppTooltip v-bind="glossaryTip('slice.passHatK')">
                  <span class="num">{{ row.passHatK }}</span>
                </AppTooltip>
                <span class="k-tag mono">
                  <AppTooltip v-bind="glossaryTip('slice.passHatK')">{{ row.passHatKLabel }}</AppTooltip>
                </span>
              </div>
            </td>
            <td class="num">
              <AppTooltip v-bind="glossaryTip('slice.coverage')">{{ row.coverage }}</AppTooltip>
            </td>
            <td class="counts-cell">
              <AppTooltip :text="row.countsTip" :title="glossaryTip('slice.counts').title">
                <span class="mono">{{ row.countsBrief }}</span>
              </AppTooltip>
              <div v-if="row.unsupported.length" class="slice-unsupported mono">
                <AppTooltip v-bind="glossaryTip('slice.unsupported')">
                  unsupported · {{ row.unsupported.join('、') }}
                </AppTooltip>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
.slices {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.slice-note {
  font-size: 9.5px;
  letter-spacing: .03em;
  color: var(--text-faint);
  line-height: 1.55;
}

.slice-empty {
  padding: 6px 0;
}

.slices-table {
  min-width: 900px;
}

.seq-cell {
  color: var(--accent);
  font-size: 10px;
  width: 32px;
}

.dim-cell {
  font-size: 10.5px;
  color: var(--text-muted);
  white-space: nowrap;
}

.value-cell {
  font-size: 12.5px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.cell-sub {
  font-size: 9px;
  color: var(--text-faint);
  white-space: nowrap;
}

.cell-kv {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.k-tag {
  font-size: 8.5px;
  color: var(--text-faint);
  white-space: nowrap;
}

.counts-cell {
  min-width: 170px;
  font-size: 9.5px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.slice-unsupported {
  margin-top: 2px;
  color: var(--warning);
}
</style>
