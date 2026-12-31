<template>
  <article class="online-cache-item" :data-online-cache-item="item.item_id" @click="clickText">
    <div class="online-cache-cover">
      <JzButton ref="poster" class="online-poster-button" variant="ghost" :data-online-cache-detail="item.item_id"
        :aria-label="(selecting ? '选择缓存 ' : '打开缓存详情 ') + item.title"
        :aria-pressed="selecting ? selectionState : undefined" :title="summary"
        :aria-describedby="'cache-summary-' + item.item_id" :disabled="selecting && !selectable.length"
        @click="activate">
        <OnlineArtwork compact :path="item.poster_path || ''" :title="item.title" :retry-key="retryKey" />
        <span v-if="selecting" class="online-cache-mark" data-online-cache-mark aria-hidden="true">
          <AppIcon v-if="selectionState === 'mixed'" name="minus" :size="18" />
          <AppIcon v-else-if="selectionState" name="check" :size="18" />
        </span>
        <span v-if="status" class="online-cache-badge" :class="{ 'is-failed': counts.failed }">{{ status }}</span>
        <span v-if="!downloading" class="online-cache-caption" aria-hidden="true">
          <AppIcon v-if="complete" name="check-circle" :size="16" />
          <AppIcon v-else name="download" :size="16" />
          <span>{{ caption }}</span>
        </span>
      </JzButton>
      <OnlineCacheProgress v-if="downloading" :entry="downloading" compact />
      <JzButton v-if="single && complete && !selecting" class="online-cache-play" icon="play" icon-only
        :disabled="!enabled" :aria-label="'播放 ' + item.title + ' ' + (movie ? single.line_label : single.label)"
        :data-online-cache-play="single.id" @click="$emit('detail', item, single)" />
    </div>
    <h2 class="card-title" :title="item.title">{{ item.title }}</h2>
    <div class="online-cache-info">
      <span class="card-meta" :title="item.source_name">{{ item.source_name }}</span>
      <JzButton size="compact" variant="ghost" class="online-cache-manage" aria-haspopup="dialog"
        :aria-label="manageLabel + ' ' + item.title" :data-online-cache-toggle="item.item_id" @click="$emit('manage')">{{ manageLabel }}</JzButton>
    </div>
    <span :id="'cache-summary-' + item.item_id" class="sr-only" data-online-cache-summary>{{ summary }}</span>
  </article>
</template>

<script setup>
import { computed, ref } from 'vue'
import AppIcon from './AppIcon.vue'
import JzButton from './JzButton.vue'
import OnlineArtwork from './OnlineArtwork.vue'
import OnlineCacheProgress from './OnlineCacheProgress.vue'
import { onlineCacheState } from '../onlineCache.js'

const props = defineProps({
  item: { type: Object, required: true },
  enabled: Boolean,
  selecting: Boolean,
  selected: { type: Set, required: true },
  retryKey: Number,
})
const emit = defineEmits(['detail', 'manage', 'select'])
const poster = ref(null)
const movie = computed(() => props.item.kind === 'movie')
const manageLabel = computed(() => movie.value ? '线路管理' : '分集管理')
const single = computed(() => props.item.entries.length === 1 ? props.item.entries[0] : null)
const downloading = computed(() => props.item.entries.find(entry => entry.state === 'downloading'))
const complete = computed(() => props.item.ready_count > 0 && props.item.ready_count === props.item.total_count)
const counts = computed(() => {
  const totals = {}
  for (const { state } of props.item.entries) totals[state] = (totals[state] || 0) + 1
  return totals
})
const selectable = computed(() => props.item.entries.filter(entry => entry.state !== 'deleting').map(entry => entry.id))
const selectedCount = computed(() => selectable.value.filter(id => props.selected.has(id)).length)
function activate() {
  if (!props.selecting) emit('detail', props.item)
  else if (selectable.value.length) emit('select', selectable.value, selectedCount.value !== selectable.value.length)
}
function clickText(event) {
  // Preserve the existing keyboard target and navigation origin for the entire card.
  if (event.target.closest('button')) return
  poster.value?.focus({ preventScroll: true })
  activate()
}
const selectionState = computed(() => !selectedCount.value ? false : selectedCount.value === selectable.value.length ? true : 'mixed')
const unit = computed(() => movie.value ? '条线路' : '集')
const caption = computed(() => {
  const { ready_count, total_count } = props.item
  if (single.value) return movie.value ? (complete.value ? '已缓存' : single.value.line_label) : single.value.label
  return (complete.value ? total_count : `${ready_count}/${total_count}`) + ' ' + unit.value
})
const status = computed(() => {
  const { failed, downloading, queued, paused, deleting } = counts.value
  if (props.selecting) return failed ? `${failed} 项失败` : ''
  if (downloading && !single.value) return caption.value + (failed ? ` · ${failed}${movie.value ? '条' : '集'}失败` : '')
  if (failed) return single.value ? '缓存失败' : `${failed} ${movie.value ? '条' : '集'}失败`
  if (downloading) return '正在缓存'
  if (queued) return '等待缓存'
  if (paused) return '已暂停'
  if (deleting) return '正在删除'
  return ''
})
const summary = computed(() => {
  const { source_name, ready_count, total_count } = props.item
  const states = ['downloading', 'queued', 'paused', 'failed', 'deleting'].filter(state => counts.value[state])
  return [source_name, `${ready_count} / ${total_count} ${unit.value}已缓存`,
    ...states.map(state => `${counts.value[state]} ${unit.value}${onlineCacheState(state)}`),
    props.selecting && selectedCount.value && `已选 ${selectedCount.value} ${unit.value}`].filter(Boolean).join(' · ')
})
</script>
