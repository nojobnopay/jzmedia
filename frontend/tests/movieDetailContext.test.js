import test from 'node:test'
import assert from 'node:assert/strict'
import * as Vue from 'vue'
import { loadSfc } from './helpers/loadSfc.js'
import { renderHarness, flush, deferred, nodeText } from './helpers/renderHarness.js'

const bindText = (element, binding) => { element.props.value = binding.value }
const vue = { ...Vue, vShow: {}, vModelText: { mounted: bindText, updated: bindText }, vModelSelect: {}, vModelCheckbox: {} }
const blank = { setup: () => () => Vue.h('div') }
const button = (ui, label) => ui.find(node => node.type === 'button' && nodeText(node).trim() === label)
const movie = (id, metadata = {}) => ({ id, title: '影片' + id, library_id: 7, tmdb_id: 100 + id,
  watched: 0, needs_review: true, genres: [], persons: [], versions: [], ...metadata })
const writes = ui => ui.requests.filter(request => ['POST', 'PATCH'].includes(request.opts.method) && request.path !== '/api/stream/versions')
const environments = new WeakMap()

async function detailPage(t, options = {}) {
  let environment = environments.get(t)
  if (!environment) {
    const descriptors = new Map(['window', 'document', 'fetch'].map(key => [key, Object.getOwnPropertyDescriptor(globalThis, key)]))
    for (const key of ['window', 'document']) Object.defineProperty(globalThis, key, {
      configurable: true, value: { addEventListener() {}, removeEventListener() {} },
    })
    environment = { pages: [] }
    environments.set(t, environment)
    t.after(() => {
      for (const page of environment.pages) page.app.unmount()
      for (const [key, descriptor] of descriptors) {
        if (descriptor) Object.defineProperty(globalThis, key, descriptor)
        else delete globalThis[key]
      }
    })
  }
  Object.defineProperty(globalThis, 'fetch', { configurable: true, value: (...args) => options.fetch?.(...args) ?? Promise.resolve({ ok: false }) })
  const route = Vue.reactive({ path: options.path || '/m/1', params: { id: '1' }, query: {} })
  const requests = [], polls = new Map()
  const player = {
    props: ['versionId'], emits: ['close', 'watched'],
    setup(props, { emit, expose }) {
      expose({ saveFinal: () => options.saveFinal?.() ?? Promise.resolve() })
      return () => Vue.h('section', [Vue.h('span', '播放器' + props.versionId),
        Vue.h('button', { onClick: () => emit('close') }, '关闭测试播放器'),
        Vue.h('button', { onClick: () => emit('watched') }, '模拟播放已看')])
    },
  }
  const editor = {
    emits: ['saved', 'matched'], setup: (_props, { emit }) => () => Vue.h('section', [
      Vue.h('button', { onClick: () => emit('saved') }, '模拟资料保存'),
      Vue.h('button', { onClick: () => emit('matched', { background: { poster: true } }) }, '模拟匹配完成'),
    ]),
  }
  const component = await loadSfc(new URL('../src/views/Detail.vue', import.meta.url), {
    vue, 'vue-router': { useRoute: () => route, useRouter: () => ({ push() {} }) },
    '../api.js': { posterUrl: path => path, scopedArtworkUrl: path => path, api: (path, opts = {}) => {
      const request = { path, opts }
      requests.push(request)
      const override = options.api?.(path, opts, request)
      if (override !== undefined) return override
      const id = path.match(/^\/api\/movies\/(\d+)$/)?.[1]
      if (id) return Promise.resolve(movie(Number(id), options.metadata))
      if (path === '/api/stream/versions') {
        const vid = JSON.parse(opts.body).movie_id
        return Promise.resolve({ versions: [{ version_id: vid, playable: true, method: 'transcode',
          duration: 600, audio_count: 0, sub_count: 0 }], best_version_id: vid })
      }
      if (path === '/api/health') return Promise.resolve({ ffmpeg: true })
      if (path.startsWith('/api/stream/progress?')) return Promise.resolve(null)
      if (path.includes('/similar')) return Promise.resolve({ items: [] })
      if (path.endsWith('/files') || path.endsWith('/collection-hint')) return Promise.resolve(null)
      if (['POST', 'PATCH'].includes(opts.method)) {
        Object.assign(request, deferred())
        return request.promise
      }
      throw new Error('Unexpected API request: ' + path)
    } },
    '../libraries.js': { currentMediaId: () => 7, isRemoteVideoLib: () => false },
    '../aiDiscoveryNav.js': { aiNavigationContext: path => options.discoveryVersion && path === '/m/1'
      ? { origin: '/tv', version: options.discoveryVersion } : null },
    '../caps.js': { getCaps: () => options.caps?.() ?? Promise.resolve({}) },
    '../usePolling.js': { usePolling: tick => {
      const poll = { tick, starts: 0, active: Vue.ref(false), start() { this.starts++; this.active.value = true }, stop() { this.active.value = false } }
      polls.set(tick.name, poll)
      return poll
    } },
    '../useFocusTrap.js': { useFocusTrap() {} },
    '../viewing.js': { isChildren: Vue.ref(false), viewing: Vue.reactive(options.viewing || { enabled: false }),
      ensureManagement: () => options.ensureManagement?.() ?? Promise.resolve(true) },
    '../components/PlayerModal.vue': { default: player }, '../components/MovieEditPanel.vue': { default: editor },
    ...Object.fromEntries(['ContentPolicyButton', 'MediaBackdrop', 'MediaOverview', 'SimilarRow', 'CastWall', 'CrewRow',
      'MovieUploadPanel', 'MovieFileManager', 'MovieCollectionsPanel'].map(name => [`../components/${name}.vue`, { default: blank }])),
  })
  const ui = renderHarness(component)
  environment.pages.push(ui)
  await flush()
  return { ...ui, route, requests, polls, navigate(id) { route.path = '/m/' + id; route.params.id = String(id) },
    leave() { route.path = '/'; route.params = {} } }
}

