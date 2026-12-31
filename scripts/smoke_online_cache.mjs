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
import { resolveIcon } from '../frontend/src/generated/design-icons.js'
import { artworkFingerprint, createFixture } from './fixtures/uiReviewData.mjs'

const root = fileURLToPath(new URL('../', import.meta.url)), work = await mkdtemp(path.join(os.tmpdir(), 'jzmedia-online-cache-'))
const output = path.join(root, 'output/playwright/online-cache'), dist = path.join(work, 'dist')
const SOURCE = 'src_' + '1'.repeat(32), ITEM = 'itm_' + '2'.repeat(32), LINE = 'ln_' + '3'.repeat(32), scope = 'a'.repeat(64)
const progressPath = '/api/online/cache/items/' + ITEM + '/progress'
const MEDIA_DURATION = 8
const BULK_ITEMS = 64, BULK_EPISODES = 61, LONG_EPISODES = 2000
const artwork = JSON.parse(await readFile(path.join(root, 'scripts/fixtures/generated/demo-artwork.json'), 'utf8')).assets
const posters = new Map()
function poster(itemId, asset) {
  const key = '/api/online/cache/artwork/' + itemId
  posters.set(key, asset)
  return key
}
const cacheStorage = { available_bytes: 120 * 1024 ** 3, min_free_bytes: 5 * 1024 ** 3, ok: true }
const identity = (number, itemId = ITEM) => ({ source_id: SOURCE, item_id: itemId, line_id: LINE, kind: 'episode', episode_id: 'ep_' + number.toString(16).padStart(32, '0') })
const detail = { source: { id: SOURCE, name: '海岸影库' }, item: { id: ITEM, source_id: SOURCE, kind: 'tv', title: '群岛之间 · 缓存演示' },
  poster_path: poster(ITEM, artwork['show-0']), year: '2026', description: '本页只使用隔离的虚构剧集和本机生成的测试画面。', attribution: [],
  lines: [{ id: LINE, label: '高清线路', entries: Array.from({ length: 123 }, (_, index) => ({ label: `第${index + 1}集`, supported: true, transport: 'mp4', identity: identity(index + 1) })) }] }
function entry(number, state, itemId = ITEM, id = 'cache_' + number) { return { id, task_id: id, identity: identity(number, itemId), label: `第${number}集`, line_label: '高清线路', state,
  downloaded_bytes: state === 'ready' ? 25 * 1024 ** 2 : 10 * 1024 ** 2, total_bytes: 25 * 1024 ** 2, completed_resources: state === 'ready' ? 10 : 4, total_resources: 10,
  speed_bytes_per_second: state === 'downloading' ? 1024 ** 2 : 0, error_code: state === 'failed' ? 'online_cache_corrupt' : '' } }
