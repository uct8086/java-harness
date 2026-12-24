<script setup>
import { computed, shallowRef } from 'vue'
import { migrateLegacyKnowledge } from '@/api/client'
import { apiErrorMessage, shortId } from '@/utils/display'
import ConfirmDialog from '@/components/ui/ConfirmDialog.vue'
import { useToast } from '@/composables/useToast'

const toast = useToast()
const emit = defineEmits(['migrated'])

const limit = shallowRef(100)
const dryRun = shallowRef(false)
const running = shallowRef(false)
const result = shallowRef(null)
const confirmOpen = shallowRef(false)

const actionLabel = computed(() => {
  if (running.value) return '迁移执行中…'
  return dryRun.value ? '预演迁移（不写入 / 不删除）' : '开始迁移'
})

const confirmMessage = computed(
  () =>
    `确认执行正式迁移（本批最多 ${Number(limit.value) || 0} 条）？将写入 MySQL 知识库并删除已迁移的旧 vector_store 行；失败行保留可重试。`
)

const stats = computed(() => {
  const res = result.value
  if (!res?.ok) return []
  return [
    { key: 'scanned', label: '扫描旧行 · scanned', value: res.scanned ?? 0, cardClass: '' },
    {
      key: 'migrated',
      label: `${res.dryRun ? '将迁移' : '已迁移'} · migrated`,
      value: res.migrated ?? 0,
      cardClass: 'stat-card-ok'
    },
    {
      key: 'duplicate',
      label: '重复跳过 · duplicate',
      value: res.duplicate ?? 0,
      cardClass: 'stat-card-warn'
    },
    {
      key: 'skippedEmpty',
      label: '空内容跳过 · skippedEmpty',
      value: res.skippedEmpty ?? 0,
      cardClass: 'stat-card-warn'
    },
    {
      key: 'failed',
      label: '失败 · failed',
      value: res.failed ?? 0,
      cardClass: (res.failed ?? 0) > 0 ? 'stat-card-danger' : ''
    },
    {
      key: 'deletedLegacy',
      label: '删除旧行 · deletedLegacy',
      value: res.deletedLegacy ?? 0,
      cardClass: 'stat-card-ok'
    }
  ]
})

const hasPartialErrors = computed(() => {
  const res = result.value
  return !!res?.ok && ((res.failed ?? 0) > 0 || (Array.isArray(res.errors) && res.errors.length > 0))
})

function validateLimit() {
  const value = Number(limit.value)
  if (!Number.isInteger(value) || value < 1 || value > 500) {
    toast.err('limit 必须为 1..500 的整数')
    return null
  }
  return value
}

async function run() {
  if (running.value) return
  const value = validateLimit()
  if (value == null) return
  running.value = true
  result.value = null
  try {
    const res = await migrateLegacyKnowledge({ limit: value, dryRun: dryRun.value })
    result.value = res
    if (res?.ok) {
      const partial = (res.failed ?? 0) > 0 || (Array.isArray(res.errors) && res.errors.length > 0)
      if (partial) {
        toast.warn('部分旧行未完成迁移或旧行清理失败，详情见错误明细')
      } else if (res.dryRun) {
        toast.ok(`预演完成：将迁移 ${res.migrated ?? 0} 条`)
      } else {
        toast.ok(`迁移完成：已迁移 ${res.migrated ?? 0} 条`)
      }
      emit('migrated', res)
    } else {
      toast.err(`迁移失败：${res?.error || '未知错误'}`)
    }
  } catch (e) {
    toast.err(apiErrorMessage(e, '迁移请求失败'), {
      action: { label: '重试', onClick: run }
    })
  } finally {
    running.value = false
  }
}

function onRunClick() {
  if (running.value) return
  if (validateLimit() == null) return
  if (dryRun.value) {
    run()
    return
  }
  confirmOpen.value = true
}

async function confirmRun() {
  await run()
  confirmOpen.value = false
}

function cancelConfirm() {
  if (running.value) return
  confirmOpen.value = false
}
</script>

