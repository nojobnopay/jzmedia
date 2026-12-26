// Real person route + fictional local catalogue. No application server or external requests.
import assert from 'node:assert/strict'
import { mkdir, mkdtemp, rm } from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createServer } from '../frontend/node_modules/vite/dist/node/index.js'
import vue from '../frontend/node_modules/@vitejs/plugin-vue/dist/index.mjs'
import { chromium } from '../docs/node_modules/playwright/index.mjs'
import { createFixture, movies, shows } from './fixtures/uiReviewData.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const output = path.join(root, 'output/playwright/person')
const temp = await mkdtemp(path.join(os.tmpdir(), 'jzmedia-person-'))
const fixture = createFixture(), errors = []
const biography = '陈予安在海边长大，最初在家乡的剧团登台。后来他在电影《远山来信》中饰演一名重返故乡的旅人。为了准备这个角色，他跟着邮递员走过了山里的几条邮路。\n' +
  '从《最后一班夜航》到《沿着海岸慢慢走》，他在不同的城市生活和工作，也开始拿起摄影机，记录沿途遇见的小事。\n' +
  '第一次执导长片时，他回到儿时熟悉的渔港，邀请老邻居们出演。他在片场坚持先听完每个人的故事，再决定怎样拍。'
let vite, browser
try {
  await mkdir(output, { recursive: true })
  vite = await createServer({ root: path.join(root, 'frontend'), configFile: false, envFile: false,
    cacheDir: temp, plugins: [vue()], server: { host: '127.0.0.1', hmr: false }, logLevel: 'error' })
  await vite.listen()
  const base = 'http://127.0.0.1:' + vite.httpServer.address().port
  browser = await chromium.launch()
  for (const [width, height] of [[1920, 1080], [1366, 768], [1280, 720], [701, 768], [390, 844], [320, 640]]) {
    const page = await browser.newPage({ viewport: { width, height }, isMobile: width <= 700,
      hasTouch: width <= 700, serviceWorkers: 'block', reducedMotion: 'reduce' })
    page.on('pageerror', error => errors.push(String(error)))
    page.setDefaultTimeout(8000)
    await page.route('**/*', route => {
      const request = route.request(), url = new URL(request.url())
      if (url.origin !== base) { errors.push(url.href); return route.abort() }
      if (url.pathname.startsWith('/posters/') || url.pathname.endsWith('/backdrop')) {
        return route.fulfill({ contentType: 'image/svg+xml', body: fixture.artwork(url.pathname) })
      }
      if (!url.pathname.startsWith('/api/')) return route.continue()
      const data = fixture.api(url, request.method(), request.postDataJSON())
      if (url.pathname === '/api/persons/501') {
        Object.assign(data, {
          biography, acting: movies,
          tv_works: shows.map(({ id, title, year, poster_path }) => ({ show_id: id, title, year, poster_path })),
        })
      } else if (url.pathname === '/api/persons/502') {
        Object.assign(data, { avatar: '-', biography: '导演。', name: '非常长的姓名'.repeat(6), acting: [] })
      }
      if (data === undefined) { errors.push(url.pathname); return route.abort() }
      return route.fulfill({ json: data })
    })
    await page.goto(base + '/p/501')
    const expand = page.getByRole('button', { name: '展开简介' })
    await expand.waitFor()
    await page.evaluate(() => Promise.all([...document.images].filter(image => image.getBoundingClientRect().top < innerHeight).map(image => image.decode())))
    const firstWork = page.locator('.work-card').first(), intro = page.locator('.person-bio .overview')
    const bounds = await firstWork.boundingBox(), poster = await firstWork.locator('.poster-wrap').boundingBox()
    const photo = await page.locator('.person-photo').boundingBox()
    assert.ok(photo.x + photo.width <= (await page.locator('.person-detail h1').boundingBox()).x, 'Photo clear of heading')
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    assert.ok(bounds.y + bounds.height <= height || (height < 700 && poster.y + .9 * poster.height <= height),
      'Show one row with titles, or at least 90% of its artwork on short phones')
    assert.equal(await intro.evaluate(el => Math.round(el.offsetHeight / parseFloat(getComputedStyle(el).lineHeight))), 2)
    assert.equal(await firstWork.getAttribute('href'), '/m/101')
    assert.equal(await page.locator('.work-wall').last().locator('a').first().getAttribute('href'), '/tv/201')
    if (width <= 700) {
      assert.ok(await page.locator('.person-detail button').evaluateAll(items =>
        items.every(el => el.offsetWidth >= 44 && el.offsetHeight >= 44)))
    }
    await page.screenshot({ path: path.join(output, 'person-' + width + '.png') })
    await expand.press('Enter')
    assert.ok(await intro.evaluate(el => el.clientHeight >= el.scrollHeight - 1))
    await page.getByRole('button', { name: '收起简介' }).press('Enter')
    await expand.waitFor()
    assert.equal((await firstWork.boundingBox()).y, bounds.y)
    await page.keyboard.press('Tab')
    assert.ok(await firstWork.evaluate(el => el === document.activeElement))
    await page.keyboard.press('ArrowDown')
    const next = page.locator('.work-card:focus')
    assert.ok(await firstWork.evaluate(el => el.offsetTop < document.activeElement.offsetTop))
    const secondRow = await next.boundingBox()
    assert.equal(secondRow.x, bounds.x)
    assert.ok(secondRow.y >= 0 && secondRow.y + secondRow.height <= height)
    if (width === 1366) {
      const previous = await firstWork.locator('.poster-wrap').boundingBox()
      assert.ok(previous.y + previous.height >= previous.height / 2, 'Retain at least half the previous poster')
      await page.screenshot({ path: path.join(output, 'person-next-row.png') })
    }
    await page.keyboard.press('ArrowUp')
    assert.ok(await firstWork.evaluate(el => el === document.activeElement))
    if (width === 390 || width === 1366) {
      await page.keyboard.press('Enter')
      await page.getByRole('heading', { name: movies[0].title, exact: true }).waitFor()
      assert.equal(new URL(page.url()).pathname, '/m/101')
      await page.goto(base + '/p/502')
      await page.getByRole('heading', { name: '执导 4' }).waitFor()
      assert.equal(await page.locator('.work-wall').count(), 1)
      assert.equal(await expand.count(), 0)
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    }
    console.log('PASS', width, height, 'first poster at', Math.round(poster.y))
    await page.close()
  }
  assert.deepEqual(errors, [])
} finally {
  await browser?.close()
  await vite?.close()
  await rm(temp, { recursive: true, force: true })
}
