<script setup>
import { computed, onMounted, reactive, ref, shallowRef } from 'vue'
import { listSkills, addSkill } from '@/api/client'
import { apiErrorMessage } from '@/utils/display'
import { UNCATEGORIZED, categoryTokens, splitCategoryShorthand } from '@/utils/skills'
import PageHeader from '@/components/ui/PageHeader.vue'
import AppModal from '@/components/ui/AppModal.vue'
import AppDrawer from '@/components/ui/AppDrawer.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import Markdown from '@/components/Markdown.vue'
import SkillEditDialog from '@/components/skills/SkillEditDialog.vue'
import { useToast } from '@/composables/useToast'

const toast = useToast()
const skills = ref([])
const loading = shallowRef(false)

const selected = ref(null)
const drawerOpen = shallowRef(false)

const formOpen = shallowRef(false)
const saving = shallowRef(false)
const form = reactive({
  name: '',
  description: '',
  content: '',
  whenToUse: '',
  whenNotToUse: '',
  category: '',
  subcategory: ''
})

const editOpen = shallowRef(false)
const editingSkill = ref(null)
const categoryFilter = shallowRef('all')

function collectOptions(field) {
  const values = new Set()
  for (const skill of skills.value) {
    const value = (skill?.[field] || '').trim()
    if (value && value !== UNCATEGORIZED) values.add(value)
  }
  return [...values].sort((a, b) => a.localeCompare(b, 'zh-Hans-CN'))
}

const categoryOptions = computed(() => collectOptions('category'))
const subcategoryOptions = computed(() => collectOptions('subcategory'))

const categoryFilterOptions = computed(() => {
  const values = new Set()
  for (const skill of skills.value) {
    values.add((skill?.category || '').trim() || UNCATEGORIZED)
  }
  return [...values].sort((a, b) => {
    if (a === UNCATEGORIZED) return 1
    if (b === UNCATEGORIZED) return -1
    return a.localeCompare(b, 'zh-Hans-CN')
  })
})

const activeFilter = computed(() => {
  const value = categoryFilter.value
  if (value === 'all') return 'all'
  return categoryFilterOptions.value.includes(value) ? value : 'all'
})

const skillCards = computed(() => {
  const filter = activeFilter.value
  const cards = []
  skills.value.forEach((skill, index) => {
    const category = (skill?.category || '').trim() || UNCATEGORIZED
    if (filter !== 'all' && category !== filter) return
    cards.push({
      skill,
      index,
      number: String(index + 1).padStart(2, '0'),
      tokens: categoryTokens(skill)
    })
  })
  return cards
})

const selectedTokens = computed(() => (selected.value ? categoryTokens(selected.value) : []))

async function load() {
  loading.value = true
  try {
    const list = await listSkills()
    const next = Array.isArray(list) ? list : []
    skills.value = next
    if (selected.value) {
      const current = next.find((s) => s.name === selected.value.name)
      if (current) selected.value = current
      else {
        selected.value = null
        drawerOpen.value = false
      }
    }
  } catch (e) {
    toast.err(apiErrorMessage(e, '加载技能失败'), {
      action: { label: '重试', onClick: load }
    })
  } finally {
    loading.value = false
  }
}

function resetCreateForm() {
  form.name = ''
  form.description = ''
  form.content = ''
  form.whenToUse = ''
  form.whenNotToUse = ''
  form.category = ''
  form.subcategory = ''
}

function openForm() {
  resetCreateForm()
  formOpen.value = true
}

function closeForm() {
  if (saving.value) return
  formOpen.value = false
}

function applyCreateShorthand() {
  if (!form.category.includes('/') && !form.category.includes('／')) return
  const split = splitCategoryShorthand(form.category, form.subcategory)
  form.category = split.category
  form.subcategory = split.subcategory
}

function selectSkill(skill) {
  selected.value = skill
  drawerOpen.value = true
}

function closeDetail() {
  drawerOpen.value = false
}

