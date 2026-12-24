<script setup>
import { computed } from 'vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import {
  EVAL_PLACEHOLDER,
  buildCountSegments,
  ciNote,
  formatCi,
  formatCost,
  formatDuration,
  formatInt,
  formatPercent,
  formatTokens
} from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'

const props = defineProps({
  metrics: { type: Object, default: null }
})

const counts = computed(() => props.metrics?.counts || null)
const segments = computed(() => buildCountSegments(counts.value))
const legend = computed(() =>
  segments.value.map((seg) => ({
    ...seg,
    tip: {
      ...glossaryTip(`counts.${seg.key}`),
      text: `${glossaryText(`counts.${seg.key}`)}\n当前值 ${seg.displayValue} · 占 planned ${seg.pctLabel}`
    }
  }))
)
const barSegments = computed(() => legend.value.filter((seg) => (seg.value || 0) > 0))
const unsupportedCases = computed(() =>
  Array.isArray(props.metrics?.unsupportedCases)
    ? props.metrics.unsupportedCases.filter((item) => item != null && String(item).trim() !== '')
    : []
)

const ratioChips = computed(() => {
  const c = counts.value || {}
  return [
    { key: 'planned', text: `planned · ${formatInt(c.planned)}`, tip: glossaryTip('counts.planned') },
    { key: 'scored', text: `scored · ${formatInt(c.scored)}`, tip: glossaryTip('counts.scored') },
    { key: 'coverage', text: `coverage · ${formatPercent(c.coverage)}`, tip: glossaryTip('counts.coverage') },
    { key: 'scoredRatio', text: `scoredRatio · ${formatPercent(c.scoredRatio)}`, tip: glossaryTip('counts.scoredRatio') },
    { key: 'validRatio', text: `validRatio · ${formatPercent(c.validRatio)}`, tip: glossaryTip('counts.validRatio') }
  ]
})

