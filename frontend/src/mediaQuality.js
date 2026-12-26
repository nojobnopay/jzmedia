import { ref, watch } from 'vue'

export const onlineQualities = { auto: '自动', hd: '画质优先', highest: '最高画质', smooth: '流畅优先' }
export const onlineQualityHints = {
  auto: '根据网络和缓冲情况自动调整画质。',
  hd: '优先尝试高清档，网络变慢时允许自动降档。',
  highest: '固定使用可播放的最高档，带宽不足时可能卡顿。',
  smooth: '优先选择 720p 及以下的档位，降低卡顿风险。',
}

function preferenceKey(scope, mode) {
  return `jzmedia.${scope}.quality.${mode === 'private' ? 'private' : 'normal'}`
}
export function readQuality(scope, mode, choices, storage) {
  try {
    const value = (storage ?? globalThis.localStorage)?.getItem(preferenceKey(scope, mode))
    if (Object.hasOwn(choices, value)) return value
  } catch { /* Storage may be disabled in this browser. */ }
  return 'auto'
}
export function saveQuality(scope, mode, value, storage) {
  try { (storage ?? globalThis.localStorage)?.setItem(preferenceKey(scope, mode), value) }
  catch { /* Keep using the current selection without persistence. */ }
}

// hls.js exposes compatible variants in ascending order. Clear any previous
// manual override when returning to ABR. Avoid flushing the playing fragment.
export function applyOnlineQuality(player, quality, initial = false) {
  const levels = player.levels || []
  if (levels.length < 2) return
  const usable = level => level.supportedResult?.supported !== false
  const best = levels.findLastIndex(usable)
  if (best < 0) return
  const smooth = levels.findLastIndex(level => usable(level) && level.height > 0 && level.height <= 720)
  const cap = quality === 'smooth' ? (smooth < 0 ? levels.findIndex(usable) : smooth) : -1
  const fixed = quality === 'highest' ? best : -1
  player.autoLevelCapping = cap
  player.config.abrBandWidthUpFactor = quality === 'hd' ? 0.9 : player.constructor.DefaultConfig.abrBandWidthUpFactor
  if (initial) {
    if (fixed >= 0) player.loadLevel = fixed
    if (quality === 'hd' || fixed >= 0) player.startLevel = best
    else if (cap >= 0) player.startLevel = Math.min(cap, player.firstLevel)
  } else {
    if (quality === 'hd') player.nextAutoLevel = best
    player.nextLevel = fixed
  }
}

function videoCodec(value) {
  // Multiplexed fMP4 can list audio before video in tracks.audiovideo.codec.
  for (const codec of String(value || '').toLowerCase().split(',')) {
    const prefix = codec.trim().split('.')[0]
    const name = ({ avc1: 'H.264', avc3: 'H.264', hvc1: 'HEVC', hev1: 'HEVC', vp09: 'VP9', vp9: 'VP9',
      av01: 'AV1', dvhe: 'Dolby Vision', dvh1: 'Dolby Vision' })[prefix]
    if (typeof name === 'string') return name
  }
  return ''
}
const positive = value => Number.isFinite(value) && value > 0

