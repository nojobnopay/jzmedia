<template>
  <main class="browse-page live-page">
    <h1 class="sr-only">直播</h1>
    <EmptyState v-if="isChildren" state="empty" title="儿童模式暂不支持直播" text="切换观看模式后再浏览。" />
    <EmptyState v-else-if="!safe || loading" state="loading" text="正在加载频道…" />
    <EmptyState v-else-if="!enabled && loadError" state="error" title="频道加载失败" :text="loadError" retry @retry="refresh()" />
    <EmptyState v-else-if="!enabled" state="empty" title="电视直播尚未启用"
      text="在设置中开启直播即可浏览官网直播，也可以启用频道目录或导入 M3U 订阅。">
      <router-link to="/settings?sec=sec-live">打开电视直播设置</router-link>
      <JzButton icon="refresh" :loading="refreshing" @click="refresh()">刷新频道</JzButton>
    </EmptyState>
    <div v-else class="live-layout">
      <LiveChannels v-if="!fullscreen" :rows="rows" :pages="pages" :active="current?.id" :playing="status === 'playing'" :show-all="showAll"
        v-model:group="group" v-model:term="term" @select="choose" @external="leaveForPage" @probe="probeChannel" :probing="probing">
        <template #tools>
          <JzButton variant="ghost" icon="more" icon-only aria-label="频道工具" title="频道工具" aria-haspopup="dialog" @click="panel = 'tools'" />
        </template>
        <template #feedback>
          <div v-if="loadError" role="alert" class="live-refresh-error">
            <span>刷新失败，已保留上次结果。{{ loadError }}</span>
            <JzButton size="compact" :loading="refreshing" @click="refresh()">重试</JzButton>
          </div>
          <div v-if="showAll" class="live-check-summary">
            <span>正在显示全部线路</span>
            <JzButton size="compact" :disabled="refreshing" @click="refresh(false)">只看已通过</JzButton>
          </div>
        </template>
      </LiveChannels>
      <EmptyState v-if="!current && leftForPage" state="empty" title="已暂停自动播放"
        text="返回后，可在频道列表中选择频道播放。">
        <router-link to="/settings?sec=sec-live">管理直播源</router-link>
      </EmptyState>
      <EmptyState v-else-if="!current && !summary.pending && !summary.failed" state="plain"
        :title="configuredPages.length ? '选择频道前往官网' : '暂无已授权的频道'"
        :text="configuredPages.length ? '如需在 JZMedia 内播放，可启用频道目录或导入 M3U 订阅。' : '请检查直播来源是否已启用，或在设置中审核新增主机。'">
        <router-link to="/settings?sec=sec-live">管理直播源</router-link>
      </EmptyState>
      <EmptyState v-else-if="!current" :state="summary.pending ? 'loading' : 'empty'"
        :title="summary.pending ? '正在检测直播线路' : '暂无通过检测的频道'"
        :text="summary.pending ? '首个频道通过检测后会尝试播放。也可以先看官网直播。' : '可以显示全部线路查看原因、重新检测，或先看官网直播。'">
        <JzButton v-if="!showAll" :disabled="refreshing" @click="refresh(true)">显示全部线路</JzButton>
        <router-link to="/settings?sec=sec-live">检查直播设置</router-link>
      </EmptyState>
      <section v-else ref="stage" class="live-stage" :class="{ 'is-full': fullscreen, 'hide-controls': hideControls }"
        aria-label="直播播放器" @focusin="reveal" @pointermove="moved">
        <div class="live-picture" @click.self="tap" @dblclick.self="toggleFullscreen">
          <video :key="generation" ref="video" playsinline webkit-playsinline disableremoteplayback controlslist="noremoteplayback"
            @click="tap" @dblclick="toggleFullscreen"></video>
          <div v-if="status !== 'playing'" class="live-message" :role="error ? 'alert' : 'status'">
            <template v-if="error">
              <span>{{ error }}</span>
              <div class="live-actions">
                <JzButton icon="refresh" size="compact" @click="tune(current)">重试</JzButton>
                <JzButton size="compact" @click="probeChannel(current)" :loading="probing === current.id">重新测速</JzButton>
                <JzButton size="compact" @click="panel = 'settings'">换线</JzButton>
              </div>
            </template>
            <JzButton v-else-if="['gesture', 'stopped'].includes(status)" icon="play" variant="primary" @click="resume">播放直播</JzButton>
            <template v-else><Spinner :size="24" />{{ messages[status] }}</template>
          </div>
          <div class="live-overlay" :inert="hideControls">
            <JzButton variant="ghost" icon="skip-previous" icon-only aria-label="上一台" title="上一台（上方向键）" @click="step(-1)" />
            <JzButton v-if="['stopped', 'gesture', 'error'].includes(status)" variant="ghost" icon="play" icon-only aria-label="播放" @click="resume" />
            <JzButton v-else variant="ghost" icon="stop" icon-only aria-label="停止播放" @click="stop" />
            <JzButton variant="ghost" icon="skip-next" icon-only aria-label="下一台" title="下一台（下方向键）" @click="step(1)" />
            <JzButton class="live-mute" variant="ghost" :icon="muted ? 'mute' : 'volume'" icon-only :aria-label="muted ? '取消静音' : '静音'" @click="toggleMute" />
            <JzButton v-if="fullscreen" variant="ghost" icon="list" icon-only aria-label="频道列表" @click="panel = 'guide'" />
            <JzButton variant="ghost" :icon="fullscreen ? 'exit-fullscreen' : 'fullscreen'" icon-only
              :aria-label="fullscreen ? '退出全屏' : '全屏'" @click="toggleFullscreen" />
          </div>
        </div>
        <footer class="live-controls" :inert="fullscreen && hideControls">
          <div class="live-heading">
            <span v-if="status === 'playing'" class="live-on">直播中</span>
            <strong :title="current.name">{{ current.name }}</strong>
          </div>
          <JzButton class="live-resolution" aria-label="画质与线路" aria-describedby="live-playing-quality" title="画质与线路" aria-haspopup="dialog" @click="panel = 'settings'">
            <span id="live-playing-quality"><template v-if="height">{{ preference }} · {{ height }}p</template><template v-else>画质与线路</template></span>
            <AppIcon name="chevron-down" :size="16" />
          </JzButton>
          <JzButton variant="ghost" :icon="current.favorite ? 'heart-filled' : 'heart'" icon-only :aria-label="current.favorite ? '取消收藏' : '收藏频道'"
            :loading="favoriteBusy" :aria-pressed="current.favorite" @click="favorite(current)" />
        </footer>
        <p v-if="notice" role="status" class="live-notice">{{ notice }}</p>
        <JzDialog v-if="panel === 'guide'" title="频道列表" presentation="drawer" mask-class="live-guide-mask" :assistant-entry="false"
          teleport-disabled @vue:mounted="nextTick(() => drawer?.focusList())" @close="panel = ''">
          <LiveChannels ref="drawer" :rows="rows" :pages="pages" :active="current.id" :playing="status === 'playing'" v-model:group="group" v-model:term="term" @select="choose"
            :show-all="showAll" :probing="probing" @probe="probeChannel" @external="leaveForPage" />
        </JzDialog>
        <JzDialog v-if="panel === 'settings'" title="画质与线路" size="small" class="live-quality-dialog" mask-class="live-sheet" :assistant-entry="false"
          :teleport-disabled="fullscreen" @close="panel = ''">
          <strong>{{ current.name }}</strong>
          <p v-if="height" class="live-actual">实际画质 {{ height }}p<template v-if="activeLine"> · {{ activeLine.name }}</template></p>
          <PlaybackQualityStats :stats="stats" />
          <div v-if="current.lines.length <= 5" role="group" aria-label="播放线路">
            <JzButton class="live-choice" variant="ghost" :aria-pressed="!selectedLine" @click="chooseLine('')">
              <span><strong>自动选线</strong><small>按播放偏好选择线路，播放失败时尝试其他可用线路。</small></span>
              <AppIcon v-if="!selectedLine" name="check" />
            </JzButton>
            <JzButton v-for="item in current.lines" :key="item.id" class="live-choice" variant="ghost"
              :aria-pressed="selectedLine === item.id" @click="chooseLine(item.id)">
              <span>
                <strong>{{ lineQuality(item) || item.name }}</strong>
                <small v-if="item.height">{{ item.name }}</small>
                <small v-if="sourceQuality(item, false)">{{ sourceQuality(item, false) }}</small>
                <small v-if="!item.available">{{ lineResult(item) }}</small>
              </span>
              <AppIcon v-if="selectedLine === item.id" name="check" />
            </JzButton>
          </div>
          <JzField v-else id="live-line" label="播放线路" hint="播放失败时会尝试其他可用线路。">
            <select id="live-line" aria-describedby="live-line-description" :value="selectedLine" @change="chooseLine($event.target.value)">
              <option value="">自动选线</option>
              <option v-for="item in current.lines" :key="item.id" :value="item.id">{{ [lineQuality(item), item.name, sourceQuality(item, false), !item.available && lineResult(item)].filter(Boolean).join(' · ') }}</option>
            </select>
          </JzField>
          <JzField id="live-quality" label="播放偏好" hint="更改后会自动选线，并在本浏览器按观看模式记住偏好。线路数据来自抽测，可能与实际播放不同。">
            <select id="live-quality" aria-describedby="live-quality-description" :value="quality" @change="chooseQuality($event.target.value)">
              <option v-for="(name, key) in qualities" :key="key" :value="key">{{ name }}</option>
            </select>
          </JzField>
          <details v-if="stats?.startup != null" class="live-stats">
            <summary>查看播放数据</summary>
            本次首帧 {{ (stats.startup / 1000).toFixed(1) }} 秒 · 累计缓冲 {{ (stats.buffered / 1000).toFixed(1) }} 秒
          </details>
        </JzDialog>
      </section>
      <p v-if="!current && notice" role="status" class="jz-dim">{{ notice }}</p>
    </div>
    <JzDialog v-if="panel === 'tools'" title="频道工具" size="small" mask-class="live-sheet" :assistant-entry="false" @close="panel = ''">
      <div class="live-tools">
        <strong>线路检测</strong>
        <span>{{ summaryText(summary) }}</span>
        <JzButton v-if="summary.failed || summary.pending || showAll" :disabled="refreshing" @click="updateGuide(!showAll)">{{ showAll ? '只看已通过' : '显示全部线路' }}</JzButton>
        <JzButton icon="refresh" :loading="refreshing" @click="updateGuide()">刷新频道</JzButton>
        <router-link to="/settings?sec=sec-live">管理直播源<AppIcon name="arrow-right" :size="16" /></router-link>
      </div>
    </JzDialog>
  </main>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api.js'
