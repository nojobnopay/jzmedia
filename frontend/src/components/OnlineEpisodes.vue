<template>
  <section class="online-episode-picker" aria-label="选择播放条目" data-online-episodes>
    <header class="online-episode-heading">
      <h3>{{ kind === 'tv' ? '选集播放' : '播放版本' }}<span>{{ entries.length }} {{ kind === 'tv' ? '集' : '项' }}</span></h3>
      <slot name="lines" />
    </header>
    <div class="online-episode-status">
      <span v-if="readyCount && kind === 'tv'" class="online-episode-summary" data-online-episode-summary>
        <AppIcon name="check-circle" :size="17" />
        {{ pageReady ? `本页 ${readyCount} 集均已缓存` : `本页已缓存 ${readyCount} 集` }}
      </span>
      <slot name="status" />
    </div>
    <div v-if="entries.length > 1 || lastIndex >= 0" class="online-episode-controls">
      <div class="online-episode-tools">
        <JzField v-if="entries.length > 1" id="online-episode-order" label="排序"><template #default="field"><select :id="field.id" :value="order" :disabled="busy" data-online-entry-order @change="changeOrder($event.target.value)"><option value="asc">正序</option><option value="desc">倒序</option></select></template></JzField>
        <JzButton v-if="lastIndex >= 0" variant="ghost" icon="history" :disabled="busy" data-online-locate-last @click="locateLast">定位上次观看</JzButton>
      </div>
      <div v-if="groups.length > 1 && kind === 'tv'" class="jz-episode-jump online-episode-jump">
        <input :value="jump" type="text" inputmode="numeric" maxlength="8" aria-label="定位集号" placeholder="集号"
          :disabled="busy" :aria-invalid="!!jumpError" data-online-entry-jump
          @input="jump = $event.target.value; jumpError = ''" @keydown.enter.prevent="jumpToEpisode" />
        <JzButton variant="ghost" :disabled="busy || !jump.trim()" data-online-entry-go @click="jumpToEpisode">跳转</JzButton>
        <span v-if="jumpError" role="alert">{{ jumpError }}</span>
      </div>
    </div>
    <OnlineEpisodePager v-if="groups.length > 1" :groups="groups" :index="groupIndex" :busy="busy" @change="changeGroup" />
    <div v-if="visibleEntries.length" class="online-entries online-episode-grid" data-online-visible-entries>
      <JzButton v-for="row in visibleEntries" :key="row.index" :ref="button => setEntryButton(row.index, button)"
        class="online-entry" :data-online-entry="row.entry.label" :data-online-entry-index="row.index"
        :data-located="row.index === highlight || undefined" :data-state="row.cache?.state"
        :data-online-entry-current="row.index === currentIndex || undefined" :data-online-entry-last="row.index === lastIndex || undefined"
        :aria-current="row.index === currentIndex ? 'true' : undefined" :disabled="busy || playbackDisabled || !row.playable"
        :aria-label="row.description" :title="row.description" @click="play(row.entry)">
        <span class="online-episode-label">{{ row.entry.label }}</span>
        <AppIcon v-if="row.cache?.state === 'ready' && kind === 'tv' && !pageReady"
          class="online-entry-check" data-online-entry-cache="ready" name="check" :size="15" />
        <span v-if="row.watch || row.cacheLabel || !row.playable" class="online-episode-marker">
          <span v-if="row.watch">{{ row.watch }}</span>
          <span v-if="row.cacheLabel" :data-online-entry-cache="row.cache.state">{{ row.cacheLabel }}</span>
          <span v-if="!row.playable">不可播放</span>
        </span>
        <span v-if="row.progress" class="online-entry-progress" :class="{ 'is-download': row.downloading }"
          :style="{ width: row.progress + '%' }" aria-hidden="true" />
      </JzButton>
    </div>
    <p v-else class="online-episode-empty">当前线路暂无播放条目。</p>
    <p v-for="group in unsupported" :key="group.reason" class="online-episode-unsupported">
      {{ group.labels.join('、') }}（{{ group.reason }}）
    </p>
  </section>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import AppIcon from './AppIcon.vue'
import JzButton from './JzButton.vue'
import JzField from './JzField.vue'
import OnlineEpisodePager from './OnlineEpisodePager.vue'
import { ONLINE_EPISODE_GROUP_SIZE, onlineEpisodeGroups, onlineEpisodeNumberIndex, onlineEntryIndex, onlineEntryPlayable, onlineEntryReason } from '../onlineEpisodes.js'
import { onlineCachePercent, onlineCacheProgress, onlineCacheState } from '../onlineCache.js'
import '../styles/onlineEpisodes.css'

