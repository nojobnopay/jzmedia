<template>
  <section class="online-cache" aria-label="本地缓存" data-online-cache-view>
    <JzButton variant="ghost" icon="arrow-left" @click="$emit('back')">返回在线浏览</JzButton>
    <header class="online-cache-heading"><div><h1 ref="title" tabindex="-1">本地缓存</h1><p class="online-scope">服务器磁盘 · 家庭共享；完整缓存可直接播放。</p></div><JzButton icon="refresh" :loading="loading === 'refresh'" @click="refresh">刷新缓存</JzButton></header>
    <p v-if="loaded && !enabled" class="online-scope" role="status" data-online-cache-disabled>在线点播已关闭，可删除缓存；重新启用后观看。</p>
    <div v-if="storage || storageLoading || storageError" class="online-cache-storage" :aria-busy="storageLoading" data-online-cache-storage>
      <p v-if="storageError" role="status">{{ storageError }}</p>
      <p v-else-if="storage">已用 {{ onlineCacheBytes(storage.used_bytes) }} · 磁盘可用 {{ onlineCacheBytes(storage.available_bytes) }} · 保留空间 {{ onlineCacheBytes(storage.min_free_bytes) }}<span v-if="!storage.ok">；{{ onlineCacheError(storage.error_code) }}</span><span v-else-if="storage.available_bytes < storage.min_free_bytes">；可用空间不足，请清理缓存。</span></p>
      <p v-else role="status">正在读取缓存容量…</p>
      <JzButton v-if="storageError || storage?.ok === false" variant="ghost" size="compact" :loading="storageLoading" @click="loadStorage()">重试读取容量</JzButton>
    </div>
    <p v-if="loaded && listError" class="online-cache-error" role="alert" data-online-cache-error>更新缓存列表失败。{{ listError }}</p>
    <p v-if="actionError" class="online-cache-error" role="alert">{{ actionError }}</p>
    <OnlineSkeleton v-if="!loaded && !listError" variant="records" label="正在读取本地缓存…" />
    <EmptyState v-else-if="!loaded" state="error" title="本地缓存读取失败" :text="listError" data-online-cache-error retry @retry="refresh" />
    <EmptyState v-else-if="!items.length" state="empty" title="还没有本地缓存" :text="enabled ? '打开在线详情，选择线路后点“缓存电影”或“缓存剧集”。' : '在线点播已关闭，重新启用后可添加缓存。'"><JzButton @click="$emit('back')">浏览在线内容</JzButton></EmptyState>
    <template v-else>
      <div class="online-cache-tools"><JzButton :disabled="busy || !selected.length" icon="trash" @click="confirmDelete(selected)">删除所选 {{ selected.length }} {{ batchUnit }}</JzButton><JzButton :disabled="busy" @click="selectAll">全选</JzButton><JzButton :disabled="busy || !selected.length" @click="selected = []">清空选择</JzButton></div>
      <div class="online-cache-items" :aria-busy="loading === 'refresh'">
        <article v-for="item in items" :key="item.item_id" class="online-cache-item" :data-online-cache-item="item.item_id">
          <header class="online-cache-item-heading">
            <OnlineArtwork :path="item.poster_path || ''" :title="item.title" />
            <div class="online-cache-item-summary"><h2>{{ item.title }}</h2><p data-online-cache-summary>{{ summaries.get(item.item_id) }}</p><JzButton icon="play" :data-online-cache-detail="item.item_id" @click="$emit('detail', item)">{{ item.kind === 'movie' ? '打开缓存电影' : '打开缓存剧集' }}</JzButton></div>
            <div class="online-cache-tools">
              <JzButton v-if="item.entries.length > 1" variant="ghost" :icon="isExpanded(item) ? 'chevron-up' : 'chevron-down'"
                :aria-expanded="isExpanded(item)" :aria-controls="'cache-episodes-' + item.item_id"
                :aria-label="toggleLabel(item) + ' ' + item.title"
                :data-online-cache-toggle="item.item_id" @click="toggleExpanded(item.item_id)">{{ toggleLabel(item) }}</JzButton>
              <JzButton v-if="item.kind !== 'movie' || item.entries.length > 1" icon="trash" :disabled="busy" :aria-label="(item.kind === 'movie' ? '删除全部线路缓存 ' : '删除整剧缓存 ') + item.title" @click="confirmDelete(item.entries.map(entry => entry.id), item.title)">{{ item.kind === 'movie' ? '删除全部线路' : '删除整剧' }}</JzButton>
            </div>
          </header>
          <div :id="'cache-episodes-' + item.item_id" class="online-cache-episode-list" :hidden="!isExpanded(item)">
            <template v-if="isExpanded(item)">
              <JzField v-if="groupsByItem.get(item.item_id).length > 1" :id="'cache-group-' + item.item_id" label="缓存条目范围">
                <template #default="field">
                  <select :id="field.id" :value="selectedGroup(item)?.index" @change="groupIndices.set(item.item_id, Number($event.target.value))">
                    <option v-for="group in groupsByItem.get(item.item_id)" :key="group.index" :value="group.index">{{ group.label }}</option>
                  </select>
                </template>
              </JzField>
              <div v-for="row in selectedGroup(item)?.entries" :key="row.entry.id" class="online-cache-entry" :data-online-cache-entry="row.entry.id">
                <label><input v-model="selected" type="checkbox" :value="row.entry.id" :disabled="busy || row.entry.state === 'deleting'" :aria-label="'选择 ' + item.title + ' ' + row.entry.label" /><span class="sr-only">选择</span></label>
                <div class="online-cache-entry-info"><p><strong>{{ row.entry.label }}</strong> · {{ row.entry.line_label }} · <span :data-online-cache-state="row.entry.state">{{ onlineCacheState(row.entry.state) }}</span></p>
                  <progress v-if="row.entry.state === 'downloading' || row.entry.state === 'queued'" :value="onlineCacheProgress(row.entry) ?? undefined" max="1" :aria-label="row.entry.label + ' 缓存进度'" />
                  <p class="online-cache-progress-text">{{ onlineCacheBytes(row.entry.downloaded_bytes) }}<span v-if="row.entry.total_bytes"> / {{ onlineCacheBytes(row.entry.total_bytes) }}</span><span v-if="row.entry.total_resources"> · {{ row.entry.completed_resources }} / {{ row.entry.total_resources }} 个资源</span><span v-if="row.entry.state === 'downloading'"> · {{ onlineCacheBytes(row.entry.speed_bytes_per_second || 0) }}/s</span></p>
                  <p v-if="row.entry.error_code" class="online-cache-error">{{ onlineCacheError(row.entry.error_code) }}</p>
                </div>
                <div class="online-cache-entry-actions">
                  <JzButton v-if="row.entry.state === 'ready'" icon="play" :disabled="busy || !enabled" :data-online-cache-play="row.entry.id" @click="$emit('detail', item, row.entry)">播放</JzButton>
                  <JzButton v-if="['queued', 'downloading'].includes(row.entry.state)" :disabled="busy" @click="action(row.entry, 'pause')">暂停</JzButton>
                  <JzButton v-if="row.entry.state === 'paused'" :disabled="busy || !enabled" @click="action(row.entry, 'resume')">继续缓存</JzButton>
                  <JzButton v-if="row.entry.state === 'failed'" icon="refresh" :disabled="busy || !enabled" @click="action(row.entry, 'retry')">重试</JzButton>
                  <JzButton icon="trash" :disabled="busy || row.entry.state === 'deleting'" :aria-label="'删除缓存 ' + (item.kind === 'movie' ? item.title + ' ' + row.entry.line_label : row.entry.label)" @click="confirmDelete([row.entry.id], item.title + ' · ' + (item.kind === 'movie' ? row.entry.line_label : row.entry.label))">删除</JzButton>
                </div>
              </div>
            </template>
          </div>
        </article>
      </div>
    </template>
    <JzDialog v-if="deleting" title="删除本地缓存" :busy="busy" :focus-active="!viewing.prompt" @close="deleting = null">
      <div class="online-cache-confirm"><p>{{ deleting.label ? '即将删除“' + deleting.label + '”的缓存。' : '即将删除所选缓存。' }}</p><p>共 {{ deleting.ids.length }} {{ batchUnit }}，占用 {{ onlineCacheBytes(deleting.bytes) }}。</p><p>删除服务器上的缓存文件并取消对应下载任务，同一服务器的其他设备也会失去这些缓存。删除正在播放的内容会停止相关设备的播放。观看记录会保留。</p><p v-if="deleteError" class="online-cache-error" role="alert">{{ deleteError }}</p></div>
      <template #footer><JzButton :disabled="busy" @click="deleting = null">保留缓存</JzButton><JzButton variant="danger" icon="trash" :loading="busy" :disabled="busy" data-online-cache-delete-confirm @click="remove">确认删除 {{ deleting.ids.length }} {{ batchUnit }}</JzButton></template>
    </JzDialog>
  </section>
