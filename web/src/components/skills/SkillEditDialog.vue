<script setup>
import { reactive, shallowRef, watch } from 'vue'
import { updateSkillMeta } from '@/api/client'
import { apiErrorMessage } from '@/utils/display'
import { splitCategoryShorthand } from '@/utils/skills'
import AppModal from '@/components/ui/AppModal.vue'
import { useToast } from '@/composables/useToast'

const props = defineProps({
  open: { type: Boolean, default: false },
  skill: { type: Object, default: null },
  categoryOptions: { type: Array, default: () => [] },
  subcategoryOptions: { type: Array, default: () => [] }
})

const emit = defineEmits(['close', 'saved', 'refresh'])

const toast = useToast()
const saving = shallowRef(false)
const form = reactive({
  description: '',
  whenToUse: '',
  whenNotToUse: '',
  category: '',
  subcategory: ''
})

function populate(skill) {
  form.description = skill?.description || ''
  form.whenToUse = skill?.whenToUse || ''
  form.whenNotToUse = skill?.whenNotToUse || ''
  form.category = skill?.category || ''
  form.subcategory = skill?.subcategory || ''
}

watch(
  () => props.open,
  (open) => {
    if (open) populate(props.skill)
  },
  { immediate: true }
)

function applyShorthand() {
  if (!form.category.includes('/') && !form.category.includes('／')) return
  const split = splitCategoryShorthand(form.category, form.subcategory)
  form.category = split.category
  form.subcategory = split.subcategory
}

function closeEdit() {
  if (saving.value) return
  emit('close')
}

async function submit() {
  if (!props.skill || saving.value) return
  const { category, subcategory } = splitCategoryShorthand(form.category, form.subcategory)
  saving.value = true
  try {
    const updated = await updateSkillMeta(props.skill.name, {
      description: form.description.trim(),
      whenToUse: form.whenToUse.trim(),
      whenNotToUse: form.whenNotToUse.trim(),
      category,
      subcategory
    })
    emit('saved', updated)
  } catch (error) {
    const message = apiErrorMessage(error, '保存失败')
    if (error?.response?.status === 404) {
      toast.err(message, {
        action: {
          label: '刷新列表',
          onClick: () => emit('refresh')
        }
      })
    } else {
      toast.err(message)
    }
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <AppModal
    :open="open"
    title="编辑技能分类与路由"
    eyebrow="SKILL / EDIT METADATA"
    size="lg"
    :persistent="saving"
    @close="closeEdit"
  >
    <form v-if="skill" id="skill-edit-form" class="col" @submit.prevent="submit">
      <div class="field">
        <span class="label">技能名称 name（只读，不可修改）</span>
        <div class="skill-edit-name mono">{{ skill.name }}</div>
        <p class="field-hint">正文 content 不在本次编辑范围，请在详情抽屉中预览；内容保持不变。</p>
      </div>
      <div class="form-grid">
        <div class="field">
          <label class="label" for="skill-edit-category">技能大类 category</label>
          <input
            id="skill-edit-category"
            v-model="form.category"
            class="input"
            list="skill-edit-category-list"
            placeholder="如 办公（清空 → 未分类）"
            maxlength="128"
            :disabled="saving"
            @blur="applyShorthand"
          />
          <p class="field-hint">支持「大类/子类」简写自动拆分；清空归「未分类」。</p>
        </div>
        <div class="field">
          <label class="label" for="skill-edit-subcategory">技能子类 subcategory</label>
          <input
            id="skill-edit-subcategory"
            v-model="form.subcategory"
            class="input"
            list="skill-edit-subcategory-list"
            placeholder="如 演示文稿（清空 → 未分类）"
            maxlength="128"
            :disabled="saving"
          />
          <p class="field-hint">与 category 相同或留空时归「未分类」。</p>
        </div>
      </div>
      <datalist id="skill-edit-category-list">
        <option v-for="cat in categoryOptions" :key="cat" :value="cat"></option>
      </datalist>
      <datalist id="skill-edit-subcategory-list">
        <option v-for="sub in subcategoryOptions" :key="sub" :value="sub"></option>
      </datalist>
      <div class="field">
        <label class="label" for="skill-edit-desc">描述 description</label>
        <input
          id="skill-edit-desc"
          v-model="form.description"
          class="input"
          placeholder="一句话说明技能用途"
          maxlength="512"
          :disabled="saving"
        />
        <p class="field-hint">≤ 512 字符；可清空；也是 whenToUse 留空时的回退值。</p>
      </div>
      <div class="form-grid">
        <div class="field">
          <label class="label" for="skill-edit-when-to-use">何时使用 whenToUse</label>
          <textarea
            id="skill-edit-when-to-use"
            v-model="form.whenToUse"
            class="textarea"
            rows="4"
            maxlength="2000"
            placeholder="当用户……时使用（清空 → 回退 description）"
            :disabled="saving"
          ></textarea>
          <p class="field-hint">触发场景；清空后保存时回退为当前 description。</p>
        </div>
        <div class="field">
          <label class="label" for="skill-edit-when-not-to-use">何时不要使用 whenNotToUse</label>
          <textarea
            id="skill-edit-when-not-to-use"
            v-model="form.whenNotToUse"
            class="textarea"
            rows="4"
            maxlength="2000"
            placeholder="排除边界（可选；清空表示不指定）"
            :disabled="saving"
          ></textarea>
          <p class="field-hint">清空后保存为「不指定」。</p>
        </div>
      </div>
    </form>
    <template #footer>
      <button type="button" class="btn" :disabled="saving" @click="closeEdit">取消</button>
      <button
        type="submit"
        form="skill-edit-form"
        class="btn btn-primary"
        :disabled="saving || !skill"
      >
        {{ saving ? '保存中…' : '保存修改' }}
      </button>
    </template>
  </AppModal>
</template>

<style scoped>
.skill-edit-name {
  padding: 8px 11px;
  border: 1px dashed var(--border);
  border-radius: var(--radius-sm);
  background: rgba(248, 243, 232, .7);
  font-size: 13px;
  color: var(--text);
  overflow-wrap: anywhere;
}
</style>
