import test from 'node:test'
import assert from 'node:assert/strict'
import * as Vue from 'vue'
import * as cache from '../src/onlineCache.js'
import { onlineArtworkPath } from '../src/onlineArtwork.js'
import { resolveIcon } from '../src/generated/design-icons.js'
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
  items: entries.length ? [{ item_id: ITEM, source_id: SOURCE, kind: 'tv', title: '合成长剧', source_name: '合成来源', ready_count: entries.filter(value => value.state === 'ready').length, total_count: entries.length, entries }] : [] })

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

test('download progress uses bytes before resources and avoids premature completion for unknown or unfinished totals', () => {
  const active = { ...entry(1, 'downloading'), completed_resources: 3, total_resources: 10 }
  assert.equal(cache.onlineCachePercent(active), '50%')
  assert.equal(cache.onlineCachePercent({ ...active, total_bytes: null }), '30%')
  assert.equal(cache.onlineCachePercent({ ...active, total_bytes: null, total_resources: 1, completed_resources: 0 }), '')
  assert.equal(cache.onlineCachePercent({ ...active, downloaded_bytes: 1 }), '<1%')
  assert.equal(cache.onlineCachePercent({ ...active, downloaded_bytes: 2047 }), '99%')
  assert.equal(cache.onlineCachePercent({ ...active, downloaded_bytes: 2048 }), '收尾中')
})

test('cache responses cannot substitute another source or item under the requested identity', async () => {
  const wrong = 'itm_' + '7'.repeat(32)
  const client = cache.createOnlineCacheClient({ request: async () => ({ detail: show(2), entries: [entry(1)] }) })
  await assert.rejects(client.detail(wrong), /invalid cache response/)
  await assert.rejects(client.lookup('src_' + '8'.repeat(32), 'show'), /invalid cache response/)
  const progress = cache.createOnlineCacheClient({ request: async () => ({ item_id: ITEM, entries: [entry(1)] }) })
  await assert.rejects(progress.progress(wrong, SOURCE), /invalid cache response/)
  await assert.rejects(progress.progress(ITEM, 'src_' + '8'.repeat(32)), /invalid cache response/)
  progress.close()
  client.close()
})

async function component(t, name, props, request, events = {}) {
  const viewing = Vue.reactive({ enabled: false, management_unlocked: false, prompt: null })
  const vue = { ...Vue, vModelCheckbox: {}, vModelSelect: {} }
  const dialog = { default: { props: ['title', 'busy', 'focusActive'], emits: ['close'],
    setup: (_props, { slots, emit }) => () => Vue.h('section', { onClose: () => emit('close') },
      [...(slots.default?.() || []), ...(slots.footer?.() || [])]) } }
  const target = await loadSfc(new URL(`../src/components/${name}.vue`, import.meta.url), {
    vue, '../viewing.js': { viewing, refreshViewing: async () => viewing, ensureManagement: async () => true },
    '../onlineCache.js': { ...cache, createOnlineCacheClient: options => cache.createOnlineCacheClient({ ...options, request }) },
    './JzDialog.vue': dialog,
    './ActionMenu.vue': { default: { setup: (_props, { slots }) => () => Vue.h('details', slots.default()) } },
    './OnlineArtwork.vue': { default: { setup: () => () => Vue.h('div') } },
  })
  const ui = renderHarness(target, { ...props, ...events })
  ui.viewing = viewing
  t.after(() => ui.app.unmount())
  await flush()
  return ui
}
const button = (ui, text) => ui.find(node => node.type === 'button' && nodeText(node) === text)

const detailButton = (ui, id = ITEM) => ui.find(node => node.props['data-online-cache-detail'] === id)
const posterMark = (ui, id) => detailButton(ui, id).children.find(node => node.props['data-online-cache-mark'] !== undefined)
function iconPaths(node) { return node.type === 'path' ? [node.props.d] : node.children.flatMap(iconPaths) }
const taskButton = (ui, id) => ui.find(node => node.type === 'button' && node.props['data-online-cache-entry'] === id)
const visibleIds = ui => ui.all().filter(node => node.props['data-online-cache-entry'] !== undefined)
  .map(node => node.props['data-online-cache-entry'])
const pageButton = (ui, label) => ui.find(node => node.type === 'button' && node.props['aria-label'] === label)
const jumpInput = ui => ui.find(node => node.props['data-online-cache-jump'] !== undefined)
async function selectPage(ui, index) {
  ui.find(node => node.type === 'select').props.onChange({ target: { value: String(index) } })
  await flush()
}
async function jumpToEpisode(ui, number) {
  jumpInput(ui).props.onInput({ target: { value: String(number) } })
  await flush()
  await click(ui.find(node => node.props['data-online-cache-go'] !== undefined))
}
async function showFailures(ui, checked) {
  const filter = ui.find(node => node.props.class === 'online-cache-filter').children[0]
  filter.props['onUpdate:modelValue'](checked)
  await flush()
}
async function click(control) {
  assert.equal(control.type, 'button')
  assert.ok(!control.props.disabled, 'Button is enabled: ' + (control.props['aria-label'] || nodeText(control)))
  await control.props.onClick()
  await flush()
}
async function openEntries(ui, id = ITEM) {
  await click(ui.find(node => node.props['data-online-cache-toggle'] === id))
}
async function closeEntries(ui) {
  ui.find(node => node.props['data-online-cache-management'] !== undefined).props.onClose()
  await flush()
}
async function selectForDeletion(ui, id) {
  await click(button(ui, '多选'))
  await click(taskButton(ui, id))
  assert.equal(taskButton(ui, id).props['aria-pressed'], true)
}
async function cacheWithDeletion(t, entries) {
  const writes = []
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return storage
    if (path === LIST_PATH) return list(entries)
    assert.equal(path, '/api/online/cache/entries/delete')
    const { ids } = JSON.parse(options.body)
    writes.push(ids)
    entries = entries.filter(row => !ids.includes(row.id))
    return { results: ids.map(id => ({ id, deleted: true })) }
  })
  await openEntries(ui)
  return { ui, writes }
}

