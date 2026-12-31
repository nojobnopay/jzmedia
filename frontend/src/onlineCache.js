import { api } from './api.js'
import { onlineEntryPlayable } from './onlineEpisodes.js'
import { onlineIdentityKey, validateOnlineIdentity } from './onlinePlayback.js'

const opaque = value => typeof value === 'string' && /^[A-Za-z0-9_-]{1,128}$/.exec(value)?.[0] === value
const states = new Set(['queued', 'downloading', 'paused', 'failed', 'ready', 'deleting'])
export function onlineCacheState(state) {
  return ({ queued: '等待缓存', downloading: '正在缓存', paused: '已暂停', failed: '缓存失败', ready: '已缓存', deleting: '正在删除' })[state] || '状态未知'
}
export function onlineCacheBytes(value) {
  if (!Number.isFinite(value) || value < 0) return '未知'
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB']
  let amount = value, unit = 0
  while (amount >= 1024 && unit < units.length - 1) { amount /= 1024; unit++ }
  return `${amount.toFixed(unit ? 1 : 0)} ${units[unit]}`
}
export function onlineCacheError(error) {
  return ({
    management_required: '请完成管理验证后再操作缓存。',
    online_management_revoked: '管理验证已过期，请重新验证后重试。',
    online_cache_disabled: '本地缓存尚未启用，请在服务器配置缓存目录。',
    online_cache_not_found: '缓存已删除，请刷新列表。',
    online_cache_item_not_found: '此内容的缓存已删除，请返回本地缓存列表。',
    online_cache_item_changed: '来源内容已发生变化，请重新打开在线详情后选择。',
    online_cache_not_ready: '缓存尚未完成或已被删除，请刷新后重试。',
    online_cache_disk_full: '磁盘空间不足，请删除部分缓存后重试。',
    online_cache_insufficient_space: '磁盘可用空间不足，请删除部分缓存后重试。',
    online_cache_space_low: '已暂停：磁盘剩余空间不足，请清理缓存后继续。',
    online_cache_storage_unavailable: '缓存目录不可用，请检查服务器磁盘与目录权限。',
    online_cache_busy: '缓存任务正在处理，请稍后重试。',
    online_cache_in_use: '此内容正在播放，请停止播放后再删除。',
    online_cache_corrupt: '缓存文件缺失或损坏，可点重试图标重新缓存。',
    online_cache_duration_mismatch: '下载的视频时长不完整，请重试或选择其他线路。',
    online_cache_length_mismatch: '下载的文件不完整，请重试缓存。',
    online_cache_range_mismatch: '来源返回的续传内容不一致，请重试缓存。',
    online_cache_network_failed: '连接视频源失败，请检查来源网络设置后重试。',
    online_cache_upstream_status: '视频源暂时无法提供文件，请稍后重试。',
    online_cache_url_expired: '视频地址已过期，请重试以重新解析地址。',
    online_cache_source_changed: '来源配置已变化，请确认配置后重试。',
    online_cache_probe_failed: '无法确认缓存文件可完整播放，请重试或选择其他线路。',
    online_cache_probe_unavailable: '服务器缺少视频检查工具，请检查 FFprobe 配置。',
    online_cache_action_unavailable: '任务状态已变化，请刷新后再操作。',
    online_cache_retry_limit: '一次最多重试 20000 项，请用批量选择分批重试。',
    online_cache_delete_failed: '缓存文件未能完全删除，请检查目录权限后重试。',
    online_cache_episode_not_found: '来源的此集已变化，请重新打开在线详情选择。',
    online_cache_line_not_found: '来源的此线路已变化，请重新打开在线详情选择。',
    online_cache_no_episodes: '没有可缓存的集数，请重新选择。',
    provider_not_found: '此内容已从来源移除，无法继续缓存。',
    provider_episode_not_found: '此集已从来源移除，请重新选择。',
    online_source_disabled: '来源已停用，已有完整缓存仍可播放。',
    online_cache_unsupported: '此视频暂不支持完整缓存，请选择其他线路。',
  })[typeof error === 'string' ? error : error?.code] || '缓存操作未完成，请检查网络和磁盘后重试。'
}
export function onlineRetrySummary(results) {
  const failures = results.filter(row => !row.retried)
  const count = results.length - failures.length
  if (!failures.length) return `已重新排队 ${count} 项。`
  const reasons = [...new Set(failures.map(row => onlineCacheError(row.error_code)))]
  return `已重新排队 ${count} 项，${failures.length} 项未加入。 ${reasons.join(' ')}`
}
export function onlineCacheMovieEntry(detail, line) {
  if (detail?.item.kind !== 'movie' || line?.entries.length !== 1) return null
  const [entry] = line.entries
  return onlineEntryPlayable(entry, detail.item.id, line.id) && entry.identity.kind === 'movie'
    && entry.identity.source_id === detail.source.id ? entry : null
}
function cacheIdentityKey(identity) {
  try { return onlineIdentityKey(identity) } catch { return null }
}
export function onlineCachedEntry(entries, identity) {
  const key = cacheIdentityKey(identity)
  return key && entries?.find(entry => cacheIdentityKey(entry?.identity) === key) || null
}
// Build once per snapshot so matching every episode doesn't scan the entire queue each time.
export function indexOnlineCacheEntries(entries) {
  const indexed = new Map()
  for (const entry of entries || []) {
    const key = cacheIdentityKey(entry?.identity)
    if (key && !indexed.has(key)) indexed.set(key, entry)
  }
  return identity => indexed.get(cacheIdentityKey(identity)) || null
}
export function onlineCacheProgress(entry) {
  if (entry.state === 'ready') return 1
  if (Number.isFinite(entry.total_bytes) && entry.total_bytes > 0 && Number.isFinite(entry.downloaded_bytes))
    return Math.min(1, Math.max(0, entry.downloaded_bytes / entry.total_bytes))
  // A single file of unknown size stays at 0/1 until it is fully written.
  if (Number.isFinite(entry.total_resources) && entry.total_resources > 1 && Number.isFinite(entry.completed_resources))
    return Math.min(1, Math.max(0, entry.completed_resources / entry.total_resources))
  return null
}
export function onlineCachePercent(entry) {
  const progress = onlineCacheProgress(entry)
  if (progress === null) return ''
  if (progress === 1) return entry.state === 'downloading' ? '收尾中' : '100%'
  if (progress > 0 && progress < .01) return '<1%'
  return Math.min(99, Math.floor(progress * 100 + 1e-8)) + '%'
}
function checkedEntry(entry) {
  if (!entry || !opaque(entry.id) || !states.has(entry.state) || typeof entry.label !== 'string') throw new Error('invalid cache response')
  validateOnlineIdentity(entry.identity)
  return entry
}
function checkedDetail(value, expectedItem = '', expectedSource = '') {
  if (!/^itm_[0-9a-f]{32}$/.test(value?.detail?.item?.id) || !/^src_[0-9a-f]{32}$/.test(value.detail.source?.id)
    || expectedItem && value.detail.item.id !== expectedItem || expectedSource && value.detail.source.id !== expectedSource
    || !Array.isArray(value.detail.lines)) throw new Error('invalid cache response')
  return checkedEntries(value, value.detail.item.id, value.detail.source.id)
}
function checkedEntries(value, item, source) {
  if (!Array.isArray(value?.entries)) throw new Error('invalid cache response')
  value.entries.forEach(entry => {
    checkedEntry(entry)
    if (entry.identity.item_id !== item || entry.identity.source_id !== source) throw new Error('invalid cache response')
  })
  return value
}

