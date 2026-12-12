import test from 'node:test'
import assert from 'node:assert/strict'
import * as Vue from 'vue'
import { loadSfc } from './helpers/loadSfc.js'
import { deferred, flush, nodeText, renderHarness } from './helpers/renderHarness.js'

async function restore(t, result) {
  const calls = [], done = []
  const api = async (path, options) => {
    calls.push({ path, body: JSON.parse(options.body), signal: options.signal })
    if (path.endsWith('/confirm')) return { added_sources: 0, added_pages: 0, skipped: 0 }
    return result
  }
  const component = await loadSfc(new URL('../src/components/LiveBackupDialog.vue', import.meta.url), {
    vue: { ...Vue, vModelText: {} },
    '../api.js': { api },
    './JzDialog.vue': { default: { setup: (_, { slots }) => () => Vue.h('section', [...slots.default(), ...slots.footer()]) } },
  })
  const ui = renderHarness(component, { mode: 'restore', onDone: message => done.push(message) })
  t.after(() => ui.app.unmount())
  const byId = id => ui.find(node => node.props.id === id)
  const button = name => ui.find(node => node.type === 'button' && nodeText(node) === name)
  async function inspect(password = 'test-key', size = 8) {
    byId('live-backup-file').props.onChange({ target: { files: [{ size, text: async () => 'testdata' }] } })
    byId('live-backup-password').props['onUpdate:modelValue'](password)
    byId('live-backup').props.onSubmit({ preventDefault() {} })
    await flush()
  }
  return { ...ui, calls, done, inspect, button, byId }
}

test('reject invalid passwords and files locally, then preview a duplicate without permitting a write', async t => {
  const ui = await restore(t, { sources: [], pages: [{ name: '测试台', skipped: true, reason: '地址重复' }] })
  for (const password of ['short', ' '.repeat(8), 'x'.repeat(129)]) {
    await ui.inspect(password)
    assert.match(ui.text(), /备份密码。/)
  }
  for (const size of [0, 64 * 1024 * 1024 + 1]) {
    await ui.inspect('test-key', size)
    assert.match(ui.text(), /64 MiB 的备份文件/)
  }
  assert.equal(ui.calls.length, 0)
  await ui.inspect()
  assert.match(ui.text(), /跳过 · 地址重复/)
  assert.ok(ui.button('确认导入').props.disabled)
  assert.equal(ui.byId('live-backup-password'), undefined)
  ui.button('重新选择').props.onClick()
  await flush()
  assert.ok(ui.button('预览备份').props.disabled)
  assert.equal(ui.calls.length, 1)
})

test('a service switch or a deliberately empty website list alone can require confirmation on a new server', async t => {
  for (const change of [{ enable_changed: true, enabled: true }, { replace_pages: true }]) {
    const pending = deferred()
    const ui = await restore(t, pending.promise)
    await ui.inspect()
    assert.ok(ui.button('预览备份').props.disabled)
    pending.resolve({ sources: [], pages: [], ticket: 'restore-ticket', ...change })
    await flush()
    assert.match(ui.text(), change.enable_changed ? /开启本服务器的直播服务/ : /官网列表将与备份一致/)
    assert.equal(ui.calls.length, 1)
    assert.equal(ui.calls[0].path, '/api/live/backup/preview')
    assert.ok(!ui.button('确认导入').props.disabled)
    ui.button('确认导入').props.onClick()
    ui.button('确认导入').props.onClick()
    await flush()
    assert.equal(ui.calls.length, 2)
    assert.equal(ui.calls[1].path, '/api/live/backup/confirm')
    assert.deepEqual(ui.calls[1].body, { ticket: 'restore-ticket' })
    assert.equal(ui.done.length, 1)
  }
})
