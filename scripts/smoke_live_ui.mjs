// Run npm --prefix frontend run build first. Isolated API + media event fixtures,
// intentionally no access to a real service, stream or household viewing history.
import assert from 'node:assert/strict'
import { mkdir } from 'node:fs/promises'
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
    id: 'ch_' + index, number: index + 1, name, group: ['央视', '央视', '卫视', '卫视'][index] || '地方台',
    aliases: index ? [] : ['中央一台'], favorite: false, last_played: 0,
    lines: [{ id: 'a', name: '演示线路一', height: 1080, available: true }, { id: 'b', name: '演示线路二', height: 720, available: true }],
  }))
  let mode = 'normal', serial = 0
  const settings = { enabled: false, sources: [] }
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
    calls.push({ key, method, data })
    let result = settings
    if (key === '/api/live/channels') result = { enabled: settings.enabled, channels }
    else if (key === '/api/live/sources/builtin') {
      settings.enabled = true
      settings.sources.push({ id: 's1', kind: 'builtin', name: '公开目录', updated_at: 1760000000,
        count: channels.length, enabled: true, pending_hosts: ['video.test', 'other.test'], pending_channels: { 'video.test': names.slice(0, 7) } })
    } else if (key === '/api/live/sources/s1') {
      settings.sources[0].pending_hosts = settings.sources[0].pending_hosts.filter(host => !data.allow_hosts.includes(host))
    } else if (key === '/api/live/sources/preview') result = { ticket: 'fake-ticket', channels, skipped: 1, hosts: ['test.example'] }
    else if (key === '/api/live/sources' && method === 'POST') {
      settings.sources.push({ id: 's2', kind: 'file', name: '自定义频道', updated_at: 1760000000, count: 5, enabled: true, pending_hosts: [] })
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
  async function capture(state) {
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
    assert.ok(overflow <= 1, state + ' overflows ' + overflow + 'px on ' + width)
    await page.screenshot({ path: path.join(output, state + '-' + width + '.png') })
  }
  try {
    await page.goto(root + '/live')
    await page.getByText('电视直播尚未启用').waitFor()
    await page.getByRole('link', { name: '打开电视直播设置' }).click()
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
    await page.getByRole('link', { name: '前往直播' }).click()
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
    await page.getByRole('dialog').getByText('江苏卫视').click()
    await page.locator('.live-heading').getByText('江苏卫视').waitFor()
    await click('退出全屏')
    await click('停止播放')
    await page.getByText('播放直播').waitFor()
    assert.ok(calls.some(c => c.method === 'DELETE'))
    assert.ok(calls.some(c => c.key.endsWith('/feedback') && c.data.height === 1080))
    mode = 'children'
    const before = calls.length
    await page.reload()
    await page.getByText('儿童模式暂不支持直播').waitFor()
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
