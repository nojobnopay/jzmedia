<template>
  <span v-if="part === 'badge' && metrics.label" class="online-score online-score-badge"
    :data-online-score="metrics.source" :title="metrics.description">{{ metrics.label }}</span>
  <span v-else-if="part !== 'badge' && (metrics.weekly || metrics.total || part === 'detail' && metrics.label)"
    class="online-metrics" :class="{ 'online-metrics-detail': part === 'detail' }" :title="metrics.description">
    <span v-if="part === 'detail' && metrics.label" class="online-score" :data-online-score="metrics.source">{{ metrics.label }}</span>
    <span v-if="metrics.weekly" data-online-weekly-clicks>{{ metrics.weekly }}</span>
    <span v-if="metrics.total" data-online-total-clicks>{{ metrics.total }}</span>
  </span>
</template>

<script setup>
defineProps({
  metrics: { type: Object, required: true },
  part: { type: String, default: 'counts' },
})
</script>

<style scoped>
.online-score, .online-metrics { font-size: var(--jz-font-s); font-variant-numeric: tabular-nums; line-height: 1.5; }
.online-score { display: inline-block; background: var(--jz-surface-2); color: var(--jz-star); border-radius: var(--jz-radius-s); padding: 2px var(--jz-gap-xs); font-weight: 600; }
.online-score[data-online-score="douban"] { color: var(--jz-success); }
.online-score-badge { position: absolute; inset: auto auto var(--jz-gap-xs) var(--jz-gap-xs); max-width: calc(100% - 40px); box-sizing: border-box; background: var(--jz-overlay); overflow-wrap: anywhere; }
.online-metrics { display: grid; margin-top: 3px; color: var(--jz-text-dim); }
.online-metrics > span { word-break: keep-all; overflow-wrap: anywhere; }
.online-metrics-detail { display: flex; flex-wrap: wrap; align-items: baseline; margin-top: var(--jz-gap-s); font-size: var(--jz-font-m); gap: var(--jz-gap-xs) var(--jz-gap-m); }
.online-metrics-detail .online-score { font-size: inherit; }
</style>
