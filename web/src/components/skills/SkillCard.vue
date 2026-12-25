<script setup>
import ClipText from '@/components/ui/ClipText.vue'
import CopyButton from '@/components/ui/CopyButton.vue'

defineProps({
  skill: { type: Object, required: true },
  number: { type: String, default: '01' },
  tokens: { type: Array, default: () => [] },
  index: { type: Number, default: 0 },
  active: { type: Boolean, default: false }
})

const emit = defineEmits(['view', 'edit', 'show-all'])
</script>

<template>
  <article
    class="skill-card card stagger-item"
    :class="{ active }"
    :style="{ '--i': index }"
  >
    <header class="skill-head">
      <div class="skill-title-wrap">
        <h2 class="skill-name mono" :title="skill.name">{{ skill.name }}</h2>
        <CopyButton
          :value="skill.name"
          icon-only
          title="复制技能名称"
          :aria-label="`复制技能名称 ${skill.name}`"
          success-text="已复制技能名称"
        />
      </div>
      <span class="skill-index mono">{{ number }}</span>
    </header>

    <div class="skill-tags">
      <span
        v-for="(token, ti) in tokens"
        :key="ti"
        class="meta-tag"
        :class="token.muted ? 'meta-tag-muted' : 'meta-tag-accent'"
      >{{ token.text }}</span>
    </div>

    <ClipText
      :text="skill.description || '（无描述）'"
      tone="muted"
      @show-all="emit('show-all', skill)"
    />

    <footer class="skill-actions">
      <button type="button" class="btn btn-sm skill-action-btn" @click="emit('view', skill)">
        查看详情
      </button>
      <button type="button" class="btn btn-sm btn-primary skill-action-btn" @click="emit('edit', skill)">
        编辑分类
      </button>
    </footer>
  </article>
</template>

<style scoped>
.skill-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  height: 242px;
  padding: 12px 14px;
  overflow: hidden;
  text-align: left;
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

.skill-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
  min-width: 0;
}

.skill-title-wrap {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 6px;
}

.skill-name {
  margin: 0;
  min-width: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text);
  letter-spacing: .01em;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.skill-index {
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border: 1px solid var(--accent-line);
  border-radius: 50%;
  color: var(--accent);
  font-size: 9.5px;
}

.skill-tags {
  display: inline-flex;
  flex-wrap: nowrap;
  gap: 4px;
  min-width: 0;
  overflow: hidden;
}

.skill-tags .meta-tag {
  flex-shrink: 0;
  max-width: 140px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.skill-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: auto;
  padding-top: 8px;
  border-top: 1px dashed var(--border);
  flex-shrink: 0;
}

.skill-action-btn {
  flex: 1;
  justify-content: center;
}
</style>
