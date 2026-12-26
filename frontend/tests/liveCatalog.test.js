import test from 'node:test'
import assert from 'node:assert/strict'
import * as Vue from 'vue'
import { initialChannel, pagesIn } from '../src/livePlayback.js'
import { guidePages, lineCounts, lineResult, missingCctv, summaryText, useLiveCatalog } from '../src/liveCatalog.js'
import { loadSfc } from './helpers/loadSfc.js'
import { deferred, flush, nodeText, renderHarness } from './helpers/renderHarness.js'

const line = state => ({ id: state, name: '线路', available: state === 'ready', state, reason: state === 'failed' ? '连接超时' : '' })
const channel = (id, state) => ({ id, name: '测试一台', aliases: [], lines: [line(state)] })
const feed = (channels, summary = lineCounts(channels)) => ({ enabled: true, channels, summary })
test('only administrator-managed public web pages can extend the bundled guide', async () => {
  const page = { name: '新闻台', url: 'https://tv.example.com/live?channel=2', custom: true }
  const bad = ['http://tv.example.com/', 'https://user:pass@tv.example.com/', 'javascript:alert(1)',
    'https://10.0.0.1/', 'https://2130706433/', 'https://home.lan/', 'https://localhost/',
    'https://tv.example.com:8080/', 'https://tv.example.com/#t', 'https://tv.example.com/%5c',
    'https://tv.example.com/stream.M3U8', 'https://tv.example.com/?%74oken=x']
  const pages = [page, { ...page, url: 'https://other.example.com/', custom: 'true' }, ...bad.map(url => ({ ...page, url }))]
  const catalog = useLiveCatalog({ request: async () => ({ ...feed([]), official_pages: pages }) })
  await catalog.refresh()
  assert.deepEqual(catalog.pages.value, [{ name: page.name, url: page.url, host: 'tv.example.com', aliases: [] }])
})

test('official guide only accepts public viewing pages, never streams, credentials or redirects', async () => {
  const linan = { name: '临安综合', url: 'https://web.guangdianyun.tv/tv/2747?uin=3568', aliases: ['杭州临安综合'] }
  const main = { name: '杭州综合', url: 'https://tv.hoolo.tv/', aliases: ['HTV-1'] }
  const other = ['xhmz/', 'hzsh/', 'utv/', 'hzse/'].map(path => ({ name: path, url: main.url + path }))
  const suzhou = [1, 2, 3, 4].map(number => ({ name: '苏州' + number, url: `https://www.csztv.com/zhibo${number}.shtml`, custom: false }))
  const bad = ['http://tv.hoolo.tv/', main.url + '?next=other', linan.url + '&auth_key=test',
    suzhou[0].url + '?next=other', 'https://www.csztv.com/zhibo5.shtml', 'https://www.csztv.com/zhibo4.m3u8',
    'https://csztv.com/zhibo1.shtml', 'http://www.csztv.com/zhibo1.shtml', 'https://www.csztv.com.other.test/zhibo1.shtml',
    'https://tv.hoolo.tv@other.test/', 'https://tv.hoolo.tv.other.test/', 'javascript:alert(1)']
  const listing = { ...feed([]), official_pages: [null, linan, main, linan, ...other, ...suzhou, ...bad.map(url => ({ ...main, url }))] }
  const catalog = useLiveCatalog({ request: async () => listing })
  await catalog.refresh()
  const pages = catalog.pages.value
  assert.deepEqual(pages.map(row => row.url), [linan, main, ...other, ...suzhou].map(row => row.url))
  assert.deepEqual(pagesIn(pages, '全部', '杭州'), [linan, main])
  assert.deepEqual(pagesIn(pages, '地方台', '临安'), [linan])
  assert.deepEqual(pagesIn(pages, '官网直播', 'htv 1'), [main])
  for (const group of ['最近', '收藏', '央视', '卫视']) assert.deepEqual(pagesIn(pages, group, ''), [])
  assert.equal(initialChannel(catalog.channels.value), undefined)
  assert.deepEqual(catalog.summary.value, lineCounts([]))
  catalog.clear()
  assert.deepEqual(catalog.pages.value, [])
  listing.enabled = false
  await catalog.refresh()
  assert.deepEqual(catalog.pages.value, [])
  listing.enabled = true
  delete listing.official_pages
  await catalog.refresh()
  assert.deepEqual(catalog.pages.value, [])
})

