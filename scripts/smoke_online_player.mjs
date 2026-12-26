// Formal online gateway + OnlinePlayerModal, temporary DB and generated media only.
// Run under the repository's bounded validation wrapper. No production service is used.
import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from '../docs/node_modules/playwright/index.mjs'
import { backendChildren as childPids, buildOnlinePreview, delay, freePort, killOwned, mediaHashes, readPlayer,
  sha256, stopOwned, stopped, waitForFixtureIdle, waitUntil } from './online_fixture/browser.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const argv = process.argv.slice(2)
let selectedCase = 'all', demo = false
for (let index = 0; index < argv.length; index++) {
  const value = argv[index]
  if (value === '--demo') demo = true
  else if (value === '--case') selectedCase = argv[++index]
  else if (value.startsWith('--case=')) selectedCase = value.slice(7)
  else if (value === '--help') {
    console.log('Usage: node scripts/smoke_online_player.mjs [--demo] [--case matrix|lifecycle|failures|network-retries|all]')
    process.exit(0)
  } else throw new Error(`Unknown argument: ${value}`)
}
assert.ok(['matrix', 'lifecycle', 'failures', 'network-retries', 'all'].includes(selectedCase), 'Invalid --case')
const work = await mkdtemp(path.join(os.tmpdir(), 'jzmedia-online-player-'))
const output = path.join(root, 'output/playwright/online-player')
const dist = path.join(work, 'dist')
const report = { generatedAt: new Date().toISOString(), case: selectedCase,
  demo,
  scope: 'Formal online gateway and OnlinePlayerModal with synthetic media and a temporary database. Desktop Chromium viewport/touch emulation; no real phone/TV, public source or human audio acceptance.',
  fingerprints: {}, checks: [], errors: [], unexpectedRequests: [], unexpectedResponses: [],
  expectedFailures: { responses: [], console: [] }, abortedRequests: [], backendChildrenChecks: [],
  nativeHls: { advertised: null, verified: false, reason: 'not checked' }, cleanup: {} }
let backend = null, generator = null, browser = null, backendLog = '', failure = null
let base = '', stopping = false, phase = { name: 'setup', expectedHttp: false }
const contexts = new Set()
function passed(check) { report.checks.push(check); console.log(`PASS online player ${check.case}`) }

function interrupted() {
  stopping = true
  killOwned(generator, 'SIGTERM')
  if (!demo) {
    killOwned(backend, 'SIGTERM')
    void browser?.close().catch(() => {})
  }
}
process.on('SIGINT', interrupted)
process.on('SIGTERM', interrupted)
function checkStop() { if (stopping) throw new Error('Validation interrupted') }

