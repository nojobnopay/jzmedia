import { ref } from 'vue'

export const failedRoute = ref('')

function entryScript(doc) {
  return doc.querySelector('script[type="module"][src]')?.getAttribute('src')
}

async function entryChanged() {
  const current = entryScript(document)
  if (!current) return false
  try {
    const response = await fetch('/', {
      cache: 'no-store', redirect: 'error', signal: window.AbortSignal?.timeout?.(4000),
    })
    if (!response.ok) return false
    const html = await response.text()
    const next = entryScript(new window.DOMParser().parseFromString(html, 'text/html'))
    return !!next && next !== current
  } catch {
    return false
  }
}

export function installRouteRecovery(router) {
  // Vite also loads non-route modules (e.g. the player). Only handle failures
  // that reach Vue Router after navigation guards have allowed the transition.
  const preloadErrors = new WeakSet()
  window.addEventListener('vite:preloadError', ({ payload }) => {
    if (payload && typeof payload === 'object') preloadErrors.add(payload)
  })
  let pending
  router.beforeEach(to => {
    pending = to
    failedRoute.value = ''
  })
  router.onError(async (error, to, from) => {
    if (!preloadErrors.has(error)) {
      window.reportError?.(error)
      return
    }
    if (pending !== to || new URL(to.fullPath, location.origin).origin !== location.origin) return
    // Never auto-reload an initial navigation. Even an incomplete deployment
    // gets at most one document navigation, with the requested query and hash.
    const upgrade = from.matched.length > 0 && await entryChanged()
    if (pending !== to) return
    if (upgrade) location.assign(to.fullPath)
    else failedRoute.value = to.fullPath
  })
}