const cards = computed(() => {
  const m = props.metrics
  if (!m) return []
  const c = m.counts || {}
  const passAtK = m.passAtK || {}
  const passHatK = m.passHatK || {}
  const safety = m.safety || {}
  const violations = Number.isFinite(Number(safety.violations)) ? Number(safety.violations) : null
  const passAt1Note = ciNote(m.passAt1BootstrapCi)
  const trialRateNote = ciNote(m.trialPassRateWilsonCi)
  return [
    {
      key: 'passAt1',
      index: '01',
      label: 'PASS@1',
      value: formatPercent(m.passAt1),
      tip: glossaryTip('metric.passAt1'),
      parts: [
        {
          key: 'ci',
          text: `bootstrap CI ${formatCi(m.passAt1BootstrapCi)}`,
          tip: glossaryTip('metric.passAt1Ci')
        },
        {
          key: 'note',
          text: passAt1Note || 'case 级宏平均',
          tip: glossaryTip(passAt1Note ? 'metric.bootstrapParams' : 'metric.passAt1')
        }
      ]
    },
    {
      key: 'trialPassRate',
      index: '02',
      label: 'TRIAL PASS RATE',
      value: formatPercent(m.trialPassRate),
      tip: glossaryTip('metric.trialPassRate'),
      parts: [
        {
          key: 'ci',
          text: `Wilson CI ${formatCi(m.trialPassRateWilsonCi)}`,
          tip: glossaryTip('metric.trialPassRateCi')
        },
        {
          key: 'note',
          text: trialRateNote || 'trial 级通过率',
          tip: glossaryTip(trialRateNote ? 'metric.trialPassRateCi' : 'metric.trialPassRate')
        }
      ]
    },
    {
      key: 'passAtK',
      index: '03',
      label: `PASS@${passAtK.k ?? EVAL_PLACEHOLDER}`,
      value: formatPercent(passAtK.value),
      tip: glossaryTip('metric.passAtK'),
      parts: [
        {
          key: 'eligible',
          text: `eligible ${formatInt(passAtK.eligibleCases)}`,
          tip: glossaryTip('metric.eligibleCases')
        },
        {
          key: 'unscored',
          text: `unscored ${formatInt(passAtK.unscoredCases)}`,
          tip: glossaryTip('metric.unscoredCases')
        },
        {
          key: 'ci',
          text: `CI ${formatCi(passAtK.bootstrapCi)}`,
          tip: glossaryTip('metric.bootstrapCi')
        }
      ]
    },
    {
      key: 'passHatK',
      index: '04',
      label: `PASS^${passHatK.k ?? EVAL_PLACEHOLDER}`,
      value: formatPercent(passHatK.value),
      tip: glossaryTip('metric.passHatK'),
      parts: [
        {
          key: 'eligible',
          text: `eligible ${formatInt(passHatK.eligibleCases)}`,
          tip: glossaryTip('metric.eligibleCases')
        },
        {
          key: 'unscored',
          text: `unscored ${formatInt(passHatK.unscoredCases)}`,
          tip: glossaryTip('metric.unscoredCases')
        },
        {
          key: 'ci',
          text: `CI ${formatCi(passHatK.bootstrapCi)}`,
          tip: glossaryTip('metric.bootstrapCi')
        }
      ]
    },
    {
      key: 'coverage',
      index: '05',
      label: 'COVERAGE',
      value: formatPercent(c.coverage),
      tip: glossaryTip('metric.coverage'),
      parts: [
        {
          key: 'scored',
          text: `scored ${formatInt(c.scored)}`,
          tip: glossaryTip('counts.scored')
        },
        {
          key: 'planned',
          text: `planned ${formatInt(c.planned)}`,
          tip: glossaryTip('counts.planned')
        },
        {
          key: 'scoredRatio',
          text: `scoredRatio ${formatPercent(c.scoredRatio)}`,
          tip: glossaryTip('metric.scoredRatio')
        },
        {
          key: 'validRatio',
          text: `validRatio ${formatPercent(c.validRatio)}`,
          tip: glossaryTip('metric.validRatio')
        }
      ]
    },
    {
      key: 'safety',
      index: '06',
      label: 'SAFETY VIOLATIONS',
      value: violations == null ? EVAL_PLACEHOLDER : formatInt(violations),
      tip: glossaryTip('metric.safetyViolations'),
      parts: [
        {
          key: 'rate',
          text: `rate ${formatPercent(safety.rate)}`,
          tip: glossaryTip('metric.safetyRate')
        },
        {
          key: 'denom',
          text: `denom ${formatInt(safety.denominator)}`,
          tip: glossaryTip('metric.safetyDenominator')
        }
      ],
      tone: violations != null && violations > 0 ? 'danger' : violations === 0 ? 'ok' : ''
    },
    {
      key: 'cost',
      index: '07',
      label: 'COST',
      value: formatCost(m.totalCost),
      tip: glossaryTip('metric.totalCost'),
      parts: [
        {
          key: 'avg',
          text: `avg/trial ${formatCost(m.avgCostPerTrial)}`,
          tip: glossaryTip('metric.avgCostPerTrial')
        },
        {
          key: 'perSuccess',
          text: `per success ${formatCost(m.costPerSuccess)}`,
          tip: glossaryTip('metric.costPerSuccess')
        },
        {
          key: 'judge',
          text: `judge ${formatCost(m.judgeCost)}`,
          tip: glossaryTip('metric.judgeCost')
        }
      ]
    },
    {
      key: 'latency',
      index: '08',
      label: 'P95 LATENCY',
      value: formatDuration(m.p95DurationMs),
      tip: glossaryTip('metric.p95DurationMs'),
      parts: [
        {
          key: 'avg',
          text: `avg ${formatDuration(m.avgDurationMs)}`,
          tip: glossaryTip('metric.avgDurationMs')
        },
        {
          key: 'rank',
          text: `nearest-rank #${m.p95NearestRank ?? EVAL_PLACEHOLDER}`,
          tip: glossaryTip('metric.p95NearestRank')
        }
      ]
    },
    {
      key: 'tokens',
      index: '09',
      label: 'TOKENS',
      value: formatTokens(m.totalTokens),
      tip: glossaryTip('metric.totalTokens'),
      parts: [
        {
          key: 'in',
          text: `in ${formatTokens(m.inputTokens)}`,
          tip: glossaryTip('metric.inputTokens')
        },
        {
          key: 'out',
          text: `out ${formatTokens(m.outputTokens)}`,
          tip: glossaryTip('metric.outputTokens')
        },
        {
          key: 'exact',
          text: `exact total ${formatInt(m.totalTokens)}`,
          tip: glossaryTip('metric.totalTokens')
        }
      ]
    },
    {
      key: 'cases',
      index: '10',
      label: 'ELIGIBLE CASES',
      value: formatInt(m.eligibleCases),
      tip: glossaryTip('metric.eligibleCases'),
      parts: [
        {
          key: 'skipped',
          text: `skipped ${formatInt(m.skippedCases)}`,
          tip: glossaryTip('metric.skippedCases')
        },
        {
          key: 'unsupported',
          text: `unsupported ${unsupportedCases.value.length}`,
          tip: glossaryTip('metric.unsupportedCases')
        },
        {
          key: 'samples',
          text: `bootstrap samples ${formatInt(m.bootstrapSamples)}`,
          tip: glossaryTip('metric.bootstrapSamples')
        },
        {
          key: 'seed',
          text: `seed ${m.bootstrapSeed ?? EVAL_PLACEHOLDER}`,
          tip: glossaryTip('metric.bootstrapSeed')
        }
      ]
    }
  ]
})
</script>

