import test from 'node:test'
import assert from 'node:assert/strict'
import * as Vue from 'vue'
import { loadSfc } from './helpers/loadSfc.js'
import { renderHarness, flush, deferred, nodeText } from './helpers/renderHarness.js'
import * as catalog from '../src/onlineCatalog.js'
import * as playback from '../src/onlinePlayback.js'
import * as relatedCatalog from '../src/onlineRelated.js'
import * as state from '../src/onlineState.js'
import * as cache from '../src/onlineCache.js'
import { clearOnlineBrowse, onlineBrowseMemory, onlineBrowseScope } from '../src/onlineBrowse.js'
import { assistantPage } from '../src/assistantPage.js'

const SOURCE_A = 'src_' + '1'.repeat(32), SOURCE_B = 'src_' + '2'.repeat(32)
const sources = { enabled: true, items: [{ id: SOURCE_A, name: '来源 A', provider: 'maccms' }, { id: SOURCE_B, name: '来源 B', provider: 'maccms' }] }
const rows = { items: [{ external_id: 'movie-1', title: '合成电影', kind: 'movie', year: '2026' }], page: 1, page_count: 1, total: 1 }
const showVisibility = (element, binding) => { element.props['data-test-visible'] = !!binding.value }
const vue = { ...Vue, vModelText: {}, vModelSelect: {}, vModelCheckbox: {}, vShow: { beforeMount: showVisibility, updated: showVisibility } }
const SCOPE = 'a'.repeat(64)
const CACHE_ITEMS = '/api/online/cache/items?include_storage=false'
const CACHE_STORAGE = { used_bytes: 1024, available_bytes: 1024 ** 3, min_free_bytes: 1024 ** 2, ok: true }
async function setup(t, request, { playbackClient, stateRequest, relatedRequest, hostRequest, cacheRequest = async () => { throw { status: 404 } }, refreshRequest = request, autoplay = false, routeQuery = {}, session = {} } = {}) {
  const cleanups = new Set()
  const viewingSession = Vue.reactive({ mode: 'normal', generation: 1, revision: 0, locallyLocked: false, suspended: false, ...session })
  const players = [], writers = [], preferences = [], navigations = []
  const routeState = Vue.reactive({ path: '/online', query: { ...routeQuery } })
  const navigate = async target => { navigations.push(target); routeState.query = { ...target.query }; await Vue.nextTick() }
  const stateRead = stateRequest || (async path => path.includes('/library?')
    ? { items: [], total: 0, limit: 20, offset: 0, scope_token: SCOPE }
    : { item_id: path.split('/').at(-1).split('?')[0], favorite: false, last_progress: null, selected_progress: null, available: true, scope_token: SCOPE })
  const dialogStub = { default: { props: ['title', 'size', 'busy', 'focusActive'], emits: ['close'],
    setup: (_props, { slots, attrs }) => () => Vue.h('section', { ...attrs, 'data-stub-category-dialog': true },
      [...(slots.default?.() || []), ...(slots.footer?.() || [])]) } }
  const component = await loadSfc(new URL('../src/views/Online.vue', import.meta.url), {
    vue,
    'vue-router': { useRoute: () => routeState, useRouter: () => ({ replace: navigate, push: navigate }) },
    '../api.js': { api: hostRequest || (async () => { throw { code: 'provider_timeout' } }) },
    '../onlinePlayback.js': { ...playback, createOnlinePlaybackClient: () => playbackClient || playback.createOnlinePlaybackClient() },
    '../onlineCache.js': { ...cache, createOnlineCacheClient: options => cache.createOnlineCacheClient({ ...options,
      request: async (path, init) => path === '/api/online/cache/storage' ? CACHE_STORAGE : cacheRequest(path, init) }) },
    '../onlineCatalog.js': { ...catalog, createOnlineCatalogClient: () => catalog.createOnlineCatalogClient({ request }),
      createOnlineRefreshClient: () => catalog.createOnlineRefreshClient({ request: refreshRequest }),
      createOnlineHealthClient: () => ({ read: async () => null, cancel() {}, close() {} }) },
    '../onlineRelated.js': { ...relatedCatalog, createOnlineRelatedClient: () => relatedCatalog.createOnlineRelatedClient({ delay: 0,
      request: relatedRequest || (async path => ({ source: { id: SOURCE_A }, external_id: new URL(path, 'https://jzmedia.invalid').searchParams.get('external_id'), status: 'unsupported' })) }) },
    '../onlineState.js': { ...state, createOnlineStateClient: () => state.createOnlineStateClient({ request: stateRead }),
      loadOnlineAutoplay: () => autoplay, saveOnlineAutoplay: value => preferences.push(value),
      createOnlineProgressWriter: options => { const writer = { options, snapshots: [], sessions: [], closes: 0, session(value) { this.sessions.push(value) }, update(value) { this.snapshots.push(value) }, async close() { this.closes++ } }; writers.push(writer); return writer } },
    '../viewing.js': { isChildren: Vue.ref(false), viewing: viewingSession, refreshViewing: async () => viewingSession,
      ensureManagement: async () => { viewingSession.management_unlocked = true; return true }, registerViewingPlaybackCleanup: callback => { cleanups.add(callback); return () => cleanups.delete(callback) } },
    // Overflow measurement belongs to the real-browser check; this host has no layout engine.
    '../components/MediaOverview.vue': { default: { props: ['text', 'lines'],
      setup: props => () => Vue.h('p', { 'data-stub-overview': true }, props.text) } },
    '../components/JzDialog.vue': dialogStub,
    './JzDialog.vue': dialogStub,
    './ActionMenu.vue': { default: { setup: (_props, { slots }) => () => Vue.h('div', slots.default?.()) } },
    '../components/OnlinePlayerModal.vue': { default: { props: ['onlineIdentity', 'initialPosition', 'prepareSession', 'cacheOnly', 'switchSource', 'preparedPlayback'], setup: props => {
      const listeners = Vue.getCurrentInstance().vnode.props
      const player = { props, fail: (code, cached) => listeners.onFailure(code, cached), ended: identity => listeners.onEnded(identity || props.onlineIdentity),
        progress: value => listeners.onProgress(value), close: () => listeners.onClose(), session: value => props.prepareSession(value) }
      players.push(player)
      return () => Vue.h('div', { 'data-stub-player': true })
    } } },
  })
  const ui = renderHarness(component)
  const unmount = ui.app.unmount.bind(ui.app)
  let mounted = true
  ui.app.unmount = () => { if (mounted) { mounted = false; unmount() } }
  t.after(() => ui.app.unmount())
  t.after(clearOnlineBrowse)
  await flush()
  return { ui, cleanup: () => Promise.all([...cleanups].map(cleanup => cleanup())), players, writers, preferences, navigations, viewing: viewingSession, route: routeState }
}
function search(ui, query) {
  ui.find(node => node.props.id === 'online-query').props.onInput({ target: { value: query } })
  ui.find(node => node.props['data-online-search'] !== undefined).props.onSubmit({ preventDefault() {} })
}

const hierarchy = [{ id: '20', name: '电影片' }, { id: '21', parent_id: '20', name: '动作片' },
  { id: '58', name: '短剧大全' }, { id: '71', parent_id: '58', name: '都市脑洞' },
  { id: '72', parent_id: '58', name: '古装仙侠' }]
function taxonomySources(yearFilter = true) {
  return { enabled: true, scope_token: SCOPE,
    items: [{ ...sources.items[0], configuration_token: 'b'.repeat(64), capabilities: { browse: true, year_filter: yearFilter } }] }
}
function categoryRows(path) {
  const params = new URL(path, 'https://jzmedia.invalid').searchParams
  return { ...rows, page: Number(params.get('page') || 1), page_count: 2, total: 40, categories: hierarchy }
}

test('results jump directly to a page and empty filters can be cleared without dropping a draft', async t => {
  const calls = []
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return taxonomySources()
    calls.push(path)
    const value = categoryRows(path)
    return path.includes('year=2025') ? { ...value, total: 0, items: [], page_count: 1 } : value
  })
  const control = key => ui.find(node => node.props['data-online-' + key] !== undefined)
  control('page-jump').props.onChange({ target: { value: '2' } }); await flush()
  assert.equal(new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams.get('page'), '2')
  control('year').props.onChange({ target: { value: '2025' } }); await flush()
  const field = () => ui.find(node => node.props.id === 'online-query')
  field().props.onInput({ target: { value: '未提交' } })
  control('empty-reset').props.onClick(); await flush()
  assert.equal(control('empty-reset'), undefined)
  assert.ok(control('page-jump'))
  assert.equal(control('year').props.value, '')
  assert.equal(field().props.value, '未提交')
})

test('a failed new year cannot paginate using a previous year count until retry succeeds', async t => {
  let failing = true
  const calls = []
  const { ui } = await setup(t, async path => {
    calls.push(path)
    if (path.endsWith('/sources')) return taxonomySources()
    const params = new URL(path, 'https://jzmedia.invalid').searchParams
    if (params.get('year') === '2025' && failing) throw { code: 'provider_timeout' }
    return { ...categoryRows(path), items: [{ ...rows.items[0], year: params.get('year') || '2026' }] }
  })
  const year = () => ui.find(node => node.props['data-online-year'] !== undefined)
  const next = () => ui.find(node => node.type === 'button' && nodeText(node) === '下一页')
  year().props.onChange({ target: { value: '2026' } }); await flush()
  assert.equal(next().props.disabled, false)
  year().props.onChange({ target: { value: '2025' } }); await flush()
  assert.ok(ui.text().includes('以下仍为上次结果'))
  assert.ok(ui.text().includes('2026 年'))
  assert.equal(next().props.disabled, true)
  failing = false
  ui.find(node => node.type === 'button' && nodeText(node) === '重试').props.onClick(); await flush()
  assert.equal(new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams.get('year'), '2025')
  assert.equal(next().props.disabled, false)
})

test('channels choose a concrete child, remember it and keep native parent queries explicit', async t => {
  const calls = []
  const { ui } = await setup(t, async path => { calls.push(path); return path.endsWith('/sources') ? taxonomySources() : categoryRows(path) })
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  assert.equal(new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams.get('category_id'), '71')
  ui.find(node => node.props['data-online-category'] === '72').props.onClick(); await flush()
  ui.find(node => node.props['data-online-channel'] === '20').props.onClick(); await flush()
  assert.equal(new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams.get('category_id'), '21')
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-category'] === '72').props['aria-pressed'], true)
  ui.find(node => node.props['data-online-category'] === '58').props.onClick(); await flush()
  assert.equal(new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams.get('category_id'), '58')
  assert.ok(ui.all().some(node => node.type === 'h2' && nodeText(node).includes('短剧大全综合条目')))
  assert.equal(ui.text().includes('全部短剧'), false)
})

test('movie selection, year changes, pagination and keyword results keep a temporarily omitted taxonomy', async t => {
  let browsing = 0
  const calls = []
  const { ui } = await setup(t, async path => {
    calls.push(path)
    if (path.endsWith('/sources')) return taxonomySources()
    if (path.includes('/search?')) return { ...rows, page_count: 2 }
    const result = categoryRows(path)
    return ++browsing === 1 ? result : { ...result, categories: browsing === 2 ? [] : undefined }
  })
  ui.find(node => node.props['data-online-channel'] === '20').props.onClick(); await flush()
  assert.equal(new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams.get('category_id'), '21')
  assert.equal(ui.find(node => node.props['data-online-category'] === '21').props['aria-pressed'], true)
  assert.ok(ui.find(node => node.props['data-online-channel'] === '58'))
  ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value: '2025' } }); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  assert.equal(new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams.get('year'), '2025')
  assert.equal(new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams.get('page'), '2')
  assert.ok(ui.find(node => node.props['data-online-category'] === '21'))
  ui.find(node => node.props['data-online-categories-open'] !== undefined).props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['data-online-categories-dialog'] !== undefined))
  assert.ok(ui.all().some(node => node.props['data-online-category'] === '72'))
  // Close the category panel without changing the current category before search.
  ui.all().filter(node => node.props['data-online-category'] === '21').at(-1).props.onClick(); await flush()
  ui.find(node => node.props['data-online-filters-apply'] !== undefined).props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-categories-dialog'] !== undefined), undefined)
  search(ui, '合成电影'); await flush()
  assert.ok(ui.find(node => node.props['data-online-channel'] === '20'))
  assert.ok(ui.find(node => node.props['data-online-categories-open'] !== undefined))
})

test('warm route reentry keeps categories captured before an empty filtered response', async t => {
  const catalogue = { ...taxonomySources(), scope_token: SCOPE }
  let reads = 0
  const first = await setup(t, async path => {
    if (path.endsWith('/sources')) return catalogue
    const response = categoryRows(path)
    return ++reads === 1 ? response : { ...response, categories: [] }
  })
  first.ui.find(node => node.props['data-online-channel'] === '20').props.onClick(); await flush()
  first.ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  first.ui.app.unmount()
  const calls = []
  const next = await setup(t, async path => { calls.push(path); return catalogue })
  assert.equal(calls.length, 1, 'a warm route reentry only verifies sources')
  assert.ok(next.ui.find(node => node.props['data-online-channel'] === '20'))
  assert.equal(next.ui.find(node => node.props['data-online-category'] === '21').props['aria-pressed'], true)
  assert.ok(next.ui.text().includes('第 2 / 2 页'))
})

test('expired poster rows retain verified navigation taxonomy when the fresh response omits it', async t => {
  const catalogue = { ...taxonomySources(), scope_token: SCOPE }
  onlineBrowseMemory.save({ scope: onlineBrowseScope(SCOPE, { mode: 'normal', generation: 1, revision: 0 }),
    source: catalogue.items[0], categoryId: '21', channelId: '20', channelSelections: { '20': '21' }, year: '2025',
    response: { ...rows, categories: hierarchy, items: [{ ...rows.items[0], title: '过期海报页' }] }, loadedAt: Date.now() - 30 * 60 * 1000 - 1 })
  const pending = deferred()
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? catalogue : pending.promise)
  assert.ok(ui.find(node => node.props['data-online-channel'] === '20'))
  assert.ok(ui.find(node => node.props['data-online-category'] === '21'))
  assert.equal(ui.text().includes('过期海报页'), false)
  pending.resolve({ ...rows, categories: [], items: [{ ...rows.items[0], title: '本次新海报' }] }); await flush()
  assert.ok(ui.text().includes('本次新海报'))
  assert.ok(ui.find(node => node.props['data-online-category'] === '21'))
  assert.equal(ui.find(node => node.props['data-online-year'] !== undefined).props.value, '2025')
})

test('a newer nonempty tree removes old category controls even when returning to an older cached page', async t => {
  const catalogue = { ...taxonomySources(), scope_token: SCOPE }
  const updated = hierarchy.filter(category => category.id !== '21').concat({ id: '22', parent_id: '20', name: '科幻片' })
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return catalogue
    const result = categoryRows(path)
    return { ...result, categories: result.page === 2 ? updated : hierarchy }
  })
  ui.find(node => node.props['data-online-channel'] === '20').props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-category'] === '21'), undefined)
  assert.ok(ui.find(node => node.props['data-online-category'] === '22'))
  ui.find(node => node.type === 'button' && nodeText(node) === '上一页').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-category'] === '21'), undefined)
  assert.ok(ui.find(node => node.props['data-online-category'] === '22'))
})

test('changing source or protection revision cannot retain the prior source taxonomy', async t => {
  const first = taxonomySources()
  const catalogue = { ...first, items: [first.items[0], { ...first.items[0], id: SOURCE_B,
    name: '另一来源', configuration_token: 'c'.repeat(64) }] }
  let available = true
  const { ui, viewing } = await setup(t, async path => {
    if (path.endsWith('/sources')) return catalogue
    const result = categoryRows(path)
    const id = new URL(path, 'https://jzmedia.invalid').searchParams.get('source_id')
    return available && id === SOURCE_A ? result : { ...result, categories: [] }
  })
  assert.ok(ui.find(node => node.props['data-online-channel'] === '20'))
  const source = ui.find(node => node.props['data-online-source'] !== undefined)
  ui.find(node => node.props['data-online-categories-open'] !== undefined).props.onClick(); await flush()
  ui.find(node => node.props['data-online-category'] === '72').props.onClick()
  ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value: '2025' } }); await flush()
  source.props['onUpdate:modelValue'](SOURCE_B); source.props.onChange(); await flush()
  assert.equal(ui.find(node => node.props['data-online-categories-dialog'] !== undefined), undefined)
  assert.equal(ui.find(node => node.props['data-online-year'] !== undefined).props.value, '')
  assert.equal(ui.find(node => node.props['data-online-channel'] === '20'), undefined)
  source.props['onUpdate:modelValue'](SOURCE_A); source.props.onChange(); await flush()
  assert.ok(ui.find(node => node.props['data-online-channel'] === '20'))
  assert.equal(ui.find(node => node.props['data-online-category-current'] !== undefined), undefined)
  assert.equal(ui.find(node => node.props['data-online-year'] !== undefined).props.value, '')
  available = false; viewing.revision++; await flush()
  assert.equal(ui.find(node => node.props['data-online-channel'] === '20'), undefined)
  assert.ok(ui.find(node => node.props['data-online-year'] !== undefined), 'the fresh source still independently supports year filtering')
})

test('verified year filters reach pagination, validate custom years and clear before keyword search', async t => {
  const calls = []
  const { ui } = await setup(t, async path => { calls.push(path); return path.endsWith('/sources') ? taxonomySources() : categoryRows(path) })
  const chooseYear = value => ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value } })
  chooseYear('2026'); await flush()
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  let params = new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams
  assert.equal(params.get('year'), '2026'); assert.equal(params.get('page'), '2'); assert.equal(params.get('category_id'), '71')
  chooseYear('custom'); await flush()
  const input = () => ui.find(node => node.props['data-online-year-custom'] !== undefined)
  input().props['onUpdate:modelValue']('0000')
  const before = calls.length
  ui.find(node => node.props['data-online-year-form'] !== undefined).props.onSubmit({ preventDefault() {} }); await flush()
  assert.equal(calls.length, before)
  assert.ok(ui.text().includes('1000 至 9999'))
  input().props['onUpdate:modelValue']('1988')
  ui.find(node => node.props['data-online-year-form'] !== undefined).props.onSubmit({ preventDefault() {} }); await flush()
  params = new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams
  assert.equal(params.get('year'), '1988'); assert.equal(params.get('page'), '1')
  search(ui, '合成'); await flush()
  const keyword = new URL(calls.at(-1), 'https://jzmedia.invalid')
  assert.equal(keyword.pathname, '/api/online/catalog/search')
  assert.equal(keyword.searchParams.has('year'), false)
  assert.equal(ui.find(node => node.props['data-online-year'] !== undefined).props.value, '')
  assert.equal(ui.find(node => node.props['data-online-channel'] === '58').props['aria-pressed'], false)
})

test('clearing a category preserves the year and the unsubmitted title on a cached result', async t => {
  const calls = []
  const { ui } = await setup(t, async path => {
    calls.push(path)
    return path.endsWith('/sources') ? taxonomySources() : categoryRows(path)
  })
  ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value: '2025' } }); await flush()
  ui.find(node => node.props.id === 'online-query').props.onInput({ target: { value: '尚未提交的片名' } })
  ui.find(node => node.props['data-online-channel'] === '20').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props.id === 'online-query').props.value, '尚未提交的片名')
  const before = calls.length
  ui.find(node => node.props['data-online-categories-open'] !== undefined).props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '不限分类').props.onClick(); await flush()
  ui.find(node => node.props['data-online-filters-apply'] !== undefined).props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-category-current'] !== undefined), undefined)
  assert.equal(calls.length, before)
  assert.equal(ui.find(node => node.props['data-online-year'] !== undefined).props.value, '2025')
  assert.equal(ui.find(node => node.props.id === 'online-query').props.value, '尚未提交的片名')
})

test('unknown-source capabilities hide year controls and cannot inherit a prior source year', async t => {
  const catalogue = taxonomySources()
  catalogue.items.push({ ...sources.items[1], capabilities: { browse: true, year_filter: false } })
  const calls = []
  const { ui } = await setup(t, async path => { calls.push(path); return path.endsWith('/sources') ? catalogue : categoryRows(path) })
  ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value: '2026' } }); await flush()
  const select = ui.find(node => node.props['data-online-source'] !== undefined)
  select.props['onUpdate:modelValue'](SOURCE_B); select.props.onChange(); await flush()
  assert.equal(ui.find(node => node.props['data-online-year'] !== undefined), undefined)
  const next = new URL(calls.at(-1), 'https://jzmedia.invalid')
  assert.equal(next.searchParams.get('source_id'), SOURCE_B)
  assert.equal(next.searchParams.has('year'), false)
})

test('verified warm reentry restores channel, selected child and year without another provider request', async t => {
  const request = async path => path.endsWith('/sources') ? taxonomySources() : categoryRows(path)
  const first = await setup(t, request)
  first.ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  first.ui.find(node => node.props['data-online-category'] === '72').props.onClick(); await flush()
  first.ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value: '2026' } }); await flush()
  first.ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  first.ui.app.unmount()
  const calls = []
  const second = await setup(t, async path => { calls.push(path); return request(path) })
  assert.equal(calls.length, 1)
  assert.equal(second.ui.find(node => node.props['data-online-year'] !== undefined).props.value, '2026')
  assert.equal(second.ui.find(node => node.props['data-online-channel'] === '58').props['aria-pressed'], true)
  assert.equal(second.ui.find(node => node.props['data-online-category'] === '72').props['aria-pressed'], true)
  assert.ok(second.ui.text().includes('第 2 / 2 页'))
})