test('a late movie read after saving watched state cannot replace another detail', async t => {
  const followup = deferred()
  let delay = false
  const ui = await detailPage(t, { api: path => path === '/api/movies/1' && delay ? followup.promise : undefined })
  button(ui, '标记已看').props.onClick()
  delay = true
  writes(ui)[0].resolve({ ok: true })
  await flush()
  ui.navigate(2)
  await flush()
  followup.resolve(movie(1, { title: '旧影片资料', watched: 1 }))
  await flush()
  assert.match(ui.text(), /影片2/)
  assert.doesNotMatch(ui.text(), /旧影片资料/)
})

test('leaving movie detail after a submitted write prevents new reads or feedback', async t => {
  for (const label of ['标记已看', '匹配正确', '更新资料']) {
    const ui = await detailPage(t)
    button(ui, label).props.onClick()
    const write = writes(ui)[0]
    assert.equal(write.opts.signal, undefined)
    ui.leave()
    await flush()
    const count = ui.requests.length
    write.resolve({ ok: true, changed: true })
    await flush()
    assert.equal(ui.requests.length, count)
    assert.ok(ui.requests.every(request => !request.path.includes('undefined')))
    ui.app.unmount()
  }
})

test('late confirmation errors cannot change a newer movie or release its active operation', async t => {
  const ui = await detailPage(t)
  button(ui, '匹配正确').props.onClick()
  ui.navigate(2)
  await flush()
  button(ui, '匹配正确').props.onClick()
  assert.equal(writes(ui).length, 2)
  writes(ui)[0].reject(new Error('上一影片错误'))
  await flush()
  assert.equal(button(ui, '匹配正确').props.disabled, true)
  assert.doesNotMatch(ui.text(), /上一影片错误/)
  writes(ui)[1].resolve({ ok: true })
  await flush()
})

test('feedback already shown for a movie is cleared when the next movie opens', async t => {
  const ui = await detailPage(t)
  button(ui, '标记已看').props.onClick()
  writes(ui)[0].reject(new Error('本片保存失败'))
  await flush()
  assert.match(ui.text(), /本片保存失败/)
  ui.navigate(2)
  await flush()
  assert.match(ui.text(), /影片2/)
  assert.doesNotMatch(ui.text(), /本片保存失败/)
})

