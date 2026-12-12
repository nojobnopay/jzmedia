<template>
  <main class="browse-page live-page">
    <header class="browse-heading">
      <h1>直播</h1>
      <div v-if="safe" class="live-actions">
        <JzButton variant="ghost" icon="refresh" size="compact" :loading="loading" @click="load()">刷新频道</JzButton>
        <router-link class="manage-link" to="/settings?sec=sec-live">管理直播源</router-link>
      </div>
    </header>
    <EmptyState v-if="isChildren" state="empty" title="儿童模式暂不支持直播" text="切换观看模式后再浏览。" />
    <EmptyState v-else-if="!safe || loading" state="loading" text="正在加载频道…" />
    <EmptyState v-else-if="loadError" state="error" title="频道加载失败" :text="loadError" retry @retry="load()" />
    <EmptyState v-else-if="!enabled || !channels.length" state="empty" :title="enabled ? '暂无可用频道' : '电视直播尚未启用'"
      text="在设置中启用国内频道目录，也可导入自己的 M3U 订阅。">
      <router-link to="/settings?sec=sec-live">打开电视直播设置</router-link>
    </EmptyState>
    <div v-else-if="current" class="live-layout">
      <LiveChannels v-if="!fullscreen" :rows="rows" :active="current.id" v-model:group="group" v-model:term="term" @select="choose" />
      <section ref="stage" class="live-stage" :class="{ 'is-full': fullscreen, 'hide-controls': hideControls }"
        aria-label="直播播放器" @focusin="reveal" @pointermove="moved">
        <div class="live-picture" @click.self="tap" @dblclick.self="toggleFullscreen">
          <video :key="generation" ref="video" playsinline webkit-playsinline disableremoteplayback controlslist="noremoteplayback"
            @click="tap" @dblclick="toggleFullscreen"></video>
          <div v-if="status !== 'playing'" class="live-message" :role="error ? 'alert' : 'status'">
            <template v-if="error">
              <span>{{ error }}</span>
              <div class="live-actions">
                <JzButton icon="refresh" size="compact" @click="tune(current)">重试</JzButton>
                <JzButton size="compact" @click="probeChannel" :loading="probing">重新测速</JzButton>
                <JzButton size="compact" @click="panel = 'settings'">换线</JzButton>
              </div>
            </template>
            <JzButton v-else-if="['gesture', 'stopped'].includes(status)" icon="play" variant="primary" @click="resume">播放直播</JzButton>
            <template v-else><Spinner :size="24" />{{ messages[status] }}</template>
          </div>
          <div class="live-corner" :inert="hideControls">
            <JzButton v-if="fullscreen" variant="ghost" icon="list" icon-only aria-label="频道列表" @click="panel = 'guide'" />
            <JzButton variant="ghost" icon="settings" icon-only aria-label="画质与线路" title="画质与线路" @click="panel = 'settings'" />
            <JzButton variant="ghost" :icon="fullscreen ? 'exit-fullscreen' : 'fullscreen'" icon-only
              :aria-label="fullscreen ? '退出全屏' : '全屏'" @click="toggleFullscreen" />
          </div>
        </div>
        <footer class="live-controls" :inert="fullscreen && hideControls">
          <div class="live-heading">
            <span v-if="status === 'playing'" class="live-on">直播中</span>
            <strong>{{ current.name }}</strong>
            <span v-if="height" class="live-resolution">{{ height }}p</span>
            <span class="live-line">{{ activeLine?.name }}</span>
          </div>
          <div class="live-actions">
            <JzButton variant="ghost" icon="skip-previous" icon-only aria-label="上一台" title="上一台（上方向键）" @click="step(-1)" />
            <JzButton v-if="['stopped', 'gesture', 'error'].includes(status)" variant="ghost" icon="play" icon-only aria-label="播放" @click="resume" />
            <JzButton v-else variant="ghost" icon="stop" icon-only aria-label="停止播放" @click="stop" />
            <JzButton variant="ghost" icon="skip-next" icon-only aria-label="下一台" title="下一台（下方向键）" @click="step(1)" />
            <JzButton variant="ghost" :icon="muted ? 'mute' : 'volume'" icon-only :aria-label="muted ? '取消静音' : '静音'" @click="toggleMute" />
            <JzButton variant="ghost" :icon="current.favorite ? 'heart-filled' : 'heart'" icon-only :aria-label="current.favorite ? '取消收藏' : '收藏频道'"
              :loading="favoriteBusy" :aria-pressed="current.favorite" @click="favorite(current)" />
          </div>
        </footer>
        <p v-if="notice" role="status" class="live-notice">{{ notice }}</p>
        <JzDialog v-if="panel === 'guide'" title="频道列表" presentation="drawer" :assistant-entry="false"
          teleport-disabled @close="panel = ''">
          <LiveChannels :rows="rows" :active="current.id" v-model:group="group" v-model:term="term" @select="choose" />
        </JzDialog>
        <JzDialog v-if="panel === 'settings'" title="画质与线路" size="small" :assistant-entry="false"
          :teleport-disabled="fullscreen" @close="panel = ''">
          <strong>{{ current.name }}</strong>
          <p v-if="stats?.startup != null" class="jz-dim jz-small">本次首帧 {{ (stats.startup / 1000).toFixed(1) }} 秒 · 累计缓冲 {{ (stats.buffered / 1000).toFixed(1) }} 秒<template v-if="stats.total > 0"> · 掉帧 {{ stats.dropped }} / {{ stats.total }}</template></p>
          <JzField id="live-quality" label="播放偏好" hint="自动模式优先保持流畅。实际画质取决于上游线路和设备能力。">
            <select id="live-quality" aria-describedby="live-quality-description" :value="quality" @change="chooseQuality($event.target.value)">
              <option v-for="(name, key) in qualities" :key="key" :value="key">{{ name }}</option>
            </select>
          </JzField>
          <JzField id="live-line" label="播放线路" hint="优先尝试指定线路。播放失败时自动尝试同台的其他线路。">
            <select id="live-line" aria-describedby="live-line-description" :value="selectedLine" @change="chooseLine($event.target.value)">
              <option value="">自动选线</option>
              <option v-for="item in current.lines" :key="item.id" :value="item.id">{{ item.name }}{{ item.height ? ' · ' + item.height + 'p' : '' }}{{ item.available ? '' : ' · 待重试' }}</option>
            </select>
          </JzField>
          <template #footer><JzButton @click="panel = ''">关闭</JzButton></template>
        </JzDialog>
      </section>
    </div>
  </main>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api.js'
