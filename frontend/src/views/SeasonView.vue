<template>
  <div v-if="s" class="tv-page media-detail season-detail cinema-detail">
    <nav class="crumbs" aria-label="当前位置">
      <router-link :to="aiNavigationContext(route.path)?.origin || '/tv'">{{ aiNavigationContext(route.path) ? '返回片单' : '剧集' }}</router-link><span class="dim"> / </span>
      <router-link :to="'/tv/' + s.show_id">{{ s.show_title }}</router-link>
      <span class="dim"> / </span>
      <span>{{ s.name || seasonLabel(s.season) }}</span>
    </nav>
    <div class="hero media-hero">
      <MediaBackdrop :src="s.show_backdrop_path ? posterUrl(s.show_backdrop_path) : ''" />
      <div class="hero-inner">
        <img v-if="seasonPoster && !posterFailed" class="hero-poster" :src="seasonPoster"
          :alt="s.name || seasonLabel(s.season)" @error="posterFailed = true" />
        <ArtworkPlaceholder v-else class="hero-poster hero-no-poster" kind="poster" :label="seasonLabel(s.season)" />
        <div class="hero-body">
          <div class="hero-heading">
            <h1>{{ s.show_title }}<span v-if="s.show_year" class="dim"> ({{ s.show_year }})</span></h1>
            <div class="meta">
              <span>{{ s.name || seasonLabel(s.season) }}</span>
              <span v-if="s.air_date">{{ s.air_date }}</span>
              <span v-if="collectionSeason">{{ collectionCountText(collectionSeason) }}</span>
              <span v-if="collectionSeason">{{ airingLabel(collectionSeason) }}</span>
              <span v-if="hasLocalFiles">本页 {{ s.distinct_count ?? s.episode_count }} 集<template v-if="s.versions?.length > 1"> · {{ s.versions.length }} 个版本</template></span>
              <span v-if="hasLocalFiles">本页 {{ s.watched_count }}/{{ s.episode_count }} 已看</span>
            </div>
          </div>
          <div class="acts">
            <JzButton v-if="hasLocalFiles && s.next_episode" class="primary" :disabled="!versionReady || !s.next_episode.exists"
              @click="play(s.next_episode)" type="button" variant="primary">
              <PlayerIcon name="play" :size="20" /> {{ s.next_episode.progress?.position > 0 ? '继续观看' : '播放本季' }} {{ epNo(s.next_episode) }}
            </JzButton>
            <a class="section-jump" href="#season-episodes">{{ seasonTab === 'catalog' ? '查看全部分集' : '选择剧集' }} <AppIcon name="chevron-down" :size="16" /></a>
            <JzButton v-if="hasLocalFiles && eps.length" :disabled="busy" @click="toggleSeasonWatched" type="button">
              {{ seasonDone ? '标记本季全部版本未看' : '标记本季全部版本已看' }}
            </JzButton>
            <ActionMenu v-if="hasLocalFiles && !isChildren">
              <JzButton :disabled="verifying" @click="verifyExists" type="button" variant="ghost" icon="eye">{{ verifying ? '检查中…' : '检查文件是否可用' }}</JzButton>
            </ActionMenu>
            <span v-if="busy" class="dim">处理中…</span>
          </div>
          <p v-if="playbackNotice" class="page-feedback" role="status">{{ playbackNotice }}</p>
          <p v-else-if="hasLocalFiles && s.next_episode && !s.next_episode.exists" class="page-feedback" role="status">{{ epNo(s.next_episode) }} 的文件不可用，请检查媒体库连接或选择其他集。</p>
          <p v-if="!hasLocalFiles" class="season-collection-note">当前视频库尚未入库本季，可查看分集资料或其他视频库中的文件。</p>
          <p v-if="collectionExplanation(collectionSeason)" class="season-collection-note collection-explanation">{{ collectionExplanation(collectionSeason) }}</p>
          <div v-if="otherSeasonSources.length" class="season-source-links">
            <router-link v-for="source in otherSeasonSources" :key="sourceSeasonPath(source)" :to="sourceSeasonPath(source)">在 {{ source.library_name || '其他视频库' }} 中查看 · {{ seasonLabel(source.season) }}</router-link>
          </div>
          <MediaOverview :text="s.overview || collectionSeason?.overview || catalog?.overview || ''" />
          <p v-if="msg" class="page-feedback" role="status">{{ msg }}</p>
        </div>
      </div>
    </div>
    <div class="season-list-heading">
      <h2 id="season-episodes" class="section-heading jump-heading" tabindex="-1">{{ seasonTab === 'local' ? '选择剧集' : '全部分集' }} <span v-if="seasonTab === 'local'">{{ selectedCount }} 集</span></h2>
      <TvSeasonAutoplay v-if="hasLocalFiles && seasonTab === 'local'" :enabled="autoplay" @change="setAutoplay" />
    </div>
    <div class="season-list-views" role="group" aria-label="分集显示范围">
      <JzButton variant="tab" :aria-pressed="seasonTab === 'local'" @click="seasonTab = 'local'">已入库</JzButton>
      <JzButton variant="tab" :aria-pressed="seasonTab === 'catalog'" @click="showCatalog">全部分集</JzButton>
      <label v-if="seasonTab === 'local' && s.versions?.length > 1">播放版本
        <select :value="selectedVersion" data-tv-version @change="changeVersion($event.target.value)">
          <option value="">全部版本</option><option v-for="v in s.versions" :key="v.version" :value="String(v.version)">V{{ v.version }} · {{ v.distinct }} 集</option>
        </select>
      </label>
      <JzButton v-if="seasonTab === 'local' && lastPlayedId" variant="ghost" icon="history" :disabled="locating || !versionReady" data-tv-locate-last @click="locate({ id: lastPlayedId })">定位上次观看</JzButton>
      <div v-if="seasonTab === 'local' && selectedCount > 1" class="jz-episode-jump season-jump">
        <input :value="jump" type="text" inputmode="numeric" maxlength="8" aria-label="定位集号" placeholder="集号"
          :disabled="!versionReady || locating" :aria-invalid="!!jumpError" data-tv-entry-jump
          @input="jump = $event.target.value; jumpError = ''" @keydown.enter.prevent="jumpToEpisode" />
        <JzButton variant="ghost" :disabled="!versionReady || locating || !jump.trim()" data-tv-entry-go @click="jumpToEpisode">跳转</JzButton>
      </div>
    </div>
    <TvSeasonCatalog v-if="seasonTab === 'catalog'" :data="catalog" :loading="catalogLoading" :error="catalogError" @retry="loadCatalog(true)" />
    <template v-else>
    <p v-if="locating" class="season-collection-note" role="status">正在定位分集…</p>
    <p v-else-if="jumpError" class="season-error" role="alert">{{ jumpError }}</p>
    <p v-if="otherSeasonSources.length" class="season-collection-note">本页只播放和标记当前视频库的文件。其他视频库的文件可从上方来源入口查看。</p>
    <EmptyState v-if="loadError" state="error" title="剧季加载失败" :text="loadError" retry @retry="retryLoad" />
    <EmptyState v-else-if="loading" state="loading" title="正在加载分集" text="请稍候…" />
    <EmptyState v-else-if="!eps.length" :state="selectedVersion ? 'no-results' : 'empty'"
      :title="selectedVersion ? '这个版本还没有分集' : '本季还没有分集'" text="可选择其他版本，或扫描视频库更新分集列表。" />
    <div ref="episodeGrid" class="grid ep-grid">
      <div v-for="e in eps" :key="e.id" class="card ep-card" role="link" tabindex="0"
        :data-tv-episode="e.id" :data-browse-id="e.id" :data-located="locatedId === e.id || undefined"
        @keydown.enter.self="openEpisode(e.id, $event)" @click="openEpisode(e.id, $event)">
        <div class="still-wrap">
          <img v-if="e.still_path" :src="stillUrl(e)" loading="lazy" alt=""
            @error="e.still_path = ''" />
          <div v-else class="still-none" aria-hidden="true">{{ epNo(e) }}</div>
          <button v-if="e.exists" class="poster-play"
            :aria-label="'播放 ' + epNo(e)" :title="'播放 ' + epNo(e)"
            @click.stop="play(e)"><PlayerIcon name="play" :size="24" /></button>
          <span v-if="e.watched" class="ep-done"><AppIcon name="check" :size="14" />已看</span>
          <span v-else-if="e.progress" class="ep-left">{{ fmtRemaining(e.progress.remaining_sec) }}</span>
          <div v-if="!e.watched && e.progress" class="ep-bar" aria-hidden="true">
            <div class="ep-bar-in" :style="{ width: progressWidth(e.progress) }"></div>
          </div>
        </div>
        <div class="t">
          <div class="episode-title">
            <span class="ep-no">{{ epNo(e) }}</span><span v-if="episodeVersion(e) > 1" class="ver-badge">V{{ episodeVersion(e) }}</span>
            <span v-if="e.id === lastPlayedId" class="local-badge">上次观看</span>
            <span v-if="e.exists === false" class="review-badge">文件缺失</span>
            {{ episodeDisplayTitle(e) || '（未匹配集名）' }}
            <span v-if="e.needs_review" class="review-badge">未匹配</span>
            <span v-if="e.local_only" class="local-badge">本地集</span>
          </div>
          <span v-if="e.air_date" class="meta episode-date">{{ e.air_date }}</span>
          <span v-if="e.overview" class="meta episode-summary"> {{ e.overview.slice(0, 60) }}</span>
        </div>
      </div>
    </div>
    <div ref="sentinel" class="more-sentinel" aria-hidden="true"></div>
    <div v-if="hasMore" class="bar more-bar">
      <JzButton :disabled="loadingMore || locating" @click="loadMore" type="button" icon="more">
        {{ loadingMore ? '加载中…' : `加载更多（${eps.length}/${s.total || s.episode_count}）` }}
      </JzButton>
    </div>
    <div v-else-if="eps.length" class="bar dim small">已加载全部 {{ eps.length }} 个文件</div>
    </template>
    <CastWall :cast="s.cast || []" :original-language="s.original_language || ''"
      :subtitle="s.cast_source === 'season' ? seasonLabel(s.season) : '全剧'" />
  </div>
  <EmptyState v-else :state="loadError ? 'error' : 'loading'" :title="loadError ? '剧季加载失败' : '正在加载剧季'"
    :text="loadError || '请稍候…'" :retry="!!loadError" @retry="load">
    <router-link v-if="loadError" to="/tv">返回剧集列表</router-link>
  </EmptyState>
  <PlayerModal v-if="playing" ref="playerRef" :key="'episode:' + playing.id"
    :version-id="playing.id" :title="playing.label" kind="episode"
    @close="closePlayback" @watched="onWatched" @ended="onEnded(s?.show_title)" @version-change="playing = $event" />
