<template>
  <section v-if="items.length || allMode || error || (settled && hasCatalogue)" class="cw" aria-label="最近播放">
    <ContinueWatchingShelf ref="shelf" :count="visibleItems.length" :loading="loading"
      :title="allMode ? '最近播放' : visibleItems.length || error ? '继续观看' : ''">
      <template #actions>
        <JzButton variant="ghost" size="compact" :aria-pressed="allMode" @click="toggleAll" icon="history">
          {{ allMode ? '只看未看完' : '全部最近播放' }}
        </JzButton>
      </template>
      <template #feedback>
        <p v-if="error" class="cw-message" role="status">最近播放读取失败
          <JzButton variant="ghost" size="compact" @click="reload">重试</JzButton>
        </p>
        <p v-else-if="allMode && !items.length && !loading" class="cw-message">暂无最近播放记录</p>
      </template>
      <article v-for="m in visibleItems" :key="m.progress.version_id" class="cw-card">
        <router-link class="cw-link" :data-browse-focus="'recent-' + m.progress.version_id"
          :to="(kind === 'tv' ? '/tv/' : '/m/') + (m.show_id || m.id)">
          <div class="cw-art">
            <img v-if="m.poster_path && !failedPosters.has(m.poster_path)" :src="posterUrl(m.poster_path)"
              alt="" loading="lazy" @error="failedPosters.add(m.poster_path)" />
            <ArtworkPlaceholder v-else kind="poster" :label="m.title" />
          </div>
          <div class="cw-info">
            <span class="cw-name">{{ m.title }}<span v-if="m.version_count > 1" class="cw-versions"> ×{{ m.version_count }}</span></span>
            <small v-if="m.subtitle" class="cw-ep" :title="m.subtitle">{{ m.subtitle }}</small>
            <span class="cw-progress-text">{{ recentProgressLabel(m) }}</span>
            <span v-if="canResumeRecent(m) && m.progress.duration > 0" class="cw-bar" aria-hidden="true">
              <span :style="{ width: progressWidth(m.progress) }"></span>
            </span>
          </div>
        </router-link>
        <JzButton v-if="!m.missing" class="cw-play" icon-only icon="play" :data-version="m.progress.version_id"
          :aria-label="(canResumeRecent(m) ? '继续播放 ' : '播放 ') + m.title + (m.subtitle ? ' ' + m.subtitle : '')"
          @pointerenter="preloadPlayer" @focus="preloadPlayer"
          @click="$emit('resume', m)" />
      </article>
    </ContinueWatchingShelf>
  </section>
</template>
<script setup>
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { api, posterUrl } from '../api.js'
import { preloadPlayer } from '../browseDialogs.js'
import { canResumeRecent, loadRecentAll, progressWidth, recentProgressLabel, saveRecentAll } from '../recentPlayed.js'
import ArtworkPlaceholder from './ArtworkPlaceholder.vue'
import ContinueWatchingShelf from './ContinueWatchingShelf.vue'
import JzButton from './JzButton.vue'

const props = defineProps({
  mediaLibraryId: { type: Number, default: null },
  kind: { type: String, default: 'movie' },
  featuredVersion: { type: Number, default: null },
  hasCatalogue: Boolean,
})
defineEmits(['resume'])

const items = ref([])
const loading = ref(false)
const settled = ref(false)
const error = ref(false)
const allMode = ref(loadRecentAll(localStorage))
const shelf = ref(null)
const failedPosters = reactive(new Set())
const featuredItem = computed(() => items.value.find(canResumeRecent) || null)
const visibleItems = computed(() => allMode.value ? items.value
  : items.value.filter(item => canResumeRecent(item) && item.progress.version_id !== props.featuredVersion))
const hasUnfinished = computed(() => !!featuredItem.value)
let seq = 0
let controller
let pending
function reload() {
  pending = fetchRecent()
  return pending
}
async function fetchRecent() {
  const current = ++seq
  controller?.abort()
  controller = new AbortController()
  loading.value = true
  error.value = false
  try {
    const p = new URLSearchParams({ limit: '20' })
    if (allMode.value) p.set('include_finished', 'true')
    if (props.mediaLibraryId != null) p.set('media_library', String(props.mediaLibraryId))
    const base = props.kind === 'tv' ? '/api/tv/recent-played' : '/api/movies/recent-played'
    const result = await api(base + '?' + p, { signal: controller.signal })
    if (current === seq) items.value = (result?.items || []).filter(item => item.progress?.version_id)
  } catch {
    if (current === seq) error.value = true
  } finally {
    if (current === seq) {
      loading.value = false
      settled.value = true
    }
  }
}
function toggleAll() {
  allMode.value = !allMode.value
  saveRecentAll(localStorage, allMode.value)
  reload()
}
watch([() => props.mediaLibraryId, () => props.kind], () => {
  items.value = []
  failedPosters.clear()
  settled.value = false
  reload()
}, { immediate: true, flush: 'sync' })
onUnmounted(() => { seq++; controller?.abort() })
function focusResume() {
  const item = visibleItems.value.find(canResumeRecent)
  if (item) shelf.value?.row?.querySelector(`[data-version="${item.progress.version_id}"]`)?.focus()
}
defineExpose({ reload, ready: () => pending, settled, featuredItem, hasUnfinished, focusResume })
</script>
<style scoped>
.cw { margin: 0 0 clamp(18px, 2vw, 30px); }
.cw-message { color: var(--jz-text-dim); font-size: var(--jz-font-m); }
@media (max-width: 700px) { .cw { margin-bottom: var(--jz-gap-l); } }
</style>
