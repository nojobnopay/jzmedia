// Exercises the production Vue route against an isolated, controlled catalogue.
import assert from 'node:assert/strict'
import { mkdir, mkdtemp, rm } from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createServer } from '../frontend/node_modules/vite/dist/node/index.js'
import vue from '../frontend/node_modules/@vitejs/plugin-vue/dist/index.mjs'
import { chromium } from '../docs/node_modules/playwright/index.mjs'
import { createFixture, movies } from './fixtures/uiReviewData.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const temp = await mkdtemp(path.join(os.tmpdir(), 'jzmedia-unified-search-'))
const output = path.join(root, 'output/playwright/unified-search')
const source = { id: 'src_' + '1'.repeat(32), name: '隔离视频源', provider: 'maccms', capabilities: { search: true } }
const anotherSource = { ...source, id: 'src_' + '2'.repeat(32), name: '另一隔离来源' }
const item = { external_id: 'sample-one', title: '隔离在线电影', kind: 'movie', year: '2026', poster_path: '' }
const itemId = 'itm_' + '1'.repeat(32)
const term = '隔离测试'
const fixture = createFixture()
let vite, browser

async function visible(locator) { await locator.waitFor({ state: 'visible' }) }
async function prepare(context, base, { mode = 'normal', hasLibraries = true } = {}) {
  const requests = [], errors = [], external = []
  const state = { localFailure: false, onlineFailure: false, oldReply: null }
  await context.route('**/*', async route => {
    const request = route.request(), url = new URL(request.url())
    if (url.origin !== base) { external.push(request.url()); return route.abort() }
    if (url.pathname.startsWith('/posters/') || /^\/api\/movies\/\d+\/backdrop$/.test(url.pathname)) {
      return route.fulfill({ contentType: 'image/svg+xml', body: fixture.artwork(url.pathname) })
    }
    if (!url.pathname.startsWith('/api/')) return route.continue()
    const key = url.pathname, params = Object.fromEntries(url.searchParams)
    requests.push({ key, params })
    if (key === '/api/viewing/session') return route.fulfill({ json: { mode, enabled: true, generation: 1, expires_at: 0 } })
    if (key === '/api/ai/assistant') {
      assert.equal(request.postDataJSON().channel, 'search')
      assert.equal(request.headers()['x-viewing-mode'], mode)
      return route.fulfill({ json: { mode: 'local', reaction: null, answer: '从当前媒体库查找片名。' } })
    }
    if (key === '/api/libraries') return route.fulfill({ json: { default_id: hasLibraries ? 1 : null, items: hasLibraries ? [
      { id: 1, media_library_id: 1, media_name: '客厅片库', name: '电影', kind: 'movie', enabled: true },
      { id: 2, media_library_id: 2, media_name: '书房片库', name: '剧集', kind: 'tv', enabled: true },
    ] : [] } })
    if (key === '/api/tv-client/search') {
      if (state.localFailure) return route.fulfill({ status: 503, json: { detail: 'Isolated local failure' } })
      const { media_library: library, offset } = params
      if (library === '1' && state.oldReply) {
        const wait = state.oldReply
        wait.requested()
        await wait.ready
        return route.fulfill({ json: { items: [{ id: 101, title: '迟到的客厅结果', kind: 'movie' }], has_more: false } })
          .catch(() => {}).finally(wait.completed)
      }
      const owned = library === '1' ? { id: 101, title: '客厅电影', kind: 'movie', year: 2025, poster_path: 'posters/movie-0.svg' }
        : { id: 201, title: '书房剧集', kind: 'show', year: 2024, poster_path: 'posters/show-0.svg' }
      const title = Number(offset) ? '本地第二页' : mode === 'children' ? '儿童可见电影' : owned.title
      return route.fulfill({ json: { items: [{ ...owned, title }], has_more: library === '1' && !Number(offset) } })
    }
    if (key === '/api/online/catalog/sources') return route.fulfill({ json: { enabled: true, items: [source, anotherSource], scope_token: 'a'.repeat(64) } })
    if (key === '/api/online/catalog/search' && state.onlineFailure) {
      return route.fulfill({ status: 504, json: { code: 'provider_timeout' } })
    }
    if (key === '/api/online/catalog/search' || key === '/api/online/catalog/browse') {
      const page = Number(params.page) || 1
      const entry = page === 1 ? item : { ...item, external_id: 'sample-two', title: '在线第二页' }
      return route.fulfill({ json: { source, items: [entry], page, page_count: 2, total: 2, categories: [] } })
    }
    if (key === '/api/online/catalog/detail') {
      return route.fulfill({ json: { source, item: { ...item, id: itemId, source_id: source.id }, lines: [], attribution: [], description: '' } })
    }
    if (key === '/api/online/catalog/health') return route.fulfill({ json: { purposes: {} } })
    if (key === '/api/online/cache/lookup') return route.fulfill({ status: 404, json: { code: 'online_cache_not_found' } })
    if (key === '/api/online/state/library') return route.fulfill({ json: { items: [], total: 0, scope_token: 'a'.repeat(64) } })
    if (key === '/api/online/state/items/' + itemId) return route.fulfill({ json: { item_id: itemId, favorite: false, progress: [] } })
    const data = fixture.api(url, request.method(), request.postDataJSON())
    if (data !== undefined) return route.fulfill({ json: data })
    errors.push(`Unexpected API: ${key}`)
    return route.fulfill({ status: 500, json: {} })
  })
  const page = await context.newPage()
  page.on('pageerror', error => errors.push(error.message))
  const local = page.getByRole('region', { name: '本地片库' })
  const online = page.getByRole('region', { name: '在线视频' })
  return { page, requests, state, local, online, errors, external }
}