test('movie confirmation and watched saves remain single-flight and refresh the same movie normally', async t => {
  for (const label of ['标记已看', '匹配正确']) {
    let changed = false
    const ui = await detailPage(t, { path: '/m/1/', api: path => path === '/api/movies/1' && changed
      ? Promise.resolve(movie(1, { watched: 1, needs_review: false })) : undefined })
    const action = button(ui, label).props.onClick
    action(); action()
    assert.equal(writes(ui).length, 1)
    changed = true
    writes(ui)[0].resolve({ ok: true })
    await flush()
    assert.match(ui.text(), /已保存/)
    assert.ok(button(ui, '标记未看'))
    assert.equal(button(ui, '匹配正确'), undefined)
    ui.app.unmount()
  }
})

test('metadata refresh polling stops during its timer or ignores a late movie read after navigation', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  for (const phase of ['timer', 'request']) {
    const late = deferred()
    let polling = false
    const ui = await detailPage(t, { api: path => path === '/api/movies/1' && polling ? late.promise : undefined })
    button(ui, '更新资料').props.onClick()
    writes(ui)[0].resolve({ changed: true })
    await flush()
    polling = true
    if (phase === 'request') { t.mock.timers.tick(3000); await flush() }
    ui.navigate(2)
    await flush()
    const count = ui.requests.length
    late.resolve(movie(1, { title: '旧轮询资料', poster_path: 'old.jpg' }))
    t.mock.timers.tick(60000)
    await flush()
    assert.equal(ui.requests.length, count)
    assert.match(ui.text(), /影片2/)
    assert.doesNotMatch(ui.text(), /旧轮询资料|影片资料已更新/)
    ui.app.unmount()
  }
})

test('closing a player waits for its save but cannot refresh progress after leaving the movie', async t => {
  const save = deferred()
  const ui = await detailPage(t, { saveFinal: () => save.promise })
  button(ui, '播放影片').props.onClick()
  await flush()
  assert.match(ui.text(), /播放器1/)
  button(ui, '关闭测试播放器').props.onClick()
  ui.navigate(2)
  await flush()
  const count = ui.requests.length
  save.resolve()
  await flush()
  assert.equal(ui.requests.length, count)
  assert.doesNotMatch(ui.text(), /播放器1/)
})

test('progress from another version cannot replace the selected version progress', async t => {
  const old = deferred(), selected = deferred()
  const ui = await detailPage(t, {
    metadata: { versions: [{ id: 1, file_path: 'one.mkv' }, { id: 11, file_path: 'eleven.mkv' }] },
    api: path => path === '/api/stream/progress?version_id=1' ? old.promise
      : path === '/api/stream/progress?version_id=11' ? selected.promise : undefined,
  })
  const selector = ui.find(node => node.type === 'select' && node.props['aria-label'] === '播放版本')
  selector.props.onChange({ target: { value: '11' } })
  selected.resolve({ version_id: 11, position: 2180.9, duration: 6900 })
  await flush()
  assert.ok(button(ui, '从 36:20 继续'))
  old.resolve({ version_id: 1, position: 180, duration: 600 })
  await flush()
  const play = button(ui, '从 36:20 继续')
  assert.ok(play)
  assert.doesNotMatch(ui.text(), /3:00/)
  play.props.onClick()
  await flush()
  assert.match(ui.text(), /播放器11/)
})

