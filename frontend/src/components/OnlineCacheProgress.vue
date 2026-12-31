<template>
  <div class="online-cache-progress" :class="{ 'online-cache-progress--cover': compact }" data-online-cache-progress>
    <div class="online-cache-progress-heading">
      <span><template v-if="!compact">正在缓存 · </template>{{ label }}</span>
      <strong>{{ percent || downloaded }}</strong>
    </div>
    <progress :value="fraction ?? undefined" max="1" :aria-label="label + ' 缓存进度'"
      :aria-valuetext="percent || '已下载 ' + downloaded" />
    <div class="online-cache-progress-stats">
      <span v-if="!compact && percent">已下载 {{ downloaded }}<template v-if="entry.total_bytes"> / {{ onlineCacheBytes(entry.total_bytes) }}</template></span>
      <span v-if="!compact && entry.total_resources > 1">{{ entry.completed_resources }} / {{ entry.total_resources }} 个资源</span>
      <span v-if="compact && caption" aria-hidden="true">{{ caption }}</span>
      <span v-if="Number.isFinite(entry.speed_bytes_per_second)">{{ onlineCacheBytes(entry.speed_bytes_per_second) }}/s</span>
    </div>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import { onlineCacheBytes, onlineCachePercent, onlineCacheProgress } from '../onlineCache.js'

const props = defineProps({ entry: { type: Object, required: true }, compact: Boolean, caption: String })
const label = computed(() => {
  const { line_label: line, label, identity } = props.entry
  return identity.kind === 'movie' ? line : props.compact ? label : [label, line].filter(Boolean).join(' · ')
})
const fraction = computed(() => onlineCacheProgress(props.entry))
const percent = computed(() => onlineCachePercent(props.entry))
const downloaded = computed(() => onlineCacheBytes(props.entry.downloaded_bytes))
</script>