import { isChildren, registerViewingPlaybackCleanup, viewing } from '../viewing.js'
import { createPlaybackPageLifecycle } from '../playbackLifecycle.js'
import { landscapeLockWanted, lockLandscape, orientationEnv, unlockOrientation } from '../screenOrientation.js'
import { activeFocusTraps } from '../useFocusTrap.js'
import { adjacentChannel, channelsIn, initialChannel, qualities, useLivePlayback } from '../livePlayback.js'
import LiveChannels from '../components/LiveChannels.vue'
import EmptyState from '../components/EmptyState.vue'
import JzButton from '../components/JzButton.vue'
import JzDialog from '../components/JzDialog.vue'
import JzField from '../components/JzField.vue'
import Spinner from '../components/Spinner.vue'
import '../styles/live.css'

const safe = computed(() => !isChildren.value && !viewing.locallyLocked && !viewing.suspended && viewing.ready)
const channels = ref([]), enabled = ref(false), loading = ref(true), loadError = ref('')
const group = ref('全部'), term = ref(''), panel = ref('')
const rows = computed(() => channelsIn(channels.value, group.value, term.value))
const stage = ref(null), video = ref(null)
const { current, quality, selectedLine, line, status, error, generation, height, muted,
  tune, stop, probe, resume, toggleMute, diagnostics } = useLivePlayback(video)
