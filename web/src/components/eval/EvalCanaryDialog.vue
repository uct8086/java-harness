<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import AppModal from '@/components/ui/AppModal.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import EvalVerdictBadge from './EvalVerdictBadge.vue'
import { getEvalCanaryStatus, listEvalCanaryEvents, runEvalCanary } from '@/api/client'
import { apiErrorMessage, shortId, truncateText } from '@/utils/display'
import { canaryWebhookMeta, formatDateTime, formatPercent } from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  open: { type: Boolean, default: false }
})

const emit = defineEmits(['close', 'open-run', 'ran'])

const toast = useToast()

const loading = shallowRef(false)
const error = shallowRef('')
const status = shallowRef(null)
const events = ref([])
const triggering = shallowRef(false)
const lastRun = shallowRef(null)

let seq = 0

function normalizeEvent(ev, index) {
  const reasons = Array.isArray(ev?.alertReasons)
    ? ev.alertReasons.filter((item) => item != null && String(item).trim() !== '').map(String)
    : []
  const reasonsText = reasons.join(' · ')
  const webhookMeta = canaryWebhookMeta(ev?.webhookStatus)
  const webhookSpecific = webhookMeta.tipKey ? glossaryText(webhookMeta.tipKey) : ''
  const errorText = ev?.webhookError ? String(ev.webhookError) : ''
  return {
    key: String(ev?.id ?? `event-${index}`),
    raw: ev,
    runId: ev?.runId ? String(ev.runId) : '',
    runShort: shortId(ev?.runId, 10),
    triggeredBy: ev?.triggeredBy ? String(ev.triggeredBy) : '—',
    gatePassed: ev?.gatePassed === true ? true : ev?.gatePassed === false ? false : '',
    alertTriggered: ev?.alertTriggered === true,
    reasonsText,
    reasonsPreview: truncateText(reasonsText, 60),
    webhookStatus: ev?.webhookStatus ? String(ev.webhookStatus) : '',
    webhookClass: webhookMeta.cls,
    webhookTip: {
      ...glossaryTip('canary.webhookStatus'),
      text: `${glossaryText('canary.webhookStatus')}${
        webhookSpecific ? `\n${ev?.webhookStatus}: ${webhookSpecific}` : ''
      }`
    },
    webhookError: errorText,
    webhookErrorPreview: truncateText(errorText, 32),
    passAt1Label: formatPercent(ev?.passAt1),
    createdAtLabel: formatDateTime(ev?.createdAt)
  }
}

const view = computed(() => {
  const s = status.value || {}
  const enabled = s.enabled === true
  const lastEventRaw = s.lastEvent && typeof s.lastEvent === 'object' ? s.lastEvent : null
  return {
    enabled,
    enabledLabel: enabled ? 'ON' : 'OFF',
    cron: s.cron || '—',
    suiteId: s.suiteId || '—',
    epochs: s.epochs ?? '—',
    webhookConfigured: s.webhookConfigured === true,
    alertFormat: s.alertFormat || '—',
    cooldownLabel: s.alertCooldownSeconds != null ? `${s.alertCooldownSeconds}s` : '—',
    running: s.running === true,
    currentRunId: s.currentRunId ? String(s.currentRunId) : '',
    lastEvent: lastEventRaw ? normalizeEvent(lastEventRaw, 'last') : null
  }
})

const eventRows = computed(() => {
  const list = Array.isArray(events.value) ? events.value : []
  return list
    .filter((item) => item && typeof item === 'object')
    .map((item, index) => normalizeEvent(item, index))
})

const lastRunView = computed(() => {
  const run = lastRun.value
  if (!run || typeof run !== 'object') return null
  return {
    id: run.id ? String(run.id) : '',
    name: run.name || 'Canary 运行',
    status: run.status || ''
  }
})

