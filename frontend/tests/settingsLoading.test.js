import test from 'node:test'
import assert from 'node:assert/strict'
import * as Vue from 'vue'
import { loadSfc } from './helpers/loadSfc.js'
import { renderHarness, deferred, flush, nodeText } from './helpers/renderHarness.js'
import { settingsAssistantHost } from '../src/settingsAssistantHost.js'

const sampleLibraries = [
  { id: 7, name: '电影', kind: 'movie', media_library_id: 2 },
  { id: 9, name: '剧集', kind: 'tv', media_library_id: 3 },
]

async function mountSettings(t, { query = { sec: 'sec-files', library: '7', media: '2' }, requestImport } = {}) {
  const previousWindow = globalThis.window
  const listeners = new Map()
  globalThis.window = {
    addEventListener(name, callback) {
      if (!listeners.has(name)) listeners.set(name, new Set())
      listeners.get(name).add(callback)
    },
    removeEventListener(name, callback) { listeners.get(name)?.delete(callback) },
    dispatchEvent(event) { for (const callback of listeners.get(event.type) || []) callback(event) },
    scrollTo() {},
  }
  const libraryRequest = deferred()
  const otherRequests = new Map(['/api/settings', '/api/jobs/stats', '/api/tv/stats', '/api/data-usage', '/api/metadata/providers']
    .map(path => [path, deferred()]))
  const requested = [], libraryLoads = [], focusCalls = []
  let libraries = [], currentMedia = null, toolProps, emitLibraryChange
  const route = Vue.reactive({ path: '/settings', query })
  const router = { afterEach: () => () => {}, push: async target => { route.query = target.query } }
  const blank = { setup: () => () => Vue.h('div') }
  const tools = {
    props: ['libs', 'currentMediaId', 'librariesReady', 'librariesError', 'active'],
    setup(props, { expose }) {
      toolProps = props
      expose({ focus: async target => { focusCalls.push({ ...target }) } })
      return () => Vue.h('div')
    },
  }
  const libraryPanel = {
    emits: ['changed'],
    setup(_props, { emit, expose }) {
      emitLibraryChange = () => emit('changed')
      expose({ ensure() {} })
      return () => Vue.h('div')
    },
  }
  const component = await loadSfc(new URL('../src/views/Settings.vue', import.meta.url), {
    vue: { ...Vue, vShow: {}, vModelCheckbox: {}, vModelSelect: {}, vModelText: {} },
    'vue-router': { useRoute: () => route, useRouter: () => router, onBeforeRouteLeave() {}, onBeforeRouteUpdate() {} },
    '../api.js': { api: (path, options) => {
      requested.push(path)
      if (requestImport && path.startsWith('/api/jobs/import-imdb')) return requestImport(path, options)
      assert.ok(otherRequests.has(path), 'Unexpected settings request: ' + path)
      return otherRequests.get(path).promise
    }, setToken() {} },
    '../libraries.js': {
      listLibs: () => libraries,
      currentMediaId: () => currentMedia,
      loadLibs: async (_api, options) => {
        libraryLoads.push(options)
        libraries = await libraryRequest.promise
        currentMedia = libraries[0]?.media_library_id ?? null
      },
    },
    '../components/TmdbSettingsPanel.vue': { default: blank },
    '../components/AiSettingsPanel.vue': { default: blank },
    '../components/LibrariesPanel.vue': { default: libraryPanel },
    '../components/LibraryToolsPanel.vue': { default: tools },
    '../components/StorageUsagePanel.vue': { default: blank },
  })
  const ui = renderHarness(component)
  const finishOtherRequests = () => { for (const pending of otherRequests.values()) pending.resolve({}) }
  t.after(async () => {
    try {
      libraryRequest.resolve([])
      finishOtherRequests()
      await flush()
      ui.app.unmount()
      assert.equal(settingsAssistantHost.value, null, 'Leaving settings releases management actions')
      assert.equal(listeners.get('jzmedia:libraries-changed')?.size || 0, 0, 'Unmount removes the recovery listener')
      assert.equal(listeners.get('beforeunload')?.size || 0, 0, 'Unmount removes the draft refresh guard')
    } finally { globalThis.window = previousWindow }
  })
  await flush()
  return {
    ...ui, route, libraryRequest, requested, libraryLoads, focusCalls, finishOtherRequests,
    get toolProps() { return toolProps },
    notifyPanelChanged: () => emitLibraryChange(),
    publishLibraries(items, media) {
      libraries = items
      currentMedia = media
      window.dispatchEvent({ type: 'jzmedia:libraries-changed' })
    },
  }
}