test('category and year drafts send a single request on apply and no requests on invalid input or cancel', async t => {
  const calls = []
  const { ui, viewing } = await setup(t, async path => { calls.push(path); return path.endsWith('/sources') ? taxonomySources() : categoryRows(path) })
  ui.find(node => node.props['data-online-categories-open'] !== undefined).props.onClick(); await flush()
  const before = calls.length
  ui.find(node => node.props['data-online-category-query'] !== undefined).props['onUpdate:modelValue']('都市'); await flush()
  assert.equal(calls.length, before)
  const panel = ui.find(node => node.props['data-online-categories-dialog'] !== undefined)
  const child = ui.all().find(node => node.props['data-online-category'] === '71' && (() => {
    let parent = node.parent
    while (parent) { if (parent === panel) return true; parent = parent.parent }
    return false
  })())
  child.props.onClick(); await flush()
  const chooseYear = value => ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value } })
  const custom = () => ui.find(node => node.props['data-online-year-custom'] !== undefined)
  const apply = () => ui.find(node => node.props['data-online-filters-apply'] !== undefined).props.onClick()
  chooseYear('custom'); await flush()
  custom().props['onUpdate:modelValue']('0000')
  apply(); await flush()
  assert.ok(ui.text().includes('1000 至 9999'))
  assert.equal(child.props['aria-pressed'], true)
  assert.equal(calls.length, before)
  custom().props['onUpdate:modelValue']('1988')
  apply(); await flush()
  assert.equal(ui.find(node => node.props['data-online-categories-dialog'] !== undefined), undefined)
  assert.equal(calls.length, before + 1)
  const applied = new URL(calls.at(-1), 'https://jzmedia.invalid').searchParams
  assert.equal(applied.get('category_id'), '71')
  assert.equal(applied.get('year'), '1988')
  ui.find(node => node.props['data-online-categories-open'] !== undefined).props.onClick(); await flush()
  ui.all().filter(node => node.props['data-online-category'] === '72').at(-1).props.onClick()
  chooseYear('2025'); await flush()
  ui.find(node => node.props['data-online-filters-cancel'] !== undefined).props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['aria-label'] === '移除筛选：1988 年'))
  assert.equal(ui.find(node => node.props['data-online-category'] === '71').props['aria-pressed'], true)
  assert.equal(calls.length, before + 1)
  ui.find(node => node.props['data-online-categories-open'] !== undefined).props.onClick(); await flush()
  viewing.suspended = true; await flush()
  viewing.suspended = false; await flush()
  assert.equal(ui.find(node => node.props['data-online-categories-dialog'] !== undefined), undefined, 'temporary verification never reopens the panel')
})

test('provider remarks and available metadata render as text without requiring local metadata services', async t => {
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return taxonomySources()
    if (path.includes('/browse?')) return { ...categoryRows(path), items: [{ ...rows.items[0], remarks: '更新至第7集',
      douban_score: 8.86, source_score: 7, weekly_clicks: 12345, total_clicks: 123456789012 }] }
    return { ...show(), category: '泰国剧', year: '2026', remarks: '更新至第7集', area: '泰国', language: '泰语',
      source_score: 7.21, weekly_clicks: 4567, total_clicks: 68000,
      genres: ['剧情', '悬疑'], directors: ['导演甲'], actors: ['演员甲', '演员乙'], subtitle: '来源别名' }
  })
  assert.equal(nodeText(ui.find(node => node.props['data-online-item-status'] !== undefined)), '更新至第7集')
  const card = ui.find(node => node.props['data-online-result'] === 'movie-1')
  assert.equal(card.props['aria-description'], '片源提供，豆瓣 8.9，周点击 12,345，总点击 123,456,789,012')
  assert.doesNotMatch(nodeText(card), /暂无海报/)
  assert.ok(ui.find(node => node.props['aria-label'] === '合成电影，暂无海报'))
  assert.equal(nodeText(ui.find(node => node.props['data-online-score'] === 'douban')), '豆瓣 8.9')
  assert.doesNotMatch(ui.text(), /站评/)
  card.props.onClick(); await flush()
  const heading = nodeText(ui.find(node => node.props['data-online-detail-heading'] !== undefined))
  assert.match(heading, /站评 7\.2.*周点击 4,567.*总点击 68,000/)
  assert.equal(nodeText(ui.find(node => node.props['data-online-detail-status'] !== undefined)), '更新至第7集')
  for (const text of ['泰国', '泰语', '剧情', '悬疑', '导演甲', '演员甲', '来源别名']) assert.ok(ui.text().includes(text))
  assert.ok(ui.find(node => node.props['data-online-metadata'] !== undefined))
})

test('a source repair return link opens the selected item once without auto-discovery or playback', async t => {
  const calls = []
  const { ui, players } = await setup(t, async path => {
    calls.push(path)
    if (path.endsWith('/sources')) return { ...sources, items: sources.items.map(source => ({ ...source, capabilities: { browse: true } })) }
    return { source: sources.items[1], item: { id: ITEM, source_id: SOURCE_B, kind: 'tv', title: '待修复剧集' },
      year: '2026', lines: [{ id: LINE, label: '主线路', entries: [{ label: '第1集', supported: false,
        identity: null, transport: null, reason: 'target_host_not_allowed' }] }], attribution: [] }
  }, { routeQuery: { source: SOURCE_B, item: 'show-1' } })
  assert.equal(calls.length, 2)
  assert.equal(new URL(calls[1], 'https://jzmedia.invalid').searchParams.get('source_id'), SOURCE_B)
  assert.equal(new URL(calls[1], 'https://jzmedia.invalid').searchParams.get('external_id'), 'show-1')
  assert.equal(ui.text().includes('待修复剧集'), true)
  assert.equal(!!ui.find(node => node.props['data-online-host-repair'] !== undefined), true)
  assert.equal(players.length, 0)
})

test('a repair link for a missing source never opens the same item ID on another source', async t => {
  const calls = []
  const { ui } = await setup(t, async path => { calls.push(path); return sources },
    { routeQuery: { source: 'src_' + 'f'.repeat(32), item: 'show-1' } })
  assert.equal(calls.length, 1)
  assert.equal(ui.text().includes('该来源已停用或不存在'), true)
})

test('discovery loads a poster wall on entry and sends the actual source category instead of a keyword', async t => {
  const calls = []
  const { ui } = await setup(t, async path => {
    calls.push(path)
    if (path.endsWith('/sources')) return { enabled: true, items: [{ ...sources.items[0], capabilities: { browse: true } }] }
    return { ...rows, categories: [{ id: '7', name: '动作片' }] }
  })
  assert.equal(calls.some(path => path.includes('/browse?')), true)
  assert.equal(ui.text().includes('合成电影'), true)
  assert.equal(ui.find(node => node.props['data-online-source'] !== undefined).props.disabled, false,
    'automatic discovery must finish the source-loading state')
  const before = calls.length
  ui.find(node => node.props['data-online-source'] !== undefined).props.onChange()
  await flush()
  assert.equal(calls.length, before, 'reselecting the same source cannot cancel and duplicate automatic discovery')
  ui.find(node => node.props['data-online-category'] === '7').props.onClick()
  await flush()
  const selected = new URL(calls.at(-1), 'https://jzmedia.invalid')
  assert.equal(selected.pathname, '/api/online/catalog/browse')
  assert.equal(selected.searchParams.get('category_id'), '7')
  assert.equal(selected.searchParams.has('q'), false)
  search(ui, '合成'); await flush()
  assert.equal(ui.find(node => node.props['data-online-category'] === '7').props['aria-pressed'], false,
    'a keyword search cannot claim an unapplied source category filter')
})

test('changing source cancels an automatic discovery and ignores its late category list', async t => {
  const old = deferred(), calls = []
  const { ui } = await setup(t, async (path, options) => {
    if (path.endsWith('/sources')) return { ...sources, items: sources.items.map(source => ({ ...source, capabilities: { browse: true } })) }
    calls.push({ path, signal: options.signal })
    return path.includes(SOURCE_A) ? old.promise : { ...rows, categories: [{ id: 'new', name: '当前来源分类' }] }
  })
  const select = ui.find(node => node.props['data-online-source'] !== undefined)
  select.props['onUpdate:modelValue'](SOURCE_B); select.props.onChange()
  await flush()
  old.resolve({ ...rows, categories: [{ id: 'old', name: '旧来源分类' }] }); await flush()
  assert.equal(calls[0].signal.aborted, true)
  assert.equal(ui.text().includes('当前来源分类'), true)
  assert.equal(ui.text().includes('旧来源分类'), false)
})

test('changing a source cancels an old search without showing its late error on the new source', async t => {
  const pending = deferred(), calls = []
  const { ui } = await setup(t, async (path, options) => {
    calls.push({ path, options })
    return path.endsWith('/sources') ? sources : pending.promise
  })
  search(ui, '旧片名'); await flush()
  const select = ui.find(node => node.props['data-online-source'] !== undefined)
  select.props['onUpdate:modelValue'](SOURCE_B); select.props.onChange()
  pending.reject(new Error('old source failure'))
  await flush()
  assert.equal(calls.find(call => call.path.includes('/search?')).options.signal.aborted, true)
  assert.equal(calls.at(-1).path.endsWith('/sources'), true, 'The newly selected source is revalidated before cache reuse')
  assert.equal(ui.text().includes('搜索失败'), false)
  assert.equal(ui.text().includes('查找想看的内容'), true)
})

test('returning from an unfinished detail keeps search rows and discards its late response', async t => {
  const pending = deferred()
  const { ui } = await setup(t, path => Promise.resolve(path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : pending.promise))
  search(ui, '合成'); await flush()
  ui.find(node => node.props['data-online-result'] === 'movie-1').props.onClick()
  await flush()
  assert.equal(ui.text().includes('正在加载详情'), true)
  ui.find(node => node.type === 'button' && node.children.some(child => child.text === '返回搜索结果')).props.onClick()
  pending.resolve({ item: { title: '过时详情' }, lines: [] })
  await flush()
  assert.equal(ui.text().includes('合成电影'), true)
  assert.equal(ui.text().includes('过时详情'), false)
  assert.equal(ui.find(node => node.props['data-online-detail'] !== undefined), undefined)
})

test('permission cleanup discards the pending detail and previously visible results', async t => {
  const pending = deferred()
  const { ui, cleanup } = await setup(t, path => Promise.resolve(path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : pending.promise))
  search(ui, '合成'); await flush()
  ui.find(node => node.props['data-online-result'] === 'movie-1').props.onClick()
  await flush(); cleanup()
  pending.resolve({ item: { title: '受保护详情' }, lines: [] })
  await flush()
  assert.equal(ui.text().includes('受保护详情'), false)
  assert.equal(ui.text().includes('合成电影'), false)
  assert.equal(ui.text().includes('查找想看的内容'), true)
})

const ITEM = 'itm_' + '3'.repeat(32), LINE = 'ln_' + '4'.repeat(32)
const EP1 = 'ep_' + '5'.repeat(32), EP2 = 'ep_' + '6'.repeat(32)
const identity = ep => ({ source_id: SOURCE_A, item_id: ITEM, kind: 'episode', episode_id: ep, line_id: LINE })
const show = () => ({ source: sources.items[0], item: { id: ITEM, source_id: SOURCE_A, kind: 'tv', title: '合成剧集' },
  description: '', year: '2026', lines: [{ id: LINE, label: '同一线路', entries: [
    { label: '第1集', supported: true, identity: identity(EP1), transport: 'mp4' },
    { label: '第2集', supported: true, identity: identity(EP2), transport: 'hls' },
  ] }], attribution: [] })
const itemState = (extra = {}) => ({ item_id: ITEM, favorite: false, last_progress: null, selected_progress: null,
  available: true, reason: '', scope_token: SCOPE, ...extra })
async function openShow(ui) {
  search(ui, '合成'); await flush()
  ui.find(node => node.props['data-online-result'] === 'movie-1').props.onClick(); await flush()
}
function selectedEntry(ui, label = '第1集') { return ui.find(node => node.props['data-online-entry'] === label) }

const ALT_LINE = 'ln_' + '7'.repeat(32)
function multiLineShow() {
  const data = show()
  return { ...data, lines: [...data.lines, { id: ALT_LINE, label: '另一线路', entries: data.lines[0].entries.map(entry => ({
    ...entry, identity: { ...entry.identity, line_id: ALT_LINE },
  })) }] }
}
function primaryPlay(ui) { return ui.find(node => node.props['data-online-primary-play'] !== undefined) }
function chooseDetailLine(ui, line) { ui.find(node => node.props['data-online-line'] === line).props.onClick() }
for (const outcome of ['ready', 'changed', 'cancelled']) {
  test('preparing a recommendation keeps the old run until verified: ' + outcome, async t => {
    const otherItem = 'itm_' + '8'.repeat(32)
    const target = { ...identity(EP1), source_id: SOURCE_B, item_id: otherItem }
    const data = show(), pending = deferred(), calls = [], stateReads = []
    const fresh = { ...data, source: sources.items[1], item: { ...data.item, source_id: SOURCE_B, id: otherItem },
      lines: [{ ...data.lines[0], entries: [{ label: '第1集', supported: true, identity: target, transport: 'mp4' }] }] }
    const token = 'x'.repeat(32)
    let closes = 0
    const client = { create: (identity, opts) => { calls.push({ identity, opts }); return pending.promise }, close: () => { closes++ } }
    const { ui, players, writers, route } = await setup(t, async path => {
      if (path.endsWith('/sources')) return sources
      if (path.includes('/search?')) return rows
      return path.includes(SOURCE_B) ? fresh : data
    }, { playbackClient: client, stateRequest: async path => {
      if (path.includes('/library?')) return { items: [], total: 0, limit: 20, offset: 0, scope_token: SCOPE }
      if (path.includes(otherItem)) stateReads.push(path)
      return { item_id: path.includes(otherItem) ? otherItem : ITEM, available: true, scope_token: SCOPE,
        selected_progress: path.includes(otherItem) ? savedProgress(target, { position: 25 }) : null }
    } })
    await openShow(ui); primaryPlay(ui).props.onClick(); await flush()
    const cancel = new AbortController()
    const selecting = players[0].props.switchSource({ identity: target, external_id: 'other-show', title: data.item.title, entry_label: '第1集', recommendation_token: token }, cancel.signal)
    await flush()
    assert.equal(writers[0].closes, 0)
    assert.equal(players.length, 1)
    assert.equal(calls.length, 1)
    assert.equal(calls[0].opts.recommendation, token)
    if (outcome === 'changed') {
      pending.reject(Object.assign(new Error('节目已替换'), { code: 'online_recommendation_changed' }))
      await assert.rejects(selecting, { code: 'online_recommendation_changed' })
    } else {
      if (outcome === 'cancelled') cancel.abort()
      pending.resolve({ session_id: 'p'.repeat(32), identity: target })
      await selecting
    }
    await flush()
    assert.equal(stateReads.length, 1)
    assert.ok(stateReads[0].includes('episode_id='))
    if (outcome === 'ready') {
      assert.equal(writers[0].closes, 1)
      assert.deepEqual(players[1].props.onlineIdentity, target)
      assert.equal(players[1].props.initialPosition, 25)
      assert.equal(players[1].props.preparedPlayback.descriptor.session_id, 'p'.repeat(32))
      assert.equal(closes, 0)
      assert.equal(route.query.source, SOURCE_B)
    } else {
      assert.equal(writers[0].closes, 0)
      assert.equal(players.length, 1)
      assert.ok(closes > 0)
      assert.notEqual(route.query.source, SOURCE_B)
    }
  })
}
const savedProgress = (entry, extra = {}) => ({ identity: entry, position: 11.5, duration: 24, completed: false, updated_at: 10, writer_revision: 4, ...extra })

test('details show the primary play and episode picker before supplementary information while browse controls keep their state', async t => {
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows
    : { ...show(), description: '合成来源简介', actors: ['合成演员'] })
  const tools = ui.find(node => node.props['data-online-browse-tools'] !== undefined)
  const queryField = ui.find(node => node.props.id === 'online-query')
  await openShow(ui)
  assert.equal(tools.props['data-test-visible'], false)
  assert.equal(nodeText(primaryPlay(ui)), '立即播放 · 第1集')
  const nodes = ui.all()
  assert.ok(nodes.indexOf(primaryPlay(ui)) < nodes.indexOf(selectedEntry(ui)))
  assert.ok(nodes.indexOf(selectedEntry(ui)) < nodes.indexOf(ui.find(node => node.props['data-online-detail-info'] !== undefined)))
  const metadata = ui.find(node => node.props['data-online-detail-metadata'] !== undefined)
  assert.equal(metadata.type, 'details')
  assert.equal(metadata.props.open, undefined, 'Supplementary cast metadata is initially collapsed')
  assert.ok(ui.find(node => node.props['data-stub-overview'] !== undefined))
  assert.equal(players.length, 0, 'Opening the detail never starts playback')
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-browse-tools'] !== undefined), tools)
  assert.equal(tools.props['data-test-visible'], true)
  assert.equal(ui.find(node => node.props.id === 'online-query'), queryField)
})

test('a pending watching-state read leaves the detail visible and fences primary playback until the record is known', async t => {
  const pending = deferred()
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : show(),
    { stateRequest: async path => path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE } : pending.promise })
  await openShow(ui)
  assert.ok(ui.find(node => node.props['data-online-detail'] !== undefined))
  assert.equal(ui.text().includes('正在加载详情'), false)
  assert.equal(primaryPlay(ui).props.disabled, true)
  assert.ok(ui.find(node => node.props['data-online-detail-state-loading'] !== undefined))
  assert.equal(players.length, 0)
  pending.resolve(itemState()); await flush()
  assert.equal(primaryPlay(ui).props.disabled, false)
  assert.equal(nodeText(primaryPlay(ui)), '立即播放 · 第1集')
})

test('the primary action restores the exact unfinished episode and line without starting until clicked', async t => {
  const saved = savedProgress({ ...identity(EP2), line_id: ALT_LINE }), reads = []
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : multiLineShow(),
    { stateRequest: async path => {
      reads.push(path)
      return path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE }
        : itemState({ last_progress: saved, selected_progress: path.includes('?') ? saved : null })
    } })
  await openShow(ui)
  assert.equal(ui.find(node => node.props['data-online-line'] === ALT_LINE).props['aria-pressed'], true)
  assert.equal(nodeText(primaryPlay(ui)), '继续播放 · 第2集')
  assert.ok(ui.find(node => node.props['data-online-detail-resume'] !== undefined))
  assert.equal(players.length, 0)
  primaryPlay(ui).props.onClick(); await flush()
  const selected = new URL(reads.find(path => path.includes('episode_id=')), 'https://jzmedia.invalid').searchParams
  assert.equal(selected.get('line_id'), ALT_LINE)
  assert.equal(selected.get('episode_id'), EP2)
  assert.equal(players[0].props.onlineIdentity.line_id, ALT_LINE)
  assert.equal(players[0].props.initialPosition, 11.5)
})

test('manual line intent wins even when a deferred resume record later names another line', async t => {
  const pending = deferred(), saved = savedProgress({ ...identity(EP2), line_id: ALT_LINE }), reads = []
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : multiLineShow(),
    { stateRequest: async path => {
      reads.push(path)
      return path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE }
        : path.includes('?') ? itemState({ last_progress: saved, selected_progress: null }) : pending.promise
    } })
  await openShow(ui)
  chooseDetailLine(ui, ALT_LINE); chooseDetailLine(ui, LINE)
  pending.resolve(itemState({ last_progress: saved })); await flush()
  assert.equal(ui.find(node => node.props['data-online-line'] === LINE).props['aria-pressed'], true)
  assert.equal(nodeText(primaryPlay(ui)), '立即播放 · 第1集')
  assert.ok(ui.find(node => node.props['data-online-detail-locate-last'] !== undefined))
  primaryPlay(ui).props.onClick(); await flush()
  assert.equal(players[0].props.onlineIdentity.line_id, LINE)
  assert.equal(players[0].props.initialPosition, 0, 'Another line cannot lend its saved position')
  assert.equal(new URL(reads.find(path => path.includes('episode_id=')), 'https://jzmedia.invalid').searchParams.get('line_id'), LINE)
})

test('explicitly locating the previous line changes the picker without starting playback', async t => {
  const saved = savedProgress({ ...identity(EP2), line_id: ALT_LINE })
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : multiLineShow(),
    { stateRequest: async path => path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE } : itemState({ last_progress: saved }) })
  await openShow(ui)
  chooseDetailLine(ui, LINE); await flush()
  const locate = ui.find(node => node.props['data-online-detail-locate-last'] !== undefined)
  assert.ok(locate)
  locate.props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-line'] === ALT_LINE).props['aria-pressed'], true)
  assert.equal(nodeText(primaryPlay(ui)), '继续播放 · 第2集')
  assert.equal(players.length, 0)
})

test('completed playback restarts from zero and unsupported entries never become the primary action', async t => {
  const saved = savedProgress(identity(EP1), { completed: true, position: 24 })
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : show(),
    { stateRequest: async path => path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE }
      : itemState({ last_progress: saved, selected_progress: saved }) })
  await openShow(ui)
  assert.equal(nodeText(primaryPlay(ui)), '重新播放 · 第1集')
  assert.equal(ui.find(node => node.props['data-online-detail-resume'] !== undefined), undefined)
  primaryPlay(ui).props.onClick(); await flush()
  assert.equal(players[0].props.initialPosition, 0)
  const other = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : {
    ...show(), lines: [{ ...show().lines[0], entries: [{ label: '不可播放', supported: false, identity: null, reason: 'host_not_allowed' }] }],
  })
  await openShow(other.ui)
  assert.equal(primaryPlay(other.ui).props.disabled, true)
  assert.equal(other.players.length, 0)
})

test('a failed detail-state read still permits exact-selection playback and reports the record error', async t => {
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : show(),
    { stateRequest: async path => {
      if (path.includes('/library?')) return { items: [], total: 0, offset: 0, scope_token: SCOPE }
      throw new Error('isolated state read failure')
    } })
  await openShow(ui)
  assert.equal(primaryPlay(ui).props.disabled, false)
  assert.ok(ui.text().includes('暂时无法保存或读取在线记录'))
  primaryPlay(ui).props.onClick(); await flush()
  assert.equal(players.length, 1)
  assert.equal(players[0].props.onlineIdentity.episode_id, EP1)
})

test('an obsolete detail-state read cannot remove the loading guard of a newer detail', async t => {
  const first = deferred(), second = deferred(), nextItem = 'itm_' + '8'.repeat(32)
  let details = 0
  const other = { ...show(), item: { ...show().item, id: nextItem, title: '另一剧集' }, lines: show().lines.map(line => ({
    ...line, entries: line.entries.map(entry => ({ ...entry, identity: { ...entry.identity, item_id: nextItem } })),
  })) }
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : ++details === 1 ? show() : other,
    { stateRequest: async path => path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE }
      : path.includes(nextItem) ? second.promise : first.promise })
  await openShow(ui)
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  await openShow(ui)
  first.resolve(itemState()); await flush()
  assert.equal(primaryPlay(ui).props.disabled, true)
  assert.ok(ui.text().includes('另一剧集'))
  second.resolve(itemState({ item_id: nextItem })); await flush()
  assert.equal(primaryPlay(ui).props.disabled, false)
  assert.equal(players.length, 0)
})