async function load() {
  const my = ++seq
  loading.value = true
  error.value = ''
  try {
    const [statusRes, eventsRes] = await Promise.allSettled([
      getEvalCanaryStatus(),
      listEvalCanaryEvents({ limit: 20 })
    ])
    if (my !== seq) return
    if (statusRes.status === 'fulfilled') {
      status.value = statusRes.value || null
      if (eventsRes.status === 'fulfilled') {
        events.value = Array.isArray(eventsRes.value) ? eventsRes.value : []
      } else if (Array.isArray(statusRes.value?.recentEvents)) {
        events.value = statusRes.value.recentEvents
      }
    } else {
      error.value = apiErrorMessage(statusRes.reason, '加载 Canary 状态失败')
      if (eventsRes.status === 'fulfilled') {
        events.value = Array.isArray(eventsRes.value) ? eventsRes.value : []
      }
    }
  } finally {
    if (my === seq) loading.value = false
  }
}

function openRun(runId) {
  const id = String(runId || '').trim()
  if (!id) return
  emit('open-run', id)
}

async function trigger() {
  if (triggering.value) return
  triggering.value = true
  try {
    const result = await runEvalCanary()
    const run = result?.run && typeof result.run === 'object' ? result.run : null
    lastRun.value = run
    const runId = run?.id ? String(run.id) : ''
    toast.ok(`已触发 Canary 运行${runId ? ` · ${shortId(runId, 8)}` : ''}，异步执行中`, {
      action: runId ? { label: '查看运行', onClick: () => openRun(runId) } : undefined
    })
    emit('ran', run)
    await load()
  } catch (cause) {
    toast.err(`触发 Canary 失败：${apiErrorMessage(cause, '请求失败')}`)
    await load()
  } finally {
    triggering.value = false
  }
}

function onClose() {
  if (triggering.value) return
  emit('close')
}

watch(
  () => props.open,
  (open) => {
    if (open) {
      lastRun.value = null
      triggering.value = false
      load()
    } else {
      seq++
      loading.value = false
      triggering.value = false
    }
  }
)

onBeforeUnmount(() => {
  seq++
})
</script>

