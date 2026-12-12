import test from 'node:test'
import assert from 'node:assert/strict'
import { shallowRef } from 'vue'
import { adjacentChannel, channelsIn, initialChannel, levelCeiling, useLivePlayback, validSession } from '../src/livePlayback.js'
import { settingsBrowseTarget } from '../src/settingsNavigation.js'

function catalog() {
  return [
    { id: 'b', number: 13, name: 'CCTV-13 新闻', group: '央视', aliases: [], lines: [{ id: 'news', available: true }] },
    { id: 'a', number: 1, name: 'CCTV-1 综合', group: '央视', aliases: ['中央一台'], favorite: true,
      lines: ['one', 'two', 'three'].map(id => ({ id, available: true })) },
    { id: 'c', number: 21, name: '东方卫视', group: '卫视', aliases: [], lines: [{ id: 'east', available: true }] },
  ]
}
function describe(channel, line, seq = 0) {
  const id = String(seq).padStart(32, 'x')
  return { channel_id: channel, line_id: line, transport: 'hls', session_id: id, media_url: '/api/live/sessions/' + id + '/media' }
}
test('channel aliases, last available station, favourites and scoped keyboard wrap', () => {
  const rows = catalog()
  assert.equal(settingsBrowseTarget('/live', 15), '/live')
  assert.equal(initialChannel(rows), rows[1])
  rows[0].last_played = 100
  rows[2].last_played = 110
  assert.equal(initialChannel(rows), rows[2])
  rows[2].lines[0].available = false
  assert.equal(initialChannel(rows), rows[0])
  assert.deepEqual(channelsIn(rows, '最近', ''), [rows[2], rows[0]])
  assert.deepEqual(channelsIn(rows, '收藏', '中央一台'), [rows[1]])
  assert.deepEqual(channelsIn(rows, '央视', 'cctv １３'), [rows[0]])
  assert.deepEqual(channelsIn(rows, '卫视', 'CCTV'), [])
  assert.equal(adjacentChannel(rows, 'b', -1), rows[2])
  assert.equal(adjacentChannel(rows, 'c', 1), rows[0])
})
test('ABR keeps 720p and 1080p preferences without rejecting a single oversized stream', () => {
  const levels = [360, 720, 1080, 2160].map(height => ({ height }))
  assert.equal(levelCeiling(levels, 'smooth'), 1)
  assert.equal(levelCeiling(levels, 'auto'), 2)
  assert.equal(levelCeiling(levels, 'hd'), -1)
  assert.equal(levelCeiling([{ height: 2160 }], 'auto'), -1)
  assert.equal(levelCeiling([{}], 'smooth'), -1)
})
test('only session-owned HLS descriptors are accepted', () => {
  const row = catalog()[1], data = describe(row.id, 'one')
  assert.ok(validSession(data, row))
  for (const change of [{ channel_id: 'b' }, { line_id: 'news' }, { session_id: '../' }, { transport: 'mp4' },
    { media_url: 'https://other.test' + data.media_url }, { media_url: data.media_url + '?query' }]) {
    assert.equal(validSession({ ...data, ...change }, row), false)
  }
})

class Video extends globalThis.EventTarget {
  videoHeight = 1080
  videoWidth = 1920
  paused = false
  src = ''
  canPlayType() { return 'probably' }
  load() {}
  pause() { this.paused = true }
  removeAttribute() { this.src = '' }
  play() { this.paused = false; return Promise.resolve() }
  fire(name) { this.dispatchEvent(new Event(name)) }
}
const flush = async () => { for (let i = 0; i < 10; i++) await Promise.resolve() }

function setup(t, create) {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const calls = [], rows = catalog(), media = new Video()
  let seq = 0
  const request = async (path, { method, body }) => {
    const data = body ? JSON.parse(body) : {}
    calls.push({ method, path, data })
    if (path === '/api/live/sessions') {
      if (create) return create(data)
      const row = rows.find(row => row.id === data.channel_id)
      const line = data.line_id || row.lines.find(l => !data.exclude_line_ids.includes(l.id)).id
      return describe(row.id, line, ++seq)
    }
    return { ok: true }
  }
  const player = useLivePlayback(shallowRef(media), { request, loadHls: async () => ({ default: null }) })
  t.after(() => player.stop())
  const tick = async ms => { t.mock.timers.tick(ms); await flush() }
  const creates = () => calls.filter(c => c.path === '/api/live/sessions').map(c => c.data)
  return { player, calls, rows, media, tick, creates }
}