const relatedSources = () => ({ ...sources, items: sources.items.map(source => ({ ...source, capabilities: { related: true } })) })
const relatedRows = (externalId = 'movie-1', extra = {}) => ({ source: sources.items[0], external_id: externalId,
  current_season: 2, status: 'ready',
  series: [{ external_id: 'season-1', title: '合成剧集第一季', kind: 'tv', season: 1, reason: 'inferred_season' },
    { external_id: 'season-3', title: '合成剧集第三季', kind: 'tv', season: 3, reason: 'inferred_season' }],
  related: [{ external_id: 'same-type', title: '同类内容', kind: 'tv', season: null, reason: 'same_category' }],
  name_related: [{ external_id: 'possible', title: '合成剧集特别篇', kind: 'tv', season: null, reason: 'name_related' }], ...extra })
const detailRequest = async path => path.endsWith('/sources') ? relatedSources() : path.includes('/search?') ? rows : show()

test('related content loads after the detail and renders season, category and uncertain-name rows independently', async t => {
  const pending = deferred()
  const { ui } = await setup(t, detailRequest, { relatedRequest: () => pending.promise })
  await openShow(ui)
  assert.ok(selectedEntry(ui), 'The selected detail remains usable while recommendations wait')
  assert.ok(ui.find(node => node.props['data-online-related-loading'] !== undefined))
  assert.equal(ui.text().includes('正在加载详情'), false)
  const response = relatedRows(); response.series.reverse()
  Object.assign(response.series[0], { source_score: 8.1, weekly_clicks: 2356, total_clicks: 95634 })
  pending.resolve(response); await flush()
  const groups = ui.all().filter(node => node.props['data-online-related-group'] !== undefined)
  assert.deepEqual(groups.map(node => node.props['data-online-related-group']), ['series', 'related', 'name_related'])
  assert.match(nodeText(groups[0]), /站评 8\.1.*周点击 2,356.*总点击 95,634/)
  assert.deepEqual(ui.all().filter(node => node.props['data-online-related-id'] !== undefined).map(node => node.props['data-online-related-id']), ['season-1', 'season-3', 'same-type', 'possible'])
  assert.ok(nodeText(ui.find(node => node.props['data-online-current-season'] !== undefined)).includes('第 2 季'))
  assert.ok(ui.text().includes('根据片名与季号整理'))
  assert.ok(ui.text().includes('可能并非同一系列'))
  assert.equal(ui.text().includes('TMDB'), false)
})

test('a related card opens its stable same-source detail without autoplay and back keeps the browse results', async t => {
  const calls = []
  const { ui, players } = await setup(t, async path => {
    calls.push(path)
    if (path.includes('/detail?')) return { ...show(), item: { ...show().item, title: new URL(path, 'https://jzmedia.invalid').searchParams.get('external_id') === 'season-3' ? '第三季详情' : '合成剧集' } }
    return detailRequest(path)
  }, { relatedRequest: async path => relatedRows(new URL(path, 'https://jzmedia.invalid').searchParams.get('external_id')) })
  await openShow(ui)
  ui.find(node => node.props['data-online-related-id'] === 'season-3').props.onClick(); await flush()
  const opened = new URL(calls.at(-1), 'https://jzmedia.invalid')
  assert.equal(opened.pathname, '/api/online/catalog/detail')
  assert.equal(opened.searchParams.get('source_id'), SOURCE_A)
  assert.equal(opened.searchParams.get('external_id'), 'season-3')
  assert.ok(ui.text().includes('第三季详情'))
  assert.equal(players.length, 0)
  const searches = calls.filter(path => path.includes('/search?')).length
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.ok(ui.text().includes('合成电影'))
  assert.equal(calls.filter(path => path.includes('/search?')).length, searches)
})

test('deferred recommendations require one explicit retry and failures leave the detail playable', async t => {
  let calls = 0
  const { ui, players } = await setup(t, detailRequest, { relatedRequest: async () => {
    calls++
    if (calls === 1) return relatedRows('movie-1', { status: 'deferred' })
    if (calls === 2) throw new Error('signed upstream details must not be displayed')
    return relatedRows('movie-1', { current_season: null })
  } })
  await openShow(ui)
  assert.ok(ui.find(node => node.props['data-online-related-deferred'] !== undefined))
  await flush(); assert.equal(calls, 1)
  ui.find(node => node.props['data-online-related-retry'] !== undefined).props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['data-online-related-error'] !== undefined))
  assert.ok(selectedEntry(ui))
  assert.equal(ui.text().includes('signed upstream'), false)
  ui.find(node => node.props['data-online-related-retry'] !== undefined).props.onClick(); await flush()
  assert.equal(calls, 3)
  assert.equal(ui.find(node => node.props['data-online-current-season'] !== undefined), undefined, 'An unnumbered title is never labelled first season')
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players.length, 1)
})

test('partial recommendations show usable cards and only an explicit retry replaces them with a complete result', async t => {
  const pending = deferred()
  let calls = 0
  const { ui, players } = await setup(t, detailRequest, { relatedRequest: async () => {
    calls++
    return calls === 1 ? relatedRows('movie-1', { partial: true, related: [], name_related: [] }) : pending.promise
  } })
  await openShow(ui)
  const card = ui.find(node => node.props['data-online-related-id'] === 'season-1')
  assert.ok(card)
  assert.ok(ui.find(node => node.props['data-online-related-partial'] !== undefined))
  assert.ok(ui.text().includes('部分相关内容暂时无法读取，已显示可用结果。'))
  await flush(); assert.equal(calls, 1)
  ui.find(node => node.props['data-online-related-retry'] !== undefined).props.onClick(); await flush()
  assert.equal(calls, 2)
  assert.ok(ui.find(node => node.props['data-online-related-loading'] !== undefined))
  assert.equal(ui.find(node => node.props['data-online-related-id'] === 'season-1'), card, 'A retry keeps the usable card mounted')
  assert.equal(selectedEntry(ui).props.disabled, false)
  pending.resolve(relatedRows()); await flush()
  assert.equal(ui.find(node => node.props['data-online-related-partial'] !== undefined), undefined)
  assert.ok(ui.find(node => node.props['data-online-related-id'] === 'same-type'))
  await flush(); assert.equal(calls, 2)
  assert.equal(players.length, 0)
})

test('failed or deferred partial retries preserve cards and use safe classified errors without blocking playback', async t => {
  let calls = 0
  const privateMessage = 'https://private.invalid/path?token=private-secret'
  const { ui, players } = await setup(t, detailRequest, { relatedRequest: async () => {
    calls++
    if (calls === 1) return relatedRows('movie-1', { partial: true })
    if (calls === 2) throw Object.assign(new Error(privateMessage), { code: 'provider_timeout' })
    return relatedRows('movie-1', { status: 'deferred' })
  } })
  await openShow(ui)
  const card = ui.find(node => node.props['data-online-related-id'] === 'season-1')
  ui.find(node => node.props['data-online-related-retry'] !== undefined).props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-related-id'] === 'season-1'), card)
  assert.ok(ui.find(node => node.props['data-online-related-error'] !== undefined))
  assert.ok(ui.text().includes('相关目录读取超时'))
  assert.equal(ui.text().includes(privateMessage), false)
  await flush(); assert.equal(calls, 2)
  ui.find(node => node.props['data-online-related-retry'] !== undefined).props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['data-online-related-deferred'] !== undefined))
  assert.equal(ui.find(node => node.props['data-online-related-id'] === 'season-1'), card)
  await flush(); assert.equal(calls, 3)
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players.length, 1)
})

test('partial cards and a pending retry are cleared by another selection, source, permission cleanup or leaving', async t => {
  for (const action of ['selection', 'source', 'permission', 'unmount']) {
    const pending = deferred(), signals = []
    let calls = 0
    const { ui, cleanup } = await setup(t, detailRequest, { relatedRequest: async (path, options) => {
      signals.push(options.signal)
      calls++
      if (calls === 1) return relatedRows('movie-1', { partial: true })
      if (calls === 2) return pending.promise
      return relatedRows(new URL(path, 'https://jzmedia.invalid').searchParams.get('external_id'), { status: 'unsupported' })
    } })
    await openShow(ui)
    ui.find(node => node.props['data-online-related-retry'] !== undefined).props.onClick(); await flush()
    if (action === 'selection') ui.find(node => node.props['data-online-related-id'] === 'season-3').props.onClick()
    else if (action === 'source') {
      const select = ui.find(node => node.props['data-online-source'] !== undefined)
      select.props['onUpdate:modelValue'](SOURCE_B); select.props.onChange()
    } else if (action === 'permission') await cleanup()
    else ui.app.unmount()
    await flush()
    assert.equal(signals[1].aborted, true, action)
    pending.resolve(relatedRows('movie-1', { partial: true })); await flush()
    assert.equal(ui.find(node => node.props['data-online-related-id'] !== undefined), undefined, action)
    assert.equal(ui.find(node => node.props['data-online-related-partial'] !== undefined), undefined, action)
    ui.app.unmount()
  }
})

test('choosing another season replaces a deep-link identity before a later refresh can reopen the old season', async t => {
  const { ui, navigations, players } = await setup(t, detailRequest, {
    routeQuery: { source: SOURCE_A, item: 'movie-1' },
    relatedRequest: async path => relatedRows(new URL(path, 'https://jzmedia.invalid').searchParams.get('external_id')),
  })
  assert.ok(selectedEntry(ui))
  ui.find(node => node.props['data-online-related-id'] === 'season-3').props.onClick(); await flush()
  assert.deepEqual(navigations.at(-1), { path: '/online', query: { source: SOURCE_A, item: 'season-3' } })
  assert.equal(players.length, 0)
})

test('the assistant binds a failed episode and forgets it when the viewer selects another line', async t => {
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : multiLineShow())
  await openShow(ui)
  const context = () => assistantPage.value.diagnosis
  assert.equal(context().item_id, ITEM)
  assert.equal(context().source_id, SOURCE_A)
  assert.equal(context().episode_id, undefined)
  selectedEntry(ui).props.onClick(); await flush()
  players[0].fail('online_decode_unsupported'); await flush()
  assert.equal(context().episode_id, players[0].props.onlineIdentity.episode_id)
  assert.equal(context().line_id, LINE)
  assert.equal(context().cache_only, false)
  assert.equal(context().error_code, 'online_decode_unsupported')
  players[0].fail('online_cache_corrupt', true); await flush()
  assert.equal(context().cache_only, true)
  players[0].close(); await flush()
  assert.equal(context().cache_only, true)
  assert.equal(context().episode_id, players[0].props.onlineIdentity.episode_id)
  assert.equal(typeof context().replay, 'function')
  const retry = context().replay
  await ui.find(node => node.props['data-online-line'] === ALT_LINE).props.onClick(); await flush()
  assert.equal(context().error_code, undefined)
  retry(); await flush()
  assert.equal(players.length, 1)
})

test('playing an episode aborts pending recommendations before reading selected progress', async t => {
  const pending = deferred(), signals = []
  let progressReadAfterAbort = false
  const { ui, players } = await setup(t, detailRequest, {
    relatedRequest: (_path, options) => { signals.push(options.signal); return pending.promise },
    stateRequest: async (path, options) => {
      if (path.includes('/library?')) return { items: [], total: 0, offset: 0, scope_token: SCOPE }
      if (options?.signal && path.includes('episode_id=')) progressReadAfterAbort = signals[0]?.aborted === true
      return itemState()
    },
  })
  await openShow(ui)
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(signals[0].aborted, true)
  assert.equal(progressReadAfterAbort, true)
  assert.equal(players.length, 1)
  pending.resolve(relatedRows()); await flush()
  assert.equal(ui.find(node => node.props['data-online-related-id'] !== undefined), undefined)
  assert.ok(ui.find(node => node.props['data-stub-player'] !== undefined))
})

test('line changes, returning and permission cleanup discard pending related work and late posters', async t => {
  const work = [], signals = []
  const { ui, cleanup } = await setup(t, detailRequest, { relatedRequest: (_path, options) => {
    const pending = deferred(); work.push(pending); signals.push(options.signal); return pending.promise
  } })
  await openShow(ui)
  ui.find(node => node.props['data-online-line'] === LINE).props.onClick(); await flush()
  assert.equal(signals[0].aborted, true)
  work[0].resolve(relatedRows()); await flush()
  assert.equal(ui.find(node => node.props['data-online-related-id'] !== undefined), undefined)
  ui.find(node => node.props['data-online-related-retry'] !== undefined).props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(signals[1].aborted, true)
  work[1].resolve(relatedRows()); await flush()
  ui.find(node => node.props['data-online-result'] === 'movie-1').props.onClick(); await flush()
  await cleanup()
  assert.equal(signals[2].aborted, true)
  work[2].resolve(relatedRows()); await flush()
  assert.equal(ui.find(node => node.props['data-online-related-id'] !== undefined), undefined)
  assert.equal(ui.find(node => node.props['data-online-detail'] !== undefined), undefined)
})

test('temporary verification clears related posters and restores them without replacing the selected detail', async t => {
  let reads = 0
  const { ui, viewing, players } = await setup(t, detailRequest, { session: { mode: 'private' },
    relatedRequest: async () => { reads++; return relatedRows() } })
  await openShow(ui)
  assert.ok(ui.find(node => node.props['data-online-related-id'] === 'season-1'))
  viewing.suspended = true; await flush()
  assert.equal(ui.find(node => node.props['data-online-related-id'] !== undefined), undefined)
  viewing.suspended = false; await flush()
  assert.equal(reads, 2)
  assert.ok(selectedEntry(ui))
  selectedEntry(ui).props.onClick(); await flush()
  const playerNode = ui.find(node => node.props['data-stub-player'] !== undefined)
  viewing.suspended = true; await flush(); viewing.suspended = false; await flush()
  assert.equal(reads, 2, 'An active player cannot start a new background recommendation request')
  assert.equal(ui.find(node => node.props['data-stub-player'] !== undefined), playerNode)
  assert.equal(players.length, 1)
})

test('returning after another season restores the original browse button without scrolling it again', async t => {
  const { ui } = await setup(t, detailRequest, { relatedRequest: async () => relatedRows() })
  const previousDocument = globalThis.document
  const document = { body: {}, activeElement: null }
  const focused = []
  const poster = { isConnected: true, disabled: false,
    hasAttribute: name => name === 'data-online-result', getAttribute: () => 'movie-1',
    focus: options => { focused.push(options); document.activeElement = poster } }
  globalThis.document = document
  t.after(() => { if (previousDocument === undefined) delete globalThis.document; else globalThis.document = previousDocument })
  document.activeElement = poster
  await openShow(ui)
  document.activeElement = { hasAttribute: name => name === 'data-online-related-id', getAttribute: () => 'season-1' }
  ui.find(node => node.props['data-online-related-id'] === 'season-1').props.onClick(); await flush()
  document.activeElement = document.body
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(document.activeElement, poster, 'Other seasons retain the original browse focus target')
  assert.deepEqual(focused, [{ preventScroll: true }])
})

test('returning to refreshed rows finds the replacement button by stable identity', async t => {
  const { ui } = await setup(t, detailRequest, { relatedRequest: async () => relatedRows() })
  const previousDocument = globalThis.document, document = { body: {}, activeElement: null }
  let replacementFocused = 0, selector = ''
  const original = { isConnected: true, disabled: false,
    hasAttribute: name => name === 'data-online-result', getAttribute: () => 'movie-1',
    focus: () => { throw new Error('Detached original button cannot own focus') } }
  const replacement = { isConnected: true, disabled: false, focus: options => {
    assert.deepEqual(options, { preventScroll: true }); replacementFocused++; document.activeElement = replacement
  } }
  globalThis.document = document
  t.after(() => { if (previousDocument === undefined) delete globalThis.document; else globalThis.document = previousDocument })
  document.activeElement = original
  await openShow(ui)
  original.isConnected = false
  const browser = ui.find(node => node.props['data-online-browser'] !== undefined)
  browser.querySelector = value => { selector = value; return replacement }
  document.activeElement = document.body
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(selector, '[data-online-result="movie-1"]')
  assert.equal(replacementFocused, 1)
  assert.equal(document.activeElement, replacement)
})

test('disabled online sources do not hide saved records or their removal actions', async t => {
  const record = { item: { id: ITEM, source_id: SOURCE_A, external_id: 'show-1', kind: 'tv', title: '已停用来源的收藏' },
    source: { ...sources.items[0], enabled: false }, favorite: true, progress: { identity: identity(EP1), position: 5, duration: 24 }, available: false, reason: 'online_source_disabled' }
  const writes = []
  const { ui } = await setup(t, async () => ({ enabled: false, items: [] }), { routeQuery: { view: 'records' }, stateRequest: async (path, options) => {
    if (options?.method) { writes.push(options); return { item_id: ITEM, favorite: false, scope_token: SCOPE } }
    return { items: [record], total: 1, offset: 0, scope_token: SCOPE }
  } })
  assert.equal(ui.text().includes('已停用来源的收藏'), true)
  assert.equal(ui.find(node => node.props['data-online-resume'] === ITEM).props.disabled, true)
  ui.find(node => node.props['data-online-favorite'] === ITEM).props.onClick(); await flush()
  assert.equal(writes[0].headers['X-Online-State-Scope'], SCOPE)
  assert.equal(JSON.parse(writes[0].body).favorite, false)
})

test('an explicit playback reads its selected line progress before mounting the player', async t => {
  const pending = deferred()
  const saved = { identity: identity(EP1), position: 11.5, duration: 24, paused: true, completed: false, updated_at: 10, writer_revision: 4 }
  const { ui, players, writers } = await setup(t,
    async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : show(),
    { stateRequest: async path => path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE }
      : path.includes('?') ? pending.promise : itemState() })
  await openShow(ui)
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players.length, 0)
  pending.resolve(itemState({ selected_progress: saved })); await flush()
  assert.equal(players.length, 1); assert.equal(players[0].props.initialPosition, 11.5)
  assert.equal(writers[0].options.scopeToken, SCOPE); assert.equal(writers[0].options.revision, 4)
  players[0].progress({ identity: identity(EP1), position: 0, duration: 24, first_frame: false })
  assert.equal(writers[0].snapshots.length, 0)
})

test('autoplay remains off by default and a real parent ended signal closes at the first episode', async t => {
  let details = 0
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : (++details, show()))
  await openShow(ui); selectedEntry(ui).props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-autoplay'] !== undefined).props['onUpdate:modelValue'] !== undefined, true)
  players[0].ended(); await flush()
  assert.equal(players.length, 1); assert.equal(details, 1)
  assert.equal(ui.find(node => node.props['data-stub-player'] !== undefined), undefined)
})

test('enabled autoplay refreshes the same catalogue and advances once, while stale ended cannot advance a new run', async t => {
  let details = 0
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : (++details, show()), { autoplay: true })
  await openShow(ui); selectedEntry(ui).props.onClick(); await flush()
  const old = players[0]
  old.ended(); await flush()
  assert.equal(details, 2); assert.equal(players.length, 2)
  assert.equal(players[1].props.onlineIdentity.episode_id, EP2)
  old.ended(); await flush()
  assert.equal(details, 2); assert.equal(players.length, 2)
  players[1].ended(); await flush()
  assert.equal(players.length, 2)
  assert.equal(ui.text().includes('当前线路已播放完毕'), true)
})

test('turning autoplay off cancels a pending next-detail result instead of opening another player', async t => {
  const pending = deferred(); let details = 0
  const { ui, players } = await setup(t, path => Promise.resolve(path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : ++details === 1 ? show() : pending.promise), { autoplay: true })
  await openShow(ui); selectedEntry(ui).props.onClick(); await flush()
  players[0].ended(); await flush()
  assert.equal(ui.find(node => node.props['data-online-next-loading'] !== undefined) !== undefined, true)
  const toggle = ui.find(node => node.props['data-online-autoplay'] !== undefined)
  toggle.props['onUpdate:modelValue'](false); toggle.props.onChange()
  pending.resolve(show()); await flush()
  assert.equal(players.length, 1)
  assert.equal(ui.find(node => node.props['data-online-next-loading'] !== undefined), undefined)
})

test('clearing history adopts the new scope epoch for later explicit favorite actions', async t => {
  const newer = 'b'.repeat(64), writes = []
  const record = { item: { id: ITEM, source_id: SOURCE_A, external_id: 'show-1', kind: 'tv', title: '合成剧集' }, source: sources.items[0], favorite: true,
    progress: { identity: identity(EP1), position: 5, duration: 24 }, available: true }
  let scope = SCOPE
  const { ui } = await setup(t, async () => sources, { routeQuery: { view: 'records' }, stateRequest: async (_path, options) => {
    if (options?.method === 'DELETE') { writes.push(options); scope = newer; return { deleted: 1, scope_token: newer } }
    if (options?.method === 'PUT') { writes.push(options); return { favorite: false, scope_token: newer } }
    return { items: [record], total: 1, offset: 0, scope_token: scope }
  } })
  ui.find(node => node.props['data-online-history-delete'] === ITEM).props.onClick(); await flush()
  ui.find(node => node.props['data-online-favorite'] === ITEM).props.onClick(); await flush()
  assert.equal(writes[0].headers['X-Online-State-Scope'], SCOPE)
  assert.equal(writes[1].headers['X-Online-State-Scope'], newer)
})

const cacheableSources = (configuration = 'b'.repeat(64), scope = SCOPE) => ({ enabled: true, scope_token: scope,
  items: [{ ...sources.items[0], configuration_token: configuration, capabilities: { browse: true } }] })

function staleBrowse(catalogue) {
  clearOnlineBrowse()
  onlineBrowseMemory.save({ scope: onlineBrowseScope(SCOPE, { mode: 'normal', generation: 1, revision: 0 }),
    source: catalogue.items[0], response: rows, loadedAt: Date.now() - 16 * 60 * 1000 })
}
async function scheduledRefresh() { await new Promise(resolve => setTimeout(resolve, 5)); await flush() }

