import test from 'node:test'
import assert from 'node:assert/strict'
import { sourceStatus } from '../src/liveSourceStatus.js'

const regional = {
  enabled: true, directory: 'regional', count: 7, pending_hosts: [],
  summary: { ready: 9, pending: 0, failed: 0 },
}

test('source rows prioritize approval, refresh errors and failing lines ahead of healthy sources', () => {
  const normal = sourceStatus(regional, true)
  assert.equal(normal.status, '正常')
  assert.match(normal.description, /苏州、杭州萧山 · 7 个频道/)
  const mixed = { ...regional, summary: { ready: 5, failed: 4, pending: 0 } }
  const partial = sourceStatus(mixed, true)
  assert.match(partial.description, /4 条线路未通过.*5 条已通过/)
  const review = sourceStatus({ ...mixed, pending_hosts: ['a', 'b'] }, true)
  assert.equal(review.status, '待审核')
  assert.match(review.description, /2 个新主机.*5 条通过.*4 条未通过/)
  const failed = sourceStatus({ ...regional, error: '订阅读取失败' }, true)
  assert.equal(failed.description, '订阅读取失败')
  assert.ok(review.priority < partial.priority && partial.priority < normal.priority)
  assert.ok(failed.priority < normal.priority)
})

test('approval and incomplete checks never imply that the original channel is playable', () => {
  const review = { ...regional, pending_hosts: ['candidate'] }
  assert.match(sourceStatus(review, false).description, /直播已关闭/)
  assert.match(sourceStatus({ ...review, enabled: false }, true).description, /已停用/)
  assert.match(sourceStatus({ ...review, count: 0, summary: {} }, true).description, /暂无已批准频道/)
  assert.match(sourceStatus({ ...review, summary: { failed: 3 } }, true).description, /暂无通过的线路/)
  assert.match(sourceStatus({ ...regional, summary: { failed: 3 } }, true).description, /暂无可用线路/)
  assert.equal(sourceStatus({ ...regional, summary: { pending: 1 } }, true).status, '检测中')
  assert.equal(sourceStatus({ ...regional, summary: undefined }, true).status, '检测中')
})
