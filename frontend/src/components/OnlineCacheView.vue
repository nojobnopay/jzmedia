<template>
  <section class="online-cache" aria-label="本地缓存" data-online-cache-view>
    <div class="online-cache-tools online-cache-nav">
      <JzButton variant="ghost" icon="arrow-left" @click="$emit('back')">返回在线浏览</JzButton>
      <JzButton variant="ghost" icon="refresh" :loading="loading === 'refresh'" @click="refresh">刷新缓存</JzButton>
    </div>
    <header class="online-cache-heading">
      <h1 ref="title" tabindex="-1">本地缓存</h1>
      <span v-if="items.length">{{ items.length }} 部</span>
      <JzButton v-if="items.length" size="compact" :disabled="busy" @click="toggleSelection">{{ bulk ? '取消选择' : '批量选择' }}</JzButton>
    </header>
    <div class="online-cache-storage" :aria-busy="storageLoading" data-online-cache-storage>
      <span>服务器磁盘 · 家庭共享</span>
      <p v-if="storageError" role="status">{{ storageError }}</p>
      <p v-else-if="storage">
        <span>已用 {{ onlineCacheBytes(storage.used_bytes) }}</span> · <span>可用 {{ onlineCacheBytes(storage.available_bytes) }}</span> · <span>保留 {{ onlineCacheBytes(storage.min_free_bytes) }}</span>
        <template v-if="!storage.ok"> · {{ onlineCacheError(storage.error_code) }}</template>
        <template v-else-if="storage.available_bytes < storage.min_free_bytes"> · 可用空间不足，请清理缓存。</template>
      </p>
      <p v-else-if="storageLoading" role="status">正在读取缓存容量…</p>
      <JzButton v-if="storageError || storage?.ok === false" variant="ghost" size="compact" :loading="storageLoading" @click="loadStorage()">重试读取容量</JzButton>
    </div>
    <p v-if="loaded && !enabled" class="online-scope" role="status" data-online-cache-disabled>在线点播已关闭，可删除缓存；重新启用后观看。</p>
    <p v-if="loaded && listError" class="online-cache-error" role="alert" data-online-cache-error>更新缓存列表失败。{{ listError }}</p>
    <OnlineSkeleton v-if="!loaded && !listError" label="正在读取本地缓存…" />
    <EmptyState v-else-if="!loaded" state="error" title="本地缓存读取失败" :text="listError" data-online-cache-error retry @retry="refresh" />
    <EmptyState v-else-if="!items.length" state="empty" title="还没有本地缓存" :text="enabled ? '打开在线详情，选择线路后点“缓存电影”或“缓存剧集”。' : '在线点播已关闭，重新启用后可添加缓存。'"><JzButton @click="$emit('back')">浏览在线内容</JzButton></EmptyState>
    <template v-else>
      <div v-if="bulk" class="online-cache-tools">
        <JzButton :disabled="busy" @click="selectAll">全选</JzButton>
        <JzButton :disabled="busy || !selected.length" @click="selected = []">清空选择</JzButton>
        <JzButton :disabled="busy || !selected.length" icon="trash" @click="confirmDelete(selected)">删除所选 {{ selected.length }} {{ batchUnit }}</JzButton>
      </div>
      <div class="grid online-cache-items" :aria-busy="loading === 'refresh'">
        <OnlineCacheCard v-for="item in items" :key="item.item_id" :item="item" :enabled="enabled" :retry-key="posterRetry"
          :selecting="bulk" :selected="selectedIds" @select="selectItem" @manage="manage(item)" @detail="openDetail" />
      </div>
    </template>
    <JzDialog v-if="managed" size="large" :title="managed.title" :busy="busy" :focus-active="!viewing.prompt" :class="{ 'online-cache-paged': pages > 1 }"
      data-online-cache-management @close="managedId = ''">
      <div class="online-cache-manager">
        <div class="online-cache-manager-top">
          <p class="online-cache-manager-info">
            <span :style="{ visibility: jumpError ? 'hidden' : undefined }">{{ managed.source_name }} · {{ managed.ready_count }} / {{ managed.total_count }} {{ managed.kind === 'movie' ? '条线路' : '集' }}已缓存 · <span>{{ onlineCacheBytes(managedBytes) }}</span></span>
            <span v-if="jumpError" class="online-cache-error" role="alert">{{ jumpError }}</span>
          </p>
          <JzButton size="compact" :disabled="busy" data-online-cache-edit @click="toggleEditing">{{ bulk ? '完成' : editing ? '取消管理' : '管理' }}</JzButton>
        </div>
        <div class="online-cache-tools">
          <nav v-if="pages > 1" class="online-cache-pages" aria-label="缓存分页">
            <JzButton aria-label="上一页" title="上一页" :disabled="!page" @click="changePage(page - 1)">
              <AppIcon name="chevron-left" :size="16" /><span>上一页</span>
            </JzButton>
            <select aria-label="缓存条目范围" :value="page" @change="changePage(Number($event.target.value))">
              <option v-for="n in pages" :key="n" :value="n - 1">{{ (n - 1) * size + 1 }}–{{ Math.min(n * size, displayed.length) }}</option>
            </select>
            <JzButton aria-label="下一页" title="下一页" :disabled="page === pages - 1" @click="changePage(page + 1)">
              <span>下一页</span><AppIcon name="chevron-right" :size="16" />
            </JzButton>
            <span class="online-cache-page-count" aria-live="polite">{{ page + 1 }} / {{ pages }} 页</span>
          </nav>
          <div v-if="pages > 1 && managed.kind !== 'movie'" class="online-cache-jump">
            <input :value="jump" type="text" inputmode="numeric" maxlength="8" aria-label="定位集号"
              :aria-invalid="!!jumpError" placeholder="集号" data-online-cache-jump
              @input="jump = $event.target.value; jumpError = ''" @keydown.enter.prevent="locate" />
            <JzButton data-online-cache-go :disabled="!jump.trim()" @click="locate">跳转</JzButton>
          </div>
          <label v-if="failedOnly || failedEntries.length" class="online-cache-filter">
            <input v-model="failedOnly" type="checkbox" />只看失败（{{ failedEntries.length }}）
          </label>
        </div>
        <p v-if="listError" class="online-cache-error" role="alert">{{ listError }} <JzButton size="compact" @click="refresh">刷新缓存</JzButton></p>
        <p v-if="actionError" class="online-cache-error" role="alert">{{ actionError }}</p>
        <p v-if="!displayed.length" role="status">没有失败任务。</p>
        <div v-else ref="grid" class="online-cache-episode-list" :class="{ 'has-lines': multipleLines && managed.kind !== 'movie' }">
          <OnlineCacheButton v-for="(entry, index) in visibleEntries" :key="entry.id" :entry="entry" :name="entryName(entry)"
            :data-located="entry.id === highlight || undefined" @focus="remember(page * size + index)"
            :enabled="enabled" :busy="busy" :multiple-lines="multipleLines" :editing="editing" :selected="selectedIds.has(entry.id)"
            @select="selectItem([entry.id], !selectedIds.has(entry.id))" @play="openDetail(managed, entry)" @action="action(entry, $event)" />
        </div>
        <p v-if="!editing && failureNote" class="online-cache-issue">{{ failureNote }}</p>
      </div>
      <template v-if="editing" #footer>
        <JzButton variant="ghost" :disabled="busy || !deletableIds.length" @click="selectItem(deletableIds, !allSelected)">{{ allSelected ? '取消全选' : '全选' }}</JzButton>
        <JzButton :disabled="busy || !managedSelected.length" icon="trash" @click="deleteSelection">删除所选 {{ managedSelected.length }} {{ managed.kind === 'movie' ? '项' : '集' }}</JzButton>
      </template>
    </JzDialog>
    <JzDialog v-if="deleting" title="删除本地缓存" :busy="busy" :focus-active="!viewing.prompt" @close="deleting = null">
      <div class="online-cache-confirm"><p>{{ deleting.label ? '即将删除“' + deleting.label + '”的缓存。' : '即将删除所选缓存。' }}</p><p>共 {{ deleting.ids.length }} {{ deleting.unit }}，占用 {{ onlineCacheBytes(deleting.bytes) }}。</p><p>删除服务器上的缓存文件并取消对应下载任务，同一服务器的其他设备也会失去这些缓存。删除正在播放的内容会停止相关设备的播放。观看记录会保留。</p><p v-if="deleteError" class="online-cache-error" role="alert">{{ deleteError }}</p></div>
      <template #footer><JzButton :disabled="busy" @click="deleting = null">保留缓存</JzButton><JzButton variant="danger" icon="trash" :loading="busy" :disabled="busy" data-online-cache-delete-confirm @click="remove">确认删除 {{ deleting.ids.length }} {{ deleting.unit }}</JzButton></template>
    </JzDialog>
  </section>
