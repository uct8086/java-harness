import { onBeforeUnmount, watch } from 'vue'

// Fixed-interval polling for the evaluation workbench.
// - only runs while `active` is truthy (there are PENDING/RUNNING eval runs)
// - skips ticks while the document is hidden and never overlaps ticks
// - clears the interval on deactivation and unmount
export function useEvalPolling({ active, intervalMs = 2000, onTick }) {
  let timer = null
  let tickInFlight = false

  async function runTick() {
    if (tickInFlight || document.hidden) return
    tickInFlight = true
    try {
      await onTick()
    } catch (error) {
      // Tick callbacks handle their own errors; never let one reject unhandled.
    } finally {
      tickInFlight = false
    }
  }

  function start() {
    if (timer != null) return
    timer = setInterval(runTick, intervalMs)
  }

  function stop() {
    if (timer != null) {
      clearInterval(timer)
      timer = null
    }
  }

  watch(
    active,
    (value) => {
      if (value) start()
      else stop()
    },
    { immediate: true }
  )

  onBeforeUnmount(() => {
    stop()
    tickInFlight = false
  })

  return { stop }
}
