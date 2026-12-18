import test from 'node:test'
import assert from 'node:assert/strict'
import * as Vue from 'vue'
import * as cache from '../src/onlineCache.js'
import { onlineArtworkPath } from '../src/onlineArtwork.js'
import { loadSfc } from './helpers/loadSfc.js'
import { renderHarness, flush, deferred, nodeText } from './helpers/renderHarness.js'

const SOURCE = 'src_' + '1'.repeat(32), ITEM = 'itm_' + '2'.repeat(32), LINE = 'ln_' + '3'.repeat(32)
const identity = number => ({ source_id: SOURCE, item_id: ITEM, line_id: LINE, kind: 'episode', episode_id: 'ep_' + number.toString(16).padStart(32, '0') })
const entry = (number, state = 'ready') => ({ id: 'cache_' + number, task_id: 'cache_' + number, identity: identity(number), label: `第${number}集`, line_label: '高清', state,
  downloaded_bytes: 1024, total_bytes: 2048, completed_resources: 1, total_resources: 2, speed_bytes_per_second: 512, error_code: '' })
const show = count => ({ source: { id: SOURCE, name: '合成来源' }, item: { id: ITEM, title: '合成长剧', kind: 'tv' },
  lines: [{ id: LINE, label: '高清', entries: Array.from({ length: count }, (_, index) => ({ label: `第${index + 1}集`, supported: true, identity: identity(index + 1) })) }] })
const LIST_PATH = '/api/online/cache/items?include_storage=false', STORAGE_PATH = '/api/online/cache/storage'
const storage = { used_bytes: 1024, available_bytes: 1024 ** 3, min_free_bytes: 1024 ** 2, ok: true }
const list = entries => ({ enabled: true,
  items: entries.length ? [{ item_id: ITEM, source_id: SOURCE, title: '合成长剧', source_name: '合成来源', ready_count: entries.filter(value => value.state === 'ready').length, total_count: entries.length, entries }] : [] })

test('cache status, progress and artwork keep opaque local identities and unknown totals', () => {
  assert.equal(cache.onlineCacheState('paused'), '已暂停')
  assert.equal(cache.onlineCacheBytes(1024 ** 3), '1.0 GiB')
  assert.equal(cache.onlineCacheBytes(null), '未知')
  assert.equal(cache.onlineCacheProgress(entry(1)), 1)
  assert.equal(cache.onlineCacheProgress(entry(1, 'downloading')), .5)
  assert.equal(cache.onlineCacheProgress({ state: 'downloading', downloaded_bytes: 50, total_bytes: null, total_resources: 0 }), null)
  assert.equal(cache.onlineCachedEntry([entry(1)], { ...identity(1), source_id: 'src_' + '4'.repeat(32) }), null)
  assert.equal(cache.onlineCachedEntry([entry(1)], identity(1)).id, 'cache_1')
  assert.equal(onlineArtworkPath('/api/online/cache/artwork/' + ITEM), '/api/online/cache/artwork/' + ITEM)
  assert.equal(onlineArtworkPath('/api/online/cache/artwork/' + ITEM + '/../../file'), '')
  assert.match(cache.onlineCacheError('online_cache_corrupt'), /损坏/)
})

test('cache client replaces reads, treats only lookup 404 as a miss and cancels late authorization', async () => {
  const pending = deferred(), permission = deferred(), calls = []
  const client = cache.createOnlineCacheClient({ authorize: () => permission.promise, request: async (path, options) => {
    calls.push({ path, options })
    if (path.includes('/lookup?')) throw { status: 404 }
    if (path === LIST_PATH) return pending.promise
    return { tasks: [] }
  } })
  const old = client.list()
  assert.equal(calls[0].options.timeout, 15000, 'large inventories get the full cache read deadline')
  assert.equal(await client.lookup(SOURCE, 'show'), null)
  pending.resolve(list([entry(1)])); assert.equal(await old, null)
  const mutation = client.enqueue({ source_id: SOURCE, item_id: ITEM, line_id: LINE, episode_ids: [identity(2).episode_id] })
  client.close(); permission.resolve(true)
  assert.equal(await mutation, null)
  assert.equal(calls.filter(call => call.options.method === 'POST').length, 0)
  const denied = cache.createOnlineCacheClient({ request: async () => { throw { status: 403, code: 'online_access_revoked' } } })
  await assert.rejects(denied.lookup(SOURCE, 'show'), error => error.status === 403)
  denied.close()
})

