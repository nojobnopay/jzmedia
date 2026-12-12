// Run npm --prefix frontend run build first. Isolated API + media event fixtures,
// intentionally no access to a real service, stream or household viewing history.
import assert from 'node:assert/strict'
import { mkdir, readFile } from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from '../docs/node_modules/playwright/index.mjs'
import { createFixture } from './fixtures/uiReviewData.mjs'

const dist = fileURLToPath(new URL('../frontend/dist/', import.meta.url))
const output = fileURLToPath(new URL('../output/playwright/live-ui/', import.meta.url))
await mkdir(output, { recursive: true })
const root = 'http://live.test'
const browser = await chromium.launch({ headless: true })

async function check(width) {
  const fixture = createFixture(), errors = [], calls = []
  const page = await browser.newPage({
    viewport: { width, height: width > 700 ? 900 : 812 },
    userAgent: 'Mozilla/5.0 AppleWebKit/605.1.15 Version/17 Safari/605.1.15',
  })
  page.setDefaultTimeout(5000)
  page.on('pageerror', err => errors.push(err.message))
  const names = ['CCTV-1 综合', 'CCTV-13 新闻', '江苏卫视', '浙江卫视', '模拟本地频道'.repeat(5),
    ...Array.from({ length: 18 }, (_, i) => '地方测试台 ' + (i + 1))]
  const channels = names.map((name, index) => ({
    id: ['cctv_1', 'cctv_13'][index] || 'ch_' + index, number: index + 1, name, group: ['央视', '央视', '卫视', '卫视'][index] || '地方台',
    aliases: index ? [] : ['中央一台'], favorite: false, last_played: 0,
    lines: [{ id: 'a', name: '演示线路一', height: 1080, available: true }, { id: 'b', name: '演示线路二', height: 720, available: true }],
  }))
  let mode = 'normal', serial = 0, phase = 'regular'
  const settings = { enabled: false, sources: [] }
  const linan = 'https://web.guangdianyun.tv/tv/2747?uin=3568'
  const pages = [{ name: '临安综合', url: linan, aliases: ['杭州临安综合'] },
    ...['杭州综合', '杭州西湖明珠', '杭州生活', '杭州影视', '杭州青少·体育'].map((name, i) => ({
      name, url: 'https://tv.hoolo.tv/' + ['', 'xhmz/', 'hzsh/', 'utv/', 'hzse/'][i],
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
      videoWidth: { get() { return 1920 } },
      videoHeight: { get() { return 1080 } },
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
  async function manageChannels() {
    const stream = { name: '演示单频道', stream_url: 'https://stream.example.com/live.m3u8' }
    await click('添加单频道')
    await fill('频道名称', stream.name)
    await fill('HLS 直播地址', stream.stream_url)
    await click('预览频道')
    await page.getByText('stream.example.com').waitFor()
    assert.deepEqual(calls.findLast(c => c.key === '/api/live/sources/preview').data, stream)
    await click('确认导入并启用')
    await page.getByText(stream.name, { exact: true }).waitFor()
    assert.deepEqual(calls.findLast(c => c.key === '/api/live/sources' && c.method === 'POST').data, { ticket: 'single-ticket' })
    await click('添加官网')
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
    await click('收起官网')
    assert.ok(calls.some(c => c.key === '/api/live/pages/reset'))
  }
  async function migrateSources() {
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
    await click('导入备份')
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
    await click('管理官网')
    await page.getByText('备份官网').waitFor()
    await click('收起官网')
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
    await page.screenshot({ path: path.join(output, state + '-' + width + '.png'), animations: 'disabled' })
  }
  try {
    await page.goto(root + '/live')
    await page.getByText('电视直播尚未启用').waitFor()
    assert.equal(await page.locator('.live-official a').count(), 0)
    assert.equal(await page.locator('.live-pages a').count(), 0)
    await page.getByRole('link', { name: '打开电视直播设置' }).click()
    await click('开启直播')
    await page.getByRole('link', { name: '前往直播' }).click()
    await page.getByText('选择频道前往官网').waitFor()
    assert.equal(await page.locator('.live-pages a').count(), 6)
    await openPage()
    await page.getByText('已暂停自动播放').waitFor()
    assert.equal(serial, 0)
    await page.getByRole('link', { name: '管理直播源' }).click()
    await click('启用精选频道')
    const domestic = page.locator('article.live-source-row').filter({ hasText: '精选测试目录' })
    await domestic.waitFor()
    assert.equal(await domestic.getByRole('button', { name: '刷新' }).count(), 0)
    await domestic.getByRole('button', { name: '检测来源' }).click()
    await page.getByText('已请求检测，结果将自动更新。').waitFor()
    assert.ok(calls.some(c => c.key === '/api/live/sources/s0/probe'))
    await click('启用地方台')
    const regional = page.locator('article.live-source-row').filter({ hasText: '地方台精选' })
    await regional.getByText('精选目录 · 已启用 · 7 个频道').waitFor()
    assert.equal(await regional.getByRole('button', { name: '刷新' }).count(), 0)
    assert.equal(await page.getByRole('button', { name: '启用地方台' }).count(), 0)
    await click('一键启用国内频道')
    await page.getByText('公开目录').waitFor()
    await capture('settings')
    await click('审核主机（2）')
    await page.getByText('媒体分片主机').waitFor()
    await page.getByText('另有 1 个频道').click()
    await page.getByRole('dialog').locator('details[open]').filter({ hasText: '地方测试台 2' }).waitFor()
    await page.getByLabel('video.test').check()
    await click('允许选中主机')
    await page.getByText('审核主机（1）').waitFor()
    assert.deepEqual(calls.find(c => c.key === '/api/live/sources/s1').data, { allow_hosts: ['video.test'] })
    await click('添加订阅')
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
    await page.locator('#live-mode').selectOption('profile')
    await page.locator('#live-profile').selectOption('test_proxy')
    await click('保存直播网络')
    await page.getByText('已保存直播网络。').waitFor()
    assert.deepEqual(calls.find(c => c.key === '/api/live/network' && c.method === 'PATCH').data, { mode: 'profile', profile_id: 'test_proxy' })
    phase = 'pending'
    await page.getByRole('link', { name: '前往直播' }).click()
    await page.getByText('正在检测直播线路').waitFor()
    assert.equal(serial, 0)
    assert.deepEqual(await page.locator('.live-official a').evaluateAll(links => links.map(link => link.href)),
      ['https://tv.cctv.com/live/cctv1/index.shtml', 'https://tv.cctv.com/live/cctv13/index.shtml'])
    phase = 'regular'
    if (width !== 390) await click('刷新频道')
    await page.locator('.live-on').waitFor({ timeout: 9000 })
    assert.equal(await page.locator('.live-official a').count(), 0)
    assert.equal(await page.locator('.live-row').count(), channels.length - 1)
    await click('显示全部线路')
    await page.getByText('地方测试台 17', { exact: true }).waitFor()
    await page.getByText('演示线路二 · 未通过 · 演示线路连接超时').first().waitFor()
    await capture('unavailable')
    await click('只看已通过')
    await page.getByText('地方测试台 17', { exact: true }).waitFor({ state: 'hidden' })
    assert.equal(serial, 1)
    await page.locator('.live-on').waitFor()
    await capture('live')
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
    assert.equal(await page.locator('.live-pages a').count(), 7)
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
    await click('刷新频道')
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
    await click('画质与线路')
    await page.locator('#live-quality').selectOption('smooth')
    await page.locator('.live-on').waitFor()
    assert.equal(calls.filter(c => c.key === '/api/live/sessions').at(-1).data.quality, 'smooth')
    await click('全屏')
    await click('频道列表')
    await click('官网直播')
    assert.equal(await page.getByRole('dialog').locator('.live-pages a').count(), 7)
    await click('全部')
    await page.getByRole('dialog').getByText('江苏卫视').click()
    await page.locator('.live-heading').getByText('江苏卫视').waitFor()
    await click('退出全屏')
    await click('停止播放')
    await page.getByText('播放直播').waitFor()
    assert.ok(calls.some(c => c.method === 'DELETE'))
    assert.ok(calls.some(c => c.key.endsWith('/feedback') && c.data.height === 1080))
    phase = 'failed'
    const sessionsBefore = serial
    await page.reload()
    await page.getByText('暂无通过检测的频道').waitFor()
    await openPage()
    phase = 'regular'
    await click('刷新频道')
    await page.getByText('江苏卫视', { exact: true }).waitFor()
    await page.getByText('已暂停自动播放').waitFor()
    assert.equal(serial, sessionsBefore)
    phase = 'failed'
    await click('显示全部线路')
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
  for (const width of [1440, 768, 390, 320]) await check(width)
} finally { await browser.close() }
