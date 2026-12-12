<template>
  <details ref="details" class="live-setting" :open="initiallyOpen">
    <summary ref="summary">
      <span class="live-setting-label">
        <strong>{{ title }}</strong>
        <small v-if="description">{{ description }}</small>
      </span>
      <span class="live-setting-status" :class="tone">
        {{ status }} <AppIcon name="chevron-down" :size="16" />
      </span>
    </summary>
    <div class="live-setting-body"><slot /></div>
  </details>
</template>

<script setup>
import { ref } from 'vue'
import AppIcon from './AppIcon.vue'

defineProps({ title: String, description: String, status: String, tone: String, initiallyOpen: Boolean })
const details = ref(null), summary = ref(null)
function reveal() {
  details.value.open = true
  summary.value.focus()
  summary.value.scrollIntoView({ block: 'start' })
}
defineExpose({ reveal })
</script>

<style scoped>
.live-setting:not(:first-child) { border-top: 1px solid var(--jz-border-strong); }
.live-setting summary {
  display: flex; justify-content: space-between; align-items: center; gap: var(--jz-gap-m);
  padding: var(--jz-gap-l); cursor: pointer; list-style: none; overflow-wrap: anywhere;
}
.live-setting summary::-webkit-details-marker { display: none; }
.live-setting summary:hover { background: var(--jz-surface-2); }
.live-setting summary:focus-visible { outline: 2px solid var(--jz-link); outline-offset: -3px; }
.live-setting-label { display: grid; gap: var(--jz-gap-xs); min-width: 0; }
.live-setting small { font-size: var(--jz-font-m); color: var(--jz-text-dim); line-height: 1.5; }
.live-setting-status { display: inline-flex; align-items: center; gap: var(--jz-gap-xs); font-size: var(--jz-font-m); flex: none; max-width: 48%; }
.live-setting-status :deep(svg) { flex: none; }
.live-setting[open] .live-setting-status :deep(svg) { transform: rotate(180deg); }
.live-setting-status.warn { color: var(--jz-warn); }
.live-setting-status.good { color: var(--jz-success); }
.live-setting-body { padding: 0 var(--jz-gap-l) var(--jz-gap-l); overflow-wrap: anywhere; }
</style>