test('disabling online access clears displayed and pending session caches before reuse', async t => {
  const catalogue = cacheableSources()
  staleBrowse(catalogue)
  const scope = onlineBrowseScope(SCOPE, { mode: 'normal', generation: 1, revision: 0 })
  onlineBrowseMemory.stage(scope, catalogue.items[0], {}, { ...rows, items: [{ ...rows.items[0], title: '待应用' }] })
  assert.equal(onlineBrowseMemory.stats().pages, 1)
  const { ui } = await setup(t, async path => {
    assert.ok(path.endsWith('/sources'), 'Disabled access cannot start a catalogue read')
    return { ...catalogue, enabled: false }
  })
  assert.deepEqual(onlineBrowseMemory.stats(), { pages: 0, bytes: 0 })
  assert.equal(ui.find(node => node.props['data-online-result'] === 'movie-1'), undefined)
  assert.equal(onlineBrowseMemory.last(scope, catalogue.items), null)
})

test('selecting the same verified source cannot disable a due automatic check', async t => {
  const catalogue = cacheableSources()
  staleBrowse(catalogue)
  let checks = 0
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? catalogue : rows,
    { refreshRequest: async () => { checks++; return { status: 'deferred' } } })
  ui.find(node => node.props['data-online-source'] !== undefined).props.onChange()
  await scheduledRefresh()
  assert.equal(checks, 1)
})

test('stale rows stay interactive and background changes require an explicit apply', async t => {
  const catalogue = cacheableSources(), pending = deferred(), calls = []
  staleBrowse(catalogue)
  const { ui } = await setup(t, async path => { calls.push(path); return path.endsWith('/sources') ? catalogue : rows },
    { refreshRequest: (_path, options) => { assert.equal(options.timeout, 10000); return pending.promise } })
  const poster = ui.find(node => node.props['data-online-result'] === 'movie-1')
  assert.ok(poster)
  assert.equal(calls.some(path => path.includes('/browse?')), false)
  await scheduledRefresh()
  assert.ok(ui.find(node => node.props['data-online-background-refreshing'] !== undefined))
  assert.equal(poster.props.disabled, false)
  pending.resolve({ ...rows, source: sources.items[0], configuration_token: catalogue.items[0].configuration_token,
    status: 'ready', items: [{ ...rows.items[0], title: '更新后的电影', remarks: '更新至第3集' }] })
  await flush()
  assert.ok(ui.find(node => node.props['data-online-update-notice'] !== undefined))
  assert.equal(ui.text().includes('更新后的电影'), false)
  assert.equal(ui.find(node => node.props['data-online-result'] === 'movie-1'), poster)
  await ui.find(node => node.props['data-online-apply-update'] !== undefined).props.onClick()
  await flush()
  assert.equal(ui.text().includes('更新后的电影'), true)
  assert.equal(ui.find(node => node.props['data-online-update-notice'] !== undefined), undefined)
  assert.equal(ui.find(node => node.props['data-online-result'] === 'movie-1'), poster)
})

test('unchanged background data renews freshness without replacing the existing card', async t => {
  const catalogue = cacheableSources()
  staleBrowse(catalogue)
  let checks = 0
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? catalogue : rows,
    { refreshRequest: async () => { checks++; return { ...rows, source: sources.items[0],
      configuration_token: catalogue.items[0].configuration_token, status: 'ready' } } })
  const poster = ui.find(node => node.props['data-online-result'] === 'movie-1')
  await scheduledRefresh()
  assert.equal(checks, 1)
  assert.equal(ui.find(node => node.props['data-online-result'] === 'movie-1'), poster)
  assert.equal(ui.find(node => node.props['data-online-update-notice'] !== undefined), undefined)
  const snapshot = onlineBrowseMemory.last(onlineBrowseScope(SCOPE, { mode: 'normal', generation: 1, revision: 0 }), catalogue.items)
  assert.equal(snapshot.stale, false)
})

test('an oversized pending update cannot steal a newer focus after its foreground reread', async t => {
  const catalogue = cacheableSources(), pending = deferred()
  staleBrowse(catalogue)
  const previousDocument = globalThis.document, document = { body: {}, activeElement: null }
  globalThis.document = document
  t.after(() => { if (previousDocument === undefined) delete globalThis.document; else globalThis.document = previousDocument })
  let rereads = 0, queryFocus = 0
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? catalogue : (rereads++, pending.promise),
    { refreshRequest: async () => ({ ...rows, source: sources.items[0], status: 'ready',
      configuration_token: catalogue.items[0].configuration_token,
      items: [{ ...rows.items[0], description: 'x'.repeat(2 * 1024 * 1024) }] }) })
  await scheduledRefresh()
  assert.ok(ui.find(node => node.props['data-online-apply-update'] !== undefined))
  const query = ui.find(node => node.props.id === 'online-query')
  query.isConnected = true; query.focus = () => { queryFocus++; document.activeElement = query }
  document.activeElement = document.body
  const work = ui.find(node => node.props['data-online-apply-update'] !== undefined).props.onClick()
  await flush()
  assert.equal(rereads, 1)
  const newerFocus = { isConnected: true, hasAttribute: () => false, focus() {} }
  document.activeElement = newerFocus
  pending.resolve(rows)
  await work; await flush()
  assert.equal(queryFocus, 0)
  assert.equal(document.activeElement, newerFocus)
})

test('opening a detail cancels the background request and ignores its late response', async t => {
  const catalogue = cacheableSources(), pending = deferred()
  staleBrowse(catalogue)
  let signal
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? catalogue : path.includes('/detail?') ? show() : rows,
    { refreshRequest: (_path, options) => { signal = options.signal; return pending.promise } })
  await scheduledRefresh()
  assert.equal(signal.aborted, false)
  ui.find(node => node.props['data-online-result'] === 'movie-1').props.onClick(); await flush()
  assert.equal(signal.aborted, true)
  pending.resolve({ ...rows, source: sources.items[0], configuration_token: catalogue.items[0].configuration_token,
    status: 'ready', items: [{ ...rows.items[0], title: '迟到内容' }] })
  await flush()
  assert.equal(ui.text().includes('迟到内容'), false)
  assert.ok(ui.find(node => node.props['data-online-detail'] !== undefined))
})

for (const outcome of ['failure', 'deferred']) test(`background ${outcome} keeps the wall without starting a retry loop`, async t => {
  const catalogue = cacheableSources()
  staleBrowse(catalogue)
  let checks = 0
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? catalogue : rows,
    { refreshRequest: async () => { checks++; if (outcome === 'failure') throw { code: 'provider_timeout' }; return { status: 'deferred' } } })
  await scheduledRefresh(); await scheduledRefresh()
  assert.equal(checks, 1)
  assert.ok(ui.find(node => node.props['data-online-result'] === 'movie-1'))
  assert.equal(!!ui.find(node => node.props['data-online-refresh-check-error'] !== undefined), outcome === 'failure')
})

test('warm route reentry verifies sources before restoring the category and page without another provider read', async t => {
  clearOnlineBrowse()
  const catalogue = cacheableSources(), calls = []
  const request = async path => {
    calls.push(path)
    if (path.endsWith('/sources')) return catalogue
    const page = Number(new URL(path, 'https://jzmedia.invalid').searchParams.get('page'))
    return { ...rows, page, page_count: 2, categories: [{ id: '71', name: '都市脑洞' }] }
  }
  const first = await setup(t, request)
  first.ui.find(node => node.props['data-online-category'] === '71').props.onClick(); await flush()
  first.ui.find(node => node.type === 'button' && node.children.some(child => child.text === '下一页')).props.onClick(); await flush()
  first.ui.app.unmount()
  const verified = deferred(), repeatCalls = []
  const second = await setup(t, path => { repeatCalls.push(path); return verified.promise })
  assert.equal(second.ui.text().includes('合成电影'), false, 'no snapshot may render before sources authorization')
  assert.equal(repeatCalls.length, 1)
  verified.resolve(catalogue); await flush()
  assert.equal(second.ui.text().includes('合成电影'), true)
  assert.equal(second.ui.text().includes('第 2 / 2 页'), true)
  assert.equal(second.ui.find(node => node.props['data-online-category'] === '71').props['aria-pressed'], true)
  assert.equal(repeatCalls.length, 1, 'the verified warm page should not download catalogue metadata again')
})

test('source configuration changes and device scope changes reject previous page snapshots', async t => {
  clearOnlineBrowse()
  const first = await setup(t, async path => path.endsWith('/sources') ? cacheableSources() : { ...rows, categories: hierarchy })
  assert.ok(first.ui.find(node => node.props['data-online-channel'] === '20'))
  first.ui.app.unmount()
  for (const catalogue of [cacheableSources('c'.repeat(64)), cacheableSources('b'.repeat(64), 'd'.repeat(64))]) {
    const calls = []
    const next = await setup(t, async path => { calls.push(path); return path.endsWith('/sources') ? catalogue
      : { ...rows, items: [{ ...rows.items[0], title: '重新核对的目录' }] } })
    assert.equal(calls.filter(path => path.includes('/browse?')).length, 1)
    assert.equal(next.ui.text().includes('重新核对的目录'), true)
    assert.equal(next.ui.find(node => node.props['data-online-channel'] === '20'), undefined, 'a new source configuration or viewing scope cannot reuse the old tree')
    next.ui.app.unmount()
  }
})

test('an expired snapshot restores its navigation and fetches current directory data', async t => {
  clearOnlineBrowse()
  const catalogue = cacheableSources()
  onlineBrowseMemory.save({ scope: onlineBrowseScope(SCOPE, { mode: 'normal', generation: 1, revision: 0 }),
    source: catalogue.items[0], categoryId: '71', query: '', loadedAt: Date.now() - 30 * 60 * 1000 - 1,
    response: { ...rows, page: 2, page_count: 2, categories: [{ id: '71', name: '都市脑洞' }] } })
  const calls = []
  const { ui } = await setup(t, async path => { calls.push(path); return path.endsWith('/sources') ? catalogue
    : { ...rows, page: 2, page_count: 2, categories: [{ id: '71', name: '都市脑洞' }] } })
  const request = new URL(calls.find(path => path.includes('/browse?')), 'https://jzmedia.invalid')
  assert.equal(request.searchParams.get('page'), '2')
  assert.equal(request.searchParams.get('category_id'), '71')
  assert.equal(ui.text().includes('第 2 / 2 页'), true)
})

test('explicit refresh keeps the existing wall visible while replacing directory data and retries the posters', async t => {
  clearOnlineBrowse()
  const pending = deferred()
  let reads = 0
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? cacheableSources() : ++reads === 1 ? rows : pending.promise)
  ui.find(node => node.props['data-online-refresh'] !== undefined).props.onClick(); await flush()
  assert.equal(reads, 2, 'explicit refresh bypasses the warm directory snapshot')
  assert.equal(ui.text().includes('合成电影'), true)
  const feedback = ui.find(node => node.props['data-online-loading-feedback'] !== undefined)
  assert.equal(feedback.props.role, 'status')
  assert.equal(feedback.children.some(node => node.props.class === 'jz-spinner'), true)
  assert.equal(ui.find(node => node.props['data-online-refresh'] !== undefined).props['aria-busy'], true)
  assert.equal(ui.find(node => node.props['data-online-result'] === 'movie-1').props.disabled, true)
  pending.resolve({ ...rows, items: [{ ...rows.items[0], title: '新目录片名' }] }); await flush()
  assert.equal(ui.text().includes('新目录片名'), true)
  assert.equal(ui.find(node => node.props['data-online-loading-feedback'] !== undefined), undefined)
  assert.equal(ui.find(node => node.props['data-online-result'] === 'movie-1').props.disabled, false)
})

test('pagination keeps its previous wall and shows the target page with a busy navigation button', async t => {
  clearOnlineBrowse()
  const pending = deferred()
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? cacheableSources()
    : new URL(path, 'https://jzmedia.invalid').searchParams.get('page') === '2' ? pending.promise
      : { ...rows, page_count: 2, total: 40 })
  const next = () => ui.find(node => node.props['data-online-page-next'] !== undefined)
  next().props.onClick(); await flush()
  const feedback = ui.find(node => node.props['data-online-loading-feedback'] !== undefined)
  assert.equal(nodeText(feedback).includes('正在加载第 2 页'), true)
  assert.equal(next().props['aria-busy'], true)
  assert.equal(next().props.disabled, true)
  assert.equal(ui.find(node => node.props['data-online-page-prev'] !== undefined).props['aria-busy'], undefined)
  assert.equal(ui.text().includes('合成电影'), true)
  pending.resolve({ ...rows, page: 2, page_count: 2, total: 40,
    items: [{ ...rows.items[0], external_id: 'movie-2', title: '第二页内容' }] })
  await flush()
  assert.equal(ui.find(node => node.props['data-online-loading-feedback'] !== undefined), undefined)
  assert.equal(next().props['aria-busy'], undefined)
  assert.equal(ui.text().includes('第二页内容'), true)
})

test('locking clears the warm directory and a cancelled update cannot refill it after leaving', async t => {
  clearOnlineBrowse()
  const pending = deferred()
  let reads = 0
  const { ui, cleanup } = await setup(t, async path => path.endsWith('/sources') ? cacheableSources() : ++reads === 1 ? rows : pending.promise)
  ui.find(node => node.props['data-online-refresh'] !== undefined).props.onClick(); await flush()
  await cleanup(); await flush()
  pending.resolve({ ...rows, items: [{ ...rows.items[0], title: '撤销后的旧结果' }] }); await flush()
  ui.app.unmount()
  assert.equal(ui.text().includes('撤销后的旧结果'), false)
  assert.deepEqual(onlineBrowseMemory.stats(), { pages: 0, bytes: 0 })
})

test('new and cached page navigation captures the new render while refresh and detail return preserve position', async t => {
  clearOnlineBrowse()
  const catalogue = cacheableSources()
  let reads = 0
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return catalogue
    if (path.includes('/detail?')) return show()
    reads++
    const params = new URL(path, 'https://jzmedia.invalid').searchParams
    const page = Number(params.get('page')), category = params.get('category_id') || 'initial'
    return { ...rows, page, page_count: 2, items: [{ ...rows.items[0], external_id: category + '-' + page }],
      categories: [{ id: '71', name: '都市脑洞' }] }
  })
  const previousWindow = globalThis.window
  const moves = []
  const viewport = { scrollY: 900, scrollTo(value) { this.scrollY = value.top; moves.push(['restore', value.top]) } }
  globalThis.window = viewport
  t.after(() => { if (previousWindow === undefined) delete globalThis.window; else globalThis.window = previousWindow })
  const root = ui.find(node => node.props['data-online-browser'] !== undefined)
  root.querySelectorAll = () => ui.all().filter(node => node.props['data-online-browse-id'] !== undefined).map(node => ({
    dataset: { onlineBrowseId: node.props['data-online-browse-id'] },
    getBoundingClientRect: () => ({ top: 1200 - viewport.scrollY, bottom: 1400 - viewport.scrollY }),
  }))
  root.scrollIntoView = () => { viewport.scrollY = 1000; moves.push(['top', 1000]) }

  ui.find(node => node.props['data-online-category'] === '71').props.onClick(); await flush()
  let saved = onlineBrowseMemory.last(onlineBrowseScope(SCOPE, { mode: 'normal', generation: 1, revision: 0 }), catalogue.items)
  assert.equal(saved.position.anchor.id, '71-1', 'the new category cannot store the preceding render anchor')
  assert.deepEqual(moves, [['top', 1000]])

  viewport.scrollY = 1300
  ui.find(node => node.type === 'button' && node.children.some(child => child.text === '下一页')).props.onClick(); await flush()
  saved = onlineBrowseMemory.last(onlineBrowseScope(SCOPE, { mode: 'normal', generation: 1, revision: 0 }), catalogue.items)
  assert.equal(saved.position.anchor.id, '71-2')
  assert.equal(moves.filter(([kind]) => kind === 'top').length, 2)

  const before = reads
  viewport.scrollY = 1300
  ui.find(node => node.type === 'button' && node.children.some(child => child.text === '上一页')).props.onClick(); await flush()
  assert.equal(reads, before, 'returning to the previous page uses its verified warm data')
  assert.equal(moves.filter(([kind]) => kind === 'top').length, 3, 'cached pagination still starts at the results top')

  viewport.scrollY = 1100
  ui.find(node => node.props['data-online-refresh'] !== undefined).props.onClick(); await flush()
  assert.equal(viewport.scrollY, 1100, 'explicit refresh preserves the visible poster position')
  assert.equal(moves.filter(([kind]) => kind === 'top').length, 3)
  ui.find(node => node.props['data-online-result'] === '71-1').props.onClick(); await flush()
  viewport.scrollY = 0
  ui.find(node => node.type === 'button' && node.children.some(child => child.text === '返回搜索结果')).props.onClick(); await flush()
  assert.equal(viewport.scrollY, 1100, 'returning from details restores the poster anchor')
})

test('an empty previous result cannot masquerade as a completed search while the next query loads or fails', async t => {
  const pending = deferred()
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return sources
    return path.includes('q=none') ? { ...rows, items: [], total: 0 } : pending.promise
  })
  search(ui, 'none'); await flush()
  assert.ok(ui.text().includes('没有找到相关内容'))
  search(ui, 'next'); await flush()
  assert.ok(ui.text().includes('正在搜索'))
  assert.equal(ui.text().includes('没有找到相关内容'), false)
  pending.reject({ code: 'provider_invalid_response' }); await flush()
  assert.ok(ui.text().includes('搜索失败'))
  assert.equal(ui.text().includes('没有找到相关内容'), false)
})

test('a successful private-session revalidation preserves the selected detail and active player', async t => {
  const calls = [], resumedState = deferred()
  let delayState = false, resumedSignal = null, libraryReads = 0
  const { ui, viewing, players, writers } = await setup(t, async path => {
    calls.push(path)
    return path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : show()
  }, { session: { mode: 'private' }, stateRequest: async (path, options) => {
    if (path.includes('/library?')) { libraryReads++; return { items: [], total: 0, offset: 0, scope_token: SCOPE } }
    if (delayState) { resumedSignal = options.signal; return resumedState.promise }
    return itemState()
  } })
  await openShow(ui)
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players.length, 1)
  const player = ui.find(node => node.props['data-stub-player'] !== undefined)
  viewing.suspended = true; await flush()
  assert.equal(ui.find(node => node.props['data-stub-player'] !== undefined), player)
  assert.equal(writers[0].closes, 0, 'temporary verification cannot close the progress writer or stop playback')
  const previousLibraryReads = libraryReads
  delayState = true
  viewing.suspended = false; await flush()
  assert.ok(resumedSignal)
  assert.equal(resumedSignal.aborted, false)
  assert.equal(libraryReads, previousLibraryReads, 'the selected detail state is refreshed before the secondary shelf')
  resumedState.resolve(itemState({ favorite: true })); await flush()
  assert.equal(resumedSignal.aborted, false)
  assert.equal(libraryReads, previousLibraryReads + 1)
  assert.equal(ui.find(node => node.props['data-stub-player'] !== undefined), player)
  assert.equal(players.length, 1)
  assert.equal(writers[0].closes, 0)
  assert.ok(ui.find(node => node.props['data-online-detail'] !== undefined))
  assert.ok(selectedEntry(ui))
  assert.equal(ui.find(node => node.props['data-online-favorite'] === ITEM).props.disabled, false)
  assert.equal(ui.text().includes('取消收藏'), true, 'the delayed verified detail state must become usable')
  assert.equal(calls.filter(path => path.includes('/detail?')).length, 1, 'an unchanged valid session keeps the selected detail')
})

test('temporary verification cancels an unfinished detail and retries it without accepting its late response', async t => {
  const pending = deferred(), calls = []
  let details = 0
  const { ui, viewing } = await setup(t, async (path, options) => {
    calls.push({ path, signal: options.signal })
    if (path.endsWith('/sources')) return sources
    if (path.includes('/search?')) return rows
    return ++details === 1 ? pending.promise : show()
  }, { session: { mode: 'private' } })
  search(ui, '合成'); await flush()
  ui.find(node => node.props['data-online-result'] === 'movie-1').props.onClick(); await flush()
  viewing.suspended = true; await flush()
  assert.equal(calls.find(call => call.path.includes('/detail?')).signal.aborted, true)
  pending.resolve({ ...show(), item: { ...show().item, title: '失效请求的迟到详情' } }); await flush()
  viewing.suspended = false; await flush()
  assert.equal(details, 2)
  assert.equal(ui.text().includes('失效请求的迟到详情'), false)
  assert.ok(ui.find(node => node.props['data-online-detail'] !== undefined))
  assert.ok(selectedEntry(ui))
})

function hostBlockedShow() {
  const value = multiLineShow()
  value.lines[0].entries[0] = { label: '第1集', supported: false, identity: null, transport: null, reason: 'target_host_not_allowed' }
  return value
}
function hostButton(ui, label) { return ui.find(node => node.type === 'button' && nodeText(node) === label) }
function hostReport(externalId) { return { source_id: SOURCE_A, external_id: externalId, configuration_fingerprint: 'f'.repeat(64),
  missing_hosts: ['cdn.example'], allowed_hosts: ['api.example'], rejected_count: 0 } }

test('missing poster permission is offered once on the current page, and consenting only to artwork refreshes that page', async t => {
  let saved = false
  const pages = [], checks = [], writes = []
  const { ui, navigations } = await setup(t, async path => {
    if (path.endsWith('/sources')) return taxonomySources()
    const result = categoryRows(path)
    pages.push(result.page)
    return { ...result, items: [...result.items, ...['2', '3'].map(id => ({
      ...rows.items[0], external_id: 'movie-' + id, poster_host_blocked: result.page === 2 && !saved,
      poster_path: saved ? '/api/online/catalog/artwork/' + SOURCE_A + '/' + '1'.repeat(32) : '',
    }))] }
  }, { hostRequest: async (path, options) => {
    const body = JSON.parse(options.body)
    if (path.endsWith('/host-check')) {
      checks.push(body)
      return { ...hostReport(body.external_id), missing_hosts: ['cdn.example', 'images.example'], missing_poster_hosts: ['images.example'] }
    }
    writes.push(body); saved = true; return {}
  } })
  const help = () => ui.all().filter(node => node.props['data-online-poster-help'] !== undefined)
  assert.equal(help().length, 0, 'an absent poster without the host-blocked signal needs no authorization')
  await ui.find(node => node.props['data-online-page-next'] !== undefined).props.onClick(); await flush()
  assert.equal(help().length, 1)
  assert.deepEqual(checks, [], 'inline advice never opens a dialog or reads extra metadata by itself')
  await ui.find(node => node.props['data-online-poster-repair'] !== undefined).props.onClick(); await flush()
  assert.deepEqual(checks, [{ external_id: 'movie-2' }])
  assert.deepEqual(ui.all().filter(node => node.props['data-online-host-candidate'] !== undefined).map(input => input.props.value), ['images.example'])
  await hostButton(ui, '确认添加').props.onClick(); await flush()
  assert.deepEqual(writes, [{ hosts: ['images.example'], expected_fingerprint: 'f'.repeat(64) }])
  assert.deepEqual(pages, [1, 2, 2])
  assert.equal(navigations.length, 0)
  assert.equal(help().length, 0)
  assert.equal(ui.find(node => node.props['data-online-host-dialog'] !== undefined), undefined)
})

