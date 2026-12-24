<script setup>
import { computed, reactive, shallowRef } from 'vue'
import { buildWikiPage } from '@/api/client'
import { apiErrorMessage, parseIdList } from '@/utils/display'

const emit = defineEmits(['built', 'cancel'])

const form = reactive({
  topic: '',
  title: '',
  collection: '',
  visibility: 'shared',
  documentIds: '',
  chunkIds: ''
})
const submitting = shallowRef(false)
const feedback = shallowRef(null)

const canSubmit = computed(() => form.topic.trim().length > 0 && !submitting.value)

async function submit() {
  if (!canSubmit.value) return
  submitting.value = true
  feedback.value = null
  try {
    const payload = {
      topic: form.topic.trim(),
      visibility: form.visibility
    }
    if (form.title.trim()) payload.title = form.title.trim()
    if (form.collection.trim()) payload.collection = form.collection.trim()
    const documentIds = parseIdList(form.documentIds)
    if (documentIds.length) payload.documentIds = documentIds
    const chunkIds = parseIdList(form.chunkIds)
    if (chunkIds.length) payload.chunkIds = chunkIds

    const wiki = await buildWikiPage(payload)
    form.topic = ''
    form.title = ''
    form.documentIds = ''
    form.chunkIds = ''
    emit('built', wiki)
  } catch (error) {
    feedback.value = {
      type: 'err',
      text: apiErrorMessage(error, 'Wiki 构建失败（需要 DeepSeek Key 与可用源文档）')
    }
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <form class="builder-form" @submit.prevent="submit">
    <p class="form-lead">
      指定主题或来源，后端会严选候选分块并调用 <code>openAiChatModel</code> 输出结构化主题页；
      失败不会写入半截数据。
    </p>

    <div class="field">
      <label class="label" for="wiki-topic">主题 topic <span class="required">必填</span></label>
      <input
        id="wiki-topic"
        v-model="form.topic"
        class="input"
        placeholder="如 系统架构 / 部署流程"
        :disabled="submitting"
      />
    </div>

    <div class="form-grid builder-grid">
      <div class="field">
        <label class="label" for="wiki-title">标题（可选）</label>
        <input id="wiki-title" v-model="form.title" class="input" placeholder="默认由主题生成" :disabled="submitting" />
      </div>
      <div class="field">
        <label class="label" for="wiki-collection">Collection（可选）</label>
        <input id="wiki-collection" v-model="form.collection" class="input" placeholder="如 docs" :disabled="submitting" />
      </div>
      <div class="field">
        <label class="label" for="wiki-visibility">可见性</label>
        <select id="wiki-visibility" v-model="form.visibility" class="select" :disabled="submitting">
          <option value="shared">shared</option>
          <option value="private">private</option>
        </select>
      </div>
    </div>

    <details class="source-options">
      <summary>指定来源（可选，留空则按 topic / collection 自动召回）</summary>
      <div class="source-fields">
        <div class="field">
          <label class="label" for="wiki-document-ids">documentIds（逗号分隔）</label>
          <textarea
            id="wiki-document-ids"
            v-model="form.documentIds"
            class="textarea source-textarea mono"
            rows="2"
            placeholder="文档 UUID，多个用逗号/空格分隔"
            :disabled="submitting"
          ></textarea>
        </div>
        <div class="field">
          <label class="label" for="wiki-chunk-ids">chunkIds（逗号分隔）</label>
          <textarea
            id="wiki-chunk-ids"
            v-model="form.chunkIds"
            class="textarea source-textarea mono"
            rows="2"
            placeholder="分块 UUID，多个用逗号/空格分隔"
            :disabled="submitting"
          ></textarea>
        </div>
      </div>
    </details>

    <div
      v-if="feedback"
      class="notice"
      :class="feedback.type === 'ok' ? 'notice-ok' : 'notice-err'"
      role="status"
      aria-live="polite"
    >
      {{ feedback.text }}
    </div>

    <div class="form-actions">
      <button type="button" class="btn" :disabled="submitting" @click="emit('cancel')">取消</button>
      <button type="submit" class="btn btn-primary" :disabled="!canSubmit">
        {{ submitting ? '正在编译主题页（LLM 可能耗时 30s）…' : '构建 Wiki 页 →' }}
      </button>
    </div>

    <p class="field-hint">
      需要后端已配置 DeepSeek Key 且存在可见的源文档；LLM 输出/来源校验失败会以 400 返回具体原因。
    </p>
  </form>
</template>

<style scoped>
.builder-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.builder-grid {
  grid-template-columns: 1.2fr 1fr .9fr;
}

.source-options {
  padding: 10px 12px;
  border: 1px dashed var(--border);
  border-radius: 8px;
  background: rgba(248, 243, 232, .55);
}

.source-options summary {
  cursor: pointer;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
}

.source-options[open] summary {
  margin-bottom: 10px;
}

.source-fields {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.source-textarea {
  min-height: 58px;
  font-size: 12px;
}

@media (max-width: 720px) {
  .builder-grid {
    grid-template-columns: 1fr;
  }
}
</style>
