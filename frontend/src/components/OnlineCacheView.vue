<template>
  <section class="online-cache" aria-label="本地缓存" data-online-cache-view
    :style="bulk ? { '--online-cache-bar-height': batchHeight + 'px' } : undefined">
    <div class="online-cache-tools online-cache-nav">
      <JzButton variant="ghost" icon="arrow-left" :disabled="busy" @click="$emit('back')">返回在线浏览</JzButton>
      <JzButton variant="ghost" icon="refresh" :loading="loading === 'refresh'" :disabled="busy" @click="refresh">刷新缓存</JzButton>
    </div>
    <header class="online-cache-heading">
      <h1 ref="title" tabindex="-1">本地缓存</h1>
      <span v-if="items.length">{{ items.length }} 部</span>
      <div v-if="items.length" class="online-cache-tools">
        <JzButton v-if="!bulk && enabled && allFailed.length" size="compact" icon="refresh" :disabled="busy" :loading="retrying && !managed"
          data-online-cache-retry="all" @click="retry(allFailed)">重试全部失败项（{{ allFailed.length }}）</JzButton>
        <JzButton size="compact" :disabled="busy" @click="toggleSelection">{{ bulk ? '退出多选' : '批量选择' }}</JzButton>
      </div>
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
    <p v-if="loaded && listError && !bulk && !managed" class="online-cache-error" role="alert" data-online-cache-error>更新缓存列表失败，状态可能已变化。{{ listError }}</p>
    <OnlineSkeleton v-if="!loaded && !listError" label="正在读取本地缓存…" />
    <EmptyState v-else-if="!loaded" state="error" title="本地缓存读取失败" :text="listError" data-online-cache-error retry @retry="refresh" />
    <EmptyState v-else-if="!items.length" state="empty" title="还没有本地缓存" :text="enabled ? '打开在线详情，选择线路后点“缓存电影”或“缓存剧集”。' : '在线点播已关闭，重新启用后可添加缓存。'"><JzButton @click="$emit('back')">浏览在线内容</JzButton></EmptyState>
    <template v-else>
      <div v-if="bulk" ref="batchBar" class="floatbar online-cache-batch" data-online-cache-batch role="group" aria-label="缓存批量操作" :aria-busy="busy">
        <span class="online-cache-batch-count" role="status">已选 {{ selectedItems.length }} 部 · {{ selected.length }} 项</span>
        <div class="online-cache-batch-buttons">
          <JzButton v-if="enabled && allFailed.length" :disabled="busy || !selectedFailures.length" icon="refresh" :loading="retrying && !managed"
            data-online-cache-retry="selected" :aria-label="'重试所选失败项（' + selectedFailures.length + '）'"
            @click="retry(selectedFailures)"><span>重试<span class="online-cache-batch-label">所选失败项</span>（{{ selectedFailures.length }}）</span></JzButton>
          <ActionMenu label="更多" :inert="busy">
            <JzButton variant="ghost" :disabled="busy || !allSelectable.length" @click="selected = allSelectable">全选所有作品</JzButton>
            <JzButton v-if="allFailed.length" variant="ghost" :disabled="busy" @click="selected = allFailed.map(entry => entry.id)">只选失败项</JzButton>
            <JzButton variant="ghost" :disabled="busy || !selected.length" @click="selected = []">清空选择</JzButton>
            <JzButton variant="danger" :disabled="busy || !selected.length" icon="trash" @click="confirmDelete(selected)">删除所选 {{ selected.length }} {{ batchUnit }}</JzButton>
          </ActionMenu>
          <JzButton variant="ghost" :disabled="busy" aria-label="取消选择" @click="toggleSelection"><span>取消<span class="online-cache-batch-label">选择</span></span></JzButton>
        </div>
        <p v-if="!managed && retryResult" class="online-cache-result" role="status" data-online-retry-result>{{ retryResult }}</p>
        <p v-if="!managed && listError" class="online-cache-error" role="alert" data-online-cache-error>列表未更新，状态可能已变化。<JzButton size="compact" :disabled="busy" @click="refresh">重新读取</JzButton></p>
      </div>
      <p v-else-if="!managed && retryResult" class="online-cache-result" role="status" data-online-retry-result>{{ retryResult }}</p>
      <div class="grid online-cache-items" :inert="busy" :aria-busy="loading === 'refresh'" @keydown="movePosterFocus">
        <OnlineCacheCard v-for="item in items" :key="item.item_id" :item="item" :enabled="enabled" :retry-key="posterRetry"
          :selecting="bulk" :selected="selectedIds" @select="selectItem" @manage="manage(item)" @detail="openDetail" />
      </div>
    </template>
    <JzDialog v-if="managed" :size="managerSize" :title="managed.title" :busy="busy" :focus-active="!viewing.prompt" :class="{ 'online-cache-paged': pages > 1 }"
      data-online-cache-management @close="managedId = ''">
      <div class="online-cache-manager">
        <div class="online-cache-manager-top">
          <p class="online-cache-manager-info">
            <span :style="{ visibility: jumpError ? 'hidden' : undefined }">{{ managed.source_name }} · <span>{{ managed.ready_count }} / {{ managed.total_count }} {{ managed.kind === 'movie' ? '条线路' : '集' }}已缓存</span> · <span>{{ onlineCacheBytes(managedBytes) }}</span></span>
            <span v-if="jumpError" class="online-cache-error" role="alert">{{ jumpError }}</span>
          </p>
          <JzButton size="compact" :disabled="busy" data-online-cache-edit @click="toggleEditing">{{ bulk ? '完成' : editing ? '退出多选' : '多选' }}</JzButton>
        </div>
        <div class="online-cache-tools">
          <div v-if="failedOnly || failedEntries.length" class="online-cache-failures">
            <label class="online-cache-filter">
              <input v-model="failedOnly" type="checkbox" :disabled="busy" />只看失败<template v-if="editing || !enabled">（{{ failedEntries.length }}）</template>
            </label>
            <JzButton v-if="enabled && !editing && failedEntries.length" size="compact" icon="refresh" :disabled="busy" :loading="retrying"
              data-online-cache-retry="item" @click="retry(failedEntries)">重试失败项（{{ failedEntries.length }}）</JzButton>
          </div>
          <div v-if="pages > 1 && managed.kind !== 'movie'" class="jz-episode-jump online-cache-jump">
            <input :value="jump" type="text" inputmode="numeric" maxlength="8" aria-label="定位集号" :disabled="busy"
              :aria-invalid="!!jumpError" placeholder="集号" data-online-cache-jump
              @input="jump = $event.target.value; jumpError = ''" @keydown.enter.prevent="locate" />
            <JzButton variant="ghost" data-online-cache-go :disabled="busy || !jump.trim()" @click="locate">跳转</JzButton>
          </div>
          <OnlineEpisodePager v-if="pages > 1" class="online-cache-pages" cache :groups="groups" :index="page" :busy="busy" @change="changePage" />
        </div>
        <p v-if="listError" class="online-cache-error" role="alert">列表未更新，状态可能已变化。{{ listError }} <JzButton size="compact" :disabled="busy" @click="refresh">刷新缓存</JzButton></p>
        <p v-if="actionError" class="online-cache-error" role="alert">{{ actionError }}</p>
        <p v-if="retryResult" class="online-cache-result" role="status" data-online-retry-result>{{ retryResult }}</p>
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
        <div class="online-cache-selection-tools">
          <JzButton v-if="pages > 1" variant="ghost" :disabled="busy || !pageIds.length" @click="selectItem(pageIds, !pageSelected)">{{ pageSelected ? '取消本页' : '全选本页' }}</JzButton>
          <JzButton variant="ghost" :disabled="busy || !deletableIds.length" @click="selectItem(deletableIds, !allSelected)">{{ allSelected ? '取消全选' : '全选' }}{{ failedOnly ? '失败项' : managed.kind === 'movie' ? '本片' : '本剧' }}</JzButton>
        </div>
        <JzButton v-if="enabled && failedEntries.length" :disabled="busy || !selectedFailures.length" icon="refresh" :loading="retrying"
          data-online-cache-retry="selected" :aria-label="'重试所选失败项（' + selectedFailures.length + '）'"
          @click="retry(selectedFailures)"><span>重试<span class="online-cache-full-label">所选失败项</span>（{{ selectedFailures.length }}）</span></JzButton>
        <JzButton variant="danger" :disabled="busy || !managedSelected.length" icon="trash" @click="deleteSelection">删除所选 {{ managedSelected.length }} {{ managed.kind === 'movie' ? '项' : '集' }}</JzButton>
      </template>
    </JzDialog>
    <JzDialog v-if="deleting" title="删除本地缓存" :busy="busy" :focus-active="!viewing.prompt" @close="dismissDeletion">
      <OnlineCacheRemoval :selection="deleting" :error="deleteError" :show-sessions="!viewing.enabled || viewing.management_unlocked" />
      <template #footer>
        <JzButton :disabled="busy" @click="dismissDeletion">{{ deleting.unknown ? '关闭并刷新缓存' : '保留缓存' }}</JzButton>
        <JzButton v-if="!deleting.unknown" variant="danger" icon="trash" :loading="busy" :disabled="busy" data-online-cache-delete-confirm @click="remove">确认删除 {{ deleting.ids.length }} {{ deleting.unit }}</JzButton>
      </template>
    </JzDialog>
  </section>