test('cache responses cannot substitute another source or item under the requested identity', async () => {
  const wrong = 'itm_' + '7'.repeat(32)
  const client = cache.createOnlineCacheClient({ request: async () => ({ detail: show(2), entries: [entry(1)] }) })
  await assert.rejects(client.detail(wrong), /invalid cache response/)
  await assert.rejects(client.lookup('src_' + '8'.repeat(32), 'show'), /invalid cache response/)
  client.close()
})

async function component(t, name, props, request, events = {}) {
  const viewing = Vue.reactive({ enabled: false, management_unlocked: false, prompt: null })
  const vue = { ...Vue, vModelCheckbox: {}, vModelSelect: {} }
  const dialog = { default: { props: ['title', 'busy', 'focusActive'], emits: ['close'], setup: (_props, { slots }) => () => Vue.h('section', [...(slots.default?.() || []), ...(slots.footer?.() || [])]) } }
  const target = await loadSfc(new URL(`../src/components/${name}.vue`, import.meta.url), {
    vue, '../viewing.js': { viewing, refreshViewing: async () => viewing, ensureManagement: async () => true },
    '../onlineCache.js': { ...cache, createOnlineCacheClient: options => cache.createOnlineCacheClient({ ...options, request }) },
    './JzDialog.vue': dialog,
    './OnlineArtwork.vue': { default: { setup: () => () => Vue.h('div') } },
  })
  const ui = renderHarness(target, { ...props, ...events })
  t.after(() => ui.app.unmount())
  await flush()
  return ui
}
const button = (ui, text) => ui.find(node => node.type === 'button' && nodeText(node) === text)

const movie = { source_id: SOURCE, item_id: ITEM, line_id: LINE, kind: 'movie' }
const movieLine = { id: LINE, label: '高清', entries: [{ supported: true, label: '正片', identity: movie }] }
const movieDetail = { source: { id: SOURCE }, item: { id: ITEM, title: '合成电影', kind: 'movie' }, lines: [movieLine] }
const movieTask = { ...entry(1), label: '正片', identity: movie }

test('a movie confirms just the selected line, without episode controls or a duplicate task', async t => {
  const calls = []
  const request = async (path, options) => {
    calls.push({ path, body: JSON.parse(options.body) })
    return { tasks: [movieTask] }
  }
  const ui = await component(t, 'OnlineCacheDialog', { detail: movieDetail, line: movieLine,
    entries: [{ ...movieTask, identity: { ...movie, line_id: 'ln_' + 'a'.repeat(32) } }] }, request)
  assert.doesNotMatch(ui.text(), /选集|整剧/)
  assert.equal(calls.length, 0)
  await button(ui, '确认缓存').props.onClick()
  assert.deepEqual(calls, [{ path: '/api/online/cache/tasks', body: movie }])
  const cached = await component(t, 'OnlineCacheDialog', { detail: movieDetail, line: movieLine, entries: [movieTask] }, request)
  assert.match(cached.text(), /此线路已缓存/)
  assert.equal(button(cached, '确认缓存').props.disabled, true)
  const blocked = await component(t, 'OnlineCacheDialog', { detail: movieDetail,
    line: { ...movieLine, entries: [{ supported: false, identity: null }] } }, request)
  assert.equal(button(blocked, '确认缓存').props.disabled, true)
  assert.equal(cache.onlineCacheMovieEntry(movieDetail, { ...movieLine, entries: [...movieLine.entries, ...movieLine.entries] }), null)
})

test('movie cache groups and delete confirmation identify the selected version by line', async t => {
  const listing = list([movieTask, { ...movieTask, id: 'alt', identity: { ...movie, line_id: 'ln_' + 'b'.repeat(32) }, line_label: '标清' }])
  Object.assign(listing.items[0], { kind: 'movie', title: '合成电影' })
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : listing)
  assert.ok(button(ui, '打开缓存电影'))
  assert.match(ui.text(), /2 \/ 2 条线路已缓存/)
  button(ui, '展开线路').props.onClick(); await flush()
  ui.find(node => node.props['aria-label'] === '删除缓存 合成电影 标清').props.onClick(); await flush()
  assert.match(ui.text(), /即将删除“合成电影 · 标清”的缓存/)
  assert.ok(button(ui, '确认删除 1 项'))
})