test('poster-only detail uses inline consent and displays the new artwork while preserving the selected line', async t => {
  let saved = false, checks = 0
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return cacheableSources(saved ? 'c'.repeat(64) : 'a'.repeat(64))
    if (path.includes('/detail?')) return { ...multiLineShow(), poster_host_blocked: !saved,
      poster_path: saved ? '/api/online/catalog/artwork/' + SOURCE_A + '/' + '3'.repeat(32) : '' }
    return rows
  }, { hostRequest: async (path, options) => {
    const body = JSON.parse(options.body)
    if (path.endsWith('/host-check')) {
      checks++
      return { ...hostReport(body.external_id), missing_hosts: ['images.example'], missing_poster_hosts: ['images.example'] }
    }
    saved = true; return {}
  } })
  await openShow(ui)
  chooseDetailLine(ui, ALT_LINE); await flush()
  assert.equal(checks, 0)
  await hostButton(ui, '检查海报主机').props.onClick(); await flush()
  await hostButton(ui, '确认添加').props.onClick(); await flush()
  assert.equal(checks, 1)
  assert.equal(hostButton(ui, '检查海报主机'), undefined)
  assert.equal(ui.find(node => node.props['data-online-line'] === ALT_LINE).props['aria-pressed'], true)
})

test('blocked details remind once; confirmation refreshes configuration without navigation, line loss or autoplay', async t => {
  let configuration = 'a'.repeat(64), checks = 0, writes = 0
  const requests = []
  const { ui, players, navigations } = await setup(t, async path => {
    requests.push(path)
    return path.endsWith('/sources') ? cacheableSources(configuration) : path.includes('/detail?') ? hostBlockedShow() : rows
  }, { hostRequest: async (path, options) => {
    if (path.endsWith('/host-check')) { checks++; return hostReport(JSON.parse(options.body).external_id) }
    writes++; configuration = 'c'.repeat(64); return {}
  } })
  await openShow(ui)
  assert.ok(ui.find(node => node.props['data-online-host-dialog'] !== undefined))
  assert.equal(checks, 1)
  await hostButton(ui, '暂不添加').props.onClick(); await flush()
  chooseDetailLine(ui, LINE); await flush()
  assert.equal(ui.find(node => node.props['data-online-host-dialog'] !== undefined), undefined)
  chooseDetailLine(ui, ALT_LINE); await flush()
  await ui.find(node => node.props['data-online-host-repair'] !== undefined).props.onClick(); await flush()
  assert.equal(checks, 2)
  await hostButton(ui, '确认添加').props.onClick(); await flush()
  assert.equal(writes, 1)
  assert.equal(ui.find(node => node.props['data-online-host-dialog'] !== undefined), undefined)
  assert.equal(ui.find(node => node.props['data-online-line'] === ALT_LINE).props['aria-pressed'], true)
  assert.equal(requests.filter(path => path.endsWith('/sources')).length, 2)
  assert.equal(requests.filter(path => path.includes('/detail?')).length, 2)
  assert.equal(navigations.length, 1, 'opening details records navigation; host repair does not navigate')
  assert.equal(players.length, 0)
  // A partial approval can leave some blocked entries. The new configuration
  // token is still remembered, so returning to this item does not nag again.
  await hostButton(ui, '返回搜索结果').props.onClick(); await flush()
  await openShow(ui)
  assert.equal(ui.find(node => node.props['data-online-host-dialog'] !== undefined), undefined)
  assert.equal(checks, 2)
})

test('host confirmation cannot adopt a changed viewing scope while refreshing the saved source', async t => {
  let saved = false, reads = 0
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return cacheableSources('b'.repeat(64), saved ? 'e'.repeat(64) : SCOPE)
    if (path.includes('/detail?')) { reads++; return hostBlockedShow() }
    return rows
  }, { hostRequest: async (path, options) => {
    if (path.endsWith('/host-check')) return hostReport(JSON.parse(options.body).external_id)
    saved = true; return {}
  } })
  await openShow(ui)
  await hostButton(ui, '确认添加').props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['data-online-host-saved'] !== undefined))
  assert.match(ui.text(), /详情刷新失败/)
  assert.equal(reads, 1, 'a new viewing scope must not read or paint a detail in the old confirmation')
})

test('returning from a blocked detail aborts inspection and ignores its late response', async t => {
  const pending = deferred(); let signal
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/detail?') ? hostBlockedShow() : rows,
    { hostRequest: async (_path, options) => { signal = options.signal; return pending.promise } })
  await openShow(ui)
  assert.ok(signal)
  await hostButton(ui, '返回搜索结果').props.onClick(); await flush()
  assert.equal(signal.aborted, true)
  pending.resolve(hostReport('movie-1')); await flush()
  assert.equal(ui.find(node => node.props['data-online-host-dialog'] !== undefined), undefined)
  assert.equal(ui.find(node => node.props['data-online-host-candidate'] !== undefined), undefined)
})

test('continue watching actively offers host confirmation when the original episode is now blocked', async t => {
  const watched = savedProgress(identity(EP1))
  const record = { item: { id: ITEM, source_id: SOURCE_A, external_id: 'show-1', kind: 'tv', title: '待恢复节目' },
    source: sources.items[0], favorite: false, progress: watched, available: true, reason: '' }
  let checks = 0
  const { ui, players } = await setup(t, async path => path.endsWith('/sources') ? sources : hostBlockedShow(), {
    stateRequest: async path => path.includes('/library?')
      ? { items: [record], total: 1, offset: 0, scope_token: SCOPE }
      : itemState({ last_progress: watched }),
    hostRequest: async (_path, options) => { checks++; return hostReport(JSON.parse(options.body).external_id) },
  })
  await ui.find(node => node.props['data-online-resume'] === ITEM).props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['data-online-host-dialog'] !== undefined))
  assert.equal(checks, 1)
  assert.equal(players.length, 0, 'a blocked resume identity must not silently substitute another episode')
  assert.match(ui.text(), /上次线路或分集已变化/)
})

test('closing host confirmation restores its detail trigger after authorization focus was lost', async t => {
  const { ui, viewing } = await setup(t, async path => path.endsWith('/sources') ? sources : path.includes('/detail?') ? hostBlockedShow() : rows,
    { session: { enabled: true } })
  await openShow(ui)
  await hostButton(ui, '暂不添加').props.onClick(); await flush()
  const previousDocument = globalThis.document, document = { body: {}, activeElement: null, querySelector: () => null }
  globalThis.document = document
  t.after(() => { if (previousDocument === undefined) delete globalThis.document; else globalThis.document = previousDocument })
  const trigger = ui.find(node => node.props['data-online-host-repair'] !== undefined)
  const detailRoot = ui.find(node => node.props['data-online-detail'] !== undefined)
  const title = ui.find(node => node.type === 'h2' && nodeText(node) === '合成剧集')
  const focused = []; let titleFocused = 0
  trigger.isConnected = true
  trigger.focus = options => { focused.push(options); document.activeElement = trigger }
  detailRoot.contains = node => node === trigger
  title.focus = options => { assert.deepEqual(options, { preventScroll: true }); titleFocused++; document.activeElement = title }
  document.activeElement = trigger
  trigger.props.onClick(); await flush()
  viewing.prompt = { purpose: 'unlock' }; await flush()
  document.activeElement = { isConnected: false, focus() { throw new Error('Detached authorization control cannot own focus') } }
  viewing.prompt = null; await flush()
  await hostButton(ui, '暂不添加').props.onClick(); await flush()
  assert.equal(document.activeElement, trigger)
  assert.deepEqual(focused, [{ preventScroll: true }])
  // Saving may remove the original repair banner. A disconnected origin then
  // falls back to the current detail heading, without scrolling the page.
  trigger.props.onClick(); await flush()
  trigger.isConnected = false
  document.activeElement = document.body
  await hostButton(ui, '暂不添加').props.onClick(); await flush()
  assert.equal(document.activeElement, title)
  assert.equal(titleFocused, 1)
})

test('closing host confirmation then immediately changing the item cannot focus the previous detail', async t => {
  const secondId = 'itm_' + '9'.repeat(32)
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return sources
    if (path.includes('/detail?')) {
      if (new URL(path, 'https://jzmedia.invalid').searchParams.get('external_id') !== 'movie-2') return hostBlockedShow()
      const value = show()
      return { ...value, item: { ...value.item, id: secondId, title: '另一节目' }, lines: value.lines.map(line => ({ ...line,
        entries: line.entries.map(entry => ({ ...entry, identity: { ...entry.identity, item_id: secondId } })) })) }
    }
    return { ...rows, items: [...rows.items, { ...rows.items[0], external_id: 'movie-2', title: '另一节目' }] }
  })
  await openShow(ui)
  await hostButton(ui, '暂不添加').props.onClick(); await flush()
  const previousDocument = globalThis.document, document = { body: {}, activeElement: null, querySelector: () => null }
  globalThis.document = document
  t.after(() => { if (previousDocument === undefined) delete globalThis.document; else globalThis.document = previousDocument })
  const trigger = ui.find(node => node.props['data-online-host-repair'] !== undefined)
  const detailRoot = ui.find(node => node.props['data-online-detail'] !== undefined)
  const secondPoster = ui.find(node => node.props['data-online-result'] === 'movie-2')
  let oldFocus = 0
  trigger.isConnected = true; trigger.focus = () => { oldFocus++ }
  detailRoot.contains = node => node === trigger
  document.activeElement = trigger
  trigger.props.onClick(); await flush()
  hostButton(ui, '暂不添加').props.onClick()
  secondPoster.props.onClick()
  await flush()
  assert.equal(oldFocus, 0)
  assert.ok(ui.text().includes('另一节目'))
})

function recordRow(source = sources.items[0], extra = {}) {
  return { item: { id: ITEM, source_id: source.id, external_id: 'show-1', kind: 'tv', title: '续播夹具' },
    source, favorite: true, progress: savedProgress({ ...identity(EP1), source_id: source.id }),
    available: true, episode_label: '第1集', poster_path: '', ...extra }
}
function recordsOpen(ui) { return ui.find(node => node.props['data-online-records-open'] !== undefined) }
function recordsTab(ui, tab) { return ui.find(node => node.props['data-online-library-section'] === tab) }

const RECORD_POSTER = `/api/online/catalog/artwork/${SOURCE_A}/${'c'.repeat(32)}`
function recordArtworkLabels(ui) {
  return ui.all().filter(node => node.props['data-online-artwork-state'] !== undefined
    && node.props['aria-label']?.startsWith('续播夹具，')).map(node => node.props['aria-label'])
}

test('only a matching source, kind and external ID from the current page fill an absent poster', async t => {
  const entry = recordRow()
  const records = [entry, recordRow(sources.items[1]), recordRow(), recordRow()].map((row, index) => ({
    ...row, item: { ...row.item, id: 'itm_' + String(index).repeat(32), ...(index === 2 ? { kind: 'movie' } : {}),
      ...(index === 3 ? { external_id: 'different' } : {}) },
  }))
  const requests = []
  const { ui } = await setup(t, async path => {
    requests.push(path)
    if (path.endsWith('/sources')) return taxonomySources()
    return { ...categoryRows(path), items: [{ ...entry.item, title: '新标题', poster_path: RECORD_POSTER }] }
  }, { stateRequest: async () => ({ items: records, total: records.length, offset: 0, scope_token: SCOPE }) })
  assert.deepEqual(recordArtworkLabels(ui), ['续播夹具，等待加载海报', ...Array(3).fill('续播夹具，暂无海报')])
  assert.equal(requests.length, 2)
  assert.equal(requests.some(path => path.includes('/detail?')), false)
})

test('a cached detail refreshes the shelf through local records without querying provider details', async t => {
  const snapshot = cacheSnapshot(), upstream = []
  snapshot.detail.poster_path = '/api/online/cache/artwork/' + ITEM
  let reads = 0
  const { ui } = await setup(t, async path => {
    upstream.push(path)
    return path.endsWith('/sources') ? taxonomySources() : categoryRows(path)
  }, { cacheRequest: async () => snapshot, stateRequest: async path => {
    if (!path.includes('/library?')) return itemState()
    const row = recordRow(sources.items[0], { cached_poster_path: ++reads > 1 ? snapshot.detail.poster_path : '' })
    return { items: [row], total: 1, offset: 0, scope_token: SCOPE }
  } })
  assert.deepEqual(recordArtworkLabels(ui), ['续播夹具，暂无海报'])
  ui.find(node => node.props['data-online-library-detail'] === ITEM).props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(reads, 2)
  assert.equal(upstream.some(path => path.includes('/detail?')), false)
  assert.deepEqual(recordArtworkLabels(ui), ['续播夹具，等待加载海报'])
})

test('opening a matching detail lets a failed continue card retry even when the renewed lease has the same URL', async t => {
  let reads = 0
  t.mock.method(globalThis, 'fetch', async () => ++reads === 1
    ? new Response(null, { status: 413 }) : new Response('poster', { headers: { 'Content-Type': 'image/webp' } }))
  const { ui } = await setup(t, async path => path.endsWith('/sources') ? sources : { ...show(), poster_path: RECORD_POSTER }, {
    session: { ready: true }, stateRequest: async path => path.includes('/library?')
      ? { items: [recordRow(sources.items[0], { poster_path: RECORD_POSTER })], total: 1, offset: 0, scope_token: SCOPE } : itemState(),
  })
  assert.deepEqual(recordArtworkLabels(ui), ['续播夹具，海报暂时无法加载'])
  ui.find(node => node.props['data-online-library-detail'] === ITEM).props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.ok(ui.find(node => node.type === 'img' && node.props.alt === '续播夹具'))
})

test('simultaneous expired leases cause one local shelf refresh even when a replacement still returns 404', async t => {
  let reads = 0
  const renewed = RECORD_POSTER.replace(/c{32}$/, 'd'.repeat(32)), downloads = []
  t.mock.method(globalThis, 'fetch', async path => {
    downloads.push(path)
    return path === renewed ? new Response('poster', { headers: { 'Content-Type': 'image/webp' } }) : new Response(null, { status: 404 })
  })
  const { ui } = await setup(t, async () => sources, { session: { ready: true }, stateRequest: async () => {
    reads++
    const first = recordRow(sources.items[0], { poster_path: reads > 1 ? renewed : RECORD_POSTER })
    const second = recordRow(sources.items[0], { poster_path: RECORD_POSTER })
    second.item.id = 'itm_' + '9'.repeat(32)
    return { items: [first, second], total: 2, offset: 0, scope_token: SCOPE }
  } })
  await flush()
  await new Promise(resolve => globalThis.setImmediate(resolve))
  await flush()
  assert.equal(reads, 2)
  assert.equal(downloads.filter(path => path === renewed).length, 1)
  assert.equal(downloads.filter(path => path === RECORD_POSTER).length, 3)
  assert.equal(ui.all().filter(node => node.type === 'img').length, 1)
})

for (const fromRecords of [false, true]) {
  test(`opening a detail fills missing record artwork when returning to ${fromRecords ? 'My Records' : 'Continue Watching'}`, async t => {
    const record = recordRow(), detailRequests = [], libraryReads = []
    const { ui, route, players } = await setup(t, async path => {
      if (path.endsWith('/sources')) return taxonomySources()
      if (!path.includes('/detail?')) return categoryRows(path)
      detailRequests.push(path)
      return { ...show(), poster_path: RECORD_POSTER }
    }, {
      routeQuery: fromRecords ? { view: 'records', tab: 'history' } : {},
      stateRequest: async path => {
        if (!path.includes('/library?')) return itemState()
        libraryReads.push(new URL(path, 'https://fixture.invalid').searchParams.get('section'))
        return { items: [{ ...record, poster_path: detailRequests.length ? RECORD_POSTER : '' }], total: 1, offset: 0, scope_token: SCOPE }
      },
    })
    const originalRoute = { ...route.query }
    const expectedLabels = fromRecords ? 2 : 1
    const initialReads = libraryReads.length
    assert.deepEqual(recordArtworkLabels(ui), Array(expectedLabels).fill('续播夹具，暂无海报'))
    ui.all().filter(node => node.props['data-online-library-detail'] === ITEM).at(-1).props.onClick(); await flush()
    if (fromRecords) route.query = originalRoute
    else ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick()
    await flush()
    assert.equal(detailRequests.length, 1)
    assert.equal(players.length, 0)
    assert.deepEqual(libraryReads.slice(initialReads), fromRecords ? ['continue', 'history'] : ['continue'])
    assert.deepEqual(recordArtworkLabels(ui), Array(expectedLabels).fill('续播夹具，等待加载海报'))
  })
}

test('artwork from a different item or source does not trigger a continue refresh', async t => {
  const sameSource = recordRow(), otherSource = recordRow(sources.items[1])
  const records = [{ ...sameSource, item: { ...sameSource.item, id: 'itm_' + '7'.repeat(32) } }, otherSource]
  let reads = 0
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return { ...taxonomySources(), items: [...taxonomySources().items, sources.items[1]] }
    return path.includes('/detail?') ? { ...show(), poster_path: RECORD_POSTER } : categoryRows(path)
  }, { stateRequest: async path => {
    if (!path.includes('/library?')) return itemState()
    reads++
    return { items: records, total: records.length, offset: 0, scope_token: SCOPE }
  } })
  ui.find(node => node.props['data-online-result'] === 'movie-1').props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['data-online-detail'] !== undefined))
  assert.equal(reads, 1)
  assert.deepEqual(recordArtworkLabels(ui), ['续播夹具，暂无海报', '续播夹具，暂无海报'])
})

test('a detail with artwork replaces an in-flight continue read that predates the saved poster', async t => {
  const pending = deferred(), record = recordRow(), signals = []
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return taxonomySources()
    return path.includes('/detail?') ? { ...show(), poster_path: RECORD_POSTER } : categoryRows(path)
  }, { stateRequest: async (path, options) => {
    if (!path.includes('/library?')) return itemState()
    signals.push(options.signal)
    if (signals.length === 1) return pending.promise
    return { items: [{ ...record, poster_path: RECORD_POSTER }], total: 1, offset: 0, scope_token: SCOPE }
  } })
  ui.find(node => node.props['data-online-result'] === 'movie-1').props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(signals.length, 2)
  assert.equal(signals[0].aborted, true)
  pending.resolve({ items: [record], total: 1, offset: 0, scope_token: SCOPE }); await flush()
  assert.deepEqual(recordArtworkLabels(ui), ['续播夹具，等待加载海报'])
})

test('the online continue tip uses this device’s existing records and opens the continue tab', async t => {
  const pending = deferred()
  const { route } = await setup(t, async path => path.endsWith('/sources') ? taxonomySources() : categoryRows(path), {
    stateRequest: async () => pending.promise,
  })
  assert.equal(assistantPage.value.tips.some(tip => tip.id === 'online-continue'), false)
  pending.resolve({ items: [recordRow()], total: 1, offset: 0, scope_token: SCOPE })
  await flush()
  const tip = assistantPage.value.tips.find(item => item.id === 'online-continue')
  assert.ok(tip)
  await tip.run()
  await flush()
  assert.equal(route.query.view, 'records')
  assert.equal(route.query.tab, 'continue')
  assert.equal(assistantPage.value.blocked, true)
})

test('continue shelf and full records own separate requests and a slow shelf cannot cancel favorites', async t => {
  const pending = deferred(), record = recordRow()
  let shelfSignal
  const { ui, route } = await setup(t, async path => path.endsWith('/sources') ? taxonomySources() : categoryRows(path), {
    stateRequest: async (path, options) => {
      if (path.includes('section=continue')) { shelfSignal ||= options.signal; return pending.promise }
      return { items: [record], total: 1, offset: 0, scope_token: SCOPE }
    },
  })
  recordsOpen(ui).props.onClick(); await flush()
  recordsTab(ui, 'favorites').props.onClick(); await flush()
  assert.equal(shelfSignal.aborted, false)
  assert.equal(route.query.view, 'records')
  assert.equal(route.query.tab, 'favorites')
  assert.ok(ui.find(node => node.props['data-online-favorite'] === ITEM))
  pending.resolve({ items: [record], total: 1, offset: 0, scope_token: SCOPE }); await flush()
  assert.equal(route.query.tab, 'favorites')
})

test('records detail and browser navigation restore the original browse source and query', async t => {
  const record = recordRow(sources.items[1]), catalogue = { ...sources, scope_token: SCOPE,
    items: sources.items.map((source, index) => ({ ...source, capabilities: { browse: true }, configuration_token: String(index + 1).repeat(64) })) }
  const { ui, route } = await setup(t, async path => {
    if (path.endsWith('/sources')) return catalogue
    if (path.includes('/detail?')) return { ...show(), source: sources.items[1], item: { ...show().item, source_id: SOURCE_B } }
    return rows
  }, { stateRequest: async path => path.includes('/library?') ? { items: [record], total: 1, offset: 0, scope_token: SCOPE } : itemState() })
  search(ui, '原来的搜索'); await flush()
  recordsOpen(ui).props.onClick(); await flush()
  const recordRoute = { ...route.query }
  ui.find(node => node.props['data-online-library-detail'] === ITEM).props.onClick(); await flush()
  assert.equal(route.query.source, SOURCE_B)
  assert.ok(ui.find(node => node.props['data-online-detail'] !== undefined))
  // Simulate browser Back, then Forward, then the in-page return.
  const detailRoute = { ...route.query }
  route.query = recordRoute; await flush()
  assert.equal(route.query.view, 'records')
  route.query = detailRoute; await flush()
  assert.ok(ui.find(node => node.props['data-online-detail'] !== undefined))
  ui.find(node => node.type === 'button' && nodeText(node) === '返回我的记录').props.onClick(); await flush()
  ui.find(node => node.props['data-online-records-back'] !== undefined).props.onClick(); await flush()
  assert.equal(route.query.source, SOURCE_A)
  assert.equal(ui.find(node => node.props.id === 'online-query').props.value, '原来的搜索')
  assert.equal(route.query.view, undefined)
})

