<script setup>
import { onMounted, shallowRef } from 'vue'
import { getPermissionMode, setPermissionMode, getTotalCost } from '@/api/client'
import { formatNumber, formatCost } from '@/utils/format'
import { apiErrorMessage } from '@/utils/display'
import PageHeader from '@/components/ui/PageHeader.vue'
import EmptyState from '@/components/ui/EmptyState.vue'

const MODES = [
  { value: 'DEFAULT', desc: '写入/执行前询问（日常开发默认）' },
  { value: 'AUTO', desc: '允许所有操作不询问（沙箱环境）' },
  { value: 'PLAN_MODE', desc: '阻止所有写入（大型重构先审阅）' },
  { value: 'READ_ONLY', desc: '仅允许读取操作' }
]

const mode = shallowRef('')
const saving = shallowRef(false)
const cost = shallowRef(null)
const loading = shallowRef(false)
const error = shallowRef('')
const notice = shallowRef('')

async function load() {
  loading.value = true
  error.value = ''
  try {
    mode.value = await getPermissionMode()
    cost.value = await getTotalCost()
  } catch (e) {
    error.value = apiErrorMessage(e, '加载设置失败')
  } finally {
    loading.value = false
  }
}

async function save() {
  if (!mode.value || saving.value) return
  saving.value = true
  notice.value = ''
  error.value = ''
  try {
    mode.value = await setPermissionMode(mode.value)
    notice.value = `权限模式已保存：${mode.value}`
  } catch (e) {
    error.value = apiErrorMessage(e, '保存权限模式失败')
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="page settings-page">
    <PageHeader
      kicker="SYSTEM / CONSOLE SETTINGS"
      title="设置"
      description="权限模式与全局 Token / 费用统计。"
    />

    <div v-if="notice" class="notice notice-ok" role="status" aria-live="polite">
      <span>{{ notice }}</span>
      <button type="button" class="notice-close" aria-label="关闭提示" @click="notice = ''">×</button>
    </div>
    <div v-if="error" class="notice notice-err" role="alert">
      <span>{{ error }}</span>
      <button type="button" class="btn btn-sm btn-ghost" @click="load">重试</button>
    </div>

    <section class="panel settings-block" aria-labelledby="permission-heading">
      <header class="block-head">
        <div>
          <p class="section-kicker mono">ACCESS / PERMISSION MODE</p>
          <h2 id="permission-heading" class="section-title">权限模式</h2>
        </div>
        <span v-if="mode" class="meta-tag meta-tag-accent">当前 · {{ mode }}</span>
      </header>
      <p class="block-lead">控制 Agent 处理潜在破坏性操作的方式。</p>

      <fieldset class="mode-fieldset" :disabled="loading || saving">
        <legend class="sr-only">选择权限模式</legend>
        <div class="mode-grid" role="radiogroup" aria-label="权限模式">
          <label
            v-for="m in MODES"
            :key="m.value"
            class="mode-card"
            :class="{ active: mode === m.value }"
          >
            <input
              v-model="mode"
              type="radio"
              name="permission-mode"
              :value="m.value"
              :disabled="loading || saving"
            />
            <span class="mode-body">
              <span class="mode-name mono">{{ m.value }}</span>
              <span class="mode-desc">{{ m.desc }}</span>
            </span>
            <span class="mode-check mono" aria-hidden="true">{{ mode === m.value ? '●' : '○' }}</span>
          </label>
        </div>
      </fieldset>

      <div class="block-actions">
        <span v-if="loading" class="field-hint pulse">正在加载当前模式…</span>
        <button
          type="button"
          class="btn btn-primary"
          :disabled="saving || loading || !mode"
          @click="save"
        >
          {{ saving ? '保存中…' : '保存权限模式' }}
        </button>
      </div>
    </section>

    <section class="panel settings-block" aria-labelledby="cost-heading">
      <header class="block-head">
        <div>
          <p class="section-kicker mono">USAGE / COST LEDGER</p>
          <h2 id="cost-heading" class="section-title">累计费用</h2>
        </div>
      </header>

      <div v-if="cost" class="stat-grid cost-grid">
        <div class="stat-card">
          <span class="stat-value mono">{{ formatNumber(cost.inputTokens) }}</span>
          <span class="stat-label">输入 Tokens</span>
        </div>
        <div class="stat-card">
          <span class="stat-value mono">{{ formatNumber(cost.outputTokens) }}</span>
          <span class="stat-label">输出 Tokens</span>
        </div>
        <div class="stat-card">
          <span class="stat-value mono">{{ formatNumber(cost.totalTokens) }}</span>
          <span class="stat-label">合计 Tokens</span>
        </div>
        <div class="stat-card stat-card-ok">
          <span class="stat-value mono">{{ formatCost(cost.cost) }}</span>
          <span class="stat-label">费用</span>
        </div>
      </div>
      <EmptyState v-else-if="loading" tone="loading" title="正在加载费用统计…" />
      <EmptyState
        v-else
        icon="∅"
        title="暂无费用统计"
        description="发起一次对话后，这里会显示累计 Token 与费用。"
      />
    </section>
  </div>
</template>

<style scoped>
.settings-page {
  max-width: 920px;
}

.settings-block {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 18px 20px;
}

.block-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.block-lead {
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-muted);
}

.mode-fieldset {
  margin: 0;
  padding: 0;
  border: none;
  min-width: 0;
}

.mode-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(230px, 1fr));
  gap: 10px;
}

.mode-card {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--panel);
  cursor: pointer;
  transition: border-color .15s ease, background .15s ease, box-shadow .15s ease;
}

.mode-card input[type="radio"] {
  margin-top: 2px;
}

.mode-card:hover {
  background: var(--panel-soft);
}

.mode-card:focus-within {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px rgba(180, 83, 9, .14);
}

.mode-card.active {
  border-color: var(--primary-line);
  background: linear-gradient(180deg, var(--panel), var(--primary-soft));
  box-shadow: 0 6px 16px rgba(14, 106, 99, .1);
}

.mode-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.mode-name {
  font-size: 12px;
  font-weight: 600;
  letter-spacing: .04em;
  color: var(--text);
}

.mode-desc {
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-muted);
}

.mode-check {
  flex-shrink: 0;
  color: var(--text-faint);
  font-size: 13px;
}

.mode-card.active .mode-check {
  color: var(--primary);
}

.block-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.block-actions .btn {
  margin-left: auto;
}

.cost-grid {
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
}
</style>