const movie = { source_id: SOURCE, item_id: ITEM, line_id: LINE, kind: 'movie' }
const movieLine = { id: LINE, label: '高清', entries: [{ supported: true, label: '正片', identity: movie }] }
const movieDetail = { source: { id: SOURCE }, item: { id: ITEM, title: '合成电影', kind: 'movie' }, lines: [movieLine] }
const movieTask = { ...entry(1), label: '正片', identity: movie }

test('the movie cover and line button show bytes received for an unknown file size', async t => {
  const listing = list([{ ...movieTask, state: 'downloading', total_bytes: null, total_resources: 1, completed_resources: 0 }])
  Object.assign(listing.items[0], { kind: 'movie', title: '合成电影' })
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : listing)
  const text = nodeText(ui.find(node => node.props['data-online-cache-progress'] !== undefined))
  assert.match(text, /高清.*1.0 KiB.*512 B\/s/)
  assert.doesNotMatch(text, /%/)
  assert.equal(ui.find(node => node.type === 'progress').props.value, undefined)
  await openEntries(ui)
  const line = nodeText(taskButton(ui, movieTask.id))
  assert.match(line, /高清.*1.0 KiB/)
  assert.doesNotMatch(line, /%/)
  assert.equal(ui.find(node => node.props['data-online-cache-fill'] !== undefined), undefined)
})

test('the failure badge stays separate from completion counts while downloading and selecting', async t => {
  let entries = [entry(1), entry(2, 'failed'), entry(3, 'downloading')]
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : list(entries))
  const badge = () => nodeText(ui.find(node => node.props.class?.includes('online-cache-badge')))
  const progress = () => ui.find(node => node.props['data-online-cache-progress'] !== undefined)
  assert.equal(badge(), '1 集失败')
  assert.match(nodeText(progress()), /第3集.*50%.*1\/3 集.*512 B\/s/)
  await click(button(ui, '批量选择'))
  assert.equal(badge(), '1 集失败')
  entries = [entry(1), entry(2, 'failed'), entry(3)]
  await click(button(ui, '刷新缓存'))
  assert.equal(progress(), undefined)
  assert.equal(badge(), '1 集失败')
  assert.match(nodeText(detailButton(ui)), /2\/3 集/)
})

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
  assert.equal(detailButton(ui).props['aria-label'], '打开缓存详情 合成电影')
  assert.match(ui.text(), /2 \/ 2 条线路已缓存/)
  await openEntries(ui)
  assert.match(nodeText(taskButton(ui, 'alt')), /标清/)
  await selectForDeletion(ui, 'alt')
  assert.ok(button(ui, '全选本片'))
  await click(button(ui, '删除所选 1 项'))
  assert.match(ui.text(), /即将删除“合成电影 · 标清”的缓存/)
  assert.doesNotMatch(ui.text(), /有播放会话的缓存|将停止正在下载的任务/)
  assert.ok(button(ui, '确认删除 1 项'))
})

test('the cache picker summarizes fully cached pages and keeps each disabled checkbox labelled', async t => {
  const detail = show(52)
  const entries = Array.from({ length: 51 }, (_, i) => entry(i + 1))
  const ui = await component(t, 'OnlineCacheDialog', { detail, line: detail.lines[0], entries })
  const summary = () => nodeText(ui.find(node => node.props['data-online-cache-selection'] !== undefined))
  const ready = () => ui.all().filter(node => node.props['data-state'] === 'ready')
  assert.match(summary(), /本页 50 集均已缓存/)
  assert.equal(ready().length, 50)
  assert.ok(ready().every(node => node.props.class === 'sr-only' && nodeText(node) === '已缓存'))
  assert.ok(button(ui, '全选本页').props.disabled)
  await selectPage(ui, 1)
  assert.match(summary(), /本页可选 1 集/)
  assert.equal(ready().length, 1)
  assert.notEqual(ready()[0].props.class, 'sr-only')
  assert.equal(button(ui, '全选本页').props.disabled, false)
})