</template>
<script setup>
import { computed, nextTick, onMounted, onUnmounted, reactive, ref, shallowRef, watch } from 'vue'
import { ensureManagement, refreshViewing, viewing } from '../viewing.js'
import { createOnlineCacheClient, onlineCacheBytes, onlineCacheError, onlineCacheState, onlineCacheProgress } from '../onlineCache.js'
import { onlineEpisodeGroups } from '../onlineEpisodes.js'
import JzButton from './JzButton.vue'
import JzDialog from './JzDialog.vue'
import JzField from './JzField.vue'
import EmptyState from './EmptyState.vue'
import OnlineArtwork from './OnlineArtwork.vue'
import OnlineSkeleton from './OnlineSkeleton.vue'
import '../styles/onlineCache.css'
const props = defineProps({ active: { type: Boolean, default: true }, initialList: { type: Object, default: null } })
const emit = defineEmits(['back', 'detail', 'changed', 'listed'])
const items = shallowRef(props.initialList?.items || []), enabled = ref(props.initialList?.enabled !== false)
const loaded = ref(!!props.initialList), loading = ref(''), listError = ref('')
const storage = ref(null), storageLoading = ref(false), storageError = ref(''), actionError = ref('')
const selected = ref([]), busy = ref(false), deleting = ref(null), deleteError = ref(''), title = ref(null)
const expandedItems = reactive(new Set()), groupIndices = reactive(new Map())
const batchUnit = computed(() => items.value.some(item => item.kind === 'movie') ? '项' : '集')
const summaryStates = ['downloading', 'queued', 'paused', 'failed', 'deleting']
const summaries = computed(() => new Map(items.value.map(item => {
  const counts = new Map()
  for (const entry of item.entries) counts.set(entry.state, (counts.get(entry.state) || 0) + 1)
  const unit = item.kind === 'movie' ? '条线路' : '集'
  const statuses = summaryStates.filter(state => counts.has(state)).map(state => `${counts.get(state)} ${unit}${onlineCacheState(state)}`)
  const summary = [item.source_name, `${item.ready_count} / ${item.total_count} ${unit}已缓存`, ...statuses]
  return [item.item_id, summary.filter(Boolean).join(' · ')]
})))
const groupsByItem = computed(() => new Map(items.value.filter(isExpanded).map(item => [item.item_id, onlineEpisodeGroups(item.entries)])))
let disposed = false, timer = null, listGeneration = 0, storageGeneration = 0, storageStartedAt = -Infinity
const client = createOnlineCacheClient({ authorize: async () => {
  await refreshViewing()
  if (disposed || !props.active) return false
  const authorized = !viewing.enabled || viewing.management_unlocked || await ensureManagement()
  return authorized && !disposed && props.active
} })
const storageClient = createOnlineCacheClient()
function isExpanded(item) { return item.entries.length <= 1 || expandedItems.has(item.item_id) }
function toggleLabel(item) { return (isExpanded(item) ? '收起' : '展开') + (item.kind === 'movie' ? '线路' : '分集') }
function toggleExpanded(id) {
  if (expandedItems.has(id)) expandedItems.delete(id)
  else expandedItems.add(id)
}
function selectedGroup(item) {
  const groups = groupsByItem.value.get(item.item_id)
  return groups[groupIndices.get(item.item_id)] || groups[0]
}
watch(items, current => {
  const ids = new Set(current.map(item => item.item_id))
  for (const id of expandedItems) if (!ids.has(id)) expandedItems.delete(id)
  for (const id of groupIndices.keys()) if (!ids.has(id)) groupIndices.delete(id)
})
function selectAll() { selected.value = items.value.flatMap(item => item.entries.filter(entry => entry.state !== 'deleting').map(entry => entry.id)) }
function canRead() { return !disposed && props.active && !globalThis.document?.hidden }
function currentList(turn) { return listGeneration === turn && canRead() }
function accessDenied(problem) { return problem?.status === 401 || problem?.status === 403 }
function clearDeniedView() {
  listGeneration++; storageGeneration++
  client.cancel(); storageClient.cancelRead()
  items.value = []; loaded.value = false; selected.value = []; deleting.value = null
  storage.value = null; storageLoading.value = false; storageStartedAt = -Infinity
  loading.value = ''; storageError.value = ''; actionError.value = ''
  listError.value = '当前观看身份无法读取本地缓存，请检查观看模式后重试。'
  emit('listed', null)
  schedule()
}
function transientReadError(problem) {
  return problem instanceof TypeError || problem?.name === 'TimeoutError'
    || problem?.status === 408 || problem?.status >= 500 && problem.status < 600
}
function listFailureText(problem) {
  if (problem?.name === 'TimeoutError' || problem?.code === 'online_cache_request_timeout') return '读取本地缓存超时，请重试。'
  if (transientReadError(problem)) return '暂时无法读取本地缓存，请重试。'
  return onlineCacheError(problem)
}
function schedule() {
  clearTimeout(timer); timer = null
  if (canRead() && !listError.value && !busy.value && !deleting.value
    && items.value.some(item => item.entries.some(entry => ['queued', 'downloading', 'deleting'].includes(entry.state)))) {
    timer = setTimeout(() => { void load({ background: true }) }, 2000)
  }
}
async function readList(turn) {
  try { return await client.list() }
  catch (problem) {
    if (!currentList(turn) || !transientReadError(problem)) throw problem
    await new Promise(resolve => setTimeout(resolve, 400))
    return currentList(turn) ? client.list() : null
  }
}
async function load({ replace = false, refreshStorage = false, background = false } = {}) {
  if (!canRead() || loading.value && !replace) return
  clearTimeout(timer); timer = null
  const turn = ++listGeneration
  loading.value = background ? 'poll' : 'refresh'
  listError.value = ''
  try {
    const value = await readList(turn)
    if (!value || !currentList(turn)) return
    items.value = value.items; enabled.value = value.enabled !== false; loaded.value = true; emit('listed', value)
    if (selected.value.length) {
      const ids = new Set(value.items.flatMap(item => item.entries.map(entry => entry.id)))
      selected.value = selected.value.filter(id => ids.has(id))
    }
    void loadStorage({ ifDue: !refreshStorage })
  } catch (problem) {
    if (currentList(turn)) {
      if (accessDenied(problem)) clearDeniedView()
      else listError.value = listFailureText(problem)
    }
  } finally { if (currentList(turn)) { loading.value = ''; schedule() } }
}
async function loadStorage({ ifDue = false, replace = false } = {}) {
  if (!canRead() || storageLoading.value && !replace || ifDue && Date.now() - storageStartedAt < 15000) return
  const turn = ++storageGeneration
  storageStartedAt = Date.now()
  storageLoading.value = true
  try {
    const value = await storageClient.storage()
    if (value && turn === storageGeneration && canRead()) {
      storage.value = value
      storageError.value = ''
    }
  } catch (problem) {
    if (turn === storageGeneration && canRead()) {
      if (accessDenied(problem)) clearDeniedView()
      else storageError.value = '暂时无法读取缓存容量。'
    }
  } finally { if (turn === storageGeneration && canRead()) storageLoading.value = false }
}
function refresh() {
  void load({ replace: true, refreshStorage: true })
}
async function action(entry, operation) {
  if (busy.value || !enabled.value && operation !== 'pause') return
  busy.value = true; actionError.value = ''; schedule()
  try { const result = await client.action(entry.task_id || entry.id, operation); if (result && !disposed) { emit('changed'); await load({ replace: true }) } }
  catch (problem) { if (!disposed) actionError.value = onlineCacheError(problem) }
  finally { if (!disposed) { busy.value = false; schedule() } }
}
function deletionSize(ids) { const selectedIds = new Set(ids); return items.value.flatMap(item => item.entries).filter(entry => selectedIds.has(entry.id)).reduce((bytes, entry) => bytes + (Number.isFinite(entry.downloaded_bytes) && entry.downloaded_bytes >= 0 ? entry.downloaded_bytes : 0), 0) }
function confirmDelete(ids, label = '') { if (busy.value || !ids.length) return; clearTimeout(timer); deleting.value = { ids: [...ids], label, bytes: deletionSize(ids) }; deleteError.value = '' }
async function remove() {
  if (!deleting.value || busy.value) return
  const selection = deleting.value
  busy.value = true; deleteError.value = ''
  try {
    const result = await client.remove(selection.ids)
    if (!result || disposed) return
    const failures = result.results.filter(row => !row.deleted)
    storageStartedAt = -Infinity
    void loadStorage({ replace: true })
    await load({ replace: true })
    if (disposed || deleting.value !== selection) return
    emit('changed')
    if (failures.length) { const ids = failures.map(row => row.id); deleting.value = { ...selection, ids, bytes: deletionSize(ids) }; deleteError.value = failures.map(row => onlineCacheError(row.error_code)).filter((text, index, values) => values.indexOf(text) === index).join(' ') }
    else { deleting.value = null; await nextTick(); title.value?.focus?.({ preventScroll: true }) }
  } catch (problem) { if (!disposed) deleteError.value = onlineCacheError(problem) }
  finally { if (!disposed) { busy.value = false; schedule() } }
}
function visibilityChanged() {
  if (canRead()) {
    void load()
  } else {
    clearTimeout(timer); timer = null
    listGeneration++; storageGeneration++
    client.cancelRead(); storageClient.cancelRead()
    if (storageLoading.value) storageStartedAt = -Infinity
    loading.value = ''; storageLoading.value = false
  }
}
watch(() => props.active, visibilityChanged)
watch(deleting, schedule)
onMounted(() => { visibilityChanged(); globalThis.document?.addEventListener?.('visibilitychange', visibilityChanged) })
onUnmounted(() => { disposed = true; clearTimeout(timer); client.close(); storageClient.close(); globalThis.document?.removeEventListener?.('visibilitychange', visibilityChanged) })
defineExpose({ focus: () => title.value?.focus?.({ preventScroll: true }) })
</script>