test('server-driven viewing identity changes clear continue content even when the next read fails', async t => {
  let fail = false
  const record = recordRow(sources.items[0], { item: { ...recordRow().item, title: '私人观看内容' } })
  const { ui, viewing } = await setup(t, async path => path.endsWith('/sources') ? taxonomySources() : rows, {
    session: { mode: 'private' }, stateRequest: async () => {
      if (fail) throw { code: 'offline' }
      return { items: [record], total: 1, offset: 0, scope_token: SCOPE }
    },
  })
  assert.ok(ui.text().includes('私人观看内容'))
  fail = true; viewing.mode = 'normal'; viewing.revision++; await flush()
  assert.equal(ui.text().includes('私人观看内容'), false)
})

test('deleting the final record on a page returns to the remaining valid page', async t => {
  let total = 21
  const offsets = [], record = recordRow()
  const { ui } = await setup(t, async () => sources, { routeQuery: { view: 'records', tab: 'history' }, stateRequest: async (path, options) => {
    if (options?.method === 'DELETE') { total = 20; return { deleted: 1, scope_token: SCOPE } }
    const offset = Number(new URL(path, 'https://fixture.invalid').searchParams.get('offset') || 0)
    if (path.includes('section=history')) offsets.push(offset)
    return { items: offset < total ? [record] : [], total, offset, scope_token: SCOPE }
  } })
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  ui.find(node => node.props['data-online-history-delete'] === ITEM).props.onClick(); await flush()
  assert.deepEqual(offsets.slice(-2), [20, 0])
  assert.equal(ui.find(node => node.props['aria-label'] === '在线记录分页'), undefined, 'one remaining page needs no pagination')
})

test('route changes during source loading consume the newest records destination', async t => {
  const pending = deferred(), reads = [], records = []
  const { ui, route } = await setup(t, async path => {
    reads.push(path)
    if (path.endsWith('/sources')) return pending.promise
    return show()
  }, { routeQuery: { source: SOURCE_A, item: 'obsolete-detail' }, stateRequest: async path => {
    records.push(path)
    return { items: [], total: 0, offset: 0, scope_token: SCOPE }
  } })
  route.query = { view: 'records', tab: 'history' }; await flush()
  pending.resolve(taxonomySources()); await flush()
  assert.equal(reads.some(path => path.includes('/detail?')), false)
  assert.ok(records.some(path => path.includes('section=history')))
  assert.equal(recordsTab(ui, 'history').props['aria-pressed'], true)
  assert.equal(ui.find(node => node.props['data-online-records'] !== undefined).parent.props['data-test-visible'], true)
})

test('opening a continue card cancels a pending catalogue page without leaving controls busy', async t => {
  const pending = deferred(), record = recordRow()
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return taxonomySources()
    if (path.includes('/detail?')) return show()
    if (path.includes('page=2')) return pending.promise
    return categoryRows(path)
  }, { stateRequest: async path => path.includes('/library?') ? { items: [record], total: 1, offset: 0, scope_token: SCOPE } : itemState() })
  ui.find(node => node.props['data-online-page-next'] !== undefined).props.onClick(); await flush()
  ui.find(node => node.props['data-online-library-detail'] === ITEM).props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-page-next'] !== undefined).props.disabled, false)
  pending.resolve({ ...rows, page: 2, items: [{ ...rows.items[0], title: '过时的第二页' }] }); await flush()
  assert.equal(ui.text().includes('过时的第二页'), false)
})

for (const unfinished of [false, true]) {
  test(`browser Back during verification restores records instead of the ${unfinished ? 'unfinished' : 'loaded'} detail`, async t => {
    const pending = deferred(), record = recordRow()
    let detailReads = 0
    const recordRoute = { source: SOURCE_A, view: 'records', tab: 'history' }
    const { ui, route, viewing } = await setup(t, async path => {
      if (path.endsWith('/sources')) return taxonomySources()
      if (path.includes('/detail?')) {
        detailReads++
        return unfinished ? pending.promise : show()
      }
      return rows
    }, { routeQuery: recordRoute, stateRequest: async path => path.includes('/library?')
      ? { items: [record], total: 1, offset: 0, scope_token: SCOPE } : itemState() })
    ui.find(node => node.props['data-online-library-detail'] === ITEM).props.onClick(); await flush()
    assert.equal(route.query.item, 'show-1')
    viewing.suspended = true; await flush()
    route.query = { ...recordRoute }; await flush()
    viewing.suspended = false; await flush()
    assert.deepEqual({ ...route.query }, recordRoute)
    assert.equal(detailReads, 1, 'the old detail is not retried over a newer browser destination')
    assert.equal(ui.find(node => node.props['data-online-detail'] !== undefined), undefined)
    assert.equal(ui.find(node => node.props['data-online-records'] !== undefined).parent.props['data-test-visible'], true)
    assert.equal(recordsTab(ui, 'history').props['aria-pressed'], true)
    if (unfinished) {
      pending.resolve({ ...show(), item: { ...show().item, title: '验证前的迟到详情' } }); await flush()
      assert.equal(ui.text().includes('验证前的迟到详情'), false)
      assert.deepEqual({ ...route.query }, recordRoute)
    }
  })
}

test('verification resumes a cancelled source read at the latest browser destination', async t => {
  const pending = deferred(), reads = []
  let sourceReads = 0
  const { ui, route, viewing } = await setup(t, async path => {
    reads.push(path)
    if (path.endsWith('/sources')) return ++sourceReads === 1 ? pending.promise : taxonomySources()
    return show()
  }, { routeQuery: { source: SOURCE_A, item: 'obsolete-detail' } })
  viewing.suspended = true; await flush()
  route.query = { view: 'records', tab: 'favorites' }; await flush()
  viewing.suspended = false; await flush()
  assert.equal(sourceReads, 2, 'the aborted source list needs a fresh read before route restoration')
  assert.equal(reads.some(path => path.includes('/detail?')), false)
  assert.equal(recordsTab(ui, 'favorites').props['aria-pressed'], true)
  assert.equal(ui.find(node => node.props['data-online-records'] !== undefined).parent.props['data-test-visible'], true)
  pending.resolve(taxonomySources()); await flush()
  assert.equal(route.query.item, undefined)
  assert.equal(reads.some(path => path.includes('/detail?')), false)
})

test('reselecting the same source during initial discovery keeps its pending result and clears busy state', async t => {
  const pending = deferred(), reads = []
  const { ui } = await setup(t, async path => {
    reads.push(path)
    return path.endsWith('/sources') ? taxonomySources() : pending.promise
  })
  const browser = () => ui.find(node => node.props['data-online-browser'] !== undefined)
  assert.equal(browser().props['aria-busy'], true)
  const source = ui.find(node => node.props['data-online-source'] !== undefined)
  source.props.onChange(); await flush()
  assert.equal(reads.filter(path => path.includes('/browse?')).length, 1,
    'reselecting the current source neither cancels nor duplicates the pending discovery')
  pending.resolve(rows); await flush()
  assert.equal(browser().props['aria-busy'], false,
    'a no-op selection cannot invalidate the current discovery finalizer')
  assert.ok(ui.find(node => node.props['data-online-result'] === 'movie-1'))
})

test('pressing Enter while initial discovery is busy cannot start a competing search', async t => {
  const pending = deferred(), reads = []
  const { ui } = await setup(t, async path => {
    reads.push(path)
    if (path.endsWith('/sources')) return taxonomySources()
    return path.includes('/browse?') ? pending.promise : rows
  })
  search(ui, '等待中的新搜索'); await flush()
  assert.equal(reads.some(path => path.includes('/search?')), false,
    'the form submit follows the same busy state as its search button')
  pending.resolve(rows); await flush()
  assert.equal(ui.find(node => node.props['data-online-browser'] !== undefined).props['aria-busy'], false)
  search(ui, '等待中的新搜索'); await flush()
  assert.equal(reads.filter(path => path.includes('/search?')).length, 1,
    'the same keyboard action searches normally after discovery finishes')
})

function recordViewport(t) {
  const previousWindow = globalThis.window, previousDocument = globalThis.document
  const viewport = { scrollY: 0, scrollTo({ top }) { this.scrollY = top } }
  const document = { body: {}, activeElement: null }
  globalThis.window = viewport; globalThis.document = document
  t.after(() => {
    if (previousWindow === undefined) delete globalThis.window; else globalThis.window = previousWindow
    if (previousDocument === undefined) delete globalThis.document; else globalThis.document = previousDocument
  })
  const focus = { isConnected: true, disabled: false, count: 0,
    hasAttribute: name => name === 'data-online-library-detail', getAttribute: () => ITEM,
    focus() { this.count++; document.activeElement = this } }
  return { viewport, document, focus }
}

function pagedRecords(reads) {
  return async path => {
    const params = new URL(path, 'https://fixture.invalid').searchParams
    const section = params.get('section'), offset = Number(params.get('offset') || 0)
    reads.push({ section, offset })
    return { items: [recordRow()], total: 60, offset, scope_token: SCOPE }
  }
}

test('browser Back from home restores the records page, scroll and focus', async t => {
  const { viewport, document, focus } = recordViewport(t), reads = []
  const recordRoute = { source: SOURCE_A, view: 'records', tab: 'history' }
  const { ui, route } = await setup(t, async path => path.endsWith('/sources') ? taxonomySources() : rows,
    { routeQuery: recordRoute, stateRequest: pagedRecords(reads) })
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  viewport.scrollY = 640; document.activeElement = focus
  ui.find(node => node.props['data-online-records-back'] !== undefined).props.onClick(); await flush()
  assert.equal(route.query.view, undefined)
  viewport.scrollY = 0; document.activeElement = document.body
  route.query = { ...recordRoute }; await flush()
  assert.equal(reads.filter(read => read.section === 'history').at(-1).offset, 20)
  assert.equal(viewport.scrollY, 640)
  assert.equal(document.activeElement, focus)
  assert.equal(focus.count, 1)
  assert.match(nodeText(ui.find(node => node.props['aria-label'] === '在线记录分页')), /第 2 页/)
})

test('records tabs restore their own page and focus through browser and explicit navigation', async t => {
  const { viewport, document, focus } = recordViewport(t), reads = []
  const historyRoute = { source: SOURCE_A, view: 'records', tab: 'history' }
  const { ui, route } = await setup(t, async path => path.endsWith('/sources') ? taxonomySources() : rows,
    { routeQuery: historyRoute, stateRequest: pagedRecords(reads) })
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  viewport.scrollY = 720; document.activeElement = focus
  recordsTab(ui, 'favorites').props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  viewport.scrollY = 350; document.activeElement = document.body
  focus.isConnected = false
  const replacement = { isConnected: true, disabled: false, count: 0,
    focus() { this.count++; document.activeElement = this } }
  ui.find(node => node.props['data-online-records'] !== undefined).parent.querySelector = selector =>
    selector === `[data-online-library-detail="${ITEM}"]` ? replacement : null
  route.query = { ...historyRoute }; await flush()
  assert.equal(reads.filter(read => read.section === 'history').at(-1).offset, 20)
  assert.equal(viewport.scrollY, 720)
  assert.equal(document.activeElement, replacement, 'a recreated record restores the same item action')
  recordsTab(ui, 'favorites').props.onClick(); await flush()
  assert.equal(reads.filter(read => read.section === 'favorites').at(-1).offset, 40)
  assert.equal(viewport.scrollY, 350)
  assert.equal(route.query.tab, 'favorites')
})

test('viewing mode changes discard records page and focus snapshots even when returning to the earlier mode', async t => {
  const { viewport, document, focus } = recordViewport(t), reads = []
  const { ui, viewing } = await setup(t, async path => path.endsWith('/sources') ? taxonomySources() : rows,
    { routeQuery: { source: SOURCE_A, view: 'records', tab: 'history' }, stateRequest: pagedRecords(reads) })
  ui.find(node => node.type === 'button' && nodeText(node) === '下一页').props.onClick(); await flush()
  viewport.scrollY = 880; document.activeElement = focus
  recordsTab(ui, 'favorites').props.onClick(); await flush()
  document.activeElement = document.body; viewport.scrollY = 0
  viewing.mode = 'private'; await flush()
  viewing.mode = 'normal'; await flush()
  recordsTab(ui, 'history').props.onClick(); await flush()
  assert.equal(reads.filter(read => read.section === 'history').at(-1).offset, 0)
  assert.equal(viewport.scrollY, 0)
  assert.equal(focus.count, 0)
  assert.notEqual(document.activeElement, focus)
})

const SEARCH_SESSION = 'srch_' + '3'.repeat(32)
function progressiveSources() {
  const value = taxonomySources()
  value.items[0].capabilities.search_filters = true
  return value
}
function progressiveRows(conditions = {}, overrides = {}) {
  const items = Array.from({ length: 100 }, (_, index) => ({ ...rows.items[0], external_id: 'progress-' + index,
    title: '渐进结果' + index, category_id: index < 50 ? '71' : '21', year: index % 2 ? '2025' : '2026' }))
    .filter(item => !conditions.category_id || item.category_id === conditions.category_id
      || conditions.category_scope === 'descendants' && conditions.category_id === '58' && item.category_id === '71')
    .filter(item => !conditions.year || item.year === conditions.year)
  const offset = Number(conditions.offset || 0), limit = Number(conditions.limit || 20)
  return { session_id: SEARCH_SESSION, version: 1, source: { id: SOURCE_A, name: '来源 A', provider: 'maccms' },
    configuration_token: 'b'.repeat(64), query: '原片名', status: 'partial', items: items.slice(offset, offset + limit),
    categories: hierarchy, scanned: 100, found: items.length, total: null, has_more: true, can_continue: true,
    error_code: '', validated_at: Date.now(), ...overrides }
}
function progressiveConditions(path, options = {}) {
  return options.body ? JSON.parse(options.body) : Object.fromEntries(new URL(path, 'https://fixture.invalid').searchParams)
}

test('progressive search preserves the submitted keyword and filters while draft edits stay unsubmitted', async t => {
  const calls = []
  const { ui } = await setup(t, async (path, options) => {
    calls.push({ path, options })
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.includes('/search-sessions')) return progressiveRows(progressiveConditions(path, options))
    return categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  assert.equal(calls.filter(call => call.path.endsWith('/search-sessions')).length, 1)
  assert.equal(calls.some(call => call.path.endsWith('/more')), false, 'the initial keyword reads only one source page')
  assert.ok(ui.text().includes('尚未检索完'))
  assert.equal(ui.find(node => node.props['data-online-page-next'] !== undefined), undefined)
  ui.find(node => node.props.id === 'online-query').props.onInput({ target: { value: '尚未提交的新片名' } })
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  let conditions = progressiveConditions(calls.at(-1).path, calls.at(-1).options)
  assert.equal(conditions.category_id, '58'); assert.equal(conditions.category_scope, 'descendants')
  assert.equal(ui.find(node => node.props['data-online-channel'] === '58').props['aria-pressed'], true)
  ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value: '2026' } }); await flush()
  conditions = progressiveConditions(calls.at(-1).path, calls.at(-1).options)
  assert.equal(conditions.category_id, '58'); assert.equal(conditions.year, '2026')
  assert.equal(ui.find(node => node.props.id === 'online-query').props.value, '尚未提交的新片名')
  assert.ok(ui.text().includes('搜索：原片名'))
  assert.equal(calls.filter(call => call.path.endsWith('/search-sessions')).length, 1)
  const before = calls.length
  ui.find(node => node.props['data-online-categories-open'] !== undefined).props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '不限分类').props.onClick(); await flush()
  assert.equal(calls.length, before, 'the draft never replaces a submitted search')
  ui.find(node => node.props['data-online-filters-apply'] !== undefined).props.onClick(); await flush()
  conditions = progressiveConditions(calls.at(-1).path, calls.at(-1).options)
  assert.equal(conditions.category_id, ''); assert.equal(conditions.year, '2026')
  assert.ok(calls.length > before)
  ui.find(node => node.props['aria-label'] === '清除搜索').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props.id === 'online-query').props.value, '')
  assert.equal(ui.find(node => node.props['data-online-search-term'] !== undefined), undefined)
  const browse = new URL(calls.findLast(call => call.path.includes('/browse?')).path, 'https://jzmedia.invalid')
  assert.equal(browse.searchParams.get('year'), '2026')
  assert.equal(browse.searchParams.has('q'), false)
})

test('load more reuses cached matching rows and a partial empty filter requests only one bounded batch', async t => {
  const calls = []
  const { ui } = await setup(t, async (path, options) => {
    calls.push({ path, options })
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.includes('/search-sessions')) return progressiveRows(progressiveConditions(path, options))
    return categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  ui.find(node => node.props['data-online-search-more'] !== undefined).props.onClick(); await flush()
  assert.equal(ui.all().filter(node => node.props['data-online-result'] !== undefined).length, 40)
  assert.equal(calls.some(call => call.path.endsWith('/more')), false, 'the next twenty matches are already in memory')
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  ui.find(node => node.props['data-online-category'] === '72').props.onClick(); await flush()
  assert.equal(calls.filter(call => call.path.endsWith('/more')).length, 1)
  assert.ok(ui.text().includes('尚未找到匹配内容'))
  assert.equal(ui.text().includes('没有找到相关内容'), false)
  assert.ok(ui.text().includes('继续检索'))
  ui.find(node => node.props['data-online-search-more'] !== undefined).props.onClick(); await flush()
  assert.equal(calls.filter(call => call.path.endsWith('/more')).length, 2, 'one click cannot start an automatic full traversal')
})

test('changing a progressive filter cancels a slow batch and ignores its late response', async t => {
  const pending = deferred(), calls = []
  const { ui } = await setup(t, async (path, options) => {
    calls.push({ path, options })
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.endsWith('/more')) return pending.promise
    if (path.includes('/search-sessions')) {
      const conditions = progressiveConditions(path, options)
      if (conditions.year === '2025') return progressiveRows(conditions, { status: 'complete', items: [{ ...rows.items[0], external_id: 'new-year', title: '新筛选内容' }], found: 1, total: 1, has_more: false, can_continue: false })
      return progressiveRows(conditions)
    }
    return categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  ui.find(node => node.props['data-online-category'] === '72').props.onClick(); await flush()
  const slow = calls.find(call => call.path.endsWith('/more'))
  assert.ok(slow)
  const year = ui.find(node => node.props['data-online-year'] !== undefined)
  assert.equal(year.props.disabled, false)
  year.props.onChange({ target: { value: '2025' } }); await flush()
  assert.equal(slow.options.signal.aborted, true)
  assert.ok(ui.text().includes('新筛选内容'))
  pending.resolve(progressiveRows({}, { items: [{ ...rows.items[0], title: '迟到的旧内容' }] })); await flush()
  assert.equal(ui.text().includes('迟到的旧内容'), false)
  assert.ok(ui.text().includes('新筛选内容'))
})

test('an expired progressive session rebuilds once without losing keyword, category or year', async t => {
  let expired = false, creates = 0
  const calls = []
  const { ui } = await setup(t, async (path, options) => {
    calls.push({ path, options })
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.endsWith('/search-sessions')) { creates++; return progressiveRows(progressiveConditions(path, options)) }
    if (path.includes('/search-sessions')) {
      if (expired) { expired = false; throw { code: 'online_search_session_expired', status: 410 } }
      return progressiveRows(progressiveConditions(path, options))
    }
    return categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  expired = true
  ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value: '2026' } }); await flush()
  assert.equal(creates, 2)
  const rebuild = JSON.parse(calls.findLast(call => call.path.endsWith('/search-sessions')).options.body)
  assert.equal(rebuild.q, '原片名'); assert.equal(rebuild.category_id, '58')
  assert.equal(rebuild.category_scope, 'descendants'); assert.equal(rebuild.year, '2026')
  assert.equal(ui.find(node => node.props.id === 'online-query').props.value, '原片名')
  assert.ok(!ui.text().includes('搜索：原片名'))
})

test('an explicit progressive retry resumes a timed-out batch without dropping known matches', async t => {
  let failed = false, moreCalls = 0
  const { ui } = await setup(t, async (path, options) => {
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.includes('/search-sessions')) {
      const conditions = progressiveConditions(path, options)
      if (path.endsWith('/more')) {
        moreCalls++
        if (moreCalls === 1) { failed = true; return progressiveRows(conditions, { status: 'error', items: [], found: 0, error_code: 'provider_timeout' }) }
        failed = false
        return progressiveRows(conditions, { version: 2, status: 'complete', items: [{ ...rows.items[0], external_id: 'recovered', title: '续查成功' }], found: 1, total: 1, has_more: false, can_continue: false })
      }
      return progressiveRows(conditions, failed ? { status: 'error', items: [], found: 0, error_code: 'provider_timeout' } : {})
    }
    return categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  ui.find(node => node.props['data-online-category'] === '72').props.onClick(); await flush()
  assert.equal(moreCalls, 1)
  assert.ok(ui.text().includes('连接视频源超时'))
  ui.find(node => node.type === 'button' && nodeText(node) === '重新加载').props.onClick(); await flush()
  assert.equal(moreCalls, 2)
  assert.ok(ui.text().includes('续查成功'))
  assert.equal(ui.text().includes('连接视频源超时'), false)
})

test('progressive detail return and warm reentry retain appended results and the same session', async t => {
  const calls = []
  const request = async (path, options) => {
    calls.push({ path, options })
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.includes('/search-sessions')) return progressiveRows(progressiveConditions(path, options))
    if (path.includes('/detail?')) return show()
    return categoryRows(path)
  }
  const first = await setup(t, request)
  search(first.ui, '原片名'); await flush()
  first.ui.find(node => node.props['data-online-search-more'] !== undefined).props.onClick(); await flush()
  first.ui.find(node => node.props['data-online-result'] === 'progress-0').props.onClick(); await flush()
  first.ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(first.ui.all().filter(node => node.props['data-online-result'] !== undefined).length, 40)
  assert.ok(first.ui.find(node => node.props['data-online-search-progress'] !== undefined))
  first.ui.app.unmount()
  const before = calls.length
  const second = await setup(t, request)
  assert.equal(calls.length, before + 1, 'warm reentry only revalidates sources')
  assert.equal(second.ui.all().filter(node => node.props['data-online-result'] !== undefined).length, 40)
  assert.equal(second.ui.find(node => node.props.id === 'online-query').props.value, '原片名')
  assert.ok(!second.ui.text().includes('搜索：原片名'))
})