test('rapid changes and late session descriptors cannot override the current station', async t => {
  let resolve
  const pending = new Promise(done => { resolve = done })
  const { player, rows, media, calls, tick, creates } = setup(t,
    data => data.channel_id === 'a' ? pending : describe('c', 'east', 2))
  player.tune(rows[1])
  await tick(120)
  player.tune(rows[0])
  player.tune(rows[2])
  await tick(120)
  resolve(describe('a', 'one', 1))
  await flush()
  assert.deepEqual(creates().map(c => c.channel_id), ['a', 'c'])
  assert.equal(media.src, describe('c', 'east', 2).media_url)
  assert.ok(calls.some(c => c.method === 'DELETE' && c.path.endsWith(describe('a', 'one', 1).session_id)))
  media.fire('playing')
  assert.equal(player.height.value, 1080)
  assert.equal(player.current.value.id, 'c')
  assert.ok(player.current.value.last_played > 0)
  player.stop()
  media.fire('error')
  await tick(10000)
  assert.equal(player.status.value, 'stopped')
  assert.equal(calls.filter(c => c.method === 'DELETE').length, 2)
})
test('startup probe, failover and bounded retries never recycle a failed alternate', async t => {
  const { player, calls, rows, tick, creates } = setup(t)
  player.tune(rows[1])
  await tick(120)
  await tick(5000)
  assert.ok(calls.some(c => c.path.endsWith('/probe')))
  assert.equal(creates().length, 1)
  await tick(3000)
  await tick(8000)
  await tick(8000)
  assert.deepEqual(creates().map(c => c.exclude_line_ids), [[], ['one'], ['one', 'two']])
  assert.equal(player.status.value, 'error')
  assert.equal(calls.filter(c => c.data.event === 'playing').length, 0)
})
test('two short stalls trigger failover and a stable minute resets the retry budget', async t => {
  const { player, calls, rows, media, tick, creates } = setup(t)
  player.tune(rows[1])
  await tick(120)
  for (let i = 0; i < 2; i++) {
    media.fire('playing')
    media.fire('waiting')
    await tick(2100)
  }
  assert.equal(calls.filter(c => c.data.event === 'stall').length, 2)
  assert.equal(calls.filter(c => c.data.event === 'playing').length, 1)
  assert.equal(player.line.value, 'two')
  media.fire('playing')
  await tick(60000)
  media.fire('waiting')
  await tick(5000)
  assert.deepEqual(creates().at(-1).exclude_line_ids, ['two'])
  assert.equal(player.line.value, 'one')
})
test('blocked autoplay pauses timeouts until a user gesture', async t => {
  const { player, rows, media, tick, creates } = setup(t)
  media.play = async () => { throw Object.assign(new Error('blocked'), { name: 'NotAllowedError' }) }
  player.tune(rows[0])
  await tick(120)
  await tick(9000)
  assert.equal(creates().length, 1)
  assert.equal(player.status.value, 'gesture')
  delete media.play
  player.resume()
  media.fire('playing')
  assert.equal(player.status.value, 'playing')
})

test('a failed single line reconnects once, then leaves an explicit retry to the viewer', async t => {
  const { player, media, rows, tick, creates } = setup(t)
  player.tune(rows[0])
  await tick(120)
  media.fire('error')
  assert.equal(player.status.value, 'reconnecting')
  await tick(700)
  assert.deepEqual(creates().map(request => request.line_id), [null, 'news'])
  media.fire('error')
  await tick(10000)
  assert.equal(player.status.value, 'error')
  assert.equal(creates().length, 2)
})
test('invalid upstream URLs never reach the media element, and the issued session is released', async t => {
  const { player, media, rows, tick, calls } = setup(t, data => ({
    ...describe(data.channel_id, 'one'), media_url: 'https://broadcast.test/playlist.m3u8',
  }))
  player.tune(rows[1])
  await tick(120)
  assert.equal(player.status.value, 'error')
  assert.equal(media.src, '')
  assert.equal(calls.at(-1).method, 'DELETE')
})
test('no automatic retries when access is denied', async t => {
  const { player, rows, tick, creates } = setup(t, () => {
    throw Object.assign(new Error('观看身份已变化'), { status: 403 })
  })
  player.tune(rows[1])
  await tick(120)
  await tick(20000)
  assert.equal(creates().length, 1)
  assert.equal(player.error.value, '观看身份已变化')
})