</template>

<script setup>
import { aiNavigationContext } from '../aiDiscoveryNav.js'
import { browseSnapshot, browseTarget, rememberBrowseLink, restoreBrowsePosition } from '../browseHistory.js'
import { isChildren } from '../viewing.js'
import ArtworkPlaceholder from '../components/ArtworkPlaceholder.vue'

import AppIcon from '../components/AppIcon.vue'

import JzButton from '../components/JzButton.vue'

import EmptyState from '../components/EmptyState.vue'
import { useEpisodeAutoplay } from '../episodePlayback.js'
import TvSeasonAutoplay from '../components/TvSeasonAutoplay.vue'
import { episodeDisplayTitle } from '../episodeTitles.js'
import PlayerIcon from '../components/PlayerIcon.vue'

import MediaBackdrop from '../components/MediaBackdrop.vue'
import MediaOverview from '../components/MediaOverview.vue'
import ActionMenu from '../components/ActionMenu.vue'
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, posterUrl, scopedArtworkUrl } from '../api.js'
import { episodeVersion } from '../episodeVersions.js'
import { fmtRemaining } from '../format.js'
import { progressWidth } from '../recentPlayed.js'
import PlayerModal from '../components/PlayerModal.vue'
import CastWall from '../components/CastWall.vue'
import TvSeasonCatalog from '../components/TvSeasonCatalog.vue'
import { useTvCollection } from '../useTvCollection.js'
import { airingLabel, collectionCountText, collectionExplanation, sourceSeasonPath, tvSeasonLabel, uniqueSeasonSources } from '../tvCollection.js'

