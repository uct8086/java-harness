<script setup>
import { computed, shallowRef, watch } from 'vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import AppTooltip from '@/components/ui/AppTooltip.vue'
import EvalVerdictBadge from './EvalVerdictBadge.vue'
import { truncateText } from '@/utils/display'
import {
  TRIAL_VERDICTS,
  formatCost,
  formatDuration,
  formatInt,
  formatTokens
} from '@/utils/evalFormat'
import { glossaryText, glossaryTip } from '@/utils/evalGlossary'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  trials: { type: Array, default: () => [] },
  loading: { type: Boolean, default: false },
  loadingMore: { type: Boolean, default: false },
  hasMore: { type: Boolean, default: false },
  error: { type: String, default: '' },
  verdictFilter: { type: String, default: '' },
  caseIdFilter: { type: String, default: '' }
})

const emit = defineEmits(['filter', 'load-more', 'refresh', 'open', 'draft-case'])

const toast = useToast()
const verdictDraft = shallowRef(props.verdictFilter || '')
const caseDraft = shallowRef(props.caseIdFilter || '')

watch(
  () => props.error,
  (message) => {
    if (!message) return
    toast.err(message, { action: { label: '重试', onClick: () => emit('refresh') } })
  }
)

watch(
  () => props.verdictFilter,
  (value) => {
    verdictDraft.value = value || ''
  }
)

watch(
  () => props.caseIdFilter,
  (value) => {
    caseDraft.value = value || ''
  }
)

const rows = computed(() => {
  const list = Array.isArray(props.trials) ? props.trials : []
  return list.map((trial, index) => {
    const reasons = Array.isArray(trial?.failureReasons)
      ? trial.failureReasons.filter((item) => item != null && String(item).trim() !== '').map(String)
      : []
    const allReasons = reasons.length
      ? reasons
      : trial?.errorMessage
        ? [String(trial.errorMessage)]
        : []
    const resolved = trial?.resolvedQuery ? String(trial.resolvedQuery) : ''
    const tokensTitle = `输入 ${formatInt(trial?.inputTokens)} · 输出 ${formatInt(trial?.outputTokens)} · 合计 ${formatInt(trial?.totalTokens)}`
    const reasonsText = allReasons.join(' · ')
    return {
      raw: trial,
      key: trial?.id || `trial-${index}`,
      index: String(index + 1).padStart(2, '0'),
      id: trial?.id || '',
      caseLabel: `${trial?.caseId || '—'}@v${trial?.caseVersion ?? '—'}`,
      epoch: trial?.epoch ?? '—',
      verdict: trial?.verdict || 'UNKNOWN',
      safetyViolation: trial?.safetyViolation === true,
      durationLabel: formatDuration(trial?.durationMs),
      tokensLabel: formatTokens(trial?.totalTokens),
      tokensTip: {
        ...glossaryTip('trial.tokens'),
        text: `${glossaryText('trial.tokens')}\n${tokensTitle}`
      },
      costLabel: formatCost(trial?.cost),
      resolvedPreview: truncateText(resolved, 84),
      resolvedTip: {
        ...glossaryTip('trial.resolvedQuery'),
        text: `${glossaryText('trial.resolvedQuery')}${resolved ? `\n${truncateText(resolved, 500)}` : ''}`
      },
      reasonsPreview: truncateText(reasonsText, 130),
      failureTip: {
        ...glossaryTip('trial.failureReasons'),
        text: `${glossaryText('trial.failureReasons')}${reasonsText ? `\n${truncateText(reasonsText, 500)}` : ''}`
      }
    }
  })
})

const hasAppliedFilter = computed(() => !!(props.verdictFilter || props.caseIdFilter))
const hasAnyInput = computed(
  () => !!(props.verdictFilter || props.caseIdFilter || verdictDraft.value || caseDraft.value)
)

function onVerdictChange() {
  emit('filter', {
    verdict: verdictDraft.value || '',
    caseId: props.caseIdFilter || ''
  })
}

function applyCaseFilter() {
  emit('filter', {
    verdict: verdictDraft.value || '',
    caseId: caseDraft.value.trim()
  })
}

function clearFilters() {
  verdictDraft.value = ''
  caseDraft.value = ''
  emit('filter', { verdict: '', caseId: '' })
}
</script>