// Reads may be replaced. Mutations keep their own controller until completion;
// leaving a viewing scope invalidates both, including late authorization replies.
export function createOnlineCacheClient({ request = api, authorize = async () => true } = {}) {
  let generation = 0, pending = null, closed = false
  const mutations = new Set()
  async function read(path, parse) {
    if (closed) return null
    const turn = ++generation
    pending?.abort()
    const controller = pending = new AbortController()
    try {
      const value = await request('/api/online/cache' + path, { signal: controller.signal, timeout: 15000 })
      return !closed && generation === turn && !controller.signal.aborted ? parse(value) : null
    } catch (error) { if (!closed && generation === turn && !controller.signal.aborted) throw error; return null }
    finally { if (pending === controller) pending = null }
  }
  async function mutate(path, body) {
    if (closed) return null
    const controller = new AbortController()
    mutations.add(controller)
    try {
      if (!await authorize() || controller.signal.aborted || closed) return null
      const result = await request('/api/online/cache' + path, { method: 'POST', body: JSON.stringify(body),
        signal: controller.signal, silentViewing: true, timeout: 30000 })
      return !closed && !controller.signal.aborted ? result : null
    } catch (error) { if (!closed && !controller.signal.aborted) throw error; return null }
    finally { mutations.delete(controller) }
  }
  function id(value) { if (!opaque(value)) throw new Error('invalid cache identity'); return encodeURIComponent(value) }
  function cancelRead() { generation++; pending?.abort(); pending = null }
  function cancel() { cancelRead(); mutations.forEach(controller => controller.abort()) }
  return {
    list: () => read('/items?include_storage=false', value => {
      if (!Array.isArray(value?.items)) throw new Error('invalid cache response')
      value.items.forEach(item => {
        if (!opaque(item?.item_id)) throw new Error('invalid cache response')
        checkedEntries(item, item.item_id, item.source_id)
      })
      return value
    }),
    storage: () => read('/storage', value => {
      if (typeof value?.ok !== 'boolean') throw new Error('invalid cache storage response')
      return value
    }),
    detail: item => read('/items/' + id(item), value => checkedDetail(value, item)),
    progress: (item, source) => read('/items/' + id(item) + '/progress', value => {
      if (value?.item_id !== item) throw new Error('invalid cache response')
      return checkedEntries(value, item, source)
    }),
    async lookup(source, external) {
      try { return await read('/lookup?' + new URLSearchParams({ source_id: source, external_id: external }), value => checkedDetail(value, '', source)) }
      catch (error) { if (error.status === 404) return null; throw error }
    },
    async enqueue(selection) {
      const result = await mutate('/tasks', selection)
      if (result) checkedEntries({ entries: result.tasks }, selection.item_id, selection.source_id)
      return result
    },
    action: (task, action) => { if (!['pause', 'resume', 'retry'].includes(action)) throw new Error('invalid cache action'); return mutate('/tasks/' + id(task) + '/actions', { action }) },
    async retryFailed(entries) {
      const ids = [...new Set(entries.filter(entry => entry.state === 'failed').map(entry => entry.task_id || entry.id))]
      if (!ids.length || ids.some(value => !opaque(value))) throw new Error('invalid cache selection')
      if (ids.length > 20000) throw Object.assign(new Error('too many cache tasks'), { code: 'online_cache_retry_limit' })
      const result = await mutate('/tasks/retry', { ids })
      if (!result) return null
      if (!Array.isArray(result.results) || result.results.length !== ids.length
        || result.results.some((row, i) => row?.id !== ids[i] || typeof row.retried !== 'boolean' || typeof row.error_code !== 'string'))
        throw new Error('invalid cache response')
      return result.results
    },
    remove: ids => { if (!Array.isArray(ids) || !ids.length || ids.some(value => !opaque(value))) throw new Error('invalid cache selection'); return mutate('/entries/delete', { ids: [...new Set(ids)] }) },
    cancelRead, cancel, close() { closed = true; cancel() },
  }
}