const PAGE = 100  // 与后端季分页 limit 默认对齐

const route = useRoute()
const router = useRouter()
const s = ref(null)
const { data: collection } = useTvCollection(() => ({ id: Number(route.params.showId) }), api)
const seasonTab = ref('local')
let tabInitialized = false
const catalog = ref(null), catalogLoading = ref(false), catalogError = ref('')
const collectionSeason = computed(() => {
  const snapshot = collection.value?.seasons?.find(value => Number(value.season) === Number(route.params.season)) || null
  const detail = catalog.value
  if (detail && Number(detail.show_id) === Number(route.params.showId) && Number(detail.season) === Number(route.params.season)
      && (!collection.value?.tmdb_id || Number(detail.tmdb_id) === Number(collection.value.tmdb_id))) return { ...snapshot, ...detail }
  return snapshot
})
let catalogGeneration = 0, catalogController = null, catalogPromise = null
let disposed = false
const posterFailed = ref(false)
const hasLocalFiles = computed(() => Number(s.value?.episode_count) > 0)
const seasonPoster = computed(() => {
  const path = s.value?.poster_path || collectionSeason.value?.poster_path || catalog.value?.poster_path
  return path ? posterUrl(path) : scopedArtworkUrl(collectionSeason.value?.poster_url || catalog.value?.poster_url)
})
const otherSeasonSources = computed(() => uniqueSeasonSources([
  ...(collectionSeason.value?.sources || []), ...(catalog.value?.sources || []),
]).filter(source => Number(source.show_id) !== Number(route.params.showId) || Number(source.season) !== Number(route.params.season)))
const loading = ref(true)
const loadError = ref('')
const loadErrorMore = ref(false)
const eps = ref([])  // 按显示范围懒加载的集（s.episodes 只含首屏，不再全量）
const hasMore = ref(false)
const loadingMore = ref(false)
const msg = ref('')
const playing = ref(null)
const playerRef = ref(null)
const { onEnded, notice: playbackNotice, autoplay, setAutoplay } = useEpisodeAutoplay(playing, () => [route.path, route.params.showId, route.params.season], api)
const busy = ref(false)
const selectedVersion = ref('')
const versionReady = computed(() => !loading.value && (!loadError.value || loadErrorMore.value))
const selectedCount = computed(() => s.value?.versions?.find(v => String(v.version) === selectedVersion.value)?.distinct
  ?? s.value?.distinct_count ?? s.value?.episode_count)