function until(predicate, message, timeout = 12000) {
  return waitUntil(predicate, message, { timeout, checkStop })
}
async function metrics() {
  const response = await fetch(`${base}/api/fixture/metrics`, { signal: AbortSignal.timeout(2000) })
  assert.equal(response.status, 200)
  const value = await response.json()
  report.lastMetrics = value
  return value
}
function idle(message) {
  return waitForFixtureIdle(metrics, 'player', { message, checkStop })
}
async function scenario(page, plan) {
  const response = await page.evaluate(async plan => {
    const response = await fetch('/api/fixture/scenario', { method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Api-Token': localStorage.getItem('jzmedia.token') || '' },
      body: JSON.stringify(plan) })
    return { status: response.status, body: await response.json() }
  }, plan)
  assert.equal(response.status, 200, JSON.stringify(response))
}
async function backendChildren(label) {
  const children = await childPids(backend)
  report.backendChildrenChecks.push({ label, children })
  assert.deepEqual(children, [], 'The serving gateway must never start FFmpeg or any media-processing child')
}
async function runGenerator() {
  let log = ''
  generator = spawn(path.join(root, '.venv/bin/python'), ['-m', 'scripts.online_fixture.player', '--root', work, '--generate-media'],
    { cwd: root, env: { ...process.env, PYTHONUNBUFFERED: '1' }, detached: true, stdio: ['ignore', 'pipe', 'pipe'] })
  generator.stdout.on('data', data => { log = (log + data.toString()).slice(-10000) })
  generator.stderr.on('data', data => { log = (log + data.toString()).slice(-10000) })
  const code = await new Promise((resolve, reject) => { generator.once('error', reject); generator.once('exit', resolve) })
  assert.equal(code, 0, `Synthetic generation failed: ${log}`)
  if (!demo && ['all', 'matrix'].includes(selectedCase)) {
    // Keep the movie single-rendition. Add a second, visibly distinct real
    // video size to the episode before snapshotting the read-only origin.
    const folder = path.join(work, 'media', 'ep-2', 'hls')
    const binary = execFileSync(path.join(root, '.venv/bin/python'), ['-c',
      'from scripts.preview_onboarding import installed_binary; print(installed_binary("ffmpeg"))'], { cwd: root, encoding: 'utf8' }).trim()
    execFileSync(binary, ['-loglevel', 'error', '-nostdin', '-i', '../movie.mp4', '-vf', 'scale=1440:810',
      '-c:v', 'libx264', '-threads', '1', '-preset', 'ultrafast', '-crf', '30', '-g', '24', '-sc_threshold', '0',
      '-c:a', 'copy', '-f', 'hls', '-hls_time', '4', '-hls_playlist_type', 'vod', '-hls_segment_type', 'fmp4',
      '-hls_fmp4_init_filename', 'hi-init.mp4', '-hls_segment_filename', 'hi-%03d.m4s', 'hi.m3u8'],
    { cwd: folder, timeout: 30000 })
    await writeFile(path.join(folder, 'master.m3u8'),
      '#EXT-X-STREAM-INF:BANDWIDTH=3600000,RESOLUTION=1440x810,FRAME-RATE=12,CODECS="avc1.42c020,mp4a.40.2"\nhi.m3u8\n',
      { flag: 'a' })
  }
  report.mediaHashesBefore = await mediaHashes(path.join(work, 'media'))
}
function buildFixture() {
  return buildOnlinePreview({ root, work, dist, kind: 'player' })
}
async function startBackend() {
  const port = await freePort()
  base = `http://127.0.0.1:${port}`
  backend = spawn(path.join(root, '.venv/bin/python'), ['-m', 'scripts.online_fixture.player', '--root', work,
    '--port', String(port), '--static-dir', dist],
  { cwd: root, env: { ...process.env, PYTHONUNBUFFERED: '1' }, detached: true, stdio: ['ignore', 'pipe', 'pipe'] })
  backend.stdout.on('data', data => { backendLog = (backendLog + data.toString()).slice(-16000) })
  backend.stderr.on('data', data => { backendLog = (backendLog + data.toString()).slice(-16000) })
  await until(async () => {
    if (stopped(backend)) throw new Error(`Fixture backend exited: ${backendLog}`)
    return (await fetch(`${base}/api/fixture/health`, { signal: AbortSignal.timeout(1000) })).ok
  }, `Fixture backend must become ready: ${backendLog}`, 20000)
  await backendChildren('after-start-no-media-generation')
}
function trackPage(page) {
  page.setDefaultTimeout(20000)
  page.on('pageerror', error => report.errors.push({ phase: phase.name, type: 'pageerror', message: String(error) }))
  page.on('console', message => {
    const text = message.text()
    if (message.type() === 'error') {
      const item = { phase: phase.name, message: text }
      if (phase.expectedHttp && /Failed to load resource|MEDIA_ERR|DEMUXER_ERROR|PIPELINE_ERROR/i.test(text)) report.expectedFailures.console.push(item)
      else report.errors.push({ ...item, type: 'console' })
    } else if (/\[Vue warn\].*(Unhandled error|Failed to resolve|Missing required|Invalid prop)/i.test(text)) {
      report.errors.push({ phase: phase.name, type: 'vue-runtime', message: text })
    }
  })
  page.on('response', response => {
    if (response.status() < 400) return
    const item = { phase: phase.name, path: new URL(response.url()).pathname, status: response.status() }
    if (phase.expectedHttp) report.expectedFailures.responses.push(item)
    else report.unexpectedResponses.push(item)
  })
  page.on('requestfailed', request => {
    const item = { phase: phase.name, path: new URL(request.url()).pathname, reason: request.failure()?.errorText || '' }
    if (/ABORTED|CANCELED|CANCELLED/i.test(item.reason)) report.abortedRequests.push(item)
    else if (!phase.expectedHttp) report.errors.push({ ...item, type: 'requestfailed' })
  })
}
async function newPage(width = 1440, { init, hasTouch = width <= 700 } = {}) {
  const context = await browser.newContext({ viewport: { width, height: width > 700 ? 1040 : 844 },
    hasTouch, serviceWorkers: 'block' })
  contexts.add(context)
  await context.route('**/*', route => {
    const url = new URL(route.request().url())
    if (!['data:', 'blob:'].includes(url.protocol) && url.origin !== base) {
      report.unexpectedRequests.push({ phase: phase.name, reason: 'foreign-origin', url: url.href })
      return route.abort()
    }
    if (/^\/api\/(stream|cast)(?:\/|$)/.test(url.pathname)) {
      report.unexpectedRequests.push({ phase: phase.name, reason: 'local-playback-api', path: url.pathname })
      return route.abort()
    }
    return route.continue()
  })
  if (init) await context.addInitScript(init)
  const page = await context.newPage()
  trackPage(page)
  await page.goto(base)
  await page.waitForFunction(() => window.__jzOnlineFixture?.snapshot().ready)
  return { context, page }
}
async function closeContext(context) {
  await context.close()
  contexts.delete(context)
}
async function snapshot(page) { return page.evaluate(() => window.__jzOnlinePlayer?.snapshot() || null) }
async function loaded(page) {
  try {
    await page.waitForFunction(() => {
      const video = document.querySelector('video'), state = window.__jzOnlinePlayer?.snapshot()
      return state?.firstFrame && !state.booting && video?.readyState >= 2 && video.videoWidth > 0
        && video.getVideoPlaybackQuality?.().totalVideoFrames > 0
    })
  } catch (error) {
    report.playerFailure = { state: await snapshot(page).catch(() => null),
      media: await readPlayer(page).catch(() => null), metrics: await metrics().catch(() => null) }
    await page.screenshot({ path: path.join(output, `${selectedCase}-failed-player.png`) }).catch(() => {})
    throw error
  }
  const value = await readPlayer(page)
  assert.equal(value.error, null)
  return value
}
async function advancing(page, minimum = .4) {
  await loaded(page)
  await page.waitForFunction(value => document.querySelector('video')?.currentTime > value, minimum)
  const before = await readPlayer(page)
  await page.waitForFunction(value => {
    const video = document.querySelector('video')
    return video && !video.paused && video.currentTime > value + .35
  }, before.time)
  const after = await readPlayer(page)
  assert.ok(after.frames > before.frames && after.time > before.time, 'Decoded frames and actual media clock must advance')
  return { before, after }
}
async function open(page, key) {
  const started = performance.now()
  await page.locator(`[data-online-item="${key}"]`).click()
  await page.getByRole('dialog').waitFor()
  await loaded(page)
  return Math.round(performance.now() - started)
}
async function pause(page) {
  if (!(await readPlayer(page)).paused) await page.getByRole('dialog').getByRole('button', { name: '暂停', exact: true }).click()
  await page.waitForFunction(() => document.querySelector('video')?.paused === true)
  return readPlayer(page)
}
async function closePlayer(page, { keyboard = false, focusKey = null } = {}) {
  if (keyboard) await page.keyboard.press('Escape')
  else await page.getByRole('dialog').getByRole('button', { name: '关闭播放器', exact: true }).click()
  await page.getByRole('dialog').waitFor({ state: 'hidden' })
  assert.equal(await page.locator('video').count(), 0, 'Closed player detaches its video element')
  assert.equal(await page.evaluate(() => window.__jzOnlinePlayer || null), null)
  if (focusKey) await page.waitForFunction(key => document.activeElement?.dataset.onlineItem === key, focusKey)
  return idle()
}
async function layout(page, width) {
  const state = await page.evaluate(() => ({ overflow: document.documentElement.scrollWidth > innerWidth + 1,
    buttons: [...document.querySelectorAll('button')].filter(button => {
      const rect = button.getBoundingClientRect()
      return rect.width && rect.height && getComputedStyle(button).visibility !== 'hidden'
        && !button.closest('[inert]') && button.getAttribute('aria-hidden') !== 'true'
    }).map(button => { const rect = button.getBoundingClientRect(); return {
      label: button.getAttribute('aria-label') || button.textContent.trim(), width: rect.width, height: rect.height } }) }))
  assert.equal(state.overflow, false, `${width}px has no horizontal overflow`)
  if (width <= 700) assert.deepEqual(state.buttons.filter(button => button.width < 43.5 || button.height < 43.5), [],
    'Every visible phone control retains a 44px touch target')
  return state
}
async function fullscreenLayout(page, label) {
  await page.waitForFunction(() => {
    const stage = document.querySelector('.online-player-stage')
    return getComputedStyle(document.querySelector('.online-player-controls')).opacity
      === (stage.classList.contains('controls-hidden') ? '0' : '1')
  })
  await page.screenshot({ path: path.join(output, `player-fullscreen-${label}.png`) })
  const geometry = await page.evaluate(() => {
    const rect = selector => {
      const value = document.querySelector(selector).getBoundingClientRect()
      return { x: value.x, y: value.y, width: value.width, height: value.height, bottom: value.bottom }
    }
    return { stage: rect('.online-player-stage'), picture: rect('.online-player-picture'),
      video: rect('.online-player-video'), controls: rect('.online-player-controls'),
      hidden: document.querySelector('.online-player-stage').classList.contains('controls-hidden') }
  })
  for (const name of ['picture', 'video']) for (const axis of ['x', 'y', 'width', 'height']) {
    assert.ok(Math.abs(geometry[name][axis] - geometry.stage[axis]) < 1,
      `Fullscreen ${name} ${axis} spans the stage; controls must not reserve picture space (${label})`)
  }
  assert.ok(Math.abs(geometry.controls.bottom - geometry.stage.bottom) < 1,
    'Fullscreen controls overlay the bottom of the stage')
  return geometry
}
async function matrix() {
  for (const width of [1440, 390]) for (const transport of ['mp4', 'hls']) {
    phase = { name: `matrix-${width}-${transport}`, expectedHttp: false }
    const { context, page } = await newPage(width)
    try {
      const key = `movie-${transport}`
      await layout(page, width)
      const firstFrameMs = await open(page, key)
      const progress = await advancing(page)
      const initial = await snapshot(page)
      assert.equal(initial.transport, transport)
      assert.equal(initial.processing, 'passthrough')
      assert.equal(initial.engine, transport === 'mp4' ? 'mp4' : 'hls')
      const paused = await pause(page)
      await delay(300)
      assert.ok(Math.abs((await readPlayer(page)).time - paused.time) < .2, 'Pause stops the actual clock')
      await page.getByRole('button', { name: '快进 10 秒', exact: true }).click()
      await page.waitForFunction(time => document.querySelector('video')?.currentTime >= time + 9.4, paused.time)
      const seek = await readPlayer(page)
      const speed = page.getByRole('button', { name: /^播放速度 .* 倍$/ })
      await speed.click()
      await page.getByRole('button', { name: /^1\.5\s*×$/ }).click()
      await page.waitForFunction(() => document.querySelector('video')?.playbackRate === 1.5)
      await page.keyboard.press('Escape')
      await page.waitForFunction(() => document.activeElement?.getAttribute('aria-label')?.startsWith('播放速度'))
      await page.getByRole('button', { name: '音量调节', exact: true }).click()
      await page.getByRole('button', { name: '静音', exact: true }).click()
      await page.waitForFunction(() => document.querySelector('video')?.muted === true)
      await page.keyboard.press('Escape')
      await page.waitForFunction(() => document.activeElement?.getAttribute('aria-label') === '音量调节')
      await page.getByRole('button', { name: '全屏', exact: true }).click()
      await page.waitForFunction(() => !!document.fullscreenElement)
      await page.getByRole('button', { name: '画质与线路' }).click()
      const panel = page.getByRole('dialog', { name: '画质与线路' })
      await panel.getByText(/当前线路只有一档/).waitFor()
      assert.equal(await panel.locator('select').count(), 0)
      assert.match(await panel.innerText(), /480 × 270/)
      if (transport === 'hls') {
        await panel.getByText('媒体码率（分片估算）').waitFor()
        assert.notEqual(await panel.getByText(/^[0-9.]+ [kM]bps$/).innerText(), '900 kbps')
        await panel.getByText('H.264').waitFor()
      } else {
        await panel.getByText('媒体码率（文件估算）').waitFor()
        await panel.getByText(/^[0-9.]+ [kM]bps$/).waitFor()
      }
      await page.keyboard.press('Escape')
      await panel.waitFor({ state: 'hidden' })
      await page.waitForFunction(() => document.activeElement?.getAttribute('aria-label') === '画质与线路')
      await layout(page, width)
      const fullscreen = [await fullscreenLayout(page, `${width}-${transport}`)]
      if (width <= 700) {
        await page.getByRole('button', { name: '退出全屏', exact: true }).click()
        await page.waitForFunction(() => !document.fullscreenElement)
        await page.setViewportSize({ width: 844, height: 390 })
        await page.getByRole('button', { name: '全屏', exact: true }).click()
        await page.waitForFunction(() => !!document.fullscreenElement)
        await layout(page, 844)
        fullscreen.push(await fullscreenLayout(page, `${width}-landscape-${transport}`))
      }
      await page.getByRole('button', { name: '退出全屏', exact: true }).click()
      await page.waitForFunction(() => !document.fullscreenElement)
      if (width <= 700) await page.setViewportSize({ width, height: 844 })
      await page.getByRole('dialog').getByRole('button', { name: '播放', exact: true }).click()
      await advancing(page, seek.time)
      const savedAt = (await pause(page)).time
      await layout(page, width)
      await page.screenshot({ path: path.join(output, `player-${width}-${transport}.png`) })
      const release = await closePlayer(page, { focusKey: key })
      await open(page, key)
      await page.waitForFunction(value => document.querySelector('video')?.currentTime >= value - .7, savedAt)
      const resumed = await readPlayer(page)
      assert.ok(resumed.time >= savedAt - .7, 'Reopening resumes this identity on its original timeline')
      await closePlayer(page, { keyboard: true, focusKey: key })
      await backendChildren(phase.name)
      passed({ case: phase.name, firstFrameMs, progress, initial, paused, seek, savedAt, resumed, fullscreen,
        releaseMs: release.releaseMs, passed: ['decoded frames', 'clock', 'pause', 'absolute seek', 'rate', 'mute',
          'fullscreen', 'menu/focus', 'close release', 'resume', 'Escape', 'layout'] })
    } finally { await closeContext(context) }
  }
  for (const width of [1440, 390]) {
    phase = { name: 'matrix-hls-quality-' + width, expectedHttp: false }
    const { page, context } = await newPage(width)
    try {
      const key = 'episode-2'
      const trigger = page.getByRole('button', { name: '画质与线路' })
      const panel = page.getByRole('dialog', { name: '画质与线路' })
      const preference = panel.locator('#online-quality')
      await open(page, key)
      await trigger.click()
      assert.equal(await preference.inputValue(), 'auto')
      await preference.selectOption('highest')
      await page.keyboard.press('Escape')
      await closePlayer(page)
      for (const [quality, resolution, next] of [['highest', '1440 × 810', 'smooth'], ['smooth', '480 × 270', 'hd'],
        ['hd', '1440 × 810', 'auto']]) {
        await open(page, key)
        await trigger.click()
        assert.equal(await preference.inputValue(), quality)
        await panel.getByText(resolution).waitFor()
        await panel.getByText('2 档').waitFor()
        await layout(page, width)
        if (quality === 'highest') {
          await panel.getByText('媒体码率（分片估算）').waitFor()
          assert.notEqual(await panel.getByText(/^[0-9.]+ [kM]bps$/).innerText(), '3.60 Mbps')
          await panel.getByText('H.264').waitFor()
          await page.screenshot({ path: path.join(output, `quality-${width}.png`) })
        }
        await preference.selectOption(next)
        await page.keyboard.press('Escape')
        await closePlayer(page)
      }
      passed({ case: phase.name, checks: ['HLS preference persistence', 'real decoded 270p and 810p variants'] })
    } finally { await closeContext(context) }
  }
  phase = { name: 'matrix-320-short', expectedHttp: false }
  const narrow = await newPage(320)
  try {
    const firstFrameMs = await open(narrow.page, 'movie-mp4')
    const progress = await advancing(narrow.page)
    await pause(narrow.page)
    const geometry = await layout(narrow.page, 320)
    await narrow.page.screenshot({ path: path.join(output, 'player-320-mp4.png') })
    await closePlayer(narrow.page)
    passed({ case: phase.name, firstFrameMs, progress, geometry })
  } finally { await closeContext(narrow.context) }
  phase = { name: 'matrix-fullscreen-controls', expectedHttp: false }
  const touch = await newPage(390)
  try {
    await open(touch.page, 'movie-mp4')
    const playerDialog = touch.page.getByRole('dialog')
    await touch.page.setViewportSize({ width: 844, height: 390 })
    await playerDialog.getByRole('button', { name: '全屏', exact: true }).tap()
    await touch.page.waitForFunction(() => !!document.fullscreenElement)
    const visible = await fullscreenLayout(touch.page, 'controls-visible')
    await touch.page.waitForFunction(() => !window.__jzOnlinePlayer.snapshot().controlsVisible)
    const hidden = await fullscreenLayout(touch.page, 'controls-hidden')
    assert.equal(hidden.hidden, true)
    assert.deepEqual(hidden.picture, visible.picture, 'Auto-hiding controls never moves or resizes the video')
    const before = await readPlayer(touch.page)
    await touch.page.touchscreen.tap(422, 195)
    await touch.page.waitForFunction(() => window.__jzOnlinePlayer.snapshot().controlsVisible)
    assert.equal((await readPlayer(touch.page)).paused, before.paused, 'First tap reveals controls without pausing')
    const revealed = await fullscreenLayout(touch.page, 'controls-revealed')
    assert.deepEqual(revealed.picture, visible.picture, 'Revealing controls keeps the full-screen picture centered')
    await touch.page.touchscreen.tap(160, 115)
    await touch.page.waitForFunction(() => !window.__jzOnlinePlayer.snapshot().controlsVisible, null, { timeout: 1000 })
    assert.equal((await readPlayer(touch.page)).paused, false, 'A second blank tap hides the controls without pausing')
    await touch.page.touchscreen.tap(422, 195)
    await playerDialog.getByRole('button', { name: '暂停播放', exact: true }).tap()
    await touch.page.waitForFunction(() => document.querySelector('video').paused && window.__jzOnlinePlayer.snapshot().paused)
    await touch.page.touchscreen.tap(160, 115)
    await touch.page.waitForFunction(() => !window.__jzOnlinePlayer.snapshot().controlsVisible, null, { timeout: 1000 })
    assert.equal((await readPlayer(touch.page)).paused, true, 'Blank taps may hide controls while the media stays paused')
    await playerDialog.getByRole('button', { name: '继续播放', exact: true }).tap()
    await touch.page.waitForFunction(() => !document.querySelector('video').paused)
    await touch.page.getByRole('button', { name: /^播放速度/ }).tap()
    await touch.page.getByRole('region', { name: '播放速度', exact: true }).waitFor()
    await touch.page.touchscreen.tap(160, 115)
    await touch.page.getByRole('region', { name: '播放速度', exact: true }).waitFor({ state: 'hidden' })
    assert.equal((await snapshot(touch.page)).controlsVisible, true, 'Outside taps close the menu first')
    assert.equal((await readPlayer(touch.page)).paused, false)
    await touch.page.touchscreen.tap(160, 115)
    await touch.page.touchscreen.tap(160, 115)
    await touch.page.waitForFunction(() => !document.fullscreenElement)
    await touch.page.setViewportSize({ width: 390, height: 844 })
    await touch.page.locator('video').tap({ position: { x: 40, y: 55 } })
    await touch.page.waitForFunction(() => !window.__jzOnlinePlayer.snapshot().controlsVisible, null, { timeout: 1000 })
    assert.equal(await touch.page.locator('.online-player-controls').getAttribute('aria-hidden'), 'false',
      'Touching the picture in window mode keeps the docked seekbar available')
    await closePlayer(touch.page)
    passed({ case: phase.name, visible, hidden, revealed, touchVisibility: true, centerPlayPause: true,
      menuDismissal: true, pausedManualHide: true, touchDoubleTap: true })
  } finally { await closeContext(touch.context) }
  phase = { name: 'native-hls-capability', expectedHttp: false }
  const capability = await newPage()
  const native = await capability.page.evaluate(() => !!document.createElement('video').canPlayType('application/vnd.apple.mpegurl'))
  await closeContext(capability.context)
  report.nativeHls.advertised = native
  if (!native) report.nativeHls.reason = 'Installed Chromium does not advertise native HLS; no native success is simulated.'
  else {
    const nativePage = await newPage(1440, { init: () => {
      Object.defineProperty(window, 'MediaSource', { configurable: true, value: undefined })
      Object.defineProperty(window, 'ManagedMediaSource', { configurable: true, value: undefined })
    Object.defineProperty(window, 'WebKitMediaSource', { configurable: true, value: undefined })
    } })
    try {
      await open(nativePage.page, 'movie-hls')
      await advancing(nativePage.page)
      assert.equal((await snapshot(nativePage.page)).engine, 'native-hls')
      report.nativeHls = { advertised: true, verified: true, reason: 'Real native HLS decoded frames with MSE disabled.' }
      await closePlayer(nativePage.page)
    } finally { await closeContext(nativePage.context) }
  }
}
async function lifecycle() {
  phase = { name: 'lifecycle-identities', expectedHttp: false }
  const { context, page } = await newPage()
  try {
    await open(page, 'movie-mp4')
    await advancing(page)
    const old = await snapshot(page)
    await page.evaluate(() => window.__jzOnlineFixture.select('episode-2'))
    await loaded(page)
    const changed = await advancing(page)
    const next = await snapshot(page)
    assert.equal(next.identity.kind, 'episode')
    assert.notEqual(next.sessionId, old.sessionId)
    assert.ok(changed.after.time < 6, 'A different episode starts its own timeline')
    await until(async () => (await metrics()).registry.sessions === 1, 'Identity change releases the prior session')
    await closePlayer(page)
    passed({ case: phase.name, old, next, changed })

    for (const action of ['close', 'replace']) {
      phase = { name: `lifecycle-delayed-${action}`, expectedHttp: false }
      await scenario(page, { delay_ms: 600 })
      await page.locator('[data-online-item="movie-mp4"]').click()
      await until(async () => (await metrics()).pending_resolutions > 0, 'Delayed provider must actually be in flight')
      if (action === 'close') {
        await page.getByRole('button', { name: '关闭播放器', exact: true }).click()
        const release = await idle('Aborted POST must not leave an unreachable session after delayed resolution')
        passed({ case: phase.name, releaseMs: release.releaseMs, metrics: release.metrics.registry })
      } else {
        await page.evaluate(() => window.__jzOnlineFixture.select('episode-2'))
        await loaded(page)
        await until(async () => {
          const value = await metrics()
          return value.pending_resolutions === 0 && value.registry.sessions === 1
        }, 'Only the new identity may own a session after the delayed POST finishes')
        const current = await snapshot(page)
        assert.equal(current.identity.kind, 'episode')
        await closePlayer(page)
        passed({ case: phase.name, current })
      }
    }

    phase = { name: 'lifecycle-revoked-mp4-session-renewal', expectedHttp: true }
    await open(page, 'movie-mp4')
    await advancing(page)
    const beforePause = await pause(page)
    await page.getByRole('button', { name: '快进 10 秒', exact: true }).click()
    await page.waitForFunction(value => document.querySelector('video')?.currentTime >= value + 9.4, beforePause.time)
    const pausedBeforeExpiry = await readPlayer(page)
    const expired = await snapshot(page)
    const metricsBeforeExpiry = await metrics()
    assert.ok(expired.sessionId && pausedBeforeExpiry.paused && pausedBeforeExpiry.frames > 0)
    await scenario(page, { expire_sessions: true })
    await idle('The scenario must really revoke the formal MP4 session before the browser error notification')
    const notification = await page.locator('video').evaluate(video => {
      const previous = Object.getOwnPropertyDescriptor(video, 'error')
      try {
        Object.defineProperty(video, 'error', { configurable: true, get: () => ({ code: 2 }) })
        // A short MP4 may already be completely buffered. Only the browser's
        // notification is simulated; its HEAD diagnosis uses the real route.
        video.dispatchEvent(new Event('error'))
        return { simulatedBrowserNotification: true, code: 2 }
      } finally {
        if (previous) Object.defineProperty(video, 'error', previous)
        else delete video.error
      }
    })
    await page.waitForFunction(sid => {
      const current = window.__jzOnlinePlayer?.snapshot(), video = document.querySelector('video')
      return current?.sessionId && current.sessionId !== sid && !current.booting && video?.readyState >= 2 && video.paused
    }, expired.sessionId)
    const renewed = await snapshot(page)
    const retained = await readPlayer(page)
    assert.equal(retained.paused, true, 'Automatic online renewal preserves the pause state')
    assert.ok(Math.abs(retained.time - pausedBeforeExpiry.time) < .8, 'Automatic online renewal preserves the absolute media position')
    const metricsAfterRenewal = await metrics()
    assert.equal(metricsAfterRenewal.created_sessions.length - metricsBeforeExpiry.created_sessions.length, 1,
      'A revoked MP4 session is rebuilt only once')
    assert.ok(metricsAfterRenewal.api_calls.some(call => call.method === 'HEAD' && call.status === 404
      && call.path === `/api/online/sessions/${expired.sessionId}/media`), 'The real formal HEAD route must report the old session as missing')
    await page.getByRole('dialog').getByRole('button', { name: '播放', exact: true }).click()
    const decodedAfterRenewal = await advancing(page, retained.time)
    await closePlayer(page)
    const closedAfterRenewal = await metrics()
    assert.equal(closedAfterRenewal.created_sessions.length - metricsBeforeExpiry.created_sessions.length, 1,
      'Resumed decoding and close must not trigger another rebuild')
    passed({ case: phase.name, scope: 'Real gateway revocation plus simulated browser network-error notification; not a naturally observed public-source expiration.',
      notification, pausedBeforeExpiry, expired, renewed, retained, decodedAfterRenewal, rebuiltSessions: 1,
      closedRegistry: closedAfterRenewal.registry })

    phase = { name: 'lifecycle-synthetic-pagehide-pageshow', expectedHttp: false }
    await open(page, 'movie-mp4')
    await advancing(page)
    const before = await pause(page)
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })))
    await idle('Synthetic persisted pagehide must stop the current stream')
    const detached = await snapshot(page)
    assert.equal(detached.activeHls, false)
    assert.equal(detached.sessionId, null)
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })))
    await page.waitForFunction(() => {
      const state = window.__jzOnlinePlayer?.snapshot(), video = document.querySelector('video')
      return state?.sessionId && !state.booting && video?.readyState >= 2 && video.paused
    })
    const restored = await readPlayer(page)
    assert.ok(Math.abs(restored.time - before.time) < .8, 'Persisted restore preserves paused absolute position')
    await closePlayer(page)
    passed({ case: phase.name, synthetic: true, before, detached, restored })

    phase = { name: 'lifecycle-identity-change-while-away', expectedHttp: false }
    await open(page, 'movie-mp4')
    await pause(page)
    await page.getByRole('button', { name: '快进 10 秒', exact: true }).click()
    await page.waitForFunction(() => document.querySelector('video')?.currentTime > 9)
    const previousIdentity = await readPlayer(page)
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })))
    await idle('Pagehide must release the old identity before changing the paused page')
    await page.evaluate(() => window.__jzOnlineFixture.select('episode-1', 1.25))
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })))
    await loaded(page)
    const newIdentity = await readPlayer(page)
    assert.ok(newIdentity.time >= .75 && newIdentity.time < 5, 'A new identity uses its own 1.25s initial position')
    assert.ok(Math.abs(newIdentity.time - previousIdentity.time) > 5, 'The prior identity snapshot must not restore into the new item')
    assert.equal(await page.evaluate(() => window.__jzOnlineFixture.snapshot().activeKey), 'episode-1')
    await closePlayer(page)
    passed({ case: phase.name, synthetic: true, previousIdentity, newIdentity })

    phase = { name: 'lifecycle-real-navigation', expectedHttp: false }
    await open(page, 'movie-hls')
    await advancing(page)
    await page.goto('about:blank')
    const navigated = await idle('Actual document navigation must release the online session')
    passed({ case: phase.name, releaseMs: navigated.releaseMs })
  } finally {
    report.lifecycleLastState = await snapshot(page).catch(() => null)
    report.lifecycleLastMedia = await readPlayer(page).catch(() => null)
    await metrics().catch(() => {})
    await closeContext(context)
  }

  phase = { name: 'lifecycle-two-owners', expectedHttp: false }
  const first = await newPage(), second = await newPage()
  try {
    await open(first.page, 'movie-mp4')
    await advancing(first.page)
    const active = await snapshot(first.page)
    phase.expectedHttp = true
    const denied = await second.page.evaluate(async sid => {
      const media = await fetch(`/api/online/sessions/${sid}/media`, { method: 'HEAD' })
      const closed = await fetch(`/api/online/sessions/${sid}`, { method: 'DELETE',
        headers: { 'X-Api-Token': localStorage.getItem('jzmedia.token') || '' } })
      return { read: media.status, close: closed.status }
    }, active.sessionId)
    assert.deepEqual(denied, { read: 404, close: 404 })
    phase.expectedHttp = false
    await advancing(first.page)
    assert.equal((await metrics()).registry.sessions, 1)
    await closePlayer(first.page)
    passed({ case: phase.name, denied, onlyOneVideoDecoded: true })
  } finally { await closeContext(second.context); await closeContext(first.context) }
  await backendChildren('after-lifecycle')
}
async function failures() {
  for (const mode of ['provider_error', 'unsupported_mp4', 'bad_hls', 'missing_media']) {
    phase = { name: `failure-${mode}`, expectedHttp: true }
    const { context, page } = await newPage()
    try {
      const before = await metrics()
      await scenario(page, { next_mode: mode })
      await page.locator('[data-online-item="movie-mp4"]').click()
      await until(async () => await page.getByRole('alert').count() || (await snapshot(page))?.firstFrame,
        'A controlled source failure must settle to a retryable error or bounded online recovery', 45000)
      const failed = await snapshot(page)
      const alert = await page.getByRole('alert').count()
      if (alert) {
        assert.ok(await page.getByRole('button', { name: '重新加载', exact: true }).isVisible())
        await page.getByRole('button', { name: '重新加载', exact: true }).click()
        await loaded(page)
        await advancing(page)
      } else {
        assert.equal(mode, 'missing_media', 'Only a missing media response may recover online automatically')
        await advancing(page)
      }
      const after = await metrics()
      assert.ok(after.created_sessions.length - before.created_sessions.length <= 3,
        'Failure/retry must not create an unbounded number of sessions')
      await page.screenshot({ path: path.join(output, `failure-${mode}-recovered.png`) })
      await closePlayer(page)
      passed({ case: phase.name, settled: alert ? 'explicit error and retry' : 'bounded online recovery',
        failed, retried: true, created: after.created_sessions.length - before.created_sessions.length })
    } finally { await closeContext(context) }
  }
  phase = { name: 'failure-no-hls-capability', expectedHttp: true }
  const unsupported = await newPage(390, { init: () => {
    Object.defineProperty(window, 'MediaSource', { configurable: true, value: undefined })
    Object.defineProperty(window, 'ManagedMediaSource', { configurable: true, value: undefined })
    Object.defineProperty(window, 'WebKitMediaSource', { configurable: true, value: undefined })
    const original = HTMLMediaElement.prototype.canPlayType
    HTMLMediaElement.prototype.canPlayType = function(type) {
      return /mpegurl/i.test(type) ? '' : original.call(this, type)
    }
  } })
  try {
    await unsupported.page.locator('[data-online-item="movie-hls"]').click()
    await unsupported.page.getByRole('alert').waitFor()
    assert.match(await unsupported.page.getByRole('alert').innerText(), /无法播放|其他来源|其他设备/)
    assert.equal((await snapshot(unsupported.page)).activeHls, false)
    await closePlayer(unsupported.page)
    passed({ case: phase.name, simulatedCapabilityAbsence: true, nativeSuccessClaimed: false })
  } finally { await closeContext(unsupported.context) }

  phase = { name: 'failure-gesture-required', expectedHttp: false }
  const gesture = await newPage(390, { init: () => {
    const original = HTMLMediaElement.prototype.play
    window.__jzOnlineAllowPlayback = false
    HTMLMediaElement.prototype.play = function(...args) {
      if (!window.__jzOnlineAllowPlayback) { this.pause(); return Promise.reject(new DOMException('Synthetic autoplay denial', 'NotAllowedError')) }
      return original.apply(this, args)
    }
  } })
  try {
    await gesture.page.locator('[data-online-item="movie-mp4"]').click()
    await gesture.page.getByRole('dialog').getByRole('button', { name: '开始播放', exact: true }).waitFor()
    assert.equal((await readPlayer(gesture.page)).paused, true)
    await gesture.page.evaluate(() => { window.__jzOnlineAllowPlayback = true })
    await gesture.page.getByRole('dialog').getByRole('button', { name: '开始播放', exact: true }).click()
    await advancing(gesture.page)
    await closePlayer(gesture.page)
    passed({ case: phase.name, simulatedNotAllowedError: true, actualGesturePlaybackDecoded: true })
  } finally { await closeContext(gesture.context) }
  await backendChildren('after-failures')
}

