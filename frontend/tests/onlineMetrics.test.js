import test from 'node:test'
import assert from 'node:assert/strict'
import * as Vue from 'vue'
import { loadSfc } from './helpers/loadSfc.js'
import { renderHarness, flush, nodeText } from './helpers/renderHarness.js'
import * as catalog from '../src/onlineCatalog.js'
import { onlineMetrics } from '../src/onlineMetrics.js'

test('online metrics preserve exact source counts, label the score origin and respect the display range', () => {
  const both = onlineMetrics({ douban_score: 8.25, source_score: 6, weekly_clicks: 1000, total_clicks: 999999999999 })
  assert.equal(both.source, 'douban')
  assert.equal(both.description, '片源提供，豆瓣 8.3，周点击 1,000，总点击 999,999,999,999')
  assert.equal(onlineMetrics({ douban_score: 0, source_score: 10 }).label, '站评 10.0')
  assert.equal(onlineMetrics({ source_score: 0.01 }).label, '站评 <0.1')
  assert.equal(onlineMetrics({ weekly_clicks: 1 }).weekly, '周点击 1')
  assert.equal(onlineMetrics({ weekly_clicks: 200, total_clicks: 10 }).description, '片源提供，总点击 10')
})

test('missing or malformed metrics do not produce badges, zero values or accessible placeholders', () => {
  const missing = onlineMetrics({})
  assert.equal(missing.description, undefined)
  for (const value of [undefined, null, false, true, '7', {}, [1], 0, -1, Infinity, NaN]) {
    assert.deepEqual(onlineMetrics({ douban_score: value, source_score: value, weekly_clicks: value, total_clicks: value }), missing)
  }
  assert.deepEqual(onlineMetrics({ douban_score: 11, source_score: 10.01, weekly_clicks: 1.5, total_clicks: 1e12 }), missing)
})

test('recommendation reasons are hidden only if the corresponding metric is displayed', () => {
  const values = { douban_score: 8.3, weekly_clicks: 12, total_clicks: 120 }
  for (const reason_label of ['片源周点击靠前', '片源总点击靠前', '片源标注豆瓣 8.3']) {
    assert.equal(onlineMetrics({ ...values, reason_label }).reason, '')
    assert.equal(onlineMetrics({ reason_label }).reason, reason_label)
  }
  for (const reason_label of ['相似题材 · 悬疑', 'TMDB 周榜第 7 名']) {
    assert.equal(onlineMetrics({ ...values, reason_label }).reason, reason_label)
  }
})

test('unified search describes ratings and clicks only on the selected online source', async t => {
  const source = { id: 'src_' + '1'.repeat(32), name: '样例来源' }
  const item = { title: '样片', kind: 'movie', source_score: 7.3, total_clicks: 34567 }
  const library = { id: 1, name: '本地' }
  const stub = { default: { render: () => null } }
  const component = await loadSfc(new URL('../src/views/UnifiedSearch.vue', import.meta.url), {
    vue: { ...Vue, vModelSelect: {} },
    'vue-router': { useRoute: () => ({ query: { q: '样片', source: source.id } }), useRouter: () => ({}) },
    '../api.js': { api: async () => ({ items: [{ ...item, id: 2 }] }), posterUrl: () => '' },
    '../libraries.js': { listMediaLibs: () => [library], currentLib: () => library, loadLibs: async () => {}, onLibChange() {} },
    '../viewing.js': { viewing: { ready: true }, isChildren: Vue.ref(false), registerViewingPlaybackCleanup: () => () => {} },
    '../onlineCatalog.js': { ...catalog, createOnlineCatalogClient: () => ({
      async sources() { return { enabled: true, items: [source] } },
      async search() { return { source, items: [{ ...item, external_id: 'sample' }], page_count: 1 } },
      cancel() {}, close() {},
    }) },
    '../components/BrowseToolbar.vue': stub,
    '../components/WallPoster.vue': stub,
  })
  const previous = globalThis.window
  globalThis.window = new globalThis.EventTarget()
  let ui
  t.after(() => { ui?.app.unmount(); if (previous === undefined) delete globalThis.window; else globalThis.window = previous })
  ui = renderHarness(component)
  await flush()
  const group = id => nodeText(ui.find(node => node.props['data-unified-results'] === id))
  assert.match(group('local'), /样片/)
  assert.doesNotMatch(group('local'), /站评|点击/)
  assert.match(group('online'), /站评 7\.3.*总点击 34,567/)
  assert.doesNotMatch(group('online'), /暂无海报/)
  assert.ok(ui.find(node => node.props['aria-label'] === '样片，暂无海报'))
  const links = ui.all().filter(node => node.type === 'a')
  assert.deepEqual(links.map(link => link.props['aria-description']), [undefined, '片源提供，站评 7.3，总点击 34,567'])
})
