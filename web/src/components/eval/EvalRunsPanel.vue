<script setup>
import { computed, watch } from 'vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import EvalVerdictBadge from './EvalVerdictBadge.vue'
import {
  buildCountItems,
  formatDateTime,
  formatPercent,
  isActiveRunStatus
} from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'
import { shortId } from '@/utils/display'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  runs: { type: Array, default: () => [] },
  loading: { type: Boolean, default: false },
  loadingMore: { type: Boolean, default: false },
  hasMore: { type: Boolean, default: false },
  error: { type: String, default: '' },
  busyId: { type: String, default: '' },
  busyAction: { type: String, default: '' }
})

const emit = defineEmits(['open', 'refresh', 'load-more', 'cancel', 'rescore', 'resume', 'create'])

const toast = useToast()

const fieldsHelpTip = glossaryTip('list.fieldsHelp')

watch(
  () => props.error,
  (message) => {
    if (!message) return
    toast.err(message, { action: { label: '重试', onClick: () => emit('refresh') } })
  }
)

function actionLabel(action) {
  if (action === 'cancel') return '取消中…'
  if (action === 'rescore') return '重评中…'
  if (action === 'resume') return '恢复中…'
  return '处理中…'
}

const rows = computed(() => {
  const list = Array.isArray(props.runs) ? props.runs : []
  return list.map((run, index) => {
    const counts = run?.counts || {}
    const status = String(run?.status || '').toUpperCase()
    const busy = !!run?.id && props.busyId === run.id
    const plannedValue = run?.plannedTrials ?? counts.planned
    const coverageValue = run?.coverage ?? counts.coverage
    return {
      raw: run,
      key: run?.id || `run-${index}`,
      sequence: String(index + 1).padStart(2, '0'),
      id: run?.id || '',
      name: run?.name || '未命名运行',
      isCanary: /canary/i.test(String(run?.name || '')),
      note: run?.note || '',
      suiteId: run?.suiteId || '—',
      suiteVersion: run?.suiteVersion ?? '—',
      status,
      epochs: run?.epochs ?? '—',
      planned: plannedValue == null ? '—' : plannedValue,
      passAt1Label: formatPercent(run?.passAt1),
      coverageLabel: formatPercent(coverageValue),
      countItems: buildCountItems(run?.counts).map((item) => ({
        ...item,
        tip: {
          ...glossaryTip(item.tipKey),
          text: `${glossaryText(item.tipKey)}\n当前值 ${item.value}`
        }
      })),
      gatePassed: run?.gatePassed === true ? true : run?.gatePassed === false ? false : '',
      createdAtLabel: formatDateTime(run?.createdAt),
      finishedAtLabel: run?.finishedAt ? formatDateTime(run.finishedAt) : '—',
      canCancel: isActiveRunStatus(status),
      canRescore: status === 'COMPLETED' || status === 'FAILED',
      canResume: status === 'FAILED' || status === 'CANCELLED',
      busy,
      busyLabel: busy ? actionLabel(props.busyAction) : ''
    }
  })
})
</script>