test('cache dialog selects across 50-entry groups and submits the exact original episode IDs', async t => {
  const detail = show(123), calls = [], created = []
  const ui = await component(t, 'OnlineCacheDialog', { detail, line: detail.lines[0], entries: [entry(1)] }, async (path, options) => {
    calls.push({ path, body: JSON.parse(options.body) }); return { tasks: [entry(2, 'queued')] }
  }, { onCreated: value => created.push(value) })
  assert.equal(ui.all().filter(node => node.props['data-online-cache-select'] !== undefined).length, 50)
  assert.equal(ui.find(node => node.props['data-online-cache-select'] === 0).props.disabled, true)
  ui.find(node => node.props['data-online-cache-select'] === 1).props['onUpdate:modelValue']([identity(2).episode_id])
  await selectPage(ui, 2)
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
    if (path.endsWith('/actions')) { rows = rows.map(row => row.id === 'cache_2' ? { ...row, state: body.action === 'resume' ? 'queued' : 'paused' } : row); return { ok: true } }
    if (path.endsWith('/delete')) { rows = rows.filter(row => row.id !== 'cache_2'); return { results: body.ids.map(id => ({ id, deleted: id === 'cache_2', error_code: id === 'cache_2' ? '' : 'online_cache_in_use' })) } }
    throw new Error('unexpected request')
  })
  assert.match(ui.text(), /1.0 KiB/)
  await openEntries(ui)
  assert.match(taskButton(ui, 'cache_3').props.title, /损坏.*重试/)
  assert.match(taskButton(ui, 'cache_2').props['aria-label'], /^继续缓存/)
  await click(taskButton(ui, 'cache_2'))
  assert.equal(taskButton(ui, 'cache_2').props['data-online-cache-state'], 'queued')
  await click(taskButton(ui, 'cache_2'))
  assert.equal(taskButton(ui, 'cache_2').props['data-online-cache-state'], 'paused')
  assert.deepEqual(writes.map(row => row.body.action), ['resume', 'pause'])
  await click(button(ui, '多选'))
  await click(button(ui, '全选本剧'))
  await click(button(ui, '删除所选 3 集'))
  assert.equal(writes.length, 2)
  assert.match(ui.text(), /其他设备也会失去/)
  assert.match(ui.text(), /共 3 集，占用 3.0 KiB/)
  assert.match(ui.text(), /停止相关设备的播放/)
  await ui.find(node => node.props['data-online-cache-delete-confirm'] !== undefined).props.onClick(); await flush()
  assert.equal(writes.length, 3)
  assert.deepEqual(writes[2].body.ids, ['cache_1', 'cache_2', 'cache_3'])
  assert.match(ui.text(), /正在播放/)
  assert.equal(ui.find(node => node.props['data-online-cache-entry'] === 'cache_2'), undefined)
  assert.ok(ui.find(node => node.props['data-online-cache-delete-confirm'] !== undefined))
  assert.match(ui.text(), /共 2 集，占用 2.0 KiB/)
})

test('an unrecognized delete receipt cannot expand the confirmed selection on retry', async t => {
  const writes = []
  let reads = 0
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return storage
    if (path === LIST_PATH) { reads++; return list([entry(1), entry(2)]) }
    writes.push(JSON.parse(options.body).ids)
    return { results: [{ id: 'cache_2', deleted: false, error_code: 'online_cache_in_use' }] }
  })
  await openEntries(ui)
  await selectForDeletion(ui, 'cache_1')
  await click(button(ui, '删除所选 1 集'))
  await click(button(ui, '确认删除 1 集'))
  assert.equal(button(ui, '确认删除 1 集'), undefined)
  assert.match(ui.text(), /无法核对删除结果/)
  await click(button(ui, '关闭并刷新缓存'))
  assert.equal(reads, 2)
  assert.deepEqual(writes, [['cache_1']])
})

test('disabling online playback keeps cache inspection, pause and confirmed deletion available', async t => {
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage
    : { ...list([entry(1), entry(2, 'paused'), entry(3, 'failed'), entry(4, 'downloading')]), enabled: false })
  assert.match(ui.text(), /在线点播已关闭，可删除缓存/)
  await openEntries(ui)
  for (const id of ['cache_1', 'cache_2', 'cache_3']) assert.equal(taskButton(ui, id).props.disabled, true)
  assert.equal(taskButton(ui, 'cache_4').props.disabled, false)
  await click(button(ui, '多选'))
  for (const id of ['cache_1', 'cache_2', 'cache_3']) assert.equal(taskButton(ui, id).props.disabled, false)
  await click(button(ui, '全选本剧'))
  await click(button(ui, '删除所选 4 集'))
  assert.ok(ui.find(node => node.props['data-online-cache-delete-confirm'] !== undefined))
})

test('the poster grid defers episode buttons and restores the active page across filter, close and refresh', async t => {
  let entries = Array.from({ length: 123 }, (_, index) => entry(index + 1))
  entries[120] = entry(121, 'downloading')
  entries[121] = entry(122, 'failed')
  entries[122] = entry(123, 'queued')
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : list(entries))
  const toggle = () => ui.find(node => node.props['data-online-cache-toggle'] === ITEM)
  const summary = () => nodeText(ui.find(node => node.props['data-online-cache-summary'] !== undefined))
  assert.match(summary(), /120 \/ 123 集已缓存/)
  assert.match(summary(), /1 集正在缓存 · 1 集等待缓存 · 1 集缓存失败/)
  assert.equal(toggle().props['aria-haspopup'], 'dialog')
  assert.deepEqual(visibleIds(ui), [])
  await openEntries(ui)
  const pageSize = visibleIds(ui).length
  const lastPage = Math.ceil(entries.length / pageSize) - 1
  const lastIds = entries.slice(lastPage * pageSize).map(row => row.id)
  await selectPage(ui, lastPage)
  assert.deepEqual(visibleIds(ui), lastIds)
  await showFailures(ui, true)
  assert.deepEqual(visibleIds(ui), ['cache_122'])
  assert.equal(button(ui, '删除整剧'), undefined)
  await showFailures(ui, false)
  assert.deepEqual(visibleIds(ui), lastIds)
  await closeEntries(ui)
  assert.deepEqual(visibleIds(ui), [])
  entries = entries.map(row => row.id === 'cache_123' ? entry(123) : row)
  button(ui, '刷新缓存').props.onClick(); await flush()
  assert.match(summary(), /121 \/ 123 集已缓存/)
  assert.doesNotMatch(summary(), /等待缓存/)
  await openEntries(ui)
  assert.deepEqual(visibleIds(ui), lastIds)
  await closeEntries(ui)
  assert.deepEqual(visibleIds(ui), [])
  button(ui, '批量选择').props.onClick(); await flush()
  button(ui, '全选所有作品').props.onClick(); await flush()
  assert.ok(button(ui, '删除所选 123 集'))
})

