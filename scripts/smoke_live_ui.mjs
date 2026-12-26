// node scripts/smoke_live_ui.mjs [--capture-docs]
// Normal smoke uses frontend/dist. Documentation captures build Vue in isolation.
// Both use a simulated API and media events, never real streams.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from '../docs/node_modules/playwright/index.mjs'
import { createFixture, fixtureFingerprint } from './fixtures/uiReviewData.mjs'

const captureDocs = process.argv.includes('--capture-docs')
const project = fileURLToPath(new URL('../', import.meta.url))
const work = captureDocs && await mkdtemp(path.join(tmpdir(), 'jzmedia-live-docs-'))
const dist = work ? path.join(work, 'dist') : path.join(project, 'frontend/dist')
const output = path.join(project, 'output/playwright/live-ui', captureDocs ? 'docs' : '')
const samples = {
  'settings-new': ['live-settings', '首次启用直播时的内置频道目录'],
  quality: ['live-quality', '画质与线路面板中的实际分辨率和可选线路'],
}
const captures = []
await mkdir(output, { recursive: true })
const root = 'http://live.test'
let browser

async function sourceHash() {
  const folder = path.join(project, 'frontend/src'), digest = createHash('sha256')
  const files = await readdir(folder, { recursive: true, withFileTypes: true })
  for (const file of files.filter(f => f.isFile()).map(f => path.join(f.parentPath, f.name)).sort()) {
    digest.update(path.relative(folder, file)).update(await readFile(file))
  }
  return digest.digest('hex')
}

