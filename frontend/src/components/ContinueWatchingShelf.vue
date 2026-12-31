<template>
  <header class="cw-head">
    <h2 v-if="title">{{ title }}</h2>
    <div class="cw-actions">
      <slot name="actions" />
      <div v-if="bounds.left || bounds.right" class="cw-arrows">
        <JzButton variant="ghost" icon="chevron-left" icon-only :aria-label="'向左滚动' + title"
          :disabled="!bounds.left" @click="scroll(-1)" />
        <JzButton variant="ghost" icon="chevron-right" icon-only :aria-label="'向右滚动' + title"
          :disabled="!bounds.right" @click="scroll(1)" />
      </div>
    </div>
  </header>
  <slot name="feedback" />
  <div v-if="count" ref="row" class="cw-row" role="group" :aria-busy="loading"
    :aria-label="title + '列表，可左右滚动'" tabindex="0" @scroll="measure">
    <slot />
  </div>
</template>

<script setup>
import { ref, watch } from 'vue'
import { canScroll, scrollStep } from '../recentPlayed.js'
import JzButton from './JzButton.vue'

const props = defineProps({
  title: { type: String, required: true },
  count: { type: Number, required: true },
  loading: Boolean,
})
const row = ref(null), bounds = ref(canScroll())
function measure() { bounds.value = canScroll(row.value || {}) }
function scroll(direction) {
  const element = row.value
  if (element) element.scrollBy({ left: direction * scrollStep(element.clientWidth) })
}
watch([row, () => props.count], ([element], _, onCleanup) => {
  measure()
  if (!element) return
  if (typeof ResizeObserver !== 'undefined') {
    const observer = new ResizeObserver(measure)
    observer.observe(element)
    onCleanup(() => observer.disconnect())
  } else {
    globalThis.window?.addEventListener?.('resize', measure)
    onCleanup(() => globalThis.window?.removeEventListener?.('resize', measure))
  }
}, { flush: 'post' })
defineExpose({ row })
</script>

<style>
.cw-head, .cw-actions, .cw-arrows { display: flex; align-items: center; }
.cw-head { flex-wrap: wrap; gap: var(--jz-gap-s); margin-bottom: var(--jz-gap-s); }
.cw-head h2 { margin: 0; font-size: clamp(1.125rem, 1.6vw, 1.5rem); line-height: 1.3; }
.cw-actions { margin-left: auto; gap: var(--jz-gap-s); }
.cw-row {
  display: flex; gap: var(--jz-gap-m); overflow-x: auto; overscroll-behavior-x: contain;
  scroll-snap-type: x proximity; scroll-behavior: smooth; scrollbar-width: none;
  padding: 5px; margin: -5px; scroll-padding-inline: 5px;
}
.cw-row::-webkit-scrollbar { display: none; }
.cw-card {
  position: relative; display: grid; flex: 0 0 300px; min-width: 0;
  scroll-snap-align: start; border-radius: var(--jz-radius-l); background: var(--jz-surface);
}
.cw-card .cw-link {
  display: grid; grid-template-columns: 64px minmax(0, 1fr); align-items: center;
  gap: var(--jz-gap-m); min-width: 0; min-height: 112px; box-sizing: border-box;
  border: 0; border-radius: inherit; padding: var(--jz-gap-s);
  color: var(--jz-text); text-align: left; text-decoration: none;
  transition: background-color var(--jz-motion-fast);
}
.cw-card .cw-link:hover:not(:disabled) { background: var(--jz-surface-2); }
.cw-link:focus-visible, .cw-row:focus-visible { outline: 2px solid var(--jz-link); outline-offset: 3px; }
.cw-art { overflow: hidden; border-radius: var(--jz-radius-s); aspect-ratio: 2/3; background: var(--jz-surface-2); }
.cw-art img, .cw-art .artwork-placeholder { display: block; width: 100%; height: 100%; object-fit: cover; }
.cw-art .artwork-placeholder { display: flex; }
.cw-info { display: grid; gap: 3px; min-width: 0; line-height: 1.35; }
.cw-card:has(.cw-play) .cw-info { margin-right: calc(var(--jz-touch-target) + var(--jz-gap-s)); }
.cw-name { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; font-size: var(--jz-font-l); font-weight: 600; }
.cw-info small, .cw-versions, .cw-progress-text { font-size: var(--jz-font-s); font-weight: 400; color: var(--jz-text-dim); }
.cw-info small { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cw-progress-text { font-variant-numeric: tabular-nums; }
.cw-bar { position: absolute; inset: auto var(--jz-gap-s) 0; height: 3px; background: var(--jz-border); border-radius: var(--jz-radius-pill); overflow: hidden; pointer-events: none; }
.cw-bar > span { display: block; height: 100%; background: var(--jz-accent); transition: width var(--jz-motion-fast); }
.cw-card .cw-play {
  position: absolute; inset-inline-end: var(--jz-gap-s); top: 50%; transform: translateY(-50%);
  width: var(--jz-touch-target); height: var(--jz-touch-target); border-radius: 50%;
}
@media (max-width: 700px) {
  .cw-card { flex-basis: calc(100% - 52px); }
  .cw-card:only-child { flex-basis: min(345px, 100%); }
  .cw-name { font-size: var(--jz-font-m); }
}
@media (min-width: 550px) and (max-width: 700px) {
  .cw-row:has(> :nth-child(3)) .cw-card { flex-basis: calc((100% - 64px) / 2); }
}
@media (max-width: 700px), (hover: none) { .cw-arrows { display: none; } }
@media (prefers-reduced-motion: reduce) { .cw-row { scroll-behavior: auto; } }
</style>