test('a 2,000-episode cache renders one page and keeps selections when paging or jumping', async t => {
  const entries = Array.from({ length: 2000 }, (_, index) => entry(index + 1))
  const played = []
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : list(entries),
    { onDetail: (_item, episode) => played.push(episode.id) })
  await openEntries(ui)
  const pageSize = visibleIds(ui).length
  assert.equal(pageSize, 24, 'the renderer without layout measurements uses the fallback page size')
  const firstPage = entries.slice(0, pageSize).map(row => row.id)
  assert.deepEqual(visibleIds(ui), firstPage)
  assert.equal(pageButton(ui, '上一页').props.disabled, true)
  await click(pageButton(ui, '下一页'))
  assert.deepEqual(visibleIds(ui), entries.slice(pageSize, 2 * pageSize).map(row => row.id))
  await click(pageButton(ui, '上一页'))
  assert.deepEqual(visibleIds(ui), firstPage)

  await jumpToEpisode(ui, 2000)
  assert.equal(visibleIds(ui).at(-1), 'cache_2000')
  assert.equal(taskButton(ui, 'cache_2000').props['data-located'], true)
  assert.equal(pageButton(ui, '下一页').props.disabled, true)
  await selectForDeletion(ui, 'cache_2000')
  await selectPage(ui, 0)
  await click(taskButton(ui, 'cache_1'))
  await jumpToEpisode(ui, 2000)
  assert.equal(taskButton(ui, 'cache_2000').props['aria-pressed'], true)
  assert.ok(button(ui, '删除所选 2 集'))
  await click(button(ui, '退出多选'))
  assert.equal(visibleIds(ui).at(-1), 'cache_2000')
  assert.deepEqual(played, [])
})

test('page selection skips deletions, retains other pages and describes the scope before deleting', async t => {
  const entries = Array.from({ length: 55 }, (_, i) => entry(i + 1, i === 1 ? 'deleting' : i % 2 ? 'failed' : 'ready'))
  const { ui, writes } = await cacheWithDeletion(t, entries)
  await click(button(ui, '多选'))
  await click(button(ui, '全选本页'))
  assert.equal(taskButton(ui, 'cache_2').props['aria-pressed'], false)
  assert.ok(button(ui, '删除所选 23 集'))
  await selectPage(ui, 2)
  await click(button(ui, '全选本页'))
  await click(button(ui, '删除所选 30 集'))
  const body = () => nodeText(ui.find(node => node.props.class === 'online-cache-confirm'))
  assert.match(body(), /跨 2 页，共 30 集/)
  assert.match(body(), /第1集、第3集/)
  assert.doesNotMatch(body(), /第2集|第25集/)
  await click(button(ui, '保留缓存'))
  assert.equal(taskButton(ui, 'cache_55').props['aria-pressed'], true)
  await click(button(ui, '取消本页'))
  assert.ok(button(ui, '删除所选 23 集'))
  await showFailures(ui, true)
  await click(button(ui, '全选失败项'))
  assert.ok(button(ui, '删除所选 26 集'))
  await click(button(ui, '取消全选失败项'))
  assert.equal(button(ui, '删除所选 0 集').props.disabled, true)
  await showFailures(ui, false)
  assert.ok(button(ui, '删除所选 12 集'))
  assert.deepEqual(writes, [])
})

test('a partial cache jumps by the padded episode label and leaves the page intact for missing episodes', async t => {
  const entries = Array.from({ length: 100 }, (_, index) => {
    const number = (index + 1) * 2
    return { ...entry(number), label: '第' + String(number).padStart(4, '0') + '集' }
  })
  const played = []
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : list(entries),
    { onDetail: (_item, episode) => played.push(episode.id) })
  await openEntries(ui)
  await jumpToEpisode(ui, 74)
  const page = visibleIds(ui)
  assert.equal(taskButton(ui, 'cache_74').props['data-located'], true)
  await jumpToEpisode(ui, 51)
  assert.equal(jumpInput(ui).props['aria-invalid'], true)
  assert.match(ui.text(), /未找到该集/)
  assert.deepEqual(visibleIds(ui), page)
  await jumpToEpisode(ui, 2)
  assert.equal(taskButton(ui, 'cache_2').props['data-located'], true)
  assert.match(nodeText(taskButton(ui, 'cache_2')), /第0002集/)
  assert.equal(jumpInput(ui).props['aria-invalid'], false)
  assert.doesNotMatch(ui.text(), /未找到该集/)
  assert.deepEqual(played, [])
})

test('deleting the last page of failures returns to the nearest page without affecting other episodes', async t => {
  const failures = Array.from({ length: 97 }, (_, index) => entry(index + 2, 'failed'))
  const { ui, writes } = await cacheWithDeletion(t, [entry(1), ...failures])
  await showFailures(ui, true)
  await click(button(ui, '多选'))
  const pageSize = visibleIds(ui).length
  const lastPage = Math.ceil(failures.length / pageSize) - 1
  await selectPage(ui, lastPage)
  const ids = failures.slice(lastPage * pageSize).map(row => row.id)
  assert.deepEqual(visibleIds(ui), ids)
  for (const id of ids) await click(taskButton(ui, id))
  await click(button(ui, '删除所选 ' + ids.length + ' 集'))
  await click(button(ui, '确认删除 ' + ids.length + ' 集'))
  assert.deepEqual(writes, [ids])
  assert.deepEqual(visibleIds(ui), failures.slice((lastPage - 1) * pageSize, lastPage * pageSize).map(row => row.id))
  assert.equal(pageButton(ui, '下一页').props.disabled, true)
  await showFailures(ui, false)
  assert.equal(visibleIds(ui)[0], 'cache_1')
})

