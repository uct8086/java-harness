<script setup>
import { computed } from 'vue'
import AppModal from './AppModal.vue'

const props = defineProps({
  open: { type: Boolean, default: false },
  title: { type: String, default: '确认操作' },
  eyebrow: { type: String, default: 'CONFIRM / ACTION' },
  message: { type: String, default: '' },
  confirmText: { type: String, default: '确认' },
  cancelText: { type: String, default: '取消' },
  danger: { type: Boolean, default: false },
  loading: { type: Boolean, default: false }
})

const emit = defineEmits(['confirm', 'cancel'])

const confirmClass = computed(() => (props.danger ? 'btn btn-danger-solid' : 'btn btn-primary'))

function onClose() {
  if (props.loading) return
  emit('cancel')
}
</script>

<template>
  <AppModal
    :open="open"
    :title="title"
    :eyebrow="eyebrow"
    size="sm"
    :persistent="loading"
    initial-focus=".confirm-cancel"
    @close="onClose"
  >
    <div class="confirm-body">
      <slot>
        <p class="confirm-message">{{ message }}</p>
      </slot>
    </div>

    <template #footer>
      <button type="button" class="btn confirm-cancel" :disabled="loading" @click="onClose">
        {{ cancelText }}
      </button>
      <button type="button" :class="confirmClass" :disabled="loading" @click="emit('confirm')">
        {{ loading ? '处理中…' : confirmText }}
      </button>
    </template>
  </AppModal>
</template>

<style scoped>
.confirm-body {
  min-width: 0;
}

.confirm-message {
  font-size: 13.5px;
  line-height: 1.65;
  color: var(--text);
  white-space: pre-line;
  overflow-wrap: anywhere;
}
</style>