<template>
  <div class="migrator-panel">
    <section class="migrator-card card" aria-labelledby="migrator-heading">
      <div class="section-head">
        <div class="section-heading">
          <p class="section-kicker mono">LEGACY / VECTOR_STORE → KNOWLEDGE</p>
          <h2 id="migrator-heading" class="section-title">旧数据迁移</h2>
        </div>
        <span class="meta-tag">public.vector_store</span>
      </div>

      <p class="migrator-lead">
        把旧共享 <code>vector_store</code> 中无 <code>type=knowledge</code> 的历史知识迁入新知识库
        （MySQL 真相源 + <code>knowledge_chunk_vec</code>），自动去重、跳过 memory 与空内容；
        需要宿主机 Ollama 提供 embedding。
      </p>

      <div class="migrator-grid">
        <div class="run-form">
          <div class="field">
            <label class="label" for="migrate-limit">批次上限 limit</label>
            <input
              id="migrate-limit"
              v-model.number="limit"
              class="input mono"
              type="number"
              min="1"
              max="500"
              step="1"
              :disabled="running"
            />
            <p class="field-hint">
              默认 100，范围 1..500；请求未传时后端使用配置 legacy-migration-batch-size。
            </p>
          </div>

          <label class="check-row" for="migrate-dry-run">
            <input id="migrate-dry-run" v-model="dryRun" type="checkbox" :disabled="running" />
            <span class="check-text">
              <strong>dryRun 预演</strong>
              <small>只统计会迁移 / 重复 / 跳过的行，不写 MySQL、不删除旧向量。</small>
            </span>
          </label>

          <button type="button" class="btn btn-primary run-btn" :disabled="running" @click="onRunClick">
            {{ actionLabel }}
          </button>

          <div v-if="running" class="migrator-busy pulse" role="status" aria-live="polite">
            正在逐行迁移并调用 Ollama embedding（批量较大时可能需要数分钟），请保持页面打开…
          </div>
        </div>

        <ul class="notes-list">
          <li>
            迁移对象：旧共享 <code>public.vector_store</code> 中无 <code>type=knowledge</code> 的历史知识行；
            自动排除 <code>type=memory</code> 与已标记知识行。
          </li>
          <li>
            目标：MySQL 真相源 <code>harness_knowledge_document/chunk</code> + 独立向量表
            <code>knowledge_chunk_vec</code>；迁移文档固定 owner=null、visibility=shared（旧知识全局共享）、
            source_type=legacy，metadata 走白名单过滤。
          </li>
          <li>
            幂等去重：MySQL 已存在相同 <code>content_hash</code> 的 active 文档则跳过入库并清理旧行；
            空内容跳过并尽量清理旧行；迁移成功后删除旧行，删除失败仅记 errors 不回滚；ingest 失败保留旧行可重试。
          </li>
          <li>
            可多次点击重复执行；超过单批 limit 时再次执行，直到 <code>scanned</code> 小于 limit 或为 0。
          </li>
          <li>
            依赖：PostgreSQL/pgvector、MySQL 与 Ollama <code>bge-m3</code> embedding 均可用。
          </li>
        </ul>
      </div>

      <section v-if="result" class="result-block" aria-live="polite">
        <template v-if="result.ok">
          <header class="result-head">
            <span class="meta-tag meta-tag-accent">
              {{ result.dryRun ? 'DRY RUN / 预演完成' : 'MIGRATION / 执行完成' }}
            </span>
            <span class="result-mode">{{ result.dryRun ? '未写库 · 未删除' : '已执行迁移' }}</span>
          </header>

          <div class="stat-grid">
            <div v-for="stat in stats" :key="stat.key" class="stat-card" :class="stat.cardClass">
              <span class="stat-value mono">{{ stat.value }}</span>
              <span class="stat-label">{{ stat.label }}</span>
            </div>
          </div>

          <p v-if="result.dryRun" class="result-note">
            预演模式：本次仅返回统计，MySQL 与旧 <code>vector_store</code> 均未修改；关闭 dryRun 后可正式执行。
          </p>
          <p v-if="hasPartialErrors" class="result-warn">
            部分旧行未完成迁移或旧行清理失败：失败的 ingest 已保留旧行可再次重试，详情见下方错误明细。
          </p>

          <div v-if="result.errors?.length" class="errors-block">
            <h3 class="errors-title">
              错误明细
              <span class="mono">（{{ result.errors.length }} 条 · 最多保留前 20 条）</span>
            </h3>
            <ul class="error-list">
              <li v-for="(item, i) in result.errors" :key="i" class="error-item">
                <span class="error-id mono" :title="item.legacyId">legacy · {{ shortId(item.legacyId) }}</span>
                <span class="error-text">{{ item.error }}</span>
              </li>
            </ul>
          </div>
          <p v-else class="no-errors mono">errors · 0 条</p>
        </template>
        <div v-else class="result-error" role="alert">
          迁移失败：{{ result.error || '未知错误' }}
        </div>
      </section>
    </section>

    <ConfirmDialog
      :open="confirmOpen"
      title="开始迁移旧数据"
      eyebrow="LEGACY / MIGRATION"
      :message="confirmMessage"
      confirm-text="开始迁移"
      danger
      :loading="running"
      @confirm="confirmRun"
      @cancel="cancelConfirm"
    />
  </div>