async function exportDocs(source) {
  assert.equal(captures.length, 4)
  assert.equal(await sourceHash(), source, 'The frontend changed during capture')
  const assets = path.join(project, 'docs/assets')
  const manifestFile = path.join(assets, 'manifest.json')
  const manifest = JSON.parse(await readFile(manifestFile, 'utf8'))
  const version = (await readFile(path.join(project, 'version.properties'), 'utf8')).match(/^versionName=(.+)$/m)[1]
  const command = (bin, args) => execFileSync(bin, args, { cwd: project, encoding: 'utf8' }).trim()
  const commit = command('git', ['rev-parse', 'HEAD'])
  const fixture = createHash('sha256').update(await readFile(fileURLToPath(import.meta.url))).update(fixtureFingerprint).digest('hex')
  let ffmpeg = 'ffmpeg'
  try { execFileSync(ffmpeg, ['-version'], { stdio: 'ignore' }) } catch {
    ffmpeg = command('.venv/bin/python', ['-c', 'from scripts.preview_onboarding import installed_binary; print(installed_binary("ffmpeg"))'])
  }
  const entries = []
  for (const { png, file, viewport, scene, capture_mode } of captures) {
    const bytes = execFileSync(ffmpeg, ['-loglevel', 'error', '-i', png, '-quality', '86', '-f', 'webp', 'pipe:1'])
    await writeFile(path.join(assets, file), bytes)
    entries.push({ file, page: 'user-guide/watch-live.md', scene, viewport, capture_mode, app_version: version,
      verified_at: new Date().toISOString().slice(0, 10), source_commit: commit, source_state: '拍摄时的工作区源码',
      source_sha256: source, source_digest_scope: ['frontend/src/**/*'],
      source: '真实 Vue 界面，使用隔离的模拟 API、频道列表与播放事件，未连接电视台或真实媒体库。',
      recording_script: 'node scripts/smoke_live_ui.mjs --capture-docs',
      fixtures: 'scripts/smoke_live_ui.mjs + scripts/fixtures/uiReviewData.mjs', fixture_sha256: fixture,
      format: 'WebP q86', bytes: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex') })
    console.log('CAPTURE ' + file)
  }
  const replaced = new Set(entries.map(entry => entry.file))
  manifest.assets = [...manifest.assets.filter(entry => !replaced.has(entry.file)), ...entries]
  await writeFile(manifestFile, JSON.stringify(manifest, null, 2) + '\n')
}

async function check(width) {
  const fixture = createFixture(), errors = [], calls = []
  const page = await browser.newPage({
    viewport: { width, height: captureDocs || width > 700 ? 900 : 812 },
    deviceScaleFactor: captureDocs ? 2 : 1,
    userAgent: 'Mozilla/5.0 AppleWebKit/605.1.15 Version/17 Safari/605.1.15',
  })
  page.setDefaultTimeout(5000)
  page.on('pageerror', err => errors.push(err.message))
  const suzhou = '苏州 4K 影像长廊'
  const names = ['CCTV-1 综合', 'CCTV-13 新闻', '江苏卫视', '浙江卫视', suzhou, '模拟本地频道'.repeat(5),
    ...Array.from({ length: 17 }, (_, i) => '地方测试台 ' + (i + 2))]
  const channels = names.map((name, index) => ({
    id: ['cctv_1', 'cctv_13'][index] || 'ch_' + index, number: index + 1, name, group: ['央视', '央视', '卫视', '卫视'][index] || '地方台',
    aliases: index ? [] : ['中央一台'], favorite: false, last_played: 0,
    lines: [{ id: 'a', name: '演示线路一', height: 1080, available: true }, { id: 'b', name: '演示线路二', height: 720, available: true }],
  }))
  channels.find(row => row.name === suzhou).lines = [
    { id: 'a', name: '地方台精选 · 1', height: 720, available: true, media_kbps: 2850, fps: 25, codec: 'H.264' },
    { id: 'b', name: '地方台精选 · 2', height: 2160, available: true, media_kbps: 14650, fps: 50, codec: 'HEVC' },
  ]
  let mode = 'normal', serial = 0, phase = 'regular'
  const settings = { enabled: false, sources: [] }
  const linan = 'https://web.guangdianyun.tv/tv/2747?uin=3568'
  const pages = [{ name: '临安综合', url: linan, aliases: ['杭州临安综合'] },
    ...['杭州综合', '杭州西湖明珠', '杭州生活', '杭州影视', '杭州青少·体育'].map((name, i) => ({
      name, url: 'https://tv.hoolo.tv/' + ['', 'xhmz/', 'hzsh/', 'utv/', 'hzse/'][i],
    })),
    ...['苏州新闻综合', '苏州社会经济', '苏州文化生活', '苏州生活资讯'].map((name, i) => ({
      name, url: `https://www.csztv.com/zhibo${i + 1}.shtml`,
    }))]
  const defaults = pages.map((item, i) => ({ ...item, id: 'web_' + i, custom: false }))
  const restoredPage = { name: '备份官网', url: 'https://station.example.com/live', id: 'restored', custom: true }
  const restoredSource = { id: 'migrated', name: '备份订阅', kind: 'url', count: 2, enabled: false, pending_hosts: ['media.example.com'] }
  Object.assign(settings, { official_pages: [...defaults], pages_modified: false })
  // Popups start outside the opener's route handler. Never hit an external site.
  await page.context().route('**/*', route => route.request().url() === linan
    ? route.fulfill({ contentType: 'text/html', body: '<title>演示官网</title>' }) : route.abort())
  const network = { mode: 'inherit', profile_id: null, profiles: [{ id: 'test_proxy', name: '演示网络' }], effective: 'direct' }
  function listing(all) {
    const summary = { ready: 0, pending: 0, failed: 0 }
    const items = (settings.sources.length ? channels : []).map((row, index) => {
      const lines = row.lines.map(line => {
        const blocked = index === 3 && line.id === 'b' || index === channels.length - 2
        const state = phase === 'regular' ? (blocked ? 'failed' : 'ready') : phase
        summary[state]++
        return { ...line, state, available: state === 'ready', checked_at: 1760000000,
          reason: state === 'failed' ? '演示线路连接超时' : '' }
      }).filter(line => all || line.available)
      return { ...row, lines }
    }).filter(row => row.lines.length)
    return { enabled: settings.enabled, channels: items, summary, official_pages: settings.official_pages }
  }
  await page.addInitScript(() => {
    // Native HLS events only. Real decoding is covered separately.
    Object.defineProperties(HTMLVideoElement.prototype, {
      src: { get() { return this.dataset.media || '' }, set(value) { this.dataset.media = value } },
      videoWidth: { get() { return 1280 } },
      videoHeight: { get() { return 720 } },
      getVideoPlaybackQuality: { value: () => ({ totalVideoFrames: 125, droppedVideoFrames: 0 }) },
      paused: { get() { return this._stopped === true } },
      canPlayType: { value: () => 'probably' },
      play: { value() { this._stopped = false; this.dispatchEvent(new Event('playing')); return Promise.resolve() } },
      pause: { value() { this._stopped = true } },
      load: { value() {} },
    })
  })
  await page.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), key = url.pathname
    if (url.origin !== root) { errors.push(url.origin); return route.abort() }
    if (!key.startsWith('/api/')) {
      const file = ['/live', '/settings'].includes(key) ? 'index.html' : key.slice(1)
      return route.fulfill({ path: path.join(dist, file) })
    }
    const data = req.postDataJSON(), method = req.method()
    if (key === '/api/viewing/session') return route.fulfill({ json: { mode, enabled: mode === 'children', generation: 1, management_unlocked: false } })
    if (!key.startsWith('/api/live/')) return route.fulfill({ json: fixture.api(url, method, data) ?? {} })
    calls.push({ key, method, data: data?.password ? undefined : data })
    let result = settings
    if (key === '/api/live/channels') result = listing(url.searchParams.get('include_unavailable') === 'true')
    else if (key === '/api/live/settings') settings.enabled = data.enabled
    else if (key === '/api/live/network') {
      if (method === 'PATCH') Object.assign(network, data, { effective: data.mode === 'profile' ? 'proxy' : 'direct' })
      result = network
    } else if (key === '/api/live/network/compare') {
      result = { direct: { ok: false, ms: 6000, reason: '直连测试超时' }, proxy: { ok: true, ms: 51, reason: '读取分片成功' } }
    } else if (key.endsWith('/probe')) result = { started: true }
    else if (key === '/api/live/sources/domestic') {
      settings.enabled = true
      settings.sources.push({ id: 's0', kind: 'builtin', directory: 'domestic', name: '精选测试目录', updated_at: 1760000000,
        count: 2, summary: { ready: 1, pending: 0, failed: 1 }, enabled: true, pending_hosts: [] })
    }
    else if (key === '/api/live/sources/regional') {
      settings.enabled = true
      settings.sources.push({ id: 'region', kind: 'builtin', directory: 'regional', name: '地方台精选', count: 7,
        updated_at: 1760000000, summary: { ready: 9, pending: 0, failed: 0 }, enabled: true, pending_hosts: [] })
    } else if (key === '/api/live/sources/builtin') {
      settings.enabled = true
      settings.sources.push({ id: 's1', kind: 'builtin', name: '公开目录', updated_at: 1760000000,
        count: channels.length, summary: listing(true).summary, enabled: true, pending_hosts: ['video.test', 'other.test'], pending_channels: { 'video.test': names.slice(0, 7) } })
    } else if (key === '/api/live/sources/s1') {
      const source = settings.sources.find(item => item.id === 's1')
      source.pending_hosts = source.pending_hosts.filter(host => !data.allow_hosts.includes(host))
    } else if (key === '/api/live/sources/preview') result = data.stream_url
      ? { ticket: 'single-ticket', channels: [{ name: data.name, group: '地方台' }], skipped: 0, hosts: ['stream.example.com'] }
      : { ticket: 'fake-ticket', channels, skipped: 1, hosts: ['test.example'] }
    else if (key === '/api/live/sources' && method === 'POST') {
      const single = data.ticket === 'single-ticket'
      settings.sources.push({ id: single ? 's3' : 's2', kind: 'file', name: single ? '演示单频道' : '自定义频道',
        updated_at: 1760000000, count: single ? 1 : 5, enabled: true, pending_hosts: [] })
    } else if (key === '/api/live/pages/reset' && method === 'POST') {
      Object.assign(settings, { official_pages: [...defaults], pages_modified: false })
    } else if (key === '/api/live/pages' && method === 'POST') {
      settings.official_pages.push({ ...data, id: 'demo', custom: true })
      settings.pages_modified = true
    } else if (key === '/api/live/pages/demo' && method === 'PUT') {
      Object.assign(settings.official_pages.at(-1), data, { id: 'edited' })
    } else if (key === '/api/live/pages/edited' && method === 'DELETE') {
      settings.official_pages.pop()
      settings.pages_modified = false
    } else if (key === '/api/live/pages/web_0' && method === 'DELETE') {
      settings.official_pages.shift()
      settings.pages_modified = true
    } else if (key === '/api/live/backup/export' && method === 'POST') {
      result = { content: 'encrypted-fixture' }
    } else if (key === '/api/live/backup/preview' && method === 'POST') {
      if (data.password !== 'fixture-key' || data.content !== 'encrypted-fixture') {
        return route.fulfill({ status: 422, json: { detail: '备份密码错误或文件已损坏。' } })
      }
      result = { ticket: 'backup-ticket', enabled: true, enable_changed: false, replace_pages: false,
        sources: [{ ...restoredSource, hosts: ['subscription.example.com'] },
          { ...settings.sources[0], skipped: true, reason: '来源已存在' }],
        pages: [restoredPage, { ...defaults[0], skipped: true, reason: '官网已存在' }] }
    } else if (key === '/api/live/backup/confirm' && method === 'POST') {
      settings.sources.push(restoredSource)
      settings.official_pages.push(restoredPage)
      settings.pages_modified = true
      result = { added_sources: 1, added_pages: 1, skipped: 2 }
    } else if (key === '/api/live/sessions' && method === 'POST') {
      const session_id = String(++serial).padStart(32, 'x')
      result = { session_id, line_id: data.line_id || 'a', channel_id: data.channel_id,
        transport: 'hls', media_url: '/api/live/sessions/' + session_id + '/media' }
    } else if (key.endsWith('/favorite')) result = { favorite: data.enabled }
    else if (key.endsWith('/feedback') || method === 'DELETE') result = { ok: true }
    else if (key !== '/api/live/sources') errors.push(key)
    return route.fulfill({ json: result })
  })
  const click = name => page.getByRole('button', { name, exact: true }).click()
  const fill = (name, value) => page.getByLabel(name, { exact: true }).fill(value)
  const setting = name => page.locator('.live-setting > summary').filter({ has: page.getByText(name, { exact: true }) })
  async function addSource(name) {
    await click('添加来源')
    await page.getByRole('dialog', { name: '添加来源' }).getByRole('button', { name, exact: true }).click()
    await page.getByRole('dialog', { name: '添加来源' }).waitFor({ state: 'hidden' })
  }
  async function manageChannels() {
    const stream = { name: '演示单频道', stream_url: 'https://stream.example.com/live.m3u8' }
    await addSource('单频道')
    await fill('频道名称', stream.name)
    await fill('HLS 直播地址', stream.stream_url)
    await click('预览频道')
    await page.getByText('stream.example.com').waitFor()
    assert.deepEqual(calls.findLast(c => c.key === '/api/live/sources/preview').data, stream)
    await click('确认导入并启用')
    await page.getByText(stream.name, { exact: true }).waitFor()
    assert.deepEqual(calls.findLast(c => c.key === '/api/live/sources' && c.method === 'POST').data, { ticket: 'single-ticket' })
    await addSource('电视台官网')
    await fill('频道名称', '演示官网')
    for (const url of ['http://station.example.com/watch', 'https://station.example.com/watch?token=mock']) {
      await fill('官网地址', url)
      await click('保存官网')
      await page.getByText('请填写使用公网域名的 HTTPS 官网网页，不含账号、令牌或直播流地址。').waitFor()
    }
    assert.ok(!calls.some(c => c.key === '/api/live/pages'))
    await fill('官网地址', 'https://station.example.com/watch')
    await click('保存官网')
    await page.getByText('station.example.com', { exact: true }).waitFor()
    await click('编辑官网 演示官网')
    await fill('频道名称', '官网新名称')
    await fill('官网地址', 'https://station.example.com/channel')
    await capture('edit-page')
    await click('保存官网')
    await page.getByText('官网新名称', { exact: true }).waitFor()
    assert.deepEqual(calls.find(c => c.key === '/api/live/pages/demo' && c.method === 'PUT').data,
      { name: '官网新名称', url: 'https://station.example.com/channel' })
    await click('删除官网 官网新名称')
    await click('取消')
    assert.ok(!calls.some(c => c.key === '/api/live/pages/edited' && c.method === 'DELETE'))
    await click('删除官网 官网新名称')
    await click('删除官网')
    await page.getByText('官网新名称', { exact: true }).waitFor({ state: 'hidden' })
    await click('删除官网 临安综合')
    await click('删除官网')
    await click('恢复默认')
    await click('恢复默认官网')
    await page.getByText('恢复默认', { exact: true }).waitFor({ state: 'hidden' })
    await page.getByRole('button', { name: '编辑官网 临安综合' }).waitFor()
    await setting('官网直播').click()
    assert.ok(calls.some(c => c.key === '/api/live/pages/reset'))
  }
  async function migrateSources() {
    await setting('备份与迁移').click()
    await click('导出备份')
    await fill('备份密码', 'fixture-key')
    await fill('确认备份密码', 'fixture-typo')
    await click('加密并下载')
    await page.getByText('两次输入的备份密码不一致。').waitFor()
    assert.ok(!calls.some(c => c.key === '/api/live/backup/export'))
    await fill('确认备份密码', 'fixture-key')
    const downloading = page.waitForEvent('download')
    await click('加密并下载')
    const download = await downloading
    assert.match(download.suggestedFilename(), /\.jzlive$/)
    assert.equal(await readFile(await download.path(), 'utf8'), 'encrypted-fixture')
    await setting('备份与迁移').click()
    await addSource('从备份导入')
    await page.locator('#live-backup-file').setInputFiles(await download.path())
    await fill('备份密码', 'wrong-password')
    await click('预览备份')
    await page.getByText('备份密码错误或文件已损坏。').waitFor()
    await fill('备份密码', 'fixture-key')
    await click('预览备份')
    await page.getByText('将导入 1 个来源、1 个官网入口。跳过 2 项。').waitFor()
    await page.getByText('subscription.example.com').waitFor()
    await page.getByText('仍待审核 · media.example.com').waitFor()
    await page.getByText('跳过 · 来源已存在').waitFor()
    await page.getByText('跳过 · 官网已存在').waitFor()
    await capture('backup-preview')
    assert.ok(!calls.some(c => c.key === '/api/live/backup/confirm'))
    await click('确认导入')
    await page.getByText('已导入 1 个来源、1 个官网入口。跳过 2 项。').waitFor()
    await page.getByText('备份订阅').waitFor()
    assert.deepEqual(calls.find(c => c.key === '/api/live/backup/confirm').data, { ticket: 'backup-ticket' })
    await setting('官网直播').click()
    await page.getByText('备份官网').waitFor()
    await setting('官网直播').click()
  }
  async function openPage() {
    const link = page.getByRole('link', { name: '临安综合 前往官网' })
    assert.equal(await link.getAttribute('href'), linan)
    const opened = page.context().waitForEvent('page', { timeout: 5000 })
    await link.focus()
    await link.press('Enter')
    const popup = await opened
    await popup.waitForLoadState()
    assert.equal(popup.url(), linan)
    assert.ok(await popup.evaluate(() => window.opener === null && !document.referrer))
    await popup.close()
    await page.bringToFront()
  }
  async function capture(state) {
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
    assert.ok(overflow <= 1, state + ' overflows ' + overflow + 'px on ' + width)
    if (captureDocs && !samples[state]) return
    const png = path.join(output, state + '-' + width + '.png')
    const panel = captureDocs && state === 'quality'
    const target = panel ? page.getByRole('dialog', { name: '画质与线路' }) : page
    await page.evaluate(() => document.fonts.ready)
    await target.screenshot({ path: png, animations: 'disabled' })
    if (captureDocs) {
      const [name, scene] = samples[state]
      captures.push({ png, scene, file: 'screenshots/' + name + (width === 390 ? '-mobile' : '') + '.webp',
        capture_mode: panel ? 'element' : 'viewport', viewport: { ...page.viewportSize(), device_scale_factor: 2 } })
    }
  }
  try {
    await page.goto(root + '/live')
    await page.getByText('电视直播尚未启用').waitFor()
    assert.equal(await page.locator('.live-pages a').count(), 0)
    await page.getByRole('link', { name: '打开电视直播设置' }).click()
    await page.getByRole('button', { name: '启用精选频道' }).waitFor()
    await capture('settings-new')
    await click('开启直播')
    await page.getByRole('link', { name: '前往直播' }).click()
    await page.getByText('选择频道前往官网').waitFor()
    assert.equal(await page.locator('.live-pages a').count(), defaults.length + 2) // Includes two CCTV fallbacks.
    await openPage()
    await page.getByText('已暂停自动播放').waitFor()
    assert.equal(serial, 0)
    await page.getByRole('link', { name: '管理直播源' }).click()
    await page.getByRole('button', { name: '启用精选频道' }).waitFor()
    const guide = page.getByRole('link', { name: /直播使用指南/ })
    assert.equal(await guide.count(), 1)
    assert.equal(await guide.getAttribute('href'), '/help/user-guide/watch-live.html')
    await click('启用精选频道')
    const domestic = page.locator('details.live-source-row').filter({ hasText: '精选测试目录' })
    await domestic.waitFor()
    await domestic.locator('summary').press('Enter')
    assert.equal(await domestic.getByRole('button', { name: '刷新' }).count(), 0)
    let release
    const pending = new Promise(resolve => { release = resolve })
    await page.route('**/api/live/sources/s0/probe', async route => { await pending; await route.fallback() }, { times: 1 })
    await domestic.getByRole('button', { name: '检测来源' }).click()
    assert.ok(await page.getByRole('button', { name: '添加来源' }).isDisabled())
    assert.ok(await domestic.getByRole('button', { name: '删除' }).isDisabled())
    release()
    await page.getByText('已请求检测，结果将自动更新。').waitFor()
    assert.ok(calls.some(c => c.key === '/api/live/sources/s0/probe'))
    await domestic.locator('summary').click()
    await setting('内置频道').click()
    await click('启用地方台')
    const regional = page.locator('details.live-source-row').filter({ hasText: '地方台精选' })
    await regional.locator('summary').click()
    await regional.getByText('精选目录 · 已启用 · 7 个频道').waitFor()
    assert.equal(await regional.getByRole('button', { name: '刷新' }).count(), 0)
    assert.equal(await page.getByRole('button', { name: '启用地方台' }).count(), 0)
    await regional.getByRole('button', { name: '删除' }).click()
    await page.getByRole('dialog').getByText(/所有设备通过此来源观看的直播/).waitFor()
    await click('取消')
    assert.ok(!calls.some(c => c.key === '/api/live/sources/region' && c.method === 'DELETE'))
    await regional.locator('summary').click()
    await click('一键启用国内频道')
    await page.getByText('公开目录').waitFor()
    assert.deepEqual(await page.locator('.live-source-row summary strong').allTextContents(), ['公开目录', '精选测试目录', '地方台精选'])
    assert.match(await setting('公开目录').innerText(), /2 个新主机.*条通过.*条未通过/s)
    assert.match(await setting('公开目录').innerText(), /待审核/)
    assert.match(await setting('精选测试目录').innerText(), /1 条线路未通过/)
    assert.match(await setting('地方台精选').innerText(), /正常/)
    assert.equal(await page.locator('.live-setting[open]').count(), 0)
    assert.equal(await page.getByRole('button', { name: '删除', exact: true }).count(), 0)
    await page.evaluate(() => window.scrollTo(0, 0))
    await capture('settings')
    await click('添加来源')
    await page.getByRole('dialog', { name: '添加来源' }).waitFor()
    await capture('source-options')
    await page.keyboard.press('Escape')
    await page.getByRole('dialog').waitFor({ state: 'hidden' })
    assert.equal(await page.evaluate(() => document.activeElement.textContent.trim()), '添加来源')
    await setting('公开目录').click()
    await capture('settings-open')
    await click('审核主机（2）')
    await page.getByText('媒体分片主机').waitFor()
    await page.getByText('另有 1 个频道').click()
    await page.getByRole('dialog').locator('details[open]').filter({ hasText: '地方测试台 2' }).waitFor()
    await page.getByLabel('video.test').check()
    await click('允许选中主机')
    await page.getByText('审核主机（1）').waitFor()
    assert.deepEqual(calls.find(c => c.key === '/api/live/sources/s1').data, { allow_hosts: ['video.test'] })
    await setting('公开目录').click()
    await addSource('频道订阅')
    await page.getByLabel('来源名称').fill('自定义频道')
    await page.getByLabel('添加方式').selectOption('file')
    await page.locator('#live-file').setInputFiles({ name: 'demo.m3u', mimeType: 'text/plain', buffer: Buffer.from('#EXTM3U\n') })
    await click('预览频道')
    await page.getByText('test.example').waitFor()
    await capture('preview')
    await click('确认导入并启用')
    await page.getByText('自定义频道', { exact: true }).waitFor()
    assert.deepEqual(calls.find(c => c.key === '/api/live/sources' && c.method === 'POST').data, { ticket: 'fake-ticket' })
    await manageChannels()
    await migrateSources()
    await domestic.locator('summary').click()
    await domestic.getByRole('button', { name: '查看线路检测' }).click()
    assert.ok(await setting('频道线路检测').evaluate(node => node === document.activeElement))
    await page.getByLabel('查找频道').fill('浙江')
    await page.getByLabel('检测状态').selectOption('failed')
    await page.getByText('未通过 · 演示线路连接超时').waitFor()
    await capture('checks')
    await click('重新检测')
    await page.getByText('已请求检测，结果将自动更新。').waitFor()
    assert.ok(calls.some(c => c.key === '/api/live/channels/ch_3/probe'))
    await click('对照测试')
    assert.ok(await page.getByRole('button', { name: '开始测试' }).isDisabled())
    await page.getByLabel('测试代理').selectOption('test_proxy')
    await click('开始测试')
    await page.getByText('直连测试超时').waitFor()
    await page.getByText('读取分片成功').waitFor()
    await capture('compare')
    assert.deepEqual(calls.find(c => c.key === '/api/live/network/compare').data, { channel_id: 'ch_3', line_id: 'b', profile_id: 'test_proxy' })
    assert.ok(!calls.some(c => c.key === '/api/live/network' && c.method === 'PATCH'))
    await page.getByRole('dialog').getByRole('button', { name: '返回' }).click()
    await setting('直播网络').click()
    await page.locator('#live-mode').selectOption('profile')
    await page.locator('#live-profile').selectOption('test_proxy')
    await click('保存直播网络')
    await page.getByText('已保存直播网络。').waitFor()
    assert.deepEqual(calls.find(c => c.key === '/api/live/network' && c.method === 'PATCH').data, { mode: 'profile', profile_id: 'test_proxy' })
    phase = 'pending'
    await page.getByRole('link', { name: '前往直播' }).click()
    await page.getByText('正在检测直播线路').waitFor()
    assert.equal(serial, 0)
    const cctv = page.locator('.live-pages a[href^="https://tv.cctv.com/"]')
    assert.deepEqual(await cctv.evaluateAll(links => links.map(link => link.href)),
      ['https://tv.cctv.com/live/cctv1/index.shtml', 'https://tv.cctv.com/live/cctv13/index.shtml'])
    channels[2].lines.push(...Array.from({ length: 4 }, (_, i) => ({
      id: 'extra' + i, name: '备用线路 ' + i, height: 720, available: true,
    })))
    async function tool(name) {
      await click('频道工具')
      await page.getByRole('dialog', { name: '频道工具' }).getByRole('button', { name }).click()
      await page.getByRole('dialog').waitFor({ state: 'hidden' })
    }
    phase = 'regular'
    if (width !== 390) await tool('刷新频道')
    await page.locator('.live-on').waitFor({ timeout: 9000 })
    assert.equal(await cctv.count(), 0)
    assert.equal(await page.locator('.live-row').count(), channels.length - 1)
    assert.equal(await page.getByText(/已通过 \d+ · 检测中/).count(), 0)
    await click('频道工具')
    await page.getByRole('dialog').getByText(/已通过 \d+ · 检测中/).waitFor()
    await capture('tools')
    await page.keyboard.press('Escape')
    assert.equal(await page.evaluate(() => document.activeElement.getAttribute('aria-label')), '频道工具')
    await tool('显示全部线路')
    await page.getByText('地方测试台 17', { exact: true }).waitFor()
    await page.getByText('演示线路二 · 未通过 · 演示线路连接超时').first().waitFor()
    await capture('unavailable')
    await click('只看已通过')
    await page.getByText('地方测试台 17', { exact: true }).waitFor({ state: 'hidden' })
    assert.equal(serial, 1)
    await page.locator('.live-on').waitFor()
    await capture('live')
    const rail = page.getByRole('group', { name: '频道分类' })
    const all = rail.getByRole('button', { name: '全部' })
    const list = page.locator('.live-list')
    const row = page.locator('.live-row')
    const focused = locator => locator.evaluate(el => el === document.activeElement)
    const categories = await rail.getByRole('button').evaluateAll(items => items.map(el => el.getBoundingClientRect().toJSON()))
    assert.equal(categories.length, 7)
    assert.ok(categories.every((rect, index) => rect.width >= 44 && rect.height >= 44 &&
      rect.x === categories[0].x && (!index || rect.y >= categories[index - 1].bottom)))
    assert.ok(categories[0].right <= (await list.boundingBox()).x + 1)
    assert.ok(await list.evaluate(el => el.scrollWidth <= el.clientWidth && el.scrollHeight > el.clientHeight))
    const positions = await row.locator('.live-name').evaluateAll(items => items.map(el => el.getBoundingClientRect().left))
    assert.equal(new Set(positions).size, 1, 'all channel names must align regardless of playback state')
    assert.equal(await row.nth(5).getAttribute('title'), names[5])
    assert.equal((await row.nth(5).boundingBox()).height, (await row.first().boundingBox()).height)
    await all.press('ArrowRight')
    assert.ok(await focused(row.first()))
    await page.keyboard.press('ArrowDown')
    assert.ok(await focused(row.nth(1)))
    assert.equal(await row.first().getAttribute('aria-current'), 'true')
    await capture('guide-focus')
    await page.keyboard.press('ArrowLeft')
    assert.ok(await focused(all))
    await page.keyboard.press('ArrowDown')
    await page.getByText('还没有收藏频道').waitFor()
    await page.keyboard.press('ArrowUp')
    await page.keyboard.press('ArrowRight')
    assert.ok(await focused(row.nth(1)), 'return to the last browsed row without tuning')
    await page.keyboard.press('End')
    assert.ok(await focused(list.getByRole('link').last()))
    assert.ok(await list.evaluate(el => el.scrollTop > 0))
    await page.keyboard.press('Home')
    assert.ok(await focused(row.first()))
    await page.keyboard.press('ArrowUp')
    assert.ok(await focused(page.getByLabel('搜索频道', { exact: true })))
    await page.keyboard.press('ArrowDown')
    assert.ok(await focused(row.first()))
    assert.equal(serial, 1, 'browsing should not start another stream')
    const picture = await page.locator('.live-picture').boundingBox()
    const quality = page.getByRole('button', { name: '画质与线路' })
    assert.ok(picture.y < 145 && (await quality.boundingBox()).y >= picture.y + picture.height - 1)
    assert.equal((await quality.textContent()).trim(), '自动 · 720p')
    await page.locator('video').click()
    assert.ok(await page.locator('.live-overlay').isHidden())
    assert.ok(await quality.isVisible())
    await page.locator('video').click()
    const nav = page.locator('.nav-channels a')
    assert.equal(await nav.count(), 5)
    const bounds = await nav.evaluateAll(items => items.map(item => item.getBoundingClientRect().toJSON()))
    assert.ok(bounds.every(b => b.width >= 44 && b.height >= 44 && b.y === bounds[0].y))
    await click('收藏频道')
    await click('收藏')
    await page.getByText('CCTV-1 综合', { exact: true }).first().waitFor()
    assert.equal(await page.locator('.live-row').count(), 1)
    assert.equal(await page.locator('.live-pages a').count(), 0)
    await click('官网直播')
    assert.equal(await page.locator('.live-row').count(), 0)
    assert.equal(await page.locator('.live-pages a').count(), defaults.length + 1)
    assert.equal(await page.getByRole('link', { name: '苏州新闻综合 前往官网' }).getAttribute('href'),
      'https://www.csztv.com/zhibo1.shtml')
    const custom = page.locator('.live-pages a').filter({ hasText: '备份官网' })
    assert.equal(await custom.getAttribute('href'), restoredPage.url)
    assert.equal(await custom.locator('.live-page-host').textContent(), 'station.example.com')
    await capture('official')
    await click('地方台')
    const search = page.getByLabel('搜索频道', { exact: true })
    await search.fill('杭州')
    assert.equal(await page.locator('.live-pages a').count(), 6)
    await search.fill('临安')
    assert.equal(await page.locator('.live-pages a').count(), 1)
    const sessionCount = serial
    const released = page.waitForResponse(r => r.request().method() === 'DELETE' && r.url().includes('/live/sessions/'))
    await openPage()
    await released
    await tool('刷新频道')
    await page.getByText('播放直播').waitFor()
    assert.equal(serial, sessionCount)
    await search.fill('')
    await click('播放直播')
    await page.locator('.live-on').waitFor()
    await click('全部')
    await page.getByLabel('搜索频道', { exact: true }).fill('不存在')
    await page.getByText('没有匹配的频道').waitFor()
    await click('查看全部')
    await page.getByText('地方测试台 18', { exact: true }).click()
    await page.locator('.live-heading').getByText('地方测试台 18', { exact: true }).waitFor()
    assert.ok((await page.locator('.live-stage').boundingBox()).y >= -1)
    await page.locator('.live-row').first().click()
    await click('下一台')
    await page.locator('.live-heading').getByText('CCTV-13 新闻').waitFor()
    await page.locator('.live-on').waitFor()
    await page.locator('.live-row').filter({ hasText: suzhou }).click()
    await page.locator('.live-on').waitFor()
    await click('画质与线路')
    await page.getByText('4K · 2160p').waitFor()
    await page.getByText(/实际画质 720p/).waitFor()
    const stats = page.getByRole('region', { name: '当前播放数据' })
    assert.match(await stats.innerText(), /1280 × 720/)
    assert.match(await stats.innerText(), /0 \/ 125/)
    assert.match(await stats.innerText(), /浏览器自动选择/)
    assert.doesNotMatch(await stats.innerText(), /Mbps/, 'Line samples must not masquerade as native playback telemetry')
    await page.getByText(/HEVC · 50 fps · 14.65 Mbps/).waitFor()
    await capture('quality')
    await page.getByText('4K · 2160p').click()
    await page.locator('.live-on').waitFor()
    assert.equal(calls.findLast(c => c.key === '/api/live/sessions').data.line_id, 'b')
    // The selected line's advertised height must never replace the decoded video size.
    assert.equal((await quality.textContent()).trim(), '手动 · 720p')
    await click('画质与线路')
    await page.locator('#live-quality').selectOption('smooth')
    await page.locator('.live-on').waitFor()
    assert.equal(calls.filter(c => c.key === '/api/live/sessions').at(-1).data.quality, 'smooth')
    assert.equal(await page.evaluate(() => localStorage.getItem('jzmedia.live.quality.normal')), 'smooth')
    await click('全屏')
    await click('画质与线路')
    await page.locator('.live-stage.is-full [role="dialog"]').getByText(/实际画质 720p/).waitFor()
    await click('关闭')
    await click('频道列表')
    const panel = page.getByRole('dialog', { name: '频道列表' })
    assert.equal((await panel.boundingBox()).x, 0)
    await panel.locator('.live-row[aria-current]:focus').waitFor()
    await capture('guide-fullscreen')
    await page.keyboard.press('ArrowLeft')
    assert.ok(await focused(all))
    await page.keyboard.press('Escape')
    assert.ok(await focused(page.getByRole('button', { name: '频道列表' })))
    await click('频道列表')
    await click('官网直播')
    assert.equal(await page.getByRole('dialog').locator('.live-pages a').count(), defaults.length + 1)
    await click('全部')
    await page.keyboard.press('ArrowRight')
    await page.keyboard.press('ArrowUp')
    await page.keyboard.press('ArrowUp')
    assert.ok(await focused(panel.locator('.live-row').filter({ hasText: '江苏卫视' })))
    await page.keyboard.press('Enter')
    await page.locator('.live-heading').getByText('江苏卫视').waitFor()
    await click('退出全屏')
    await page.locator('.live-on').waitFor()
    await click('画质与线路')
    await page.locator('#live-line').selectOption('extra2')
    await page.locator('.live-on').waitFor()
    assert.equal(calls.findLast(c => c.key === '/api/live/sessions').data.line_id, 'extra2')
    await page.keyboard.press('ArrowUp')
    await page.locator('.live-heading').getByText('CCTV-13 新闻').waitFor()
    await page.locator('.live-on').waitFor()
    // A preview in the drawer, a line change and a retry must not redefine the
    // channels cycled by the player. The number 2 also matches CCTV-13 outside 地方台.
    // At 320px the live badge is mounted on playback but hidden in full screen.
    const waitForPlaying = () => page.locator('.live-on').waitFor({ state: 'attached' })
    await click('全屏')
    await click('频道列表')
    await click('地方台')
    await search.fill('2')
    await row.filter({ hasText: '地方测试台 18' }).click()
    await waitForPlaying()
    await click('频道列表')
    await search.fill('CCTV')
    await all.press('ArrowDown')
    assert.equal(await rail.getByRole('button', { name: '收藏' }).getAttribute('aria-pressed'), 'true')
    await page.keyboard.press('Escape')
    await click('画质与线路')
    await page.getByText('720p', { exact: true }).click()
    await waitForPlaying()
    await click('画质与线路')
    await page.route('**/api/live/sessions', route => route.fulfill({ status: 422, json: { detail: '测试重试' } }), { times: 1 })
    await page.locator('#live-quality').selectOption('hd')
    await click('重试')
    await waitForPlaying()
    await page.keyboard.press('ArrowDown')
    await page.locator('.live-heading').getByText('地方测试台 2', { exact: true }).waitFor()
    await waitForPlaying()
    await click('频道列表')
    assert.equal(await search.inputValue(), '2')
    assert.equal(await rail.getByRole('button', { name: '地方台' }).getAttribute('aria-pressed'), 'true')
    await click('最近')
    await row.filter({ hasText: '地方测试台 2' }).click()
    await waitForPlaying()
    await click('下一台')
    await page.locator('.live-heading').getByText('地方测试台 3', { exact: true }).waitFor()
    await click('退出全屏')
    await click('停止播放')
    await page.getByText('播放直播').waitFor()
    assert.ok(calls.some(c => c.method === 'DELETE'))
    assert.ok(calls.some(c => c.key.endsWith('/feedback') && c.data.height === 720))
    phase = 'failed'
    const sessionsBefore = serial
    await page.reload()
    await page.getByText('暂无通过检测的频道').waitFor()
    await openPage()
    phase = 'regular'
    await tool('刷新频道')
    await page.getByText('江苏卫视', { exact: true }).waitFor()
    await page.getByText('已暂停自动播放').waitFor()
    assert.equal(serial, sessionsBefore)
    phase = 'failed'
    await tool('显示全部线路')
    await page.getByText('地方测试台 17', { exact: true }).waitFor()
    assert.equal(serial, sessionsBefore)
    await page.getByRole('button', { name: '尝试播放演示线路二' }).first().click()
    await page.locator('.live-on').waitFor()
    assert.equal(calls.filter(c => c.key === '/api/live/sessions').at(-1).data.line_id, 'b')
    await click('停止播放')
    mode = 'children'
    const before = calls.length
    await page.reload()
    await page.getByText('儿童模式暂不支持直播').waitFor()
    assert.equal(await page.locator('.live-pages a').count(), 0)
    assert.equal(await nav.count(), 3)
    assert.equal(calls.length, before)
    assert.deepEqual(errors, [])
    console.log('live mock UI passed', width)
  } catch (error) {
    console.error('Live smoke failure', width, errors, calls.slice(-3))
    await page.screenshot({ path: path.join(output, 'failure-' + width + '.png') })
    throw error
  } finally { await page.close() }
}
try {
  const source = captureDocs && await sourceHash()
  if (captureDocs) {
    const { build } = await import('../frontend/node_modules/vite/dist/node/index.js')
    const { default: vue } = await import('../frontend/node_modules/@vitejs/plugin-vue/dist/index.mjs')
    await build({ root: path.join(project, 'frontend'), configFile: false, envFile: false, cacheDir: path.join(work, 'cache'),
      plugins: [vue()], worker: { format: 'es' }, logLevel: 'error', build: { outDir: dist, reportCompressedSize: false } })
  }
  browser = await chromium.launch({ headless: true })
  for (const width of captureDocs ? [1440, 390] : [1440, 768, 390, 320]) await check(width)
  if (captureDocs) await exportDocs(source)
} finally {
  await browser?.close()
  if (work) await rm(work, { recursive: true, force: true })
}