function openEdit(skill) {
  if (!skill) return
  editingSkill.value = skill
  editOpen.value = true
}

function closeEdit() {
  editOpen.value = false
}

function handleEditRefresh() {
  editOpen.value = false
  load()
}

function handleSaved(updated) {
  if (!updated || !updated.name) return
  const idx = skills.value.findIndex((x) => x.name === updated.name)
  if (idx >= 0) skills.value.splice(idx, 1, updated)
  if (selected.value && selected.value.name === updated.name) {
    selected.value = updated
  }
  editOpen.value = false
  toast.ok('已更新技能分类/信息')
}

async function submit() {
  const name = form.name.trim()
  if (!name || !form.content.trim()) {
    toast.err('名称和内容为必填')
    return
  }
  if (name.length > 128) {
    toast.err('技能名称不能超过 128 字符')
    return
  }
  const { category, subcategory } = splitCategoryShorthand(form.category, form.subcategory)
  saving.value = true
  try {
    const s = await addSkill(name, form.description.trim(), form.content, {
      whenToUse: form.whenToUse.trim(),
      whenNotToUse: form.whenNotToUse.trim(),
      category,
      subcategory
    })
    if (s?.name) {
      const idx = skills.value.findIndex((x) => x.name === s.name)
      if (idx >= 0) skills.value.splice(idx, 1, s)
      else skills.value.unshift(s)
      if (selected.value && selected.value.name === s.name) selected.value = s
    }
    categoryFilter.value = 'all'
    formOpen.value = false
    resetCreateForm()
    toast.ok(`已新增技能「${s?.name || name}」`)
  } catch (e) {
    toast.err(apiErrorMessage(e, '保存失败'))
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="page">
    <PageHeader
      kicker="SKILLS / MARKDOWN PLAYBOOKS"
      title="技能"
      description="按需加载的 .md 知识技能；点击卡片在抽屉中预览 Markdown 内容，点击「编辑」调整分类与路由元数据。"
    >
      <template #actions>
        <button type="button" class="btn" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '↻ 刷新' }}
        </button>
        <button type="button" class="btn btn-primary" @click="openForm">＋ 新增技能</button>
      </template>
    </PageHeader>

    <div v-if="skills.length" class="skill-toolbar">
      <div class="skill-filter">
        <label class="skill-filter-label mono" for="skill-category-filter">
          CATEGORY / 分类筛选
        </label>
        <select
          id="skill-category-filter"
          class="select skill-filter-select"
          :value="activeFilter"
          @change="categoryFilter = $event.target.value"
        >
          <option value="all">全部分类（{{ skills.length }}）</option>
          <option v-for="cat in categoryFilterOptions" :key="cat" :value="cat">
            {{ cat }}
          </option>
        </select>
      </div>
      <span class="skill-count mono">SHOWING {{ skillCards.length }} / {{ skills.length }}</span>
    </div>

    <EmptyState v-if="loading && !skills.length" tone="loading" title="正在加载技能…" />
    <EmptyState
      v-else-if="!skills.length"
      icon="⚡"
      title="暂无技能"
      description="点击「新增技能」保存第一条 Markdown 技能。"
    >
      <template #action>
        <button type="button" class="btn btn-primary" @click="openForm">＋ 新增技能</button>
      </template>
    </EmptyState>
    <EmptyState
      v-else-if="!skillCards.length"
      icon="∅"
      title="当前分类下暂无技能"
      :description="`没有分类为「${activeFilter}」的技能，可切换回全部分类。`"
    >
      <template #action>
        <button type="button" class="btn" @click="categoryFilter = 'all'">查看全部分类</button>
      </template>
    </EmptyState>
    <div v-else class="skill-grid">
      <article
        v-for="card in skillCards"
        :key="card.skill.name"
        class="skill-card card stagger-item"
        :class="{ active: drawerOpen && selected?.name === card.skill.name }"
        :style="{ '--i': card.index }"
      >
        <button type="button" class="skill-card-main" @click="selectSkill(card.skill)">
          <span class="skill-index mono">{{ card.number }}</span>
          <span class="skill-body">
            <span class="skill-name mono">{{ card.skill.name }}</span>
            <span class="skill-tags">
              <span
                v-for="(token, ti) in card.tokens"
                :key="ti"
                class="meta-tag"
                :class="token.muted ? 'meta-tag-muted' : 'meta-tag-accent'"
              >{{ token.text }}</span>
            </span>
            <span class="skill-desc">{{ card.skill.description || '（无描述）' }}</span>
          </span>
          <span class="skill-arrow mono" aria-hidden="true">→</span>
        </button>
        <button
          type="button"
          class="btn btn-sm skill-edit-btn"
          :aria-label="`编辑技能「${card.skill.name}」的分类与信息`"
          title="编辑分类/信息"
          @click.stop="openEdit(card.skill)"
        >编辑</button>
      </article>
    </div>

    <AppModal
      :open="formOpen"
      title="新增技能"
      eyebrow="SKILL / NEW MARKDOWN"
      size="lg"
      :persistent="saving"
      @close="closeForm"
    >
      <form id="skill-create-form" class="col" @submit.prevent="submit">
        <div class="field">
          <label class="label" for="skill-name">名称 name <span class="required">必填</span></label>
          <input
            id="skill-name"
            v-model="form.name"
            class="input mono"
            placeholder="如 code-review"
            maxlength="128"
            :disabled="saving"
          />
          <p class="field-hint">≤ 128 字符；按「用户 + 名称」唯一，重复名称会覆盖原技能。</p>
        </div>
        <div class="field">
          <label class="label" for="skill-desc">描述 description</label>
          <input
            id="skill-desc"
            v-model="form.description"
            class="input"
            placeholder="一句话说明技能用途"
            maxlength="512"
            :disabled="saving"
          />
          <p class="field-hint">≤ 512 字符；建议写触发场景，也是 whenToUse 留空时的回退值。</p>
        </div>
        <div class="form-grid">
          <div class="field">
            <label class="label" for="skill-category">技能大类 category</label>
            <input
              id="skill-category"
              v-model="form.category"
              class="input"
              list="skill-create-category-list"
              placeholder="如 办公（留空 → 未分类）"
              maxlength="128"
              :disabled="saving"
              @blur="applyCreateShorthand"
            />
            <p class="field-hint">可输入「大类/子类」简写自动拆分。</p>
          </div>
          <div class="field">
            <label class="label" for="skill-subcategory">技能子类 subcategory</label>
            <input
              id="skill-subcategory"
              v-model="form.subcategory"
              class="input"
              list="skill-create-subcategory-list"
              placeholder="如 演示文稿（留空 → 未分类）"
              maxlength="128"
              :disabled="saving"
            />
            <p class="field-hint">留空时归入「未分类」。</p>
          </div>
        </div>
        <datalist id="skill-create-category-list">
          <option v-for="cat in categoryOptions" :key="cat" :value="cat"></option>
        </datalist>
        <datalist id="skill-create-subcategory-list">
          <option v-for="sub in subcategoryOptions" :key="sub" :value="sub"></option>
        </datalist>
        <div class="form-grid">
          <div class="field">
            <label class="label" for="skill-when-to-use">何时使用 whenToUse</label>
            <textarea
              id="skill-when-to-use"
              v-model="form.whenToUse"
              class="textarea"
              rows="3"
              maxlength="2000"
              placeholder="当用户……时使用（留空 → 回退 description）"
              :disabled="saving"
            ></textarea>
            <p class="field-hint">触发场景；留空时后端自动回退为 description。</p>
          </div>
          <div class="field">
            <label class="label" for="skill-when-not-to-use">何时不要使用 whenNotToUse</label>
            <textarea
              id="skill-when-not-to-use"
              v-model="form.whenNotToUse"
              class="textarea"
              rows="3"
              maxlength="2000"
              placeholder="容易混淆但不应触发的场景（可选）"
              :disabled="saving"
            ></textarea>
            <p class="field-hint">排除边界；留空表示不指定。</p>
          </div>
        </div>
        <div class="field">
          <label class="label" for="skill-content">
            内容 content（Markdown）<span class="required">必填</span>
          </label>
          <textarea
            id="skill-content"
            v-model="form.content"
            class="textarea skill-textarea"
            rows="10"
            placeholder="技能正文，支持 Markdown…"
            :disabled="saving"
          ></textarea>
        </div>
      </form>
      <template #footer>
        <button type="button" class="btn" :disabled="saving" @click="closeForm">取消</button>
        <button type="submit" form="skill-create-form" class="btn btn-primary" :disabled="saving">
          {{ saving ? '保存中…' : '保存技能' }}
        </button>
      </template>
    </AppModal>

    <SkillEditDialog
      :open="editOpen"
      :skill="editingSkill"
      :category-options="categoryOptions"
      :subcategory-options="subcategoryOptions"
      @close="closeEdit"
      @saved="handleSaved"
      @refresh="handleEditRefresh"
    />

    <AppDrawer
      :open="drawerOpen"
      :title="selected?.name || '技能详情'"
      eyebrow="SKILL / MARKDOWN"
      :subtitle="selected?.description || ''"
      size="lg"
      @close="closeDetail"
    >
      <template #default>
        <div v-if="selected" class="skill-drawer">
          <section class="skill-meta card" aria-label="技能元数据">
            <header class="skill-meta-head">
              <span class="skill-meta-eyebrow mono">SKILL METADATA / 分类与路由</span>
            </header>
            <dl class="skill-meta-list">
              <div class="skill-meta-row">
                <dt class="skill-meta-key"><span class="mono">NAME</span> 名称</dt>
                <dd class="skill-meta-val mono">{{ selected.name }}</dd>
              </div>
              <div class="skill-meta-row">
                <dt class="skill-meta-key"><span class="mono">CATEGORY</span> 分类 / 子类</dt>
                <dd class="skill-meta-val">
                  <span class="skill-tags">
                    <span
                      v-for="(token, ti) in selectedTokens"
                      :key="ti"
                      class="meta-tag"
                      :class="token.muted ? 'meta-tag-muted' : 'meta-tag-accent'"
                    >{{ token.text }}</span>
                  </span>
                </dd>
              </div>
              <div class="skill-meta-row">
                <dt class="skill-meta-key"><span class="mono">DESCRIPTION</span> 描述</dt>
                <dd class="skill-meta-val">
                  <span v-if="selected.description">{{ selected.description }}</span>
                  <span v-else class="skill-meta-empty">未填写描述</span>
                </dd>
              </div>
              <div class="skill-meta-row">
                <dt class="skill-meta-key"><span class="mono">WHEN TO USE</span> 何时使用</dt>
                <dd class="skill-meta-val">
                  <span v-if="selected.whenToUse">{{ selected.whenToUse }}</span>
                  <span v-else class="skill-meta-empty">未指定（默认回退 description）</span>
                </dd>
              </div>
              <div class="skill-meta-row">
                <dt class="skill-meta-key"><span class="mono">WHEN NOT TO USE</span> 何时不要使用</dt>
                <dd class="skill-meta-val">
                  <span v-if="selected.whenNotToUse">{{ selected.whenNotToUse }}</span>
                  <span v-else class="skill-meta-empty">未指定排除边界</span>
                </dd>
              </div>
            </dl>
            <p class="skill-meta-note">
              正文为只读 Markdown 预览；分类与路由字段可通过下方「编辑分类/信息」修改（内容保持不变）。
            </p>
          </section>
          <section class="skill-preview card">
            <p class="skill-preview-label mono">CONTENT / MARKDOWN PREVIEW</p>
            <Markdown :content="selected.content || '（空）'" />
          </section>
        </div>
      </template>
      <template #footer>
        <button type="button" class="btn" @click="closeDetail">关闭</button>
        <button type="button" class="btn btn-primary" :disabled="!selected" @click="openEdit(selected)">
          编辑分类/信息
        </button>
      </template>
    </AppDrawer>
  </div>