test('movie versions foreground edition and quality, disambiguate collisions, and respect a selection made during probing', async t => {
  const probe = deferred()
  const versions = [
    { id: 1, edition: '院线版', spec: '1080p', file_path: '电影/原版.mkv' },
    { id: 2, edition: '修复版', file_path: 'folder/高清.mkv' },
    { id: 3, edition: '院线版', spec: '1080p', file_path: 'D:\\电影\\配音.mkv' },
    { id: 4, file_path: '默片.mp4' },
    { id: 5, file_path: 'other/默片.mp4' },
  ]
  const ui = await detailPage(t, { metadata: { versions }, api: path => {
    if (path === '/api/stream/versions') return probe.promise
    if (path === '/api/stream/progress?version_id=2') return { version_id: 2, position: 3800, duration: 9000 }
  } })
  const selector = () => ui.find(n => n.props['aria-label'] === '播放版本')
  selector().props.onChange({ target: { value: '2' } })
  await flush()
  assert.ok(button(ui, '从 1:03:20 继续'))
  probe.resolve({ best_version_id: 1, versions: versions.map(v => ({
    version_id: v.id, playable: true, method: 'direct', height: v.id === 2 ? 2160 : 0,
    duration_text: v.id === 2 ? '2:30:00' : '1:50:00', vcodec: 'h265',
  })) })
  await flush()
  assert.equal(selector().props.value, 2)
  assert.deepEqual(selector().children.filter(n => n.type === 'option').map(n => nodeText(n).trim()), [
    '院线版 · 1080p · 原版.mkv', '修复版 · 4K', '院线版 · 1080p · 配音.mkv', '默片.mp4 · #4', '默片.mp4 · #5',
  ])
  assert.match(nodeText(ui.find(n => n.props.class === 'meta-line')), /2:30:00/)
  assert.match(nodeText(ui.find(n => n.props.class === 'card-block facts')), /4K · H265/)
  assert.ok(button(ui, '从 1:03:20 继续'))
  assert.deepEqual(ui.requests.filter(r => r.path.startsWith('/api/stream/progress?')).map(r => r.path), ['/api/stream/progress?version_id=2'])
})

test('movie play action clears the old clock on switch and matches player completion and legacy-duration behavior', async t => {
  const pending = deferred()
  const versions = Array.from({ length: 8 }, (_, i) => ({ id: i + 1, file_path: (i + 1) + '.mkv' }))
  const saves = [
    { position: 2180, duration: 6900 }, pending.promise, { position: 15, duration: 600 },
    { position: 0, duration: 0 }, { version_id: 42, position: 90, duration: 900 },
    { position: 145, duration: 180 }, { position: 145, duration: 10 }, { position: 60, duration: 0 },
  ]
  const ui = await detailPage(t, { metadata: { versions }, api: path => {
    if (path === '/api/stream/versions') return { versions: versions.map(v => ({ version_id: v.id, playable: true })), best_version_id: 1 }
    const id = new URL(path, 'http://fixture/').searchParams.get('version_id')
    if (id) return saves[Number(id) - 1]
  } })
  const change = async id => {
    ui.find(n => n.props['aria-label'] === '播放版本').props.onChange({ target: { value: id } })
    await flush()
  }
  assert.ok(button(ui, '从 36:20 继续'))
  await change(2)
  assert.ok(button(ui, '播放影片'))
  assert.doesNotMatch(ui.text(), /36:20/)
  pending.reject(new Error('暂时无法读取'))
  await flush()
  assert.ok(button(ui, '播放影片'))
  for (const id of [3, 4, 5, 6]) {
    await change(id)
    assert.ok(button(ui, '播放影片'))
  }
  await change(7)
  assert.ok(button(ui, '从 2:25 继续'))
  await change(8)
  assert.ok(button(ui, '从 1:00 继续'))
})

test('a player watched event fixes its movie identity before the write and stops following after navigation', async t => {
  const ui = await detailPage(t)
  button(ui, '播放影片').props.onClick()
  await flush()
  button(ui, '模拟播放已看').props.onClick()
  assert.deepEqual(JSON.parse(writes(ui)[0].opts.body), { ids: [1], ops: { watched: true } })
  ui.navigate(2)
  await flush()
  const count = ui.requests.length
  writes(ui)[0].resolve({ ok: true })
  await flush()
  assert.equal(ui.requests.length, count)
  assert.doesNotMatch(ui.text(), /已保存|播放器1/)
})

test('prewarm snapshots its version and quality, blocks duplicate starts and ignores a late startup', async t => {
  const caps = deferred()
  let checks = 0
  const ui = await detailPage(t, { caps: () => ++checks === 1 ? Promise.resolve({}) : caps.promise })
  const start = button(ui, '开始预转码').props.onClick
  start(); start()
  await flush()
  assert.equal(button(ui, '开始预转码').props['aria-busy'], true)
  ui.find(node => node.props.id === 'pre-quality').props['onUpdate:modelValue']('720p')
  caps.resolve({ h264: true })
  await flush()
  assert.equal(writes(ui).length, 1)
  assert.deepEqual(JSON.parse(writes(ui)[0].opts.body), { version_id: 1, quality: 'auto', audio: 0, caps: { h264: true } })
  ui.navigate(2)
  await flush()
  writes(ui)[0].resolve({ job_id: 'old-prewarm' })
  await flush()
  assert.equal(ui.polls.get('pollPrewarm').starts, 0)
  assert.doesNotMatch(ui.text(), /已开始，后台转码中/)
})