test('cache dialog selects across 50-entry groups and submits the exact original episode IDs', async t => {
  const detail = show(123), calls = [], created = []
  const ui = await component(t, 'OnlineCacheDialog', { detail, line: detail.lines[0], entries: [entry(1)] }, async (path, options) => {
    calls.push({ path, body: JSON.parse(options.body) }); return { tasks: [entry(2, 'queued')] }
  }, { onCreated: value => created.push(value) })
  assert.equal(ui.all().filter(node => node.props['data-online-cache-select'] !== undefined).length, 50)
  assert.equal(ui.find(node => node.props['data-online-cache-select'] === 0).props.disabled, true)
  ui.find(node => node.props['data-online-cache-select'] === 1).props['onUpdate:modelValue']([identity(2).episode_id])
  ui.find(node => node.props['data-online-cache-group'] !== undefined).props['onUpdate:modelValue'](2); await flush()
  assert.equal(ui.all().filter(node => node.props['data-online-cache-select'] !== undefined).length, 23)
  ui.find(node => node.props['data-online-cache-select'] === 122).props['onUpdate:modelValue']([identity(2).episode_id, identity(123).episode_id]); await flush()
  await ui.find(node => node.props['data-online-cache-submit'] !== undefined).props.onClick(); await flush()
  assert.deepEqual(calls[0].body, { source_id: SOURCE, item_id: ITEM, line_id: LINE, episode_ids: [identity(2).episode_id, identity(123).episode_id] })
  assert.equal(created.length, 1)
  button(ui, '选择整剧').props.onClick(); await flush()
  assert.match(ui.text(), /已选 122 集/)
})

test('cache list pauses and resumes a task, preserves partial delete failures and waits for confirmation', async t => {
  let rows = [entry(1), entry(2, 'paused'), entry(3, 'failed')]
  rows[2].error_code = 'online_cache_corrupt'
  const writes = []
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return storage
    if (path === LIST_PATH) return list(rows)
    const body = JSON.parse(options.body); writes.push({ path, body })
    if (path.endsWith('/actions')) { rows = rows.map(row => row.id === 'cache_2' ? { ...row, state: body.action === 'resume' ? 'paused' : 'queued' } : row); return { ok: true } }
    if (path.endsWith('/delete')) { rows = rows.filter(row => row.id !== 'cache_2'); return { results: body.ids.map(id => ({ id, deleted: id === 'cache_2', error_code: id === 'cache_2' ? '' : 'online_cache_in_use' })) } }
    throw new Error('unexpected request')
  })
  assert.match(ui.text(), /1.0 KiB/)
  button(ui, '展开分集').props.onClick(); await flush()
  assert.match(ui.text(), /损坏/)
  await button(ui, '继续缓存').props.onClick(); await flush()
  assert.equal(writes[0].body.action, 'resume')
  button(ui, '删除整剧').props.onClick(); await flush()
  assert.equal(writes.length, 1)
  assert.match(ui.text(), /其他设备也会失去/)
  assert.match(ui.text(), /共 3 集，占用 3.0 KiB/)
  assert.match(ui.text(), /停止相关设备的播放/)
  await ui.find(node => node.props['data-online-cache-delete-confirm'] !== undefined).props.onClick(); await flush()
  assert.equal(writes.length, 2)
  assert.deepEqual(writes[1].body.ids, ['cache_1', 'cache_2', 'cache_3'])
  assert.match(ui.text(), /正在播放/)
  assert.equal(ui.find(node => node.props['data-online-cache-entry'] === 'cache_2'), undefined)
  assert.ok(ui.find(node => node.props['data-online-cache-delete-confirm'] !== undefined))
  assert.match(ui.text(), /共 2 集，占用 2.0 KiB/)
})

test('disabling online playback keeps cache inspection, pause and confirmed deletion available', async t => {
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage
    : { ...list([entry(1), entry(2, 'paused'), entry(3, 'failed'), entry(4, 'downloading')]), enabled: false })
  assert.match(ui.text(), /在线点播已关闭，可删除缓存/)
  button(ui, '展开分集').props.onClick(); await flush()
  assert.equal(button(ui, '播放').props.disabled, true)
  assert.equal(button(ui, '继续缓存').props.disabled, true)
  assert.equal(button(ui, '重试').props.disabled, true)
  assert.equal(button(ui, '暂停').props.disabled, false)
  assert.equal(button(ui, '删除整剧').props.disabled, false)
  button(ui, '删除整剧').props.onClick(); await flush()
  assert.ok(ui.find(node => node.props['data-online-cache-delete-confirm'] !== undefined))
})

