// Real Vue/router/player, synthetic MP4 and an in-memory cache API only.
// node scripts/smoke_online_cache.mjs
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises'
import { createServer } from 'node:http'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { build } from '../frontend/node_modules/vite/dist/node/index.js'
import vue from '../frontend/node_modules/@vitejs/plugin-vue/dist/index.mjs'
import { chromium } from '../docs/node_modules/playwright/index.mjs'
import { createFixture } from './fixtures/uiReviewData.mjs'

const root = fileURLToPath(new URL('../', import.meta.url)), work = await mkdtemp(path.join(os.tmpdir(), 'jzmedia-online-cache-'))
const output = path.join(root, 'output/playwright/online-cache'), dist = path.join(work, 'dist')
const SOURCE = 'src_' + '1'.repeat(32), ITEM = 'itm_' + '2'.repeat(32), LINE = 'ln_' + '3'.repeat(32), scope = 'a'.repeat(64)
const MEDIA_DURATION = 8
const BULK_ITEMS = 64, BULK_EPISODES = 61
const cacheStorage = { used_bytes: 55 * 1024 ** 2, available_bytes: 120 * 1024 ** 3, min_free_bytes: 5 * 1024 ** 3, ok: true }
const identity = (number, itemId = ITEM) => ({ source_id: SOURCE, item_id: itemId, line_id: LINE, kind: 'episode', episode_id: 'ep_' + number.toString(16).padStart(32, '0') })
const detail = { source: { id: SOURCE, name: '海岸影库' }, item: { id: ITEM, source_id: SOURCE, kind: 'tv', title: '群岛之间 · 缓存演示' },
  year: '2026', description: '本页只使用隔离的虚构剧集和本机生成的测试画面。', attribution: [],
  lines: [{ id: LINE, label: '高清线路', entries: Array.from({ length: 123 }, (_, index) => ({ label: `第${index + 1}集`, supported: true, transport: 'mp4', identity: identity(index + 1) })) }] }
function entry(number, state, itemId = ITEM, id = 'cache_' + number) { return { id, task_id: id, identity: identity(number, itemId), label: `第${number}集`, line_label: '高清线路', state,
  downloaded_bytes: state === 'ready' ? 25 * 1024 ** 2 : 10 * 1024 ** 2, total_bytes: 25 * 1024 ** 2, completed_resources: state === 'ready' ? 10 : 4, total_resources: 10,
  speed_bytes_per_second: state === 'downloading' ? 1024 ** 2 : 0, error_code: state === 'failed' ? 'online_cache_corrupt' : '' } }