</template>

<style scoped>
.migrator-panel {
  flex: 1 1 auto;
  height: 100%;
  min-height: 0;
  overflow-y: auto;
  padding-right: 4px;
}

.migrator-card {
  padding: 16px 16px 18px;
}

.section-heading {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.migrator-lead {
  margin: 8px 0 14px;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-muted);
}

.migrator-lead code,
.notes-list code {
  font-size: 11.5px;
  padding: 1px 5px;
  border-radius: var(--radius-xs);
  background: rgba(180, 83, 9, .1);
  color: var(--accent);
  overflow-wrap: anywhere;
}

.migrator-grid {
  display: grid;
  grid-template-columns: minmax(250px, 330px) minmax(0, 1fr);
  gap: 20px;
  align-items: start;
}

.run-form {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 13px;
  border: 1px solid var(--border-soft);
  border-radius: var(--radius);
  background: var(--panel-soft);
}

.check-row {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  padding: 10px 11px;
  border: 1px dashed var(--border);
  border-radius: 9px;
  background: rgba(255, 253, 248, .6);
  cursor: pointer;
}

.check-row input[type="checkbox"] {
  margin-top: 2px;
}

.check-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.check-text strong {
  font-size: 12.5px;
}

.check-text small {
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--text-muted);
}

.notes-list {
  margin: 0;
  padding: 4px 0 0 18px;
  display: flex;
  flex-direction: column;
  gap: 9px;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-muted);
}

.migrator-busy {
  padding: 8px 10px;
  border: 1px solid var(--warning-line);
  border-radius: var(--radius-sm);
  background: var(--warning-soft);
  color: var(--warning);
  font-size: 12px;
  line-height: 1.55;
}

.result-note,
.result-warn,
.result-error {
  margin-top: 10px;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--panel-soft);
  color: var(--text-muted);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.result-warn {
  border-color: var(--warning-line);
  background: var(--warning-soft);
  color: var(--warning);
}

.result-error {
  border-color: var(--danger-line);
  background: var(--danger-soft);
  color: var(--danger);
}

.result-block {
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px dashed var(--border);
}

.result-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.result-mode {
  font-size: 11.5px;
  color: var(--text-muted);
}

.errors-block {
  margin-top: 14px;
}

.errors-title {
  margin: 0 0 8px;
  font-family: var(--font-serif);
  font-size: 15px;
  font-weight: 600;
}

.errors-title .mono {
  font-size: 10.5px;
  font-weight: 400;
  color: var(--text-muted);
}

.error-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.error-item {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 10px;
  padding: 8px 10px;
  border: 1px solid var(--danger-line);
  border-radius: 8px;
  background: var(--danger-soft);
  font-size: 12px;
  line-height: 1.5;
}

.error-id {
  color: var(--danger);
  font-weight: 600;
}

.error-text {
  color: var(--danger);
  overflow-wrap: anywhere;
}

.no-errors {
  margin: 14px 0 0;
  font-size: 11.5px;
  color: var(--success);
}

@media (max-width: 820px) {
  .migrator-grid {
    grid-template-columns: 1fr;
  }
}
</style>