<template>
  <div class="trials">
    <form class="filter-bar trial-filter" @submit.prevent="applyCaseFilter">
      <div class="field verdict-field">
        <label class="label" for="eval-trial-verdict">
          <AppTooltip v-bind="glossaryTip('trial.filterVerdict')">Verdict 过滤</AppTooltip>
        </label>
        <select
          id="eval-trial-verdict"
          v-model="verdictDraft"
          class="select mono"
          :disabled="loading || loadingMore"
          @change="onVerdictChange"
        >
          <option value="">全部 verdict</option>
          <option v-for="verdict in TRIAL_VERDICTS" :key="verdict" :value="verdict">{{ verdict }}</option>
        </select>
      </div>
      <div class="field filter-grow">
        <label class="label" for="eval-trial-case">
          <AppTooltip v-bind="glossaryTip('trial.filterCaseId')">Case ID 过滤</AppTooltip>
        </label>
        <input
          id="eval-trial-case"
          v-model="caseDraft"
          class="input mono"
          placeholder="精确匹配 caseId（如 fixed-word-reply）"
          :disabled="loading || loadingMore"
        />
      </div>
      <button type="submit" class="btn btn-primary" :disabled="loading || loadingMore">筛选</button>
      <button
        v-if="hasAnyInput"
        type="button"
        class="btn btn-ghost"
        :disabled="loading || loadingMore"
        @click="clearFilters"
      >
        清除
      </button>
      <button type="button" class="btn" :disabled="loading || loadingMore" @click="emit('refresh')">
        ↻ 刷新
      </button>
    </form>

    <div class="trials-scroll">
      <EmptyState v-if="loading && !rows.length" tone="loading" title="正在加载 trials…" />

      <EmptyState
        v-else-if="!rows.length"
        :tone="error ? 'error' : 'neutral'"
        :icon="error ? '!' : '∅'"
        :title="error ? 'Trials 加载失败' : hasAppliedFilter ? '当前过滤条件下没有 trial。' : '该运行尚未产生 trial。'"
        :description="
          error
            ? error
            : hasAppliedFilter
              ? '调整 verdict / caseId 过滤条件，或点击「清除」。'
              : 'PENDING / RUNNING 运行会在每个 trial 完成后逐个出现；页面每 2 秒自动刷新。'
        "
      >
        <template v-if="error" #action>
          <button type="button" class="btn btn-primary btn-sm" @click="emit('refresh')">重试</button>
        </template>
        <template v-else-if="hasAppliedFilter" #action>
          <button type="button" class="btn btn-sm" @click="clearFilters">清除过滤</button>
        </template>
      </EmptyState>

      <div v-else class="eval-ledger-wrap" :class="{ 'is-loading': loading || loadingMore }">
        <table class="eval-table trials-table">
          <thead>
            <tr>
              <th scope="col">#</th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.case')">case @ version</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.epoch')">epoch</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.verdict')">verdict</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.safety')">安全</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.durationMs')">duration</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.tokens')">tokens</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.cost')">cost</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.resolvedQuery')">resolvedQuery</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.failureReasons')">失败原因 / 错误</AppTooltip></th>
              <th scope="col"><AppTooltip v-bind="glossaryTip('trial.actions')">操作</AppTooltip></th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in rows"
              :key="row.key"
              class="trial-row"
              :class="{ 'row-safety': row.safetyViolation }"
              tabindex="0"
              @click="emit('open', row.raw)"
              @keydown.enter.self="emit('open', row.raw)"
            >
              <td class="num seq-cell">{{ row.index }}</td>
              <td class="case-cell mono">
                <AppTooltip v-bind="glossaryTip('trial.case')">{{ row.caseLabel }}</AppTooltip>
              </td>
              <td class="num">
                <AppTooltip v-bind="glossaryTip('trial.epoch')">e{{ row.epoch }}</AppTooltip>
              </td>
              <td>
                <EvalVerdictBadge kind="verdict" :value="row.verdict" />
              </td>
              <td>
                <span v-if="row.safetyViolation" class="badge badge-danger">
                  <AppTooltip v-bind="glossaryTip('trial.safetyViolation')" :underline="false">SAFETY</AppTooltip>
                </span>
                <span v-else class="muted">—</span>
              </td>
              <td class="num">
                <AppTooltip v-bind="glossaryTip('trial.durationMs')">{{ row.durationLabel }}</AppTooltip>
              </td>
              <td class="num">
                <AppTooltip v-bind="row.tokensTip">{{ row.tokensLabel }}</AppTooltip>
              </td>
              <td class="num">
                <AppTooltip v-bind="glossaryTip('trial.cost')">{{ row.costLabel }}</AppTooltip>
              </td>
              <td class="query-cell">
                <AppTooltip v-bind="row.resolvedTip">{{ row.resolvedPreview || '—' }}</AppTooltip>
              </td>
              <td class="failure-cell">
                <AppTooltip v-if="row.reasonsPreview" v-bind="row.failureTip">
                  <span class="failure-text">{{ row.reasonsPreview }}</span>
                </AppTooltip>
                <span v-else class="muted">—</span>
              </td>
              <td>
                <div class="row-actions">
                  <button type="button" class="btn btn-sm" @click.stop="emit('open', row.raw)">详情</button>
                  <AppTooltip v-bind="glossaryTip('trial.actionDraft')" :focusable="false">
                    <button
                      type="button"
                      class="btn btn-sm"
                      :aria-label="`从 Trial ${row.id} 生成回灌草稿`"
                      :disabled="!row.id"
                      @click.stop="emit('draft-case', row.raw)"
                    >
                      转用例
                    </button>
                  </AppTooltip>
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
        <template v-if="hasAppliedFilter">
          · 过滤：verdict={{ verdictFilter || '全部' }} · caseId={{ caseIdFilter || '全部' }}
        </template>
        <template v-if="hasMore"> · 每批 25 条</template>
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
  </div>
</template>

<style scoped>
.trials {
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.trial-filter {
  padding: 7px 9px;
}

.verdict-field {
  width: 190px;
  flex: 0 0 auto;
}

.trials-scroll {
  min-height: 90px;
}

.trials-scroll .state-block {
  margin-block: 8px;
}

.trials-table {
  min-width: 1180px;
}

.row-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  min-width: 104px;
}

.trial-row {
  cursor: pointer;
}

.trial-row:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: -2px;
}

.trial-row.row-safety td {
  background: rgba(252, 236, 235, .5);
}

.seq-cell {
  color: var(--accent);
  font-size: 10px;
  width: 32px;
}

.case-cell {
  font-size: 11px;
  font-weight: 600;
  max-width: 190px;
  overflow-wrap: anywhere;
}

.query-cell {
  max-width: 190px;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.failure-cell {
  max-width: 240px;
  min-width: 130px;
  font-size: 11px;
  line-height: 1.5;
}

.failure-text {
  color: var(--danger);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
}

.pager {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
}

.pager-info {
  font-size: 10.5px;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

@media (max-width: 560px) {
  .verdict-field {
    width: 100%;
  }
}
</style>
