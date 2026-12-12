// A source can have working lines alongside failures and unapproved hosts.
// Only enabled sources on an active service have meaningful playback results.
export function sourceStatus(source, enabled) {
  const { ready = 0, pending = 0, failed = 0 } = source.summary || {}
  const hosts = source.pending_hosts.length
  const active = enabled && source.enabled
  const count = source.count + ' 个频道'
  const inactive = source.enabled ? '直播已关闭' : '已停用'
  if (hosts) {
    let result = '暂无通过的线路'
    if (!active) result = inactive
    else if (!source.count) result = '暂无已批准频道'
    else if (ready) result = failed ? `${ready} 条通过，${failed} 条未通过` : ready + ' 条线路已通过'
    else if (pending) result = '线路检测中'
    return { priority: 0, status: '待审核', tone: 'warn', description: hosts + ' 个新主机 · ' + result }
  }
  if (source.error) return { priority: 1, status: '需处理', tone: 'warn', description: source.error }
  if (!active) return { priority: 4, status: inactive, description: count }
  if (failed) {
    return { priority: 1, status: '查看详情', tone: 'warn',
      description: failed + ' 条线路未通过' + (ready ? ' · ' + ready + ' 条已通过' : pending ? ' · 仍在检测' : ' · 暂无可用线路') }
  }
  if (!source.count) return { priority: 1, status: '需处理', tone: 'warn', description: '暂无可用频道' }
  if (pending || !ready) return { priority: 2, status: '检测中', description: count }
  return { priority: 3, status: '正常', tone: 'good',
    description: source.directory === 'regional' ? '苏州、杭州萧山 · ' + count : count }
}