test('unverified sources cannot turn a keyword search into a category browse', async t => {
  const calls = []
  const { ui } = await setup(t, async path => {
    calls.push(path)
    return path.endsWith('/sources') ? taxonomySources() : categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  const before = calls.length
  const channel = ui.find(node => node.props['data-online-channel'] === '58')
  assert.equal(channel.props.disabled, true)
  const filters = ui.find(node => node.props['data-online-categories-open'] !== undefined)
  assert.equal(filters.props.disabled, true)
  filters.props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-categories-dialog'] !== undefined), undefined)
  channel.props.onClick(); await flush()
  assert.equal(calls.length, before)
  assert.equal(ui.find(node => node.props.id === 'online-query').props.value, '原片名')
  assert.ok(ui.text().includes('暂未开放搜索结果筛选'))
})

for (const expireDuringMore of [false, true]) test(`a progressive ${expireDuringMore ? 'POST' : 'GET'} expiry replaces the old prefix before loading a new generation`, async t => {
  let creates = 0, expire = false, moreCalls = 0
  const calls = []
  const newId = 'srch_' + '4'.repeat(32)
  const freshItems = Array.from({ length: 20 }, (_, index) => ({ ...rows.items[0], external_id: 'fresh-' + index, title: '新代结果' + index }))
  const { ui } = await setup(t, async (path, options) => {
    calls.push({ path, options })
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.endsWith('/search-sessions')) {
      creates++
      return progressiveRows(progressiveConditions(path, options), creates > 1
        ? { session_id: newId, status: 'complete', items: freshItems, found: 20, total: 20, has_more: false, can_continue: false } : {})
    }
    if (path.includes('/search-sessions')) {
      const conditions = progressiveConditions(path, options)
      if (path.endsWith('/more')) { moreCalls++; throw { code: 'online_search_session_expired', status: 410 } }
      if (expire && !expireDuringMore) { expire = false; throw { code: 'online_search_session_expired', status: 410 } }
      return progressiveRows(conditions, expire && expireDuringMore ? { items: [], found: Number(conditions.offset) } : {})
    }
    return categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  ui.find(node => node.props['data-online-search-more'] !== undefined).props.onClick(); await flush()
  assert.equal(ui.all().filter(node => node.props['data-online-result'] !== undefined).length, 40)
  expire = true
  ui.find(node => node.props['data-online-search-more'] !== undefined).props.onClick(); await flush()
  assert.equal(creates, 2)
  assert.equal(moreCalls, expireDuringMore ? 1 : 0)
  assert.equal(ui.all().filter(node => node.props['data-online-result'] !== undefined).length, 20)
  assert.equal(ui.find(node => node.props['data-online-result'] === 'progress-0'), undefined)
  assert.ok(ui.find(node => node.props['data-online-result'] === 'fresh-0'))
  const recreated = JSON.parse(calls.findLast(call => call.path.endsWith('/search-sessions')).options.body)
  assert.equal(recreated.offset, 0); assert.equal(recreated.q, '原片名')
})

test('retrying a terminal first-page search failure creates a fresh session', async t => {
  let creates = 0
  const calls = []
  const { ui } = await setup(t, async (path, options) => {
    calls.push({ path, options })
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.endsWith('/search-sessions')) {
      creates++
      return progressiveRows(progressiveConditions(path, options), creates === 1
        ? { version: 0, status: 'error', items: [], scanned: 0, found: 0, has_more: false, can_continue: false, error_code: 'online_search_results_changed' }
        : {})
    }
    return categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  assert.ok(ui.text().includes('搜索结果已变化'))
  ui.find(node => node.type === 'button' && nodeText(node) === '重新加载').props.onClick(); await flush()
  assert.equal(creates, 2)
  assert.equal(JSON.parse(calls.findLast(call => call.path.endsWith('/search-sessions')).options.body).refresh, true)
  assert.ok(ui.find(node => node.props['data-online-result'] === 'progress-0'))
})

test('a failed progressive refresh preserves the displayed prefix and retries a fresh generation', async t => {
  let failRefresh = true, refreshCalls = 0
  const { ui } = await setup(t, async (path, options) => {
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.includes('/search-sessions')) {
      const conditions = progressiveConditions(path, options)
      if (path.endsWith('/search-sessions') && conditions.refresh) {
        refreshCalls++
        if (failRefresh) return progressiveRows(conditions, { session_id: 'srch_' + '5'.repeat(32), version: 0, status: 'error', items: [], scanned: 0, found: 0, error_code: 'provider_timeout' })
      }
      return progressiveRows(conditions)
    }
    return categoryRows(path)
  })
  search(ui, '原片名'); await flush()
  ui.find(node => node.props['data-online-search-more'] !== undefined).props.onClick(); await flush()
  assert.equal(ui.all().filter(node => node.props['data-online-result'] !== undefined).length, 40)
  ui.find(node => node.props['data-online-refresh'] !== undefined).props.onClick(); await flush()
  assert.equal(refreshCalls, 1)
  assert.equal(ui.all().filter(node => node.props['data-online-result'] !== undefined).length, 40)
  assert.ok(ui.text().includes('连接视频源超时'))
  failRefresh = false
  ui.find(node => node.type === 'button' && nodeText(node) === '重试').props.onClick(); await flush()
  assert.equal(refreshCalls, 2)
  assert.equal(ui.all().filter(node => node.props['data-online-result'] !== undefined).length, 20)
  assert.equal(ui.text().includes('连接视频源超时'), false)
})

test('submitting a keyword from a browse root upgrades the search range to all descendants', async t => {
  const calls = []
  const { ui } = await setup(t, async (path, options) => {
    calls.push({ path, options })
    if (path.endsWith('/sources')) return progressiveSources()
    if (path.includes('/search-sessions')) return progressiveRows(progressiveConditions(path, options))
    return categoryRows(path)
  })
  ui.find(node => node.props['data-online-channel'] === '58').props.onClick(); await flush()
  ui.find(node => node.props['data-online-category'] === '58').props.onClick(); await flush()
  assert.equal(new URL(calls.at(-1).path, 'https://fixture.invalid').searchParams.get('category_id'), '58')
  search(ui, '原片名'); await flush()
  const body = JSON.parse(calls.findLast(call => call.path.endsWith('/search-sessions')).options.body)
  assert.equal(body.category_id, '58'); assert.equal(body.category_scope, 'descendants')
})

const cachedEpisode = (ep, state = 'ready') => ({ id: 'cache_' + ep, task_id: 'cache_' + ep, identity: identity(ep), label: ep === EP1 ? '第1集' : '第2集', line_label: '同一线路', state,
  downloaded_bytes: 1024, total_bytes: 1024, completed_resources: 1, total_resources: 1, speed_bytes_per_second: 0, error_code: '' })
function cacheSnapshot(entries = [cachedEpisode(EP1)]) { return { external_id: 'movie-1', detail: show(), entries } }
for (const local of [false, true]) {
  test(`${local ? 'cached' : 'online'} autoplay stops but keeps the picker usable when the playing line disappears`, async t => {
    const other = multiLineShow()
    other.lines.shift()
    let reads = 0
    const refreshed = { ...cacheSnapshot(), detail: other, entries: [
      { ...cachedEpisode(EP1), identity: other.lines[0].entries[0].identity },
    ] }
    const { ui, players } = await setup(t, async path => {
      if (path.endsWith('/sources')) return sources
      if (path.includes('/search?')) return rows
      return ++reads === 1 ? show() : other
    }, {
      autoplay: true,
      ...local && {
        routeQuery: { view: 'cache', cache_item: ITEM },
        cacheRequest: async path => path === CACHE_ITEMS ? cacheListing() : ++reads === 1 ? cacheSnapshot() : refreshed,
      },
    })
    if (!local) await openShow(ui)
    selectedEntry(ui).props.onClick(); await flush()
    await players[0].ended(); await flush()
    assert.equal(players.length, 1)
    assert.ok(ui.text().includes('线路或分集已变化'))
    assert.equal(ui.find(node => node.props['data-online-line'] === ALT_LINE).props['aria-pressed'], true)
    assert.ok(selectedEntry(ui))
    assert.ok(!ui.find(node => node.props['data-online-cache-network-confirm'] !== undefined))
  })
}
function cacheListing(entries = [cachedEpisode(EP1)]) { return { enabled: true,
  items: [{ item_id: ITEM, source_id: SOURCE_A, external_id: 'movie-1', title: '合成剧集', source_name: '来源 A', ready_count: entries.filter(entry => entry.state === 'ready').length, total_count: entries.length, entries }] } }

test('opening the cache picker twice waits for the same fresh task list before allowing selection', async t => {
  const refresh = deferred()
  let reads = 0
  const { ui } = await setup(t, async () => { throw new Error('no provider reads') }, {
    routeQuery: { view: 'cache', cache_item: ITEM },
    cacheRequest: async path => {
      assert.equal(path, '/api/online/cache/items/' + ITEM)
      return ++reads === 1 ? cacheSnapshot() : refresh.promise
    },
  })
  const open = () => ui.find(node => node.props['data-online-cache-create'] !== undefined)
  const picker = () => ui.find(node => node.props['data-online-cache-dialog'] !== undefined)
  open().props.onClick(); open().props.onClick(); await flush()
  assert.equal(reads, 2)
  assert.equal(open().props['aria-disabled'], true)
  assert.equal(open().props.disabled, false, 'keep the dialog trigger focusable while waiting')
  assert.equal(picker(), undefined)
  refresh.resolve(cacheSnapshot([cachedEpisode(EP1), cachedEpisode(EP2, 'queued')]))
  await flush()
  assert.ok(picker())
  assert.equal(ui.find(node => node.props['data-online-cache-select'] === 1).props.disabled, true)
})

test('a successful retry remains queued if refreshing the cache snapshot fails', async t => {
  const failed = cachedEpisode(EP1, 'failed')
  let reads = 0
  const { ui } = await setup(t, async () => { throw new Error('no provider reads') }, {
    routeQuery: { view: 'cache', cache_item: ITEM },
    cacheRequest: async path => {
      if (path === '/api/online/cache/tasks/retry') return { results: [{ id: failed.task_id, retried: true, error_code: '' }] }
      assert.equal(path, '/api/online/cache/items/' + ITEM)
      if (++reads > 1) throw { status: 503 }
      return cacheSnapshot([failed])
    },
  })
  const retry = () => ui.find(node => node.props['data-online-cache-retry'] === 'line')
  await retry().props.onClick(); await flush()
  assert.equal(reads, 2)
  assert.equal(retry(), undefined)
  assert.ok(ui.find(node => node.props['data-online-entry-cache'] === 'queued'))
  assert.match(ui.text(), /已重新排队 1 项/)
  assert.match(ui.text(), /暂时无法刷新缓存状态/)
})

test('retrying the default line keeps the receipt when history later suggests a different cached line', async t => {
  const history = deferred(), retry = deferred()
  const failed = cachedEpisode(EP2, 'failed')
  const other = { ...cachedEpisode(EP1), id: 'cache_alt', task_id: 'task_alt', identity: { ...identity(EP1), line_id: ALT_LINE } }
  let signal
  const { ui, players } = await setup(t, async () => { throw new Error('no provider reads') }, {
    routeQuery: { view: 'cache', cache_item: ITEM },
    stateRequest: async path => path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE } : history.promise,
    cacheRequest: async (path, options) => {
      if (path === '/api/online/cache/items/' + ITEM) {
        return { ...cacheSnapshot([cachedEpisode(EP1), signal ? cachedEpisode(EP2, 'queued') : failed, other]), detail: multiLineShow() }
      }
      assert.equal(path, '/api/online/cache/tasks/retry')
      assert.deepEqual(JSON.parse(options.body).ids, [failed.task_id])
      signal = options.signal
      return retry.promise
    },
  })
  ui.find(node => node.props['data-online-cache-retry'] === 'line').props.onClick(); await flush()
  history.resolve(itemState({ last_progress: savedProgress(other.identity) })); await flush()
  assert.equal(ui.find(node => node.props['data-online-line'] === LINE).props['aria-pressed'], true)
  assert.equal(signal.aborted, false)
  retry.resolve({ results: [{ id: failed.task_id, retried: true, error_code: '' }] }); await flush()
  assert.match(ui.text(), /已重新排队 1 项/)
  assert.ok(ui.find(node => node.props['data-online-entry-cache'] === 'queued'))
  assert.equal(players.length, 0)
})

test('a late cached resume record cannot undo a manual line change or abort its batch retry', async t => {
  const history = deferred(), retry = deferred()
  const other = { ...cachedEpisode(EP1, 'failed'), id: 'cache_alt', task_id: 'task_alt', identity: { ...identity(EP1), line_id: ALT_LINE } }
  let signal
  const { ui, players } = await setup(t, async () => { throw new Error('no provider reads') }, {
    routeQuery: { view: 'cache', cache_item: ITEM },
    stateRequest: async path => path.includes('/library?') ? { items: [], total: 0, offset: 0, scope_token: SCOPE } : history.promise,
    cacheRequest: async (path, options) => {
      if (path === '/api/online/cache/items/' + ITEM) return { ...cacheSnapshot([cachedEpisode(EP1), other]), detail: multiLineShow() }
      assert.equal(path, '/api/online/cache/tasks/retry')
      signal = options.signal
      return retry.promise
    },
  })
  chooseDetailLine(ui, ALT_LINE); await flush()
  ui.find(node => node.props['data-online-cache-retry'] === 'line').props.onClick(); await flush()
  history.resolve(itemState({ last_progress: savedProgress(identity(EP1)) })); await flush()
  assert.equal(ui.find(node => node.props['data-online-line'] === ALT_LINE).props['aria-pressed'], true)
  assert.equal(signal.aborted, false)
  retry.resolve({ results: [{ id: other.task_id, retried: true, error_code: '' }] }); await flush()
  assert.match(ui.text(), /已重新排队 1 项/)
  assert.equal(players.length, 0)
})

test('a late batch retry cannot overwrite another line’s busy state or refresh a locked detail', async t => {
  const first = cachedEpisode(EP1, 'failed')
  const other = { ...first, id: 'cache_alt', task_id: 'task_alt', identity: { ...first.identity, line_id: ALT_LINE } }
  const writes = []
  let reads = 0
  const { ui, viewing } = await setup(t, async () => { throw new Error('no provider reads') }, {
    routeQuery: { view: 'cache', cache_item: ITEM }, cacheRequest: async (path, options) => {
      if (path === '/api/online/cache/items/' + ITEM) {
        reads++
        return { ...cacheSnapshot([first, other]), detail: multiLineShow() }
      }
      const pending = deferred()
      writes.push({ pending, signal: options.signal, ids: JSON.parse(options.body).ids })
      return pending.promise
    },
  })
  const retry = () => ui.find(node => node.props['data-online-cache-retry'] === 'line')
  const complete = write => write.pending.resolve({ results: write.ids.map(id => ({ id, retried: true, error_code: '' })) })
  retry().props.onClick(); await flush()
  assert.equal(retry().props.disabled, true)
  chooseDetailLine(ui, ALT_LINE); await flush()
  assert.equal(writes[0].signal.aborted, true)
  assert.equal(retry().props.disabled, false)
  retry().props.onClick(); await flush()
  assert.deepEqual(writes.map(write => write.ids), [[first.task_id], [other.task_id]])
  complete(writes[0]); await flush()
  assert.equal(retry().props.disabled, true)
  assert.doesNotMatch(ui.text(), /已重新排队/)
  viewing.locallyLocked = true; await flush()
  assert.equal(writes[1].signal.aborted, true)
  complete(writes[1]); await flush()
  assert.equal(reads, 1)
  assert.doesNotMatch(ui.text(), /已重新排队|合成剧集/)
})

test('detail progress retries a failed read, shows the active episode and stops polling when ready', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const active = { ...cachedEpisode(EP2, 'downloading'), total_bytes: null, completed_resources: 3, total_resources: 4 }
  let polls = 0
  const { ui } = await setup(t, async () => { throw new Error('no provider reads') }, {
    routeQuery: { view: 'cache', cache_item: ITEM }, cacheRequest: async path => {
      if (path === '/api/online/cache/items/' + ITEM) return cacheSnapshot([cachedEpisode(EP2, 'queued')])
      assert.equal(path, '/api/online/cache/items/' + ITEM + '/progress')
      if (++polls === 1) throw { status: 503 }
      return { enabled: true, item_id: ITEM, entries: [polls === 2 ? active : cachedEpisode(EP2)] }
    },
  })
  const tick = async () => { t.mock.timers.tick(2000); await flush() }
  assert.match(ui.text(), /等待缓存/)
  await tick()
  assert.match(ui.text(), /暂时无法更新缓存进度/)
  await tick()
  assert.match(ui.text(), /正在缓存 · 第2集 · 同一线路75%/)
  assert.doesNotMatch(ui.text(), /暂时无法更新缓存进度/)
  await tick()
  assert.equal(ui.find(node => node.props['data-online-cache-progress'] !== undefined), undefined)
  assert.ok(ui.find(node => node.props['data-online-entry-cache'] === 'ready'))
  await tick()
  assert.equal(polls, 3)
})

test('leaving cache detail cancels the progress read and keeps late data off the poster wall', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const pending = deferred()
  let signal, polls = 0
  const { ui, route } = await setup(t, async () => { throw new Error('no provider reads') }, {
    routeQuery: { view: 'cache', cache_item: ITEM }, cacheRequest: async (path, options) => {
      if (path === CACHE_ITEMS) return cacheListing()
      if (!path.endsWith('/progress')) return cacheSnapshot([cachedEpisode(EP1, 'downloading')])
      polls++; signal = options.signal
      return pending.promise
    },
  })
  t.mock.timers.tick(2000); await flush()
  assert.equal(signal.aborted, false)
  route.query = { view: 'cache' }; await flush()
  assert.equal(signal.aborted, true)
  pending.resolve({ item_id: ITEM, entries: [cachedEpisode(EP2, 'downloading')] }); await flush()
  t.mock.timers.tick(4000); await flush()
  assert.equal(polls, 1)
  assert.equal(ui.find(node => node.props['data-online-cache-progress'] !== undefined), undefined)
})

test('a fully cached weekly series can explicitly reload its episodes without starting playback or losing the offline list on failure', async t => {
  const snapshot = cacheSnapshot()
  snapshot.detail.lines[0].entries.pop()
  snapshot.detail.weekly_clicks = 1245
  let detailReads = 0
  const { ui, players } = await setup(t, async path => {
    if (path.endsWith('/sources')) return sources
    if (path.includes('/detail?')) {
      if (++detailReads === 1) throw { code: 'provider_timeout' }
      return { ...show(), weekly_clicks: 4367 }
    }
    return rows
  }, { cacheRequest: async () => snapshot })
  await openShow(ui)
  const live = () => ui.find(node => node.props['data-online-live-episodes'] !== undefined)
  assert.equal(detailReads, 0); assert.equal(selectedEntry(ui, '第2集'), undefined)
  const detail = () => nodeText(ui.find(node => node.props['data-online-detail'] !== undefined))
  assert.match(detail(), /周点击 1,245.*来自保存时的快照/)
  await live().props.onClick(); await flush()
  assert.ok(ui.text().includes('仍显示缓存分集')); assert.ok(selectedEntry(ui))
  assert.match(detail(), /周点击 1,245.*来自保存时的快照/)
  await live().props.onClick(); await flush()
  assert.ok(selectedEntry(ui, '第2集')); assert.equal(players.length, 0)
  assert.match(detail(), /周点击 4,367/)
  assert.doesNotMatch(detail(), /1,245|来自保存时的快照/)
  assert.equal(detailReads, 2)
})

test('leaving a cached detail discards the pending live episode list', async t => {
  const gate = deferred()
  const { ui, players } = await setup(t, async path => {
    if (path.endsWith('/sources')) return sources
    if (path.includes('/detail?')) return gate.promise
    return rows
  }, { cacheRequest: async () => cacheSnapshot() })
  await openShow(ui)
  const loading = ui.find(node => node.props['data-online-live-episodes'] !== undefined).props.onClick()
  await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick()
  await flush()
  gate.resolve(show()); await loading; await flush()
  assert.ok(ui.find(node => node.props['data-online-result'] !== undefined))
  assert.equal(ui.find(node => node.props['data-online-detail'] !== undefined), undefined)
  assert.equal(players.length, 0)
})

test('a bookmarked cache detail opens and plays without reading sources or any upstream catalogue', async t => {
  const upstream = [], cached = []
  const { ui, players } = await setup(t, async path => { upstream.push(path); throw { code: 'provider_timeout' } }, {
    routeQuery: { view: 'cache', cache_item: ITEM }, cacheRequest: async path => { cached.push(path); return path === CACHE_ITEMS ? cacheListing() : cacheSnapshot() },
  })
  assert.ok(ui.find(node => node.props['data-online-cache-detail-note'] !== undefined))
  assert.deepEqual(upstream, [])
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players.length, 1)
  assert.deepEqual(players[0].props.onlineIdentity, identity(EP1))
  assert.equal(players[0].props.cacheOnly, true)
  players[0].close(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回本地缓存').props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['data-online-cache-view'] !== undefined))
  assert.deepEqual(upstream, [])
  assert.ok(cached.includes(CACHE_ITEMS))
})