import { isChildren, registerViewingPlaybackCleanup, viewing } from '../viewing.js'
import { createPlaybackPageLifecycle } from '../playbackLifecycle.js'
import { landscapeLockWanted, lockLandscape, orientationEnv, unlockOrientation } from '../screenOrientation.js'
import { activeFocusTraps } from '../useFocusTrap.js'
import { adjacentChannel, channelsIn, initialChannel, qualities, useLivePlayback } from '../livePlayback.js'
import { readQuality, saveQuality, sourceQuality, useQualityStats } from '../mediaQuality.js'
import PlaybackQualityStats from '../components/PlaybackQualityStats.vue'
import { guidePages, lineResult, summaryText, useLiveCatalog } from '../liveCatalog.js'
import LiveChannels from '../components/LiveChannels.vue'
import AppIcon from '../components/AppIcon.vue'
import EmptyState from '../components/EmptyState.vue'
import JzButton from '../components/JzButton.vue'
import JzDialog from '../components/JzDialog.vue'
import JzField from '../components/JzField.vue'
import Spinner from '../components/Spinner.vue'
import '../styles/live.css'

const safe = computed(() => !isChildren.value && !viewing.locallyLocked && !viewing.suspended && viewing.ready)
const catalog = useLiveCatalog({ onUpdate: syncChannel })
const { channels, pages: configuredPages, enabled, loading, refreshing, showAll, summary, error: loadError, refresh } = catalog
const pages = computed(() => enabled.value ? guidePages(channels.value, configuredPages.value) : [])
const group = ref('全部'), term = ref(''), panel = ref('')
const rows = computed(() => channelsIn(channels.value, group.value, term.value))
// Browsing the guide must not change the order used by previous/next.
let tunedGuide = null
const stage = ref(null), video = ref(null), drawer = ref(null)
const { current, quality, selectedLine, line, status, error, generation, height, muted,
  tune, stop, probe, resume, toggleMute, diagnostics } = useLivePlayback(video)
