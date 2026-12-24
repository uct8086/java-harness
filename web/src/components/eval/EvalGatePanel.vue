<script setup>
import { computed } from 'vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import EvalVerdictBadge from './EvalVerdictBadge.vue'
import { formatGateValue, prettyJson } from '@/utils/evalFormat'
import { glossaryTip } from '@/utils/evalGlossary'

const props = defineProps({
  gate: { type: Object, default: null }
})

const passed = computed(() => props.gate?.passed === true)

const reasons = computed(() =>
  Array.isArray(props.gate?.reasons)
    ? props.gate.reasons.filter((item) => item != null && String(item).trim() !== '').map(String)
    : []
)

const checks = computed(() => {
  const list = Array.isArray(props.gate?.checks) ? props.gate.checks : []
  return list.map((check, index) => {
    const name = check?.name || '—'
    const message = check?.message || ''
    return {
      key: `${name}-${index}`,
      index: String(index + 1).padStart(2, '0'),
      name,
      threshold: formatGateValue(check?.threshold),
      actual: formatGateValue(check?.actual),
      passed: check?.passed === true,
      message,
      tip: glossaryTip(`gate.${name}`, message || `门禁检查项 ${name}`)
    }
  })
})

const failedCount = computed(() => checks.value.filter((row) => !row.passed).length)

const configJson = computed(() => {
  if (!props.gate || props.gate.config == null) return ''
  return prettyJson(props.gate.config)
})
</script>