const fixture = createFixture(), sessions = new Map(), report = { generated_at: new Date().toISOString(), scope: 'Synthetic fixtures only; Chromium desktop and mobile emulation, not a physical device.', checks: [], errors: [], unexpected: [] }
let entries = [], extraItems = [], requests = [], onlineEnabled = true, browser, server, media, failure
function reset() { entries = [entry(1, 'ready'), entry(2, 'paused'), entry(3, 'failed'), entry(4, 'downloading')]; extraItems = []; requests = []; onlineEnabled = true; sessions.clear() }
function cacheItem(itemId, title, rows, externalId, posterPath = detail.poster_path) {
  return { item_id: itemId, source_id: SOURCE, external_id: externalId, title, source_name: detail.source.name, poster_path: posterPath, kind: 'tv',
    ready_count: rows.filter(row => row.state === 'ready').length, total_count: rows.length, entries: rows }
}
function makeBulkItems() {
  // Show mixed, distinct covers at the top, then stress a large collection of long shows.
  const firstCovers = ['show-1', 'show-2', 'movie-0', 'show-3', 'movie-1', 'show-4', 'movie-2', 'show-5',
    ...Array.from({ length: 9 }, (_, index) => 'movie-' + (index + 3))]
  return Array.from({ length: BULK_ITEMS }, (_, index) => {
    const number = index + 1
    const itemId = 'itm_' + number.toString(16).padStart(32, '0')
    const cover = firstCovers[index] || 'show-' + index % 6
    const movie = cover.startsWith('movie-'), asset = artwork[cover]
    const length = movie ? 2 : number === BULK_ITEMS ? 1 : number === 1 ? LONG_EPISODES : BULK_EPISODES
    const rows = Array.from({ length }, (_, index) => {
      const episode = index + 1
      const failed = (number === 1 && [2, 1999].includes(episode)) || (number === 6 && [2, 57].includes(episode))
      const state = number === 2 && episode === 1 ? 'queued' : failed ? 'failed' : 'ready'
      const row = entry(episode, state, itemId, `bulk_${number}_${episode}`)
      return movie ? { ...row, identity: { source_id: SOURCE, item_id: itemId, kind: 'movie', line_id: 'ln_' + String(episode).repeat(32) },
        label: '正片', line_label: '线路 ' + episode } : row
    })
    return { ...cacheItem(itemId, asset.title, rows, `fixture-bulk-${number}`, poster(itemId, asset)), kind: movie ? 'movie' : 'tv' }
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
  if (key === '/api/online/cache/storage') return { ...cacheStorage,
    used_bytes: entries.concat(...extraItems.map(item => item.entries)).reduce((sum, row) => sum + row.downloaded_bytes, 0) }
  if (key === progressPath) return { enabled: onlineEnabled, item_id: ITEM, entries }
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
  await page.evaluate(() => document.fonts.ready)
  await page.waitForFunction(() => [...document.querySelectorAll('[data-online-cache-item] [data-online-artwork-state]')].every(node => {
    const { top, bottom, height } = node.getBoundingClientRect()
    if (!height || top >= innerHeight || bottom <= 0) return true
    const image = node.querySelector('img')
    return node.dataset.onlineArtworkState === 'ready' && image?.complete && image.naturalWidth > 0
  }))
  await page.evaluate(async () => {
    await Promise.all([...document.querySelectorAll('[data-online-cache-item] img')].filter(image => {
      const { top, bottom, height } = image.getBoundingClientRect()
      return height && top < innerHeight && bottom > 0
    }).map(image => image.decode()))
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))
  })
  await page.screenshot({ path: path.join(output, `${name}-${width}.png`), animations: 'disabled' })
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), `${name}: no horizontal overflow at ${width}`)
}
function itemCard(page, id) { return page.locator(`[data-online-cache-item="${id}"]`) }
async function checkProgress(container, percent, speed) {
  const progress = container.locator('[data-online-cache-progress]:visible').filter({ hasText: percent + '%' })
  await progress.waitFor()
  const bar = progress.locator('progress')
  assert.ok(await bar.isVisible(), 'A downloading title shows a progress bar')
  assert.equal(await bar.evaluate(node => node.position), percent / 100)
  assert.ok((await progress.innerText()).includes(percent + '%'))
  assert.ok((await container.innerText()).replace(/\s+/g, ' ').includes(speed + ' MiB/s'))
  assert.ok(await progress.evaluate(node => node.scrollWidth <= node.clientWidth + 1), 'Progress fits the available width')
}
function taskButton(dialog, id) { return dialog.locator(`button[data-online-cache-entry="${id}"]`) }
async function checkFill(button, percent) {
  await button.filter({ hasText: percent + '%' }).waitFor()
  const fill = button.locator('[data-online-cache-fill]')
  await fill.waitFor()
  const geometry = await fill.evaluate(bar => {
    const rect = bar.getBoundingClientRect()
    const button = bar.closest('button')
    return { width: rect.width, height: rect.height, total: button.clientWidth, buttonHeight: button.clientHeight }
  })
  assert.ok(Math.abs(geometry.width - geometry.total * percent / 100) <= 2, 'Fill width reflects the actual fraction')
  assert.ok(geometry.height >= geometry.buttonHeight - 2, 'The fill spans the button height')
  assert.equal(await button.locator('progress').count(), 0)
}
async function checkTaskIcon(button, name) {
  const icon = button.locator('svg').first()
  assert.ok(await icon.isVisible())
  assert.deepEqual(await icon.locator('path').evaluateAll(paths => paths.map(path => path.getAttribute('d'))),
    resolveIcon(name).map(path => path.d))
}
async function startManaging(dialog, select) {
  await select(dialog.getByRole('button', { name: '多选', exact: true }))
  await dialog.locator('button[data-online-cache-entry][aria-pressed="false"]').first().waitFor()
  assert.equal(await dialog.locator('[data-online-cache-play]').count(), 0)
  assert.equal(await dialog.getByRole('button', { name: /删除所选/, disabled: false }).count(), 0)
}
async function openManagement(card, phone) {
  const trigger = card.locator('[data-online-cache-toggle][aria-haspopup="dialog"]')
  if (phone) await trigger.tap()
  else await trigger.press('Enter')
  const dialog = card.page().locator('[data-online-cache-management][role="dialog"]')
  await dialog.waitFor()
  assert.ok(await dialog.evaluate(element => element.contains(document.activeElement)), 'Focus enters cache management')
  return dialog
}
async function closeManagement(card, phone) {
  const page = card.page(), dialog = page.locator('[data-online-cache-management]')
  if (phone) await dialog.getByRole('button', { name: '关闭', exact: true }).tap()
  else await page.keyboard.press('Escape')
  await dialog.waitFor({ state: 'hidden' })
  if (!phone) assert.ok(await card.locator('[data-online-cache-toggle]').evaluate(element => element === document.activeElement),
    'Escape restores the original management button')
}
async function checkPhoneTargets(container) {
  const small = await container.locator('button:visible, .online-cache-filter:visible').evaluateAll(elements =>
    elements.filter(element => {
      const { width, height } = element.getBoundingClientRect()
      return width < 43.5 || height < 43.5
    }).map(element => element.getAttribute('aria-label') || element.textContent))
  assert.deepEqual(small, [], 'Phone action targets retain 44px width and height')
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
      if (key === progressPath) return route.fulfill({ json: { enabled: true, item_id: ITEM, entries: rows } })
      if (key === '/api/online/cache/tasks') {
        writes.push(route.request().postDataJSON())
        rows.push({ ...entry(1, 'queued'), identity: version.entries[0].identity, label: '正片', line_label: version.label })
        return route.fulfill({ status: 202, json: { tasks: rows } })
      }
      if (key === '/api/online/cache/items') return route.fulfill({ json: { enabled: true,
        items: [{ ...cacheItem(ITEM, movie.item.title, rows, 'movie'), kind: 'movie' }] } })
      if (key === '/api/online/cache/storage') return route.fulfill({ json: { ...cacheStorage, used_bytes: rows[0].downloaded_bytes } })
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
    const movieUrl = page.url()
    const detailUpdate = page.waitForResponse(response => new URL(response.url()).pathname === progressPath && response.ok())
    Object.assign(rows[0], { state: 'downloading', total_bytes: null, speed_bytes_per_second: 1024 ** 2 })
    await detailUpdate
    const movieDetail = page.locator('[data-online-detail]:visible')
    await checkProgress(movieDetail, 40, '1.0')
    const summary = await movieDetail.locator('[data-online-cache-progress]:visible').innerText()
    assert.match(summary, /线路 2/)
    assert.match(summary, /10\.0\s*MiB/)
    assert.match(summary, /4\s*\/\s*10/)
    await screenshot(page, 'movie-downloading-detail', width)
    await select(movieDetail.getByRole('button', { name: '查看本地缓存' }))
    const card = itemCard(page, ITEM)
    await checkProgress(card, 40, '1.0')
    assert.equal(await card.locator('[data-online-cache-play]').count(), 0)
    await screenshot(page, 'movie-downloading', width)
    const pending = await openManagement(card, phone)
    assert.match(await pending.innerText(), /线路 2/)
    await checkFill(taskButton(pending, rows[0].id), 40)
    await screenshot(page, 'movie-cache-progress', width)
    await closeManagement(card, phone)
    Object.assign(rows[0], { state: 'ready', downloaded_bytes: 25 * 1024 ** 2, total_bytes: 25 * 1024 ** 2,
      completed_resources: rows[0].total_resources, speed_bytes_per_second: 0 })
    await card.locator('[data-online-cache-play]').waitFor()
    assert.equal(await card.locator('[data-online-cache-progress]:visible').count(), 0)
    if (phone) await page.evaluate(() => localStorage.setItem('jz.prefs', JSON.stringify({ fontSize: 20 })))
    await page.goto(movieUrl)
    await page.locator('[data-online-entry-cache="ready"]').waitFor()
    await checkDetailActions(page, width)
    await screenshot(page, 'movie-ready-detail', width)
    await select(page.getByRole('button', { name: '查看本地缓存' }))
    await page.locator('[data-online-cache-play]').waitFor()
    await screenshot(page, 'movie-cache', width)
    const management = await openManagement(card, phone)
    assert.match(await management.innerText(), /线路 2/)
    const line = taskButton(management, rows[0].id)
    await checkTaskIcon(line, 'play')
    if (phone) await checkPhoneTargets(management)
    await screenshot(page, 'movie-cache-management', width)
    await startManaging(management, select)
    await select(line)
    assert.equal(await line.getAttribute('aria-pressed'), 'true')
    assert.ok(await management.getByRole('button', { name: /删除所选.*1.*项/ }).isEnabled())
    await select(management.getByRole('button', { name: '退出多选', exact: true }))
    assert.equal(await line.getAttribute('aria-pressed'), null)
    assert.equal(requests.some(row => row.key === '/api/online/sessions' || row.key.endsWith('/delete')), false)
    await closeManagement(card, phone)
    await select(page.locator('[data-online-cache-play]'))
    await page.waitForFunction(() => document.querySelector('.online-player-video')?.currentTime > .1)
    const session = requests.find(row => row.key === '/api/online/sessions' && row.method === 'POST')
    assert.equal(session.cache_only, 'true')
    assert.equal(session.body.line_id, version.id)
    report.checks.push({ case: 'movie-cache', width, selection: writes[0], download_progress: true, auto_ready: true, cache_only: true })
    console.log(`PASS movie cache ${width}px: search, second line, confirmation, progress, local playback`)
  } finally { await context.close() }
}
function episodePager(dialog) {
  return {
    range: dialog.getByLabel('缓存条目范围'),
    previous: dialog.getByRole('button', { name: '上一页', exact: true }),
    next: dialog.getByRole('button', { name: '下一页', exact: true }),
    jump: dialog.locator('[data-online-cache-jump]'),
  }
}
async function checkEpisodePage(dialog, target, total) {
  await taskButton(dialog, target).waitFor()
  const grid = await dialog.evaluate(async element => {
    // Allow the dialog, its footer, and the resize observer to settle after changes.
    await document.fonts.ready
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    const body = element.querySelector('.jz-dialog-body')
    const bounds = body.getBoundingClientRect()
    const range = body.querySelector('select')
    const buttons = [...body.querySelectorAll('button[data-online-cache-entry]')]
    const rects = buttons.map(button => button.getBoundingClientRect())
    return {
      ids: buttons.map(button => button.dataset.onlineCacheEntry),
      columns: rects.filter(rect => rect.top === rects[0].top).length,
      fullyVisible: rects.filter(rect => rect.height && rect.width
        && rect.top >= Math.max(0, bounds.top) - 1 && rect.bottom <= Math.min(innerHeight, bounds.bottom) + 1
        && rect.left >= Math.max(0, bounds.left) - 1 && rect.right <= Math.min(innerWidth, bounds.right) + 1).length,
      fits: body.scrollWidth <= body.clientWidth + 1,
      rangeWidth: range?.clientWidth,
      pagerTop: range?.getBoundingClientRect().top,
      overflow: body.scrollHeight - body.clientHeight,
    }
  })
  assert.ok(grid.ids.includes(target), `Expected ${target} to remain on the visible page`)
  assert.ok(grid.fits, 'The episode dialog fits horizontally')
  assert.ok(grid.overflow <= 1, 'A full page fits without scrolling')
  if (grid.rangeWidth) assert.ok(grid.rangeWidth >= 120, 'The 4-digit ranges must fit the select')
  const count = grid.ids.length
  assert.equal(grid.fullyVisible, count, `All mounted episode buttons must fit on screen for ${target}`)
  const pager = episodePager(dialog)
  for (const [name, control] of Object.entries(pager)) {
    assert.equal(await control.isVisible(), count < total, `${name} visibility for ${target} (${count}/${total})`)
  }
  const pages = count < total ? await pager.range.locator('option').count() : 1
  const index = count < total ? Number(await pager.range.inputValue()) : 0
  if (count < total) {
    assert.ok(index >= 0 && index < pages && pages > 1)
    assert.equal(await pager.previous.isDisabled(), index === 0)
    assert.equal(await pager.next.isDisabled(), index === pages - 1)
  }
  return { ...grid, count, index, pages }
}
async function checkPosterMark(poster, state) {
  const mark = poster.locator('[data-online-cache-mark]')
  await mark.waitFor()
  assert.equal(await poster.getAttribute('aria-pressed'), state)
  assert.equal(await mark.getAttribute('aria-hidden'), 'true')
  if (state === 'false') assert.equal(await mark.locator('svg').count(), 0)
  else await checkTaskIcon(mark, state === 'mixed' ? 'minus' : 'check')
  const { left, top, width, height, radius } = await mark.evaluate(node => {
    const rect = node.getBoundingClientRect()
    const button = node.closest('button')
    const cover = button.getBoundingClientRect()
    return { left: rect.left - cover.left - button.clientLeft, top: rect.top - cover.top - button.clientTop,
      width: rect.width, height: rect.height, radius: getComputedStyle(node).borderTopLeftRadius }
  })
  assert.ok(left >= 0 && left <= 12 && top >= 0 && top <= 12, 'The selection mark sits inside the upper-left corner')
  assert.ok(width >= 20 && width <= 32 && Math.abs(width - height) < 1)
  assert.ok(parseFloat(radius) >= (radius.endsWith('%') ? 50 : width / 2), 'The selection mark is circular')
  // The mark decorates the poster button. Hit its actual center with a pointer or touch.
  return { x: left + width / 2, y: top + height / 2 }
}
async function checkBulkCache(base, width) {
  reset()
  extraItems = makeBulkItems()
  entries[0].in_use = true
  const phone = width < 700
  const context = await browser.newContext({ viewport: { width, height: 900 }, isMobile: phone, hasTouch: phone, reducedMotion: 'reduce' })
  const page = await context.newPage()
  const select = (control, options) => phone ? control.tap(options) : control.click(options)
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
    const regular = itemCard(page, extraItems[5].item_id)
    const items = page.locator('[data-online-cache-item]')
    const rows = page.locator('[data-online-cache-entry]')
    await main.locator('[data-online-cache-summary]').waitFor()
    const completed = await page.evaluate(() => ({ now: performance.now(), origin: performance.timeOrigin }))
    assert.equal(completed.origin, started.origin, 'Opening cache is an in-page navigation')
    assert.equal(await items.count(), BULK_ITEMS + 1)
    assert.equal(await items.locator('[data-online-cache-toggle][aria-haspopup="dialog"]').count(), BULK_ITEMS + 1)
    assert.equal(await rows.count(), 0, 'The poster grid renders no episode rows')
    assert.equal(await single.locator('[data-online-cache-play]').count(), 1, 'Single completed entries retain direct playback')
    assert.match(await main.locator('[data-online-cache-summary]').textContent(), /1 集正在缓存/)
    assert.match(await active.locator('[data-online-cache-summary]').textContent(), /1 集等待缓存/)
    await active.getByText('等待缓存', { exact: true }).waitFor()
    await large.getByText('2 集失败', { exact: true }).waitFor()
    await large.getByText('1998/2000 集', { exact: true }).waitFor()
    await regular.getByText('59/61 集', { exact: true }).waitFor()
    await page.locator('[data-online-cache-storage]').getByText(/已用/).waitFor()
    await checkProgress(main, 40, '1.0')
    assert.match(await main.innerText(), /第4集/)
    assert.match(await main.innerText(), /失败/)
    await screenshot(page, 'large-cache-collapsed', width)
    const metrics = await items.evaluateAll(cards => {
      const boxes = cards.map(card => card.getBoundingClientRect())
      return {
        columns: boxes.filter(box => box.top === boxes[0].top).length,
        fully_visible_cards: boxes.filter(box => box.top >= 0 && box.bottom <= innerHeight).length,
      }
    })

    assert.ok(metrics.columns >= (phone ? 2 : 6), 'Cache grid fits multiple posters in a row')
    assert.ok(metrics.fully_visible_cards >= metrics.columns, 'At least one complete row fits in the viewport')
    assert.equal(await main.locator('[data-online-cache-detail] img').evaluate(image => image.naturalWidth), 600)
    const longTitle = extraItems[3]
    await itemCard(page, longTitle.item_id).getByRole('heading', { name: longTitle.title, exact: true }).waitFor()
    if (phone) {
      await checkPhoneTargets(page.locator('[data-online-cache-view]'))
      await page.locator('#phone-nav-assistant button').waitFor({ state: 'attached' })
    }
    const widths = width === 390 ? [375, 430, width] : [width]
    for (const viewportWidth of widths) {
      await page.setViewportSize({ width: viewportWidth, height: 900 })
      const hit = await items.evaluateAll(async cards => {
        const columns = cards.filter(card => card.offsetTop === cards[0].offsetTop).length
        const button = cards[columns * 6 - 1].querySelector('[data-online-cache-toggle]')
        const rect = button.getBoundingClientRect()
        window.scrollBy({ top: rect.top + rect.height / 2 - (innerHeight - 36), behavior: 'instant' })
        for (let frame = 0; frame < 4; frame++) await new Promise(resolve => requestAnimationFrame(resolve))
        const { x, y, width, height } = button.getBoundingClientRect()
        return button.contains(document.elementFromPoint(x + width / 2, y + height / 2))
      })
      assert.ok(hit, 'Rightmost management button is reachable near the lower edge at ' + viewportWidth + 'px')
      await page.evaluate(() => window.scrollTo({ top: 0, behavior: 'instant' }))
    }

    // Simulate HLS with no byte total. Only a background list refresh may advance the card.
    const polled = page.waitForResponse(listResponse)
    Object.assign(entries[3], { total_bytes: null, completed_resources: 7, speed_bytes_per_second: 2 * 1024 ** 2 })
    await polled
    await checkProgress(main, 70, '2.0')
    assert.equal(await rows.count(), 0, 'Live progress is visible without opening management')

    const poster = main.locator('[data-online-cache-detail]')
    const movie = itemCard(page, extraItems[2].item_id).locator('[data-online-cache-detail]')
    const marks = items.locator('[data-online-cache-mark]')
    assert.equal(await marks.count(), 0)
    await select(page.getByRole('button', { name: '批量选择', exact: true }))
    assert.equal(await marks.count(), BULK_ITEMS + 1)
    assert.equal(await page.locator('[data-online-cache-play]').count(), 0)
    await checkPosterMark(poster, 'false')
    await select(main.locator('.card-title'))
    await checkPosterMark(poster, 'true')
    const selection = await openManagement(main, phone)
    await select(taskButton(selection, 'cache_1'))
    await select(selection.getByRole('button', { name: '完成', exact: true }))
    await selection.waitFor({ state: 'hidden' })
    const partialCenter = await checkPosterMark(poster, 'mixed')
    await select(movie, { position: await checkPosterMark(movie, 'false') })
    await checkPosterMark(movie, 'true')
    await poster.scrollIntoViewIfNeeded()
    await screenshot(page, 'cache-batch-partial', width)
    await select(poster, { position: partialCenter })
    await checkPosterMark(poster, 'true')
    assert.equal(await page.locator('[data-online-cache-detail][aria-pressed="true"]').count(), 2)
    await screenshot(page, 'cache-batch', width)
    const batchBar = page.locator('[data-online-cache-batch]')
    assert.match(await batchBar.innerText(), /已选 2 部.*6 项/)
    assert.equal(await items.locator('.online-cache-badge.is-failed').count(), 3)
    await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight))
    await page.waitForTimeout(250)
    const barRect = await batchBar.boundingBox()
    assert.ok(barRect.y > 0 && barRect.y + barRect.height <= 901, 'Batch actions stay in the viewport at the last card')
    await screenshot(page, 'cache-batch-end', width)
    await select(batchBar.locator('summary'))
    await select(page.getByRole('button', { name: '删除所选 6 项', exact: true }))
    const deleting = page.getByRole('dialog', { name: '删除本地缓存' })
    assert.match(await deleting.innerText(), /共 6 项，占用 105.0 MiB/)
    assert.match(await deleting.innerText(), /有播放会话的缓存（1 项）/)
    assert.match(await deleting.innerText(), /将停止正在下载的任务（1 项）/)
    assert.equal(await deleting.locator('[data-online-cache-delete-work]').count(), 2)
    await screenshot(page, 'cache-confirm-scope', width)
    await select(deleting.getByRole('button', { name: '保留缓存' }))
    assert.equal(await poster.getAttribute('aria-pressed'), 'true')
    assert.equal(await movie.getAttribute('aria-pressed'), 'true')
    // This poster normally has a play shortcut in the center.
    const singlePoster = single.locator('[data-online-cache-detail]')
    await select(singlePoster)
    await select(singlePoster, { position: await checkPosterMark(singlePoster, 'true') })
    await checkPosterMark(singlePoster, 'false')
    assert.equal(requests.some(row => row.key === '/api/online/sessions' || row.key.startsWith('/api/online/cache/items/')), false,
      'Poster and circle clicks only change the selection')
    await select(batchBar.locator('summary'))
    await select(batchBar.getByRole('button', { name: '只选失败项', exact: true }))
    assert.match(await batchBar.innerText(), /已选 3 部.*5 项/)
    await select(batchBar.locator('summary'))
    await select(batchBar.getByRole('button', { name: '全选所有作品', exact: true }))
    assert.match(await batchBar.innerText(), /已选 65 部.*5079 项/)
    await select(page.getByRole('button', { name: '取消选择', exact: true }))
    assert.equal(await page.locator('[data-online-cache-detail][aria-pressed]').count(), 0)
    assert.equal(await marks.count(), 0)
    assert.equal(requests.some(row => row.key === '/api/online/cache/entries/delete'), false)

    const dialog = await openManagement(regular, phone)
    const compact = await checkEpisodePage(dialog, 'bulk_6_1', BULK_EPISODES)
    assert.ok(compact.columns >= (phone ? 2 : 6) && compact.count >= compact.columns * 3)
    if (!phone) assert.equal(compact.count, BULK_EPISODES, 'A show that fits needs no pagination')
    await screenshot(page, 'cache-episodes', width)
    await closeManagement(regular, phone)

    // A refresh can remove just enough entries to fit the last row by hiding
    // the pager, even though the number of buttons on the first page is unchanged.
    if (!phone) {
      const short = extraItems[5]
      const updateLength = length => {
        short.entries = Array.from({ length }, (_, i) => entry(i + 1, 'ready', short.item_id, 'bulk_6_' + (i + 1)))
        short.total_count = short.ready_count = length
      }
      updateLength(200)
      await select(page.getByRole('button', { name: '刷新缓存', exact: true }))
      await regular.getByText('200 集', { exact: true }).waitFor()
      await openManagement(regular, phone)
      const current = await checkEpisodePage(dialog, 'bulk_6_1', 200)
      const reduced = current.count + current.columns
      updateLength(reduced)
      await taskButton(dialog, 'bulk_6_' + reduced).waitFor()
      assert.equal((await checkEpisodePage(dialog, 'bulk_6_1', reduced)).pages, 1)
      await closeManagement(regular, phone)
      updateLength(BULK_EPISODES)
    }

    // Catch even a transient mount of the full list while the first page is being measured.
    const monitor = await page.evaluateHandle(() => {
      let peak = 0
      const observer = new MutationObserver(() => {
        peak = Math.max(peak, document.querySelectorAll('[data-online-cache-entry]').length)
      })
      observer.observe(document.body, { childList: true, subtree: true })
      return () => { observer.disconnect(); return peak }
    })
    await openManagement(large, phone)
    const { range, previous, next, jump } = episodePager(dialog)
    const episode = number => taskButton(dialog, 'bulk_1_' + number)
    const checkPage = number => checkEpisodePage(dialog, 'bulk_1_' + number, LONG_EPISODES)
    const jumpTo = async number => {
      await jump.fill(String(number))
      await jump.press('Enter')
      return checkPage(number)
    }
    const first = await checkPage(1)
    assert.equal(first.index, 0)
    assert.ok(first.count < LONG_EPISODES && first.pages > 3)
    assert.equal(first.pages, Math.ceil(LONG_EPISODES / first.count))
    assert.equal(first.count % first.columns, 0, 'Full pages use complete rows')
    assert.equal(await dialog.locator('button[data-online-cache-entry][aria-pressed]').count(), 0)
    if (phone) await checkPhoneTargets(dialog)
    await screenshot(page, 'cache-2000-first', width)
    await select(next)
    const second = await checkPage(first.count + 1)
    assert.equal(second.index, first.index + 1)
    assert.equal(second.ids[0], 'bulk_1_' + (first.count + 1))
    await select(previous)
    assert.deepEqual((await checkPage(1)).ids, first.ids)
    const middle = Math.floor(first.pages / 2)
    await range.selectOption(String(middle))
    assert.equal((await checkPage(first.count * middle + 1)).index, middle)
    const last = await jumpTo(1999)
    assert.equal(last.pagerTop, first.pagerTop, 'Navigation stays in place on the last page')
    assert.equal(last.index, last.pages - 1)
    assert.equal(last.ids.at(-1), 'bulk_1_2000')
    await screenshot(page, 'cache-2000-jump', width)
    await jump.fill('2001')
    await jump.press('Enter')
    await dialog.getByText('未找到该集', { exact: true }).waitFor()
    assert.deepEqual((await checkPage(1999)).ids, last.ids, 'An invalid jump leaves the current range intact')
    await jumpTo(1999)
    assert.equal(requests.some(row => row.key === '/api/online/sessions' || row.key.endsWith('/actions')), false,
      'Jumping to an episode does not start playback or retry it')

    await startManaging(dialog, select)
    const editing = await checkPage(1999)
    await range.selectOption('0')
    await checkPage(1)
    await select(episode(1))
    await select(episode(2))
    await screenshot(page, 'cache-episodes-selected', width)
    await jumpTo(1999)
    await select(episode(1999))
    const deleteThree = dialog.getByRole('button', { name: /删除所选.*3.*集/ })
    await select(deleteThree)
    assert.match(await deleting.innerText(), /共 3 集，占用 45.0 MiB/)
    await select(deleting.getByRole('button', { name: '保留缓存' }))
    assert.ok(await deleteThree.isEnabled(), 'Keeping files preserves the selection across ranges')
    assert.equal(await episode(1999).getAttribute('aria-pressed'), 'true')
    await range.selectOption('0')
    await checkPage(1)
    for (const number of [1, 2]) assert.equal(await episode(number).getAttribute('aria-pressed'), 'true')
    await jumpTo(1999)
    await screenshot(page, 'cache-2000-selected', width)
    await select(dialog.getByRole('button', { name: '退出多选', exact: true }))
    await checkPage(1999)
    assert.equal(await dialog.locator('button[data-online-cache-entry][aria-pressed]').count(), 0)
    assert.equal(requests.some(row => row.method === 'POST' && (row.key.startsWith('/api/online/cache/') || row.key === '/api/online/sessions')), false,
      'Selecting across ranges followed by cancellation has no playback or cache effects')
    await screenshot(page, 'cache-management', width)
    if (phone) await checkPhoneTargets(dialog)
    const failedOnly = dialog.getByRole('checkbox', { name: /只看失败/ })
    await failedOnly.check()
    const failedPage = await checkEpisodePage(dialog, 'bulk_1_2', 2)
    assert.deepEqual(failedPage.ids, ['bulk_1_2', 'bulk_1_1999'], 'Failed entries span the full show including other ranges')
    assert.equal(await dialog.getByRole('button', { name: /删除整剧/ }).count(), 0)
    await screenshot(page, 'cache-failed', width)
    await failedOnly.uncheck()
    await checkPage(1999)

    // A middle episode cannot be preserved just by clamping the previous page to the new last page.
    const anchor = 1234
    const beforeResize = await jumpTo(anchor)
    await page.setViewportSize({ width, height: 680 })
    const resized = await checkPage(anchor)
    assert.ok(resized.pages > beforeResize.pages, 'Shortening the viewport reduces page capacity')
    await screenshot(page, 'cache-2000-resized', width)
    await page.setViewportSize({ width, height: 900 })
    assert.equal((await checkPage(anchor)).pages, beforeResize.pages)
    assert.equal(requests.some(row => row.key === '/api/online/sessions'), false, 'Jumping to a cached episode never plays it')
    await closeManagement(large, phone)
    assert.equal(await rows.count(), 0)
    const peak = await monitor.evaluate(stop => stop())
    await monitor.dispose()
    assert.ok(peak >= first.count && peak < LONG_EPISODES, 'The complete 2000-episode list is never mounted')
    await openManagement(large, phone)
    await checkPage(anchor)
    await closeManagement(large, phone)

    extraItems[0].title += ' · 已刷新' + '特别篇'.repeat(30)
    await select(page.getByRole('button', { name: '刷新缓存', exact: true }))
    await large.getByRole('heading', { name: extraItems[0].title }).waitFor()
    await openManagement(large, phone)
    assert.ok(await dialog.getByRole('heading', { name: extraItems[0].title }).evaluate(title =>
      title.clientHeight <= 2 * parseFloat(getComputedStyle(title).lineHeight) + 1),
    'Long titles leave room for episode management')
    await checkPage(anchor)
    await closeManagement(large, phone)

    await select(poster)
    await page.locator('[data-online-cache-detail-note]').waitFor()
    await select(page.getByRole('button', { name: '返回本地缓存', exact: true }))
    await poster.waitFor()
    if (!phone) assert.ok(await poster.evaluate(element => document.activeElement === element), 'Returning restores the poster focus')
    await openManagement(large, phone)
    await checkPage(anchor)
    await closeManagement(large, phone)

    await select(page.getByRole('button', { name: '返回在线浏览', exact: true }))
    await cacheLink.waitFor()
    hold = true
    const requestedUpdate = page.waitForRequest(listRequest)
    await select(cacheLink)
    await requestedUpdate
    await large.getByRole('heading', { name: extraItems[0].title }).waitFor()
    assert.equal(await rows.count(), 0, 'Reopening cached summaries does not require the held background read')
    assert.match(await main.locator('[data-online-cache-summary]').textContent(), /1 集正在缓存/)
    extraItems[0].title += ' · 后台更新'
    const refreshCompleted = page.waitForResponse(listResponse)
    hold = false
    reopenGate.resolve()
    await refreshCompleted
    await large.getByRole('heading', { name: extraItems[0].title }).waitFor()
    assert.equal(await rows.count(), 0)
    report.checks.push({ case: 'bulk-cache-list', width, ...metrics, groups: BULK_ITEMS + 1,
      fixture_entries: entries.length + extraItems.reduce((count, item) => count + item.entries.length, 0),
      initial_mounted_episode_rows: 0, expanded_range_rows: first.count, open_to_summary_ms: Math.round(completed.now - started.now),
      episode_grid: { columns: compact.columns, fullyVisible: compact.fullyVisible, fits: compact.fits, pages: compact.pages },
      large_show: { episodes: LONG_EPISODES, peak_mounted: peak, columns: first.columns, pages: first.pages,
        editing_pages: editing.pages, resized_pages: resized.pages, jump: 1999, retained_episode: anchor },
      cross_range_selection: true, multi_title_cancel: true, cross_range_failures: true, poster_selection_marks: ['false', 'true', 'mixed'],
      active_summary_visible: true, polled_progress: [40, 70],
      refresh_and_detail_return_keep_range: true, reopens_before_network: true })
    console.log(`PASS cache list ${width}px: ${BULK_ITEMS + 1} groups, ${metrics.columns} columns, ${metrics.fully_visible_cards} full cards, no initial episode rows, cached reopening`)
  } finally { reopenGate.resolve(); await context.close() }
}
async function checkEpisodeStatus(base, width) {
  reset()
  const snapshot = structuredClone(detail)
  snapshot.item.title = '群岛之间'
  const rows = snapshot.lines[0].entries
  for (let n = rows.length + 1; n <= 152; n++) rows.push({ ...rows[0], identity: identity(n), label: '第' + n + '集' })
  entries = Array.from({ length: 65 }, (_, i) => entry(i + 1, 'ready'))
  entries.push(entry(66, 'failed'), entry(67, 'downloading'), entry(68, 'paused'), entry(69, 'queued'))
  const last = { identity: identity(18), position: 756, duration: 2520, completed: false, updated_at: 10, writer_revision: 1 }
  const context = await browser.newContext({ viewport: { width, height: 960 }, isMobile: width < 700, hasTouch: width < 700, reducedMotion: 'reduce' })
  const page = await context.newPage()
  try {
    page.setDefaultTimeout(12000)
    page.on('pageerror', error => report.errors.push(String(error)))
    await context.route('**/*', route => {
      const url = new URL(route.request().url())
      if (url.origin !== base) { report.unexpected.push(url.href); return route.abort() }
      if (url.pathname === '/api/online/cache/items/' + ITEM)
        return route.fulfill({ json: { enabled: true, detail: snapshot, external_id: 'fixture-show', entries } })
      if (url.pathname === '/api/online/state/items/' + ITEM)
        return route.fulfill({ json: { item_id: ITEM, favorite: false, last_progress: last, selected_progress: last, available: true, scope_token: scope } })
      return route.continue()
    })
    await page.goto(base + '/online?view=cache&cache_item=' + ITEM)
    const picker = page.locator('[data-online-episodes]')
    await picker.getByText('本页 50 集均已缓存').waitFor()
    await picker.getByRole('button', { name: '第18集，上次观看，已缓存' }).waitFor()
    assert.equal(await picker.locator('[data-online-entry-cache="ready"]').count(), 0)
    assert.equal(await picker.locator('[data-online-entry]').count(), 50)
    await page.locator('.online-detail-heading .online-artwork[data-online-artwork-state="ready"]').waitFor()
    await screenshot(page, 'ready-page', width)
    await picker.getByRole('button', { name: '下一页' }).click()
    await picker.getByText('本页已缓存 15 集').waitFor()
    assert.equal(await picker.locator('[data-online-entry-cache="ready"]').count(), 15)
    assert.ok(await picker.locator('[data-online-entry="第67集"]').innerText().then(text => text.includes('40%')))
    const dimensions = await picker.locator('[data-online-entry]').evaluateAll(items =>
      items.map(item => [item.offsetHeight, item.clientWidth >= item.scrollWidth]))
    assert.ok(dimensions.every(([height, fits]) => fits && height === dimensions[0][0]), 'Short episode labels stay aligned across cache states')
    await picker.evaluate(node => node.scrollIntoView({ block: 'start', behavior: 'instant' }))
    await screenshot(page, 'mixed-page', width)
    await picker.locator('[data-online-locate-last]').click()
    await picker.locator('[data-online-entry-last]:focus').waitFor()
    assert.equal(sessions.size, 0)
    report.checks.push({ case: 'episode-status', width, episodes: 152, pageReady: 50, mixedReady: 15 })
  } finally { await context.close() }
}
async function checkEpisodePicker(page, width, select) {
  const picker = page.locator('[data-online-episodes]')
  const create = page.locator('[data-online-cache-create]')
  const dialog = page.getByRole('dialog', { name: '缓存到本地' })
  const option = n => dialog.locator(`[data-online-cache-select="${n - 1}"]`)
  function pager(container) {
    const nav = container.locator('.online-episode-pager')
    return {
      previous: nav.getByRole('button', { name: '上一页', exact: true }),
      next: nav.getByRole('button', { name: '下一页', exact: true }),
      range: nav.locator('select'),
    }
  }
  const view = pager(picker), cache = pager(dialog)
  const first = () => picker.locator('[data-online-entry]').first().getAttribute('data-online-entry')
  await view.next.waitFor()
  assert.ok(await view.previous.isDisabled())
  await select(view.next)
  assert.equal(await first(), '第51集')
  await select(view.next)
  assert.ok(await view.next.isDisabled())
  assert.equal(await first(), '第101集')
  await select(view.previous)
  assert.equal(await view.range.inputValue(), '1')
  const jump = picker.locator('[data-online-entry-jump]')
  await jump.fill('122')
  await jump.press('Enter')
  assert.equal(await view.range.inputValue(), '2')
  assert.equal(await picker.locator('[data-located]').getAttribute('data-online-entry'), '第122集')
  await jump.fill('999')
  await select(picker.locator('[data-online-entry-go]'))
  await picker.getByText('未找到该集').waitFor()
  assert.equal(await view.range.inputValue(), '2')
  await picker.locator('[data-online-entry-order]').selectOption('desc')
  assert.ok(await view.previous.isDisabled())
  assert.equal(await first(), '第123集')
  await select(view.next)
  assert.equal(await first(), '第100集')
  await picker.locator('[data-online-entry="第51集"]').scrollIntoViewIfNeeded()
  await select(view.next)
  await select(view.previous)
  assert.equal(await first(), '第100集')
  assert.ok(await picker.locator('[data-online-entry]').first().evaluate(button =>
    button.getBoundingClientRect().top >= document.querySelector('.online-episode-pager').getBoundingClientRect().bottom - 1))
  if (width < 700) await checkPhoneTargets(picker)
  await picker.evaluate(node => node.scrollIntoView({ block: 'start', behavior: 'instant' }))
  await screenshot(page, 'episode-pages', width)

  await select(create)
  await dialog.waitFor()
  assert.ok(await dialog.evaluate(node => node.contains(document.activeElement)))
  assert.equal(await cache.range.inputValue(), '1')
  assert.equal(await dialog.locator('[data-online-cache-select]').first().getAttribute('data-online-cache-select'), '99')
  await select(cache.next)
  assert.ok(await cache.next.isDisabled())
  assert.equal(await cache.range.inputValue(), '0')
  await select(cache.previous)
  await select(cache.previous)
  assert.ok(await cache.previous.isDisabled())
  await option(122).check()
  await select(cache.next)
  await select(dialog.getByRole('button', { name: '全选本页' }))
  // 51–54 already have tasks, and 55 is unsupported. The other page's 122 stays selected.
  for (const n of [51, 52, 53, 54, 55]) assert.ok(await option(n).isDisabled() && !await option(n).isChecked())
  assert.equal(await dialog.locator('[data-online-cache-select]:checked').count(), 45)
  assert.match(await dialog.locator('[data-online-cache-submit]').innerText(), /46/)
  if (width < 700) await checkPhoneTargets(dialog)
  assert.ok(await dialog.locator('.jz-dialog-body').evaluate(node => node.scrollWidth <= node.clientWidth + 1))
  await screenshot(page, 'episode-selection', width)
  await select(dialog.getByRole('button', { name: '取消本页' }))
  assert.equal(await dialog.locator('[data-online-cache-select]:checked').count(), 0)
  await select(cache.previous)
  assert.ok(await option(122).isChecked())
  await option(101).scrollIntoViewIfNeeded()
  await select(cache.next)
  assert.ok(await option(100).evaluate(input => input.getBoundingClientRect().top >=
    document.querySelector('[data-online-cache-dialog] .online-episode-pager').getBoundingClientRect().bottom - 1))
  await page.keyboard.press('Escape')
  await dialog.waitFor({ state: 'hidden' })
  if (width > 700) assert.ok(await create.evaluate(node => document.activeElement === node))
  assert.equal(await first(), '第100集')
  assert.equal(requests.some(row => row.method === 'POST' && row.key.startsWith('/api/online/cache/')), false)
  await select(create)
  await select(dialog.getByRole('button', { name: '全选本页' }))
  await select(cache.previous)
  await option(122).check()
  await select(dialog.locator('[data-online-cache-submit]'))
  await dialog.waitFor({ state: 'hidden' })
  const expected = [...Array.from({ length: 45 }, (_, i) => identity(i + 56).episode_id), identity(122).episode_id]
  const writes = requests.filter(row => row.key === '/api/online/cache/tasks')
  assert.equal(writes.length, 1)
  assert.deepEqual(writes[0].body.episode_ids.toSorted(), expected)
}