try {
  await mkdir(output, { recursive: true })
  vite = await createServer({ root: path.join(root, 'frontend'), configFile: false, envFile: false,
    cacheDir: temp, plugins: [vue()], server: { host: '127.0.0.1', hmr: false }, logLevel: 'error' })
  await vite.listen()
  const base = `http://127.0.0.1:${vite.httpServer.address().port}`
  browser = await chromium.launch()
  for (const width of [1440, 701, 390, 320]) {
    const context = await browser.newContext({ viewport: { width, height: 900 }, serviceWorkers: 'block', reducedMotion: 'reduce' })
    const { page, local, online, requests, state, errors, external } = await prepare(context, base)
    const localRequests = () => requests.filter(row => row.key === '/api/tv-client/search')
    const onlineRequests = () => requests.filter(row => row.key === '/api/online/catalog/search')
    await page.goto(base + '/search')
    await visible(page.getByRole('heading', { name: '统一搜索' }))
    if (width <= 700) await page.locator('.nav-secondary > summary').click()
    await page.getByRole('link', { name: '统一搜索', exact: true }).click()
    await page.getByLabel('视频源', { exact: true }).selectOption(source.id)
    assert.equal(onlineRequests().length, 0)
    const input = page.getByRole('textbox', { name: '搜索片名' })
    await input.fill(term)
    await input.press('Tab')
    assert.equal(await page.getByRole('button', { name: '搜索片名' }).evaluate(button => button === document.activeElement), true)
    assert.equal(await page.getByRole('button', { name: '筛选' }).count(), 0)
    state.onlineFailure = true
    await input.press('Enter')
    await visible(local.getByRole('link', { name: '查看 客厅电影 详情' }))
    await visible(online.getByText('连接视频源超时，请稍后重试。'))
    assert.equal(onlineRequests()[0].params.source_id, source.id)
    assert.equal(localRequests()[0].params.q, onlineRequests()[0].params.q)
    assert.equal(localRequests()[0].params.media_library, '1')
    state.onlineFailure = false
    const beforeRetry = localRequests().length
    await online.getByRole('button', { name: '重新加载' }).click()
    await visible(online.getByRole('link', { name: '查看 隔离在线电影 详情' }))
    assert.equal(localRequests().length, beforeRetry)
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true)
    if (width !== 701) await page.screenshot({ path: path.join(output, `search-${width}.png`) })

    if (width === 1440) {
      const beforeOnlinePage = localRequests().length
      await online.getByRole('button', { name: '下一页' }).click()
      await visible(online.getByRole('link', { name: '查看 在线第二页 详情' }))
      await online.getByRole('button', { name: '上一页' }).click()
      await visible(online.getByRole('link', { name: '查看 隔离在线电影 详情' }))
      assert.equal(localRequests().length, beforeOnlinePage)
      await online.getByRole('link', { name: '查看 隔离在线电影 详情' }).click()
      await visible(page.getByRole('heading', { name: item.title }))
      assert.ok(page.url().endsWith(`/online?source=${source.id}&item=${item.external_id}`))
      await page.goBack()
      await visible(online.getByRole('link', { name: '查看 隔离在线电影 详情' }))
      assert.equal(await page.getByRole('textbox', { name: '搜索片名' }).inputValue(), term)

      state.localFailure = true
      await local.getByRole('button', { name: '下一页' }).click()
      await visible(local.getByText('本地片库搜索失败。'))
      await visible(online.getByRole('link', { name: '查看 隔离在线电影 详情' }))
      state.localFailure = false
      await local.getByRole('button', { name: '重新加载' }).click()
      await visible(local.getByRole('link', { name: '查看 本地第二页 详情' }))
      await local.getByRole('link', { name: '查看 本地第二页 详情' }).click()
      await visible(page.getByRole('heading', { name: movies[0].title, exact: true }))
      assert.ok(page.url().endsWith('/m/101?media=1'))
      await page.goBack()
      await visible(local.getByRole('link', { name: '查看 本地第二页 详情' }))

      let releaseOld, markCompleted
      const oldCompleted = new Promise(resolve => { markCompleted = resolve })
      const oldRequested = new Promise(resolve => {
        state.oldReply = { requested: resolve, completed: markCompleted, ready: new Promise(release => { releaseOld = release }) }
      })
      await local.getByRole('button', { name: '上一页' }).click()
      await oldRequested
      const onlineBeforeSwitch = onlineRequests().length
      await page.getByRole('combobox', { name: '切换媒体库' }).selectOption('2')
      await visible(local.getByRole('link', { name: '查看 书房剧集 详情' }))
      releaseOld()
      await oldCompleted
      await visible(online.getByRole('link', { name: '查看 隔离在线电影 详情' }))
      assert.equal(await local.getByText('迟到的客厅结果', { exact: true }).count(), 0)
      assert.equal(onlineRequests().length, onlineBeforeSwitch)
      assert.ok(localRequests().some(row => row.params.media_library === '2' && row.params.offset === '0'))

      await page.getByLabel('视频源', { exact: true }).selectOption('')
      await input.fill('仅本地新关键词')
      await input.press('Enter')
      await page.waitForURL(url => url.searchParams.get('q') === '仅本地新关键词')
      await visible(local.getByRole('link', { name: '查看 书房剧集 详情' }))
      assert.ok(localRequests().some(row => row.params.q === '仅本地新关键词'))
      assert.equal(await online.count(), 0)
      assert.equal(onlineRequests().length, onlineBeforeSwitch)
      await page.goto(base + '/search?' + new URLSearchParams({ q: term, media: '1', local_page: '1001' }))
      await visible(local.getByText('第 1001 页'))
      assert.equal(localRequests().at(-1).params.offset, '12000')
    }
    assert.deepEqual(errors, [])
    assert.deepEqual(external, [])
    await context.close()
  }

  const children = await browser.newContext({ serviceWorkers: 'block' })
  const child = await prepare(children, base, { mode: 'children' })
  await child.page.goto(`${base}/search?${new URLSearchParams({ q: term, source: source.id, media: '1' })}`)
  await visible(child.local.getByRole('link', { name: '查看 儿童可见电影 详情' }))
  assert.equal(await child.online.count(), 0)
  assert.equal(await child.page.getByLabel('视频源', { exact: true }).count(), 0)
  await child.page.getByRole('button', { name: '打开小映', exact: true }).click()
  const panel = child.page.locator('#assistant-page-panel')
  await visible(panel.getByText('浏览助手 · 统一搜索', { exact: true }))
  assert.equal(decodeURIComponent(await panel.getByRole('link', { name: /查看本页帮助/ }).getAttribute('href')),
    '/help/user-guide/find-movies.html#统一搜索')
  const question = panel.getByRole('textbox', { name: '向小映提问' })
  await question.fill('这个页面怎么用？')
  await question.press('Enter')
  await visible(panel.getByText('从当前媒体库查找片名。'))
  assert.deepEqual(child.requests.filter(row => row.key.startsWith('/api/ai/')).map(row => row.key), ['/api/ai/assistant'])
  assert.equal(child.requests.some(row => row.key.startsWith('/api/online/')), false)
  assert.deepEqual(child.errors, [])
  assert.deepEqual(child.external, [])
  await children.close()

  const onlineOnly = await browser.newContext({ serviceWorkers: 'block' })
  const noLibrary = await prepare(onlineOnly, base, { hasLibraries: false })
  await noLibrary.page.goto(`${base}/search?${new URLSearchParams({ q: term, source: source.id })}`)
  await visible(noLibrary.local.getByText('当前尚未配置媒体库。'))
  await visible(noLibrary.online.getByRole('link', { name: '查看 隔离在线电影 详情' }))
  assert.equal(noLibrary.requests.some(row => row.key === '/api/tv-client/search'), false)
  assert.deepEqual(noLibrary.errors, [])
  assert.deepEqual(noLibrary.external, [])
  await onlineOnly.close()
  process.stdout.write('统一搜索隔离浏览器验收通过（1440、701、390、320px、儿童模式及仅在线）。\n')
} finally {
  await browser?.close()
  await vite?.close()
  await rm(temp, { recursive: true, force: true })
}