<template>
  <section class="runs-panel" aria-labelledby="eval-runs-heading">
    <header class="runs-toolbar">
      <div class="toolbar-title">
        <h2 id="eval-runs-heading" class="toolbar-kicker mono">RUN LEDGER / ARCHIVE</h2>
        <span class="toolbar-count mono">{{ rows.length }}{{ hasMore ? '+' : '' }} 条</span>
        <AppTooltip v-bind="fieldsHelpTip" :underline="false">
          <span class="toolbar-help mono" aria-label="列表字段说明">?</span>
        </AppTooltip>
      </div>
      <div class="toolbar-group">
        <button type="button" class="btn btn-sm" :disabled="loading || loadingMore" @click="emit('refresh')">
          {{ loading ? '刷新中…' : '↻ 刷新' }}
        </button>
      </div>
    </header>

    <div class="list-scroll">
      <EmptyState v-if="loading && !rows.length" tone="loading" title="正在调取运行台账…" />

      <EmptyState
        v-else-if="!rows.length"
        :tone="error ? 'error' : 'neutral'"
        :icon="error ? '!' : '∅'"
        :title="error ? '运行记录加载失败' : '尚无评测运行记录。'"
        :description="error ? error : '点击「＋ 发起评测」选择套件并启动第一次测量；或先在「评测套件」查看套件档案。'"
      >
        <template v-if="error" #action>
          <button type="button" class="btn btn-primary btn-sm" @click="emit('refresh')">重试</button>
        </template>
        <template v-else #action>
          <button type="button" class="btn btn-primary btn-sm" @click="emit('create')">＋ 发起评测</button>
        </template>
      </EmptyState>

      <div v-else class="eval-ledger-wrap" :class="{ 'is-loading': loading }">
        <table class="eval-table runs-table">
          <thead>
            <tr>
              <th scope="col">#</th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.status')">状态</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.run')">运行 / 备注</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.suite')">套件</AppTooltip></th>
              <th scope="col">
                <AppTooltip v-bind="glossaryTip('list.epochs')">epochs</AppTooltip>
                ×
                <AppTooltip v-bind="glossaryTip('list.planned')">planned</AppTooltip>
              </th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.passAt1')">pass@1</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.coverage')">coverage</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.counts')">counts</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.gate')">gate</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.time')">时间</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('list.actions')">操作</AppTooltip></th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="(row, i) in rows"
              :key="row.key"
              class="run-row stagger-item"
              :class="{ 'is-busy': row.busy }"
              :style="{ '--i': i }"
              tabindex="0"
              @click="emit('open', row.raw)"
              @keydown.enter.self="emit('open', row.raw)"
            >
              <td class="num seq-cell">{{ row.sequence }}</td>
              <td>
                <EvalVerdictBadge kind="status" :value="row.status" />
              </td>
              <td class="run-main-cell">
                <div class="run-name-row">
                  <div class="run-name">{{ row.name }}</div>
                  <span v-if="row.isCanary" class="badge badge-accent run-canary-badge">
                    <AppTooltip v-bind="glossaryTip('run.canary')" :underline="false">CANARY</AppTooltip>
                  </span>
                </div>
                <div v-if="row.note" class="run-note" :title="row.note">{{ row.note }}</div>
                <div class="run-id mono" :title="row.id">id · {{ shortId(row.id, 8) }}</div>
              </td>
              <td>
                <AppTooltip v-bind="glossaryTip('list.suite')">
                  <span class="mono suite-cell">{{ row.suiteId }}@v{{ row.suiteVersion }}</span>
                </AppTooltip>
              </td>
              <td class="num">
                <AppTooltip v-bind="glossaryTip('list.epochs')">{{ row.epochs }}</AppTooltip>
                ×
                <AppTooltip v-bind="glossaryTip('list.planned')">{{ row.planned }}</AppTooltip>
              </td>
              <td class="num">
                <AppTooltip v-bind="glossaryTip('list.passAt1')">{{ row.passAt1Label }}</AppTooltip>
              </td>
              <td class="num">
                <AppTooltip v-bind="glossaryTip('list.coverage')">{{ row.coverageLabel }}</AppTooltip>
              </td>
              <td class="counts-cell">
                <div v-if="row.countItems.length" class="counts-chips mono">
                  <AppTooltip v-for="item in row.countItems" :key="item.key" v-bind="item.tip">
                    <span class="count-chip-line">{{ item.label }} {{ item.value }}</span>
                  </AppTooltip>
                </div>
                <span v-else class="muted">—</span>
              </td>
              <td>
                <EvalVerdictBadge kind="gate" :value="row.gatePassed" />
              </td>
              <td class="time-cell mono">
                <AppTooltip v-bind="glossaryTip('list.time')">
                  <span>{{ row.createdAtLabel }}</span>
                </AppTooltip>
                <AppTooltip v-bind="glossaryTip('list.finishedAt')">
                  <span class="time-sub">完成 {{ row.finishedAtLabel }}</span>
                </AppTooltip>
              </td>
              <td>
                <div class="row-actions">
                  <button type="button" class="btn btn-sm" @click.stop="emit('open', row.raw)">详情</button>
                  <button
                    v-if="row.canCancel"
                    type="button"
                    class="btn btn-sm btn-danger"
                    :disabled="row.busy"
                    @click.stop="emit('cancel', row.raw)"
                  >
                    {{ row.busy && busyAction === 'cancel' ? row.busyLabel : '取消' }}
                  </button>
                  <button
                    v-if="row.canResume"
                    type="button"
                    class="btn btn-sm btn-primary"
                    :disabled="row.busy"
                    @click.stop="emit('resume', row.raw)"
                  >
                    {{ row.busy && busyAction === 'resume' ? row.busyLabel : '恢复' }}
                  </button>
                  <button
                    v-if="row.canRescore"
                    type="button"
                    class="btn btn-sm"
                    :disabled="row.busy"
                    @click.stop="emit('rescore', row.raw)"
                  >
                    {{ row.busy && busyAction === 'rescore' ? row.busyLabel : '重评' }}
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <footer class="pager">
      <span class="pager-info mono">
        已加载 {{ rows.length }} 条
        <template v-if="hasMore"> · 每批 20 条</template>
        <template v-else-if="rows.length"> · 已到末尾</template>
      </span>
      <button
        v-if="hasMore"
        type="button"
        class="btn btn-sm"
        :disabled="loading || loadingMore"
        @click="emit('load-more')"
      >
        {{ loadingMore ? '加载中…' : '加载更多 ↓' }}
      </button>
    </footer>
  </section>