</template>

<style scoped>
.skill-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.skill-filter {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.skill-filter-label {
  font-size: 10px;
  letter-spacing: .14em;
  text-transform: uppercase;
  color: var(--text-faint);
}

.skill-filter-select {
  width: auto;
  min-width: 190px;
  max-width: 100%;
  padding: 7px 10px;
  font-size: 12.5px;
}

.skill-count {
  font-size: 10px;
  letter-spacing: .1em;
  color: var(--text-faint);
}

.skill-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 12px;
}

.skill-card {
  display: flex;
  align-items: stretch;
  width: 100%;
  padding: 0;
  text-align: left;
  font: inherit;
  color: inherit;
  transition: border-color .15s ease, box-shadow .15s ease, transform .15s ease;
}

.skill-card:hover {
  border-color: var(--accent-line);
  box-shadow: 0 8px 20px rgba(20, 26, 46, .08);
  transform: translateY(-1px);
}

.skill-card.active {
  border-color: var(--primary-line);
  background: linear-gradient(180deg, var(--panel), var(--primary-soft));
}

.skill-card-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: flex-start;
  gap: 11px;
  padding: 13px 8px 13px 14px;
  border: 0;
  border-radius: var(--radius-lg);
  background: transparent;
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.skill-card-main:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: -3px;
}