// Keep metadata tied to the fragment on screen. Downloads can be many
// segments ahead and may already be fetching a different rendition.
export function monitorQuality(video, signal) {
  let player, fragment, sample, estimatedFps
  const codecs = new Map()
  // HLS may replace a live fragment on playlist refresh but preserves its
  // load stats. Keep only sizes, never the potentially large response bodies.
  const completeSizes = new WeakMap()
  function reset() { sample = estimatedFps = null }
  video.addEventListener?.('seeking', reset, { signal })
  video.addEventListener?.('timeupdate', () => {
    if (video.seeking || video.paused) return
    const frames = video.getVideoPlaybackQuality?.().totalVideoFrames
    const time = video.currentTime
    if (!positive(frames) || !Number.isFinite(time)) return
    if (sample && time > sample.time && time - sample.time < 2) return
    if (sample && time > sample.time && frames > sample.frames) {
      estimatedFps = Math.round((frames - sample.frames) / (time - sample.time))
    }
    sample = { frames, time }
  }, { signal })
  function attach(engine, events) {
    player = engine
    player.on(events.FRAG_LOADED, (_, { frag, part }) => {
      // A partial rendition can report a total estimated from its first part.
      // Only use a successfully completed, whole main-media segment.
      if (part || frag?.type !== 'main' || frag.sn === 'initSegment' || frag.gap || frag.bitrateTest) return
      const stats = frag.stats
      if (stats?.aborted || !positive(stats?.loading?.end) || !positive(stats.loaded)) return
      const expected = stats.total || frag.byteLength
      if (positive(expected) && expected !== stats.loaded) return
      completeSizes.set(stats, stats.loaded)
    })
    player.on(events.FRAG_PARSING_INIT_SEGMENT, (_, { frag, tracks }) => {
      const codec = videoCodec(tracks?.video?.codec || tracks?.audiovideo?.codec)
      if (codec && frag?.type === 'main') codecs.set(frag.level, codec)
    })
    player.on(events.FRAG_CHANGED, (_, { frag }) => {
      if (fragment?.level !== frag.level) reset()
      fragment = frag
    })
  }
  function read(engine) {
    const stats = video.getVideoPlaybackQuality?.()
    const levels = player?.levels || []
    const level = levels[fragment?.level ?? player?.currentLevel]
    const bytes = completeSizes.get(fragment?.stats)
    const declared = Number(level?.attrs?.['AVERAGE-BANDWIDTH']) || level?.bitrate
    const measured = positive(bytes) && positive(fragment.duration) ? bytes * 8 / fragment.duration : null
    return {
      engine, width: video.videoWidth, height: video.videoHeight,
      levels: engine === 'mp4' ? 1 : levels.length || null,
      codec: codecs.get(fragment?.level) || videoCodec(level?.videoCodec),
      fps: level?.frameRate || estimatedFps, estimatedFps: !level?.frameRate,
      media_kbps: measured ? measured / 1000 : positive(declared) ? declared / 1000 : null,
      quality_basis: measured ? 'segment' : positive(declared) ? 'declared' : null,
      dropped: stats?.droppedVideoFrames, total: stats?.totalVideoFrames,
    }
  }
  return { attach, read }
}

// This optional read belongs to the current, validated session. Never ask an
// upstream site for metadata or keep a response across source changes.
export function useMp4Quality(open, descriptor, request) {
  const file = ref(null), loading = ref(false)
  watch([open, descriptor], ([visible, session], [, previous], onCleanup) => {
    if (session !== previous) file.value = null
    if (!visible || session?.transport !== 'mp4' || file.value) return
    const pending = new AbortController()
    loading.value = true
    onCleanup(() => { pending.abort(); loading.value = false })
    request('/api/online/sessions/' + session.session_id + '/quality', {
      signal: pending.signal, timeout: 10000, silentViewing: true, silentAuth: true, redirect: 'error', cache: 'no-store',
    }).catch(() => null).then(data => {
      if (pending.signal.aborted) return
      file.value = data || {}
      loading.value = false
    })
  }, { flush: 'sync' })
  return { file, loading }
}
export function withMp4Quality(stats, file, duration) {
  if (stats?.engine !== 'mp4' || !file) return stats
  const rate = positive(file.size_bytes) && positive(duration) ? file.size_bytes * 8 / duration / 1000 : null
  return { ...stats, codec: file.codec || stats.codec, fps: file.fps || stats.fps,
    estimatedFps: !file.fps && stats.estimatedFps, quality_basis: 'file',
    media_kbps: positive(file.media_kbps) ? file.media_kbps : rate }
}

// Only repaint diagnostics while visible. A new session replaces read()'s
// source, so the panel never retains the previous media element or player.
export function useQualityStats(visible, read) {
  const stats = ref(null)
  watch(visible, (open, _, onCleanup) => {
    if (!open) { stats.value = null; return }
    const refresh = () => { stats.value = read() }
    refresh()
    const timer = setInterval(refresh, 1000)
    onCleanup(() => clearInterval(timer))
  })
  return stats
}

export function rateBasis(item) {
  return ({ declared: '标称', file: '文件估算', segment: '分片估算' })[item.quality_basis] || '估算'
}
export function mediaRate(item) {
  if (!positive(item?.media_kbps)) return ''
  return item.media_kbps >= 1000 ? (item.media_kbps / 1000).toFixed(2) + ' Mbps' : Math.round(item.media_kbps) + ' kbps'
}
export function frameRate(item) {
  return positive(item?.fps) ? (item.estimatedFps ? '约 ' : '') + Number(item.fps.toFixed(2)) + ' fps' : ''
}
export function sourceQuality(item, showResolution = true) {
  const rate = mediaRate(item)
  return [showResolution && positive(item.height) && item.height + 'p', item.codec, frameRate(item),
    rate && `${rate}（${rateBasis(item)}）`]
    .filter(Boolean).join(' · ')
}