const lastPlayedId = computed(() => {
  if (s.value?.last_played_episode_id !== undefined) return s.value.last_played_episode_id
  // Older servers only include positions on individual files.
  const next = s.value?.next_episode
  let latest = next?.progress?.position > 0 ? next : null
  for (const e of eps.value) {
    if (e.progress?.position > 0 && (!latest || e.progress.last_played_at > latest.progress.last_played_at)) latest = e
  }
  return latest?.id
})
const episodeGrid = ref(null)
const jump = ref(''), jumpError = ref(''), locating = ref(false), locatedId = ref(null)
let locateGeneration = 0
let pendingMore = null
let loadGeneration = 0
const verifyMode = ref('0')
const verifying = ref(false)
const sentinel = ref(null)
let observer = null

const seasonDone = computed(() => {
  // 表头计数恒为全季（不受分页影响）
  const total = Number(s.value?.episode_count) || 0
  const watched = Number(s.value?.watched_count) || 0
  if (total > 0) return watched >= total
  const list = eps.value || []
  return list.length > 0 && list.every(e => Number(e.watched))
})
function pad (n) { return String(n).padStart(2, '0') }
function seasonLabel (n) { return tvSeasonLabel(n) }
function epNo (e) {
  const base = `S${pad(e.season)}E${pad(e.episode)}`
  const end = Number(e.episode_end) > 0 ? `-E${pad(e.episode_end)}` : ''
  return base + end
}
function stillUrl (e) { return scopedArtworkUrl(`/api/tv/episodes/${e.id}/still`) }
function openEpisode (id, event) {
  const path = `/tv/${s.value.show_id}/s/${s.value.season}/e/${id}`
  rememberBrowseLink(event, path, { version: selectedVersion.value, episodeId: id })
  router.push(browseTarget(path))
}
function playLabel (e) {
  const ver = episodeVersion(e)
  const title = episodeDisplayTitle(e)
  return `${s.value.show_title} ${epNo(e)}${title ? ' · ' + title : ''}`
    + (ver > 1 ? `（V${ver}）` : '')
}
function play (e) {
  if (locating.value) resetLocator()
  playing.value = { id: e.id, label: playLabel(e) }
}
function seasonUrl (offset) {
  const v = verifyMode.value && verifyMode.value !== '0'
    ? '&verify=' + encodeURIComponent(verifyMode.value) : ''
  return `/api/tv/shows/${route.params.showId}/seasons/${route.params.season}`
    + `?offset=${offset}&limit=${PAGE}${v}${selectedVersion.value ? '&version=' + selectedVersion.value : ''}`
}
function changeVersion(version) {
  selectedVersion.value = version
  eps.value = []
  hasMore.value = false
  load()
}
function resetLocator() {
  locateGeneration++
  locating.value = false
  locatedId.value = null
  jump.value = jumpError.value = ''
}
function jumpToEpisode() {
  const value = jump.value.normalize('NFKC').trim()
  if (!/^\d{1,8}$/.test(value)) {
    jumpError.value = '请输入数字集号。'
    return
  }
  locate({ number: Number(value) })
}
async function locate({ id, number, snapshot }) {
  if (!versionReady.value || locating.value || seasonTab.value !== 'local') return
  const turn = ++locateGeneration
  const current = () => !disposed && turn === locateGeneration
  locating.value = true
  locatedId.value = null
  jumpError.value = ''
  try {
    // Files are ordered by their first episode. One file can cover a range
    // and multiple versions can have the same number on either side of a page.
    let cursor = 0
    while (current()) {
      const rows = eps.value
      for (; cursor < rows.length; cursor++) {
        const e = rows[cursor]
        const matches = id != null ? e.id === id : number >= e.episode && number <= Math.max(e.episode, e.episode_end || 0)
        if (!matches) continue
        locatedId.value = e.id
        await nextTick()
        if (!current()) return
        if (snapshot) restoreBrowsePosition(snapshot)
        else {
          const card = episodeGrid.value?.querySelector?.(`[data-tv-episode="${e.id}"]`)
          card?.focus({ preventScroll: true })
          card?.scrollIntoView({ block: 'center' })
        }
        return
      }
      if (!hasMore.value || (number != null && rows.at(-1)?.episode > number)) break
      if (!await loadMore()) return
    }
    if (current()) jumpError.value = number != null
      ? `${selectedVersion.value ? '当前版本' : '本季'}未入库第 ${number} 集。`
      : '原来的分集已不在当前列表中。'
  } finally {
    if (current()) locating.value = false
  }
}
async function load () {
  const generation = ++loadGeneration
  if (disposed || route.params.epId || !/^[1-9]\d*$/.test(route.params.showId) || !/^\d+$/.test(route.params.season)) return
  if (s.value && (String(s.value.show_id) !== String(route.params.showId) || String(s.value.season) !== String(route.params.season))) { s.value = null; eps.value = [] }
  loading.value = true
  loadError.value = ''
  loadErrorMore.value = false
  resetLocator()
  pendingMore = null
  disconnectObserver()
  msg.value = ''
  loadingMore.value = false
  try {
    let d
    try { d = await api(seasonUrl(0)) }
    catch (e) {
      if (!/^404\b/.test(e.message) || generation !== loadGeneration) throw e
      // A newly announced season may exist only in the airing cache. It remains
      // a read-only catalog, without creating fake local episode records.
      const [show, official] = await Promise.all([
        api(`/api/tv/shows/${route.params.showId}`), loadCatalog(),
      ])
      if (generation !== loadGeneration) return
      const metadata = official || collectionSeason.value || show.seasons?.find(value => Number(value.season) === Number(route.params.season))
      if (!metadata) throw e
      d = { show_id: show.id, show_title: show.title, show_year: show.year,
        show_backdrop_path: show.backdrop_path, original_language: show.original_language,
        season: Number(route.params.season), name: metadata.name, overview: metadata.overview,
        air_date: metadata.air_date, poster_path: metadata.poster_path,
        episode_count: 0, distinct_count: 0, watched_count: 0,
        episodes: [], versions: [], next_episode: null, total: 0, has_more: false, cast: [] }
    }
    if (generation !== loadGeneration || disposed) return
    s.value = d
    eps.value = d.episodes || []
    hasMore.value = !!d.has_more
    if (!tabInitialized) {
      tabInitialized = true
      seasonTab.value = Number(d.episode_count) > 0 ? 'local' : 'catalog'
    }
    if (seasonTab.value === 'catalog') loadCatalog()
    else nextTick(observeSentinel)
  } catch (e) {
    if (generation === loadGeneration) loadError.value = e.message
  } finally {
    if (generation === loadGeneration) loading.value = false
  }
}
function showCatalog() { seasonTab.value = 'catalog'; loadCatalog() }
function loadCatalog(force = false) {
  if (disposed) return Promise.resolve(null)
  if (catalogPromise && !force) return catalogPromise
  if (catalog.value && !force) return Promise.resolve(catalog.value)
  if (collection.value && !collection.value.tmdb_id) {
    catalogError.value = '该剧尚未匹配 TMDB，暂时没有官方分集资料。'
    return Promise.resolve(null)
  }
  const showId = String(route.params.showId), season = String(route.params.season)
  const generation = ++catalogGeneration
  catalogController?.abort()
  const controller = new AbortController()
  catalogController = controller
  catalogLoading.value = true
  catalogError.value = ''
  const current = () => !disposed && generation === catalogGeneration && showId === String(route.params.showId) && season === String(route.params.season)
  catalogPromise = (async () => {
    try {
      const data = await api(`/api/tv/shows/${showId}/seasons/${season}/catalog`, { signal: controller.signal })
      if (!current()) return null
      if (Number(data?.show_id) !== Number(showId) || Number(data?.season) !== Number(season)) {
        throw new Error('分集资料与当前剧季不一致，请重新读取。')
      }
      if (data?.tmdb_id && collection.value?.tmdb_id && Number(data.tmdb_id) !== Number(collection.value.tmdb_id)) {
        throw new Error('剧集匹配已变化，请重新读取分集资料。')
      }
      if (!Array.isArray(data?.items)) throw new Error('暂时没有可用的分集资料。')
      catalog.value = data
      return data
    } catch (e) { if (current()) catalogError.value = e.message }
    finally { if (current()) { catalogLoading.value = false; catalogPromise = null } }
    return null
  })()
  return catalogPromise
}
function retryLoad () { return loadErrorMore.value ? loadMore() : load() }
function loadMore () {
  // A jump can start while the sentinel is already fetching the same page.
  if (pendingMore) return pendingMore
  if (loading.value || !hasMore.value || !s.value || disposed || seasonTab.value !== 'local') return
  const generation = loadGeneration
  loadingMore.value = true
  loadError.value = ''
  pendingMore = api(seasonUrl(eps.value.length)).then(d => {
    if (generation !== loadGeneration) return
    const page = d.episodes || []
    eps.value = eps.value.concat(page)
    hasMore.value = !!d.has_more && page.length > 0 && eps.value.length < (d.total ?? Infinity)
    // 表头计数恒为全季：用最新头更新（集行只追加）
    if (d.watched_count !== undefined) s.value.watched_count = d.watched_count
    if (d.episode_count !== undefined) s.value.episode_count = d.episode_count
    return true
  }).catch(e => {
    if (generation === loadGeneration) { loadError.value = e.message; loadErrorMore.value = true }
  }).finally(() => {
    if (generation === loadGeneration) { loadingMore.value = false; pendingMore = null }
  })
  return pendingMore
}
function observeSentinel () {
  disconnectObserver()
  if (disposed || seasonTab.value !== 'local' || typeof IntersectionObserver === 'undefined') return
  observer = new IntersectionObserver((entries) => {
    if (!locating.value && entries.some(en => en.isIntersecting)) loadMore()
  }, { rootMargin: '600px' })
  if (sentinel.value) observer.observe(sentinel.value)
}
function disconnectObserver () {
  if (observer) { observer.disconnect(); observer = null }
}
async function verifyExists () {
  verifying.value = true
  try {
    verifyMode.value = '1'
    await load()
  } catch (e) { msg.value = '校验失败：' + e.message } finally { verifying.value = false }
}
async function toggleSeasonWatched () {
  busy.value = true
  try {
    await api(`/api/tv/shows/${s.value.show_id}/seasons/${s.value.season}/watched`, {
      method: 'POST', body: JSON.stringify({ watched: !seasonDone.value }) })
    await load()
  } catch (e) { msg.value = '操作失败：' + e.message } finally { busy.value = false }
}
let playbackRefresh = 0
let pendingWatched = null
function onWatched () {
  const cur = playing.value
  if (!cur) return
  const generation = loadGeneration
  const write = api(`/api/tv/episodes/${cur.id}/watched`, {
    method: 'POST', body: JSON.stringify({ watched: true }) })
    .catch(e => { if (!disposed && generation === loadGeneration) msg.value = '已看状态更新失败：' + e.message })
  pendingWatched = { episode: cur, write }
  return refreshPlayback(cur.id, write)
}
function closePlayback () {
  const cur = playing.value
  if (!cur) return
  // The player exposes the same final write until unmount. Close immediately
  // and let the season read wait for both the bookmark and any watched mark.
  const saved = playerRef.value?.saveFinal()
  playing.value = null
  const watched = pendingWatched?.episode === cur ? pendingWatched.write : null
  return refreshPlayback(cur.id, Promise.all([saved, watched]))
}
async function refreshPlayback (id, saved) {
  const generation = loadGeneration, turn = ++playbackRefresh
  const current = () => !disposed && generation === loadGeneration && turn === playbackRefresh
  try {
    await saved
    if (!current()) return
    // Refresh only the playing file and the season summary. Replacing the
    // entire grid loses the user's place after E100.
    const index = eps.value.findIndex(e => e.id === id)
    const offset = Math.floor(Math.max(0, index) / PAGE) * PAGE
    const page = await api(seasonUrl(offset))
    if (!current()) return
    const file = page.episodes?.find(e => e.id === id)
    if (index >= 0 && file) eps.value[index] = file
    s.value.watched_count = page.watched_count
    s.value.next_episode = page.next_episode
    s.value.last_played_episode_id = page.last_played_episode_id
  } catch (e) { if (current()) msg.value = '观看进度刷新失败：' + e.message }
}