test('a many-episode cache group starts collapsed with summary, and restores the selected range on refresh', async t => {
  let entries = Array.from({ length: 123 }, (_, index) => entry(index + 1))
  entries[120] = entry(121, 'downloading')
  entries[121] = entry(122, 'failed')
  entries[122] = entry(123, 'queued')
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : list(entries))
  const toggle = () => ui.find(node => node.props['data-online-cache-toggle'] === ITEM)
  const rendered = () => ui.all().filter(node => node.props['data-online-cache-entry'] !== undefined)
  const summary = () => nodeText(ui.find(node => node.props['data-online-cache-summary'] !== undefined))
  assert.match(summary(), /120 \/ 123 集已缓存/)
  assert.match(summary(), /1 集正在缓存 · 1 集等待缓存 · 1 集缓存失败/)
  assert.equal(toggle().props['aria-expanded'], false)
  assert.equal(ui.find(node => node.props.id === toggle().props['aria-controls']).props.hidden, true)
  assert.equal(rendered().length, 0)
  toggle().props.onClick(); await flush()
  assert.equal(toggle().props['aria-expanded'], true)
  assert.equal(rendered().length, 50)
  ui.find(node => node.type === 'select').props.onChange({ target: { value: '2' } }); await flush()
  assert.equal(rendered().length, 23)
  assert.equal(rendered()[0].props['data-online-cache-entry'], 'cache_101')
  entries = entries.map(row => row.id === 'cache_123' ? entry(123) : row)
  button(ui, '刷新缓存').props.onClick(); await flush()
  assert.match(summary(), /121 \/ 123 集已缓存/)
  assert.doesNotMatch(summary(), /等待缓存/)
  assert.equal(toggle().props['aria-expanded'], true)
  assert.equal(rendered()[0].props['data-online-cache-entry'], 'cache_101')
  toggle().props.onClick(); await flush()
  assert.equal(rendered().length, 0)
  button(ui, '全选').props.onClick(); await flush()
  assert.ok(button(ui, '删除所选 123 集'))
})

test('one ready episode remains directly playable without a disclosure button', async t => {
  const played = []
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : list([entry(1)]),
    { onDetail: (item, episode) => played.push([item.item_id, episode.id]) })
  assert.equal(ui.find(node => node.props['data-online-cache-toggle'] !== undefined), undefined)
  button(ui, '播放').props.onClick()
  assert.deepEqual(played, [[ITEM, 'cache_1']])
})

test('cache list recovers once and remains usable while disk capacity is pending or unavailable', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const slowStorage = deferred()
  let listReads = 0, storageReads = 0
  const ui = await component(t, 'OnlineCacheView', {}, async path => {
    if (path === STORAGE_PATH) return ++storageReads === 1 ? slowStorage.promise : storage
    assert.equal(path, LIST_PATH)
    if (++listReads === 1) throw { status: 503, code: 'online_cache_unavailable' }
    return list([entry(1)])
  })
  assert.match(ui.text(), /正在读取本地缓存/)
  assert.doesNotMatch(ui.text(), /还没有本地缓存/)
  assert.equal(storageReads, 0, 'the initial inventory takes priority over disk usage')
  t.mock.timers.tick(400); await flush()
  assert.equal(listReads, 2)
  assert.ok(button(ui, '打开缓存剧集'))
  assert.match(ui.text(), /正在读取缓存容量/)
  slowStorage.reject(new Error('unavailable')); await flush()
  assert.match(ui.text(), /暂时无法读取缓存容量/)
  assert.ok(button(ui, '打开缓存剧集'))
  button(ui, '重试读取容量').props.onClick(); await flush()
  assert.match(ui.text(), /已用 1.0 KiB/)
  assert.equal(listReads, 2)
})

test('a failed cache refresh keeps the last list visible until the user retries', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let listReads = 0
  const ui = await component(t, 'OnlineCacheView', {}, async path => {
    if (path === STORAGE_PATH) return storage
    assert.equal(path, LIST_PATH)
    if ([2, 3].includes(++listReads)) throw { status: 503, code: 'online_cache_unavailable' }
    return list(listReads === 1 ? [entry(1)] : [])
  })
  button(ui, '刷新缓存').props.onClick(); await flush()
  t.mock.timers.tick(400); await flush()
  assert.match(ui.text(), /更新缓存列表失败/)
  assert.ok(button(ui, '打开缓存剧集'))
  t.mock.timers.tick(10000); await flush()
  assert.equal(listReads, 3)
  button(ui, '刷新缓存').props.onClick(); await flush()
  assert.match(ui.text(), /还没有本地缓存/)
  assert.doesNotMatch(ui.text(), /更新缓存列表失败/)
})