.skill-edit-btn {
  align-self: flex-start;
  flex-shrink: 0;
  margin: 9px 10px 0 0;
  white-space: nowrap;
}

.skill-index {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  border: 1px solid var(--accent-line);
  border-radius: 50%;
  color: var(--accent);
  font-size: 10px;
}

.skill-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 5px;
}

.skill-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
  overflow-wrap: anywhere;
}

.skill-tags {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 4px;
  max-width: 100%;
}

.meta-tag-muted {
  border-style: dashed;
  background: transparent;
  color: var(--text-faint);
}

.skill-desc {
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--text-muted);
  overflow-wrap: anywhere;
}

.skill-arrow {
  flex-shrink: 0;
  padding-top: 2px;
  color: var(--text-faint);
  font-size: 12px;
  transition: transform .15s ease, color .15s ease;
}

.skill-card:hover .skill-arrow {
  color: var(--accent);
  transform: translateX(2px);
}

.skill-textarea {
  min-height: 220px;
  font-family: var(--font-mono);
  font-size: 12.5px;
}

.skill-drawer {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.skill-meta {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px 16px;
}

.skill-meta-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.skill-meta-eyebrow {
  font-size: 10px;
  letter-spacing: .14em;
  text-transform: uppercase;
  color: var(--accent);
}

.skill-meta-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin: 0;
}

.skill-meta-row {
  display: grid;
  grid-template-columns: 104px minmax(0, 1fr);
  gap: 10px;
  align-items: start;
}

.skill-meta-key {
  font-size: 11px;
  line-height: 1.6;
  color: var(--text-faint);
}

.skill-meta-key .mono {
  display: block;
  font-size: 9.5px;
  letter-spacing: .08em;
  color: var(--text-faint);
}

.skill-meta-val {
  margin: 0;
  min-width: 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text);
  overflow-wrap: anywhere;
}

.skill-meta-empty {
  color: var(--text-faint);
  font-style: italic;
}

.skill-meta-note {
  margin: 0;
  padding-top: 8px;
  border-top: 1px dashed var(--border-soft);
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--text-faint);
}

.skill-preview {
  padding: 16px 18px;
}

.skill-preview-label {
  margin: 0 0 10px;
  font-size: 10px;
  letter-spacing: .14em;
  color: var(--accent);
}

@media (max-width: 480px) {
  .skill-meta-row {
    grid-template-columns: 1fr;
    gap: 2px;
  }
}
</style>
