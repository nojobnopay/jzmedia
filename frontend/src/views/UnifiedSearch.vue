<template>
  <div class="browse-page unified-search">
    <header class="browse-heading"><h1>统一搜索</h1></header>
    <div class="unified-search-tools">
      <BrowseToolbar id="unified-search" v-model="draft" label="搜索片名" placeholder="输入电影或剧集名称"
        :maxlength="80" :suggestions-enabled="false" :ai-enabled="false" :search-disabled="!draft.trim()"
        :disabled="!canRead" embedded @search="submit" @enter="submit"><template #filters><span v-show="false" /></template></BrowseToolbar>
      <JzField v-if="!isChildren" id="unified-search-source" label="视频源">
        <template #default="field">
          <select :id="field.id" v-model="sourceDraft" :disabled="!canRead || (!sources.length && !sourceId)" @change="selectSource">
            <option value="">{{ sourcesReady && !sources.length && !sourceId ? '暂无可用视频源' : '仅搜索本地片库' }}</option>
            <option v-if="sourceId && !selectedSource" :value="sourceId" disabled>{{ sourcesReady ? '所选视频源不可用' : '正在读取视频源…' }}</option>
            <option v-for="source in sources" :key="source.id" :value="source.id">{{ source.name }}</option>
          </select>
        </template>
      </JzField>
    </div>
    <EmptyState v-if="sourceError && canReadOnline && (!query || !sourceId)" state="error" title="视频源加载失败"
      :text="sourceError" retry @retry="loadSources" />

    <div v-if="query && canRead" class="unified-search-groups">
      <section v-for="group in groups" :key="group.id" :aria-labelledby="group.id + '-heading'" :data-unified-results="group.id">
        <div class="unified-search-heading">
          <h2 :id="group.id + '-heading'" tabindex="-1">{{ group.title }}</h2>
          <span v-if="group.scope">{{ group.scope }}</span>
        </div>
        <EmptyState v-if="group.result.loading" state="loading" text="正在搜索…" />
        <EmptyState v-else-if="group.result.error" state="error" :text="group.result.error" retry @retry="group.retry()" />
        <EmptyState v-else-if="!group.result.items.length" state="no-results" :text="group.result.empty" />
        <div v-else class="grid">
          <router-link v-for="item in group.result.items" :key="item.kind + ':' + (item.id || item.external_id)"
            :to="detailTarget(item, group.id)" class="card" :aria-label="'查看 ' + item.title + ' 详情'"
            :aria-description="group.id === 'online' ? item.metrics.description : undefined">
            <div class="poster-wrap">
              <OnlineArtwork v-if="group.id === 'online'" :path="item.poster_path" :title="item.title" :hide-note="!!item.metrics.label" />
              <WallPoster v-else :src="posterUrl(item.poster_path)" :title="item.title" />
              <OnlineMetrics v-if="group.id === 'online'" :metrics="item.metrics" part="badge" />
            </div>
            <div class="t">
              <span class="card-title" :title="item.title">{{ item.title }}</span>
              <OnlineMetrics v-if="group.id === 'online'" :metrics="item.metrics" />
              <span class="card-meta">{{ [item.year, kindLabel(item)].filter(Boolean).join(' · ') }}</span>
            </div>
          </router-link>
        </div>
        <nav v-if="!group.result.loading && !group.result.error && (group.page > 1 || group.result.more)"
          class="unified-search-pagination" :aria-label="group.title + '分页'">
          <JzButton :disabled="group.page <= 1" @click="changePage(group.id, group.page - 1)">上一页</JzButton>
          <span>第 {{ group.page }} 页</span>
          <JzButton :disabled="!group.result.more" @click="changePage(group.id, group.page + 1)">下一页</JzButton>
        </nav>
      </section>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, posterUrl } from '../api.js'
import { currentLib, listMediaLibs, loadLibs, onLibChange, switchMedia } from '../libraries.js'
import { createOnlineCatalogClient, onlineCatalogError, onlineRouteTarget } from '../onlineCatalog.js'
import { isChildren, viewing } from '../viewing.js'
import BrowseToolbar from '../components/BrowseToolbar.vue'
import EmptyState from '../components/EmptyState.vue'
import JzButton from '../components/JzButton.vue'
import JzField from '../components/JzField.vue'
import OnlineArtwork from '../components/OnlineArtwork.vue'
import OnlineMetrics from '../components/OnlineMetrics.vue'
import { onlineMetrics } from '../onlineMetrics.js'
import WallPoster from '../components/WallPoster.vue'

