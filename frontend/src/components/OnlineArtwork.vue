<template>
  <div ref="root" class="online-poster" :data-online-artwork-state="phase" :aria-busy="phase === 'loading' || phase === 'retry'" :role="image ? undefined : 'img'" :aria-label="image ? undefined : [title, stateText].filter(Boolean).join('，')">
    <img v-if="image" :src="image" :alt="title" decoding="async" referrerpolicy="no-referrer" @load="loaded" @error="decodeFailed" />
    <template v-else-if="!path || phase === 'missing' || phase === 'error'">
      <div v-if="compact" class="online-artwork-symbol" aria-hidden="true"><AppIcon name="image" :size="24" /></div>
      <template v-else>
        <ArtworkPlaceholder :label="title" />
        <span v-if="!hideNote" class="online-artwork-note" aria-hidden="true">暂无海报</span>
      </template>
    </template>
    <div v-else class="online-artwork-pending" aria-hidden="true" />
  </div>
</template>
<script setup>
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { onlineArtworkPath, onlineArtworkQueue } from '../onlineArtwork.js'
import { refreshViewing, registerViewingPlaybackCleanup, viewing } from '../viewing.js'
import AppIcon from './AppIcon.vue'
import ArtworkPlaceholder from './ArtworkPlaceholder.vue'
const props = defineProps({ path: { type: String, default: '' }, title: { type: String, default: '' },
  compact: Boolean, hideNote: Boolean, retryKey: { type: [Number, String], default: 0 } })
const emit = defineEmits(['unavailable'])
const root = ref(null), image = ref(''), phase = ref('waiting')
// The detail backdrop can reuse the already decoded poster. Its lifetime
// remains tied to this queue lease, including eviction and viewing changes.
defineExpose({ readyImage: computed(() => phase.value === 'ready' ? image.value : '') })
const path = computed(() => onlineArtworkPath(props.path))
const allowed = computed(() => viewing.ready && !viewing.suspended && !viewing.locallyLocked && viewing.mode !== 'children')
const stateText = computed(() => !path.value ? '暂无海报' : ({ loading: '正在加载海报', retry: '正在重试海报', error: '海报暂时无法加载' }[phase.value] || '等待加载海报'))
let mounted = false, visible = false, paused = false, generation = 0, failures = 0
let observer = null, task = null, retryTimer = null, priority = 0
function current(turn) { return mounted && generation === turn && allowed.value && !paused }
function stop() {
  generation++
  clearTimeout(retryTimer); retryTimer = null
  task?.cancel(); task = null
  image.value = ''; phase.value = path.value ? 'waiting' : 'missing'
}
async function load(retry = failures > 0) {
  if (!mounted || !visible || !allowed.value || paused || !path.value || task || image.value
      || phase.value === 'error' || retryTimer !== null) return
  const turn = ++generation
  phase.value = 'loading'
  let reading
  try {
    reading = onlineArtworkQueue.enqueue(path.value, { priority, retry, onEvict() {
      if (generation !== turn) return
      image.value = ''; task = null; phase.value = 'waiting'; failures = 0
    } })
    task = reading
    const asset = await reading.promise
    if (!current(turn)) { reading.cancel(); return }
    if (asset) image.value = asset.url
    else { task = null; phase.value = 'waiting' }
  } catch (error) {
    if (!current(turn)) return
    task = null; failures++
    if ([401, 403].includes(error?.status)) {
      paused = true
      phase.value = 'error'
      void refreshViewing().catch(() => {})
    } else if (error?.retryable && failures < 2 && visible) {
      phase.value = 'retry'
      retryTimer = setTimeout(() => { retryTimer = null; void load() }, 400)
    } else unavailable(error?.status)
  }
}
function unavailable(status) {
  phase.value = 'error'
  emit('unavailable', path.value, status)
}
function loaded(event) {
  if (image.value && (!event?.target?.src || event.target.src === image.value)) phase.value = 'ready'
}
function decodeFailed(event) {
  if (!image.value || event?.target?.src && event.target.src !== image.value) return
  stop(); unavailable()
}
function observe(entries) {
  for (const entry of entries) {
    visible = entry.isIntersecting
    priority = visible ? Math.max(0, entry.boundingClientRect?.top || 0) : Infinity
    task?.setPriority(priority)
    if (visible) void load()
    else if (!image.value && phase.value !== 'error') stop()
  }
}
const stopCleanup = registerViewingPlaybackCleanup(() => { paused = true; stop() })
watch(() => props.path, () => { stop(); failures = 0; void load() })
watch(() => props.retryKey, () => {
  if (image.value || !['error', 'missing'].includes(phase.value) || paused) return
  stop(); failures = 0; void load(true)
})
watch(() => [viewing.ready, viewing.mode, viewing.generation, viewing.revision, viewing.suspended, viewing.locallyLocked], () => {
  paused = false; stop(); failures = 0; void load()
}, { flush: 'sync' })
onMounted(() => {
  mounted = true
  if (typeof IntersectionObserver === 'function') {
    observer = new IntersectionObserver(observe, { rootMargin: '0px', threshold: 0 })
    observer.observe(root.value)
  } else { visible = true; void load() }
})
onUnmounted(() => { mounted = false; observer?.disconnect(); stopCleanup(); stop() })
</script>
<style scoped>
.online-poster { position: relative; }
.online-artwork-pending { width: 100%; height: 100%; background: var(--jz-surface-2); }
.online-artwork-symbol { display: grid; place-items: center; height: 100%; background: var(--jz-surface-3); color: var(--jz-text-faint); }
.online-artwork-note { position: absolute; inset: auto 0 0; padding: var(--jz-gap-s); background: var(--jz-surface-2); color: var(--jz-text-faint); font-size: var(--jz-font-s); text-align: center; }
</style>