</template>

<style scoped>
.runs-panel {
  flex: 1 1 auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.runs-toolbar {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px 12px;
  flex-wrap: wrap;
  padding: 0 2px;
}

.toolbar-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.toolbar-kicker {
  margin: 0;
  font-size: 9px;
  font-weight: 600;
  letter-spacing: .15em;
  color: var(--accent);
}

.toolbar-count {
  font-size: 10px;
  color: var(--text-muted);
}

.toolbar-help {
  display: inline-grid;
  place-items: center;
  width: 16px;
  height: 16px;
  border: 1px solid var(--border-strong);
  border-radius: 50%;
  color: var(--text-muted);
  font-size: 9px;
  line-height: 1;
}

.list-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding-right: 2px;
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.list-scroll .state-block {
  margin-block: auto;
}

.list-scroll .eval-ledger-wrap {
  width: max-content;
  min-width: 100%;
  overflow: visible;
}

.runs-table {
  min-width: 1120px;
}

.runs-table thead th {
  position: sticky;
  top: 0;
  z-index: 2;
  box-shadow: inset 0 -1px 0 var(--border);
}

.run-row {
  cursor: pointer;
}

.run-row:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: -2px;
}

.run-row.is-busy td {
  opacity: .7;
}

.seq-cell {
  color: var(--accent);
  font-size: 10px;
  width: 34px;
}

.run-main-cell {
  min-width: 190px;
  max-width: 280px;
}

.run-name {
  font-family: var(--font-serif);
  font-size: 14px;
  font-weight: 600;
  line-height: 1.35;
  overflow-wrap: anywhere;
}

.run-name-row {
  display: flex;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 4px;
}

.run-canary-badge {
  flex-shrink: 0;
  margin-top: 1px;
  font-size: 8.5px;
  padding: 1px 6px;
}

.run-note {
  margin-top: 2px;
  font-size: 11.5px;
  line-height: 1.45;
  color: var(--text-muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
}

.run-id {
  margin-top: 3px;
  font-size: 9.5px;
  color: var(--text-faint);
}

.suite-cell {
  font-size: 11px;
  color: var(--text);
  white-space: nowrap;
}

.counts-cell {
  min-width: 150px;
  max-width: 230px;
}

.counts-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 8px;
  font-size: 9.5px;
  line-height: 1.55;
  color: var(--text-muted);
}

.count-chip-line {
  white-space: nowrap;
}

.time-cell {
  font-size: 10px;
  line-height: 1.55;
  color: var(--text-muted);
  white-space: nowrap;
}

.time-cell .app-tooltip-trigger {
  display: flex;
  width: fit-content;
}

.time-sub {
  color: var(--text-faint);
}

.row-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  min-width: 96px;
}

.pager {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
}

.pager-info {
  font-size: 11px;
  color: var(--text-muted);
}
</style>