const stats = ref(null)
const messages = { starting: '正在连接直播…', switching: '正在尝试备用线路…', reconnecting: '正在重新连接…', buffering: '正在缓冲…' }
const activeLine = computed(() => current.value?.lines.find(item => item.id === line.value))
const fullscreen = ref(false), idle = ref(false)
const hideControls = computed(() => idle.value && status.value === 'playing' && !panel.value)
const notice = ref(''), favoriteBusy = ref(false), probing = ref(false)
let request, idleTimer, noticeTimer
function notify(message) {
  notice.value = message
  clearTimeout(noticeTimer)
  noticeTimer = setTimeout(() => { notice.value = '' }, 3500)
}
async function load() {
  if (!safe.value) return
  request?.abort()
  const ctrl = request = new AbortController()
  const previous = current.value?.id
  stop()
  loading.value = true
  loadError.value = ''
  try {
    const data = await api('/api/live/channels', { signal: ctrl.signal })
    if (ctrl.signal.aborted) return
    enabled.value = data.enabled
    channels.value = data.channels
    if (enabled.value && channels.value.length) {
      tune(channels.value.find(row => row.id === previous) || initialChannel(channels.value))
    }
  } catch (err) {
    if (!ctrl.signal.aborted) loadError.value = err.message
  } finally {
    if (!ctrl.signal.aborted) loading.value = false
  }
}
async function favorite(row) {
  if (favoriteBusy.value) return
  favoriteBusy.value = true
  try {
    const result = await api('/api/live/channels/' + encodeURIComponent(row.id) + '/favorite', {
      method: 'PUT', body: JSON.stringify({ enabled: !row.favorite }), signal: request.signal,
    })
    row.favorite = result.favorite
  } catch (err) {
    if (err.message !== '已取消') notify(err.message)
  } finally { favoriteBusy.value = false }
}
async function probeChannel() {
  probing.value = true
  const row = current.value
  const message = await probe(row)
  if (current.value === row && safe.value && error.value) notify(message)
  probing.value = false
}
function choose(row) {
  panel.value = ''
  notice.value = ''
  tune(row)
  // After scrolling a long phone guide, bring the new picture back into view.
  if (!fullscreen.value && stage.value?.getBoundingClientRect().top < 0) stage.value.scrollIntoView({ block: 'start' })
}
function step(delta) {
  const scope = rows.value.length && group.value !== '最近' ? rows.value : channels.value
  choose(adjacentChannel(scope, current.value.id, delta))
}
function chooseQuality(value) {
  quality.value = value
  choose(current.value)
}
function chooseLine(id) {
  panel.value = ''
  tune(current.value, id)
}
function keydown(event) {
  if (event.key === 'Tab' && stage.value) reveal()
  if (!current.value || !safe.value || loading.value || loadError.value || !stage.value ||
    event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || activeFocusTraps.value ||
    event.target.closest?.('input,select,textarea,[contenteditable],nav')) return
  if (!['ArrowUp', 'ArrowDown'].includes(event.key)) return
  event.preventDefault()
  step(event.key === 'ArrowUp' ? -1 : 1)
}
function reveal() {
  idle.value = false
  clearTimeout(idleTimer)
  idleTimer = setTimeout(() => {
    if (!stage.value?.querySelector(':focus-visible')) idle.value = true
  }, 3000)
}
function moved(event) { if (event.pointerType === 'mouse') reveal() }
function tap() { if (!idle.value && status.value === 'playing') idle.value = true; else reveal() }
function onFull() {
  fullscreen.value = !!stage.value && document.fullscreenElement === stage.value
  if (!fullscreen.value) { panel.value = ''; unlockOrientation() }
  reveal()
}
async function toggleFullscreen() {
  try {
    if (document.fullscreenElement) await document.exitFullscreen()
    else if (stage.value.requestFullscreen) {
      await stage.value.requestFullscreen()
      if (landscapeLockWanted(orientationEnv())) lockLandscape()
    }
    else if (video.value?.webkitEnterFullscreen) video.value.webkitEnterFullscreen()
    else notify('当前浏览器不支持全屏。')
  } catch { notify('无法进入全屏，请检查浏览器权限。') }
}
function clear() {
  request?.abort()
  panel.value = ''
  channels.value = []
  current.value = null
  term.value = ''
  group.value = '全部'
  return stop()
}
const unregister = registerViewingPlaybackCleanup(stop)
const lifecycle = createPlaybackPageLifecycle({
  capture: () => current.value && status.value !== 'stopped', save: () => {},
  stop: () => { request?.abort(); return stop() },
  restore: playing => {
    if (playing || loading.value) load()
    else request = new AbortController()
  },
})
watch([safe, () => viewing.generation], () => { clear(); if (safe.value) load() }, { flush: 'sync' })
watch([status, fullscreen, panel], reveal)
watch([panel, status], () => { stats.value = panel.value === 'settings' ? diagnostics() : null })
onMounted(() => {
  lifecycle.bind(window)
  document.addEventListener('fullscreenchange', onFull)
  document.addEventListener('keydown', keydown)
  load()
})
onBeforeUnmount(() => {
  if (fullscreen.value) unlockOrientation()
  unregister()
  lifecycle.unbind()
  document.removeEventListener('fullscreenchange', onFull)
  document.removeEventListener('keydown', keydown)
  clear()
  clearTimeout(idleTimer)
  clearTimeout(noticeTimer)
})
</script>