const LOCAL_PAGE_SIZE = 12
// The local API accepts a signed 32-bit offset. The online API caps page numbers at 1000.
const MAX_LOCAL_PAGE = Math.floor((2 ** 31 - 1) / LOCAL_PAGE_SIZE) + 1
const MAX_ONLINE_PAGE = 1000
const route = useRoute(), router = useRouter()
const query = computed(() => typeof route.query.q === 'string' ? route.query.q.trim().slice(0, 80) : '')
const draft = ref('')
const sourceId = computed(() => onlineRouteTarget({ source: route.query.source })?.sourceId || '')
const sourceDraft = ref('')
const canRead = computed(() => viewing.ready && !viewing.suspended && !viewing.locallyLocked)
const canReadOnline = computed(() => canRead.value && !isChildren.value)
const viewingScope = computed(() => [viewing.mode, viewing.generation, viewing.revision].join(':'))
const media = ref(null), mediaError = ref(''), mediaReady = ref(false)
const sourcesClient = createOnlineCatalogClient(), onlineClient = createOnlineCatalogClient()
const sources = ref([]), sourceError = ref(''), sourcesReady = ref(false)
const selectedSource = computed(() => sources.value.find(source => source.id === sourceId.value))
const local = ref(result()), online = ref(result())
const localRetry = ref(0), onlineRetry = ref(0)
const localPage = computed(() => pageNumber(route.query.local_page, MAX_LOCAL_PAGE))
const onlinePage = computed(() => pageNumber(route.query.online_page, MAX_ONLINE_PAGE))
let disposed = false, stopLibChange

function result({ items = [], more = false, loading = false, error = '', empty = '没有找到匹配的作品。' } = {}) {
  return { items, more, loading, error, empty }
}
function pageNumber(value, maximum) {
  const page = typeof value === 'string' ? Number(value) : 1
  return Number.isInteger(page) && page >= 1 && page <= maximum ? page : 1
}
function syncMedia() {
  const requested = typeof route.query.media === 'string' ? Number(route.query.media) : null
  media.value = listMediaLibs().find(library => requested != null && library.id === requested) || currentLib()
  if (media.value?.id !== currentLib()?.id) switchMedia(media.value.id)
}
async function loadMedia() {
  mediaReady.value = false
  mediaError.value = ''
  try { await loadLibs(api); if (!disposed) syncMedia() }
  catch { if (!disposed) mediaError.value = '无法读取当前媒体库。' }
  finally { if (!disposed) mediaReady.value = true }
}
async function loadSources() {
  sourcesClient.cancel()
  sources.value = []
  sourcesReady.value = false
  sourceError.value = ''
  if (!canReadOnline.value) return
  try {
    const data = await sourcesClient.sources()
    if (!data || !canReadOnline.value) return
    sources.value = data.enabled ? data.items.filter(source => source.capabilities?.search !== false) : []
    sourcesReady.value = true
  } catch (error) {
    if (!canReadOnline.value) return
    sourceError.value = onlineCatalogError(error)
    sourcesReady.value = true
  }
}
function updateRoute(changes, repeat) {
  const target = { path: '/search', query: { ...route.query, ...changes } }
  if (router.resolve(target).fullPath !== route.fullPath) return router.push(target)
  if (repeat) { localRetry.value++; onlineRetry.value++ }
}
function submit() {
  const q = draft.value.trim()
  if (q && canRead.value) void updateRoute({ q, media: media.value?.id || undefined,
    source: canReadOnline.value && sourceDraft.value || undefined, local_page: undefined, online_page: undefined }, true)
}
function selectSource() {
  if (canReadOnline.value) void updateRoute({ source: sourceDraft.value || undefined, online_page: undefined })
}
async function changePage(group, page) {
  await updateRoute({ [group + '_page']: String(page) })
  await nextTick()
  document.getElementById(group + '-heading')?.focus()
}
function detailTarget(item, group) {
  if (group === 'online') return { path: '/online', query: { source: sourceId.value, item: item.external_id } }
  const prefix = { show: '/tv/', movie: '/m/', collection: '/c/' }[item.kind]
  return { path: prefix + item.id, query: { media: media.value?.id } }
}
function kindLabel(item) {
  return item.category || { movie: '电影', show: '剧集', tv: '剧集', collection: '合集' }[item.kind]
}
const groups = computed(() => {
  const values = [{ id: 'local', title: '本地片库', scope: media.value?.name, page: localPage.value, result: local.value,
    retry: () => mediaError.value ? loadMedia() : localRetry.value++ }]
  if (canReadOnline.value && sourceId.value) values.push({ id: 'online', title: '在线视频', scope: selectedSource.value?.name,
    page: onlinePage.value, result: online.value, retry: () => !selectedSource.value ? loadSources() : onlineRetry.value++ })
  return values
})