const fixture = createFixture(), sessions = new Map(), report = { generated_at: new Date().toISOString(), scope: 'Synthetic fixtures only; Chromium desktop and mobile emulation, not a physical device.', checks: [], errors: [], unexpected: [] }
let entries = [], extraItems = [], requests = [], onlineEnabled = true, browser, server, media, failure
function reset() { entries = [entry(1, 'ready'), entry(2, 'paused'), entry(3, 'failed'), entry(4, 'downloading')]; extraItems = []; requests = []; onlineEnabled = true; sessions.clear() }
function cacheItem(itemId, title, rows, externalId) {
  return { item_id: itemId, source_id: SOURCE, external_id: externalId, title, source_name: detail.source.name, poster_path: '',
    ready_count: rows.filter(row => row.state === 'ready').length, total_count: rows.length, entries: rows }
}
function makeBulkItems() {
  return Array.from({ length: BULK_ITEMS }, (_, index) => {
    const number = index + 1
    const itemId = 'itm_' + number.toString(16).padStart(32, '0')
    const rows = Array.from({ length: number === BULK_ITEMS ? 1 : BULK_EPISODES }, (_, index) => {
      const episode = index + 1
      return entry(episode, number === 2 && episode === 1 ? 'queued' : 'ready', itemId, `bulk_${number}_${episode}`)
    })
    return cacheItem(itemId, `隔离缓存剧集 ${number}`, rows, `fixture-bulk-${number}`)
  })
}
function api(url, method, body, headers = {}) {
  const key = url.pathname
  requests.push({ key, method, body, cache_only: headers['x-online-cache-only'] })
  if (key === '/api/online/cache/items') {
    assert.equal(url.searchParams.get('include_storage'), 'false')
    return { enabled: onlineEnabled,
      items: [...(entries.length ? [cacheItem(ITEM, detail.item.title, entries, 'fixture-show')] : []), ...extraItems] }
  }
  if (key === '/api/online/cache/storage') return cacheStorage
  if (key === '/api/online/cache/items/' + ITEM || key === '/api/online/cache/lookup') return { enabled: onlineEnabled, detail, external_id: 'fixture-show', entries }
  if (key === '/api/online/cache/tasks') {
    const tasks = body.episode_ids.map(ep => { const number = parseInt(ep.slice(3), 16); const value = entry(number, 'queued'); entries.push(value); return value })
    return { tasks }
  }
  const action = /^\/api\/online\/cache\/tasks\/(cache_\d+)\/actions$/.exec(key)
  if (action) { const task = entries.find(row => row.id === action[1]); task.state = body.action === 'pause' ? 'paused' : 'queued'; task.error_code = ''; return task }
  if (key === '/api/online/cache/entries/delete') { entries = entries.filter(row => !body.ids.includes(row.id)); return { results: body.ids.map(id => ({ id, deleted: true, error_code: '' })) } }
  if (key === '/api/online/catalog/sources') return { enabled: true, items: [{ id: SOURCE, name: detail.source.name, provider: 'maccms', capabilities: { browse: true } }], scope_token: scope }
  if (key === '/api/online/catalog/browse' || key === '/api/online/catalog/search') return { source: detail.source, categories: [], items: [{ external_id: 'fixture-show', title: detail.item.title, kind: 'tv', poster_path: '' }], total: 1, page: 1, page_count: 1 }
  if (key === '/api/online/catalog/detail') return detail
  if (key === '/api/online/catalog/health') return { purposes: {} }
  if (key === '/api/online/catalog/related') return { source: detail.source, external_id: 'fixture-show', status: 'unsupported' }
  if (key === '/api/online/state/library') return { items: [], total: 0, offset: 0, limit: 20, scope_token: scope }
  if (key === '/api/online/state/items/' + ITEM) return { item_id: ITEM, favorite: false, last_progress: null, selected_progress: null, available: true, scope_token: scope }
  if (key === '/api/online/sessions' && method === 'POST') {
    const sid = ('session-' + sessions.size).padEnd(40, 'x'); sessions.set(sid, body)
    return { identity: body, session_id: sid, media_url: `/api/online/sessions/${sid}/media`, transport: 'mp4', processing: 'passthrough', seekable: true, duration_seconds: MEDIA_DURATION, time_offset_seconds: 0, expires_at: Math.floor(Date.now() / 1000) + 3600 }
  }
  if (/^\/api\/online\/sessions\/[\w-]+$/.test(key) && method === 'DELETE') return {}
  if (key === '/api/online/state/progress/claim') return { identity: sessions.get(body.session_id), writer_id: body.session_id, writer_revision: body.expected_revision + 1, scope_token: scope }
  if (key === '/api/online/state/progress') return { progress: { identity: sessions.get(body.writer_id), ...body, updated_at: Date.now() / 1000 }, scope_token: scope }
  const value = fixture.api(url, method, body)
  if (value === undefined) report.unexpected.push(method + ' ' + key)
  return value
}
async function screenshot(page, name, width) {
  await page.screenshot({ path: path.join(output, `${name}-${width}.png`), animations: 'disabled' })
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), `${name}: no horizontal overflow at ${width}`)
}
function itemCard(page, id) { return page.locator(`[data-online-cache-item="${id}"]`) }
async function groupExpansion(card, expanded, phone = false) {
  const toggle = card.locator('[data-online-cache-toggle]')
  assert.ok(await toggle.getAttribute('aria-controls'))
  if (await toggle.getAttribute('aria-expanded') !== String(expanded)) {
    if (phone) await toggle.tap()
    else await toggle.click()
  }
  await card.locator(`[data-online-cache-toggle][aria-expanded="${expanded}"]`).waitFor()
}
async function checkDetailActions(page, width, count = 2) {
  const [play, ...secondary] = await page.locator('.online-detail-actions > button').evaluateAll(buttons => buttons.map(button => {
    const { left, right, top, bottom, width, height } = button.getBoundingClientRect()
    return { left, right, top, bottom, width, height, fits: button.scrollWidth <= button.clientWidth + 1 }
  }))
  assert.equal(secondary.length, count)
  if (width > 700) return assert.ok(secondary.every(button => button.top === play.top))
  assert.ok(secondary.every(button => button.fits && button.height >= 44 && button.top > play.bottom
    && button.top === secondary[0].top && button.width === secondary[0].width && button.height === secondary[0].height))
  assert.equal(secondary[0].left, play.left)
  assert.equal(secondary.at(-1).right, play.right)
}
async function checkMovieCache(base, width) {
  reset()
  const phone = width < 700, select = control => phone ? control.tap() : control.click()
  const context = await browser.newContext({ viewport: { width, height: 900 }, isMobile: phone, hasTouch: phone, reducedMotion: 'reduce' })
  const page = await context.newPage()
  const movie = { ...detail, item: { ...detail.item, title: '群岛之间 · 电影', kind: 'movie' },
    description: '隔离电影演示', lines: [LINE, 'ln_' + '4'.repeat(32)].map((line, index) => ({
      id: line, label: '线路 ' + (index + 1), entries: [{ label: '正片', supported: true, transport: 'mp4',
        identity: { source_id: SOURCE, item_id: ITEM, kind: 'movie', line_id: line } }],
    })) }
  const version = movie.lines[1], writes = [], rows = []
  const unavailable = { id: 'ln_' + '5'.repeat(32), label: '不支持的线路',
    entries: [{ label: '正片', supported: false, reason: 'unsupported_transport', identity: null }] }
  movie.lines.push(unavailable)
  try {
    page.setDefaultTimeout(12000)
    page.on('pageerror', error => report.errors.push(String(error)))
    await context.route('**/*', route => {
      const url = new URL(route.request().url()), key = url.pathname
      if (url.origin !== base) { report.unexpected.push(url.href); return route.abort() }
      if (key === '/api/online/catalog/search') return route.fulfill({ json: { source: movie.source, categories: [],
        items: [{ external_id: 'movie', title: movie.item.title, kind: 'movie' }], total: 1, page: 1, page_count: 1 } })
      if (key === '/api/online/catalog/detail') {
        const id = url.searchParams.get('external_id')
        return route.fulfill({ json: id === 'empty' ? { ...movie, lines: [] } : id === 'empty-tv' ? { ...detail, lines: [] } : movie })
      }
      if (key === '/api/online/cache/lookup' || key === '/api/online/cache/items/' + ITEM) {
        return rows.length ? route.fulfill({ json: { enabled: true, detail: movie, external_id: 'movie', entries: rows } })
          : route.fulfill({ status: 404, json: { code: 'online_cache_not_found' } })
      }
      if (key === '/api/online/cache/tasks') {
        writes.push(route.request().postDataJSON())
        rows.push({ ...entry(1, 'queued'), identity: version.entries[0].identity, label: '正片', line_label: version.label })
        return route.fulfill({ status: 202, json: { tasks: rows } })
      }
      if (key === '/api/online/cache/items') return route.fulfill({ json: { enabled: true,
        items: [{ ...cacheItem(ITEM, movie.item.title, rows, 'movie'), kind: 'movie' }] } })
      return route.continue()
    })
    const create = page.getByRole('button', { name: '缓存电影', exact: true })
    await page.goto(base + '/online?source=' + SOURCE + '&item=empty-tv')
    await page.getByText('此来源暂无可播放线路').waitFor()
    await checkDetailActions(page, width, 1)
    await page.goto(base + '/online?source=' + SOURCE + '&item=empty')
    await page.getByText(/无法缓存这部电影/).waitFor()
    assert.equal(await create.isDisabled(), true)
    await page.goto(base + '/online')
    await page.locator('#online-query').fill(movie.item.title)
    await page.locator('#online-query').press('Enter')
    await select(page.locator('[data-online-result="movie"]'))
    await select(page.locator(`[data-online-line="${unavailable.id}"]`))
    assert.equal(await create.isDisabled(), true)
    assert.match(await page.locator('[data-online-no-playable]').innerText(), /缓存.*选择其他线路/)
    await select(page.locator(`[data-online-line="${version.id}"]`))
    assert.equal(await create.isEnabled(), true)
    await checkDetailActions(page, width)
    await screenshot(page, 'movie-detail', width)
    await select(create)
    const dialog = page.getByRole('dialog', { name: '缓存电影' })
    assert.match(await dialog.innerText(), /线路 2/)
    assert.doesNotMatch(await dialog.innerText(), /整剧|选集/)
    assert.equal(writes.length, 0)
    await screenshot(page, 'movie-confirm', width)
    await select(dialog.getByRole('button', { name: '确认缓存' }))
    await page.locator('[data-online-entry-cache="queued"]').waitFor()
    assert.deepEqual(writes, [version.entries[0].identity])
    Object.assign(rows[0], { state: 'ready', downloaded_bytes: rows[0].total_bytes, completed_resources: rows[0].total_resources })
    if (phone) await page.evaluate(() => localStorage.setItem('jz.prefs', JSON.stringify({ fontSize: 20 })))
    await page.reload()
    await page.locator('[data-online-entry-cache="ready"]').waitFor()
    await checkDetailActions(page, width)
    await screenshot(page, 'movie-ready-detail', width)
    await select(page.getByRole('button', { name: '查看本地缓存' }))
    await page.locator('[data-online-cache-play]').waitFor()
    await screenshot(page, 'movie-cache', width)
    await select(page.locator('[data-online-cache-play]'))
    await page.waitForFunction(() => document.querySelector('.online-player-video')?.currentTime > .1)
    const session = requests.find(row => row.key === '/api/online/sessions' && row.method === 'POST')
    assert.equal(session.cache_only, 'true')
    assert.equal(session.body.line_id, version.id)
    report.checks.push({ case: 'movie-cache', width, selection: writes[0], cache_only: true })
    console.log(`PASS movie cache ${width}px: search, second line, confirmation, local playback`)
  } finally { await context.close() }
}
async function checkBulkCache(base, width) {
  reset()
  extraItems = makeBulkItems()
  const phone = width < 700
  const context = await browser.newContext({ viewport: { width, height: 900 }, isMobile: phone, hasTouch: phone, reducedMotion: 'reduce' })
  const page = await context.newPage()
  const select = control => phone ? control.tap() : control.click()
  const listResponse = response => new URL(response.url()).pathname === '/api/online/cache/items' && response.ok()
  const listRequest = request => new URL(request.url()).pathname === '/api/online/cache/items'
  const reopenGate = Promise.withResolvers()
  let hold = false
  try {
    page.setDefaultTimeout(12000)
    page.on('pageerror', error => report.errors.push(String(error)))
    page.on('console', message => { if (message.type() === 'error') report.errors.push(message.text()) })
    await context.route('**/*', route => {
      const url = new URL(route.request().url())
      if (url.origin !== base) { report.unexpected.push(url.href); return route.abort() }
      return url.pathname === '/api/online/cache/items' && hold ? reopenGate.promise.then(() => route.continue()) : route.continue()
    })
    await page.goto(base + '/online')
    const cacheLink = page.locator('[data-online-cache-open]')
    await cacheLink.waitFor()
    await page.waitForLoadState('networkidle')
    assert.equal(requests.some(row => row.key === '/api/online/cache/items'), false, 'Browsing does not prefetch cache listings')
    const started = await page.evaluate(() => ({ now: performance.now(), origin: performance.timeOrigin }))
    await select(cacheLink)
    await page.waitForURL(url => url.searchParams.get('view') === 'cache')
    const main = itemCard(page, ITEM), large = itemCard(page, extraItems[0].item_id)
    const active = itemCard(page, extraItems[1].item_id), single = itemCard(page, extraItems.at(-1).item_id)
    const items = page.locator('[data-online-cache-item]')
    const rows = items.locator('[data-online-cache-entry]')
    await main.locator('[data-online-cache-summary]').waitFor()
    const completed = await page.evaluate(() => ({ now: performance.now(), origin: performance.timeOrigin }))
    assert.equal(completed.origin, started.origin, 'Opening cache is an in-page navigation')
    assert.equal(await items.count(), BULK_ITEMS + 1)
    assert.equal(await items.locator('[data-online-cache-toggle][aria-expanded="false"]').count(), BULK_ITEMS)
    assert.deepEqual(await rows.evaluateAll(elements => elements.map(element => element.dataset.onlineCacheEntry)), [`bulk_${BULK_ITEMS}_1`],
      'Initial rendering only mounts the one single-episode row')
    assert.equal(await single.locator('[data-online-cache-toggle]').count(), 0)
    assert.match(await main.locator('[data-online-cache-summary]').innerText(), /1 集正在缓存/)
    assert.match(await active.locator('[data-online-cache-summary]').innerText(), /1 集等待缓存/)
    assert.equal(await page.locator('[data-online-cache-entry="cache_4"]').count(), 0)
    await screenshot(page, 'large-cache-collapsed', width)

    await groupExpansion(large, true, phone)
    const expandedRows = await large.locator('[data-online-cache-entry]').count()
    assert.equal(expandedRows, 50)
    assert.equal(await rows.count(), expandedRows + 1, 'Expansion mounts only the selected range and the direct row')
    await large.getByLabel('缓存条目范围').selectOption('1')
    await large.locator('[data-online-cache-entry="bulk_1_51"]').waitFor()
    assert.equal(await large.locator('[data-online-cache-entry]').count(), 11)
    await groupExpansion(large, false, phone)
    assert.equal(await large.locator('[data-online-cache-entry]').count(), 0)
    await groupExpansion(large, true, phone)
    assert.equal(await large.getByLabel('缓存条目范围').inputValue(), '1')

    extraItems[0].title += ' · 已刷新'
    await select(page.getByRole('button', { name: '刷新缓存', exact: true }))
    await large.getByRole('heading', { name: extraItems[0].title }).waitFor()
    assert.equal(await large.locator('[data-online-cache-toggle]').getAttribute('aria-expanded'), 'true')
    assert.equal(await large.getByLabel('缓存条目范围').inputValue(), '1')
    assert.equal(await active.locator('[data-online-cache-toggle]').getAttribute('aria-expanded'), 'false')

    await select(main.locator('[data-online-cache-detail]'))
    await page.locator('[data-online-cache-detail-note]').waitFor()
    await select(page.getByRole('button', { name: '返回本地缓存', exact: true }))
    await large.locator('[data-online-cache-toggle][aria-expanded="true"]').waitFor()
    assert.equal(await large.getByLabel('缓存条目范围').inputValue(), '1')
    await groupExpansion(large, false, phone)

    await select(page.getByRole('button', { name: '返回在线浏览', exact: true }))
    await cacheLink.waitFor()
    hold = true
    const requestedUpdate = page.waitForRequest(listRequest)
    await select(cacheLink)
    await requestedUpdate
    await large.getByRole('heading', { name: extraItems[0].title }).waitFor()
    assert.equal(await rows.count(), 1, 'Reopening cached summaries does not require the held background read')
    assert.match(await main.locator('[data-online-cache-summary]').innerText(), /1 集正在缓存/)
    extraItems[0].title += ' · 后台更新'
    const refreshCompleted = page.waitForResponse(listResponse)
    hold = false
    reopenGate.resolve()
    await refreshCompleted
    await large.getByRole('heading', { name: extraItems[0].title }).waitFor()
    assert.equal(await rows.count(), 1)
    report.checks.push({ case: 'bulk-cache-list', width, groups: BULK_ITEMS + 1,
      fixture_episodes: entries.length + extraItems.reduce((count, item) => count + item.entries.length, 0),
      initial_mounted_episode_rows: 1, expanded_range_rows: expandedRows, open_to_summary_ms: Math.round(completed.now - started.now),
      active_summary_visible: true, refresh_and_detail_return_keep_expansion: true, reopens_before_network: true })
    console.log(`PASS cache list ${width}px: ${BULK_ITEMS + 1} groups, one initial episode row, cached reopening`)
  } finally { reopenGate.resolve(); await context.close() }
}
async function command(executable, args) {
  const child = spawn(executable, args, { cwd: root, stdio: ['ignore', 'pipe', 'pipe'] })
  let stdout = '', stderr = ''
  child.stdout.on('data', chunk => { stdout += chunk }); child.stderr.on('data', chunk => { stderr += chunk })
  const code = await new Promise((resolve, reject) => { child.once('exit', resolve); child.once('error', reject) })
  assert.equal(code, 0, stderr)
  return stdout.trim()
}
async function fingerprint(directory) {
  const hash = createHash('sha256')
  async function visit(current) {
    for (const entry of (await readdir(current, { withFileTypes: true })).sort((a, b) => a.name.localeCompare(b.name))) {
      const absolute = path.join(current, entry.name)
      if (entry.isDirectory()) await visit(absolute)
      else { hash.update(path.relative(directory, absolute)); hash.update(await readFile(absolute)) }
    }
  }
  await visit(directory)
  return hash.digest('hex')
}
async function checkTouchPlayback(page, width) {
  const stage = page.locator('.online-player-stage')
  const video = stage.locator('video')
  const tapPicture = async portion => {
    const frame = await stage.boundingBox()
    assert.ok(frame)
    await page.touchscreen.tap(frame.x + frame.width * portion, frame.y + frame.height * .36)
  }
  const waitControls = hidden => stage.locator(`.online-player-controls[aria-hidden="${hidden}"]`).waitFor({ state: 'attached' })
  await stage.getByRole('button', { name: '全屏', exact: true }).tap()
  await stage.locator('.online-player-controls').waitFor()
  await page.waitForFunction(() => document.fullscreenElement?.matches('.online-player-stage'))
  await tapPicture(.22)
  await waitControls(true)
  assert.equal(await video.evaluate(element => element.paused), false)
  await tapPicture(.76)
  await waitControls(false)
  assert.equal(await video.evaluate(element => element.paused), false)
  await stage.getByRole('button', { name: '暂停播放', exact: true }).tap()
  const resume = stage.getByRole('button', { name: '继续播放', exact: true })
  await resume.waitFor()
  await stage.getByRole('button', { name: '退出全屏', exact: true }).tap()
  await page.waitForFunction(() => !document.fullscreenElement)
  await page.setViewportSize({ width: 844, height: 390 })
  await stage.getByRole('button', { name: '全屏', exact: true }).tap()
  await page.waitForFunction(() => innerWidth > innerHeight && document.fullscreenElement?.matches('.online-player-stage'))
  await tapPicture(.22)
  await waitControls(true)
  assert.equal(await video.evaluate(element => element.paused), true)
  const pausedAt = await video.evaluate(element => element.currentTime)
  await resume.tap()
  await page.waitForFunction(position => {
    const activeVideo = document.querySelector('.online-player-video')
    return activeVideo && !activeVideo.paused && activeVideo.currentTime > position + .15
  }, pausedAt)
  await stage.getByRole('button', { name: '退出全屏', exact: true }).tap()
  await page.waitForFunction(() => !document.fullscreenElement)
  await page.setViewportSize({ width, height: 900 })
}
try {
  await mkdir(output, { recursive: true })
  report.source_sha256 = await fingerprint(path.join(root, 'frontend/src'))
  const ffmpeg = await command(path.join(root, '.venv/bin/python'), ['-c', 'from scripts.preview_onboarding import installed_binary; print(installed_binary("ffmpeg"))'])
  const mediaPath = path.join(work, 'synthetic.mp4')
  await command(ffmpeg, ['-hide_banner', '-loglevel', 'error', '-nostdin', '-y', '-f', 'lavfi', '-i', 'testsrc2=size=320x180:rate=24', '-t', String(MEDIA_DURATION), '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p', '-movflags', '+faststart', mediaPath])
  media = await readFile(mediaPath)
  await build({ root: path.join(root, 'frontend'), configFile: false, envFile: false, cacheDir: path.join(work, 'cache'), plugins: [vue()], worker: { format: 'es' }, logLevel: 'error', build: { outDir: dist, emptyOutDir: true, reportCompressedSize: false } })
  server = createServer(async (req, res) => {
    try {
      const url = new URL(req.url, 'http://127.0.0.1'), key = url.pathname
      if (/^\/api\/online\/sessions\/[\w-]+\/media$/.test(key)) {
        const range = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range || '')
        const start = range ? Number(range[1]) : 0, end = range?.[2] ? Math.min(media.length - 1, Number(range[2])) : media.length - 1
        res.writeHead(range ? 206 : 200, { 'Content-Type': 'video/mp4', 'Accept-Ranges': 'bytes', 'Content-Length': end - start + 1, ...(range ? { 'Content-Range': `bytes ${start}-${end}/${media.length}` } : {}) }); res.end(media.subarray(start, end + 1)); return
      }
      if (key.startsWith('/api/')) {
        const chunks = []; for await (const chunk of req) chunks.push(chunk)
        const raw = Buffer.concat(chunks).toString(), value = api(url, req.method, raw ? JSON.parse(raw) : undefined, req.headers)
        res.writeHead(value === undefined ? 501 : 200, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(value ?? {})); return
      }
      const file = key.startsWith('/assets/') || /^\/(?:favicon[^/]*|logo\.svg|icon-512\.png|apple-touch-icon\.png)$/.test(key) ? path.join(dist, key) : ['/online', '/'].includes(key) ? path.join(dist, 'index.html') : null
      if (!file) { report.unexpected.push(req.method + ' ' + key); res.writeHead(404); res.end(); return }
      res.writeHead(200, { 'Content-Type': ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png' })[path.extname(file)] || 'application/octet-stream' }); res.end(await readFile(file))
    } catch (error) { report.unexpected.push(String(error)); res.writeHead(500); res.end() }
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  const base = `http://127.0.0.1:${server.address().port}`
  browser = await chromium.launch({ headless: true })
  for (const width of [1440, 390, 320]) await checkMovieCache(base, width)
  for (const width of [1440, 390]) {
    reset()
    const phone = width < 700
    const context = await browser.newContext({ viewport: { width, height: 900 }, isMobile: phone, hasTouch: phone, reducedMotion: 'reduce' }), page = await context.newPage()
    page.setDefaultTimeout(12000)
    page.on('pageerror', error => report.errors.push(String(error)))
    const listUrl = base + '/api/online/cache/items?include_storage=false', storageUrl = base + '/api/online/cache/storage'
    const expectedFailures = new Set([listUrl, storageUrl])
    page.on('console', message => {
      if (message.type() === 'error' && !(/Failed to load resource.*503/.test(message.text())
        && expectedFailures.delete(message.location().url))) report.errors.push(message.text())
    })
    page.on('request', request => { if (new URL(request.url()).origin !== base) report.unexpected.push(request.url()) })
    let listFailed = false, storageReleased = false, heldStorageReads = 0
    const storageGate = Promise.withResolvers()
    await page.route(url => url.href === listUrl, route => {
      if (listFailed) return route.continue()
      listFailed = true
      return route.fulfill({ status: 503, json: { code: 'online_cache_unavailable' } })
    })
    await page.route(url => url.href === storageUrl, async route => {
      if (storageReleased) return route.continue()
      heldStorageReads++
      await storageGate.promise
      if (!route.request().failure()) await route.fulfill({ status: 503, json: { code: 'online_cache_unavailable' } })
    })
    await page.goto(base + '/online?view=cache')
    const card = itemCard(page, ITEM)
    await page.getByRole('heading', { name: '本地缓存', exact: true }).waitFor()
    await card.locator('[data-online-cache-summary]').waitFor()
    assert.equal(await card.locator('[data-online-cache-toggle]').getAttribute('aria-expanded'), 'false')
    assert.equal(await card.locator('[data-online-cache-entry]').count(), 0)
    assert.ok(listFailed && requests.some(row => row.key === '/api/online/cache/items'))
    assert.equal(requests.some(row => row.key.includes('/catalog/')), false)
    assert.match(await page.locator('[data-online-cache-storage]').innerText(), /正在读取缓存容量/)
    assert.ok(heldStorageReads > 0)
    storageReleased = true
    storageGate.resolve()
    await page.getByRole('button', { name: '重试读取容量' }).click()
    await page.getByText(/已用 55.0 MiB/).waitFor()
    await screenshot(page, 'cache-list', width)
    await groupExpansion(card, true, phone)
    await card.getByRole('button', { name: '暂停', exact: true }).click()
    await page.locator('[data-online-cache-entry="cache_4"] [data-online-cache-state="paused"]').waitFor()
    await page.locator('[data-online-cache-entry="cache_2"]').getByRole('button', { name: '继续缓存' }).click()
    await page.locator('[data-online-cache-entry="cache_2"] [data-online-cache-state="queued"]').waitFor()
    await page.locator('[data-online-cache-entry="cache_3"]').getByRole('button', { name: '重试', exact: true }).click()
    await page.locator('[data-online-cache-entry="cache_3"] [data-online-cache-state="queued"]').waitFor()
    await page.locator('[data-online-cache-detail]').click()
    await page.locator('[data-online-cache-detail-note]').waitFor()
    await checkDetailActions(page, width)
    await page.locator('[data-online-cache-create]').click()
    const dialog = page.getByRole('dialog', { name: '缓存到本地' })
    await dialog.locator('[data-online-cache-select="4"]').check()
    await dialog.locator('[data-online-cache-group]').selectOption('2')
    await dialog.locator('[data-online-cache-select="122"]').check()
    await screenshot(page, 'cache-selection', width)
    await dialog.locator('[data-online-cache-submit]').click()
    await dialog.waitFor({ state: 'hidden' })
    const queued = requests.filter(row => row.key === '/api/online/cache/tasks').at(-1).body
    assert.deepEqual(queued.episode_ids, [identity(5).episode_id, identity(123).episode_id])
    await page.locator('[data-online-autoplay]').check()
    await page.locator('[data-online-entry="第1集"]').click()
    await page.waitForFunction(() => { const video = document.querySelector('video'); return video && video.currentTime > .3 })
    if (phone) await checkTouchPlayback(page, width)
    await page.locator('[data-online-cache-network-confirm]').waitFor()
    assert.ok(requests.filter(row => row.key === '/api/online/sessions' && row.method === 'POST').every(row => row.cache_only === 'true'))
    assert.equal(requests.some(row => row.key === '/api/online/catalog/detail'), false)
    await page.getByRole('button', { name: '暂不播放', exact: true }).click()
    await page.getByRole('button', { name: '返回本地缓存', exact: true }).click()
    await card.locator('[data-online-cache-toggle][aria-expanded="true"]').waitFor()
    onlineEnabled = false
    await page.getByRole('button', { name: '刷新缓存', exact: true }).click()
    await page.locator('[data-online-cache-disabled]').waitFor()
    assert.equal(await page.locator('[data-online-cache-play="cache_1"]').isDisabled(), true)
    assert.equal(await page.getByRole('button', { name: '删除整剧', exact: false }).isEnabled(), true)
    await page.getByRole('button', { name: '删除整剧', exact: false }).click()
    const deleting = page.getByRole('dialog', { name: '删除本地缓存' })
    await deleting.waitFor()
    assert.equal(requests.some(row => row.key === '/api/online/cache/entries/delete'), false)
    assert.match(await deleting.innerText(), /共 6 集，占用 75.0 MiB/)
    assert.match(await deleting.innerText(), /停止相关设备的播放/)
    await screenshot(page, 'cache-delete-confirm', width)
    await page.keyboard.press('Escape'); await deleting.waitFor({ state: 'hidden' })
    assert.equal(await page.getByRole('button', { name: '删除整剧', exact: false }).evaluate(element => element === document.activeElement), true)
    await page.getByRole('button', { name: '删除整剧', exact: false }).click()
    await page.locator('[data-online-cache-delete-confirm]').click()
    await page.getByRole('heading', { name: '还没有本地缓存' }).waitFor()
    if (width < 700) {
      const small = await page.locator('button:visible, .online-cache-entry > label:visible').evaluateAll(elements => elements.map(element => ({ text: element.textContent, height: element.getBoundingClientRect().height })).filter(value => value.height < 43.5))
      assert.deepEqual(small, [], 'Phone action targets retain 44px height')
    }
    report.checks.push({ width, independent_storage: true, transient_list_retry: true, actual_mp4_decoded: true, fullscreen_touch: phone,
      offline_catalog_requests: requests.filter(row => row.key.includes('/catalog/')).length, selection: queued.episode_ids, confirmed_delete: true })
    await context.close()
  }
  for (const width of [1440, 390]) await checkBulkCache(base, width)
  assert.deepEqual(report.errors, [])
  assert.deepEqual(report.unexpected, [])
} catch (error) { failure = error; report.failure = String(error) }
finally {
  await browser?.close()
  if (server) { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)) }
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2))
  await rm(work, { recursive: true, force: true })
}
if (failure) throw failure
console.log('PASS online cache desktop/mobile fixtures, grouped rendering, warm reopen, synthetic MP4 and cache operations')