test('cold library failure stays distinct from empty; a successful global refresh restores the current deep link', async t => {
  const ui = await mountSettings(t)
  assert.equal(ui.toolProps.librariesReady, false)
  assert.equal(ui.toolProps.librariesError, '')
  assert.deepEqual(ui.focusCalls, [])
  ui.libraryRequest.reject(new Error('NAS 连接暂不可用'))
  await flush()
  assert.equal(ui.toolProps.librariesReady, false, 'A failed request must not become a loaded empty library list')
  assert.equal(ui.toolProps.librariesError, 'NAS 连接暂不可用')
  assert.deepEqual(ui.toolProps.libs, [])
  assert.deepEqual(ui.focusCalls, [])

  // LibrariesPanel emits changed after both successful and failed operations.
  // That notification alone must not certify that the global library list loaded.
  ui.route.query = { sec: 'sec-libraries' }
  await flush()
  ui.notifyPanelChanged()
  await flush()
  assert.equal(ui.toolProps.librariesReady, false)
  assert.equal(ui.toolProps.librariesError, 'NAS 连接暂不可用')
  ui.route.query = { sec: 'sec-files', library: '9', media: '3' }
  await flush()
  assert.deepEqual(ui.focusCalls, [])

  ui.publishLibraries(sampleLibraries, 3)
  await flush()
  assert.equal(ui.toolProps.librariesReady, true)
  assert.equal(ui.toolProps.librariesError, '')
  assert.deepEqual(ui.toolProps.libs.map(library => library.id), [7, 9])
  assert.equal(ui.toolProps.currentMediaId, 3)
  assert.deepEqual(ui.focusCalls, [{ page: 'sec-files', sec: 'sec-files', library: 9, media: 3, ids: [], files_path: '' }])
  assert.equal(ui.libraryLoads.length, 1, 'The successful event supplies the already-loaded list without another request')

  ui.route.query = { sec: 'sec-restore', library: '7', media: '2', ids: '11,12' }
  await flush()
  assert.deepEqual(ui.focusCalls.at(-1), { page: 'sec-libtools', sec: 'sec-restore', library: 7, media: 2, ids: [11, 12], files_path: '' })
})

test('library tools focus as soon as their list loads, while unrelated settings and statistics remain pending', async t => {
  const ui = await mountSettings(t)
  assert.deepEqual(new Set(ui.requested), new Set(['/api/settings', '/api/jobs/stats', '/api/tv/stats', '/api/data-usage', '/api/metadata/providers']))
  ui.libraryRequest.resolve(sampleLibraries)
  await flush()
  assert.equal(ui.toolProps.librariesReady, true)
  assert.equal(ui.toolProps.librariesError, '')
  assert.deepEqual(ui.focusCalls, [{ page: 'sec-files', sec: 'sec-files', library: 7, media: 2, ids: [], files_path: '' }],
    'Tool focus cannot wait for Promise.all of settings, stats and provider status')
  ui.finishOtherRequests()
  await flush()
  assert.equal(ui.focusCalls.length, 1, 'Finishing unrelated requests must not reset the current tool again')
})

test('a successfully loaded empty library list can show the empty state', async t => {
  const ui = await mountSettings(t)
  ui.libraryRequest.resolve([])
  await flush()
  assert.equal(ui.toolProps.librariesReady, true)
  assert.equal(ui.toolProps.librariesError, '')
  assert.deepEqual(ui.toolProps.libs, [])
})