const props = defineProps({
  itemKey: { type: String, default: '' },
  lineId: { type: String, default: '' },
  kind: { type: String, default: 'tv' },
  entries: { type: Array, default: () => [] },
  cacheLookup: { type: Function, default: () => null },
  busy: Boolean,
  playbackDisabled: Boolean,
  currentIdentity: { type: Object, default: null },
  lastIdentity: { type: Object, default: null },
  lastProgress: { type: Object, default: null },
  reasonLabel: { type: Function, default: onlineEntryReason },
})
const emit = defineEmits(['play'])
const groupSize = ONLINE_EPISODE_GROUP_SIZE
const order = ref('asc'), groupIndex = ref(0)
const jump = ref(''), jumpError = ref(''), highlight = ref(-1)
const currentIndex = computed(() => onlineEntryIndex(props.entries, props.currentIdentity, props.itemKey, props.lineId))
const lastIndex = computed(() => onlineEntryIndex(props.entries, props.lastIdentity, props.itemKey, props.lineId))
const groups = computed(() => onlineEpisodeGroups(props.entries, order.value))
const visibleEntries = computed(() => {
  const rows = groups.value.find(group => group.index === groupIndex.value)?.entries || []
  return rows.map(({ entry, index }) => {
    const cache = props.cacheLookup(entry.identity)
    const downloading = cache?.state === 'downloading'
    const state = cache ? onlineCacheState(cache.state) : ''
    const readyIcon = cache?.state === 'ready' && props.kind === 'tv'
    const cacheLabel = readyIcon ? '' : downloading ? ['缓存中', onlineCachePercent(cache)].join(' ').trim() : state
    const watch = index === currentIndex.value ? '正在播放' : index === lastIndex.value ? '上次观看' : ''
    const allowed = playable(entry)
    const reason = allowed ? '' : props.reasonLabel(entry.reason)
    const description = [entry.label, watch, cacheLabel || state, reason].filter(Boolean).join('，')
    const progress = downloading ? onlineCacheProgress(cache) * 100 : index === lastIndex.value ? watchedPercent.value : 0
    return { entry, index, cache, cacheLabel, watch, playable: allowed, reason, description, downloading, progress }
  })
})
const watchedPercent = computed(() => {
  const last = props.lastProgress
  if (!last || !Number.isFinite(last.position) || !(last.duration > 0)) return 0
  return last.completed ? 100 : Math.min(100, Math.max(0, last.position / last.duration * 100))
})
const readyCount = computed(() => visibleEntries.value.filter(row => row.cache?.state === 'ready').length)
const pageReady = computed(() => readyCount.value === visibleEntries.value.length)
const unsupported = computed(() => {
  const groups = new Map()
  for (const { entry, reason } of visibleEntries.value) {
    if (!reason) continue
    if (!groups.has(reason)) groups.set(reason, [])
    groups.get(reason).push(entry.label)
  }
  return Array.from(groups, ([reason, labels]) => ({ reason, labels }))
})
const buttons = new Map()
let interacted = false, locating = 0, disposed = false

function playable(entry) { return onlineEntryPlayable(entry, props.itemKey, props.lineId) }
function preferredGroup() {
  const index = currentIndex.value >= 0 ? currentIndex.value : lastIndex.value
  return index >= 0 ? Math.floor(index / groupSize) : 0
}
function reconcile() {
  if (!interacted) groupIndex.value = preferredGroup()
  else if (!groups.value.some(group => group.index === groupIndex.value)) groupIndex.value = groups.value[0]?.index || 0
}
watch(() => [props.itemKey, props.lineId], () => {
  locating++; interacted = false; order.value = 'asc'; groupIndex.value = preferredGroup()
}, { immediate: true })
watch(() => [props.entries, props.currentIdentity, props.lastIdentity], reconcile, { immediate: true })
// Progress polling can replace the array without changing the episodes. A
// refreshed catalogue, however, may put a different episode at this position.
watch(() => props.entries, (entries, previous) => {
  const index = highlight.value
  if (index < 0) return
  const before = previous[index], after = entries[index]
  if (before?.label !== after?.label || before?.identity?.episode_id !== after?.identity?.episode_id) {
    locating++
    highlight.value = -1
  }
})
watch([() => props.itemKey, () => props.lineId, order, groupIndex], () => {
  jump.value = jumpError.value = ''
  highlight.value = -1
}, { flush: 'sync' })

function changeOrder(value) {
  if (props.busy || !['asc', 'desc'].includes(value)) return
  locating++; interacted = true; order.value = value
  groupIndex.value = groups.value[0]?.index || 0
}
function changeGroup(index) {
  locating++; interacted = true; groupIndex.value = index
}
function setEntryButton(index, button) {
  if (button) buttons.set(index, button)
  else buttons.delete(index)
}
function jumpToEpisode() {
  if (props.busy) return
  const index = onlineEpisodeNumberIndex(props.entries, jump.value)
  if (index < 0) { jumpError.value = '未找到该集'; return }
  return locate(index, false)
}
function locateLast() { return locate(lastIndex.value, true) }
async function locate(index, last) {
  if (props.busy || index < 0) return false
  const ticket = ++locating
  const item = props.itemKey, line = props.lineId, identity = props.lastIdentity
  interacted = true; groupIndex.value = Math.floor(index / groupSize)
  jump.value = jumpError.value = ''
  highlight.value = last ? -1 : index
  await nextTick()
  // An already-visible group may not schedule this component's own render.
  // Allow the caller's synchronous item/line change to enqueue its parent
  // update, then wait for that update before checking the exposed child props.
  await nextTick()
  if (disposed || locating !== ticket || props.busy || props.itemKey !== item || props.lineId !== line
    || last && (props.lastIdentity !== identity || lastIndex.value !== index)) return false
  const button = buttons.get(index)
  if (typeof button?.el?.focus === 'function') button.focus?.({ preventScroll: true })
  button?.el?.scrollIntoView?.({ block: 'nearest', inline: 'nearest', behavior: 'instant' })
  return true
}
function play(entry) { if (!props.busy && !props.playbackDisabled && playable(entry)) emit('play', entry) }
onBeforeUnmount(() => { disposed = true; locating++; buttons.clear() })
defineExpose({ locateLast, groupIndex, order })
</script>
