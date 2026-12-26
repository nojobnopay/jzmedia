import { nextTick, ref } from 'vue'
import { api } from './api.js'
import { monitorQuality } from './mediaQuality.js'

export const qualities = { auto: '自动', hd: '高清优先', smooth: '流畅优先' }
export const groups = ['全部', '收藏', '最近', '央视', '卫视', '地方台']
const normalized = text => String(text).normalize('NFKC').replace(/[\s-]/g, '').toLowerCase()
export function pagesIn(pages, group, term) {
  const match = normalized(term)
  return pages.filter(page => (group === '全部' || group === '官网直播' || group === (page.group || '地方台')) &&
    (!match || [page.name, ...page.aliases].some(value => normalized(value).includes(match))))
}
export function channelsIn(rows, group, term) {
  const match = normalized(term)
  const result = rows.filter(row => {
    if (group === '收藏' ? !row.favorite : group === '最近' ? !row.last_played : group !== '全部' && row.group !== group) return false
    return !match || [row.number, row.name, ...row.aliases].some(value => normalized(value).includes(match))
  })
  if (group === '最近') result.sort((a, b) => b.last_played - a.last_played)
  return result
}
export function initialChannel(rows) {
  const ready = rows.filter(row => row.lines.some(line => line.available))
  return channelsIn(ready, '最近', '')[0] ||
    ready.find(row => /^cctv1(?!\d)/.test(normalized(row.name))) || ready[0]
}
export function adjacentChannel(rows, id, delta) {
  const index = rows.findIndex(row => row.id === id)
  return rows[(index === -1 && delta === -1 ? rows.length - 1 : (index + delta + rows.length) % rows.length)]
}

// Let ABR keep adapting below the preference. Do not exclude the only
// rendition when an upstream offers just one oversized or unlabelled stream.
export function levelCeiling(levels, quality) {
  const limit = { smooth: 720, auto: 1080 }[quality]
  for (let index = levels.length - 1; limit && index >= 0; index--) {
    if (levels[index].height > 0 && levels[index].height <= limit) return index
  }
  return -1
}

const sessions = '/api/live/sessions'
const opaque = /^[A-Za-z0-9_-]{32,128}$/
export function validSession(data, row) {
  return typeof data?.session_id === 'string' && opaque.test(data.session_id) &&
    data.transport === 'hls' && data.channel_id === row.id && row.lines.some(line => line.id === data.line_id) &&
    data.media_url === sessions + '/' + data.session_id + '/media'
}

