// Bounded, session-only history. Keys include the effective filters, sort and media library.
import { clearOnlineBrowse } from './onlineBrowse.js'

import { clearAiNavigation } from './aiDiscoveryNav.js'
import { clearAiDiscovery } from './useAiDiscovery.js'
import { mediaSelectionRevision } from './libraries.js'

const snapshots = new Map()
const returns = new Map()
const visits = new Map()
const MAX = 12
const clone = value => JSON.parse(JSON.stringify(value))
export function browseKey(path, mediaId, params) {
  const p = new URLSearchParams(params)
  p.delete('offset')
  p.delete('limit')
  p.sort()
  return `${path}:${mediaId ?? ''}:${p}`
}
export function saveBrowse(key, snapshot) {
  snapshots.delete(key)
  const focused = globalThis.document?.activeElement?.closest('[data-browse-focus], [data-browse-id]')
  const focus = focused?.dataset.browseFocus
    ? { entry: focused.dataset.browseFocus }
    : focused ? { poster: focused.dataset.browseId } : null
  snapshots.set(key, clone({ ...snapshot, focus }))
  returns.set(`${snapshot.path}:${snapshot.mediaId ?? ''}`, { path: snapshot.path, query: clone(snapshot.query) })
  while (snapshots.size > MAX) snapshots.delete(snapshots.keys().next().value)
}
export function readBrowse(key) { return snapshots.has(key) ? clone(snapshots.get(key)) : null }
export function browseReturn(path, mediaId) {
  return returns.get(`${path}:${mediaId ?? ''}`) || { path, query: mediaId == null ? {} : { media: mediaId } }
}
export function clearBrowse() {
  snapshots.clear(); returns.clear(); visits.clear()
  clearOnlineBrowse(); clearAiNavigation(); clearAiDiscovery()
}
export function captureAnchor(root = document) {
  const el = [...root.querySelectorAll('[data-browse-id]')].find(el => el.getBoundingClientRect().bottom > 0)
  return el ? { id: el.dataset.browseId, offset: el.getBoundingClientRect().top } : null
}
export function restoreBrowsePosition(snapshot) {
  const posters = [...document.querySelectorAll('[data-browse-id]')]
  const el = snapshot?.anchor && posters.find(el => el.dataset.browseId === snapshot.anchor.id)
  const top = el ? window.scrollY + el.getBoundingClientRect().top - snapshot.anchor.offset : snapshot?.scrollTop || 0
  window.scrollTo({ top: Math.max(0, top), behavior: 'instant' })
  // The list can finish restoring after the user has already focused search or a dialog.
  if (!snapshot?.focus || (document.activeElement !== document.body && document.activeElement?.id !== 'main-content')) return
  const target = snapshot.focus.entry
    ? [...document.querySelectorAll('[data-browse-focus]')].find(item => item.dataset.browseFocus === snapshot.focus.entry)
    : posters.find(item => item.dataset.browseId === snapshot.focus.poster)
  if (!target) return
  target.focus({ preventScroll: true })
  const row = target.closest('.cw-row')
  if (row) {
    const card = target.getBoundingClientRect()
    const bounds = row.getBoundingClientRect()
    if (card.left < bounds.left) row.scrollLeft += card.left - bounds.left
    else if (card.right > bounds.right) row.scrollLeft += card.right - bounds.right
  }
}

// Keep search text and position per history entry in this tab.
// Only an opaque reference goes into history, never the query or a copy of the catalogue.
const tab = Math.random().toString(36).slice(2)
let nextVisit = 0
function browseVisit(id) {
  const visit = visits.get(id)
  return visit?.revision === mediaSelectionRevision() ? visit : null
}
function followsLink(event) {
  return event && !event.defaultPrevented && !event.button && !event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey
}
export function rememberBrowseLink(event, target, filters = {}) {
  const history = globalThis.history
  const origin = history?.state?.current
  if (!origin || !event?.currentTarget?.dataset || !followsLink(event)) return
  const { browseFocus, browseId } = event.currentTarget.dataset
  const previous = history.state.browseVisit
  const id = tab + ++nextVisit
  try { history.replaceState({ ...history.state, browseVisit: id }, '') }
  catch { return } // Navigation still works if the browser blocks recording history.
  // Revisiting members from one list should not evict the list's own parent.
  visits.delete(previous)
  visits.set(id, { origin, target, revision: mediaSelectionRevision(),
    snapshot: { ...filters, anchor: captureAnchor(), scrollTop: window.scrollY,
      focus: browseFocus ? { entry: browseFocus } : { poster: browseId } } })
  if (visits.size > MAX) visits.delete(visits.keys().next().value)
}
export function browseTarget(path) {
  // RouterLink reads state when navigating, after the click capture recorded the source.
  return { path, get state() {
    const id = globalThis.history?.state?.browseVisit
    return browseVisit(id)?.target === path ? { browseFrom: id } : {}
  } }
}
export function browseSnapshot() {
  const state = globalThis.history?.state
  const visit = browseVisit(state?.browseVisit)
  return visit && visit.origin === state.current ? visit.snapshot : null
}
export function browseOrigin(path) {
  const state = globalThis.history?.state
  const visit = browseVisit(state?.browseFrom)
  return visit && visit.origin === state.back && visit.target === path ? visit.origin : null
}
export function followBrowseBack(event, router, path) {
  if (!followsLink(event) || !browseOrigin(path)) return
  // Reuse the precise parent entry so the next browser Back continues up the chain.
  event.preventDefault()
  router.back()
}
