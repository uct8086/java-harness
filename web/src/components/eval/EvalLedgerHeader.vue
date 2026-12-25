<script setup>
import { computed } from 'vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import { formatPercent, gateMeta } from '@/utils/evalFormat'
import { glossaryTip } from '@/utils/evalGlossary'

const props = defineProps({
  suites: { type: Array, default: () => [] },
  runs: { type: Array, default: () => [] },
  hasMore: { type: Boolean, default: false },
  anyActive: { type: Boolean, default: false },
  refreshing: { type: Boolean, default: false },
  canary: { type: Object, default: null }
})

const emit = defineEmits(['refresh', 'create', 'draft', 'canary'])

const helpTip = glossaryTip('overview.help')
const pollTip = glossaryTip('overview.autoPoll')
const canaryTip = glossaryTip('canary.button')
const draftTip = glossaryTip('custom.backfill')

const canaryEnabled = computed(() => props.canary?.enabled === true)
const canaryRunning = computed(() => props.canary?.running === true)
const canaryLabel = computed(() => {
  if (!props.canary) return 'CANARY · —'
  return `CANARY · ${canaryEnabled.value ? 'ON' : 'OFF'}`
})

const latestCompleted = computed(
  () =>
    props.runs.find((run) => String(run?.status || '').toUpperCase() === 'COMPLETED') || null
)

const latestGateValue = computed(() => {
  const completed = latestCompleted.value
  if (completed && completed.gatePassed != null) return completed.gatePassed === true
  const withGate = props.runs.find((run) => run?.gatePassed != null)
  return withGate ? withGate.gatePassed === true : null
})

const stats = computed(() => {
  const latest = latestCompleted.value
  const runCount = props.hasMore ? `${props.runs.length}+` : String(props.runs.length)
  return [
    {
      key: 'suites',
      label: 'SUITES',
      value: String(props.suites.length),
      tip: glossaryTip('overview.suites')
    },
    {
      key: 'runs',
      label: 'RUNS',
      value: runCount,
      tip: glossaryTip('overview.runs')
    },
    {
      key: 'passAt1',
      label: 'PASS@1',
      value: latest ? formatPercent(latest.passAt1) : '—',
      tip: glossaryTip('overview.passAt1')
    },
    {
      key: 'gate',
      label: 'GATE',
      value: gateMeta(latestGateValue.value).label,
      tone: latestGateValue.value === true ? 'ok' : latestGateValue.value === false ? 'bad' : '',
      tip: glossaryTip('overview.gate')
    },
    {
      key: 'coverage',
      label: 'COVERAGE',
      value: latest ? formatPercent(latest.coverage) : '—',
      tip: glossaryTip('overview.coverage')
    }
  ]
})
</script>

<template>
  <header class="eval-cmd">
    <div class="eval-cmd-title">
      <p class="page-kicker eval-kicker">EVALUATION / MEASUREMENT LEDGER</p>
      <div class="eval-title-row">
        <h1 class="page-title eval-title">评测</h1>
        <AppTooltip v-bind="helpTip" :underline="false">
          <span class="eval-help mono" aria-label="评测工作台说明">?</span>
        </AppTooltip>
      </div>
    </div>

    <div class="eval-overview" aria-label="评测概览">
      <span
        v-for="item in stats"
        :key="item.key"
        class="eval-ov-item"
        :class="{ 'tone-ok': item.tone === 'ok', 'tone-bad': item.tone === 'bad' }"
      >
        <AppTooltip v-bind="item.tip">
          <span class="eval-ov-label mono">{{ item.label }}</span>
          <strong class="eval-ov-val mono">{{ item.value }}</strong>
        </AppTooltip>
      </span>
    </div>

    <div class="eval-cmd-side">
      <AppTooltip v-bind="canaryTip" :focusable="false">
        <button
          type="button"
          class="stamp-chip canary-btn mono"
          aria-label="打开 Canary 巡检面板"
          @click="emit('canary')"
        >
          <span
            class="stamp-dot"
            :class="{ 'is-off': !canaryEnabled, 'is-pulse': canaryRunning }"
            aria-hidden="true"
          ></span>
          {{ canaryLabel }}
        </button>
      </AppTooltip>
      <AppTooltip v-bind="pollTip" :underline="false">
        <span
          class="stamp-chip eval-stamp mono"
          :aria-label="anyActive ? '存在进行中的运行，每 2 秒自动轮询' : '自动轮询待命'"
        >
          <span class="stamp-dot" :class="{ 'is-idle': !anyActive }" aria-hidden="true"></span>
          {{ anyActive ? 'AUTO-POLL · 2S' : 'POLL · STANDBY' }}
        </span>
      </AppTooltip>
      <div class="eval-actions">
        <button type="button" class="btn btn-sm" :disabled="refreshing" @click="emit('refresh')">
          {{ refreshing ? '刷新中…' : '↻ 刷新' }}
        </button>
        <AppTooltip v-bind="draftTip" :focusable="false">
          <button type="button" class="btn btn-sm" @click="emit('draft')">＋ 回灌用例</button>
        </AppTooltip>
        <button type="button" class="btn btn-sm btn-primary" @click="emit('create')">＋ 发起评测</button>
      </div>
    </div>
  </header>