test('the global assistant follows the active settings section and currently loaded libraries', async t => {
  const ui = await mountSettings(t)
  const host = settingsAssistantHost.value
  assert.equal(host.dialogProps.section, 'sec-files')
  assert.equal(host.dialogProps.librariesReady, false)
  ui.libraryRequest.resolve(sampleLibraries)
  await flush()
  assert.equal(host.dialogProps.librariesReady, true)
  assert.deepEqual(host.dialogProps.libraries.map(library => library.id), [7, 9])

  const previousContext = host.dialogProps.contextKey
  assert.equal(await host.configure(), true)
  await flush()
  assert.equal(host.dialogProps.section, 'sec-ai')
  assert.notEqual(host.dialogProps.contextKey, previousContext)
})

const importPath = '/api/jobs/import-imdb'
const importButton = (ui, label) => ui.find(node => node.type === 'button' && nodeText(node) === label)

test('IMDb cancellation waits for an exact job ID and cannot be overwritten by an older running poll', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const started = deferred(), firstPoll = deferred(), cancelled = deferred()
  let starts = 0, polls = 0, cancellations = 0
  const ui = await mountSettings(t, { query: { sec: 'sec-offline' }, requestImport: (path, options) => {
    if (path === importPath && options?.method === 'POST') { starts++; return started.promise }
    if (path === importPath) return { job_id: '', state: 'idle' }
    if (path === `${importPath}/abc123`) return ++polls === 1 ? firstPoll.promise : { job_id: 'abc123', state: 'cancelled', done: 12 }
    assert.equal(path, `${importPath}/abc123/cancel`)
    assert.equal(options.method, 'POST')
    cancellations++
    return cancelled.promise
  } })
  const start = importButton(ui, '导入离线数据')
  start.props.onClick()
  start.props.onClick()
  await flush()
  assert.equal(starts, 1)
  assert.equal(importButton(ui, '取消导入'), undefined)
  started.resolve({ job_id: 'abc123', resumed: false })
  await flush()
  const cancel = importButton(ui, '取消导入')
  cancel.props.onClick()
  cancel.props.onClick()
  await flush()
  assert.equal(cancellations, 1)
  assert.equal(cancel.props.disabled, true)
  t.mock.timers.tick(3000)
  assert.equal(polls, 1, 'No second status request while the first remains in flight')
  cancelled.resolve({ job_id: 'abc123', state: 'cancelling' })
  firstPoll.resolve({ job_id: 'abc123', state: 'running', done: 11 })
  await flush()
  assert.match(ui.text(), /正在取消导入，等待任务停止/)
  assert.equal(start.props.disabled, true)
  t.mock.timers.tick(1500)
  await flush()
  assert.match(ui.text(), /导入已取消，已写入的 12 条保留/)
  assert.equal(importButton(ui, '取消导入'), undefined)
  assert.equal(start.props.disabled, false)
})

test('reopening offline settings restores the active IMDb job and its completion beats a late cancellation error', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const lateCancel = deferred()
  let cancellations = 0
  const ui = await mountSettings(t, { query: { sec: 'sec-offline' }, requestImport: (path, options) => {
    if (path === importPath) return { job_id: 'active', state: 'running', done: 18 }
    if (path === `${importPath}/active`) return { job_id: 'active', state: 'done', done: 20 }
    assert.equal(path, `${importPath}/active/cancel`)
    assert.equal(options.method, 'POST')
    if (++cancellations === 1) throw new Error('暂时断线')
    return lateCancel.promise
  } })
  const cancel = importButton(ui, '取消导入')
  assert.match(ui.text(), /已处理 18 条/)
  cancel.props.onClick()
  await flush()
  assert.match(ui.text(), /取消请求失败，可重试/)
  assert.equal(cancel.props.disabled, false)
  cancel.props.onClick()
  t.mock.timers.tick(1500)
  await flush()
  lateCancel.reject(new Error('请求超时'))
  await flush()
  assert.match(ui.text(), /导入完成：20 条/)
  assert.doesNotMatch(ui.text(), /取消请求失败|请求超时/)
  assert.equal(importButton(ui, '取消导入'), undefined)
})