async function networkRetries() {
  for (const mode of ['intermittent', 'continuous', 'delayed-first-byte']) {
    phase = { name: `network-retries-${mode}`, expectedHttp: mode !== 'delayed-first-byte' }
    const { context, page } = await newPage()
    const observed = { segments: [], attempts: new Map(), failures: [], recovered: [], delayed: [] }
    try {
      await context.route('**/api/online/sessions/*/resources/*', async route => {
        const resource = new URL(route.request().url()).pathname
        const index = observed.segments.indexOf(resource)
        if (index >= 0) {
          const attempt = (observed.attempts.get(resource) || 0) + 1
          observed.attempts.set(resource, attempt)
          const reject = mode === 'intermittent' && index >= 1 && index <= 8 && attempt === 1
            || mode === 'continuous' && index === 2
          if (reject) {
            observed.failures.push({ index, attempt, media: await readPlayer(page) })
            await route.fulfill({ status: 502, contentType: 'application/json',
              body: JSON.stringify({ code: 'network_request_failed', detail: 'Isolated temporary source failure' }) })
            return
          }
          if (mode === 'delayed-first-byte' && index === 0 && attempt === 1) {
            const started = performance.now()
            await delay(11500)
            observed.delayed.push({ index, attempt, delayMs: Math.round(performance.now() - started) })
          }
        }
        const response = await route.fetch()
        if ((response.headers()['content-type'] || '').includes('mpegurl')) {
          const body = await response.text()
          if (body.includes('#EXTINF:')) observed.segments = body.split('\n')
            .filter(line => line.startsWith('/api/online/sessions/'))
        }
        await route.fulfill({ response })
        if (index >= 0 && response.ok()) observed.recovered.push({ index,
          attempt: observed.attempts.get(resource), media: await readPlayer(page) })
      })
      const before = await metrics()
      await open(page, 'movie-hls-retries')
      assert.ok(observed.segments.length >= 10, 'Retry fixture has enough independent real media fragments')
      if (mode === 'intermittent') {
        await until(() => observed.recovered.filter(item => item.index >= 1 && item.index <= 8).length === 8,
          'Eight separate fragment failures must each recover through real HLS loading', 18000)
        assert.equal(observed.failures.length, 8)
        for (let index = 1; index <= 8; index++) {
          assert.equal(observed.attempts.get(observed.segments[index]), 2,
            `Fragment ${index} retries once and succeeds`)
        }
        const advancingFailures = observed.failures.filter(item => item.media.frames > 0)
        assert.ok(advancingFailures.length >= 6, 'Recovered network errors occur after actual decoded frames')
        assert.ok(advancingFailures.at(-1).media.time > advancingFailures[0].media.time + 1,
          'Actual playback advances between intermittent source failures')
        const state = await snapshot(page)
        assert.equal(state.activeHls, true, 'Recoverable failures never stop the HLS engine')
        assert.ok(state.sessionId && state.firstFrame)
        assert.equal(await page.getByRole('alert').count(), 0)
        await advancing(page, 2)
        const after = await metrics()
        assert.equal(after.created_sessions.length - before.created_sessions.length, 1,
          'Recovering fragment requests does not rebuild the online session')
      } else if (mode === 'continuous') {
        await page.getByRole('alert').waitFor()
        assert.match(await page.getByRole('alert').innerText(), /视频加载失败/)
        assert.ok(await page.getByRole('button', { name: '重新加载', exact: true }).isVisible())
        const state = await snapshot(page)
        assert.equal(state.activeHls, false)
        assert.equal(state.sessionId, null)
        assert.equal(observed.failures.length, 3, 'The failing fragment stops after the two configured retries')
        await delay(700)
        assert.equal(observed.failures.length, 3, 'Fatal failure never starts an unbounded retry loop')
        await idle('Fatal HLS error releases the actual online session and downloads')
      } else {
        assert.equal(observed.delayed.length, 1)
        assert.ok(observed.delayed[0].delayMs >= 11000, 'Real fragment headers arrive after the former 10s timeout')
        assert.equal(observed.attempts.get(observed.segments[0]), 1,
          'A progressing server-side fragment download is not aborted and restarted at 10s')
        await advancing(page)
        assert.equal(await page.getByRole('alert').count(), 0)
        assert.equal((await snapshot(page)).activeHls, true)
        assert.equal((await metrics()).created_sessions.length - before.created_sessions.length, 1)
      }
      const release = await closePlayer(page)
      assert.equal(release.metrics.media_cache.active, 0)
      assert.equal(release.metrics.media_cache.entries, 0)
      assert.equal(release.metrics.media_cache.bytes, 0)
      passed({ case: phase.name, fragmentCount: observed.segments.length,
        failures: observed.failures, recovered: observed.recovered, delayed: observed.delayed, releaseMs: release.releaseMs,
        registryAfterClose: release.metrics.registry, cacheAfterClose: release.metrics.media_cache })
    } finally { await closeContext(context) }
  }
  await backendChildren('after-network-retries')
}

