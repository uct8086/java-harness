<script setup>
import { computed, reactive, shallowRef } from 'vue'
import { ingestKnowledgeDocument } from '@/api/client'
import { apiErrorMessage } from '@/utils/display'

const emit = defineEmits(['ingested', 'cancel'])

const form = reactive({
  content: '',
  title: '',
  collection: '',
  visibility: 'shared',
  metadataKey: '',
  metadataVal: ''
})
const submitting = shallowRef(false)
const result = shallowRef(null)

const canSubmit = computed(() => form.content.trim().length > 0 && !submitting.value)

async function submit() {
  if (!canSubmit.value) return
  submitting.value = true
  result.value = null
  try {
    const payload = {
      content: form.content,
      visibility: form.visibility
    }
    if (form.title.trim()) payload.title = form.title.trim()
    if (form.collection.trim()) payload.collection = form.collection.trim()
    const metaKey = form.metadataKey.trim()
    if (metaKey) payload.metadata = { [metaKey]: form.metadataVal }

    const res = await ingestKnowledgeDocument(payload)
    if (res && res.success) {
      form.content = ''
      form.title = ''
      form.metadataKey = ''
      form.metadataVal = ''
      emit('ingested', res)
    } else {
      result.value = { type: 'err', text: res?.error || '入库失败，请检查后端返回' }
    }
  } catch (error) {
    result.value = { type: 'err', text: apiErrorMessage(error, '入库失败') }
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <form class="ingest-form" @submit.prevent="submit">
    <p class="form-lead">
      正文经规范化、父子分块后写入 MySQL 真相源，并由 Ollama <code>bge-m3</code> 嵌入到独立向量表。
    </p>

    <div class="field">
      <div class="field-head">
        <label class="label" for="ingest-content">文档正文 <span class="required">必填</span></label>
        <span class="field-hint mono">{{ form.content.length }} 字符</span>
      </div>
      <textarea
        id="ingest-content"
        v-model="form.content"
        class="textarea"
        rows="8"
        placeholder="粘贴或输入知识正文，支持 Markdown 标题与章节…"
        :disabled="submitting"
      ></textarea>
    </div>

    <div class="form-grid ingest-grid">
      <div class="field">
        <label class="label" for="ingest-title">标题</label>
        <input
          id="ingest-title"
          v-model="form.title"
          class="input"
          placeholder="留空则取正文首行"
          :disabled="submitting"
        />
      </div>
      <div class="field">
        <label class="label" for="ingest-collection">Collection</label>
        <input
          id="ingest-collection"
          v-model="form.collection"
          class="input"
          placeholder="如 docs / ops"
          :disabled="submitting"
        />
      </div>
      <div class="field">
        <label class="label" for="ingest-visibility">可见性</label>
        <select id="ingest-visibility" v-model="form.visibility" class="select" :disabled="submitting">
          <option value="shared">shared · 所有登录用户可读</option>
          <option value="private">private · 仅创建者可见</option>
        </select>
      </div>
    </div>

    <div class="field">
      <label class="label" for="ingest-metadata-key">
        元数据（可选，白名单字段如 source / author / url）
      </label>
      <div class="meta-row">
        <input
          id="ingest-metadata-key"
          v-model="form.metadataKey"
          class="input"
          placeholder="key"
          :disabled="submitting"
        />
        <input
          v-model="form.metadataVal"
          class="input"
          placeholder="value"
          aria-label="元数据值"
          :disabled="submitting"
        />
      </div>
    </div>

    <div
      v-if="result"
      class="notice"
      :class="result.type === 'ok' ? 'notice-ok' : 'notice-err'"
      role="status"
      aria-live="polite"
    >
      {{ result.text }}
    </div>

    <div class="form-actions">
      <button type="button" class="btn" :disabled="submitting" @click="emit('cancel')">取消</button>
      <button type="submit" class="btn btn-primary" :disabled="!canSubmit">
        {{ submitting ? '正在入库并嵌入…' : '存入知识库 →' }}
      </button>
    </div>
  </form>
</template>

<style scoped>
.ingest-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.field-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
}

.ingest-grid {
  grid-template-columns: 1.2fr 1fr 1fr;
}

.meta-row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}

@media (max-width: 720px) {
  .ingest-grid,
  .meta-row {
    grid-template-columns: 1fr;
  }
}
</style>