<template>
  <AppModal
    :open="open"
    title="Canary 巡检"
    eyebrow="EVAL / SYNTHETIC CANARY"
    subtitle="查看定时 Synthetic Canary 的状态与最近事件，或手动触发一次巡检"
    size="lg"
    :persistent="triggering"
    @close="onClose"
  >
    <EmptyState v-if="loading && !status" tone="loading" title="正在读取 Canary 状态…" />

    <EmptyState
      v-else-if="!status && error"
      tone="error"
      icon="!"
      title="Canary 状态加载失败"
      :description="error"
    >
      <template #action>
        <button type="button" class="btn btn-primary btn-sm" @click="load">重试</button>
      </template>
    </EmptyState>

    <template v-else-if="status">
      <div v-if="error" class="canary-error" role="alert">
        <span class="break">刷新 Canary 状态失败：{{ error }}</span>
        <button type="button" class="btn btn-sm" @click="load">重试</button>
      </div>

      <section class="canary-card" :class="{ 'is-loading': loading }" aria-label="Canary 配置摘要">
        <div class="canary-card-head">
          <span class="stamp-chip canary-stamp">
            <span class="stamp-dot" :class="{ 'is-off': !view.enabled }" aria-hidden="true"></span>
            <AppTooltip v-bind="glossaryTip('canary.enabled')">
              CANARY · {{ view.enabledLabel }}
            </AppTooltip>
          </span>
          <span v-if="view.running" class="badge badge-info">
            <AppTooltip v-bind="glossaryTip('canary.running')" :underline="false">RUNNING</AppTooltip>
          </span>
          <span class="canary-head-note mono">SYNTHETIC PROBE / {{
            view.alertFormat === '—' ? 'NO FORMAT' : view.alertFormat
          }}</span>
        </div>

        <dl class="canary-grid">
          <div class="canary-cell">
            <dt><AppTooltip v-bind="glossaryTip('canary.cron')">cron</AppTooltip></dt>
            <dd class="mono break">{{ view.cron }}</dd>
          </div>
          <div class="canary-cell">
            <dt><AppTooltip v-bind="glossaryTip('canary.suiteId')">suiteId</AppTooltip></dt>
            <dd class="mono break">{{ view.suiteId }}</dd>
          </div>
          <div class="canary-cell">
            <dt><AppTooltip v-bind="glossaryTip('canary.epochs')">epochs</AppTooltip></dt>
            <dd class="mono">{{ view.epochs }}</dd>
          </div>
          <div class="canary-cell">
            <dt>
              <AppTooltip v-bind="glossaryTip('canary.webhookConfigured')">webhook</AppTooltip>
            </dt>
            <dd>
              <span class="badge" :class="view.webhookConfigured ? 'badge-success' : ''">
                <AppTooltip v-bind="glossaryTip('canary.webhookConfigured')" :underline="false">
                  {{ view.webhookConfigured ? '已配置' : '未配置' }}
                </AppTooltip>
              </span>
            </dd>
          </div>
          <div class="canary-cell">
            <dt><AppTooltip v-bind="glossaryTip('canary.alertFormat')">alertFormat</AppTooltip></dt>
            <dd class="mono break">{{ view.alertFormat }}</dd>
          </div>
          <div class="canary-cell">
            <dt><AppTooltip v-bind="glossaryTip('canary.cooldown')">cooldown</AppTooltip></dt>
            <dd class="mono">{{ view.cooldownLabel }}</dd>
          </div>
          <div class="canary-cell">
            <dt><AppTooltip v-bind="glossaryTip('canary.running')">running</AppTooltip></dt>
            <dd>
              <span class="badge" :class="view.running ? 'badge-info' : ''">
                {{ view.running ? '运行中' : '空闲' }}
              </span>
            </dd>
          </div>
          <div class="canary-cell">
            <dt><AppTooltip v-bind="glossaryTip('canary.currentRunId')">currentRunId</AppTooltip></dt>
            <dd>
              <button
                v-if="view.currentRunId"
                type="button"
                class="btn btn-sm canary-link-btn mono"
                :aria-label="`打开当前 Canary 运行 ${view.currentRunId}`"
                @click="openRun(view.currentRunId)"
              >
                {{ shortId(view.currentRunId, 12) }} →
              </button>
              <span v-else class="muted">—</span>
            </dd>
          </div>
          <div class="canary-cell span-2">
            <dt><AppTooltip v-bind="glossaryTip('canary.lastEvent')">lastEvent</AppTooltip></dt>
            <dd>
              <div v-if="view.lastEvent" class="canary-last-event">
                <span class="mono">{{ view.lastEvent.createdAtLabel }}</span>
                <span class="meta-tag">
                  <AppTooltip v-bind="glossaryTip('canary.triggeredBy')">
                    {{ view.lastEvent.triggeredBy }}
                  </AppTooltip>
                </span>
                <EvalVerdictBadge kind="gate" :value="view.lastEvent.gatePassed" />
                <span
                  class="badge"
                  :class="view.lastEvent.alertTriggered ? 'badge-danger' : ''"
                >
                  <AppTooltip v-bind="glossaryTip('canary.alertTriggered')" :underline="false">
                    {{ view.lastEvent.alertTriggered ? 'ALERT' : 'OK' }}
                  </AppTooltip>
                </span>
                <span
                  v-if="view.lastEvent.webhookStatus"
                  class="badge"
                  :class="view.lastEvent.webhookClass"
                >
                  <AppTooltip v-bind="view.lastEvent.webhookTip" :underline="false">
                    {{ view.lastEvent.webhookStatus }}
                  </AppTooltip>
                </span>
              </div>
              <span v-else class="muted">暂无事件</span>
            </dd>
          </div>
        </dl>

        <p v-if="view.running" class="field-hint canary-running-note">
          <AppTooltip v-bind="glossaryTip('canary.running')">
            running=true：当前有 Canary 运行/触发流程进行中；并发手动触发会被后端拒绝（409）。
          </AppTooltip>
        </p>
      </section>

      <div v-if="lastRunView" class="canary-result" role="status">
        <span class="canary-result-label mono">已触发</span>
        <span class="break">
          <strong class="serif">{{ lastRunView.name }}</strong>
          <span v-if="lastRunView.id" class="mono"> · {{ shortId(lastRunView.id, 12) }}</span>
          <span v-if="lastRunView.status" class="meta-tag"> · {{ lastRunView.status }}</span>
        </span>
        <button
          v-if="lastRunView.id"
          type="button"
          class="btn btn-sm btn-primary"
          @click="openRun(lastRunView.id)"
        >
          打开运行详情 →
        </button>
      </div>

      <section class="canary-events" aria-labelledby="eval-canary-events-heading">
        <header class="canary-events-head">
          <h3 id="eval-canary-events-heading" class="section-kicker mono">CANARY EVENTS / RECENT</h3>
          <span class="mono canary-events-count">{{ eventRows.length }} 条事件</span>
        </header>

        <EmptyState
          v-if="!eventRows.length"
          icon="∅"
          title="暂无 Canary 事件。"
          description="定时巡检或手动触发完成后，会在此记录 result / alertReasons / webhookStatus。"
        />

        <div v-else class="eval-ledger-wrap canary-table-wrap" :class="{ 'is-loading': loading }">
          <table class="eval-table canary-table">
            <thead>
              <tr>
                <th scope="col"><AppTooltip v-bind="glossaryTip('canary.time')">时间 / 触发</AppTooltip></th>
                <th scope="col"><AppTooltip v-bind="glossaryTip('canary.runId')">run</AppTooltip></th>
                <th scope="col"><AppTooltip v-bind="glossaryTip('canary.gatePassed')">gate</AppTooltip></th>
                <th scope="col"><AppTooltip v-bind="glossaryTip('canary.alertTriggered')">告警 / 原因</AppTooltip></th>
                <th scope="col"><AppTooltip v-bind="glossaryTip('canary.webhookStatus')">webhook</AppTooltip></th>
                <th scope="col"><AppTooltip v-bind="glossaryTip('canary.passAt1')">pass@1</AppTooltip></th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in eventRows" :key="row.key">
                <td class="canary-time-cell">
                  <span class="time-main mono">{{ row.createdAtLabel }}</span>
                  <span class="meta-tag">
                    <AppTooltip v-bind="glossaryTip('canary.triggeredBy')">
                      {{ row.triggeredBy }}
                    </AppTooltip>
                  </span>
                </td>
                <td>
                  <AppTooltip
                    v-if="row.runId"
                    :title="glossaryTip('canary.runId').title"
                    :text="`${glossaryText('canary.runId')}\n${row.runId}`"
                    :focusable="false"
                  >
                    <button
                      type="button"
                      class="btn btn-sm canary-link-btn mono"
                      :aria-label="`打开运行 ${row.runId}`"
                      @click="openRun(row.runId)"
                    >
                      {{ row.runShort }} →
                    </button>
                  </AppTooltip>
                  <span v-else class="muted">—</span>
                </td>
                <td>
                  <EvalVerdictBadge kind="gate" :value="row.gatePassed" />
                </td>
                <td class="canary-alert-cell">
                  <div class="canary-stack">
                    <span class="badge" :class="row.alertTriggered ? 'badge-danger' : 'badge-success'">
                      <AppTooltip v-bind="glossaryTip('canary.alertTriggered')" :underline="false">
                        {{ row.alertTriggered ? 'ALERT' : 'NO ALERT' }}
                      </AppTooltip>
                    </span>
                    <AppTooltip
                      v-if="row.reasonsText"
                      :title="glossaryTip('canary.alertReasons').title"
                      :text="`${glossaryText('canary.alertReasons')}\n${row.reasonsText}`"
                    >
                      <span class="canary-sub break">{{ row.reasonsPreview }}</span>
                    </AppTooltip>
                  </div>
                </td>
                <td class="canary-webhook-cell">
                  <div class="canary-stack">
                    <span v-if="row.webhookStatus" class="badge" :class="row.webhookClass">
                      <AppTooltip v-bind="row.webhookTip" :underline="false">{{ row.webhookStatus }}</AppTooltip>
                    </span>
                    <span v-else class="muted">—</span>
                    <AppTooltip
                      v-if="row.webhookError"
                      :title="glossaryTip('canary.webhookError').title"
                      :text="`${glossaryText('canary.webhookError')}\n${row.webhookError}`"
                    >
                      <span class="canary-sub canary-sub-danger break">{{ row.webhookErrorPreview }}</span>
                    </AppTooltip>
                  </div>
                </td>
                <td class="num">
                  <AppTooltip v-bind="glossaryTip('canary.passAt1')">{{ row.passAt1Label }}</AppTooltip>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <EmptyState v-else icon="∅" title="暂无 Canary 状态。" />

    <template #footer>
      <button type="button" class="btn" :disabled="triggering" @click="onClose">关闭</button>
      <button type="button" class="btn" :disabled="loading || triggering" @click="load">
        {{ loading ? '刷新中…' : '↻ 刷新' }}
      </button>
      <AppTooltip v-bind="glossaryTip('canary.trigger')" :focusable="false">
        <button
          type="button"
          class="btn btn-primary"
          :class="{ 'is-loading': triggering }"
          :disabled="triggering || (loading && !status)"
          @click="trigger"
        >
          {{ triggering ? '正在触发…' : '▶ 立即运行 Canary' }}
        </button>
      </AppTooltip>
    </template>
  </AppModal>
