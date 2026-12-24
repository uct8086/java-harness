import { readonly, shallowReactive } from 'vue'

// Global singleton tooltip controller. A single TooltipHost (mounted in App.vue)
// renders the floating panel, positions it against the active trigger and owns
// the window listeners, so hundreds of AppTooltip triggers stay cheap.

const state = shallowReactive({
  open: false,
  anchorId: '',
  anchorEl: null,
  title: '',
  text: '',
  placement: 'top'
})

let seq = 0

export function nextTooltipAnchorId() {
  return `app-tooltip-anchor-${++seq}`
}

function showTooltip({ anchorEl, anchorId, title = '', text = '', placement = 'top' } = {}) {
  if (!anchorEl || (!text && !title)) return
  state.open = true
  state.anchorId = anchorId || ''
  state.anchorEl = anchorEl
  state.title = title || ''
  state.text = text || ''
  state.placement = placement || 'top'
}

function hideTooltip(anchorId = '') {
  if (!state.open) return
  if (anchorId && state.anchorId !== anchorId) return
  state.open = false
  state.anchorId = ''
  state.anchorEl = null
  state.title = ''
  state.text = ''
}

export function useTooltip() {
  return {
    state: readonly(state),
    showTooltip,
    hideTooltip
  }
}