test('one ready episode remains directly playable without opening management', async t => {
  const played = []
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : list([entry(1)]),
    { onDetail: (item, episode) => played.push([item.item_id, episode.id]) })
  assert.equal(ui.find(node => node.props['data-online-cache-entry'] !== undefined), undefined)
  ui.find(node => node.props['data-online-cache-play'] === 'cache_1').props.onClick()
  assert.deepEqual(played, [[ITEM, 'cache_1']])
})

test('each cache button performs its own action until management turns it into a selection', async t => {
  const played = [], writes = []
  const entries = [entry(1), entry(2, 'failed'), entry(3, 'downloading'), entry(4, 'paused'), entry(5, 'queued'), entry(6, 'deleting')]
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return storage
    if (path === LIST_PATH) return list(entries)
    writes.push({ path, body: JSON.parse(options.body) })
    return { ok: true }
  }, { onDetail: (item, episode) => played.push([item.item_id, episode.id]) })
  await openEntries(ui)
  for (const [id, icon, action] of [['cache_1', 'play', /^播放/], ['cache_2', 'refresh', /^重试/]]) {
    const task = taskButton(ui, id)
    assert.match(task.props['aria-label'], action)
    assert.deepEqual(iconPaths(task), resolveIcon(icon).map(path => path.d))
    assert.equal(task.props['aria-pressed'], undefined)
  }
  assert.match(taskButton(ui, 'cache_3').props['aria-label'], /^暂停缓存/)
  assert.match(nodeText(taskButton(ui, 'cache_2')), /重试/)
  assert.match(nodeText(taskButton(ui, 'cache_3')), /暂停 · 50%/)
  assert.match(nodeText(taskButton(ui, 'cache_4')), /继续缓存/)
  assert.match(nodeText(taskButton(ui, 'cache_5')), /排队 · 暂停/)
  assert.equal(taskButton(ui, 'cache_6').props.disabled, true)
  assert.equal(button(ui, '完成'), undefined)
  assert.equal(button(ui, '删除整剧'), undefined)
  assert.equal(button(ui, '删除'), undefined)
  await click(button(ui, '多选'))
  assert.match(nodeText(taskButton(ui, 'cache_2')), /缓存失败/)
  assert.doesNotMatch(nodeText(taskButton(ui, 'cache_2')), /重试/)
  for (const task of entries.slice(0, -1)) {
    const button = taskButton(ui, task.id)
    assert.equal(button.props['aria-pressed'], false)
    assert.equal(button.props['data-online-cache-play'], undefined)
    await click(button)
    assert.equal(taskButton(ui, task.id).props['aria-pressed'], true)
  }
  assert.equal(taskButton(ui, 'cache_6').props.disabled, true)
  assert.ok(button(ui, '删除所选 5 集'))
  await click(taskButton(ui, 'cache_2'))
  assert.equal(taskButton(ui, 'cache_2').props['aria-pressed'], false)
  assert.ok(button(ui, '删除所选 4 集'))
  assert.deepEqual(played, [])
  assert.deepEqual(writes, [])
  await click(button(ui, '退出多选'))
  assert.equal(button(ui, '删除所选 4 集'), undefined)
  await click(button(ui, '多选'))
  assert.equal(taskButton(ui, 'cache_1').props['aria-pressed'], false)
  await click(button(ui, '退出多选'))
  await click(taskButton(ui, 'cache_1'))
  assert.deepEqual(played, [[ITEM, 'cache_1']])
  assert.equal(taskButton(ui, 'cache_1'), undefined)
})

test('explicit poster batch mode keeps episode choices across shows and ranges, without playing any entry', async t => {
  const episodes = Array.from({ length: 52 }, (_, index) => entry(index + 1))
  episodes[1] = entry(2, 'deleting')
  const listing = list(episodes), second = 'itm_' + '9'.repeat(32)
  const extra = { ...entry(1), id: 'extra', task_id: 'extra', identity: { ...identity(1), item_id: second } }
  listing.items.push({ ...listing.items[0], item_id: second, title: '另一部剧', total_count: 1, ready_count: 1, entries: [extra] })
  const details = []
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : listing,
    { onDetail: (item, episode) => details.push([item.item_id, episode?.id]) })
  const play = () => ui.find(node => node.props['data-online-cache-play'] === 'extra')
  assert.equal(posterMark(ui), undefined)
  assert.ok(play())
  await click(button(ui, '批量选择'))
  assert.equal(play(), undefined)
  assert.equal(detailButton(ui).props['aria-pressed'], false)
  assert.equal(posterMark(ui).type, 'span')
  assert.equal(posterMark(ui).props['aria-hidden'], 'true')
  assert.deepEqual(iconPaths(posterMark(ui)), [])
  assert.equal(nodeText(posterMark(ui)), '')
  await click(detailButton(ui, second))
  await openEntries(ui)
  await click(taskButton(ui, 'cache_1'))
  await selectPage(ui, Math.ceil(episodes.length / visibleIds(ui).length) - 1)
  await click(taskButton(ui, 'cache_52'))
  await click(button(ui, '完成'))
  assert.equal(detailButton(ui).props['aria-pressed'], 'mixed')
  assert.deepEqual(iconPaths(posterMark(ui)), resolveIcon('minus').map(path => path.d))
  assert.match(detailButton(ui).props.title, /已选 2 集/)
  assert.equal(detailButton(ui, second).props['aria-pressed'], true)
  assert.deepEqual(iconPaths(posterMark(ui, second)), resolveIcon('check').map(path => path.d))
  assert.ok(button(ui, '删除所选 3 集'))
  await click(detailButton(ui))
  assert.equal(detailButton(ui).props['aria-pressed'], true)
  assert.ok(button(ui, '删除所选 52 集'), 'one episode is already being deleted')
  await click(detailButton(ui))
  assert.equal(detailButton(ui).props['aria-pressed'], false)
  assert.ok(button(ui, '删除所选 1 集'))
  assert.deepEqual(details, [])
  await click(button(ui, '取消选择'))
  assert.equal(detailButton(ui, second).props['aria-pressed'], undefined)
  assert.equal(posterMark(ui, second), undefined)
  await click(detailButton(ui))
  await click(play())
  assert.deepEqual(details, [[ITEM, undefined], [second, 'extra']])
})