const preference = computed(() => selectedLine.value ? '手动' : qualities[quality.value].replace('优先', ''))
const leftForPage = ref(false)
const stats = useQualityStats(() => panel.value === 'settings' && status.value, diagnostics)
watch(() => viewing.mode, mode => { quality.value = readQuality('live', mode, qualities) }, { immediate: true })
const messages = { starting: '正在连接直播…', switching: '正在尝试备用线路…', reconnecting: '正在重新连接…', buffering: '正在缓冲…' }
const activeLine = computed(() => current.value?.lines.find(item => item.id === line.value))
const fullscreen = ref(false), idle = ref(false)
const hideControls = computed(() => idle.value && status.value === 'playing' && !panel.value)
const notice = ref(''), favoriteBusy = ref(false), probing = ref('')
let request = new AbortController(), idleTimer, noticeTimer
function notify(message) {
  notice.value = message
  clearTimeout(noticeTimer)
  noticeTimer = setTimeout(() => { notice.value = '' }, 3500)
}
function syncChannel() {
  if (!pages.value.length && group.value === '官网直播') group.value = '全部'
  if (!enabled.value) {
    panel.value = ''
    current.value = null
    tunedGuide = null
    leftForPage.value = false
    stop()
    return
  }
  if (!current.value) {
    if (!leftForPage.value) tune(initialChannel(channels.value))
    return
  }
  // Keep the player and its session intact while the guide is updated.
  const fresh = channels.value.find(row => row.id === current.value.id)
  if (fresh) {
    fresh.last_played = Math.max(current.value.last_played, fresh.last_played)
    if (favoriteBusy.value) fresh.favorite = current.value.favorite
    current.value = fresh
  }
}
function load() {
  if (!safe.value || lifecycle.isAway()) return
  if (request.signal.aborted) request = new AbortController()
  refresh()
}
function updateGuide(include = showAll.value) {
  panel.value = ''
  refresh(include)
}
async function favorite(row) {
  if (favoriteBusy.value) return
  favoriteBusy.value = true
  try {
    const result = await api('/api/live/channels/' + encodeURIComponent(row.id) + '/favorite', {
      method: 'PUT', body: JSON.stringify({ enabled: !row.favorite }), signal: request.signal,
    })
    row.favorite = result.favorite
    const refreshed = channels.value.find(item => item.id === row.id)
    if (refreshed) refreshed.favorite = result.favorite
  } catch (err) {
    if (err.message !== '已取消') notify(err.message)
  } finally { favoriteBusy.value = false }
}
async function probeChannel(row) {
  if (probing.value) return
  probing.value = row.id
  const { signal } = request
  const message = await probe(row)
  if (signal.aborted) return
  probing.value = ''
  notify(message)
  catalog.afterProbe()
}
function leaveForPage() {
  // Also suppress late auto-tuning if checks finish while the other tab is open.
  leftForPage.value = true
  stop()
}
function choose(row, requestedLine) {
  tunedGuide = group.value === '最近' ? null : { group: group.value, term: term.value }
  play(row, requestedLine)
}
function play(row, requestedLine) {
  leftForPage.value = false
  panel.value = ''
  notice.value = ''
  const trial = !row.lines.some(item => item.available) && row.lines[0]?.id
  tune(row, requestedLine || trial || undefined)
  // After scrolling a long phone guide, bring the new picture back into view.
  if (!fullscreen.value && stage.value?.getBoundingClientRect().top < 0) stage.value.scrollIntoView({ block: 'start' })
}
function step(delta) {
  const scope = tunedGuide && channelsIn(channels.value, tunedGuide.group, tunedGuide.term)
  if (!scope?.some(row => row.id === current.value.id)) tunedGuide = null
  const ready = (tunedGuide ? scope : channels.value).filter(row => row.lines.some(item => item.available))
  const next = ready.length && adjacentChannel(ready, current.value.id, delta)
  if (!next || next.id === current.value.id) return
  if (fullscreen.value) {
    group.value = tunedGuide?.group || '全部'
    term.value = tunedGuide?.term || ''
  }
  play(next)
}
function chooseQuality(value) {
  quality.value = value
  saveQuality('live', viewing.mode, value)
  play(current.value)
}
function lineQuality(item) {
  if (!item.height) return ''
  return item.height === 2160 ? '4K · 2160p' : item.height + 'p'
}
function chooseLine(id) {
  panel.value = ''
  if (status.value === 'playing' && selectedLine.value === id) return
  tune(current.value, id)
}
function keydown(event) {
  if (event.key === 'Tab' && stage.value) reveal()
  if (!current.value || !safe.value || loading.value || !stage.value ||
    event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || activeFocusTraps.value ||
    event.target.closest?.('input,select,textarea,[contenteditable],nav,.live-guide')) return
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
  request.abort()
  catalog.clear()
  leftForPage.value = false
  notice.value = probing.value = ''
  panel.value = ''
  current.value = null
  tunedGuide = null
  term.value = ''
  group.value = '全部'
  return stop()
}
const unregister = registerViewingPlaybackCleanup(stop)
const lifecycle = createPlaybackPageLifecycle({
  capture: () => current.value && status.value !== 'stopped', save: () => {},
  stop: () => { request.abort(); probing.value = ''; catalog.cancel(); return stop() },
  restore: playing => {
    if (playing) current.value = null
    load()
  },
})
watch([safe, () => viewing.generation], () => { clear(); if (safe.value) load() }, { flush: 'sync' })
watch([status, fullscreen, panel], reveal)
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
