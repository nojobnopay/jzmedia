// Actual Vue + hls.js, FastAPI, SQLite, rotating HLS and two browser contexts.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { mkdir, writeFile } from 'node:fs/promises'
import { createInterface } from 'node:readline'
import { once } from 'node:events'
import { fileURLToPath } from 'node:url'
import { chromium } from '../docs/node_modules/playwright/index.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const adaptive = process.argv.includes('--adaptive')
const out = root + 'output/playwright/' + (adaptive ? 'live-adaptive/' : 'live-playback/')
await mkdir(out, { recursive: true })
const args = ['scripts/fixtures/live_server.py']
if (adaptive) args.push('--adaptive')
const server = spawn(root + '.venv/bin/python', args, { cwd: root, stdio: ['ignore', 'pipe', 'inherit'] })
const lines = createInterface({ input: server.stdout })
let browser
const results = []
try {
  const [ready] = await Promise.race([
    once(lines, 'line'),
    once(server, 'exit').then(() => { throw new Error('Fixture exited before startup') }),
  ])
  const url = 'http://127.0.0.1:' + JSON.parse(ready).port
  for (let i = 0; i < 100; i++) {
    if (await fetch(url + '/api/health').then(r => r.ok).catch(() => false)) break
    await new Promise(resolve => setTimeout(resolve, 100))
  }
  browser = await chromium.launch({ args: ['--autoplay-policy=no-user-gesture-required'] })
  const stats = async () => (await fetch(url + '/api/fixture-live-stats')).json()
  const errors = []
  async function watch(width) {
    const page = await browser.newPage({ viewport: { width, height: 850 } })
    page.on('pageerror', error => errors.push(error.message))
    const row = { width, sessions: 0, manifests: 0, segments: 0, failures: [] }
    page.on('response', r => {
      const path = new URL(r.url()).pathname
      if (path === '/api/live/sessions' && r.status() === 201) row.sessions++
      if (path.startsWith('/api/live/') && r.status() >= 400) row.failures.push([path.split('/').pop(), r.status()])
      if (path.includes('/sessions/') && r.status() === 200) {
        const mime = r.headers()['content-type'] || ''
        if (mime.includes('mpegurl')) row.manifests++
        if (mime.includes('mp2t')) row.segments++
      }
    })
    results.push(row)
    const started = Date.now()
    await page.goto(url + '/live')
    await waitForVideo(page, '测试一台')
    row.firstFrameMs = Date.now() - started
    await page.screenshot({ path: out + width + '.png' })
    return { page, row }
  }
  async function waitForVideo(page, name) {
    try {
      await page.waitForFunction(channel => {
        const video = document.querySelector('video')
        return document.querySelector('.live-heading strong')?.textContent === channel &&
          !!document.querySelector('.live-on') && !video.paused && video.videoWidth >= 640 &&
          video.videoHeight >= 360 && video.getVideoPlaybackQuality().totalVideoFrames > 1
      }, name, { timeout: 18000 })
    } catch (err) {
      console.error(await page.locator('body').innerText(), results, errors)
      throw err
    }
  }
  const desktop = await watch(1440)
  const phone = await watch(390)
  if (adaptive) {
    for (const { page, row } of [desktop, phone]) {
      await page.waitForFunction(() => document.querySelector('video')?.videoHeight === 1080, null, { timeout: 20000 })
      row.autoHeight = await page.locator('video').evaluate(video => video.videoHeight)
      assert.equal(row.sessions, 1)
    }
    await phone.page.getByRole('button', { name: '画质与线路' }).click()
    await phone.page.locator('#live-quality').selectOption('smooth')
    await waitForVideo(phone.page, '测试一台')
    assert.equal(phone.row.sessions, 2)
    // Throttle one browser connection between the two declared bitrates.
    // The other device and the upstream server still have full bandwidth.
    const cdp = await desktop.page.context().newCDPSession(desktop.page)
    await cdp.send('Network.enable')
    const throttle = downloadThroughput => cdp.send('Network.emulateNetworkConditions', {
      offline: false, latency: 0, downloadThroughput, uploadThroughput: -1,
    })
    async function measuredHeight(height) {
      await desktop.page.waitForFunction(expected => {
        const video = document.querySelector('video')
        return video?.videoHeight === expected && !video.paused && !!document.querySelector('.live-on')
      }, height, { timeout: 25000 })
      assert.equal(desktop.row.sessions, 1)
      return desktop.page.locator('video').evaluate(video => video.videoHeight)
    }
    await throttle(310000)
    desktop.row.throttledHeight = await measuredHeight(360)
    await throttle(-1)
    desktop.row.recoveredHeight = await measuredHeight(1080)
    await cdp.detach()
  }
  assert.equal((await stats()).sessions, 2)
  const initial = await phone.page.locator('video').evaluate(video => video.currentTime)
  const start = Date.now()
  await desktop.page.locator('.live-row').filter({ hasText: '测试二台' }).click()
  await waitForVideo(desktop.page, '测试二台')
  desktop.row.failoverMs = Date.now() - start
  assert.equal(desktop.row.sessions, 3)
  assert.ok(desktop.row.failures.some(([type, status]) => type === 'media' && status === 502))
  await desktop.page.getByRole('button', { name: '停止播放' }).click()
  await phone.page.waitForFunction(t => document.querySelector('video').currentTime > t + 10, initial, { timeout: 18000 })
  assert.equal((await stats()).sessions, 1)
  assert.ok(phone.row.manifests >= 5 && phone.row.segments >= 10)
  phone.row.video = await phone.page.locator('video').evaluate(v => ({
    width: v.videoWidth, height: v.videoHeight, seconds: v.currentTime,
    frames: v.getVideoPlaybackQuality().totalVideoFrames, dropped: v.getVideoPlaybackQuality().droppedVideoFrames,
  }))
  assert.equal(phone.row.video.height, 360)
  await phone.page.getByRole('button', { name: '停止播放' }).click()
  await phone.page.waitForTimeout(500)
  const final = await stats()
  assert.equal(final.sessions, 0)
  assert.equal(final.resources, 0)
  assert.deepEqual(errors, [])
  const report = JSON.stringify({ results, final }, null, 2)
  console.log(report)
  await writeFile(out + 'report.json', report)
} finally {
  await browser?.close()
  if (server.exitCode === null && server.signalCode === null) {
    const closed = once(server, 'exit')
    server.kill('SIGTERM')
    await closed
  }
  lines.close()
}