test('a poster with no selectable entries stays disabled in batch mode', async t => {
  const ui = await component(t, 'OnlineCacheView', {}, async path => path === STORAGE_PATH ? storage : list([entry(1, 'deleting')]))
  await click(button(ui, '批量选择'))
  assert.equal(detailButton(ui).props.disabled, true)
  assert.equal(button(ui, '全选所有作品').props.disabled, true)
  assert.equal(detailButton(ui).props['aria-pressed'], false)
  assert.deepEqual(iconPaths(posterMark(ui)), [])
  assert.equal(button(ui, '删除所选 0 集').props.disabled, true)
  await click(button(ui, '取消选择'))
  assert.equal(detailButton(ui).props.disabled, false)
  assert.match(nodeText(detailButton(ui)), /正在删除/)
})

const retryButton = (ui, scope) => ui.find(node => node.props['data-online-cache-retry'] === scope)
const retried = id => ({ id, retried: true, error_code: '' })

test('a poster retains failure counts, has one caption action and previews each selected work and line', async t => {
  const second = 'itm_' + '9'.repeat(32)
  const listing = list([entry(1, 'downloading'), entry(2, 'failed'),
    { ...entry(3), identity: { ...identity(3), line_id: 'ln_' + '9'.repeat(32) }, line_label: '备用线路', in_use: true }])
  const extra = { ...movieTask, id: 'extra', task_id: 'extra', identity: { ...movie, item_id: second }, in_use: true }
  listing.items.push({ ...listing.items[0], item_id: second, title: '合成电影', kind: 'movie',
    total_count: 1, ready_count: 1, entries: [extra] })
  const details = []
  const ui = await component(t, 'OnlineCacheView', {}, async path => {
    assert.ok([LIST_PATH, STORAGE_PATH].includes(path))
    return path === STORAGE_PATH ? storage : listing
  }, { onDetail: item => details.push(item.title) })
  const card = ui.find(node => node.props['data-online-cache-item'] === ITEM)
  const focus = []
  detailButton(ui).focus = options => focus.push(options)
  const clickText = () => card.props.onClick({ target: { closest: () => null } })
  clickText()
  card.props.onClick({ target: { closest: () => detailButton(ui) } })
  assert.deepEqual(focus, [{ preventScroll: true }])
  assert.deepEqual(details, ['合成长剧'])
  assert.ok(button(ui, '分集管理') && button(ui, '线路管理'))
  await click(button(ui, '批量选择'))
  clickText()
  await flush()
  assert.deepEqual(details, ['合成长剧'])
  assert.ok(posterMark(ui))
  assert.match(nodeText(detailButton(ui)), /1 集失败/)
  assert.match(nodeText(retryButton(ui, 'selected')), /重试所选失败项（1）/)
  await click(button(ui, '只选失败项'))
  assert.equal(detailButton(ui).props['aria-pressed'], 'mixed')
  await click(button(ui, '全选所有作品'))
  const bar = () => nodeText(ui.find(node => node.props['data-online-cache-batch'] !== undefined))
  assert.match(bar(), /已选 2 部 · 4 项/)
  assert.match(button(ui, '删除所选 4 项').props.class, /jz-button--danger/)
  await click(button(ui, '删除所选 4 项'))
  const works = ui.all().filter(node => node.props['data-online-cache-delete-work'] !== undefined)
  assert.equal(works.length, 2)
  assert.match(nodeText(works[0]), /合成长剧 · 3 集.*高清 · 第1集、第2集.*备用线路 · 第3集/)
  assert.match(nodeText(works[1]), /合成电影 · 1 条线路.*高清/)
  assert.match(ui.text(), /有播放会话的缓存（2 项）合成长剧 · 备用线路 · 第3集合成电影 · 高清/)
  assert.match(ui.text(), /将停止正在下载的任务（1 项）合成长剧 · 高清 · 第1集/)
  Object.assign(ui.viewing, { enabled: true, management_unlocked: true })
  await flush()
  assert.match(ui.text(), /有播放会话的缓存（2 项）/)
  ui.viewing.management_unlocked = false
  await flush()
  assert.doesNotMatch(ui.text(), /有播放会话的缓存/)
  assert.match(ui.text(), /将停止正在下载的任务（1 项）合成长剧 · 高清 · 第1集/)
  await click(button(ui, '保留缓存'))
  assert.match(bar(), /已选 2 部 · 4 项/)
  await click(button(ui, '清空选择'))
  assert.match(bar(), /已选 0 部 · 0 项/)
})