test('prewarm capability detection cannot submit a write after the movie has been left', async t => {
  const caps = deferred()
  let checks = 0
  const ui = await detailPage(t, { caps: () => ++checks === 1 ? Promise.resolve({}) : caps.promise })
  button(ui, '开始预转码').props.onClick()
  ui.leave()
  await flush()
  caps.resolve({})
  await flush()
  assert.equal(writes(ui).length, 0)
})

test('prewarm and repair status responses cannot update a new movie or restart reads', async t => {
  for (const kind of ['prewarm', 'repair']) {
    const status = deferred()
    const ui = await detailPage(t, { api: path => path === '/api/stream/prewarm/job-1'
      || path === '/api/jobs/rebuild-meta/job-1' ? status.promise : undefined })
    if (kind === 'repair') {
      button(ui, '修复资料文件').props.onClick()
      await flush()
      button(ui, '确认修复本片资料文件').props.onClick()
    } else button(ui, '开始预转码').props.onClick()
    await flush()
    writes(ui)[0].resolve({ job_id: 'job-1' })
    await flush()
    const poll = ui.polls.get(kind === 'repair' ? 'pollMeta' : 'pollPrewarm')
    const pending = poll.tick()
    ui.navigate(2)
    await flush()
    const count = ui.requests.length
    status.resolve(kind === 'repair' ? { state: 'done', failed: [] } : { status: 'done' })
    await pending
    assert.equal(poll.active.value, false)
    assert.equal(ui.requests.length, count)
    assert.doesNotMatch(ui.text(), /已修复所选资料文件|已就绪/)
    ui.app.unmount()
  }
})

test('late repair startup or series creation cannot change a newer movie or its busy state', async t => {
  for (const kind of ['repair', 'series']) {
    const ui = await detailPage(t, { api: path => path.endsWith('/collection-hint')
      ? Promise.resolve({ collection_tmdb_id: 7, collection_name: '系列', already_collected: false }) : undefined })
    if (kind === 'repair') {
      button(ui, '修复资料文件').props.onClick()
      await flush()
      button(ui, '确认修复本片资料文件').props.onClick()
    } else {
      const create = button(ui, '创建系列合集').props.onClick
      create(); create()
    }
    assert.equal(writes(ui).length, 1)
    ui.navigate(2)
    await flush()
    const count = ui.requests.length
    writes(ui)[0].resolve(kind === 'repair' ? { job_id: 'old-repair' } : { id: 1, name: '旧系列', member_count: 2 })
    await flush()
    assert.equal(ui.requests.length, count)
    assert.equal(ui.polls.get('pollMeta').starts, 0)
    assert.doesNotMatch(ui.text(), /旧系列|后台重写中/)
    ui.app.unmount()
  }
})

test('poster originals finishing after close or unmount cannot recreate object URLs', async t => {
  const created = t.mock.method(URL, 'createObjectURL', () => 'blob:late-poster')
  for (const leave of ['close', 'unmount']) {
    const body = deferred()
    const ui = await detailPage(t, { metadata: { poster_path: 'poster.jpg' },
      fetch: () => Promise.resolve({ ok: true, blob: () => body.promise }) })
    ui.find(node => node.type === 'img' && node.props.title === '查看大图').props.onClick()
    await flush()
    if (leave === 'close') button(ui, '关闭').props.onClick()
    else ui.app.unmount()
    body.resolve(new Blob(['isolated poster']))
    await flush()
    assert.equal(created.mock.callCount(), 0)
  }
})