</template>

<style scoped>
.canary-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 9px;
  flex-wrap: wrap;
  padding: 8px 10px;
  border: 1px solid var(--danger-line);
  border-radius: var(--radius-sm);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.55;
}

.canary-card {
  display: flex;
  flex-direction: column;
  gap: 9px;
  padding: 11px 12px;
  border: 1px solid var(--border-soft);
  border-left: 3px solid var(--primary);
  border-radius: 8px;
  background:
    linear-gradient(90deg, rgba(20, 26, 46, .026) 1px, transparent 1px) 0 0 / 22px 100%,
    rgba(248, 243, 232, .66);
  transition: opacity .15s ease;
}

.canary-card.is-loading {
  opacity: .72;
}

.canary-card-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.canary-stamp {
  padding: 4px 9px;
  font-size: 9px;
  letter-spacing: .08em;
}

.stamp-dot.is-off {
  background: var(--text-faint);
  box-shadow: 0 0 0 3px rgba(133, 140, 158, .16);
}

.canary-head-note {
  margin-left: auto;
  font-size: 8.5px;
  letter-spacing: .1em;
  color: var(--text-faint);
}

.canary-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: 7px 10px;
  margin: 0;
}

.canary-cell {
  min-width: 0;
  padding: 7px 8px;
  border: 1px solid var(--border-soft);
  border-radius: 7px;
  background: var(--panel);
}