test('retry feedback stays in the batch bar with an actionable warning when refresh fails', async t => {
  let reads = 0
  const snapshots = []
  const failed = { ...entry(1, 'failed'), task_id: 'task_1', error_code: 'online_cache_disk_full' }
  const ui = await component(t, 'OnlineCacheView', {}, async path => {
    if (path === STORAGE_PATH) return storage
    if (path === LIST_PATH) {
      if (++reads === 2) throw { status: 409 }
      return list([reads === 1 ? failed : { ...failed, state: 'queued', error_code: '' }])
    }
    return { results: [retried('task_1')] }
  }, { onListed: value => snapshots.push(value) })
  await click(button(ui, '批量选择'))
  await click(button(ui, '只选失败项'))
  await click(retryButton(ui, 'selected'))
  assert.match(nodeText(ui.find(node => node.props['data-online-cache-batch'] !== undefined)),
    /已选 0 部 · 0 项.*已重新排队 1 项.*状态可能已变化.*重新读取/)
  assert.doesNotMatch(ui.text(), /1 集失败|缓存失败/)
  assert.match(ui.text(), /1 集等待缓存/)
  assert.equal(retryButton(ui, 'selected'), undefined)
  assert.equal(snapshots[0].items[0].entries[0].state, 'failed')
  assert.equal(snapshots.at(-1).items[0].entries[0].state, 'queued')
  assert.equal(snapshots.at(-1).items[0].entries[0].error_code, '')
  await click(button(ui, '重新读取'))
  assert.doesNotMatch(ui.text(), /状态可能已变化|1 集失败/)
  assert.equal(reads, 3)
})

test('batch retry validates the selection before authorization and discards a late unlock', async () => {
  const permission = deferred(), calls = []
  let unlocks = 0
  const client = cache.createOnlineCacheClient({
    authorize: () => { unlocks++; return permission.promise },
    request: async path => { calls.push(path) },
  })
  await assert.rejects(client.retryFailed([entry(1), entry(2, 'paused')]), /invalid cache selection/)
  await assert.rejects(client.retryFailed([{ ...entry(1, 'failed'), task_id: '../other' }]), /invalid cache selection/)
  assert.equal(unlocks, 0)
  const pending = client.retryFailed([entry(1, 'failed')])
  assert.equal(unlocks, 1)
  client.close()
  permission.resolve(true)
  assert.equal(await pending, null)
  assert.deepEqual(calls, [])
})

test('batch retry prevents duplicate writes and leaves only unsuccessful and unaffected selections checked', async t => {
  const response = deferred(), writes = []
  let rows = [entry(1), { ...entry(2, 'failed'), task_id: 'task_2' }, entry(3, 'failed')]
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return storage
    if (path === LIST_PATH) return list(rows)
    writes.push([path, JSON.parse(options.body).ids])
    return response.promise
  })
  await openEntries(ui)
  await click(button(ui, '多选'))
  await click(button(ui, '全选本剧'))
  await showFailures(ui, true)
  const retry = retryButton(ui, 'selected')
  retry.props.onClick()
  retry.props.onClick()
  await flush()
  assert.equal(retry.props.disabled, true)
  assert.deepEqual(writes, [['/api/online/cache/tasks/retry', ['task_2', 'cache_3']]])
  rows = [rows[0], { ...rows[1], state: 'queued' }, rows[2]]
  response.resolve({ results: [retried('task_2'), { id: 'cache_3', retried: false, error_code: 'online_cache_disk_full' }] })
  await flush()
  assert.match(ui.text(), /已重新排队 1 项，1 项未加入。.*磁盘空间不足/)
  assert.deepEqual(visibleIds(ui), ['cache_3'])
  assert.match(nodeText(retryButton(ui, 'selected')), /重试所选失败项（1）/)
  await showFailures(ui, false)
  assert.deepEqual(visibleIds(ui).map(id => taskButton(ui, id).props['aria-pressed']), [true, false, true])
})

test('batch retry rejects a success receipt for a different task without clearing the selection', async t => {
  let changes = 0
  const ui = await component(t, 'OnlineCacheView', {}, async path => {
    if (path === STORAGE_PATH) return storage
    if (path === LIST_PATH) return list([entry(1, 'failed'), entry(2, 'failed')])
    return { results: [retried('cache_2')] }
  }, { onChanged: () => changes++ })
  await openEntries(ui)
  await selectForDeletion(ui, 'cache_1')
  await click(retryButton(ui, 'selected'))
  assert.equal(changes, 0)
  assert.match(ui.text(), /缓存操作未完成/)
  assert.doesNotMatch(ui.text(), /已重新排队/)
  assert.equal(taskButton(ui, 'cache_1').props['aria-pressed'], true)
  assert.equal(retryButton(ui, 'selected').props.disabled, false)
})

test('batch retry ignores a late receipt when a capacity read revokes cache access', async t => {
  const capacity = deferred(), response = deferred()
  let signal, changes = 0, reads = 0
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return capacity.promise
    if (path === LIST_PATH) { reads++; return list([entry(1, 'failed')]) }
    signal = options.signal
    return response.promise
  }, { onChanged: () => changes++ })
  retryButton(ui, 'all').props.onClick(); await flush()
  assert.equal(signal.aborted, false)
  capacity.reject({ status: 403 }); await flush()
  assert.equal(signal.aborted, true)
  response.resolve({ results: [retried('cache_1')] }); await flush()
  assert.equal(changes, 0)
  assert.equal(reads, 1)
  assert.match(ui.text(), /当前观看身份无法读取/)
  assert.doesNotMatch(ui.text(), /合成长剧|已重新排队/)
})