onMounted(async () => {
  const snapshot = browseSnapshot()
  if (snapshot?.episodeId) selectedVersion.value = snapshot.version || ''
  const task = load()
  const generation = loadGeneration
  await task
  if (!snapshot?.episodeId || disposed || generation !== loadGeneration || loadError.value) return
  if (selectedVersion.value && !s.value?.versions?.some(v => String(v.version) === selectedVersion.value)) {
    changeVersion('')
    return
  }
  locate({ id: snapshot.episodeId, snapshot })
})
onUnmounted(() => { disposed = true; loadGeneration++; catalogGeneration++; catalogController?.abort(); disconnectObserver() })
watch(() => [route.params.showId, route.params.season], () => {
  playing.value = null
  selectedVersion.value = ''; tabInitialized = false; seasonTab.value = 'local'; posterFailed.value = false
  catalogGeneration++; catalogController?.abort(); catalogPromise = null; catalog.value = null; catalogError.value = ''; catalogLoading.value = false
  load()
})
watch(seasonTab, value => {
  if (value === 'catalog') { resetLocator(); disconnectObserver() }
  else observeSentinel()
}, { flush: 'post' })
watch(() => collection.value?.tmdb_id, (value, previous) => {
  if ((previous && value !== previous) || (value && catalog.value?.tmdb_id && Number(value) !== Number(catalog.value.tmdb_id))) {
    catalogGeneration++; catalogController?.abort(); catalogPromise = null; catalog.value = null; catalogError.value = ''; catalogLoading.value = false
    if (seasonTab.value === 'catalog') loadCatalog()
  }
})
watch(seasonPoster, () => { posterFailed.value = false })
</script>