test('poster candidates cannot leak into the next movie or reopen a closed preview', async t => {
  const candidates = deferred()
  const ui = await detailPage(t, { metadata: { poster_path: 'poster.jpg' },
    api: path => path === '/api/movies/1/posters' ? candidates.promise : undefined })
  ui.find(node => node.type === 'img' && node.props.title === '查看大图').props.onClick()
  await flush()
  button(ui, '换海报').props.onClick()
  ui.navigate(2)
  await flush()
  candidates.resolve({ items: [{ file_path: '/old.jpg', thumb_url: '/old-thumb.jpg', width: 100, height: 200 }] })
  await flush()
  assert.equal(ui.find(node => node.props.class === 'poster-grid'), undefined)
  assert.equal(ui.find(node => node.props.title === '100×200'), undefined)
  ui.find(node => node.type === 'img' && node.props.title === '查看大图').props.onClick()
  await flush()
  assert.equal(ui.find(node => node.props.class === 'poster-grid'), undefined)
})

test('poster saves block duplicate submissions and late results cannot reopen the next movie preview', async t => {
  const ui = await detailPage(t, { metadata: { poster_path: 'poster.jpg' },
    api: path => path.endsWith('/posters') ? Promise.resolve({ items: [{ file_path: '/new.jpg', thumb_url: '/new-thumb.jpg', width: 100, height: 200 }] }) : undefined })
  ui.find(node => node.type === 'img' && node.props.title === '查看大图').props.onClick()
  await flush()
  button(ui, '换海报').props.onClick()
  await flush()
  const choose = ui.find(node => node.type === 'button' && node.props.title === '100×200').props.onClick
  choose(); choose()
  await flush()
  assert.equal(writes(ui).length, 1)
  assert.equal(writes(ui)[0].path, '/api/movies/1/poster')
  assert.deepEqual(JSON.parse(writes(ui)[0].opts.body), { file_path: '/new.jpg' })
  assert.equal(button(ui, '关闭').props.disabled, true)
  ui.navigate(2)
  await flush()
  const count = ui.requests.length
  writes(ui)[0].resolve({ ok: true })
  await flush()
  assert.equal(ui.requests.length, count)
  assert.equal(button(ui, '关闭'), undefined)
  assert.match(ui.text(), /影片2/)
})

test('an archive recommendation fixes the movie and library, blocks repeats and ignores late completion after navigation', async t => {
  for (const leave of [false, true]) {
    const ui = await detailPage(t, { metadata: { poster_path: 'poster.jpg' }, api: path => path.endsWith('/organize-hint')
      ? Promise.resolve({ needs: true, plans: [{ from: '待整理/片.mkv', to: '电影/影片1/片.mkv' }], params: { library_id: 7, mode: 'relocate' } }) : undefined })
    button(ui, '重新匹配').props.onClick()
    await flush()
    button(ui, '模拟匹配完成').props.onClick()
    await flush()
    const apply = button(ui, '立即归档').props.onClick
    apply(); apply()
    await flush()
    assert.equal(writes(ui).length, 1)
    assert.deepEqual(JSON.parse(writes(ui)[0].opts.body), { mode: 'relocate', library_id: 7, ids: [1], dry_run: false })
    assert.equal(button(ui, '稍后整理').props.disabled, true)
    if (leave) { ui.navigate(2); await flush() }
    const count = ui.requests.length
    writes(ui)[0].resolve({ results: [{ status: 'moved' }] })
    await flush()
    if (leave) {
      assert.equal(ui.requests.length, count)
      assert.match(ui.text(), /影片2/)
      assert.doesNotMatch(ui.text(), /归档完成|已匹配成功，可以归档了/)
    } else assert.match(ui.text(), /归档完成：1\/1 项/)
    ui.app.unmount()
  }
})

test('file management authorization cannot open the next movie tab after navigation', async t => {
  const authorization = deferred()
  const ui = await detailPage(t, { viewing: { enabled: true, management_unlocked: false }, ensureManagement: () => authorization.promise })
  button(ui, '文件与版本 0').props.onClick()
  ui.navigate(2)
  await flush()
  const count = ui.requests.length
  authorization.resolve(true)
  await flush()
  assert.equal(ui.requests.length, count)
  assert.equal(button(ui, '影片资料').props['aria-pressed'], true)
})