test('retrying the final failure keeps the failed-only filter and never exposes another episode as a failed task', async t => {
  let entries = [entry(1), entry(2, 'failed')]
  const ui = await component(t, 'OnlineCacheView', {}, async (path, options) => {
    if (path === STORAGE_PATH) return storage
    if (path === LIST_PATH) return list(entries)
    assert.equal(path, '/api/online/cache/tasks/cache_2/actions')
    assert.deepEqual(JSON.parse(options.body), { action: 'retry' })
    entries = [entry(1), entry(2, 'queued')]
    return entries[1]
  })
  await openEntries(ui)
  await showFailures(ui, true)
  await click(taskButton(ui, 'cache_2'))
  assert.match(ui.text(), /没有失败任务/)
  assert.equal(button(ui, '删除整剧'), undefined)
  assert.equal(ui.find(node => node.props['data-online-cache-entry'] !== undefined), undefined)
  await showFailures(ui, false)
  assert.equal(taskButton(ui, 'cache_2').props['data-online-cache-state'], 'queued')
})

test('deleting selected failures only submits those entries, preserving the selection outside the filter', async t => {
  const { ui, writes } = await cacheWithDeletion(t, [entry(1), entry(2, 'failed'), entry(3, 'failed')])
  await selectForDeletion(ui, 'cache_1')
  await click(taskButton(ui, 'cache_2'))
  await showFailures(ui, true)
  assert.equal(detailButton(ui).props['aria-pressed'], undefined)
  await click(button(ui, '删除所选 1 集'))
  assert.match(ui.text(), /即将删除“合成长剧 · 第2集 · 高清”的缓存/)
  assert.deepEqual(writes, [])
  await button(ui, '确认删除 1 集').props.onClick(); await flush()
  assert.deepEqual(writes, [['cache_2']])
  assert.ok(ui.find(node => node.props['data-online-cache-entry'] === 'cache_3'))
  await showFailures(ui, false)
  assert.equal(taskButton(ui, 'cache_1').props['aria-pressed'], true)
  assert.ok(button(ui, '删除所选 1 集'))
  await closeEntries(ui)
  assert.equal(button(ui, '删除所选 1 集'), undefined)
  assert.equal(detailButton(ui).props['aria-pressed'], undefined)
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
  assert.equal(detailButton(ui).props['aria-label'], '打开缓存详情 合成长剧')
  assert.match(ui.text(), /正在读取缓存容量/)
  slowStorage.reject(new Error('unavailable')); await flush()
  assert.match(ui.text(), /暂时无法读取缓存容量/)
  assert.equal(detailButton(ui).props['aria-label'], '打开缓存详情 合成长剧')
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
  assert.equal(detailButton(ui).props['aria-label'], '打开缓存详情 合成长剧')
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
  await openEntries(ui)
  await selectForDeletion(ui, 'cache_1')
  await click(button(ui, '删除所选 1 集'))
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
  await openEntries(ui)
  assert.equal(ui.find(node => node.props['data-online-cache-entry'] === 'cache_1'), undefined)
  assert.ok(ui.find(node => node.props['data-online-cache-entry'] === 'cache_2'))
})

test('the episode button fills as downloads advance, polling more frequently than disk capacity', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  let listReads = 0, storageReads = 0
  const ui = await component(t, 'OnlineCacheView', {}, async path => {
    if (path === STORAGE_PATH) { storageReads++; return storage }
    assert.equal(path, LIST_PATH)
    listReads++
    return list([{ ...entry(1, 'downloading'), total_bytes: null, completed_resources: listReads, total_resources: 10 }])
  })
  await openEntries(ui)
  const episode = () => taskButton(ui, 'cache_1')
  const fill = () => episode().children.find(node => node.props['data-online-cache-fill'] !== undefined)
  assert.match(nodeText(episode()), /10%/)
  assert.ok(!episode().children.some(node => node.type === 'progress'))
  assert.equal(fill().props.style.width, '10%')
  for (let interval = 1; interval <= 7; interval++) {
    t.mock.timers.tick(2000); await flush()
    assert.equal(listReads, interval + 1)
    assert.equal(storageReads, 1)
  }
  assert.match(nodeText(episode()), /80%/)
  assert.equal(fill().props.style.width, '80%')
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
  await openEntries(ui)
  await selectForDeletion(ui, 'cache_1')
  await click(button(ui, '删除所选 1 集'))
  await button(ui, '确认删除 1 集').props.onClick(); await flush()
  assert.equal(signals.length, 2)
  assert.equal(signals[0].aborted, true)
  assert.match(ui.text(), /已用 0 B/)
  staleStorage.resolve(storage); await flush()
  assert.match(ui.text(), /已用 0 B/)
})

test('cache index matches the first valid entry with the full playback identity', () => {
  const first = entry(1, 'failed')
  const alternate = { ...entry(1), identity: { ...identity(1), line_id: 'ln_' + '5'.repeat(32) } }
  const rows = [null, {}, { identity: { ...identity(1), extra: true } }, first, alternate, entry(1), movieTask]
  const lookup = cache.indexOnlineCacheEntries(rows)
  assert.equal(lookup(identity(1)), first)
  assert.equal(lookup({ ...alternate.identity }), alternate)
  assert.equal(lookup({ ...movie }), movieTask)
  for (const miss of [null, {}, rows[2].identity, identity(2), { ...identity(1), line_id: null },
    { ...identity(1), item_id: 'itm_' + '7'.repeat(32) }, { ...identity(1), source_id: 'src_' + '8'.repeat(32) }]) {
    assert.equal(lookup(miss), null)
    assert.equal(cache.onlineCachedEntry(rows, miss), null)
  }
})

test('matching a long series reads each task identity once per snapshot', () => {
  let reads = 0
  const rows = Array.from({ length: 2000 }, (_, index) => ({
    get identity() { reads++; return identity(index + 1) },
  }))
  const lookup = cache.indexOnlineCacheEntries(rows)
  rows.forEach((row, index) => assert.equal(lookup(identity(index + 1)), row))
  assert.equal(reads, rows.length)
})