</template>

<style scoped>
.eval-cmd {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 8px 16px;
  flex-wrap: wrap;
  padding: 8px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background:
    linear-gradient(90deg, rgba(20, 26, 46, .028) 1px, transparent 1px) 0 0 / 22px 100%,
    var(--panel);
  box-shadow: var(--shadow-sm);
}

.eval-cmd-title {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.eval-kicker {
  font-size: 8.5px;
  letter-spacing: .16em;
  line-height: 1.3;
}

.eval-title-row {
  display: flex;
  align-items: center;
  gap: 7px;
}

.eval-title {
  font-size: 24px;
  line-height: 1.05;
}

.eval-help {
  display: inline-grid;
  place-items: center;
  width: 17px;
  height: 17px;
  border: 1px solid var(--border-strong);
  border-radius: 50%;
  color: var(--text-muted);
  font-size: 9.5px;
  line-height: 1;
}

.eval-overview {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 2px 0;
}

.eval-ov-item {
  display: inline-flex;
  align-items: center;
  padding: 0 10px;
  border-left: 1px solid var(--border-soft);
}

.eval-ov-item:first-child {
  border-left: none;
  padding-left: 2px;
}

.eval-ov-label {
  font-size: 8px;
  letter-spacing: .12em;
  color: var(--text-muted);
}

.eval-ov-val {
  font-size: 12px;
  font-weight: 600;
  color: var(--text);
  white-space: nowrap;
}

.eval-ov-item.tone-ok .eval-ov-val {
  color: var(--success);
}

.eval-ov-item.tone-bad .eval-ov-val {
  color: var(--danger);
}

.eval-cmd-side {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-left: auto;
}

.eval-stamp {
  padding: 4px 9px;
  font-size: 8.5px;
  letter-spacing: .08em;
}

.canary-btn {
  padding: 4px 9px;
  font-size: 8.5px;
  letter-spacing: .08em;
  cursor: pointer;
  transition: border-color var(--dur-fast) ease, background var(--dur-fast) ease,
    color var(--dur-fast) ease;
}

.canary-btn:hover {
  border-color: var(--primary-line);
  background: var(--primary-soft);
  color: var(--primary);
}

.stamp-dot.is-off {
  background: var(--text-faint);
  box-shadow: 0 0 0 3px rgba(133, 140, 158, .16);
}

.stamp-dot.is-pulse {
  animation: pulse-soft 1.4s ease-in-out infinite;
}

.stamp-dot.is-idle {
  background: var(--text-faint);
  box-shadow: 0 0 0 3px rgba(133, 140, 158, .16);
}

.eval-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

@media (max-width: 900px) {
  .eval-cmd {
    align-items: flex-start;
  }

  .eval-cmd-side {
    margin-left: 0;
    width: 100%;
  }

  .eval-overview {
    order: 3;
    flex-basis: 100%;
    padding-top: 6px;
    border-top: 1px dashed var(--border-soft);
  }

  .eval-ov-item {
    padding: 2px 9px;
    border-left: none;
  }

  .eval-ov-item:first-child {
    padding-left: 9px;
  }
}
</style>
