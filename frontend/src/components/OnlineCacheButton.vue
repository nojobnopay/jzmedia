<template>
  <JzButton class="online-cache-entry" :data-online-cache-entry="entry.id" :data-online-cache-state="entry.state"
    :data-online-cache-play="!editing && entry.state === 'ready' ? entry.id : undefined"
    :disabled="disabled" :aria-pressed="editing ? selected : undefined" :title="description"
    :aria-label="actionLabel + ' ' + name" :aria-description="description" @click="activate">
    <span v-if="editing" class="online-cache-tick" aria-hidden="true">
      <AppIcon v-if="selected" name="check" :size="14" />
    </span>
    <template v-else-if="entry.state === 'downloading'">
      <span v-if="fraction !== null" class="online-cache-fill" aria-hidden="true" data-online-cache-fill
        :style="{ width: (fraction * 100) + '%' }" />
      <AppIcon v-else name="download" :size="16" />
    </template>
    <AppIcon v-else :name="icon" :size="16" />
    <span class="online-cache-entry-text">
      <span>{{ movie ? entry.line_label : entry.label }}</span>
      <small v-if="hint" :class="{ 'online-cache-failed-label': entry.state === 'failed' }">{{ hint }}</small>
      <small v-if="!movie && multipleLines">{{ entry.line_label }}</small>
    </span>
  </JzButton>
</template>

<script setup>
import { computed } from 'vue'
import AppIcon from './AppIcon.vue'
import JzButton from './JzButton.vue'
import { onlineCacheBytes, onlineCacheError, onlineCachePercent, onlineCacheProgress, onlineCacheState } from '../onlineCache.js'

const props = defineProps({
  entry: { type: Object, required: true },
  name: { type: String, required: true },
  multipleLines: Boolean, enabled: Boolean, busy: Boolean, editing: Boolean, selected: Boolean,
})
const emit = defineEmits(['play', 'action', 'select'])
const movie = computed(() => props.entry.identity.kind === 'movie')
const fraction = computed(() => onlineCacheProgress(props.entry))
const percent = computed(() => onlineCachePercent(props.entry))
const downloaded = computed(() => onlineCacheBytes(props.entry.downloaded_bytes))
const icon = computed(() => ({
  ready: 'play', failed: 'refresh', paused: 'pause', queued: 'clock', deleting: 'trash',
})[props.entry.state])
const operation = computed(() => ({
  ready: 'play', failed: 'retry', paused: 'resume', downloading: 'pause', queued: 'pause',
})[props.entry.state])
const disabled = computed(() => props.busy || !operation.value || (!props.editing && !props.enabled && operation.value !== 'pause'))
const actionLabel = computed(() => {
  if (!operation.value) return '正在删除'
  if (props.editing) return '选择'
  return { play: '播放', retry: '重试', resume: '继续缓存', pause: '暂停缓存' }[operation.value]
})
const hint = computed(() => {
  const state = props.entry.state
  if (props.editing || (!props.enabled && operation.value !== 'pause')) return onlineCacheState(state)
  if (state === 'ready') return ''
  if (state === 'downloading') return '暂停 · ' + (percent.value || downloaded.value)
  if (state === 'queued') return '排队 · 暂停'
  return actionLabel.value
})
const description = computed(() => {
  const e = props.entry
  const size = e.total_bytes && e.state !== 'ready' ? downloaded.value + ' / ' + onlineCacheBytes(e.total_bytes) : downloaded.value
  return [props.name, onlineCacheState(e.state), e.state === 'downloading' && percent.value, size,
    e.total_resources && `${e.completed_resources} / ${e.total_resources} 个资源`,
    e.state === 'downloading' && Number.isFinite(e.speed_bytes_per_second) && onlineCacheBytes(e.speed_bytes_per_second) + '/s',
    e.error_code && onlineCacheError(e.error_code), !disabled.value && actionLabel.value].filter(Boolean).join(' · ')
})
function activate() {
  if (disabled.value) return
  if (props.editing) emit('select')
  else if (operation.value === 'play') emit('play')
  else emit('action', operation.value)
}
</script>