<style scoped>

/* 简介与空态走 App.vue 全局 .overview/.empty 单源（与电影/剧详情同形态）；季无评分，不渲染 HeroRatings */

/* 演职员样式单源：CastWall.vue */
.ep-grid { --poster-min: 220px; }
.ep-card { cursor: pointer; }
.ep-card[data-located] { outline: 2px solid var(--jz-link); outline-offset: 2px; }
.still-wrap { position: relative; background: var(--jz-surface-2); }
.still-wrap img { width: 100%; aspect-ratio: 16/9; object-fit: cover; display: block; }
.still-none { width: 100%; aspect-ratio: 16/9; display: flex; align-items: center; justify-content: center; background: var(--jz-surface-3); color: var(--jz-text-faint); font-size: 0.875rem; }
.ep-done, .ep-left { position: absolute; top: 6px; left: 6px; font-size: 0.75rem; padding: 2px 8px; border-radius: 999px; background: var(--jz-overlay); }
.ep-done { color: var(--jz-green); }
.ep-left { color: var(--jz-text); }
.ep-bar { position: absolute; left: 0; right: 0; bottom: 0; height: 4px; background: var(--jz-overlay-soft); }
.ep-bar-in { height: 100%; background: var(--jz-accent); }
.ep-no { color: var(--jz-link); }

