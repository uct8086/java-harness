<script setup>
import { onMounted, reactive, ref, shallowRef } from 'vue'
import { listSkills, addSkill } from '@/api/client'
import { apiErrorMessage } from '@/utils/display'
import PageHeader from '@/components/ui/PageHeader.vue'
import AppModal from '@/components/ui/AppModal.vue'
import AppDrawer from '@/components/ui/AppDrawer.vue'
import EmptyState from '@/components/ui/EmptyState.vue'
import Markdown from '@/components/Markdown.vue'

const skills = ref([])
const loading = shallowRef(false)
const loadError = shallowRef('')
const notice = shallowRef('')

const selected = ref(null)
const drawerOpen = shallowRef(false)

const formOpen = shallowRef(false)
const saving = shallowRef(false)
const formError = shallowRef('')
const form = reactive({ name: '', description: '', content: '' })

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    const list = await listSkills()
    skills.value = Array.isArray(list) ? list : []
  } catch (e) {
    loadError.value = apiErrorMessage(e, '加载技能失败')
  } finally {
    loading.value = false
  }
}

function openForm() {
  form.name = ''
  form.description = ''
  form.content = ''
  formError.value = ''
  formOpen.value = true
}

function closeForm() {
  if (saving.value) return
  formOpen.value = false
}

function selectSkill(skill) {
  selected.value = skill
  drawerOpen.value = true
}

function closeDetail() {
  drawerOpen.value = false
}

async function submit() {
  formError.value = ''
  if (!form.name.trim() || !form.content.trim()) {
    formError.value = '名称和内容为必填'
    return
  }
  saving.value = true
  const name = form.name.trim()
  try {
    const s = await addSkill(name, form.description.trim(), form.content)
    skills.value.unshift(s)
    formOpen.value = false
    form.name = ''
    form.description = ''
    form.content = ''
    notice.value = `已新增技能「${s?.name || name}」`
  } catch (e) {
    formError.value = apiErrorMessage(e, '保存失败')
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
      description="按需加载的 .md 知识技能；点击卡片在抽屉中预览 Markdown 内容。"
    >
      <template #actions>
        <button type="button" class="btn" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '↻ 刷新' }}
        </button>
        <button type="button" class="btn btn-primary" @click="openForm">＋ 新增技能</button>
      </template>
    </PageHeader>

    <div v-if="notice" class="notice notice-ok" role="status" aria-live="polite">
      <span>{{ notice }}</span>
      <button type="button" class="notice-close" aria-label="关闭提示" @click="notice = ''">×</button>
    </div>
    <div v-if="loadError" class="notice notice-err" role="alert">
      <span>{{ loadError }}</span>
      <button type="button" class="btn btn-sm btn-ghost" @click="load">重试</button>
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
    <div v-else class="skill-grid">
      <button
        v-for="(s, i) in skills"
        :key="s.name"
        type="button"
        class="skill-card card stagger-item"
        :class="{ active: drawerOpen && selected?.name === s.name }"
        :style="{ '--i': i }"
        @click="selectSkill(s)"
      >
        <span class="skill-index mono">{{ String(i + 1).padStart(2, '0') }}</span>
        <span class="skill-body">
          <span class="skill-name mono">{{ s.name }}</span>
          <span v-if="s.category" class="meta-tag">{{ s.category }}</span>
          <span class="skill-desc">{{ s.description || '（无描述）' }}</span>
        </span>
        <span class="skill-arrow mono" aria-hidden="true">→</span>
      </button>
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
            :disabled="saving"
          />
        </div>
        <div class="field">
          <label class="label" for="skill-desc">描述 description</label>
          <input
            id="skill-desc"
            v-model="form.description"
            class="input"
            placeholder="一句话说明技能用途"
            :disabled="saving"
          />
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
        <div v-if="formError" class="notice notice-err" role="alert">{{ formError }}</div>
      </form>
      <template #footer>
        <button type="button" class="btn" :disabled="saving" @click="closeForm">取消</button>
        <button type="submit" form="skill-create-form" class="btn btn-primary" :disabled="saving">
          {{ saving ? '保存中…' : '保存技能' }}
        </button>
      </template>
    </AppModal>

    <AppDrawer
      :open="drawerOpen"
      :title="selected?.name || '技能详情'"
      eyebrow="SKILL / MARKDOWN"
      :subtitle="selected?.description || ''"
      size="lg"
      @close="closeDetail"
    >
      <template #default>
        <div v-if="selected" class="skill-preview card">
          <Markdown :content="selected.content || '（空）'" />
        </div>
      </template>
      <template #footer>
        <button type="button" class="btn" @click="closeDetail">关闭</button>
      </template>
    </AppDrawer>
  </div>
</template>

<style scoped>
.skill-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 12px;
}

.skill-card {
  display: flex;
  align-items: flex-start;
  gap: 11px;
  width: 100%;
  padding: 13px 14px;
  text-align: left;
  font: inherit;
  color: inherit;
  cursor: pointer;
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

.skill-preview {
  padding: 16px 18px;
}
</style>