test('pending and failed lines are manual only and never hide external CCTV options', () => {
  const channels = [channel('cctv_1', 'pending'), channel('cctv_13', 'failed')]
  assert.equal(initialChannel(channels), undefined)
  assert.equal(summaryText(lineCounts(channels)), '已通过 0 · 检测中 1 · 未通过 1')
  assert.equal(lineResult(channels[1].lines[0]), '未通过 · 连接超时')
  assert.equal(missingCctv(channels).length, 2)
  const pages = guidePages(channels, [])
  assert.deepEqual(pagesIn(pages, '央视', '中央一台'), [pages[0]])
  assert.deepEqual(pagesIn(pages, '地方台', ''), [])
  assert.deepEqual(pagesIn(pages, '官网直播', '央视'), pages)
  assert.deepEqual(guidePages(channels, [pages[0]]), pages)
  channels[0].lines.push(line('ready'))
  assert.deepEqual(missingCctv(channels).map(item => item.href), ['https://tv.cctv.com/live/cctv13/index.shtml'])
  assert.equal(initialChannel(channels), channels[0])
})
test('poll pending results without overlapping requests, stop after checks and ignore late data', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const pending = deferred(), late = deferred()
  const results = [feed([], { ready: 0, pending: 1, failed: 0 }), pending.promise, late.promise]
  const paths = [], updates = []
  const catalog = useLiveCatalog({
    request: async path => { paths.push(path); return results.shift() },
    onUpdate: automatic => updates.push(automatic),
  })
  await catalog.refresh()
  t.mock.timers.tick(15000)
  assert.deepEqual(paths, ['/api/live/channels', '/api/live/channels'])
  assert.equal(catalog.loading.value, false)
  pending.resolve(feed([channel('one', 'ready')]))
  await flush()
  assert.equal(catalog.channels.value[0].id, 'one')
  t.mock.timers.tick(15000)
  assert.equal(paths.length, 2)
  const previous = catalog.refresh(true)
  catalog.clear()
  late.resolve(feed([channel('old', 'ready')]))
  await previous
  assert.equal(paths.at(-1), '/api/live/channels?include_unavailable=true')
  assert.deepEqual(catalog.channels.value, [])
  assert.deepEqual(updates, [false, true])
})
test('poll ready lines throughout rechecks and stop as soon as they finish', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let count = 0, rechecking = true
  const catalog = useLiveCatalog({ request: async () => {
    count++
    return { ...feed([channel('one', rechecking ? 'ready' : 'failed')]), rechecking }
  } })
  await catalog.afterProbe()
  for (let i = 0; i < 21; i++) { t.mock.timers.tick(5000); await flush() }
  assert.equal(count, 22)
  assert.equal(catalog.summary.value.pending, 0)
  rechecking = false
  t.mock.timers.tick(5000); await flush()
  assert.equal(catalog.summary.value.failed, 1)
  t.mock.timers.tick(10000); await flush()
  assert.equal(count, 23)
  await catalog.afterProbe()
  t.mock.timers.tick(10000); await flush()
  assert.equal(count, 24)
})
test('refresh failure preserves prior list and filters, older servers have bounded probe polling', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let count = 0
  const catalog = useLiveCatalog({ request: async () => {
    if (++count === 2) throw new Error('刷新失败')
    return feed([channel('one', count > 15 ? 'failed' : 'ready')])
  } })
  await catalog.refresh()
  await catalog.refresh(true)
  assert.equal(catalog.showAll.value, false)
  assert.equal(catalog.channels.value[0].id, 'one')
  assert.equal(catalog.error.value, '刷新失败')
  await catalog.afterProbe()
  for (let i = 0; i < 20; i++) { t.mock.timers.tick(5000); await flush() }
  assert.equal(catalog.summary.value.failed, 1)
  assert.equal(count, 21)
  assert.equal(catalog.error.value, '')
})
test('comparison needs an explicit profile and cannot change the saved live network', async t => {
  const calls = []
  const api = async (path, opts) => {
    calls.push({ path, body: opts.body && JSON.parse(opts.body), method: opts.method })
    if (path.endsWith('/compare')) return { direct: { ok: false, ms: 4000, reason: '直连超时' }, proxy: { ok: true, ms: 82, reason: '分片可用' } }
    return { mode: 'inherit', profile_id: null, effective: 'direct', profiles: [{ id: 'profile', name: '共享代理' }] }
  }
  const component = await loadSfc(new URL('../src/components/LiveChecks.vue', import.meta.url), {
    vue: { ...Vue, vModelText: {}, vModelSelect: {} },
    '../api.js': { api },
    './JzDialog.vue': { default: { setup: (_, { slots }) => () => Vue.h('section', [...slots.default(), ...slots.footer()]) } },
  })
  const ui = renderHarness(component, feed([channel('cctv_1', 'failed')]))
  t.after(() => ui.app.unmount())
  const button = name => ui.find(node => node.type === 'button' && nodeText(node) === name)
  await flush()
  assert.match(ui.text(), /未通过 · 连接超时/)
  button('对照测试').props.onClick()
  await flush()
  assert.ok(button('开始测试').props.disabled)
  ui.find(node => node.props.id === 'live-test-profile').props['onUpdate:modelValue']('profile')
  await flush()
  button('开始测试').props.onClick()
  await flush()
  assert.match(ui.text(), /直连超时/)
  assert.match(ui.text(), /分片可用/)
  assert.equal(calls.length, 2)
  assert.deepEqual(calls[1], { path: '/api/live/network/compare', method: 'POST',
    body: { channel_id: 'cctv_1', line_id: 'failed', profile_id: 'profile' } })
})