</template>
<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { ensureManagement, refreshViewing, viewing } from '../viewing.js'
import { createOnlineCacheClient, onlineCacheBytes, onlineCacheError, onlineRetrySummary } from '../onlineCache.js'
import { useCachePages } from '../useCachePages.js'
import { movePosterFocus } from '../posterFocus.js'
import ActionMenu from './ActionMenu.vue'
import OnlineEpisodePager from './OnlineEpisodePager.vue'
import OnlineCacheRemoval from './OnlineCacheRemoval.vue'
import JzButton from './JzButton.vue'
import JzDialog from './JzDialog.vue'
import EmptyState from './EmptyState.vue'
import OnlineCacheButton from './OnlineCacheButton.vue'
import OnlineCacheCard from './OnlineCacheCard.vue'
import OnlineSkeleton from './OnlineSkeleton.vue'
import '../styles/onlineCache.css'
import '../styles/onlineEpisodes.css'
const props = defineProps({ active: { type: Boolean, default: true }, initialList: { type: Object, default: null } })
const emit = defineEmits(['back', 'detail', 'changed', 'listed'])
const items = shallowRef(props.initialList?.items || []), enabled = ref(props.initialList?.enabled !== false)
const loaded = ref(!!props.initialList), loading = ref(''), listError = ref('')
const storage = ref(null), storageLoading = ref(false), storageError = ref(''), actionError = ref('')
const selected = ref([]), busy = ref(false), deleting = shallowRef(null), deleteError = ref(''), title = ref(null)
const retrying = ref(false), retryResult = ref('')
const bulk = ref(false), managedId = ref(''), failedOnly = ref(false), posterRetry = ref(0)
const batchBar = ref(null), batchHeight = ref(0)
watch(batchBar, (bar, _, cleanup) => {
  if (!bar || typeof ResizeObserver === 'undefined') return
  const measure = () => { batchHeight.value = bar.offsetHeight }
  const observer = new ResizeObserver(measure)
  observer.observe(bar)
  measure()
  cleanup(() => observer.disconnect())
}, { flush: 'post' })
const selectedIds = computed(() => new Set(selected.value))
const selectedItems = computed(() => items.value.filter(item => item.entries.some(entry => selectedIds.value.has(entry.id))))
const batchUnit = computed(() => selectedItems.value.some(item => item.kind === 'movie') ? '项' : '集')
const allSelectable = computed(() => items.value.flatMap(item => selectableIds(item.entries)))
const editing = ref(false)
const managed = computed(() => props.active && managedId.value && items.value.find(item => item.item_id === managedId.value))
const managedEntries = computed(() => managed.value?.entries || [])
// Keep the dialog width steady while filtering a long list down to a few failures.
const managerSize = computed(() => managedEntries.value.length <= 4 ? 'small' : managedEntries.value.length <= 6 ? 'medium' : 'large')
const failedEntries = computed(() => managedEntries.value.filter(entry => entry.state === 'failed'))
const allFailed = computed(() => items.value.flatMap(item => item.entries.filter(entry => entry.state === 'failed')))
const selectedFailures = computed(() => (managed.value ? failedEntries.value : allFailed.value)
  .filter(entry => selectedIds.value.has(entry.id)))