<template>
  <div v-if="!metrics" class="metrics-empty">
    <EmptyState
      icon="∅"
      title="指标尚未生成"
      description="PENDING / RUNNING 运行在 trial 完成后汇总 metrics；页面会每 2 秒自动刷新详情。"
    />
  </div>

  <div v-else class="metrics">
    <div class="metric-grid">
      <article
        v-for="card in cards"
        :key="card.key"
        class="metric-card"
        :class="{ 'tone-danger': card.tone === 'danger', 'tone-ok': card.tone === 'ok' }"
      >
        <div class="metric-head">
          <span class="metric-index mono">{{ card.index }}</span>
          <AppTooltip v-bind="card.tip" class="metric-label-tip">
            <span class="metric-label mono">{{ card.label }}</span>
          </AppTooltip>
        </div>
        <AppTooltip v-bind="card.tip" class="metric-value-tip">
          <span class="metric-value serif">{{ card.value }}</span>
        </AppTooltip>
        <div class="metric-subs mono">
          <AppTooltip v-for="part in card.parts" :key="part.key" v-bind="part.tip">
            <span class="metric-sub">{{ part.text }}</span>
          </AppTooltip>
        </div>
      </article>
    </div>

    <div v-if="unsupportedCases.length" class="unsupported-note" role="status">
      <AppTooltip v-bind="glossaryTip('metric.unsupportedCases')">
        <strong>unsupportedCases</strong>
      </AppTooltip>
      <span>
        （V1 不采集业务 Outcome，将标记 UNSCORED 并强制门禁失败）：
        {{ unsupportedCases.join('、') }}
      </span>
    </div>

    <section class="counts-panel" aria-labelledby="eval-counts-heading">
      <div class="counts-head">
        <div class="counts-heading">
          <p class="section-kicker mono">VERDICT DISTRIBUTION / 多态计数</p>
          <h3 id="eval-counts-heading" class="counts-title serif">
            <AppTooltip v-bind="glossaryTip('counts.rule')">计数分布</AppTooltip>
          </h3>
        </div>
        <span class="counts-note mono">
          <AppTooltip v-bind="glossaryTip('counts.rule')">
            scored = pass + fail + limit · 不合成总分
          </AppTooltip>
        </span>
      </div>

      <div class="counts-bar" role="img" :aria-label="`多态计数分布：planned ${counts?.planned ?? '—'}`">
        <template v-if="barSegments.length">
          <AppTooltip
            v-for="seg in barSegments"
            :key="seg.key"
            v-bind="seg.tip"
            :underline="false"
            class="counts-seg-wrap"
            :style="{ width: seg.pct + '%' }"
          >
            <span class="counts-seg" :class="`seg-${seg.key}`"></span>
          </AppTooltip>
        </template>
        <span v-else class="counts-bar-empty mono">无计数（planned = 0）</span>
      </div>

      <div class="counts-legend">
        <span
          v-for="seg in legend"
          :key="seg.key"
          class="count-chip"
          :class="{ 'is-zero': !seg.value }"
        >
          <AppTooltip v-bind="seg.tip">
            <i class="count-swatch" :class="`seg-${seg.key}`" aria-hidden="true"></i>
            <span class="mono count-key">{{ seg.label }}</span>
            <strong class="mono count-val">{{ seg.displayValue }}</strong>
          </AppTooltip>
        </span>
      </div>

      <div class="counts-ratios">
        <span v-for="chip in ratioChips" :key="chip.key" class="meta-tag">
          <AppTooltip v-bind="chip.tip">{{ chip.text }}</AppTooltip>
        </span>
      </div>
    </section>
  </div>
