import { ref } from 'vue'
import { api } from './api.js'

export const lineStates = { ready: '已通过', pending: '检测中', failed: '未通过' }
export function lineState(line) {
  return line.state || (line.available ? 'ready' : 'failed')
}
export function lineResult(line) {
  return [lineStates[lineState(line)], line.reason].filter(Boolean).join(' · ')
}
export function lineCounts(channels) {
  const counts = { ready: 0, pending: 0, failed: 0 }
  for (const channel of channels) for (const line of channel.lines) counts[lineState(line)]++
  return counts
}
export function summaryText(summary) {
  return Object.entries(lineStates).map(([key, label]) => label + ' ' + summary[key]).join(' · ')
}
const official = [
  { id: 'cctv_1', name: 'CCTV-1 综合', aliases: ['央视综合', '央视一套', '中央一台'], href: 'https://tv.cctv.com/live/cctv1/index.shtml' },
  { id: 'cctv_13', name: 'CCTV-13 新闻', aliases: ['央视新闻', '中央十三台'], href: 'https://tv.cctv.com/live/cctv13/index.shtml' },
]
export function missingCctv(channels) {
  return official.filter(station => !channels.some(row => row.id === station.id && row.lines.some(line => line.available)))
}
export function guidePages(channels, pages) {
  const fallback = missingCctv(channels).filter(station => !pages.some(page => page.url === station.href))
  return [...pages, ...fallback.map(({ name, aliases, href }) => ({ name, aliases, url: href, group: '央视', host: 'tv.cctv.com' }))]
}

// Only exact bundled URLs are accepted without an administrator's custom flag.
// M3U metadata never participates in browser navigation.
const pageUrls = new Set([
  'https://web.guangdianyun.tv/tv/2747?uin=3568',
  ...['', 'xhmz/', 'hzsh/', 'utv/', 'hzse/'].map(path => 'https://tv.hoolo.tv/' + path),
  ...[1, 2, 3, 4].map(index => `https://www.csztv.com/zhibo${index}.shtml`),
])
export function websiteHost(value) {
  if (typeof value !== 'string' || value.length > 4096 || !/^https:\/\/[a-z\d.-]+(?::443)?(?:[/?]|$)/i.test(value)
    || /[\s\\#\p{Cc}]|%(?![\da-f]{2})/iu.test(value)) return ''
  try {
    const url = new URL(value)
    const host = url.hostname
    if (host.length > 253 || !/\.(?:[a-z]{2,63}|xn--[a-z0-9-]+)$/.test(host)
      || host.split('.').some(label => !/^[a-z\d](?:[a-z\d-]{0,61}[a-z\d])?$/.test(label))
      || /\.(?:local|localhost|internal|home|lan|arpa|localdomain|invalid|onion|test|example)$/.test(host)
      || /[\\\p{Cc}]/u.test(decodeURIComponent(url.pathname + url.search))
      || /\.(?:m3u8?|ts|mp4|mpd|flv|mkv|aac|mp3|mov)\/?$/i.test(decodeURIComponent(url.pathname))) return ''
    for (const key of url.searchParams.keys()) {
      if (/auth|token|password|secret|session|cookie|ticket|signature|^(?:sig|pass|key|apikey)$/.test(
        key.toLowerCase().replace(/[^a-z0-9]/g, ''))) return ''
    }
    return host
  } catch { return '' }
}
function officialPages(data) {
  if (!data.enabled || !Array.isArray(data.official_pages)) return []
  const pages = new Map()
  for (const page of data.official_pages) {
    if (typeof page?.name !== 'string' || !page.name.trim()) continue
    const host = page.custom === true ? websiteHost(page.url) : ''
    if (!host && !pageUrls.has(page.url)) continue
    const aliases = Array.isArray(page.aliases) ? page.aliases.filter(alias => typeof alias === 'string') : []
    pages.set(page.url, { name: page.name, url: page.url, aliases, ...(host && { host }) })
  }
  return [...pages.values()]
}

// Older servers omit rechecking. Allow 60s between samples plus reads and queueing.
const pollMs = 5000
const manualProbeReads = 90000 / pollMs
export function useLiveCatalog({ request = api, onUpdate, all = false } = {}) {
  const channels = ref([]), pages = ref([]), summary = ref(lineCounts([])), enabled = ref(false), showAll = ref(all)
  const loading = ref(true), refreshing = ref(false), error = ref('')
  let controller, timer, extraReads = 0, rechecking = false
  function cancel() {
    clearTimeout(timer)
    controller?.abort()
    refreshing.value = false
  }
  function clear() {
    cancel()
    loading.value = true
    error.value = ''
    channels.value = []
    pages.value = []
    summary.value = lineCounts([])
    enabled.value = false
    showAll.value = all
    rechecking = false
    extraReads = 0
  }
  function schedule() {
    if (!enabled.value || (!summary.value.pending && !rechecking && !extraReads)) return
    timer = setTimeout(() => {
      if (globalThis.document?.hidden) { schedule(); return }
      if (extraReads) extraReads--
      void refresh(showAll.value, true)
    }, pollMs)
  }
  async function refresh(include = showAll.value, automatic = false) {
    cancel()
    const ctrl = controller = new AbortController()
    refreshing.value = true
    try {
      const data = await request('/api/live/channels' + (include ? '?include_unavailable=true' : ''), {
        signal: ctrl.signal, timeout: 15000,
      })
      if (ctrl.signal.aborted) return
      error.value = ''
      showAll.value = include
      enabled.value = data.enabled
      channels.value = data.channels
      pages.value = officialPages(data)
      summary.value = data.summary || lineCounts(data.channels)
      rechecking = !!data.rechecking
      if (typeof data.rechecking === 'boolean') extraReads = 0
      onUpdate?.(automatic)
    } catch (err) {
      if (!ctrl.signal.aborted) error.value = err.message
    } finally {
      if (!ctrl.signal.aborted) {
        refreshing.value = loading.value = false
        if (!error.value) schedule()
      }
    }
  }
  function afterProbe() {
    extraReads = manualProbeReads
    return refresh(showAll.value, true)
  }
  return { channels, pages, summary, enabled, showAll, loading, refreshing, error, refresh, afterProbe, cancel, clear }
}
