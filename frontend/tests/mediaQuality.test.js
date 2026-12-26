import test from 'node:test'
import assert from 'node:assert/strict'
import { effectScope, ref } from 'vue'
import { deferred, flush } from './helpers/renderHarness.js'
import { applyOnlineQuality, frameRate, mediaRate, monitorQuality, onlineQualities, readQuality, saveQuality,
  sourceQuality, useMp4Quality, withMp4Quality } from '../src/mediaQuality.js'

test('online and live store only a validated local preference per viewing mode', () => {
  const prefs = new Map()
  const storage = { getItem: key => prefs.get(key), setItem: (key, value) => prefs.set(key, value) }
  const load = (scope, mode) => readQuality(scope, mode, onlineQualities, storage)
  saveQuality('online', 'normal', 'highest', storage)
  saveQuality('live', 'normal', 'hd', storage)
  assert.equal(load('online', 'normal'), 'highest')
  assert.equal(load('online', 'private'), 'auto')
  assert.equal(load('live', 'normal'), 'hd')
  saveQuality('online', 'private', '__proto__', storage)
  assert.equal(load('online', 'private'), 'auto')
  assert.equal(readQuality('online', 'normal', onlineQualities, { getItem() { throw Error() } }), 'auto')
})

test('online quality policies keep ABR distinct from locking a supported video level', () => {
  const player = { levels: [480, 720, 1080, 2160].map(height => ({ height })), firstLevel: 2,
    config: {}, constructor: { DefaultConfig: { abrBandWidthUpFactor: .7 } } }
  player.levels[3].supportedResult = { supported: false }
  applyOnlineQuality(player, 'hd', true)
  assert.equal(player.startLevel, 2)
  assert.equal(player.loadLevel, undefined)
  assert.equal(player.autoLevelCapping, -1)
  assert.ok(player.config.abrBandWidthUpFactor > .7)
  applyOnlineQuality(player, 'highest')
  assert.equal(player.nextLevel, 2)
  applyOnlineQuality(player, 'smooth')
  assert.equal(player.nextLevel, -1)
  assert.equal(player.autoLevelCapping, 1)
  applyOnlineQuality(player, 'auto')
  assert.equal(player.nextLevel, -1)
  assert.equal(player.autoLevelCapping, -1)
  assert.equal(player.config.abrBandWidthUpFactor, .7)
  const single = { levels: [{ height: 2160 }] }
  applyOnlineQuality(single, 'smooth', true)
  assert.deepEqual(single, { levels: [{ height: 2160 }] })
})

test('frame, codec and bitrate data follow the playing fragment, independent from transport speed', () => {
  const controller = new AbortController(), handlers = {}
  const video = Object.assign(new globalThis.EventTarget(), { videoWidth: 1920, videoHeight: 1080, currentTime: 1,
    getVideoPlaybackQuality: () => ({ totalVideoFrames: video.currentTime * 25, droppedVideoFrames: 3 }) })
  const monitor = monitorQuality(video, controller.signal)
  const player = { currentLevel: 1, levels: [{}, { frameRate: 29.97, bitrate: 8100000 }],
    bandwidthEstimate: 999000000, on(event, fn) { handlers[event] = data => fn(event, data) } }
  monitor.attach(player, { FRAG_CHANGED: 'playing', FRAG_PARSING_INIT_SEGMENT: 'init', FRAG_LOADED: 'complete' })
  handlers.init({ frag: { level: 0, type: 'main' }, tracks: { audiovideo: { codec: 'mp4a.40.2, avc1.42001f' } } })
  const first = { type: 'main', level: 0, stats: { loaded: 750000, loading: { end: 100 } }, duration: 3 }
  handlers.complete({ frag: first })
  handlers.playing({ frag: { ...first } })
  video.dispatchEvent(new Event('timeupdate'))
  video.currentTime += 2
  video.dispatchEvent(new Event('timeupdate'))
  const stats = monitor.read('hls')
  assert.equal(stats.dropped, 3)
  assert.equal(frameRate(stats), '约 25 fps')
  assert.equal(stats.codec, 'H.264')
  assert.equal(stats.media_kbps, 2000)
  assert.equal(sourceQuality(stats), '1080p · H.264 · 约 25 fps · 2.00 Mbps（分片估算）')
  video.dispatchEvent(new Event('seeking'))
  assert.equal(frameRate(monitor.read('hls')), '')
  handlers.playing({ frag: { level: 1, stats: { loaded: 1000 }, duration: 2 } })
  assert.equal(sourceQuality(monitor.read('hls')), '1080p · 29.97 fps · 8.10 Mbps（标称）')
  controller.abort()
  assert.equal(sourceQuality({ throughput_kbps: 47000 }), '')
})