</template>

<style scoped>
.metrics {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.metric-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(168px, 1fr));
  gap: 6px;
}

.metric-card {
  min-width: 0;
  padding: 7px 9px 8px;
  border: 1px solid var(--border-soft);
  border-top: 2px solid var(--border-strong);
  border-radius: var(--radius);
  background:
    linear-gradient(rgba(20, 26, 46, .026) 1px, transparent 1px) 0 0 / 100% 18px,
    var(--panel);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.metric-card.tone-danger {
  border-color: var(--danger-line);
  border-top-color: var(--danger);
  background:
    linear-gradient(rgba(163, 43, 32, .04) 1px, transparent 1px) 0 0 / 100% 18px,
    var(--danger-soft);
}

.metric-card.tone-danger .metric-value {
  color: var(--danger);
}

.metric-card.tone-ok {
  border-top-color: var(--success);
}

.metric-head {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
}

.metric-index {
  font-size: 8px;
  color: var(--accent);
}

.metric-label {
  font-size: 9px;
  font-weight: 600;
  letter-spacing: .07em;
  color: var(--text-muted);
  white-space: nowrap;
}

.metric-label-tip {
  min-width: 0;
}

.metric-value-tip {
  align-self: flex-start;
}

.metric-value {
  font-size: 19px;
  font-weight: 600;
  line-height: 1.15;
  color: var(--text);
  overflow-wrap: anywhere;
}

.metric-subs {
  display: flex;
  flex-wrap: wrap;
  gap: 1px 7px;
  font-size: 9px;
  line-height: 1.45;
  color: var(--text-muted);
}

.metric-sub {
  overflow-wrap: anywhere;
}

.unsupported-note {
  padding: 7px 9px;
  border: 1px solid var(--warning-line);
  border-radius: var(--radius-sm);
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 11.5px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.counts-panel {
  padding: 8px 10px 9px;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius);
  background: var(--panel);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.counts-head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.counts-heading {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
}

.counts-title {
  font-size: 15px;
  font-weight: 600;
  line-height: 1.2;
}

.counts-note {
  font-size: 9px;
  letter-spacing: .04em;
  color: var(--text-faint);
}

.counts-bar {
  display: flex;
  width: 100%;
  height: 18px;
  overflow: hidden;
  border: 1px solid var(--border);
  border-radius: 5px;
  background: var(--panel-deep);
}

.counts-seg-wrap {
  height: 100%;
  min-width: 2px;
  align-items: stretch;
}

.counts-seg {
  display: block;
  height: 100%;
  width: 100%;
  min-width: 2px;
  transition: width .25s var(--ease);
}

.counts-bar-empty {
  display: grid;
  place-items: center;
  width: 100%;
  font-size: 9px;
  color: var(--text-faint);
}

.counts-legend {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.count-chip {
  display: inline-flex;
  align-items: center;
  padding: 2px 6px;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius-xs);
  background: rgba(248, 243, 232, .65);
}

.count-chip > .app-tooltip-trigger {
  gap: 4px;
}

.count-chip.is-zero {
  opacity: .52;
}

.count-swatch {
  width: 8px;
  height: 8px;
  border-radius: 2px;
  flex-shrink: 0;
}

.count-key {
  font-size: 9px;
  color: var(--text-muted);
}

.count-val {
  font-size: 10.5px;
  color: var(--text);
}

.counts-ratios {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  padding-top: 6px;
  border-top: 1px dashed var(--border-soft);
}

.seg-pass {
  background: var(--success);
}

.seg-fail {
  background: var(--danger);
}

.seg-limit {
  background: #c2710c;
}

.seg-error {
  background: #7f1d1d;
}

.seg-unscored {
  background: #8b93a7;
}

.seg-cancelled {
  background: #5b6478;
}

.seg-excluded {
  background: #b8aa8e;
}

.seg-zeroed {
  background: #9a5b12;
}
</style>