.canary-cell.span-2 {
  grid-column: 1 / -1;
}

.canary-cell dt {
  margin: 0 0 3px;
  font-family: var(--font-mono);
  font-size: 9px;
  letter-spacing: .08em;
  text-transform: uppercase;
  color: var(--accent);
}

.canary-cell dd {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.canary-last-event {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
  font-size: 11px;
  color: var(--text-muted);
}

.canary-running-note {
  padding-top: 2px;
}

.canary-result {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
  padding: 9px 11px;
  border: 1px solid var(--success-line);
  border-radius: var(--radius-sm);
  background: var(--success-soft);
  color: var(--success);
  font-size: 12px;
  line-height: 1.55;
}

.canary-result-label {
  flex-shrink: 0;
  font-size: 9px;
  letter-spacing: .1em;
}

.canary-result .meta-tag {
  color: var(--success);
  border-color: var(--success-line);
  background: rgba(255, 253, 248, .7);
}

.canary-result .btn {
  margin-left: auto;
}

.canary-events {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.canary-events-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.canary-events-head .section-kicker {
  margin: 0;
}

.canary-events-count {
  font-size: 9.5px;
  color: var(--text-muted);
}

.canary-table-wrap {
  max-height: 260px;
  overflow: auto;
}

.canary-table {
  min-width: 640px;
  font-size: 11.5px;
}

.canary-table td {
  padding: 7px 8px;
}

.canary-time-cell {
  white-space: nowrap;
}

.canary-time-cell .time-main {
  display: block;
  font-size: 10px;
  color: var(--text-muted);
  margin-bottom: 3px;
}

.canary-stack {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  min-width: 88px;
}

.canary-sub {
  font-size: 10px;
  line-height: 1.45;
  color: var(--text-muted);
}

.canary-sub-danger {
  color: var(--danger);
}

.canary-link-btn {
  padding: 3px 7px;
  font-size: 10.5px;
}

@media (max-width: 560px) {
  .canary-grid {
    grid-template-columns: 1fr;
  }

  .canary-result .btn {
    margin-left: 0;
  }
}
</style>
