import { computed, nextTick, reactive, ref, watch } from 'vue'
import { onlineEpisodeNumberIndex } from './onlineEpisodes.js'

function blockPadding(element) {
  const style = window.getComputedStyle(element)
  return parseFloat(style.paddingTop) + parseFloat(style.paddingBottom)
}

// Count the tracks the browser actually laid out. The dialog shrinks to its
// contents, so its current height alone cannot tell us how many rows will fit.
function capacity(grid, count) {
  const manager = grid.parentElement
  const body = grid.closest('.jz-dialog-body')
  const dialog = grid.closest('.jz-dialog')
  const mask = dialog.parentElement
  const style = window.getComputedStyle(grid)
  const columns = style.gridTemplateColumns.split(' ').length
  const gap = parseFloat(style.rowGap)
  const row = grid.firstElementChild.getBoundingClientRect().height
  const height = el => el.getBoundingClientRect().height
  const limit = Math.min(parseFloat(window.getComputedStyle(dialog).maxHeight), mask.clientHeight - blockPadding(mask))
  const available = limit - (height(dialog) - height(body)) - blockPadding(body)
    - (height(manager) - height(grid))
  const fit = space => columns * Math.max(1, Math.floor((space + gap) / (row + gap)))

  // When the pager itself costs the last row, try without it. The failure
  // filter shares its toolbar and remains visible even on a single page.
  const tools = manager.querySelector('.online-cache-tools')
  if (tools.querySelector('nav')) {
    const filter = tools.querySelector('.online-cache-failures')
    const reclaimed = height(tools) + (filter ? -height(filter) : parseFloat(window.getComputedStyle(tools).marginTop))
    const full = fit(available + reclaimed)
    if (count <= full) return full
  }
  return fit(available)
}

export function useCachePages(itemId, entries, failedOnly) {
  const grid = ref(null)
  // Keep the initial render small, including before the dialog has a layout.
  const size = ref(24)
  const anchors = reactive(new Map())
  const scope = computed(() => failedOnly.value ? 'failed' : itemId.value)
  const page = computed(() => {
    const anchor = anchors.get(scope.value)
    if (!anchor) return 0
    const index = entries.value.findIndex(entry => entry.id === anchor.id)
    const position = index < 0 ? Math.min(anchor.index, entries.value.length - 1) : index
    return Math.max(0, Math.floor(position / size.value))
  })
  const count = computed(() => entries.value.length)
  const pages = computed(() => Math.ceil(count.value / size.value))
  const groups = computed(() => Array.from({ length: pages.value }, (_, index) => ({
    index, label: `${index * size.value + 1}–${Math.min((index + 1) * size.value, count.value)}`,
  })))
  const visibleEntries = computed(() => entries.value.slice(page.value * size.value, (page.value + 1) * size.value))
  const jump = ref(''), jumpError = ref(''), highlight = ref('')
  function clearJump() {
    jump.value = jumpError.value = highlight.value = ''
  }
  watch([itemId, failedOnly], clearJump)
  watch(itemId, () => anchors.delete('failed'))
  function remember(index) {
    const entry = entries.value[index]
    if (entry) anchors.set(scope.value, { index, id: entry.id })
  }
  function changePage(index) {
    if (!Number.isInteger(index) || index < 0 || index >= pages.value) return
    clearJump()
    remember(index * size.value)
  }
  async function locate() {
    const index = onlineEpisodeNumberIndex(entries.value, jump.value)
    if (index < 0) {
      jumpError.value = '未找到该集'
      return
    }
    clearJump()
    remember(index)
    highlight.value = entries.value[index].id
    await nextTick()
    grid.value?.querySelector?.('[data-located]')?.focus({ preventScroll: true })
  }

  watch(grid, (element, _, cleanup) => {
    if (!element?.closest) return
    const measure = () => {
      if (!element.isConnected || !element.firstElementChild || !element.clientWidth) return
      size.value = capacity(element, count.value)
    }
    const dialog = element.closest('.jz-dialog')
    let frame
    function schedule() {
      cancelAnimationFrame(frame)
      frame = requestAnimationFrame(measure)
    }
    // A shorter list can fit without the pager even when the visible rows
    // haven't changed size (e.g. after deleting entries from another page).
    const stop = watch(count, measure, { flush: 'post' })
    const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(schedule)
    for (const node of [dialog.parentElement, dialog, element.closest('.jz-dialog-body'), element.parentElement, element]) {
      observer?.observe(node)
    }
    window.addEventListener('resize', schedule)
    measure()
    cleanup(() => {
      stop()
      observer?.disconnect()
      window.removeEventListener('resize', schedule)
      cancelAnimationFrame(frame)
    })
  }, { flush: 'post' })
  return { grid, size, page, pages, groups, visibleEntries, changePage, remember, jump, jumpError, highlight, locate, anchors }
}
