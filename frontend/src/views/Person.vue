<template>
  <div class="media-detail person-detail" v-if="p">
    <div class="topbar">
      <JzButton @click="$router.back()" icon="back">返回</JzButton>
      <JzButton variant="ghost" :disabled="bioLoading" :loading="bioRefreshing" @click="refreshBio" icon="refresh">
        {{ bioRefreshing ? '更新中…' : '更新简介' }}
      </JzButton>
    </div>
    <header class="hero-main">
      <img v-if="p.avatar && p.avatar !== '-'" :src="posterUrl(p.avatar)" class="person-photo" :alt="(p.name || '人物') + ' 头像'" />
      <ArtworkPlaceholder v-else class="person-photo" kind="person" :label="p.name" />
      <div class="hero-info">
        <div class="hero-heading">
          <h1>{{ p.name }}</h1>
          <p v-if="p.birthday || p.place_of_birth" class="meta-line">{{ [p.birthday, p.place_of_birth].filter(Boolean).join(' · ') }}</p>
          <p v-if="countsLine" class="meta-line">{{ countsLine }}</p>
        </div>
        <section class="person-bio" aria-label="人物简介">
          <p v-if="bioMsg" class="page-feedback" role="status">{{ bioMsg }}</p>
          <MediaOverview v-if="(p.biography || '').trim()" :text="p.biography" :lines="2" />
          <p v-else-if="bioLoading" class="empty">简介加载中…</p>
          <p v-else-if="!bioMsg" class="empty">暂无简介</p>
        </section>
      </div>
    </header>

    <section v-for="group in workGroups" :key="group.label">
      <h2 class="section-heading">{{ group.label }} <span>{{ group.works.length }}</span></h2>
      <div class="work-wall" @keydown="movePosterFocus">
        <RouterLink v-for="work in group.works" :key="group.tv ? work.show_id : work.id" class="work-card"
                    :to="group.tv ? '/tv/' + work.show_id : '/m/' + work.id">
          <div class="poster-wrap">
            <img v-if="work.poster_path" :src="posterUrl(work.poster_path)" loading="lazy" alt="" />
            <ArtworkPlaceholder v-else class="no-poster" kind="poster" :label="work.title" />
            <ScoreBadge :score="work.tmdb_rating" source="tmdb" />
          </div>
          <div class="work-title">{{ work.title }}</div>
          <div class="work-meta">{{ workMeta(work, group) }}</div>
        </RouterLink>
      </div>
    </section>
  </div>
  <div v-else class="page"><p>{{ ensuring ? '人物建档中…' : (err || '加载中…') }}</p><p v-if="err"><JzButton @click="load()" type="button" icon="refresh">重试</JzButton></p></div>
</template>
<script setup>
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api, posterUrl } from '../api.js'
import { mediaParam, onLibChange } from '../libraries.js'
import { movePosterFocus } from '../posterFocus.js'
import ArtworkPlaceholder from '../components/ArtworkPlaceholder.vue'
import JzButton from '../components/JzButton.vue'
import MediaOverview from '../components/MediaOverview.vue'
import ScoreBadge from '../components/ScoreBadge.vue'

const route = useRoute()
const p = ref(null)
const err = ref('')
const bioMsg = ref('')
const bioRefreshing = ref(false)
const bioLoading = ref(false)
const ensuring = ref(false)  // TV 跳转建档中（404 承接）：页内 loading，完后刷新显示
let unsubLib = null
let loadGeneration = 0
let controller = null
let disposed = false

function current(context) {
  return !disposed && context.generation === loadGeneration
    && context.id === String(route.params.tmdb_id) && context.media === mediaParam()
}

const workGroups = computed(() => [
  { label: '参演', works: p.value.acting, roleKey: 'character_name' },
  { label: '执导', works: p.value.directing },
  { label: '参演剧集', works: p.value.tv_works, roleKey: 'character', tv: true },
].filter(group => group.works?.length))
const countsLine = computed(() => workGroups.value.map(group => `${group.label} ${group.works.length} 部`).join(' · '))

// 和详情页一致，仅展示原语言为英语的角色名。
function workMeta(work, group) {
  const role = group.roleKey && String(work.original_language || '').toLowerCase().startsWith('en')
    ? work[group.roleKey] : ''
  return [work.year, role].filter(Boolean).join(' · ')
}