test('only completed main segments replace the active single-level HLS declaration', () => {
  const handlers = {}, level = { bitrate: 8000000, attrs: { 'AVERAGE-BANDWIDTH': '5000000' } }
  const monitor = monitorQuality({})
  monitor.attach({ levels: [level], currentLevel: 0, on(key, fn) { handlers[key] = data => fn(key, data) } },
    { FRAG_CHANGED: 'playing', FRAG_LOADED: 'complete', FRAG_PARSING_INIT_SEGMENT: 'init' })
  const main = { type: 'main', sn: 7, level: 0, duration: 4 }
  const stats = { loaded: 600000, total: 600000, loading: { end: 20 } }
  const read = () => monitor.read('hls')
  for (const [frag, part] of [
    [{ ...main, stats: { ...stats, loading: { end: 0 } } }],
    [{ ...main, stats: { ...stats, aborted: true } }],
    [{ ...main, stats: { ...stats, total: 900000 } }],
    [{ ...main, stats: { ...stats } }, { index: 1 }],
    [{ ...main, stats: { ...stats }, sn: 'initSegment' }],
    [{ ...main, stats: { ...stats }, type: 'audio' }],
    [{ ...main, stats: { ...stats }, duration: 0 }],
  ]) {
    handlers.complete({ frag, part })
    handlers.playing({ frag })
    assert.equal(read().media_kbps, 5000)
    assert.equal(read().quality_basis, 'declared')
  }
  const current = { ...main, stats }
  handlers.playing({ frag: current })
  assert.equal(read().media_kbps, 5000)
  handlers.complete({ frag: current, part: null })
  handlers.complete({ frag: { ...main, sn: 8, stats: { ...stats, loaded: 1000000, total: 1000000 } } })
  assert.equal(read().media_kbps, 1200)
  assert.equal(read().quality_basis, 'segment')
  assert.equal(read().levels, 1)
  delete level.bitrate
  delete level.attrs
  handlers.playing({ frag: { ...main, stats: { loaded: 100 } } })
  assert.equal(read().media_kbps, null)
  assert.equal(read().quality_basis, null)
})

test('MP4 inspection is requested once per open session, clears on change, and ignores late responses', async () => {
  const open = ref(false), session = ref({ transport: 'mp4', session_id: 'one' })
  const requests = [], scope = effectScope()
  const { file, loading } = scope.run(() => useMp4Quality(open, session, (path, options) => {
    const pending = deferred()
    requests.push({ path, ...options, ...pending })
    return pending.promise
  }))
  assert.equal(requests.length, 0)
  open.value = true
  assert.equal(requests[0].path, '/api/online/sessions/one/quality')
  assert.equal(requests[0].redirect, 'error')
  assert.equal(loading.value, true)
  open.value = false
  assert.equal(requests[0].signal.aborted, true)
  open.value = true
  session.value = { transport: 'mp4', session_id: 'two', cached: true }
  assert.equal(requests[1].signal.aborted, true)
  requests[0].resolve({ size_bytes: 22 })
  requests[1].resolve({ size_bytes: 33 })
  await flush()
  assert.equal(file.value, null)
  requests[2].resolve({ size_bytes: 2000000, fps: 30, codec: 'H.264' })
  await flush()
  assert.equal(loading.value, false)
  const stats = { engine: 'mp4', width: 480, height: 270 }
  assert.equal(sourceQuality(withMp4Quality(stats, file.value, 16)), '270p · H.264 · 30 fps · 1.00 Mbps（文件估算）')
  assert.equal(mediaRate(withMp4Quality(stats, file.value, 0)), '')
  assert.equal(mediaRate(withMp4Quality(stats, { media_kbps: 2500 }, 0)), '2.50 Mbps')
  open.value = false
  open.value = true
  session.value = { transport: 'hls', session_id: 'three' }
  assert.equal(requests.length, 3)
  assert.equal(file.value, null)
  session.value = { transport: 'mp4', session_id: 'four' }
  requests[3].reject(Object.assign(new Error(), { status: 404 }))
  await flush()
  assert.equal(mediaRate(withMp4Quality(stats, file.value, 4)), '')
  assert.equal(loading.value, false)
  scope.stop()
})