</template>
<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { ensureManagement, refreshViewing, viewing } from '../viewing.js'
import { createOnlineCacheClient, onlineCacheBytes, onlineCacheError } from '../onlineCache.js'
import { useCachePages } from '../useCachePages.js'
import AppIcon from './AppIcon.vue'
import JzButton from './JzButton.vue'
import JzDialog from './JzDialog.vue'
import EmptyState from './EmptyState.vue'
import OnlineCacheButton from './OnlineCacheButton.vue'
import OnlineCacheCard from './OnlineCacheCard.vue'
import OnlineSkeleton from './OnlineSkeleton.vue'
import '../styles/onlineCache.css'
const props = defineProps({ active: { type: Boolean, default: true }, initialList: { type: Object, default: null } })
const emit = defineEmits(['back', 'detail', 'changed', 'listed'])
const items = shallowRef(props.initialList?.items || []), enabled = ref(props.initialList?.enabled !== false)
const loaded = ref(!!props.initialList), loading = ref(''), listError = ref('')
const storage = ref(null), storageLoading = ref(false), storageError = ref(''), actionError = ref('')
const selected = ref([]), busy = ref(false), deleting = ref(null), deleteError = ref(''), title = ref(null)
const bulk = ref(false), managedId = ref(''), failedOnly = ref(false), posterRetry = ref(0)
const selectedIds = computed(() => new Set(selected.value))
const batchUnit = computed(() => items.value.some(item => item.kind === 'movie'
  && item.entries.some(entry => selectedIds.value.has(entry.id))) ? '项' : '集')