async function checkRetryScopes(base, width) {
  reset()
  const phone = width < 700, select = control => phone ? control.tap() : control.click()
  const context = await browser.newContext({ viewport: { width, height: 900 }, isMobile: phone, hasTouch: phone, reducedMotion: 'reduce' })
  const page = await context.newPage(), gate = Promise.withResolvers(), writes = []
  const alternate = { ...entry(1, 'failed', ITEM, 'cache_alt'), line_label: '备用线路',
    identity: { ...identity(124), line_id: 'ln_' + '4'.repeat(32) } }
  entries.push(entry(51, 'ready'), entry(52, 'queued'), entry(53, 'paused'), entry(54, 'failed'), entry(123, 'failed'), alternate)
  const snapshot = structuredClone(detail)
  snapshot.lines[0].entries[54] = { label: '第55集', supported: false, reason: 'unsupported_transport', identity: null }
  snapshot.lines.push({ id: alternate.identity.line_id, label: alternate.line_label,
    entries: [{ label: alternate.label, supported: true, transport: 'mp4', identity: alternate.identity }] })
  extraItems = [[123, [2, 123]], [4, [3, 4]], [3, [3]]].map(([length, failed], i) => {
    const id = 'itm_' + String(i + 3).repeat(32), asset = artwork['show-' + (i + 1)]
    const rows = Array.from({ length }, (_, n) => entry(n + 1, failed.includes(n + 1) ? 'failed' : 'ready', id, `show_${i}_${n + 1}`))
    return cacheItem(id, asset.title, rows, 'retry-' + i, poster(id, asset))
  })
  const retryPath = '/api/online/cache/tasks/retry'
  const retryButton = (container, scope) => container.locator(`[data-online-cache-retry="${scope}"]`)
  const wall = page.locator('[data-online-cache-view]')
  const [long, mixed] = extraItems.map(item => itemCard(page, item.item_id))
  try {
    page.setDefaultTimeout(12000)
    page.on('pageerror', error => report.errors.push(String(error)))
    page.on('console', message => { if (message.type() === 'error') report.errors.push(message.text()) })
    await context.route('**/*', async route => {
      const url = new URL(route.request().url())
      if (url.origin !== base) { report.unexpected.push(url.href); return route.abort() }
      if (url.pathname === '/api/online/cache/items/' + ITEM)
        return route.fulfill({ json: { enabled: true, detail: snapshot, external_id: 'fixture-show', entries } })
      if (url.pathname !== retryPath) return route.continue()
      const { ids } = route.request().postDataJSON()
      writes.push(ids.toSorted())
      await gate.promise
      const tasks = entries.concat(...extraItems.map(item => item.entries))
      const results = ids.map(id => {
        const task = tasks.find(row => row.task_id === id)
        if (task?.state !== 'failed') return { id, retried: false, error_code: 'online_cache_action_unavailable' }
        if (id === 'cache_123' && writes.length === 1) return { id, retried: false, error_code: 'online_cache_storage_unavailable' }
        Object.assign(task, { state: 'queued', error_code: '' })
        return { id, retried: true, error_code: '' }
      })
      return route.fulfill({ json: { results } })
    })
    await page.goto(base + '/online?view=cache')
    await select(itemCard(page, ITEM).locator('.card-title'))
    await checkEpisodePicker(page, width, select)
    const line = retryButton(page, 'line')
    const sent = page.waitForRequest(request => request.method() === 'POST' && new URL(request.url()).pathname === retryPath)
    await select(line)
    await sent
    assert.ok(await line.isDisabled())
    gate.resolve()
    await page.locator('[data-online-retry-result]:visible').filter({ hasText: '缓存目录不可用' }).waitFor()
    await page.locator('[data-online-entry="第54集"] [data-online-entry-cache="queued"]').waitFor()
    assert.deepEqual(writes, [['cache_123', 'cache_3', 'cache_54']])
    await select(page.getByRole('button', { name: '返回本地缓存', exact: true }))
    await itemCard(page, ITEM).locator('[data-online-cache-summary]').filter({ hasText: '2 集缓存失败' }).waitFor()
    const manager = await openManagement(long, phone)
    assert.ok((await checkEpisodePage(manager, 'show_0_1', 123)).pages > 1)
    await select(retryButton(manager, 'item'))
    await manager.locator('[data-online-cache-entry="show_0_2"][data-online-cache-state="queued"]').waitFor()
    await closeManagement(long, phone)
    await openManagement(mixed, phone)
    await startManaging(manager, select)
    await select(taskButton(manager, 'show_1_1'))
    await select(taskButton(manager, 'show_1_3'))
    if (phone) await checkPhoneTargets(manager)
    await screenshot(page, 'retry-selected', width)
    await select(retryButton(manager, 'selected'))
    await manager.locator('[data-online-cache-entry="show_1_3"][data-online-cache-state="queued"]').waitFor()
    await closeManagement(mixed, phone)
    await select(wall.getByRole('button', { name: '批量选择', exact: true }))
    await select(mixed.locator('[data-online-cache-detail]'))
    await select(retryButton(wall, 'selected'))
    await mixed.locator('[data-online-cache-summary]').filter({ hasText: '2 集等待缓存' }).waitFor()
    const cancel = wall.getByRole('button', { name: '取消选择', exact: true })
    if (await cancel.isVisible()) await select(cancel)
    await screenshot(page, 'retry-all', width)
    await select(retryButton(wall, 'all'))
    await wall.locator('[data-online-cache-summary]').filter({ hasText: '缓存失败' }).first().waitFor({ state: 'hidden' })
    assert.deepEqual(writes.slice(1), [['show_0_123', 'show_0_2'], ['show_1_3'], ['show_1_4'], ['cache_123', 'cache_alt', 'show_2_3']])
    assert.deepEqual(entries.slice(0, 4).map(row => row.state), ['ready', 'paused', 'queued', 'downloading'])
    assert.equal(requests.some(row => row.key === '/api/online/sessions' || row.key.endsWith('/actions') || row.key.endsWith('/delete')), false)
    report.checks.push({ case: 'episode-selection-and-retry', width, reverse_order: true, page_selection: 46, partial_failure: true, retry_batches: writes })
    console.log(`PASS episode selection and retry ${width}px: ordered pages, page selection, current line, title, selected and all failures`)
  } finally { gate.resolve(); await context.close() }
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
  // Slow decoders may let the controls auto-hide before the first touch.
  if (await stage.locator('.online-player-corner').getAttribute('aria-hidden') === 'true') await tapPicture(.22)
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
  report.artwork_sha256 = artworkFingerprint
  const ffmpeg = await command(path.join(root, '.venv/bin/python'), ['-c', 'from scripts.preview_onboarding import installed_binary; print(installed_binary("ffmpeg"))'])
  const mediaPath = path.join(work, 'synthetic.mp4')
  await command(ffmpeg, ['-hide_banner', '-loglevel', 'error', '-nostdin', '-y', '-f', 'lavfi', '-i', 'testsrc2=size=320x180:rate=24', '-t', String(MEDIA_DURATION), '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p', '-movflags', '+faststart', mediaPath])
  media = await readFile(mediaPath)
  await build({ root: path.join(root, 'frontend'), configFile: false, envFile: false, cacheDir: path.join(work, 'cache'), plugins: [vue()], worker: { format: 'es' }, logLevel: 'error', build: { outDir: dist, emptyOutDir: true, reportCompressedSize: false } })
  server = createServer(async (req, res) => {
    try {
      const url = new URL(req.url, 'http://127.0.0.1'), key = url.pathname
      if (posters.has(key)) {
        const asset = posters.get(key), bytes = await readFile(path.join(root, asset.master))
        assert.equal(createHash('sha256').update(bytes).digest('hex'), asset.sha256)
        res.writeHead(200, { 'Content-Type': 'image/webp', 'Content-Length': bytes.length }); res.end(bytes); return
      }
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
  for (const width of [1440, 390, 320]) await checkEpisodeStatus(base, width)
  for (const width of [1440, 390, 320]) await checkRetryScopes(base, width)
  for (const width of [1440, 390, 320]) await checkBulkCache(base, width)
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
    assert.equal(await page.locator('[data-online-cache-management], [data-online-cache-entry]').count(), 0)
    assert.ok(listFailed && requests.some(row => row.key === '/api/online/cache/items'))
    assert.equal(requests.some(row => row.key.includes('/catalog/')), false)
    assert.match(await page.locator('[data-online-cache-storage]').innerText(), /正在读取缓存容量/)
    assert.ok(heldStorageReads > 0)
    storageReleased = true
    storageGate.resolve()
    await page.getByRole('button', { name: '重试读取容量' }).click()
    await page.getByText(/已用 55.0 MiB/).waitFor()
    await screenshot(page, 'cache-list', width)
    const management = await openManagement(card, phone)
    const select = button => phone ? button.tap() : button.click()
    const ready = taskButton(management, 'cache_1'), paused = taskButton(management, 'cache_2')
    const failed = taskButton(management, 'cache_3'), active = taskButton(management, 'cache_4')
    assert.equal(await management.locator('button[data-online-cache-entry]').count(), 4)
    assert.match(await ready.getAttribute('aria-label'), /^播放.*第1集/)
    assert.match(await failed.getAttribute('aria-label'), /^重试.*第3集/)
    assert.match(await paused.getAttribute('aria-label'), /^继续缓存.*第2集/)
    assert.match(await active.getAttribute('aria-label'), /^暂停缓存.*第4集/)
    await checkTaskIcon(ready, 'play')
    await checkTaskIcon(failed, 'refresh')
    await checkFill(active, 40)
    await screenshot(page, 'cache-tasks', width)
    if (phone) await checkPhoneTargets(management)
    Object.assign(entries[3], { total_bytes: null, completed_resources: 7 })
    await checkFill(active, 70)
    await startManaging(management, select)
    for (const button of [ready, paused, failed, active]) {
      await select(button)
      assert.equal(await button.getAttribute('aria-pressed'), 'true')
    }
    await select(paused)
    assert.equal(await paused.getAttribute('aria-pressed'), 'false')
    assert.ok(await management.getByRole('button', { name: /删除所选.*3.*集/ }).isEnabled())
    if (phone) await checkPhoneTargets(management)
    await screenshot(page, 'cache-tasks-selected', width)
    await select(management.getByRole('button', { name: '退出多选', exact: true }))
    assert.equal(await management.locator('[data-online-cache-entry][aria-pressed]').count(), 0)
    assert.equal(requests.some(row => row.method === 'POST' && (row.key.startsWith('/api/online/cache/') || row.key === '/api/online/sessions')), false)
    await select(active)
    await management.locator('[data-online-cache-entry="cache_4"][data-online-cache-state="paused"]').waitFor()
    await select(paused)
    await management.locator('[data-online-cache-entry="cache_2"][data-online-cache-state="queued"]').waitFor()
    await select(failed)
    await management.locator('[data-online-cache-entry="cache_3"][data-online-cache-state="queued"]').waitFor()
    assert.deepEqual(requests.filter(row => row.key.endsWith('/actions')).map(row => [row.key.split('/').at(-2), row.body.action]),
      [['cache_4', 'pause'], ['cache_2', 'resume'], ['cache_3', 'retry']])
    await select(ready)
    await management.waitFor({ state: 'hidden' })
    await page.waitForFunction(() => document.querySelector('.online-player-video')?.currentTime > .1)
    const firstSession = requests.find(row => row.key === '/api/online/sessions' && row.method === 'POST')
    assert.equal(firstSession.cache_only, 'true')
    assert.deepEqual(firstSession.body, identity(1))
    await select(page.getByRole('button', { name: '关闭播放器', exact: true }))
    await page.locator('.online-player-video').waitFor({ state: 'detached' })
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
    await card.locator('[data-online-cache-toggle]').waitFor()
    assert.equal(await management.count(), 0)
    onlineEnabled = false
    await page.getByRole('button', { name: '刷新缓存', exact: true }).click()
    await page.locator('[data-online-cache-disabled]').waitFor()
    await openManagement(card, phone)
    assert.equal(await management.locator('[data-online-cache-play="cache_1"]').isDisabled(), true)
    await startManaging(management, select)
    await select(management.getByRole('button', { name: '全选本剧', exact: true }))
    assert.equal(await management.locator('[data-online-cache-entry][aria-pressed="true"]').count(), 6)
    const deleteSelected = management.getByRole('button', { name: /删除所选.*6.*集/ })
    await select(deleteSelected)
    const deleting = page.getByRole('dialog', { name: '删除本地缓存' })
    await deleting.waitFor()
    assert.equal(requests.some(row => row.key === '/api/online/cache/entries/delete'), false)
    assert.match(await deleting.innerText(), /共 6 集，占用 75.0 MiB/)
    assert.match(await deleting.innerText(), /停止相关设备的播放/)
    await screenshot(page, 'cache-delete-confirm', width)
    await page.keyboard.press('Escape'); await deleting.waitFor({ state: 'hidden' })
    assert.equal(await deleteSelected.evaluate(element => element === document.activeElement), true)
    await select(deleteSelected)
    await page.locator('[data-online-cache-delete-confirm]').click()
    await page.getByRole('heading', { name: '还没有本地缓存' }).waitFor()
    assert.deepEqual(requests.filter(row => row.key === '/api/online/cache/entries/delete').map(row => row.body.ids),
      [[1, 2, 3, 4, 5, 123].map(n => 'cache_' + n)])
    if (phone) await checkPhoneTargets(page.locator('[data-online-cache-view]'))
    report.checks.push({ width, independent_storage: true, transient_list_retry: true, actual_mp4_decoded: true, fullscreen_touch: phone,
      offline_catalog_requests: requests.filter(row => row.key.includes('/catalog/')).length, selection: queued.episode_ids,
      button_fill_percent: [40, 70], manage_cancel: true, episode_button_play: true, confirmed_delete: true })
    await context.close()
  }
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
