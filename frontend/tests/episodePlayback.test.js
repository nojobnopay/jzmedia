import test from 'node:test'
import assert from 'node:assert/strict'
import { effectScope, ref } from 'vue'
import { followingPlayback, useEpisodeAutoplay } from '../src/episodePlayback.js'
import { viewing } from '../src/viewing.js'
import { deferred } from './helpers/renderHarness.js'

test('chained playback advances from the playing item and preserves version across seasons',async()=>{
 const requested=[]
 const api=async path=>{requested.push(path);return {next:path.endsWith('/1/next')?{id:2,season:1,episode:3,version:2}:{id:3,season:2,episode:1,version:2}}}
 const second=await followingPlayback({kind:'episode',id:1},'剧',api)
 const third=await followingPlayback(second,'剧',api)
 assert.equal(second.kind,'episode');assert.equal(third.id,3)
 assert.match(third.label,/S02E01.*V2/)
 assert.deepEqual(requested,['/api/tv/episodes/1/next','/api/tv/episodes/2/next'])
 assert.equal(await followingPlayback(third,'剧',async()=>({next:null})),null)
 assert.equal(await followingPlayback({kind:'extra',id:1},'剧',api),null)
})

test('automatic playback carries the complete file range and derived title across versions', async () => {
  const result = await followingPlayback({ kind: 'episode', id: 1 }, '剧', async () => ({
    next: { id: 2, season: 1, episode: 3, episode_end: 4, version: 2, title: '第 3 集', display_title: '第3-4集' },
  }))
  assert.equal(result.label, '剧 S01E03-E04 · 第3-4集（V2）')
  const fallback = await followingPlayback(result, '剧', async () => ({
    next: { id: 3, season: 1, episode: 5, episode_end: 6, title: '旧服务端正式集名' },
  }))
  assert.equal(fallback.label, '剧 S01E05-E06 · 旧服务端正式集名')
})

test('a next episode marked missing by the scanner stops autoplay even without an exists field', async () => {
  let notice = ''
  const next = await followingPlayback({ kind: 'episode', id: 1 }, '剧', async () => ({
    next: { id: 2, season: 1, episode: 2, missing: 1 },
  }), label => { notice = label })
  assert.equal(next, null)
  assert.match(notice, /S01E02/)
})

test('local autoplay defaults on and keeps separate settings for each viewing mode and online sources', async t => {
  const saved = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  const values = new Map([['jzmedia.online.autoplay.normal', 'false']])
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: key => values.get(key), setItem: (key, value) => values.set(key, value),
  } })
  const scope = effectScope()
  t.after(() => {
    scope.stop()
    viewing.mode = 'normal'
    if (saved) Object.defineProperty(globalThis, 'localStorage', saved)
    else delete globalThis.localStorage
  })
  const requests = []
  const current = ref({ id: 44 })
  const create = () => scope.run(() => useEpisodeAutoplay(current, ref('season'), async path => {
    requests.push(path)
    return { next: { id: 45, season: 2, episode: 1, version: 2 } }
  }))
  const playback = create()
  assert.equal(playback.autoplay.value, true)
  playback.setAutoplay(false)
  assert.equal(create().autoplay.value, false, 'applies to another local entry point')
  await playback.onEnded('测试剧')
  assert.deepEqual(requests, [])
  assert.equal(current.value, null)
  viewing.mode = 'private'
  assert.equal(playback.autoplay.value, true)
  current.value = { id: 44 }
  await playback.onEnded('测试剧')
  assert.equal(current.value.id, 45)
  assert.deepEqual(requests, ['/api/tv/episodes/44/next'])
  viewing.mode = 'children'
  playback.setAutoplay(false)
  viewing.mode = 'private'
  assert.equal(playback.autoplay.value, true)
  viewing.mode = 'normal'
  assert.equal(playback.autoplay.value, false)
  playback.setAutoplay(true)
  assert.equal(values.get('jzmedia.online.autoplay.normal'), 'false')
  assert.equal(values.get('jzmedia.local.autoplay.children'), 'false')
})

test('a late next episode cannot restart playback after cancellation, close, change of context or unmount', async () => {
  for (const action of ['disable', 'close', 'move', 'version', 'unmount']) {
    const scope = effectScope()
    const response = deferred()
    const current = ref({ id: 1 }), route = ref('a')
    let reads = 0
    const playback = scope.run(() => useEpisodeAutoplay(current, route, () => { reads++; return response.promise }))
    const end = playback.onEnded('测试剧')
    await playback.onEnded('测试剧')
    assert.equal(reads, 1)
    if (action === 'disable') { playback.setAutoplay(false); playback.setAutoplay(true) }
    if (action === 'close') current.value = null
    if (action === 'move') route.value = 'b'
    if (action === 'version') current.value = { id: 7 }
    if (action === 'unmount') scope.stop()
    response.resolve({ next: { id: 2, season: 1, episode: 2 } })
    await end
    assert.equal(current.value?.id, ({ version: 7, move: 1, unmount: 1 })[action], action)
    assert.equal(playback.notice.value, '')
    scope.stop()
  }
})