test('an old matching callback cannot request archive hints or reopen a dialog on another movie', async t => {
  const reloaded = deferred()
  let reads = 0
  const ui = await detailPage(t, { api: path => path === '/api/movies/1' && ++reads > 2 ? reloaded.promise : undefined })
  button(ui, '重新匹配').props.onClick()
  await flush()
  button(ui, '模拟匹配完成').props.onClick()
  ui.navigate(2)
  await flush()
  const count = ui.requests.length
  reloaded.resolve(movie(1))
  await flush()
  assert.equal(ui.requests.length, count)
  assert.match(ui.text(), /影片2/)
  assert.doesNotMatch(ui.text(), /已匹配成功，可以归档了/)
})

test('a smart-search version is checked before enabling play and takes precedence over the browser best version', async t => {
  const probe = deferred()
  const ui = await detailPage(t, { discoveryVersion: 9, metadata: { versions: [
    { id: 1, file_path: '默认版.mkv' }, { id: 9, file_path: '粤语版.mkv' },
  ] }, api: path => path === '/api/stream/versions' ? probe.promise : undefined })
  assert.equal(nodeText(ui.find(n => n.props.class === 'back-link')).trim(), '返回片单')
  assert.equal(button(ui, '播放影片').props.disabled, true)
  assert.equal(ui.requests.some(r => r.path.startsWith('/api/stream/progress?')), false)
  probe.resolve({ versions: [{ version_id: 1, playable: true }, { version_id: 9, playable: true }], best_version_id: 1 })
  await flush()
  assert.equal(ui.find(n => n.props['aria-label'] === '播放版本').props.value, 9)
  assert.equal(button(ui, '播放影片').props.disabled, false)
  assert.ok(ui.requests.some(r => r.path === '/api/stream/progress?version_id=9'))
  button(ui, '播放影片').props.onClick()
  await flush()
  assert.match(ui.text(), /播放器9/)
})

test('an unavailable default movie version explains recovery at the play control', async t => {
  const ui = await detailPage(t, { metadata: { versions: [{ id: 1, file_path: '缺失.mkv' }] },
    api: path => path === '/api/stream/versions' ? { versions: [
      { version_id: 1, playable: false, probe_error: 'file missing' },
    ] } : undefined })
  assert.equal(button(ui, '播放影片').props.disabled, true)
  assert.match(nodeText(ui.find(n => n.props.class === 'resume-hint')), /找不到当前版本的文件/)
  assert.ok(button(ui, '重新核对版本'))
})

test('a disappeared match leaves the player disabled until the user explicitly chooses an available version', async t => {
  const ui = await detailPage(t, { discoveryVersion: 9, metadata: { versions: [
    { id: 1, file_path: '标准版.mkv' }, { id: 9, file_path: '已删除版本.mkv' },
  ] }, api: path => path === '/api/stream/versions'
    ? { versions: [{ version_id: 1, playable: true }], best_version_id: 1 } : undefined })
  assert.match(ui.text(), /播放版本已不可用/)
  const play = button(ui, '播放影片')
  assert.equal(play.props.disabled, true)
  play.props.onClick()
  await flush()
  assert.doesNotMatch(ui.text(), /播放器1/)
  assert.equal(ui.requests.some(r => r.path.startsWith('/api/stream/progress?')), false)
  const select = ui.find(n => n.props['aria-label'] === '播放版本')
  assert.equal(select.props.value, '')
  assert.equal(select.children.some(n => n.type === 'option' && n.props.value === 9), false)
  select.props.onChange({ target: { value: '1' } })
  await flush()
  assert.doesNotMatch(ui.text(), /播放版本已不可用/)
  assert.equal(button(ui, '播放影片').props.disabled, false)
  button(ui, '播放影片').props.onClick()
  await flush()
  assert.match(ui.text(), /播放器1/)
})

test('a failed smart-version probe cannot fall back to the representative movie even transiently', async t => {
  const ui = await detailPage(t, { discoveryVersion: 9, api: path => path === '/api/stream/versions'
    ? Promise.reject(new Error('模拟断线')) : undefined })
  assert.match(ui.text(), /暂时无法核对片单中选择的播放版本/)
  assert.ok(button(ui, '重新核对版本'))
  assert.equal(button(ui, '播放影片').props.disabled, true)
  assert.equal(ui.requests.some(r => r.path.startsWith('/api/stream/progress?')), false)
})
