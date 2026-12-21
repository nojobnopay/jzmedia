// npm --prefix frontend run build && node scripts/smoke_route_upgrade.mjs
// Playwright serves the production SPA entirely in memory with the review library.
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { chromium } from '../docs/node_modules/playwright/index.mjs'
import { collections, createFixture } from './fixtures/uiReviewData.mjs'

const dist = new URL('../frontend/dist/', import.meta.url)
const html = await readFile(new URL('index.html', dist), 'utf8')
const entry = html.match(/src="\/assets\/(index-[\w-]+\.js)"/)[1]
const previous = 'index-OldTab01.js'
const origin = 'https://jzmedia.invalid'
const browser = await chromium.launch()

async function check(scenario) {
  const page = await browser.newPage()
  const fixture = createFixture()
  const documents = []
  const upgrade = scenario !== 'same'
  page.setDefaultTimeout(5000)
  await page.route('**/*', async route => {
    const request = route.request()
    const url = new URL(request.url())
    const key = url.pathname
    if (url.origin !== origin) return route.abort()
    if (request.isNavigationRequest()) documents.push(key + url.search)
    if (key.startsWith('/posters/') || key.endsWith('/backdrop')) {
      return route.fulfill({ contentType: 'image/svg+xml', body: fixture.artwork(key) })
    }
    if (key.startsWith('/api/')) {
      const json = fixture.api(url, request.method(), request.postDataJSON())
      return route.fulfill(json ? { json } : { status: 404 })
    }
    if (/^\/assets\/Collections-[\w-]+\.js$/.test(key) && (documents.length === 1 || scenario === 'broken')) {
      return route.fulfill({ status: 404, body: 'Old chunk removed' })
    }
    // Keep imports of the entry module inside lazy chunks consistent within each release.
    const old = upgrade && documents.length === 1
    if (/^\/assets\/[\w.-]+\.js$/.test(key)) {
      const js = await readFile(new URL(key.slice(1).replace(previous, entry), dist), 'utf8')
      return route.fulfill({ contentType: 'text/javascript', body: old ? js.replaceAll(entry, previous) : js })
    }
    if (/^\/(?:assets\/)?[\w-]+\.[\w]+$/.test(key)) {
      return route.fulfill({ path: fileURLToPath(new URL(key.slice(1), dist)) })
    }
    if (!request.isNavigationRequest() && scenario === 'offline') return route.abort()
    const initial = old && request.isNavigationRequest()
    return route.fulfill({ contentType: 'text/html', body: initial ? html.replace(entry, previous) : html })
  })
  await page.goto(origin)
  await page.locator('[data-browse-id]').first().waitFor()
  const link = page.getByRole('navigation', { name: '主导航' }).getByRole('link', { name: '合集', exact: true })
  const target = await link.getAttribute('href')
  assert.equal(target, '/collections?media=1')
  const missing = page.waitForResponse(r => r.url().includes('/assets/Collections-') && r.status() === 404)
  await link.click()
  await missing
  if (scenario !== 'upgrade') {
    const retry = page.getByRole('alert').filter({ hasText: '页面加载失败' }).getByRole('link', { name: '重新打开' })
    assert.equal(await retry.getAttribute('href'), target)
    if (scenario === 'broken') {
      assert.deepEqual(documents, ['/', target], 'First load must not trigger another reload')
      await page.close()
      return
    }
    assert.deepEqual(documents, ['/'])
    await retry.click()
  }
  await page.locator('.collection-card').first().waitFor()
  assert.deepEqual(documents, ['/', target])
  assert.equal(page.url(), origin + target)
  await page.locator('.collection-card').first().click()
  await page.getByRole('heading', { name: collections[0].name, exact: true, level: 1 }).waitFor()
  assert.equal(await page.locator('.collection-member').count(), collections[0].member_count)
  await page.close()
}

try {
  for (const scenario of ['upgrade', 'same', 'offline', 'broken']) await check(scenario)
  console.log('PASS: collections navigation across upgrades, manual retry, offline checks and reload loop prevention')
} finally {
  await browser.close()
}