try {
  await mkdir(output, { recursive: true })
  for (const file of [
    'scripts/smoke_online_player.mjs', 'scripts/fixtures/OnlinePlayerPreview.vue', 'scripts/online_fixture/player.py',
    'scripts/online_fixture/player_origin.py', 'frontend/src/components/OnlinePlayerModal.vue', 'frontend/src/onlinePlayback.js',
    'frontend/src/mediaQuality.js', 'frontend/src/components/PlaybackQualityStats.vue',
    'frontend/src/onlinePlayer.css', 'frontend/src/playbackLifecycle.js', 'app/online/gateway.py',
    'app/online/service.py', 'app/routers/online_playback.py', 'scripts/online_fixture/browser.mjs',
    'scripts/online_fixture/common.py', 'scripts/online_fixture/media.py'
  ]) {
    report.fingerprints[file] = sha256(await readFile(path.join(root, file)))
  }
  // Media generation, frontend build and browser checks run in this order.
  await runGenerator()
  checkStop()
  await buildFixture()
  checkStop()
  await startBackend()
  if (demo) {
    console.log(`在线播放器隔离预览：${base}/`)
    console.log('临时数据库与24秒合成样片；仅回环监听。Ctrl+C关闭并清理。')
    while (!stopping) await delay(200)
  } else {
    browser = await chromium.launch({ headless: true, handleSIGINT: false, handleSIGTERM: false,
      args: ['--no-proxy-server', '--renderer-process-limit=2', '--num-raster-threads=1',
        '--autoplay-policy=no-user-gesture-required'] })
    report.browser = { version: browser.version(), executable: chromium.executablePath() }
    if (selectedCase === 'all' || selectedCase === 'matrix') await matrix()
    if (selectedCase === 'all' || selectedCase === 'lifecycle') await lifecycle()
    if (selectedCase === 'all' || selectedCase === 'failures') await failures()
    if (selectedCase === 'all' || selectedCase === 'network-retries') await networkRetries()
    report.finalMetrics = (await idle()).metrics
    assert.ok(!report.finalMetrics.origin_calls.some(call => call.app_credentials), 'Application credentials never reach the source')
    assert.deepEqual(report.errors, [], 'No browser runtime, Vue or unexpected console errors')
    assert.deepEqual(report.unexpectedRequests, [], 'No foreign origin or local playback/cast API request')
    assert.deepEqual(report.unexpectedResponses, [], 'Clean scenarios have no unexpected HTTP errors')
    await backendChildren('completed-browser-checks')
    report.mediaHashesAfter = await mediaHashes(path.join(work, 'media'))
    assert.deepEqual(report.mediaHashesAfter, report.mediaHashesBefore, 'Serving and playback never modify generated media')
    console.log(`PASS online player ${selectedCase}: ${report.checks.length} scenarios`)
  }
} catch (error) {
  report.failedPhase = phase.name
  failure = error
} finally {
  for (const context of contexts) { try { await context.close() } catch { /* Browser may already be stopped. */ } }
  try { await browser?.close() } catch { /* Interrupt cleanup continues. */ }
  report.cleanup.browserClosed = true
  report.cleanup.generatorStopped = await stopOwned(generator)
  report.cleanup.backendStopped = await stopOwned(backend)
  await rm(work, { recursive: true, force: true })
  report.cleanup.temporaryRootRemoved = true
  report.backendLog = backendLog
  await mkdir(output, { recursive: true })
  if (failure) report.failure = { message: String(failure), stack: failure.stack || '' }
  const target = path.join(output, `${demo ? 'demo' : selectedCase}-${failure ? 'failure' : 'manifest'}.json`)
  await writeFile(target, JSON.stringify(report, null, 2) + '\n')
  if (selectedCase === 'all' && !demo) await writeFile(path.join(output, failure ? 'failure.json' : 'manifest.json'), JSON.stringify(report, null, 2) + '\n')
  console.log(`证据：${target}`)
  process.removeListener('SIGINT', interrupted)
  process.removeListener('SIGTERM', interrupted)
}
if (failure) throw failure