const displayed = computed(() => failedOnly.value ? failedEntries.value : managedEntries.value)
const { grid, size, page, pages, groups, visibleEntries, changePage, remember, jump, jumpError, highlight, locate, anchors }
  = useCachePages(managedId, displayed, failedOnly)
const multipleLines = computed(() => managedEntries.value.some(entry => entry.identity.line_id !== managedEntries.value[0].identity.line_id))
const failureNote = computed(() => {
  if (!failedOnly.value && failedEntries.value.length !== managedEntries.value.length) return ''
  const failed = failedEntries.value
  const code = failed[0]?.error_code
  return code && failed.every(entry => entry.error_code === code) ? onlineCacheError(code) : ''
})
function selectableIds(entries) { return entries.filter(entry => entry.state !== 'deleting').map(entry => entry.id) }
const pageIds = computed(() => selectableIds(visibleEntries.value))
const pageSelected = computed(() => !!pageIds.value.length && pageIds.value.every(id => selectedIds.value.has(id)))
const deletableIds = computed(() => selectableIds(displayed.value))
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
  retryResult.value = ''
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
  retryResult.value = ''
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
function canRead() { return !disposed && props.active && !globalThis.document?.hidden }
function currentList(turn) { return listGeneration === turn && canRead() }
function accessDenied(problem) { return problem?.status === 401 || problem?.status === 403 }
function clearDeniedView() {
  listGeneration++; storageGeneration++
  client.cancel(); storageClient.cancelRead()
  items.value = []; loaded.value = false; selected.value = []; deleting.value = null
  storage.value = null; storageLoading.value = false; storageStartedAt = -Infinity
  loading.value = ''; storageError.value = ''; actionError.value = ''; retryResult.value = ''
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
      const ids = new Set(allSelectable.value)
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
  busy.value = true; actionError.value = ''; retryResult.value = ''; schedule()
  try { const result = await client.action(entry.task_id || entry.id, operation); if (result && !disposed) { emit('changed'); await load({ replace: true }) } }
  catch (problem) { if (!disposed) actionError.value = onlineCacheError(problem) }
  finally { if (!disposed) { busy.value = false; schedule() } }
}
async function retry(entries) {
  if (busy.value || !props.active || !enabled.value || !entries.length) return
  busy.value = retrying.value = true
  actionError.value = retryResult.value = ''
  schedule()
  try {
    const results = await client.retryFailed(entries)
    if (!results || disposed || !props.active) return
    retryResult.value = onlineRetrySummary(results)
    const retried = new Set(results.filter(row => row.retried).map(row => row.id))
    if (retried.size) {
      // The receipt is authoritative even if the following inventory read fails.
      const queued = row => row.state === 'failed' && retried.has(row.task_id || row.id)
      items.value = items.value.map(item => !item.entries.some(queued) ? item : { ...item,
        entries: item.entries.map(row => queued(row) ? { ...row, state: 'queued', error_code: '', speed_bytes_per_second: 0 } : row) })
      selectItem(entries.filter(queued).map(row => row.id), false)
      emit('listed', { items: items.value, enabled: enabled.value })
    }
    emit('changed')
    await load({ replace: true })
  } catch (problem) {
    if (!disposed && props.active) retryResult.value = onlineCacheError(problem)
  } finally {
    if (!disposed) { busy.value = retrying.value = false; schedule() }
  }
}
function totalBytes(entries) {
  return entries.reduce((sum, entry) => sum + (Number.isFinite(entry.downloaded_bytes) ? Math.max(0, entry.downloaded_bytes) : 0), 0)
}
function deletion(ids, label, source = items.value) {
  const targets = new Set(ids)
  const works = source.map(item => ({ ...item, entries: item.entries.filter(entry => targets.has(entry.id)) }))
    .filter(item => item.entries.length)
  const unit = works.some(item => item.kind === 'movie') ? '项' : '集'
  const bytes = works.reduce((sum, item) => sum + totalBytes(item.entries), 0)
  const pageNumbers = new Set()
  if (managed.value) displayed.value.forEach((entry, index) => {
    if (targets.has(entry.id)) pageNumbers.add(Math.floor(index / size.value))
  })
  return { ids: [...targets], label, bytes, unit, works, pages: pageNumbers.size }
}
function confirmDelete(ids, label = '') {
  if (busy.value || !ids.length) return
  clearTimeout(timer)
  deleting.value = deletion(ids, label)
  deleteError.value = ''
}
function dismissDeletion() {
  if (busy.value) return
  const unknown = deleting.value?.unknown
  deleting.value = null
  if (unknown) refresh()
}
async function remove() {
  if (!deleting.value || deleting.value.unknown || busy.value) return
  const selection = deleting.value
  busy.value = true; deleteError.value = ''
  try {
    const result = await client.remove(selection.ids)
    if (!result || disposed || deleting.value !== selection) return
    const expected = new Set(selection.ids)
    if (!Array.isArray(result.results) || result.results.length !== expected.size
      || result.results.some(row => typeof row?.deleted !== 'boolean' || !expected.delete(row.id))) {
      deleting.value = { ...selection, unknown: true }
      deleteError.value = '无法核对删除结果，请刷新缓存后确认。'
      return
    }
    const failures = result.results.filter(row => !row.deleted)
    storageStartedAt = -Infinity
    void loadStorage({ replace: true })
    await load({ replace: true })
    if (disposed || deleting.value !== selection) return
    emit('changed')
    if (failures.length) {
      deleting.value = deletion(failures.map(row => row.id), selection.label, selection.works)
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
  if (!active) { managedId.value = ''; deleting.value = null; retryResult.value = ''; client.cancel() }
  visibilityChanged()
})
watch(deleting, schedule)
onMounted(() => { visibilityChanged(); globalThis.document?.addEventListener?.('visibilitychange', visibilityChanged) })
onUnmounted(() => { disposed = true; clearTimeout(timer); client.close(); storageClient.close(); globalThis.document?.removeEventListener?.('visibilitychange', visibilityChanged) })
defineExpose({ focus: () => title.value?.focus?.({ preventScroll: true }) })
</script>