test('search opens a saved snapshot first and local autoplay asks before connecting for an uncached next episode', async t => {
  const upstream = []
  const { ui, players } = await setup(t, async path => { upstream.push(path); return path.endsWith('/sources') ? sources : path.includes('/search?') ? rows : show() }, {
    autoplay: true, cacheRequest: async () => cacheSnapshot(),
  })
  await openShow(ui)
  assert.equal(upstream.some(path => path.includes('/detail?')), false)
  selectedEntry(ui).props.onClick(); await flush()
  await players[0].ended(); await flush()
  assert.equal(players.length, 1)
  assert.ok(ui.find(node => node.props['data-online-cache-network-confirm'] !== undefined))
  assert.equal(upstream.some(path => path.includes('/detail?')), false)
  await ui.find(node => node.props['data-online-cache-network-confirm'] !== undefined).props.onClick(); await flush()
  assert.equal(upstream.filter(path => path.includes('/detail?')).length, 1)
  assert.equal(players.length, 2)
  assert.deepEqual(players[1].props.onlineIdentity, identity(EP2))
  assert.equal(players[1].props.cacheOnly, false)
})

test('a failed cache refresh keeps ready episodes playable offline until their removal is confirmed', async t => {
  const upstream = []
  let refreshError
  const { ui, players } = await setup(t, async path => { upstream.push(path); throw { code: 'provider_timeout' } }, {
    routeQuery: { view: 'cache', cache_item: ITEM },
    cacheRequest: async () => { if (refreshError) throw refreshError; return cacheSnapshot() },
  })
  const refresh = () => ui.find(node => node.type === 'button' && nodeText(node).includes('刷新缓存状态')).props.onClick()
  refreshError = { status: 503 }
  await refresh(); await flush()
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players.length, 1)
  assert.equal(players[0].props.cacheOnly, true)
  players[0].close(); await flush()
  refreshError = { status: 404, code: 'online_cache_item_not_found' }
  await refresh(); await flush()
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players.length, 1)
  assert.ok(ui.find(node => node.props['data-online-cache-network-confirm'] !== undefined))
  assert.deepEqual(upstream, [])
})

test('local autoplay reads only the current snapshot and advances once to an exact ready episode', async t => {
  const upstream = [], cached = []
  const { ui, players } = await setup(t, async path => { upstream.push(path); throw { code: 'provider_timeout' } }, {
    autoplay: true, routeQuery: { view: 'cache', cache_item: ITEM }, cacheRequest: async path => { cached.push(path); return cacheSnapshot([cachedEpisode(EP1), cachedEpisode(EP2)]) },
  })
  selectedEntry(ui).props.onClick(); await flush()
  await players[0].ended(); await flush()
  assert.equal(players.length, 2)
  assert.deepEqual(players[1].props.onlineIdentity, identity(EP2))
  assert.equal(cached.filter(path => path.endsWith('/items/' + ITEM)).length, 2)
  assert.deepEqual(upstream, [])
})

test('leaving an unfinished local detail invalidates its late snapshot and restores the cache list', async t => {
  const pending = deferred()
  const { ui, route, players } = await setup(t, async () => { throw { code: 'provider_timeout' } }, {
    routeQuery: { view: 'cache', cache_item: ITEM }, cacheRequest: async path => path === CACHE_ITEMS ? cacheListing() : pending.promise,
  })
  route.query = { view: 'cache' }; await flush()
  pending.resolve(cacheSnapshot()); await flush()
  assert.equal(ui.find(node => node.props['data-online-detail'] !== undefined), undefined)
  assert.ok(ui.find(node => node.props['data-online-cache-view'] !== undefined))
  assert.equal(players.length, 0)
})

test('a disabled online service permits opening a cached snapshot but cannot start local or network playback', async t => {
  const { ui, players } = await setup(t, async () => { throw new Error('no upstream catalogue expected') }, {
    routeQuery: { view: 'cache', cache_item: ITEM }, cacheRequest: async () => ({ ...cacheSnapshot(), enabled: false }),
  })
  assert.match(ui.text(), /在线点播已关闭，可删除缓存/)
  assert.equal(primaryPlay(ui).props.disabled, true)
  assert.equal(selectedEntry(ui).props.disabled, true)
  assert.equal(ui.find(node => node.props['data-online-cache-create'] !== undefined).props.disabled, true)
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players.length, 0)
  assert.equal(ui.find(node => node.props['data-online-cache-network-confirm'] !== undefined), undefined)
})

test('verification of a cached search detail never fetches related content from its provider', async t => {
  const related = [], upstream = []
  const { ui, viewing } = await setup(t, async path => {
    upstream.push(path)
    if (path.endsWith('/sources')) return { ...sources, items: sources.items.map(source => ({ ...source, capabilities: { related: true } })) }
    if (path.includes('/search?')) return rows
    throw new Error('No provider detail expected')
  }, { cacheRequest: async () => cacheSnapshot(), session: { mode: 'private' },
    relatedRequest: async path => { related.push(path); throw new Error('No provider recommendations expected') } })
  await openShow(ui)
  assert.deepEqual(related, [])
  const before = [...upstream]
  viewing.suspended = true; await flush()
  viewing.suspended = false; await flush()
  assert.ok(ui.find(node => node.props['data-online-cache-detail-note'] !== undefined))
  assert.deepEqual(related, [])
  assert.deepEqual(upstream, before)
})

test('verification retries an unfinished bookmarked cache detail by its item identity', async t => {
  const pending = deferred(), calls = [], upstream = []
  let reads = 0
  const { ui, viewing, players } = await setup(t, async path => { upstream.push(path); throw new Error('No provider request expected') }, {
    routeQuery: { view: 'cache', cache_item: ITEM }, session: { mode: 'private' },
    cacheRequest: async (path, options) => {
      calls.push({ path, signal: options.signal })
      if (path === CACHE_ITEMS) return cacheListing()
      assert.equal(path, '/api/online/cache/items/' + ITEM)
      return ++reads === 1 ? pending.promise : cacheSnapshot()
    },
  })
  viewing.suspended = true; await flush()
  assert.equal(calls.find(call => call.path.endsWith('/items/' + ITEM)).signal.aborted, true)
  const stale = cacheSnapshot()
  stale.detail.item.title = '失效请求的迟到缓存'
  pending.resolve(stale); await flush()
  viewing.suspended = false; await flush()
  assert.equal(reads, 2)
  assert.ok(ui.find(node => node.props['data-online-cache-detail-note'] !== undefined))
  assert.equal(ui.text().includes('失效请求的迟到缓存'), false)
  assert.deepEqual(upstream, [])
  selectedEntry(ui).props.onClick(); await flush()
  assert.equal(players[0].props.cacheOnly, true)
})

test('a newer cache bookmark during source verification resumes through the local entry point', async t => {
  const pending = deferred(), upstream = [], cached = []
  const { ui, viewing, route } = await setup(t, async path => { upstream.push(path); return pending.promise }, {
    session: { mode: 'private' }, cacheRequest: async path => { cached.push(path); return path === CACHE_ITEMS ? cacheListing() : cacheSnapshot() },
  })
  viewing.suspended = true; await flush()
  route.query = { view: 'cache', cache_item: ITEM }; await flush()
  pending.resolve(sources); await flush()
  viewing.suspended = false; await flush()
  assert.ok(ui.find(node => node.props['data-online-cache-detail-note'] !== undefined))
  assert.ok(cached.includes('/api/online/cache/items/' + ITEM))
  assert.deepEqual(upstream, ['/api/online/catalog/sources'])
})

test('opening local cache while sources are pending does not leave online browsing stuck on return', async t => {
  const pending = deferred(), upstream = []
  let reads = 0
  const { ui } = await setup(t, async path => {
    upstream.push(path)
    if (path.endsWith('/sources')) return ++reads === 1 ? pending.promise : sources
    return rows
  }, { cacheRequest: async path => path === CACHE_ITEMS ? cacheListing() : cacheSnapshot() })
  ui.find(node => node.props['data-online-cache-open'] !== undefined).props.onClick(); await flush()
  ui.find(node => node.props['data-online-cache-detail'] === ITEM).props.onClick(); await flush()
  pending.resolve(sources); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回本地缓存').props.onClick(); await flush()
  ui.find(node => node.type === 'button' && nodeText(node) === '返回在线浏览').props.onClick(); await flush()
  assert.equal(reads, 2)
  assert.equal(ui.text().includes('正在加载视频源'), false)
  assert.ok(ui.find(node => node.props.id === 'online-source'))
  assert.equal(upstream.filter(path => path.endsWith('/sources')).length, 2)
})

test('returning from a cache detail restores the list and URL while a refresh is pending', async t => {
  const pending = deferred()
  let listReads = 0
  const { ui, route } = await setup(t, async () => { assert.fail('no provider read expected') }, {
    routeQuery: { view: 'cache' }, cacheRequest: async path => {
      if (path === CACHE_ITEMS) return ++listReads === 1 ? cacheListing() : pending.promise
      return cacheSnapshot()
    },
  })
  ui.find(node => node.props['data-online-cache-detail'] === ITEM).props.onClick(); await flush()
  assert.equal(route.query.cache_item, ITEM)
  ui.find(node => node.type === 'button' && nodeText(node) === '返回本地缓存').props.onClick(); await flush()
  assert.equal(listReads, 2)
  assert.equal(route.query.cache_item, undefined)
  assert.equal(ui.find(node => node.props['data-online-cache-view'] !== undefined).props['data-test-visible'], true)
  assert.ok(ui.find(node => node.props['data-online-cache-play'] === 'cache_' + EP1))
  pending.resolve(cacheListing([cachedEpisode(EP2)])); await flush()
  assert.ok(ui.find(node => node.props['data-online-cache-play'] === 'cache_' + EP2))
})

test('a new viewing scope cannot reuse the previous cache list request', async t => {
  const pending = deferred(), signals = []
  const { ui, viewing } = await setup(t, async () => { assert.fail('no provider read expected') }, {
    routeQuery: { view: 'cache' }, cacheRequest: async (path, { signal }) => {
      assert.equal(path, CACHE_ITEMS)
      signals.push(signal)
      return signals.length === 1 ? pending.promise : cacheListing([cachedEpisode(EP2)])
    },
  })
  viewing.generation++; await flush()
  assert.equal(signals.length, 2)
  assert.equal(signals[0].aborted, true)
  pending.resolve(cacheListing()); await flush()
  assert.equal(ui.find(node => node.props['data-online-cache-play'] === 'cache_' + EP1), undefined)
  assert.ok(ui.find(node => node.props['data-online-cache-play'] === 'cache_' + EP2))
})

test('reopening local cache shows the last list during refresh only in the same viewing scope', async t => {
  const refresh = deferred(), nextScope = deferred()
  let listReads = 0
  const { ui, viewing } = await setup(t, async path => path.endsWith('/sources') ? sources : rows, {
    cacheRequest: async path => {
      assert.equal(path, CACHE_ITEMS)
      return [cacheListing(), refresh.promise, nextScope.promise][listReads++]
    },
  })
  const open = () => ui.find(node => node.props['data-online-cache-open'] !== undefined).props.onClick()
  const back = () => ui.find(node => node.type === 'button' && nodeText(node) === '返回在线浏览').props.onClick()
  const cached = ep => ui.find(node => node.props['data-online-cache-play'] === 'cache_' + ep)
  open(); await flush()
  assert.ok(cached(EP1))
  back(); await flush()
  open(); await flush()
  assert.equal(listReads, 2)
  assert.ok(cached(EP1))
  refresh.resolve(cacheListing([cachedEpisode(EP2)])); await flush()
  assert.ok(cached(EP2))
  assert.equal(cached(EP1), undefined)
  back(); await flush()
  viewing.generation++; await flush()
  open(); await flush()
  assert.equal(listReads, 3)
  assert.equal(cached(EP2), undefined)
  nextScope.resolve(cacheListing()); await flush()
  assert.ok(cached(EP1))
})

test('browser Forward to an expired library handoff cannot restore or search its title from the online cache', async t => {
  const { rememberAiNavigation, aiOnlineTarget, clearAiNavigation } = await import('../src/aiDiscoveryNav.js')
  const { applyLibs, switchMedia, resetLibState } = await import('../src/libraries.js')
  const historyDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'history')
  t.after(() => {
    clearAiNavigation()
    resetLibState()
    if (historyDescriptor) Object.defineProperty(globalThis, 'history', historyDescriptor)
    else delete globalThis.history
  })
  clearOnlineBrowse()
  applyLibs({ default_id: 11, items: [{ id: 11, media_library_id: 7 }, { id: 12, media_library_id: 8 }] })
  switchMedia(7)
  const origin = { path: '/tv', fullPath: '/tv?media=7' }, hit = { key: 'public-tv-1', title: '临时片单中的片名' }
  rememberAiNavigation(hit, origin)
  Object.defineProperty(globalThis, 'history', { configurable: true, value: { state: aiOnlineTarget(hit, origin).state } })
  const calls = [], response = { enabled: true, scope_token: SCOPE,
    items: [{ ...sources.items[0], configuration_token: 'b'.repeat(64) }] }
  const request = async path => { calls.push(path); return path.endsWith('/sources') ? response : rows }
  const first = await setup(t, request)
  assert.equal(first.ui.find(node => node.props.id === 'online-query').props.value, hit.title)
  first.ui.app.unmount()
  const last = onlineBrowseMemory.last(onlineBrowseScope(SCOPE, first.viewing), response.items)
  assert.equal(last.query, hit.title, 'the normal online cache contains the previously searched title')
  switchMedia(8)
  switchMedia(7)
  calls.length = 0
  const second = await setup(t, request)
  assert.equal(second.ui.find(node => node.props.id === 'online-query').props.value, '')
  assert.equal(calls.some(path => path.includes('/search?')), false)
  assert.doesNotMatch(second.ui.text(), /返回片单/)
})

function recommendationSources() {
  const list = taxonomySources()
  list.items[0].capabilities.recommendations = true
  list.items.push({ ...sources.items[1], configuration_token: 'c'.repeat(64), capabilities: { browse: true } })
  return list
}

const recommendations = {
  source: sources.items[0], configuration_token: 'b'.repeat(64), status: 'ready', sampled: 76, partial: false,
  trending: [{ external_id: 'hot', title: '热门样片', reason_label: 'TMDB 周榜第 2 名', weekly_clicks: 1569 }],
  personalized: [], top_rated: [{ external_id: 'rating', title: '高分样片', reason_label: '片源标注豆瓣 8.2', douban_score: 8.2 }],
}

test('discovery loads after browse, skips empty groups and reuses recommendations across detail navigation', async t => {
  const first = deferred(), calls = []
  const { ui, route, players } = await setup(t, async path => {
    calls.push(path)
    if (path.endsWith('/sources')) return recommendationSources()
    if (path.includes('/recommendations?')) return recommendations
    if (path.includes('/detail?')) return show()
    return first.promise
  })
  const reads = () => calls.filter(path => path.includes('/recommendations?'))
  assert.equal(reads().length, 0)
  first.resolve(categoryRows('')); await flush()
  assert.deepEqual(reads(), ['/api/online/catalog/recommendations?source_id=' + SOURCE_A])
  assert.match(ui.text(), /TMDB 周榜第 2 名/)
  assert.match(ui.text(), /周点击 1,569/)
  assert.doesNotMatch(ui.text(), /猜你喜欢|高分样片/)
  ui.find(node => node.props['data-online-recommendation-group'] === 'top_rated').props.onClick(); await flush()
  assert.match(ui.text(), /高分样片/)
  assert.match(ui.text(), /豆瓣 8\.2/)
  assert.doesNotMatch(ui.text(), /片源标注/)
  ui.find(node => node.props['data-online-recommendation'] === 'rating').props.onClick(); await flush()
  assert.equal(route.query.item, 'rating')
  assert.equal(players.length, 0)
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-recommendation-group'] === 'top_rated').props['aria-pressed'], true)
  assert.equal(reads().length, 1)
  ui.find(node => node.props['data-online-channel'] === '20').props.onClick(); await flush()
  assert.equal(ui.find(node => node.props['data-online-recommendations'] !== undefined), undefined)
  search(ui, '合成电影'); await flush()
  assert.equal(reads().length, 1)
})

test('leaving discovery hides recommendations while loading and after a failed filter, search or page change', async t => {
  const actions = {
    category: ui => ui.find(node => node.props['data-online-channel'] === '20').props.onClick(),
    year: ui => ui.find(node => node.props['data-online-year'] !== undefined).props.onChange({ target: { value: '2025' } }),
    search: ui => search(ui, '查找样片'),
    page: ui => ui.find(node => node.props['data-online-page-next'] !== undefined).props.onClick(),
  }
  for (const [name, change] of Object.entries(actions)) {
    clearOnlineBrowse()
    const pending = deferred(), next = deferred(), signals = []
    const { ui } = await setup(t, async (path, options) => {
      if (path.endsWith('/sources')) return recommendationSources()
      if (path.includes('/recommendations?')) {
        signals.push(options.signal)
        return name === 'category' && signals.length === 1 ? pending.promise : recommendations
      }
      return signals.length ? next.promise : categoryRows(path)
    })
    const shelf = () => ui.find(node => node.props['data-online-recommendations'] !== undefined)
    assert.ok(shelf(), name)
    change(ui); await flush()
    assert.equal(shelf(), undefined, name)
    if (name === 'category') assert.equal(signals[0].aborted, true)
    next.reject({ code: 'provider_timeout' }); pending.resolve(recommendations); await flush()
    assert.match(ui.text(), /以下仍为上次结果/, name)
    assert.equal(shelf(), undefined, name)
    assert.equal(signals.length, 1, name)
    ui.find(node => node.props['data-online-channel'] === '').props.onClick(); await flush()
    assert.match(ui.text(), /热门样片/, name)
    assert.equal(signals.length, 2, name)
    ui.app.unmount()
  }
})

test('recommendation errors, deferral, partial data and mismatched configuration never replace recent updates', async t => {
  let calls = 0
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return recommendationSources()
    if (!path.includes('/recommendations?')) return categoryRows(path)
    if (++calls === 1) throw { code: 'provider_timeout', message: 'PRIVATE-UPSTREAM' }
    if (calls === 2) return { ...recommendations, status: 'deferred' }
    if (calls === 3) return { ...recommendations, partial: true }
    return { ...recommendations, configuration_token: 'd'.repeat(64) }
  })
  const retry = async () => {
    ui.find(node => node.props['data-online-recommendation-retry'] !== undefined).props.onClick()
    await flush()
  }
  assert.match(ui.text(), /暂时无法读取推荐/)
  assert.doesNotMatch(ui.text(), /PRIVATE-UPSTREAM/)
  await retry()
  assert.match(ui.text(), /推荐暂缓/)
  assert.doesNotMatch(ui.text(), /热门样片/)
  await retry()
  assert.match(ui.text(), /部分推荐/)
  assert.match(ui.text(), /热门样片/)
  await retry()
  assert.match(ui.text(), /视频源配置已变化/)
  assert.doesNotMatch(ui.text(), /热门样片/)
  assert.ok(ui.find(node => node.props['data-online-result'] === 'movie-1'))
})

test('a removed or disabled recommendation source reloads available sources instead of retrying its old ID', async t => {
  for (const code of ['online_source_not_found', 'online_source_disabled']) {
    clearOnlineBrowse()
    let sourcesRead = 0, attempts = 0
    const browsed = []
    const { ui } = await setup(t, async path => {
      if (path.endsWith('/sources')) {
        const list = recommendationSources()
        if (++sourcesRead > 1) list.items.shift()
        return list
      }
      if (path.includes('/recommendations?')) {
        attempts++
        if (attempts === 1) return { ...recommendations, partial: true }
        throw { code }
      }
      if (path.includes('/browse?')) browsed.push(new URLSearchParams(path.split('?')[1]).get('source_id'))
      return categoryRows(path)
    })
    const retry = () => ui.find(node => node.props['data-online-recommendation-retry'] !== undefined).props.onClick()
    assert.match(ui.text(), /热门样片/)
    retry(); await flush()
    assert.doesNotMatch(ui.text(), /热门样片/)
    assert.match(ui.text(), /重新加载来源/)
    retry(); await flush()
    assert.equal(sourcesRead, 2)
    assert.equal(attempts, 2)
    assert.deepEqual(browsed, [SOURCE_A, SOURCE_B])
    ui.app.unmount()
  }
})

test('source and viewing changes cancel late recommendation payloads, including requests that ignore abort', async t => {
  for (const change of ['source', 'lock']) {
    clearOnlineBrowse()
    const pending = deferred(), signals = []
    const { ui, viewing } = await setup(t, async (path, options) => {
      if (path.endsWith('/sources')) return recommendationSources()
      if (path.includes('/recommendations?')) { signals.push(options.signal); return pending.promise }
      return categoryRows(path)
    })
    assert.match(ui.text(), /正在读取推荐/)
    if (change === 'source') {
      const source = ui.find(node => node.props.id === 'online-source')
      source.props['onUpdate:modelValue'](SOURCE_B); source.props.onChange()
    } else viewing.locallyLocked = true
    await flush()
    assert.equal(signals[0].aborted, true)
    pending.resolve(recommendations); await flush()
    assert.doesNotMatch(ui.text(), /热门样片|正在读取推荐/)
    assert.equal(signals.length, 1)
    ui.app.unmount()
  }
})

test('new favorites refresh suggestions on return and a failed refresh retires obsolete personalization', async t => {
  let reads = 0
  const { ui } = await setup(t, async path => {
    if (path.endsWith('/sources')) return recommendationSources()
    if (path.includes('/detail?')) return show()
    if (!path.includes('/recommendations?')) return categoryRows(path)
    if (++reads === 1) return { ...recommendations, personalized: [{ external_id: 'pick', title: '旧偏好', reason_label: '同分类 · 冒险' }] }
    throw { code: 'provider_timeout' }
  })
  ui.find(node => node.props['data-online-recommendation-group'] === 'personalized').props.onClick()
  await flush()
  assert.match(ui.text(), /旧偏好/)
  ui.find(node => node.props['data-online-recommendation'] === 'pick').props.onClick()
  await flush()
  ui.find(node => node.props['data-online-favorite'] === ITEM).props.onClick()
  await flush()
  assert.equal(reads, 1)
  ui.find(node => node.type === 'button' && nodeText(node) === '返回搜索结果').props.onClick()
  await flush()
  assert.equal(reads, 2)
  assert.doesNotMatch(ui.text(), /旧偏好|猜你喜欢/)
  assert.match(ui.text(), /热门样片/)
  assert.match(ui.text(), /暂时无法读取推荐/)
})
