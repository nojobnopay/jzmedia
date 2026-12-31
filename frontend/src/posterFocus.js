// Follow the rendered grid after resizing or changing the poster preference.
// A short last row ends at its nearest available column.
function adjacentRow(card, step) {
  let next = card[step]
  while (next?.offsetTop === card.offsetTop) next = next[step]
  if (!next) return
  const row = next.offsetTop
  while (next.offsetLeft !== card.offsetLeft && next[step]?.offsetTop === row) next = next[step]
  return next
}

function revealPoster(card, wall) {
  const bounds = card.getBoundingClientRect()
  const toolbar = wall.closest('.has-selection')?.querySelector('.floatbar')
    || wall.closest('[data-online-cache-view]')?.querySelector('[data-online-cache-batch]')
  const bottom = toolbar?.getBoundingClientRect().top ?? window.innerHeight
  const inset = 12
  if (bounds.top >= inset && bounds.bottom <= bottom - inset) return

  const free = bottom - bounds.height
  const above = adjacentRow(card, 'previousElementSibling')?.querySelector('.poster-wrap, .online-poster')?.getBoundingClientRect()
  let top = free / 2
  if (above) {
    // Aim for half the previous artwork. At large text/poster settings there
    // may be room only for its caption, so show the next row instead.
    const captionAndGap = bounds.top - above.bottom
    top = Math.min(free - inset, Math.max(top, captionAndGap + above.height / 2))
    if (top < captionAndGap + above.height / 6) top = inset
  }
  window.scrollBy({ top: bounds.top - Math.max(inset, top), behavior: 'instant' })
}

// Online cards keep a native primary button inside the article. Secondary
// buttons (play, manage) remain ordinary Tab stops and don't move the grid.
export function movePosterFocus(event) {
  const { target, currentTarget: wall, key } = event
  const primary = '[data-online-result], [data-online-cache-detail]'
  const nested = target.matches?.(primary)
  const card = nested ? target.closest('article') : target
  if (!card) return
  if (card.parentElement !== wall || event.defaultPrevented || event.isComposing ||
      event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return

  const vertical = key === 'ArrowUp' || key === 'ArrowDown'
  if (!vertical && key !== 'ArrowLeft' && key !== 'ArrowRight') return
  const step = key === 'ArrowUp' || key === 'ArrowLeft' ? 'previousElementSibling' : 'nextElementSibling'
  const next = vertical ? adjacentRow(card, step) : card[step]
  if (!next || (!vertical && next.offsetTop !== card.offsetTop)) return

  const button = nested ? next.querySelector(primary) : next
  if (!button || button.disabled) return
  event.preventDefault()
  button.focus({ preventScroll: true })
  revealPoster(next, wall)
}