watch(query, value => { draft.value = value }, { immediate: true })
watch(sourceId, value => { sourceDraft.value = value }, { immediate: true })
watch(() => route.query.media, syncMedia)
watch([canReadOnline, viewingScope], loadSources, { immediate: true })

watch([query, () => media.value?.id, localPage, canRead, viewingScope, mediaReady, localRetry],
  async ([q, library, page, allowed, , ready], _old, onCleanup) => {
    local.value = result({ loading: !!q && allowed && !ready })
    if (!q || !allowed || !ready) return
    if (!library) { local.value = result({ error: mediaError.value, empty: '当前尚未配置媒体库。' }); return }
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    local.value = result({ loading: true })
    const params = new URLSearchParams({ q, media_library: library, limit: LOCAL_PAGE_SIZE, offset: (page - 1) * LOCAL_PAGE_SIZE })
    try {
      const data = await api('/api/tv-client/search?' + params, { signal: controller.signal, timeout: 12000 })
      if (!controller.signal.aborted) local.value = result({ items: data.items, more: page < MAX_LOCAL_PAGE && data.has_more })
    } catch (error) {
      if (!controller.signal.aborted) local.value = result({ error: error.name === 'TimeoutError' ? '搜索本地片库超时。' : '本地片库搜索失败。' })
    }
  }, { immediate: true })

watch([query, sourceId, onlinePage, canReadOnline, viewingScope, sourcesReady, selectedSource, onlineRetry],
  async ([q, id, page, allowed, , ready, source], _old, onCleanup) => {
    online.value = result({ loading: !!q && !!id && allowed && !ready })
    if (!q || !id || !allowed || !ready) return
    if (!source) {
      online.value = result({ error: sourceError.value || '所选视频源已停用，请选择其他视频源。' })
      return
    }
    onCleanup(onlineClient.cancel)
    online.value = result({ loading: true })
    try {
      const data = await onlineClient.search(id, q, page)
      if (data) online.value = data.source.id === id ? result({
        items: data.items.map(item => ({ ...item, metrics: onlineMetrics(item) })),
        more: page < data.page_count && page < MAX_ONLINE_PAGE,
      }) : result({ error: '视频源已变化，请重新搜索。' })
    } catch (error) { online.value = result({ error: onlineCatalogError(error) }) }
  }, { immediate: true })

onMounted(() => {
  stopLibChange = onLibChange(syncMedia)
  window.addEventListener('jzmedia:libraries-changed', syncMedia)
  void loadMedia()
})
onUnmounted(() => {
  disposed = true
  stopLibChange?.()
  window.removeEventListener('jzmedia:libraries-changed', syncMedia)
  sourcesClient.close()
  onlineClient.close()
})
</script>

<style scoped>
.unified-search-tools { display: grid; grid-template-columns: minmax(0, 520px) minmax(0, 240px); align-items: end; gap: var(--jz-gap-l); }
.unified-search-tools .jz-field { margin: 0; }
.unified-search-groups { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 400px), 1fr)); gap: var(--jz-gap-3xl); margin-top: var(--jz-gap-2xl); }
.unified-search-heading { display: flex; flex-wrap: wrap; align-items: baseline; gap: var(--jz-gap-s); margin-bottom: var(--jz-gap-m); }
.unified-search-heading h2 { margin: 0; font-size: var(--jz-font-xl); }
.unified-search-heading > span { color: var(--jz-text-dim); overflow-wrap: anywhere; }
.unified-search-groups .grid { grid-template-columns: repeat(auto-fill, minmax(min(var(--poster-min, 150px), 100%), 1fr)); }
.unified-search-groups .card { color: inherit; text-decoration: none; }
.unified-search-groups .poster-wrap { aspect-ratio: 2/3; }
.unified-search-groups .poster-wrap > :first-child { width: 100%; height: 100%; }
.unified-search-groups .poster-wrap :deep(.online-poster > .artwork-placeholder) { height: 100%; }
.unified-search-pagination { display: flex; justify-content: center; align-items: center; gap: var(--jz-gap-s); margin-top: var(--jz-gap-l); }
@media (max-width: 700px) {
  .unified-search-tools { grid-template-columns: minmax(0, 1fr); }
  .unified-search-groups .grid { grid-template-columns: repeat(auto-fill, minmax(min(var(--jz-mobile-poster-min), 100%), 1fr)); }
}
</style>
