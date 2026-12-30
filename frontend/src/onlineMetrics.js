// Counts are the source's clicks, never a count of completed plays in jzmedia.
const rating = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 1, maximumFractionDigits: 1 })
const clicks = new Intl.NumberFormat('zh-CN', { useGrouping: true })
const score = value => Number.isFinite(value) && value > 0 && value <= 10
const count = value => Number.isSafeInteger(value) && value > 0 && value <= 999999999999

export function onlineMetrics(item) {
  const douban = score(item.douban_score)
  const value = douban ? item.douban_score : item.source_score
  const source = douban ? 'douban' : score(value) ? 'source' : ''
  const label = source ? (douban ? '豆瓣 ' : '站评 ') + (value < 0.05 ? '<0.1' : rating.format(value)) : ''
  const total = count(item.total_clicks) ? '总点击 ' + clicks.format(item.total_clicks) : ''
  const weekly = count(item.weekly_clicks) && (!total || item.weekly_clicks <= item.total_clicks)
    ? '周点击 ' + clicks.format(item.weekly_clicks) : ''
  const reason = item.reason_label || ''
  const repeated = weekly && reason === '片源周点击靠前' || total && reason === '片源总点击靠前'
    || douban && /^片源标注豆瓣 [\d.]+$/.test(reason)
  const description = [label, weekly, total].filter(Boolean).join('，')
  return { source, label, weekly, total, reason: repeated ? '' : reason,
    description: description ? '片源提供，' + description : undefined }
}
