<template>
  <section v-if="current || loading || message" class="online-recommendations" aria-label="在线推荐" data-online-recommendations>
    <header v-if="current" class="recommendation-heading">
      <h2 v-if="groups.length === 1">{{ current.title }}</h2>
      <div v-else role="group" aria-label="推荐片单" class="recommendation-choices">
        <JzButton v-for="group in groups" :key="group.key" variant="ghost"
          :data-online-recommendation-group="group.key" :aria-pressed="current === group"
          @click="selection = group.key">{{ group.title }}</JzButton>
      </div>
      <span class="recommendation-sample">选自本来源最近更新的 {{ data.sampled }} 项</span>
      <div v-if="bounds.left || bounds.right" class="recommendation-arrows">
        <JzButton variant="ghost" icon="chevron-left" icon-only aria-label="向左滚动推荐" :disabled="!bounds.left" @click="scroll(-1)" />
        <JzButton variant="ghost" icon="chevron-right" icon-only aria-label="向右滚动推荐" :disabled="!bounds.right" @click="scroll(1)" />
      </div>
    </header>
    <div v-if="loading || message" class="online-related-state" role="status">
      <template v-if="loading"><Spinner :size="16" />正在读取推荐…</template>
      <template v-else>
        <span>{{ message }}</span>
        <JzButton variant="ghost" icon="refresh" data-online-recommendation-retry :disabled="!active"
          @click="sourceChanged ? $emit('reload-source') : retry++">{{ sourceChanged ? '重新加载来源' : '重试推荐' }}</JzButton>
      </template>
    </div>
    <div v-if="current" :key="current.key" ref="row" class="recommendation-row" role="group"
      :aria-label="current.title" @scroll="measure">
      <OnlineCatalogCard v-for="item in current.items" :key="item.external_id" group="recommendation"
        :item="item" :poster-generation="revision" :disabled="disabled" @detail="$emit('detail', $event)" />
    </div>
  </section>
</template>

<script setup>
import { computed, onUnmounted, ref, shallowRef, watch } from 'vue'
import { catalogScopeChanged, createOnlineCatalogClient } from '../onlineCatalog.js'
import { canScroll, scrollStep } from '../recentPlayed.js'
import JzButton from './JzButton.vue'
import OnlineCatalogCard from './OnlineCatalogCard.vue'
import Spinner from './Spinner.vue'

const props = defineProps({
  source: { type: Object, required: true },
  active: Boolean,
  disabled: Boolean,
  revision: { type: Number, required: true },
})
defineEmits(['detail', 'reload-source'])

const client = createOnlineCatalogClient()
const data = shallowRef(null), selection = ref(''), loading = ref(false), message = ref(''), sourceChanged = ref(false)
const retry = ref(0)
const groups = computed(() => [
  { key: 'trending', title: '正在热播', items: data.value?.trending },
  { key: 'personalized', title: '猜你喜欢', items: data.value?.personalized },
  { key: 'top_rated', title: '近期高分', items: data.value?.top_rated },
].filter(group => group.items?.length))
const current = computed(() => groups.value.find(group => group.key === selection.value) || groups.value[0])

// The parent keys this component by source and configuration. Keep an already
// displayed shelf mounted while a detail owns focus, including its scroll offset.
let settled = ''
watch([() => props.active, () => props.revision, retry], async ([active, version, attempt], previous, onCleanup) => {
  // Clearing history must also retire the personalized list if a later read fails.
  if (previous[1] !== version && data.value?.personalized.length) data.value = { ...data.value, personalized: [] }
  const key = version + '/' + attempt
  if (!active || settled === key) return
  let cancelled = false
  onCleanup(() => { cancelled = true; client.cancel(); loading.value = false })
  loading.value = true
  try {
    const response = await client.recommendations(props.source.id)
    if (cancelled || !response) return
    sourceChanged.value = response.configuration_token !== props.source.configuration_token
    if (sourceChanged.value) {
      data.value = null
      message.value = '视频源配置已变化。'
    } else if (response.status === 'deferred') {
      message.value = '推荐暂缓加载。'
    } else {
      data.value = response.status === 'ready' ? response : null
      message.value = data.value?.partial ? '部分推荐暂时无法读取。' : ''
    }
  } catch (error) {
    if (cancelled) return
    sourceChanged.value = catalogScopeChanged(error)
    if (sourceChanged.value) data.value = null
    message.value = sourceChanged.value ? '来源或观看权限已变化。' : '暂时无法读取推荐。'
  } finally {
    if (!cancelled) { settled = key; loading.value = false }
  }
}, { immediate: true })
onUnmounted(() => client.close())

const row = ref(null), bounds = ref(canScroll())
function measure() { bounds.value = canScroll(row.value || {}) }
function scroll(direction) {
  const element = row.value
  if (element) element.scrollBy({ left: direction * scrollStep(element.clientWidth) })
}
watch(row, (element, _, onCleanup) => {
  measure()
  if (element && typeof ResizeObserver === 'function') {
    const observer = new ResizeObserver(measure)
    observer.observe(element)
    onCleanup(() => observer.disconnect())
  }
}, { flush: 'post' })
watch(current, measure, { flush: 'post' })
</script>

<style scoped>
.online-recommendations { margin-top: var(--jz-gap-l); min-width: 0; }
.recommendation-heading, .recommendation-choices, .recommendation-arrows { display: flex; align-items: center; flex-wrap: wrap; gap: var(--jz-gap-xs) var(--jz-gap-l); }
.recommendation-heading { margin-bottom: var(--jz-gap-s); }
.recommendation-heading h2, .recommendation-choices > .jz-button { margin: 0; font-size: clamp(1.125rem, 1.6vw, 1.5rem); letter-spacing: -.02em; font-weight: 600; }
.recommendation-choices > .jz-button { position: relative; border: 0; padding: var(--jz-gap-xs) 0; background: transparent; }
.recommendation-choices > .jz-button[aria-pressed="true"]::after { content: ''; position: absolute; inset: auto 0 0; height: 2px; background: var(--jz-accent); }
.recommendation-sample { color: var(--jz-text-dim); font-size: var(--jz-font-s); }
.recommendation-arrows { margin-left: auto; gap: 0; }
.recommendation-row { display: flex; gap: var(--jz-gap-l); overflow-x: auto; padding: 5px 5px var(--jz-gap-s); margin-inline: -5px; overscroll-behavior-x: contain; scroll-snap-type: x proximity; scroll-padding-inline: 5px; scrollbar-width: thin; }
.recommendation-row > .card { flex: none; width: var(--poster-min, 150px); background: transparent; overflow: visible; scroll-snap-align: start; }
.recommendation-row:has([data-online-weekly-clicks]) :deep([data-online-total-clicks]:only-child) { margin-top: 1lh; }
.recommendation-row :deep(.card-meta) { display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 2; white-space: normal; overflow-wrap: anywhere; }
@media (max-width: 700px) {
  .online-recommendations { margin-top: var(--jz-gap-s); }
  .recommendation-heading { margin-bottom: var(--jz-gap-xs); }
  .recommendation-choices { column-gap: var(--jz-gap-m); }
  .recommendation-arrows { display: none; }
  .recommendation-row { gap: var(--jz-gap-s); }
  .recommendation-row > .card { width: max(var(--jz-mobile-poster-min), clamp(110px, 31%, 118px)); }
}
</style>