const editing = ref(false)
const managed = computed(() => props.active && managedId.value && items.value.find(item => item.item_id === managedId.value))
const managedEntries = computed(() => managed.value?.entries || [])
const failedEntries = computed(() => managedEntries.value.filter(entry => entry.state === 'failed'))
const displayed = computed(() => failedOnly.value ? failedEntries.value : managedEntries.value)
const { grid, size, page, pages, visibleEntries, changePage, remember, jump, jumpError, highlight, locate, anchors }
  = useCachePages(managedId, displayed, failedOnly)
const multipleLines = computed(() => managedEntries.value.some(entry => entry.identity.line_id !== managedEntries.value[0].identity.line_id))
const failureNote = computed(() => {
  if (!failedOnly.value && failedEntries.value.length !== managedEntries.value.length) return ''
  const failed = failedEntries.value
  const code = failed[0]?.error_code
  return code && failed.every(entry => entry.error_code === code) ? onlineCacheError(code) : ''
})
const deletableIds = computed(() => displayed.value.filter(entry => entry.state !== 'deleting').map(entry => entry.id))
const managedSelected = computed(() => deletableIds.value.filter(id => selectedIds.value.has(id)))
const allSelected = computed(() => !!deletableIds.value.length && managedSelected.value.length === deletableIds.value.length)
const managedBytes = computed(() => totalBytes(managedEntries.value))
let disposed = false, timer = null, listGeneration = 0, storageGeneration = 0, storageStartedAt = -Infinity
const client = createOnlineCacheClient({ authorize: async () => {
  await refreshViewing()
  if (disposed || !props.active) return false
  const authorized = !viewing.enabled || viewing.management_unlocked || await ensureManagement()
  return authorized && !disposed && props.active
} })
const storageClient = createOnlineCacheClient()
function manage(item) {
  managedId.value = item.item_id
  editing.value = bulk.value
  failedOnly.value = false
  actionError.value = ''
}
// Only the explicit poster-wall batch mode carries selections between titles.
watch(managedId, id => {
  if (!id && !bulk.value) selected.value = []
})
function toggleEditing() {
  if (bulk.value) { managedId.value = ''; return }
  selected.value = []
  editing.value = !editing.value
}
function deleteSelection() {
  const ids = managedSelected.value
  const entry = ids.length === 1 && managedEntries.value.find(entry => entry.id === ids[0])
  confirmDelete(ids, entry ? managed.value.title + ' · ' + entryName(entry) : managed.value.title)
}
function entryName(entry) {
  return managed.value.kind === 'movie' ? entry.line_label : [entry.label, entry.line_label].filter(Boolean).join(' · ')
}
async function openDetail(item, entry) {
  if (managedId.value) {
    // Return focus to the card before the parent saves the navigation origin.
    managedId.value = ''
    await nextTick()
    if (!props.active || disposed) return
  }
  emit('detail', item, entry)
}
function toggleSelection() {
  bulk.value = !bulk.value
  selected.value = []
}
function selectItem(ids, checked) {
  const next = new Set(selected.value)
  for (const id of ids) {
    if (checked) next.add(id)
    else next.delete(id)
  }
  selected.value = [...next]
}
watch(items, current => {
  const ids = new Set(current.map(item => item.item_id))
  if (!ids.has(managedId.value)) managedId.value = ''
  if (!ids.size) bulk.value = false
  for (const id of anchors.keys()) if (id !== 'failed' && !ids.has(id)) anchors.delete(id)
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
      const ids = new Set(value.items.flatMap(item => item.entries.filter(entry => entry.state !== 'deleting').map(entry => entry.id)))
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
  posterRetry.value++
  void load({ replace: true, refreshStorage: true })
}
async function action(entry, operation) {
  if (busy.value || !enabled.value && operation !== 'pause') return
  busy.value = true; actionError.value = ''; schedule()
  try { const result = await client.action(entry.task_id || entry.id, operation); if (result && !disposed) { emit('changed'); await load({ replace: true }) } }
  catch (problem) { if (!disposed) actionError.value = onlineCacheError(problem) }
  finally { if (!disposed) { busy.value = false; schedule() } }
}
function totalBytes(entries) {
  return entries.reduce((sum, entry) => sum + (Number.isFinite(entry.downloaded_bytes) ? Math.max(0, entry.downloaded_bytes) : 0), 0)
}
function deletion(ids, label) {
  const targets = new Set(ids)
  const entries = items.value.flatMap(item => item.entries.filter(entry => targets.has(entry.id)))
  const unit = entries.some(entry => entry.identity.kind === 'movie') ? '项' : '集'
  return { ids: [...targets], label, bytes: totalBytes(entries), unit }
}
function confirmDelete(ids, label = '') {
  if (busy.value || !ids.length) return
  clearTimeout(timer)
  deleting.value = deletion(ids, label)
  deleteError.value = ''
}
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
    if (failures.length) {
      deleting.value = deletion(failures.map(row => row.id), selection.label)
      deleteError.value = [...new Set(failures.map(row => onlineCacheError(row.error_code)))].join(' ')
    } else {
      deleting.value = null
      await nextTick()
      if (!managed.value && !globalThis.document?.activeElement?.closest?.('[data-online-cache-view]')) title.value?.focus?.({ preventScroll: true })
    }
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
watch(() => props.active, active => {
  if (!active) { managedId.value = ''; deleting.value = null }
  visibilityChanged()
})
watch(deleting, schedule)
onMounted(() => { visibilityChanged(); globalThis.document?.addEventListener?.('visibilitychange', visibilityChanged) })
onUnmounted(() => { disposed = true; clearTimeout(timer); client.close(); storageClient.close(); globalThis.document?.removeEventListener?.('visibilitychange', visibilityChanged) })
defineExpose({ focus: () => title.value?.focus?.({ preventScroll: true }) })
</script>