test('a denied capacity read drops the cached list, open confirmation and pending refresh', async t => {
  const capacity = deferred(), refresh = deferred(), signals = [], snapshots = []
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return capacity.promise
    signals.push(options.signal)
    return signals.length === 1 ? list([entry(1)]) : refresh.promise
  }, { onListed: value => snapshots.push(value) })
  button(ui, '刷新缓存').props.onClick(); await flush()
  button(ui, '删除整剧').props.onClick(); await flush()
  assert.ok(button(ui, '确认删除 1 集'))
  capacity.reject({ status: 403 }); await flush()
  assert.equal(signals[1].aborted, true)
  refresh.resolve(list([entry(1)])); await flush()
  assert.equal(snapshots.at(-1), null)
  assert.doesNotMatch(ui.text(), /合成长剧|确认删除|读取缓存容量/)
  assert.match(ui.text(), /当前观看身份无法读取/)
})

test('a denied list refresh cancels a pending capacity response', async t => {
  const capacity = deferred()
  let listReads = 0, capacitySignal
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) { capacitySignal = options.signal; return capacity.promise }
    if (listReads++) throw { status: 401 }
    return list([entry(1)])
  })
  button(ui, '刷新缓存').props.onClick(); await flush()
  assert.equal(capacitySignal.aborted, true)
  capacity.resolve(storage); await flush()
  assert.doesNotMatch(ui.text(), /合成长剧|磁盘可用|读取缓存容量/)
  assert.match(ui.text(), /当前观看身份无法读取/)
})

test('a list response cancelled by hiding the page cannot end the new loading state', async t => {
  const document = new globalThis.EventTarget()
  document.hidden = false
  const descriptor = Object.getOwnPropertyDescriptor(globalThis, 'document')
  Object.defineProperty(globalThis, 'document', { configurable: true, value: document })
  t.after(() => {
    if (descriptor) Object.defineProperty(globalThis, 'document', descriptor)
    else delete globalThis.document
  })
  const first = deferred(), next = deferred(), signals = []
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return storage
    assert.equal(path, LIST_PATH)
    signals.push(options.signal)
    return signals.length === 1 ? first.promise : next.promise
  })
  document.hidden = true; document.dispatchEvent(new Event('visibilitychange'))
  document.hidden = false; document.dispatchEvent(new Event('visibilitychange'))
  assert.equal(signals.length, 2)
  assert.equal(signals[0].aborted, true)
  first.resolve(list([entry(1)])); await flush()
  assert.match(ui.text(), /正在读取本地缓存/)
  assert.equal(button(ui, '刷新缓存').props.disabled, true)
  next.resolve(list([entry(2)])); await flush()
  assert.equal(ui.find(node => node.props['data-online-cache-entry'] === 'cache_1'), undefined)
  assert.ok(ui.find(node => node.props['data-online-cache-entry'] === 'cache_2'))
})

test('active progress refreshes more frequently than disk capacity', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  let listReads = 0, storageReads = 0
  await component(t, 'OnlineCacheView', {}, async path => {
    if (path === STORAGE_PATH) { storageReads++; return storage }
    assert.equal(path, LIST_PATH)
    listReads++
    return list([entry(1, 'downloading')])
  })
  for (let interval = 1; interval <= 7; interval++) {
    t.mock.timers.tick(2000); await flush()
    assert.equal(listReads, interval + 1)
    assert.equal(storageReads, 1)
  }
  t.mock.timers.tick(2000); await flush()
  assert.equal(listReads, 9)
  assert.equal(storageReads, 2)
})

test('cache deletion replaces an older capacity read', async t => {
  const staleStorage = deferred(), signals = []
  let rows = [entry(1)]
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) {
      signals.push(options.signal)
      return signals.length === 1 ? staleStorage.promise : { ...storage, used_bytes: 0 }
    }
    if (path === LIST_PATH) return list(rows)
    assert.equal(path, '/api/online/cache/entries/delete')
    rows = []
    return { results: [{ id: 'cache_1', deleted: true }] }
  })
  button(ui, '删除整剧').props.onClick(); await flush()
  await button(ui, '确认删除 1 集').props.onClick(); await flush()
  assert.equal(signals.length, 2)
  assert.equal(signals[0].aborted, true)
  assert.match(ui.text(), /已用 0 B/)
  staleStorage.resolve(storage); await flush()
  assert.match(ui.text(), /已用 0 B/)
})
