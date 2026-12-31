<template>
  <article class="card online-result" @click.self="openFromCaption" :class="{ 'online-related-card': group === 'related' }"
    :data-online-browse-id="group === 'browse' ? item.external_id : undefined">
    <JzButton ref="poster" class="online-poster-button" variant="ghost" :disabled="disabled"
      :data-online-result="group === 'browse' ? item.external_id : undefined"
      :data-online-related-id="group === 'related' ? item.external_id : undefined"
      :data-online-recommendation="group === 'recommendation' ? item.external_id : undefined"
      :aria-label="['查看详情 ' + item.title, metrics.reason].filter(Boolean).join('，')"
      :aria-description="metrics.description" @click="$emit('detail', item.external_id)">
      <OnlineArtwork :retry-key="posterGeneration" :path="item.poster_path" :title="item.title" :hide-note="!!metrics.label" />
      <span v-if="item.remarks" class="online-poster-remark" :title="item.remarks"
        :data-online-item-status="group === 'browse' ? '' : undefined">{{ item.remarks }}</span>
      <OnlineMetrics :metrics="metrics" part="badge" />
      <span class="online-poster-action" aria-hidden="true">
        <span v-if="!metrics.label">查看详情</span><AppIcon name="chevron-right" :size="16" />
      </span>
    </JzButton>
    <div class="t" @click="openFromCaption">
      <component :is="group === 'related' ? 'h4' : 'h3'" class="card-title" :title="item.title">{{ item.title }}</component>
      <OnlineMetrics :metrics="metrics" />
      <p v-if="subtitle" class="card-meta" :title="subtitle">{{ subtitle }}</p>
    </div>
  </article>
</template>

<script setup>
import { computed, ref } from 'vue'
import { onlineMetrics } from '../onlineMetrics.js'
import AppIcon from './AppIcon.vue'
import JzButton from './JzButton.vue'
import OnlineArtwork from './OnlineArtwork.vue'
import OnlineMetrics from './OnlineMetrics.vue'

const props = defineProps({
  item: { type: Object, required: true },
  group: { type: String, default: 'browse' },
  series: Boolean,
  disabled: Boolean,
  posterGeneration: { type: Number, default: 0 },
})
const emit = defineEmits(['detail'])
const poster = ref(null)
function openFromCaption() {
  if (props.disabled) return
  poster.value?.focus({ preventScroll: true })
  emit('detail', props.item.external_id)
}
const metrics = computed(() => onlineMetrics(props.item))
const subtitle = computed(() => {
  if (props.group === 'recommendation') return metrics.value.reason
  const item = props.item
  const kind = props.group === 'browse' && (item.kind === 'tv' ? '剧集' : item.kind === 'movie' ? '电影' : '')
  return [props.series && item.season ? '第 ' + item.season + ' 季' : '', item.year, item.category || kind].filter(Boolean).join(' · ')
})
</script>