// 作品列表随当前媒体库聚合（v18 读聚合）；单媒体库不带参数=全库
function personUrl(context, refresh = false) {
  return '/api/persons/' + context.id + (refresh ? '/refresh' : '')
    + (context.media != null ? '?media_library=' + context.media : '')
}
async function load() {
  if (disposed) return
  controller?.abort()
  controller = new AbortController()
  const context = { id: String(route.params.tmdb_id), media: mediaParam(),
    generation: ++loadGeneration, signal: controller.signal }
  const qname = String(route.query.name || '').trim()
  const qprofile = String(route.query.profile || '').trim()
  p.value = null
  err.value = ''
  bioMsg.value = ''
  bioRefreshing.value = false
  bioLoading.value = false
  ensuring.value = false
  try {
    // 本地数据先秒开（后端纯本地查询，不等 TMDB）
    const data = await api(personUrl(context), { signal: context.signal })
    if (!current(context)) return
    p.value = data
  } catch (e) {
    if (!current(context)) return
    // TV 跳转带 query 建档：无人物行时自动建档后重取（跳转本身零等待，
    // 加载态收敛在此，杜绝连点竞态）；直接访问无 query 仍 404。
    const msg404 = String((e && e.message) || '')
    if (msg404.startsWith('404') && (qname || qprofile)) {
      ensuring.value = true
      try {
        await api('/api/persons/ensure', {
          method: 'POST',
          body: JSON.stringify({ tmdb_id: Number(context.id), name: qname, profile_path: qprofile }),
          signal: context.signal,
        })
        if (!current(context)) return
        const data = await api(personUrl(context), { signal: context.signal })
        if (!current(context)) return
        p.value = data
      } catch (e2) {
        if (!current(context)) return
        err.value = '人物建档失败：' + e2.message
        return
      } finally {
        if (current(context)) ensuring.value = false
      }
    } else {
      err.value = '人物不存在：' + e.message
      return
    }
  }
  if (!p.value) return
  try {
    // 简介从未抓过才后台补齐，头像/参演/执导已随首屏展示
    if (!(p.value.biography || '').trim() && !(p.value.bio_fetched_at || 0)) {
      bioLoading.value = true
      try {
        const full = await api(personUrl(context, true), { method: 'POST', signal: context.signal })
        // 路由已切走则丢弃过期回包
        if (current(context)) p.value = full
      } catch (e) { if (current(context)) bioMsg.value = '简介加载失败，可点击更新简介重试：' + e.message }
      finally {
        if (current(context)) bioLoading.value = false
      }
    }
  } catch (e) {
    if (current(context)) err.value = '人物不存在：' + e.message
  }
}
async function refreshBio() {
  if (disposed || !p.value || bioRefreshing.value || bioLoading.value) return
  const context = { id: String(route.params.tmdb_id), media: mediaParam(),
    generation: loadGeneration, signal: controller.signal }
  bioRefreshing.value = true
  bioMsg.value = ''
  try {
    const data = await api(personUrl(context, true), { method: 'POST', signal: context.signal })
    if (!current(context)) return
    p.value = data
    bioMsg.value = (p.value.biography || '').trim() ? '已更新' : '远端暂无简介'
  } catch (e) {
    if (current(context)) bioMsg.value = '更新失败：' + e.message
  } finally { if (current(context)) bioRefreshing.value = false }
}
onMounted(() => {
  load()
  unsubLib = onLibChange(() => load())
})
onUnmounted(() => { disposed = true; loadGeneration++; controller?.abort(); unsubLib?.() })
watch(() => route.params.tmdb_id, load)
</script>
<style scoped>
.person-photo { flex: none; aspect-ratio: 2 / 3; object-fit: cover; border-radius: var(--jz-radius-m); box-shadow: var(--jz-shadow-menu); }
.hero-heading { overflow-wrap: anywhere; }
.person-bio .media-overview { margin: 0; }
.work-wall { display: grid; grid-template-columns: repeat(auto-fill, minmax(var(--poster-min, var(--jz-poster-min)), 1fr)); }
.work-card { min-width: 0; color: var(--jz-text); text-decoration: none; border-radius: var(--jz-radius-m); }
.poster-wrap { border-radius: inherit; overflow: hidden; background: var(--jz-surface-2); }
.work-title { margin-top: var(--jz-gap-s); font-size: var(--jz-font-l); font-weight: 600; line-height: 1.45; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
.work-meta { margin-top: 3px; color: var(--jz-text-dim); font-size: var(--jz-font-m); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.work-meta:empty { display: none; }
.work-card:is(:hover, :focus-visible) .work-title { color: var(--jz-link); }
@media (min-width: 701px) {
  .person-photo { width: clamp(112px, 10vw, 144px); }
  .hero-info { align-self: center; }
  .hero-heading { display: flex; flex-wrap: wrap; gap: var(--jz-gap-xs) var(--jz-gap-l); align-items: baseline; }
  .hero-heading h1, .hero-heading .meta-line { margin: 0; }
  .hero-heading .meta-line:last-child { flex-basis: 100%; }
  .person-bio { margin-top: var(--jz-gap-m); }
}
@media (max-width: 700px) {
  .meta-line { text-wrap: balance; }
  .work-wall { grid-template-columns: repeat(auto-fill, minmax(min(var(--jz-mobile-poster-min), 100%), 1fr)); }
  .work-title { font-size: var(--jz-font-m); }
  .work-meta { font-size: var(--jz-font-s); }
}
</style>