// Keep the video element and its listeners private to one attempt. A late event
// from the old source must never mark the new channel as watched or failed.
export function useLivePlayback(video, { request = api, loadHls = () => import('hls.js') } = {}) {
  const current = ref(null), quality = ref('auto'), selectedLine = ref(''), line = ref('')
  const status = ref('stopped'), error = ref(''), generation = ref(0), height = ref(null), muted = ref(false)
  let active, attempts, excluded, delay
  function release(id) {
    if (typeof id === 'string' && opaque.test(id)) {
      return request(sessions + '/' + id, { method: 'DELETE', keepalive: true, timeout: 5000,
        silentViewing: true, silentAuth: true }).catch(() => {})
    }
  }
  function retire() {
    clearTimeout(delay)
    const previous = active
    active = null
    line.value = ''
    height.value = null
    generation.value++
    if (!previous) return
    previous.ctrl.abort()
    previous.cancelTimers()
    previous.hls?.destroy()
    if (previous.media) {
      previous.media.pause()
      previous.media.removeAttribute('src')
      previous.media.load()
    }
    // Do not race the final failure report with DELETE. The next channel can
    // start immediately while this short request finishes in the background.
    if (previous.finalReport) return previous.finalReport.then(() => release(previous.id))
    return release(previous.id)
  }
  function stop() {
    status.value = 'stopped'
    error.value = ''
    return retire()
  }
  function tune(row, requestedLine = '') {
    if (!row) return
    current.value = row
    selectedLine.value = requestedLine
    error.value = ''
    attempts = 0
    excluded = new Set()
    // Coalesce fast keyboard repeats. Already playing media is stopped immediately.
    retire()
    status.value = 'starting'
    delay = setTimeout(() => start(row, requestedLine), 120)
  }
  function probe(row) {
    return request('/api/live/channels/' + encodeURIComponent(row.id) + '/probe', {
      method: 'POST', body: '{}', silentViewing: true, silentAuth: true, timeout: 5000,
    }).then(data => data.started ? '已开始测速，稍后可重新尝试播放。' : '测速正在进行或刚完成，请稍后重试。',
      () => '测速请求失败，请稍后重试。')
  }
  function diagnostics() {
    const stallsMs = active?.stallStarted == null ? 0 : performance.now() - active.stallStarted
    return { startup: active?.startupMs, buffered: (active?.buffered || 0) + stallsMs,
      ...active?.quality?.read(active.hls ? 'hls' : 'native-hls') }
  }
  async function start(row, requestedLine) {
    let startup, probeTimer, stallTimer, stallCheck, stableTimer, firstFrame = false, recentStall = -Infinity
    const attempt = active = {
      ctrl: new AbortController(),
      cancelTimers() {
        clearTimeout(startup); clearTimeout(probeTimer); clearTimeout(stallTimer)
        clearTimeout(stallCheck); clearTimeout(stableTimer)
      },
    }
    const { signal } = attempt.ctrl
    const currentAttempt = () => active === attempt
    let began = performance.now()
    const feedback = (event, extra = {}) => {
      if (!attempt.id) return
      return request(sessions + '/' + attempt.id + '/feedback', {
        method: 'POST', body: JSON.stringify({ event, ...extra }), timeout: 2000,
        silentAuth: true, silentViewing: true,
      }).catch(() => {})
    }
    function fail(reason, recover = true) {
      if (!currentAttempt()) return
      const failed = line.value || requestedLine
      if (failed && recover) attempt.finalReport = feedback('failed')
      retire()
      const alternative = row.lines.some(l => l.available && l.id !== failed && !excluded.has(l.id))
      if (recover && attempts < 2 && (alternative || attempts === 0)) {
        if (failed && alternative) excluded.add(failed)
        attempts++
        selectedLine.value = alternative ? '' : requestedLine
        status.value = alternative ? 'switching' : 'reconnecting'
        // The failure report has removed this line from automatic selection.
        // Retry it explicitly once without changing the viewer’s quality preference.
        delay = setTimeout(() => start(row, alternative ? '' : failed), alternative ? 0 : 700)
      } else {
        status.value = 'error'
        error.value = reason
      }
    }
    function watchStartup() {
      probeTimer = setTimeout(() => { if (currentAttempt()) void probe(row) }, 5000)
      startup = setTimeout(() => fail('等待画面超时，请重试或更换线路。'), 8000)
    }
    function playing() {
      if (!currentAttempt() || !attempt.media.videoWidth || attempt.media.paused) return
      if (status.value === 'playing') return
      attempt.cancelTimers()
      status.value = 'playing'
      height.value = attempt.media.videoHeight || null
      if (!firstFrame) {
        firstFrame = true
        current.value.last_played = Math.floor(Date.now() / 1000)
        attempt.startupMs = Math.round(performance.now() - began)
        feedback('playing', { startup_ms: attempt.startupMs, height: height.value })
      } else if (attempt.stallStarted != null) {
        attempt.buffered = (attempt.buffered || 0) + performance.now() - attempt.stallStarted
        attempt.stallStarted = null
      }
      stableTimer = setTimeout(() => {
        if (currentAttempt()) { attempts = 0; excluded.clear() }
      }, 60000)
    }
    function waiting() {
      if (!currentAttempt() || status.value !== 'playing') return
      clearTimeout(stableTimer)
      status.value = 'buffering'
      attempt.stallStarted = performance.now()
      stallCheck = setTimeout(() => {
        if (!currentAttempt()) return
        feedback('stall')
        if (performance.now() - recentStall < 30000) return fail('直播多次卡顿，请切换线路。')
        recentStall = performance.now()
        void probe(row)
      }, 2000)
      stallTimer = setTimeout(() => fail('直播中断，请重试或更换线路。'), 5000)
    }
    async function play() {
      if (!currentAttempt()) return
      if (status.value === 'gesture') {
        began = performance.now()
        status.value = 'starting'
        watchStartup()
      }
      try { await attempt.media.play() }
      catch (err) {
        if (!currentAttempt()) return
        if (err.name !== 'NotAllowedError') return fail('当前设备无法播放这条线路。')
        attempt.cancelTimers()
        status.value = 'gesture'
      }
    }
    attempt.play = play
    watchStartup()
    try {
      const info = await request(sessions, { method: 'POST', signal, timeout: 8000, body: JSON.stringify({
        channel_id: row.id, quality: quality.value, line_id: requestedLine || null, exclude_line_ids: [...excluded],
      }) })
      if (!currentAttempt()) { release(info?.session_id); return }
      attempt.id = info?.session_id
      if (!validSession(info, row)) return fail('频道信息已变化，请重新加载频道。', false)
      line.value = info.line_id
      await nextTick()
      if (!currentAttempt()) return
      const media = attempt.media = video.value
      attempt.quality = monitorQuality(media, signal)
      media.muted = muted.value
      media.addEventListener('playing', playing, { signal })
      media.addEventListener('resize', () => {
        if (status.value === 'playing') height.value = media.videoHeight || null
      }, { signal })
      media.addEventListener('timeupdate', () => {
        if (media.readyState >= 3 && media.currentTime > 0) playing()
      }, { signal })
      media.addEventListener('waiting', waiting, { signal })
      media.addEventListener('error', () => fail('直播加载失败，请重试或更换线路。'), { signal })
      media.addEventListener('ended', () => fail('此线路已停止直播。'), { signal })
      media.addEventListener('pause', () => {
        if (firstFrame && !media.ended) {
          attempt.cancelTimers()
          attempt.stallStarted = null
          status.value = 'gesture'
        }
      }, { signal })
      const native = media.canPlayType('application/vnd.apple.mpegurl')
      const safari = /Safari/i.test(navigator.userAgent) && !/Chrome|Chromium|Android|CriOS/i.test(navigator.userAgent)
      const Hls = native && safari ? null : await loadHls().then(module => module.default).catch(() => null)
      if (!currentAttempt()) return
      if (Hls?.isSupported()) {
        const engine = attempt.hls = new Hls({
          lowLatencyMode: false, liveSyncDurationCount: 3, liveMaxLatencyDurationCount: 8,
          maxBufferLength: 30, backBufferLength: 10, maxMaxBufferLength: 60,
        })
        attempt.quality.attach(engine, Hls.Events)
        engine.on(Hls.Events.ERROR, (_event, data) => {
          if (data.fatal) fail('直播流读取失败，请重试或更换线路。')
        })
        engine.on(Hls.Events.MANIFEST_PARSED, () => {
          const top = levelCeiling(engine.levels, quality.value)
          if (top >= 0) engine.autoLevelCapping = top
          void play()
        })
        engine.loadSource(info.media_url)
        engine.attachMedia(media)
      } else if (native) {
        media.src = info.media_url
        void play()
      } else fail('当前浏览器无法播放 HLS 直播。', false)
    } catch (err) {
      fail(err.message || '直播连接失败，请重试。', !err.status || err.status >= 500)
    }
  }
  function resume() { if (status.value === 'gesture') void active?.play(); else tune(current.value, selectedLine.value) }
  function toggleMute() {
    muted.value = !muted.value
    if (video.value) video.value.muted = muted.value
  }
  return { current, quality, selectedLine, line, status, error, generation, height, muted, tune, stop, probe, resume, toggleMute, diagnostics }
}