.review-badge { margin-left: 8px; font-size: 0.75rem; padding: 1px 8px; border-radius: 999px; background: var(--jz-warn-soft); color: var(--jz-warn); border: 1px solid var(--jz-warn-border); }
.local-badge { margin-left: 8px; font-size: 0.75rem; padding: 1px 8px; border-radius: 999px; background: var(--jz-info-soft); color: var(--jz-blue-chip); border: 1px solid var(--jz-info-border); }
.ver-badge { margin-left: 6px; font-size: 0.6875rem; padding: 0 5px; border-radius: 3px; color: var(--jz-warn); border: 1px solid var(--jz-warn-border); }
.dim { color: var(--jz-text-faint); }

</style>

<style scoped>
.season-list-heading, .season-list-views, .season-list-views label { display: flex; flex-wrap: wrap; align-items: center; gap: var(--jz-gap-s); }
.season-list-heading { justify-content: space-between; }
.season-list-views { margin: var(--jz-gap-s) 0 var(--jz-gap-l); }
.season-list-views label { font-size: var(--jz-font-s); color: var(--jz-text-dim); }
.season-list-views select { max-width: 100%; }
.season-error { color: var(--jz-danger); font-size: var(--jz-font-s); }
@media (max-width: 700px) {
  .season-jump { margin-left: 0; }
  .season-jump input, .season-list-views select { min-height: var(--jz-touch-target); }
  .season-list-views .jz-button { padding-inline: var(--jz-gap-s); }
}
.season-collection-note { color: var(--jz-text-dim); font-size: var(--jz-font-s); line-height: 1.7; margin: var(--jz-gap-m) 0; }
.season-source-links { display: flex; flex-wrap: wrap; gap: var(--jz-gap-m); margin: var(--jz-gap-s) 0; }
.season-source-links a { min-height: var(--jz-touch-target); align-content: center; font-size: var(--jz-font-s); }
</style>