<template>
  <div v-if="!gate" class="gate-empty">
    <EmptyState
      icon="∅"
      title="门禁结果尚未生成"
      description="运行完成后由后端评估 gate checks；PENDING / RUNNING 期间 gate 为空。"
    />
  </div>

  <div v-else class="gate-panel">
    <div class="gate-banner" :class="passed ? 'is-pass' : 'is-fail'">
      <div class="gate-stamp serif" aria-hidden="true">{{ passed ? 'PASS' : 'FAIL' }}</div>
      <div class="gate-banner-main">
        <p class="section-kicker mono">GATE / RELEASE DECISION</p>
        <h3 class="gate-title serif">
          <AppTooltip v-bind="glossaryTip(passed ? 'gate.PASS' : 'gate.FAIL')">
            {{ passed ? '门禁通过' : '门禁未通过' }}
          </AppTooltip>
        </h3>
        <p class="gate-sub mono">{{ checks.length }} 项检查 · {{ passed ? '全部硬门禁满足' : '存在未满足的硬门禁' }}</p>
      </div>
      <EvalVerdictBadge kind="gate" :value="passed" />
    </div>

    <div v-if="reasons.length" class="gate-reasons" :class="passed ? 'is-pass' : 'is-fail'">
      <p class="reasons-title mono">
        <AppTooltip v-bind="glossaryTip('gate.reasons')">
          {{ passed ? 'REASONS / 备注' : 'REASONS / 未通过原因' }}
        </AppTooltip>
      </p>
      <ul class="reasons-list">
        <li v-for="(reason, i) in reasons" :key="`reason-${i}`">{{ reason }}</li>
      </ul>
    </div>
    <p v-else-if="passed" class="gate-ok-note small muted">所有门禁检查均通过，无失败原因。</p>

    <details class="gate-checks" :open="!passed" aria-labelledby="gate-checks-heading">
      <summary class="gate-checks-summary">
        <span id="gate-checks-heading" class="gate-checks-title mono">CHECKS / 门禁检查</span>
        <span class="gate-checks-count mono">{{ checks.length }} 项 · {{ failedCount }} 项未通过</span>
      </summary>
      <p v-if="!checks.length" class="muted small">后端未返回 gate checks。</p>
      <div v-else class="eval-ledger-wrap">
        <table class="eval-table gate-table">
          <thead>
            <tr>
              <th scope="col">#</th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('gate.checks')">检查项</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('gate.threshold')">阈值</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('gate.actual')">实际</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('gate.PASS')">结果</AppTooltip></th>
              <th scope="col">说明</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in checks" :key="row.key" :class="{ 'row-fail': !row.passed }">
              <td class="num seq-cell">{{ row.index }}</td>
              <td class="mono check-name">
                <AppTooltip v-bind="row.tip">{{ row.name }}</AppTooltip>
              </td>
              <td class="num">
                <AppTooltip v-bind="glossaryTip('gate.threshold')">{{ row.threshold }}</AppTooltip>
              </td>
              <td class="num">
                <AppTooltip v-bind="glossaryTip('gate.actual')">{{ row.actual }}</AppTooltip>
              </td>
              <td>
                <EvalVerdictBadge kind="gate" :value="row.passed" />
              </td>
              <td class="check-message">{{ row.message || '—' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </details>

    <details v-if="configJson" class="gate-config">
      <summary>
        <AppTooltip v-bind="glossaryTip('gate.config')">生效门禁配置（gate.config）</AppTooltip>
      </summary>
      <pre class="code-block">{{ configJson }}</pre>
    </details>
  </div>
</template>

<style scoped>
.gate-panel {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.gate-banner {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  padding: 8px 11px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--panel);
}

.gate-banner.is-pass {
  border-color: var(--success-line);
  background:
    linear-gradient(90deg, rgba(28, 122, 69, .05) 1px, transparent 1px) 0 0 / 22px 100%,
    var(--success-soft);
}

.gate-banner.is-fail {
  border-color: var(--danger-line);
  background:
    linear-gradient(90deg, rgba(163, 43, 32, .05) 1px, transparent 1px) 0 0 / 22px 100%,
    var(--danger-soft);
}

.gate-stamp {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  min-width: 62px;
  padding: 5px 8px;
  border: 2px double currentColor;
  border-radius: 6px;
  font-size: 16px;
  font-weight: 700;
  letter-spacing: .12em;
  line-height: 1;
  transform: rotate(-2deg);
  opacity: .88;
}

.gate-banner.is-pass .gate-stamp {
  color: var(--success);
}

.gate-banner.is-fail .gate-stamp {
  color: var(--danger);
}

.gate-banner-main {
  flex: 1 1 220px;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.gate-title {
  font-size: 18px;
  font-weight: 600;
  line-height: 1.2;
}

.gate-sub {
  font-size: 10px;
  letter-spacing: .04em;
  color: var(--text-muted);
}

.gate-reasons {
  padding: 7px 9px;
  border-radius: 8px;
  border: 1px solid var(--danger-line);
  background: var(--danger-soft);
  color: var(--danger);
}

.gate-reasons.is-pass {
  border-color: var(--primary-line);
  background: var(--primary-soft);
  color: var(--primary);
}

.reasons-title {
  margin-bottom: 4px;
  font-size: 9.5px;
  letter-spacing: .08em;
  font-weight: 600;
}

.reasons-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12.5px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.gate-checks {
  display: flex;
  flex-direction: column;
  gap: 0;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
}

.gate-checks-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px 12px;
  flex-wrap: wrap;
  padding: 7px 10px;
  cursor: pointer;
  list-style: none;
}

.gate-checks-summary::-webkit-details-marker {
  display: none;
}

.gate-checks-summary::before {
  content: "▸";
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--accent);
  margin-right: 6px;
}

.gate-checks[open] .gate-checks-summary::before {
  content: "▾";
}

.gate-checks[open] .gate-checks-summary {
  border-bottom: 1px dashed var(--border-soft);
  margin-bottom: 7px;
}

.gate-checks > .eval-ledger-wrap,
.gate-checks > .muted {
  margin: 0 10px 9px;
}

.gate-checks-count {
  font-size: 9px;
  letter-spacing: .04em;
  color: var(--text-faint);
  margin-right: auto;
  padding-left: 2px;
}

.gate-checks-title {
  margin: 0;
  font-family: var(--font-mono);
  font-size: 9.5px;
  letter-spacing: .1em;
  color: var(--accent);
}

.gate-table {
  min-width: 680px;
}

.seq-cell {
  color: var(--accent);
  font-size: 10px;
  width: 32px;
}

.check-name {
  font-size: 11.5px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.check-message {
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.gate-table tr.row-fail td {
  background: rgba(252, 236, 235, .55);
}

.gate-config {
  padding: 7px 10px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
}

.gate-config summary {
  cursor: pointer;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
}

.gate-config[open] summary {
  margin-bottom: 8px;
}
</style>
