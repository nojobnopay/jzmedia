<template>
  <section v-if="loading || error || rows.length" class="online-continue" aria-label="继续观看" data-online-continue-row>
    <ContinueWatchingShelf title="继续观看" :count="visibleRows.length" :loading="loading">
      <template #actions>
        <JzButton variant="ghost" size="compact" icon="history" data-online-records-open @click="$emit('all')">查看全部</JzButton>
      </template>
      <template #feedback>
        <p v-if="error" class="online-continue-feedback" role="status">{{ error }}<JzButton variant="ghost" icon="refresh" :loading="loading" @click="$emit('retry')">重试</JzButton></p>
        <OnlineSkeleton v-if="loading && !rows.length" variant="continue" :count="4" label="正在读取观看记录…" />
      </template>
      <OnlineRecordCard v-for="row in visibleRows" :key="row.item.id" :row="row" compact :disabled="disabled" :starting="starting" :reason-label="reasonLabel"
        @detail="$emit('detail', $event)" @resume="$emit('resume', $event)" @expired="$emit('expired')" />
    </ContinueWatchingShelf>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import ContinueWatchingShelf from './ContinueWatchingShelf.vue'
import JzButton from './JzButton.vue'
import OnlineRecordCard from './OnlineRecordCard.vue'
import OnlineSkeleton from './OnlineSkeleton.vue'
const props = defineProps({
  rows: { type: Array, default: () => [] },
  loading: Boolean,
  error: { type: String, default: '' },
  disabled: Boolean,
  starting: Boolean,
  reasonLabel: { type: Function, default: () => '视频源暂不可用，记录已保留。' },
})
defineEmits(['detail', 'resume', 'retry', 'all', 'expired'])
const visibleRows = computed(() => props.rows.slice(0, 12))
</script>

<style scoped>
.online-continue { min-width: 0; margin-block: var(--jz-gap-l) var(--jz-gap-2xl); }
.online-continue-feedback { display: flex; align-items: center; flex-wrap: wrap; gap: var(--jz-gap-s); margin: 0; color: var(--jz-text-dim); font-size: var(--jz-font-s); }
.online-continue :deep(.online-skeleton) { margin-top: 0; }
@media (max-width: 700px) { .online-continue { margin-block: var(--jz-gap-m); } }
</style>
