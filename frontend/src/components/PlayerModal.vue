<template>
  <div class="dlg-mask player-mask" @click.self="requestClose">
    <div ref="dlgRef" class="player-dlg" role="dialog" aria-modal="true" :aria-label="title || '视频播放器'">
      <header class="pd-head">
        <div class="pd-heading">
          <span class="pd-eyebrow">{{ preview ? '文件预览 · 不记录观看进度' : isEpisode ? '剧集' : isExtra ? '花絮' : '电影' }}</span>
          <h3>{{ title || ('版本 ' + versionId) }}</h3>
        </div>
        <span v-if="qualityBadge && !castHeld" class="quality-badge" :title="qualityLine">{{ qualityBadge }}</span>
        <button class="player-icon-btn pd-close" @click="requestClose" aria-label="关闭播放器" title="关闭（Esc）">
          <PlayerIcon name="close" />
        </button>
      </header>
      <div ref="pvWrapEl" class="pv-wrap has-bar"
        :class="{ 'hide-cursor': isFull && !overlayVisible, 'p5-error': p5Error }"
        :style="videoPadding ? { paddingTop: p5Error ? '0px' : videoPadding } : {}"
        @pointermove="onMouseMove" @pointerdown.capture="notePointerDown" @pointercancel="touchTaps.reset" @dblclick="onSurfaceDoubleClick"
        @focusin="onControlFocus" @focusout="onControlBlur">
        <video ref="videoEl" :key="videoKey" autoplay playsinline webkit-playsinline preload="metadata" class="player-video"
          disableremoteplayback controlslist="noremoteplayback" x-webkit-airplay="deny"
          @click="onSurfaceClick" @error="onVideoError"></video>
        <img v-if="freezeFrame" :src="freezeFrame" class="freeze-frame" alt="" />
        <div class="pv-top-scrim" :class="{ show: overlayVisible }" aria-hidden="true"></div>
        <div class="player-corner-controls" :class="{ show: overlayVisible }"
          :inert="!overlayVisible" :aria-hidden="!overlayVisible"
          @click.stop @pointerdown.stop @dblclick.stop>
          <AskAssistantButton class="player-corner-btn" />
          <PlayerSettings v-if="!isFull" ref="settingsRef" v-bind="settingsProps" v-on="settingsEvents" />
          <PlayerSettings v-else ref="settingsRef" v-bind="settingsProps" v-on="settingsEvents" />
          <button v-if="canCast" type="button" class="player-icon-btn player-corner-btn"
            :class="{ connected: casting.active.value }" :aria-label="castHeld ? '投屏控制' : '投屏'"
            :title="castHeld ? '投屏控制' : '投屏'" :aria-pressed="casting.active.value" @click="openCasting">
            <PlayerIcon name="cast" />
          </button>
          <button type="button" class="player-icon-btn player-corner-btn" @click="toggleFull"
            :aria-label="isFull ? '退出全屏' : '全屏'" :title="isFull ? '退出全屏（Esc）' : '全屏（双击画面）'">
            <PlayerIcon :name="isFull ? 'exitFullscreen' : 'fullscreen'" />
          </button>
        </div>
        <div v-if="castHeld" class="stage-state cast-stage" @dblclick.stop>
          <PlayerIcon name="cast" :size="32" />
          <strong>{{ casting.stateLabel.value }}</strong>
          <span>{{ casting.session.value?.device.name || '正在核对电视状态' }} · 手机播放已暂停</span>
          <div class="prompt-actions">
            <JzButton size="compact" class="player-action" @click="openCasting">投屏控制</JzButton>
            <JzButton v-if="!casting.uncertain?.value" size="compact" class="player-action" :disabled="casting.busy.value" @click="returnToPhone">手机播放</JzButton>
          </div>
        </div>
        <div v-else-if="(seekPending || booting) && !err" class="stage-state seek-ov" role="status" aria-live="polite">
          <Spinner :size="36" />
          <strong>{{ seekPending ? ('正在跳转到 ' + fmt(seekPos)) : '正在准备播放' }}</strong>
          <span>正在加载视频，请稍候</span>
        </div>
        <div v-else-if="err" class="stage-state" :class="{ 'p5-error-stage': p5Error }" @dblclick.stop>
          <div class="status-card error-card" :class="{ 'p5-error-card': p5Error }" role="alert">
            <PlayerIcon name="info" :size="30" />
            <strong>播放遇到问题</strong>
            <p>{{ err }}</p>
            <div class="prompt-actions">
              <JzButton v-if="!p5Failed" size="compact" variant="primary" class="player-action" @click="reload">重新加载</JzButton>
              <JzButton v-if="p5Playback" size="compact" :variant="p5Failed ? 'primary' : 'secondary'" class="player-action" @click="copyDirectLink">复制直链</JzButton>
              <JzButton v-if="compatibleVersion" size="compact" class="player-action" @click="playCompatibleVersion">播放兼容版本</JzButton>
            </div>
            <p v-if="p5Error && posHint" class="error-feedback" role="status">{{ posHint }}</p>
            <input v-if="p5Playback && directFailUrl" readonly :value="directFailUrl" class="error-copy-url" aria-label="播放直链"
              @focus="$event.target.select()" @click="$event.target.select()" />
          </div>
        </div>
        <div v-else-if="needGesture || !isPlaying || (touchInput && overlayVisible)" class="stage-state center-state"
          :class="{ 'pause-state': !isPlaying }"
          :style="{ '--pause-size': pausePlacement.size + 'px', '--pause-center': pausePlacement.center + 'px' }" @dblclick.stop>
          <button v-if="pausePlacement.visible" type="button" class="center-play" @pointerdown.stop @click.stop="onCenterPlay" @dblclick.stop
            :aria-label="centerPlayLabel" :title="centerPlayLabel">
            <PlayerIcon :name="isPlaying ? 'pause' : 'play'" :size="38" />
          </button>
          <span v-if="needGesture && pausePlacement.visible && pausePlacement.showHint" class="pause-hint">点击开始播放</span>
        </div>
        <div class="pv-top" :class="{ show: overlayVisible }" :aria-hidden="!isFull || !overlayVisible" @dblclick.stop>
          <div class="pv-heading"><span class="pd-eyebrow">正在播放</span><span class="pv-title">{{ title || ('版本 ' + versionId) }}</span></div>
        </div>
        <div v-if="resumeOffer && !booting && !seekPending && !p5Error" class="resume-bar" @dblclick.stop>
          <span>上次看到 <strong>{{ resumeOffer }}</strong></span>
          <JzButton size="compact" variant="primary" class="player-action" @click="resumePlay">继续观看</JzButton>
          <JzButton size="compact" class="player-action" @click="restartPlay">从头开始</JzButton>
        </div>
        <div v-if="(posHint || sessStatus) && overlayVisible && !booting && !seekPending && !p5Error" class="player-toast" role="status" @dblclick.stop>{{ posHint || sessStatus }}</div>
        <div v-if="!castHeld" class="pv-ctl" :class="{ show: !isFull || overlayVisible }"
          :inert="isFull && !overlayVisible" :aria-hidden="isFull && !overlayVisible" @dblclick.stop>
          <PlayerSeekbar :duration="decidedDuration" :manifest="previews.manifest.value" :buffered="bufferedSections"
            :value="seekDragging ? seekPreview : seekPos"
            :disabled="seekPending || !(decidedDuration > 0)"
            @input="onSeekInput" @commit="onSeekCommit" @active="previewActive = $event"
            @cancel="seekDragging = false" />
          <div class="ctl-row">
            <div class="ctl-group">
              <button class="player-icon-btn main-play" @click="togglePlay" :aria-label="isPlaying ? '暂停' : needGesture && !pausePlacement.visible ? '开始播放' : '播放'"
                :title="isPlaying ? '暂停（空格）' : needGesture && !pausePlacement.visible ? '开始播放（空格）' : '播放（空格）'">
                <PlayerIcon :name="isPlaying ? 'pause' : 'play'" :size="26" />
              </button>
              <button class="player-icon-btn skip-btn" @click="seekBy(-10)" :disabled="!(decidedDuration > 0)" aria-label="快退 10 秒" title="快退 10 秒（←）"><PlayerIcon name="rewind" /></button>
              <button class="player-icon-btn skip-btn" @click="seekBy(10)" :disabled="!(decidedDuration > 0)" aria-label="快进 10 秒" title="快进 10 秒（→）"><PlayerIcon name="forward" /></button>
              <PlayerVolumeControl ref="volumeRef" :volume="volume" :muted="muted" :open="activePanel === 'volume'"
                :panel-height="volumePanelHeight" :volume-supported="volumeSupported"
                @toggle="togglePlayerMenu('volume')" @open="hoverVolumeMenu" @close="closePlayerMenu"
                @volume-change="setVolume" @toggle-mute="toggleMute" />
              <span class="ctl-time"><span>{{ fmt(seekDragging ? seekPreview : seekPos) }}</span><span class="time-divider">/</span><span class="time-total">{{ fmt(decidedDuration) }}</span></span>
            </div>
            <div class="ctl-group ctl-options">
              <PlayerQuickControls ref="quickControlsRef" :panel="activePanel" :panel-height="quickPanelHeight"
                :playback-rate="playbackRate" :audios="audios" :audio-idx="audioIdx" :subs="subs" :sub-idx="subIdx"
                :has-local-sub="localSubs.length > 0" @toggle="togglePlayerMenu" @close="closePlayerMenu"
                @rate-change="pickPlaybackRate" @audio-change="onAudioChange" @sub-change="onSubChange"
                @load-sub-file="onLoadSubFile" @remove-local-subs="removeLocalSubs" @subtitle-settings="openSubtitleSettings" />
            </div>
          </div>
        </div>
        <div v-if="dropHint" class="drop-prompt status-card" @dblclick.stop role="alert">
          <PlayerIcon name="info" :size="28" />
          <strong>播放不够流畅？</strong>
          <p>过去 30 秒丢失 {{ dropDrops }} 帧，切换至 1080p 可减轻播放负担。</p>
          <div class="prompt-actions">
            <JzButton size="compact" variant="primary" class="player-action" @click="switchTo1080">切换至 1080p</JzButton>
            <JzButton size="compact" class="player-action" @click="cancelDropPrompt">保持原画 <span class="drop-count">{{ dropCountdown }}s</span></JzButton>
          </div>
        </div>
        <CastDialog v-if="canCast && casting.open.value && isFull" :casting="casting" :held="castHeld"
          :manifest="previews.manifest.value" v-bind="castingTrackProps" :teleport-disabled="true" @return-phone="returnToPhone" />
      </div>
      <CastDialog v-if="canCast && casting.open.value && !isFull" :casting="casting" :held="castHeld"
        :manifest="previews.manifest.value" v-bind="castingTrackProps" @return-phone="returnToPhone" />
    </div>
  </div>
</template>
<script setup>
import { ref, computed, watch, onMounted, onBeforeUnmount, onUnmounted, nextTick } from 'vue'
import { api } from '../api.js'
import { copyText } from '../clipboard.js'
import { getCaps, probeStrings, withProbes, playbackSupport } from '../caps.js'
import { compatibilityCaps, blockedPlaybackMessage, mediaErrorMessage } from '../playbackCompatibility.js'
import { isDoviP5Playback, doviHeartbeatAction, compatiblePlaybackVersion } from '../doviPlayback.js'
import { createMp4Queue, mp4ClipEnd, detachedMediaTimeline, loadMp4Blob, mp4AtEnd } from '../mp4Chunks.js'
import { createSessionReleaser, createPlaybackHeartbeat, createPlaybackPageLifecycle, createExpiredSessionRecovery } from '../playbackLifecycle.js'
import { createDropGuard, tickDropGuard, isCopyVideoPath } from '../dropGuard.js'
import { landscapeLockWanted, lockLandscape, orientationEnv, unlockOrientation } from '../screenOrientation.js'
import Spinner from './Spinner.vue'
import { useFocusTrap } from '../useFocusTrap.js'
import { useSubtitles } from '../useSubtitles.js'
import PlayerSettings from './PlayerSettings.vue'
import PlayerVolumeControl from './PlayerVolumeControl.vue'
import PlayerQuickControls from './PlayerQuickControls.vue'
import { supportsMediaVolume } from '../volumeControls.js'
import PlayerIcon from './PlayerIcon.vue'
import JzButton from './JzButton.vue'
import AskAssistantButton from './AskAssistantButton.vue'
import PlayerSeekbar from './PlayerSeekbar.vue'
import { applyPlaybackRate, createPlaybackTouchTaps, normalizeRate, reusableSeekTime, surfaceClickRevealsOnly,
  pauseButtonPlacement } from '../playbackControls.js'
import { usePlaybackPreviews } from '../usePlaybackPreviews.js'
import { useCasting } from '../useCasting.js'
import CastDialog from './CastDialog.vue'
import { fmtTime as fmt, audioLabel, subLabel } from '../playerLabels.js'
import { episodePlaybackLabel } from '../episodeTitles.js'
import { isPlaybackComplete, pickProgressPosition } from '../progress.js'
import { registerViewingPlaybackCleanup } from '../viewing.js'
import '../player.css'
// hls.js 懒加载（~600KB）：只在进入播放器且非 Safari 时才下载，不拖首屏
let HlsCls = null
async function ensureHls() {
  if (!HlsCls) HlsCls = (await import('hls.js')).default
  return HlsCls
}

const props = defineProps({ versionId: { type: Number, required: true }, title: { type: String, default: '' },
  kind: { type: String, default: 'movie' }, preview: { type: Boolean, default: false } })
const isEpisode = computed(() => props.kind === 'episode')
const isExtra = computed(() => props.kind === 'extra')
const kindParam = computed(() => isEpisode.value ? '?kind=episode'
  : (isExtra.value ? '?kind=extra' : ''))
const kindSuffix = computed(() => isEpisode.value ? '&kind=episode'
  : (isExtra.value ? '&kind=extra' : ''))
const emit = defineEmits(['close', 'watched', 'ended', 'version-change'])

const dlgRef = ref(null)
const videoEl = ref(null)
const canCast = computed(() => !props.preview && ['movie', 'episode'].includes(props.kind))
const castHeld = ref(false)
const castPreparing = ref(false)
let castHandoff = null
let castReceiverId = null, castRequestedPosition = null, castReportedPosition = null
const casting = useCasting({
  media: castingMedia,
  position: castingPosition,
  beforePlay: prepareCasting,
  onSession: suspendForCasting,
  onPlayFailure: restoreFailedCasting,
  onPlayUncertain: holdUncertainCasting,
})
function castingPosition() {
  const remote = casting.session.value
  if (castHeld.value) return remote?.last_position ?? (remote?.position_known ? remote.position
    : castReportedPosition ?? remote?.resume_target ?? castRequestedPosition ?? seekPos.value)
  if (seekPending.value || seekDragging.value || keyboardSeekTarget != null) return keyboardSeekTarget ?? seekPreview.value
  if (booting.value || timelineDetached.value) return resumePos || seekPos.value || lastStartAt
  return absPos()
}
function castingMedia() {
  return { version_id: props.versionId, kind: props.kind,
    audio: audios.value.length ? Number(audioIdx.value) : null,
    sub: isLocalSub(selectedSub()) ? -1 : Number(subIdx.value ?? -1) }
}
function localPlaybackWanted(video) {
  return !!video && ((!video.paused && !video.ended)
    || (seekPending.value || booting.value) && wantPlaying && !pauseOnReady)
}
async function prepareCasting(position) {
  if (disposed || pageLifecycle.isAway()) throw new Error('当前页面已离开，请重新打开播放器后投屏')
  if (castHeld.value) return
  const video = videoEl.value
  const playing = localPlaybackWanted(video)
  const generation = ++reloadGen
  castHandoff = { position, playing, generation }
  castReceiverId = null
  castReportedPosition = null
  castRequestedPosition = position
  castPreparing.value = true
  bootCtrl?.abort()
  wantPlaying = false
  if (video) { video.autoplay = false; video.pause() }
  clearResumeTimer()
  clearTimeout(keyboardSeekTimer)
  clearTimeout(seekFallbackTimer)
  mp4Queue.clear()
  seekDragging.value = false
  seekPos.value = position
  // A previous periodic save may still be writing an older position. Write the
  // frozen handoff after it, without deriving it from a changing media element.
  await savePromise
  if (disposed || pageLifecycle.isAway() || reloadGen !== generation) throw new Error('播放状态已变化，请重新发起投屏')
  await queueProgress({ pos: position, dur: mediaDuration(video) }, true)
  if (disposed || pageLifecycle.isAway() || reloadGen !== generation) throw new Error('播放状态已变化，请重新发起投屏')
}
function restoreFailedCasting() {
  const previous = castHandoff
  castHandoff = null
  castPreparing.value = false
  if (previous?.uncertain) castHeld.value = false
  if (!previous || disposed || pageLifecycle.isAway() || castHeld.value || reloadGen !== previous.generation) return
  resumePos = previous.position
  seekPos.value = previous.position
  seekPending.value = false
  seekPendingSince = 0
  seekDragging.value = false
  startFromZero = previous.position === 0
  void reload({ paused: !previous.playing })
}
function holdUncertainCasting() {
  if (!castHandoff || disposed || pageLifecycle.isAway()) return
  const previous = castHandoff
  suspendForCasting()
  castHandoff = { ...previous, generation: reloadGen, uncertain: true }
  castPreparing.value = true
}
async function openCasting() {
  closePlayerMenu({ restoreFocus: false })
  if (!disposed) casting.show()
}
function suspendForCasting(remote) {
  if (disposed) return
  if (remote?.id && remote.id !== castReceiverId) {
    castReceiverId = remote.id
    castReportedPosition = null
    castRequestedPosition = null
  }
  // Keep the handoff fallback across a separate Cancel then Return to phone.
  // A stopped or expired session may clear its requested target and position.
  const reported = remote?.last_position ?? (remote?.position_known ? remote.position : null)
  if (reported != null && Number.isFinite(Number(reported))) castReportedPosition = Math.max(0, Number(reported))
  if (remote?.resume_pending && remote.resume_target != null && Number.isFinite(Number(remote.resume_target))) {
    castRequestedPosition = Math.max(0, Number(remote.resume_target))
  }
  castHandoff = null
  castPreparing.value = false
  if (castHeld.value) return
  castHeld.value = true
  reloadGen++
  bootCtrl?.abort()
  wantPlaying = false
  clearResumeTimer()
  resumeOffer.value = ''
  seekPending.value = false
  booting.value = false
  closePlayerMenu({ restoreFocus: false })
  dropHint.value = false
  freezeFrame.value = ''
  clearTimeout(keyboardSeekTimer)
  clearTimeout(seekFallbackTimer)
  mp4Queue.clear()
  videoEl.value?.pause()
  videoEl.value?.removeAttribute('src')
  videoEl.value?.load()
  closeSession()
  destroyHls()
  destroyAll()
}
async function returnToPhone() {
  if (casting.busy.value) return
  if (casting.uncertain?.value) { await openCasting(); return }
  // Stop clears a pending receiver seek. Preserve its requested fallback before
  // the response replaces the session, while preferring any real TV position.
  const previous = casting.session.value
  const requested = previous?.resume_pending ? previous.resume_target : null
  if (casting.active.value && !await casting.control('stop')) {
    await openCasting()
    return
  }
  if (disposed) return
  const remote = casting.session.value
  const target = remote?.last_position ?? (remote?.position_known ? remote.position
    : previous?.last_position ?? castReportedPosition ?? requested ?? castRequestedPosition ?? seekPos.value)
  casting.close()
  casting.forget()
  savedProgressMillis = undefined
  latestProgress = null
  castHeld.value = false
  castReceiverId = null
  castReportedPosition = null
  castRequestedPosition = null
  resumePos = target
  seekPos.value = target
  if (!target) startFromZero = true
  finalSavePromise = null
  await reload()
}
const previews = usePlaybackPreviews(() => ({ id: props.versionId, kind: props.kind }))
const playbackRate = ref(readPlaybackRate())
const previewActive = ref(false)
const controlsFocused = ref(false)
const settingsPanelHeight = ref(300)
const quickPanelHeight = ref(220)
const volumePanelHeight = ref(200)
const volumeSupported = ref(true)
const pictureGeometry = ref({ height: 0, mobile: false, controlsHeight: 0 })
const pausePlacement = computed(() => pauseButtonPlacement(pictureGeometry.value.height, {
  mobile: pictureGeometry.value.mobile, fullscreen: isFull.value,
  controlsHeight: overlayVisible.value ? pictureGeometry.value.controlsHeight : 0,
}))
const centerPlayLabel = computed(() => needGesture.value ? '开始播放' : isPlaying.value ? '暂停播放' : '继续播放')
const touchInput = ref(false), overlayHiddenByTouch = ref(false)
const touchTaps = createPlaybackTouchTaps()
const settingsRef = ref(null), volumeRef = ref(null), quickControlsRef = ref(null)
const bufferedSections = ref([])
let playerResizeObserver = null
let surfaceClickTimer = 0
let centerPlayUntil = 0
let toastTimer = 0
// 鼠标按下时先点亮画内工具，click 用按下瞬间的显隐决定是否只唤出。
let overlayAtPointerDown = true
function onControlFocus(event) {
  // In short fullscreen, revealing the bottom bar can remove the centre button before click.
  if (overlayHiddenByTouch.value && event.target.matches?.('.center-play')) return
  controlsFocused.value = !!event.target.matches?.(':focus-visible')
  showOverlay()
}
function onControlBlur() {
  nextTick(() => {
    const focused = pvWrapEl.value?.querySelector(':focus-visible')
    controlsFocused.value = !!focused && !(overlayHiddenByTouch.value && focused.matches('.center-play'))
  })
}
function onSurfaceClick(event) {
  if (disposed || pageLifecycle.isAway()) return
  clearTimeout(surfaceClickTimer)
  if (touchTaps.isTouch(event)) {
    centerPlayUntil = 0
    if (activePanel.value) { touchTaps.clear(); closePlayerMenu({ restoreFocus: false }); return }
    if (overlayHeld.value) { touchTaps.clear(); return }
    if (touchTaps.doubleTap(event)) { toggleFull(); return }
    if (overlayVisible.value) hideOverlay()
    else showOverlay()
    return
  }
  if (Date.now() < centerPlayUntil) return
  if (activePanel.value) { closePlayerMenu(); return }
  const revealOnly = surfaceClickRevealsOnly(overlayAtPointerDown)
  surfaceClickTimer = setTimeout(() => {
    if (!disposed && !booting.value && !seekPending.value && !revealOnly) togglePlay()
  }, 220)
}
function onSurfaceDoubleClick(event) {
  if (event.target !== videoEl.value || touchTaps.isTouch(event)) return
  clearTimeout(surfaceClickTimer)
  if (Date.now() < centerPlayUntil) return
  toggleFull()
}
function onCenterPlay() {
  touchTaps.clear()
  clearTimeout(surfaceClickTimer)
  if (Date.now() < centerPlayUntil) return
  centerPlayUntil = Date.now() + 350
  showOverlay()
  if (needGesture.value) userPlay()
  else togglePlay()
}
function observePlayerSize() {
  const el = pvWrapEl.value
  if (!el) return
  const resize = () => {
    settingsPanelHeight.value = Math.max(60, el.clientHeight - 80)
    const barHeight = el.querySelector('.pv-ctl')?.clientHeight || 104
    pictureGeometry.value = { height: videoEl.value?.clientHeight || 0,
      mobile: window.matchMedia('(max-width: 700px), (pointer: coarse)').matches, controlsHeight: barHeight }
    quickPanelHeight.value = Math.max(60, el.clientHeight - barHeight - 16)
    volumePanelHeight.value = Math.max(60, el.clientHeight - barHeight + 12)
  }
  resize()
  if (typeof ResizeObserver === 'undefined') return
  playerResizeObserver = new ResizeObserver(resize)
  playerResizeObserver.observe(el)
}
function readPlaybackRate() {
  try { return normalizeRate(localStorage.getItem('jzmedia.playbackRate')) } catch { return 1 }
}
function restorePlaybackRate() {
  try { applyPlaybackRate(videoEl.value, playbackRate.value) }
  catch (e) { logEvt('rate:error', e.message) }
}
function onRateChange(rate) {
  playbackRate.value = normalizeRate(rate)
  restorePlaybackRate()
  try { localStorage.setItem('jzmedia.playbackRate', String(playbackRate.value)) }
  catch (e) { logEvt('rate:storage', e.message) }
  if (hls) hls.config.maxBufferLength = 30 * Math.max(1, playbackRate.value)
  void heartbeat.send()
}
function syncPlaybackRate() {
  const rate = videoEl.value?.playbackRate
  if (rate > 0) playbackRate.value = normalizeRate(rate)
}
let hls = null
const playerFocus = useFocusTrap(ref(true), computed(() => isFull.value ? pvWrapEl.value : dlgRef.value))
let saveTimer = 0
let lastSave = 0
const quality = ref('auto')
const audioIdx = ref(0)
const audios = ref([])
// One active panel owns the controls; quick choices and advanced settings share preferences.
const activePanel = ref('')
const settingsOpen = computed({ get: () => activePanel.value === 'settings',
  set: value => { if (value) activePanel.value = 'settings'; else if (settingsOpen.value) activePanel.value = '' } })
function toggleSettings() { togglePlayerMenu('settings') }
function togglePlayerMenu(panel) {
  if (castHeld.value) return
  if (activePanel.value === panel) closePlayerMenu()
  else { activePanel.value = panel; showOverlay() }
}
function closePlayerMenu(options = {}) {
  const panel = activePanel.value
  activePanel.value = ''
  if (panel) showOverlay()
  if (options.restoreFocus === false || !panel || disposed) return
  nextTick(() => {
    if (disposed || activePanel.value) return
    if (panel === 'settings') settingsRef.value?.focus()
    else if (panel === 'volume') volumeRef.value?.focus({ preventScroll: true })
    else quickControlsRef.value?.focus(panel)
  })
}
function hoverVolumeMenu(source) {
  if ((!activePanel.value || source === 'activate') && !castHeld.value) { activePanel.value = 'volume'; showOverlay() }
}
function pickPlaybackRate(rate) { onRateChange(rate); closePlayerMenu() }
function openSubtitleSettings() {
  activePanel.value = 'settings'
  showOverlay()
  nextTick(() => settingsRef.value?.openSubtitleAdjustments())
}
function onDocClick(e) {
  if (!activePanel.value) return
  const t = e && e.target
  if (t?.closest?.('.pd-setwrap, .player-quick-controls, .volume-control')) return
  closePlayerMenu({ restoreFocus: false })
}
const method = ref('')
const reasons = ref([])
const sessStatus = ref('')
// 起播等待浮层（decide/建会话最长 300s，画面纯黑会让用户以为卡死而关窗——关窗后的
// 晚到挂载正是“海报墙传出声音”的触发场景，见 reload/mountHls 的 disposed 守卫）
const booting = ref(false)
let sessionId = null
const releaseSession = createSessionReleaser(api)
let playbackFinished = false
let pauseOnReady = false
// 客户端能力：基础矩阵一次；逐片候选码串实测结果按版本缓存（decide/sessions 带 caps）
let activeCaps = null
const probedCaps = {}
const compatVersions = new Set()
let compatPending = false
let outputPlan = null
const p5Playback = ref(false)
const p5Failed = ref(false)
const compatibleVersion = ref(null)
let p5Downgraded = false
let p5FailureCode = ''
const outputFormat = ref('')
let sourceMedia = null
const timelineDetached = ref(false)
let mp4End = null
let preparedMp4 = null
const heldMp4Sessions = new Set()
const mp4BlobUrls = new Map()
let mp4Duration = null
let mp4AdvanceGen = -1
const err = ref('')
const p5Error = computed(() => p5Playback.value && !!err.value)
const posHint = ref('')
watch(posHint, text => {
  clearTimeout(toastTimer)
  if (text) toastTimer = setTimeout(() => { posHint.value = '' }, 7000)
})
// 掉帧看门狗：原画直通（视频 copy）且源 >1080p 时持续丢帧 → 提示手点降档。
// 不自动切、不落 localStorage（仅当次提示）。浮层询问（窗口/全屏统一，10s 超时=不变）。
let dropGuard = createDropGuard()
let dropPlayStart = 0
let dropHintFired = false
const dropHint = ref(false)
const dropDrops = ref(0)        // 触发窗口的丢帧数（提示文案）
const dropCountdown = ref(0)    // 浮层倒计时（秒）
let dropCountdownTimer = 0
function clearDropCountdown() {
  if (dropCountdownTimer) { clearInterval(dropCountdownTimer); dropCountdownTimer = 0 }
  dropCountdown.value = 0
}
function startDropCountdown() {
  clearDropCountdown()
  dropCountdown.value = 10
  dropCountdownTimer = setInterval(() => {
    if (dropCountdown.value <= 1) cancelDropPrompt()
    else dropCountdown.value -= 1
  }, 1000)
}
function cancelDropPrompt() {
  clearDropCountdown()
  dropHint.value = false
  posHint.value = '已保留原画（如仍卡顿可在「设置」里切档）'
}
// 浮层出现即起倒计时（窗口/全屏统一）；消失/切档/卸载时清掉
watch(dropHint, (hint) => {
  if (hint) startDropCountdown()
  else clearDropCountdown()
})
const resumeOffer = ref('')
let resumePos = 0
// 续播条倒计时（用户 2026-09）：弹窗打开起 10s，未点「继续播放/从头开始」视为同意续播自动消条
let resumeTimer = 0
function clearResumeTimer() {
  if (resumeTimer) { clearTimeout(resumeTimer); resumeTimer = 0 }
}
// 最近一次会话的起始秒（resumePlay 对不支持 #t 的浏览器补跳用；reload 消费 resumePos 后清零）
let lastStartAt = 0
// “从头开始”：显式以 0 起，跳过 reload 的“保持当前位置”捕获
let startFromZero = false
const decidedDuration = ref(0)
let doneWatched = false
// HLS 绝对时间轴：会话按 start 开新流，片内 currentTime 从 0 起；显示/存档一律用 offset+片内
const startOffset = ref(0)
// 当前会话片内 0 对应的源时间（服务端 media_start；copy 会话=关键帧，转码=start）；
// direct=原文件时间轴，不需平移。客户端字幕（VTT/ASS/PGS）按它对齐播放进度。
let mediaStart = 0
const seekPos = ref(0)
const bufSecs = ref(0)
let bufTimer = 0
// 卡死看门狗：HLS 播放中 currentTime 长期不动且无缓冲 → 同会话重挂 playlist 自救
let lastTickPos = -1
let stallTicks = 0
let seekStuckTicks = 0
let recoverCount = 0
let lastRecoverAt = 0
let lastPlaylistUrl = ''
const lastHlsError = ref('')
// reload 代际：并发 reload（起播等待中切音轨/快速切档）只允许最后一轮挂载，
// 否则两轮各自 new Hls 互踩 → 实际播放的实例与 UI/会话错位（切轨无效的根因）。
let reloadGen = 0
// 每个播放器实例标识自己的会话请求；新 seek 可在旧 POST 尚未返回 sid 时
// 由服务端撤销旧请求，不会暂占两个转码通道。
const playbackClientId = globalThis.crypto?.randomUUID?.().replaceAll('-', '')
  || `${Date.now().toString(36)}${Math.random().toString(36).slice(2)}${Math.random().toString(36).slice(2)}`
// 卸载守卫：关窗后晚到的 decide/sessions 响应绝不挂 hls（元素已脱离文档，浏览器
// 不显示画面但会继续放音频 → 用户 2026-09 实测“关窗后海报墙听见片声”）。
let disposed = false
let bootCtrl = null   // 当前 reload 的取消控制器（关窗/新一轮 reload 中止在飞请求）
// HLS master 是否已解析（MANIFEST_PARSED）：解析前的切轨请求交给解析后 applyAudioTrack
let manifestReady = false
// 实际使用的播放引擎：hls(Plex式) | native(Safari原生) | direct(原文件)
let engine = 'none'
let mediaErrLogged = ''
// 元素级恢复 + 冻结遥测：看门狗不再看缓冲量，只看“该走的时间走没走”
const videoKey = ref(0)
let evtLog = []
const bootAt = Date.now()
function logEvt(kind, detail) {
  try {
    evtLog.push({ t: Math.round((Date.now() - bootAt) / 100) / 10, k: kind, d: String(detail ?? '').slice(0, 160) })
    if (evtLog.length > 40) evtLog = evtLog.slice(-40)
  } catch (e) { /* 忽略 */ }
}
// HLS 自绘控制条状态
const isPlaying = ref(false)
const muted = ref(false)
const volume = ref(1)
const isFull = ref(false)
const seekPending = ref(false)
let seekPendingSince = 0
// 当前会话是否已把图片字幕烧录进画面（切字幕/画质时据此决定是否重开）
let burnOn = false
// 拖动态本地化：input 期间只改 seekPreview，change(松手) 才提交 → 不被 timeupdate 抬杠
const seekDragging = ref(false)
const seekPreview = ref(0)
let keyboardSeekTimer = 0
let keyboardSeekTarget = null
let seekFallbackTimer = 0
// 冻结帧 + 容器比例（padding-top 撑高，绝对定位铺满：换会话时窗口绝不塌）
const freezeFrame = ref('')
const videoPadding = ref('calc(min(56.25%, max(40px, calc(94vh - 174px))) + var(--pvb))')
// 全屏目标 = 播放容器（不是整个弹窗）：画面居中、控件悬浮可隐
const pvWrapEl = ref(null)
const mouseActive = ref(false)
let hideTimer = 0
function onMouseMove(event) {
  // Touch movement belongs to gestures, not hover activity.
  if (event.pointerType === 'mouse') { touchInput.value = false; showOverlay() }
}
// 画内工具统一淡出，窗口画外底栏独立常显；操作与重要状态保持可达。
const overlayHeld = computed(() =>
  booting.value || seekPending.value || seekDragging.value || needGesture.value
  || !!activePanel.value || previewActive.value || controlsFocused.value || casting.open.value
  || castHeld.value || !!err.value || !!resumeOffer.value || !!dropHint.value)
const overlayVisible = computed(() => overlayHeld.value || (!overlayHiddenByTouch.value && (mouseActive.value || !isPlaying.value)))
watch(isPlaying, playing => { if (playing) showOverlay() })
const isHls = computed(() => ['remux', 'audio_transcode', 'video_transcode']
  .includes(method.value) && outputFormat.value !== 'mp4')
const bufLine = computed(() => {
  if (!isHls.value) return ''
  const total = Number(decidedDuration.value) || 0
  let s = `已播 ${fmt(seekPos.value)}`
  if (total > 0) s += ` / 全片 ${fmt(total)}`
  if (bufSecs.value > 0) s += `（已缓冲 ${Math.floor(bufSecs.value)}s）`
  return s
})
function absPos() {
  if (castPreparing.value && castHandoff) return castHandoff.position
  if (playbackFinished) return seekPos.value
  const v = videoEl.value
  const cur = (v && Number.isFinite(v.currentTime)) ? v.currentTime : 0
  // Direct：媒体时间轴就是整片时间；HLS：会话时间轴从 0 起，需加会话起点
  if (method.value === 'direct') return Math.max(0, cur)
  return Math.max(0, startOffset.value + cur)
}

const methodLine = computed(() => {
  if (!method.value) return ''
  return {
    direct: 'Direct Play（原文件直发，零转码）',
    remux: 'Direct Stream（仅换容器，零画质损失）',
    audio_transcode: 'Direct Stream（仅音频转码，视频原样）',
    video_transcode: '视频转码中（按所选画质重编）',
  }[method.value] || method.value
})
// 实际输出（不再只显示所选档位）：plan.height 为服务端真正落地的封顶高度
const planHeight = ref(0)
const directUrl = ref('')   // 原文件直链（设置弹层「复制直链」给 VLC/Kodi 用）
const directFailUrl = ref('')
const debugFailText = ref('')
const srcHeight = ref(0)
const qualityBadge = computed(() => (planHeight.value || srcHeight.value) ? `${planHeight.value || srcHeight.value}p` : '')
const qualityLine = computed(() => {
  if (!method.value) return ''
  const h = Number(planHeight.value) || 0
  if (p5Playback.value && method.value !== 'blocked') return `杜比视界 P5 转 SDR · 实际输出 ${h || srcHeight.value}p${quality.value === 'auto' ? '（自动）' : ''}`
  const src = Number(srcHeight.value) || 0
  const dim = src ? `${src}p` : ''
  if (method.value === 'video_transcode') {
    if (h > 0) {
      const auto = (reasons.value || []).some(r =>
        r === 'auto_downscale_720p' || r === 'auto_downscale_1080p')
      return `实际输出 ${h}p${auto ? '（自动封顶）' : ''}`
    }
    return dim ? `原分辨率 ${dim} 重编` : '原分辨率重编'
  }
  return dim ? `原分辨率 ${dim} 直通` : '原分辨率直通'
})
const REASON_TEXT = {
  dovi_p5_sdr: '杜比视界 P5 已转换为 SDR，使用硬件解码与编码',
  dovi_p5_unavailable: '服务器的杜比视界颜色转换暂不可用',
  dovi_p5_packaging_unsupported: '杜比视界转换暂不支持此播放格式',
  dovi_p5_burn_unsupported: '杜比视界转换暂不支持图片字幕烧录',
  dovi_p5_source_unsupported: '此杜比视界片源暂不支持网页颜色转换',
  dovi_not_supported: '杜比视界无 HDR10 兼容基底，浏览器播放需要服务器转换，也可使用支持的外部播放器',
  video_codec_not_supported: '视频编码浏览器不支持，已重编为 H264',
  video_bit_depth_not_supported: '10bit 视频浏览器不能直解，已重编为 H264 8bit',
  hdr_not_supported: 'HDR 片源本屏/浏览器不支持，已转 SDR',
  hdr_no_tonemap: '当前转码后端不做 HDR 色调映射，色彩可能偏灰；建议用「复制直链」交给电视/Kodi',
  audio_codec_not_supported: '音频编码浏览器不支持，已单独转 AAC（视频不重编）',
  container_not_supported: '容器不对，已无损换为浏览器兼容容器',
  resolution_downscale: '已按所选画质降档（省 CPU）',
  pgs_needs_burn: '图片字幕（PGS/VobSub）已烧录进画面（较耗 CPU，切换字幕或原画需重转码）',
  vobsub_needs_burn: 'VobSub 图片字幕只能烧录（会重编视频）',
  dovi_no_base_tonemap: '杜比视界无 HDR10 兼容基底，转码色彩不可靠；建议「复制直链」交给电视/Kodi',
  auto_downscale_720p: '已自动封顶 720p（未检测到硬件转码，4K 软转太重；可选“原画”强制原分辨率，更耗 CPU）',
  auto_downscale_1080p: '已自动封顶 1080p（硬件转码）',
  source_transcode: '已按原画原分辨率重编（CPU 占用高，可能卡顿）',
  audio_track_selection: '所选音轨需要走转封装（原文件直发只能播默认音轨）',
  subtitle_burn_forced: '图片字幕客户端解码不可用，已自动改为烧录',
  subtitle_not_found: '所选字幕不可用',
  hls_compatibility: '正在使用浏览器兼容播放格式',
  direct_play_unavailable: '原文件直发不可用，已改为兼容播放',
  mp4_compatibility: '正在使用 MP4 兼容播放，切换片段时可能短暂等待',
}
const reasonLine = computed(() => (reasons.value || []).map(r => REASON_TEXT[r] || r).join('；'))
function destroyHls() {
  if (hls) { try { hls.destroy() } catch (e) { /* 忽略 */ } hls = null }
}
// 应用所选音轨（fMP4 rendition）：hls.audioTracks 顺序 = 服务端产出顺序（见 playback.audio_variants）
function applyAudioTrack() {
  if (['ts', 'mp4'].includes(outputPlan?.seg)) return false
  if (!hls || !hls.audioTracks || !hls.audioTracks.length) {
    logEvt('hls:audio-skip', 'tracks=' + (hls && hls.audioTracks ? hls.audioTracks.length : -1) +
      ' want=' + (Number(audioIdx.value) || 0))
    return false
  }
  const i = Number(audioIdx.value) || 0
  if (i >= 0 && i < hls.audioTracks.length) {
    if (hls.audioTrack !== i) {
      try { hls.audioTrack = i; logEvt('hls:audioTrack', i) } catch (e) { /* 忽略 */ }
    }
    return true
  }
  return false
}
// 原生 HLS（Safari）音轨切换：video.audioTracks[k].enabled；不支持则返回 false
function applyNativeAudioTrack(v) {
  const tv = v || videoEl.value
  if (!['native', 'direct'].includes(engine) || (isHls.value && outputPlan?.seg === 'ts')
      || !tv || !tv.audioTracks || !tv.audioTracks.length) return false
  const i = Number(audioIdx.value) || 0
  for (let k = 0; k < tv.audioTracks.length; k++) {
    try { tv.audioTracks[k].enabled = (k === i) } catch (e) { /* 忽略 */ }
  }
  return i < tv.audioTracks.length
}
// hls 挂载唯一入口（起播/自救共用）：接事件遥测，MEDIA_ATTACHED 后回到目标片内时间。
// opts.fromStart：新会话必须从片内 0 起播——增长型 live 列表 hls.js 默认从“直播边缘”
// 起（copy 档 ffmpeg 会抢跑到很后面，用户 seek 到 13:20 实际从 30:50 播）；会话的绝对
// 起点已由 startOffset 记录，片内 0 = 会话起点。自救保持默认（回到当前直播边缘附近）。
async function mountHls(v, url, targetMediaTime, opts) {
  let Hls = null
  let loadError = null
  try { Hls = await ensureHls() } catch (e) { loadError = e }
  // 动态 import 等待期可能已关窗/换元素/新一轮 reload：绝不在过期元素上建实例
  // （对齐 useSubtitles 的 videoEl.value !== v 守卫；此处是音频泄漏的直接入口）
  if (disposed || !v || videoEl.value !== v) return false
  if (opts && opts.gen != null && opts.gen !== reloadGen) return false
  if (opts && opts.signal && opts.signal.aborted) return false
  if (!Hls || !Hls.isSupported()) {
    logEvt(loadError ? 'hls:load-failed' : 'hls:unsupported', loadError?.message || '')
    if (tryCompatibility('HLS 引擎不可用', { native: true })) return false
    sessStatus.value = ''
    err.value = loadError
      ? '播放器组件加载失败，请刷新页面后重试；也可在播放设置中复制直链'
      : blockedPlaybackMessage(['no_mse'])
    return false
  }
  destroyHls()
  manifestReady = false
  const cfg = { maxBufferLength: 30 * Math.max(1, playbackRate.value), maxLiveSyncPlaybackRate: 1, maxMaxBufferLength: 60, backBufferLength: 30 }
  if (opts && opts.fromStart) cfg.startPosition = Math.max(0, Number(targetMediaTime) || 0)
  hls = new Hls(cfg)
  const mounted = hls
  hls.on(Hls.Events.ERROR, (_ev, data) => {
    if (disposed || hls !== mounted || (opts?.gen != null && opts.gen !== reloadGen)) return
    if (data) {
      lastHlsError.value = (data.fatal ? 'FATAL ' : '') + (data.details || data.type)
      logEvt('hls:' + (data.fatal ? 'FATAL ' : '') + (data.details || data.type),
        'frag=' + ((((data || {}).frag || {}).sn ?? '')) + ' ' +
        String((((data || {}).error || {})).message || '').slice(0, 80))
      if (data.fatal) {
        if (Number(data.response?.code) === 404) void heartbeat.send()
        if (data.type === Hls.ErrorTypes.MEDIA_ERROR
            && tryCompatibility('HLS 媒体解析失败', { transcode: outputPlan?.vcopy === true })) return
        err.value = '播放错误：' + (data.details || data.type)
      }
      else console.warn('[hls]', data.details || data.type, data)
    }
  })
  hls.on(Hls.Events.LEVEL_LOADED, (_ev, data) => {
    try {
      const det = (data || {}).details || {}
      logEvt('hls:LEVEL_LOADED', 'live=' + !!det.live + ' frags=' + ((det.fragments || []).length) +
        ' endSN=' + (det.endSN ?? '') + ' target=' + (det.targetduration ?? ''))
    } catch (e) { /* 忽略 */ }
  })
  hls.on(Hls.Events.FRAG_BUFFERED, (_ev, data) => {
    try {
      const frag = (data || {}).frag || {}
      logEvt('hls:FRAG_BUFFERED', 'sn=' + (frag.sn ?? '') + ' type=' + (frag.type || ''))
    } catch (e) { /* 忽略 */ }
  })
  hls.on(Hls.Events.MEDIA_ATTACHED, () => {
    if (targetMediaTime !== null && targetMediaTime !== undefined) {
      try { v.currentTime = Math.max(0, targetMediaTime) } catch (e) { /* 忽略 */ }
    }
    tryPlay()
  })
  hls.on(Hls.Events.MANIFEST_PARSED, () => {
    restorePlaybackRate()
    manifestReady = true
    logEvt('hls:manifest', 'tracks=' + ((hls && hls.audioTracks) ? hls.audioTracks.length : -1) +
      ' want=' + (Number(audioIdx.value) || 0))
    applyAudioTrack()   // 应用期间/已选音轨（含起播等待期用户先切好的选择）
  })
  // MANIFEST_PARSED 时 audioTracks 可能还是 0（控制器稍后才填充）：真正就绪在
  // AUDIO_TRACKS_UPDATED，必须在这里补应用一次，否则起播等待期的切轨选择丢失。
  hls.on(Hls.Events.AUDIO_TRACKS_UPDATED, () => { applyAudioTrack() })
  hls.on(Hls.Events.AUDIO_TRACK_SWITCHED, (_ev, data) => {
    try { logEvt('hls:AUDIO_TRACK_SWITCHED', String(((data || {}).id ?? ''))) } catch (e) { /* 忽略 */ }
  })
  hls.loadSource(url)
  hls.attachMedia(v)
  engine = 'hls'
  return true
}
// 自动带声播放被浏览器拦截时不再静默：给明确提示 + 一键起播
const needGesture = ref(false)
// 起播浮层收口：有明确错误或需要用户手势时立即撤掉，不遮挡错误/手势条
watch(needGesture, (v) => { if (v) booting.value = false })
watch(err, (v) => { if (v) booting.value = false })
// 用户是否期望在播（区分故意暂停）：tryPlay/手动播放=true，暂停键=false
let wantPlaying = false
let lastPlayAttempt = 0
function tryPlay() {
  const v = videoEl.value
  if (!v || disposed || pageLifecycle.isAway() || castPreparing.value) return
  if (playbackFinished) { restartPlay(); return }
  // The element's autoplay attribute must also follow the saved pause intent.
  v.autoplay = !pauseOnReady
  if (pauseOnReady) { wantPlaying = false; booting.value = false; sessStatus.value = ''; return }
  const gen = reloadGen
  restorePlaybackRate()
  wantPlaying = true
  lastPlayAttempt = Date.now()
  try {
    const r = v.play()
    if (r && r.catch) r.then(() => {
      if (!disposed && gen === reloadGen && videoEl.value === v) needGesture.value = false
    }).catch(e => handlePlayFailure(e, v, gen))
  } catch (e) { handlePlayFailure(e, v, gen) }
}
function handlePlayFailure(error, v, gen) {
  if (disposed || gen !== reloadGen || videoEl.value !== v || compatPending) return
  if (error?.name === 'NotAllowedError') { needGesture.value = true; return }
  if (error?.name === 'AbortError') return
  if (v.error) { noteMediaError(); return }
  if (error?.name === 'NotSupportedError'
      && tryCompatibility('播放格式不可用', { transcode: method.value === 'direct' || outputPlan?.vcopy === true })) return
  err.value = mediaErrorMessage(error?.name === 'NotSupportedError' ? 4 : 0)
}
function userPlay() {
  pauseOnReady = false
  needGesture.value = false
  tryPlay()
}
function stopPing() {
  heartbeat.stop()
}
async function closeSession() {
  stopPing()
  if (sessionId) {
    const sid = sessionId
    sessionId = null
    await releaseSession(sid)
  }
}
const recovery = createExpiredSessionRecovery({
  current: () => !disposed && !pageLifecycle.isAway() && !castHeld.value && !p5Failed.value ? sessionId : null,
  recover: async () => {
    const position = Math.max(0, absPos())
    const paused = !!videoEl.value?.paused
    clearResumeTimer()
    resumeOffer.value = ''
    resumePos = position
    seekPos.value = position
    startFromZero = position === 0
    logEvt('session:recover', 'position=' + Math.floor(position))
    await reload({ paused, recovering: true })
  },
  failed: () => {
    resumePos = Math.max(0, absPos())
    seekPos.value = resumePos
    stopPlayback()
    err.value = '播放会话已失效，请点击重新加载'
  },
})
const heartbeat = createPlaybackHeartbeat({
  request: api,
  session: () => sessionId,
  enabled: () => !disposed && !pageLifecycle.isAway() && !castHeld.value && !playbackFinished && !p5Failed.value,
  state: () => ({ position: absPos(), paused: !videoEl.value || videoEl.value.paused || videoEl.value.ended,
    playbackRate: playbackRate.value }),
  onExpired: sid => { void recovery.expired(sid) },
  onUpdate: result => {
    const action = doviHeartbeatAction(result, { p5: p5Playback.value, quality: quality.value,
      height: planHeight.value, downgraded: p5Downgraded })
    if (action === 'downgrade') { void downgradeP5(); return }
    if (action === 'stop') { failP5(result); return }
    if (result?.failed && !result.complete) { void recovery.expired(sessionId); return }
    if (result?.complete) sessStatus.value = ''
    const next = mp4Queue.sessionId()
    if (next) api(`/api/stream/sessions/${next}/ping`, { method: 'POST', body: '{}' }).catch(() => {})
  },
})
function failP5(result) {
  p5Failed.value = true
  p5FailureCode = result?.failure_code || 'dovi_pipeline_unavailable'
  resumePos = Math.max(0, absPos())
  stopPlayback()
  sessStatus.value = ''
  err.value = result?.failure_reason || '服务器无法继续正确、流畅地转换此杜比视界版本，请复制直链交给外部播放器，或选择兼容版本'
  logEvt('dovi:stopped', p5FailureCode)
}
async function downgradeP5() {
  p5Downgraded = true
  const position = Math.max(0, absPos())
  const paused = !!videoEl.value?.paused
  clearResumeTimer()
  resumeOffer.value = ''
  resumePos = position
  seekPos.value = position
  startFromZero = position === 0
  posHint.value = '当前转换速度不足，已自动降至 720p'
  logEvt('dovi:downscale', '720p position=' + position)
  await reload({ paused, recovering: true })
}
function startPing() {
  stopPing()
  if (!sessionId || disposed || pageLifecycle.isAway()) return
  heartbeat.start()
}
function canUseNativeHls() {
  return activeCaps?.native_hls === true
}
// 格式错误只兼容重播一次；基础能力缓存不变，关闭/下一轮 reload 仍由代际守卫接管。
function tryCompatibility(reason, { native = canUseNativeHls(), transcode = false } = {}) {
  if (p5Playback.value || p5Failed.value) return false
  if (activeCaps?.mp4_compat && method.value !== 'direct') return false
  if (disposed || !activeCaps || compatVersions.has(props.versionId)) return false
  const support = playbackSupport()
  const supported = activeCaps.mp4_compat
    ? activeCaps.file?.video?.h264 && activeCaps.file?.audio?.aac
    : (native ? support.native_hls_available : support.mse)
  if (!supported) return false
  compatVersions.add(props.versionId)
  resumePos = Math.max(0, absPos() || lastStartAt)
  activeCaps = compatibilityCaps(activeCaps, { native, transcode })
  probedCaps[props.versionId] = activeCaps
  posHint.value = '正在尝试兼容播放…'
  logEvt('compat:retry', reason + ' native=' + native + ' transcode=' + transcode)
  compatPending = true
  reload().finally(() => { compatPending = false })
  return true
}
const mp4Queue = createMp4Queue({
  create: createPlayerSession,
  close: sid => { revokeMp4Blob(sid); return releaseSession(sid) },
  isCurrent: gen => !disposed && gen === reloadGen,
})
function revokeMp4Blob(sid) {
  const url = mp4BlobUrls.get(sid)
  if (url) { URL.revokeObjectURL(url); mp4BlobUrls.delete(sid) }
}
async function createPlayerSession(body, signal) {
  if (p5Downgraded && body.quality === 'auto') body = { ...body, auto_max_height: 720 }
  const session = await api(`/api/stream/${props.versionId}/sessions`, {
    method: 'POST', timeout: 300000, signal, body: JSON.stringify(body),
  })
  if ((p5Playback.value || isDoviP5Playback(session.plan))
      && (session.plan?.seg !== 'fmp4' || session.plan?.color_pipeline !== 'dovi_p5_sdr'
        || session.plan?.encoder_backend !== 'vaapi')) {
    releaseSession(session.session_id)
    throw new Error(blockedPlaybackMessage(['dovi_p5_packaging_unsupported']))
  }
  if (session.plan?.seg !== 'mp4') return session
  try {
    const source = await loadMp4Blob(session.media_url, signal)
    session.blob_url = source.url
    session.blob_bytes = source.bytes
    mp4BlobUrls.set(session.session_id, source.url)
    return session
  } catch (error) {
    revokeMp4Blob(session.session_id)
    releaseSession(session.session_id)
    throw error
  }
}
function mp4Body() {
  const selected = selectedSub()
  return { quality: quality.value, audio: audioIdx.value, caps: activeCaps,
    sub: imageSubSelected() && !isLocalSub(selected) && subIdx.value >= 0 ? Number(subIdx.value) : null,
    force_burn: forceBurn.value, kind: props.kind }
}
function mountMp4(v, url, initialTime, gen, duration) {
  engine = 'mp4'
  timelineDetached.value = false
  mp4Duration = Number.isFinite(duration) && duration > 0 ? duration : null
  logEvt('engine:mp4', 'duration=' + mp4Duration + ' blob=' + url.startsWith('blob:'))
  // 即使浏览器不发 loadedmetadata 或回传 NaN，也按服务器的真实片长立即预取。
  const prepare = () => {
    mp4End = mp4ClipEnd(mediaStart, mp4Duration || v.duration, decidedDuration.value)
    if (mp4End != null && mp4End > lastStartAt + 0.5 && mp4End < decidedDuration.value - 0.25) {
      mp4Queue.prepare(mp4End, mp4Body(), gen)
    }
  }
  prepare()
  let initialApplied = false
  const onMeta = () => {
    if (disposed || gen !== reloadGen || videoEl.value !== v) return
    if (!initialApplied && v.readyState >= 1) {
      try { if (initialTime > 0) v.currentTime = initialTime; initialApplied = true }
      catch (e) { logEvt('seek:init', e.message) }
    }
    restorePlaybackRate()
    prepare()
  }
  v.addEventListener('loadedmetadata', onMeta, { once: true })
  v.addEventListener('canplay', onMeta, { once: true })
  v.src = url
  tryPlay()
}
function handleDetachedTimeline() {
  if (timelineDetached.value) return
  timelineDetached.value = true
  logEvt('video:detached-timeline', engine)
  if (p5Playback.value) { failP5({ failure_code: 'dovi_pipeline_unavailable',
    failure_reason: '浏览器无法同步此杜比视界播放格式，请复制直链交给外部播放器，或选择兼容版本' }); return }
  if (!activeCaps?.mp4_compat && activeCaps?.file?.video?.h264 && activeCaps?.file?.audio?.aac) {
    resumePos = absPos() || lastStartAt
    activeCaps = { ...compatibilityCaps(activeCaps), mp4_compat: true, native_hls: false }
    probedCaps[props.versionId] = activeCaps
    posHint.value = '浏览器播放器无法同步进度，正在切换 MP4 兼容播放…'
    reload()
    return
  }
  err.value = '浏览器使用独立播放器，网页无法同步进度和字幕。请使用 Chrome/Edge 播放'
}
function mountNativeHls(v, url, initialTime, gen) {
  engine = 'native'
  manifestReady = false
  logEvt('engine:native', outputPlan?.seg || '')
  const onMeta = () => {
    if (disposed || gen !== reloadGen || videoEl.value !== v) return
    manifestReady = true
    try { v.currentTime = initialTime } catch (e) { logEvt('seek:init', e.message) }
    restorePlaybackRate()
    applyNativeAudioTrack(v)
  }
  v.addEventListener('loadedmetadata', onMeta, { once: true })
  v.src = url
  tryPlay()
}
// 媒体级错误（Chrome 有时只置 v.error 不触发 error 事件）：记录 + 红字，供看门狗直通恢复
function noteMediaError() {
  if (compatPending) return false
  const v = videoEl.value
  if (!v || !v.error) return false
  if ((v.error.code === 3 || v.error.code === 4)
      && tryCompatibility('视频解码失败', { transcode: method.value === 'direct' || outputPlan?.vcopy === true })) return true
  const key = v.error.code + ':' + (v.error.message || '')
  if (key !== mediaErrLogged) {
    mediaErrLogged = key
    logEvt('video:error', key.slice(0, 140))
  }
  if (!err.value) {
    err.value = mediaErrorMessage(v.error.code)
  }
  return true
}
// 播放决策：POST 带客户端实测 caps（目标文档 §4）；逐片候选码串先实测再复判一次
// （每个版本只实测一次），避免“粗判 HEVC 可播但该片 Main10 超档”之类误判。
async function decidePlayback(subArg, signal) {
  const base = activeCaps || probedCaps[props.versionId] || await getCaps()
  const post = (caps) => api(`/api/stream/${props.versionId}/decide`, {
    method: 'POST',
    signal,
    body: JSON.stringify({ quality: quality.value, audio: audioIdx.value,
                           sub: subArg, client: 'web', caps,
                           force_burn: forceBurn.value, kind: props.kind }),
  })
  const d = await post(base)
  const media = d.media || {}
  const strs = [...(media.vcaps || []),
    ...((media.audio || []).flatMap(a => a.caps || []))]
  if (!strs.length || probedCaps[props.versionId]) {
    activeCaps = probedCaps[props.versionId] || base
    return d
  }
  try {
    const dims = { w: media.width, h: media.height }
    const [probes, fileProbes] = await Promise.all([
      probeStrings(strs, dims, base.native_hls || base.mp4_compat ? 'file' : 'media-source'),
      probeStrings(strs, dims, 'file'),
    ])
    probedCaps[props.versionId] = withProbes(withProbes(base, probes), fileProbes, 'file')
    activeCaps = probedCaps[props.versionId]
    return await post(activeCaps)
  } catch (e) {
    activeCaps = base
    return d
  }
}
async function reload(options) {
  const paused = options?.paused === true
  const recovering = options?.recovering === true
  if (castHeld.value || disposed || pageLifecycle.isAway()) return
  touchTaps.reset(); clearTimeout(surfaceClickTimer); showOverlay()
  p5Failed.value = false
  p5FailureCode = ''
  compatibleVersion.value = null
  if (!recovering) recovery.reset()
  playbackFinished = false
  pauseOnReady = paused
  finalSavePromise = null
  const prepared = preparedMp4
  preparedMp4 = null
  if (prepared?.session_id) heldMp4Sessions.add(prepared.session_id)
  try {
  mp4Queue.clear()
  mp4End = null
  mp4Duration = null
  timelineDetached.value = false
  clearTimeout(seekFallbackTimer)
  clearTimeout(keyboardSeekTimer)
  keyboardSeekTarget = null
  const gen = ++reloadGen
  // 中止上一轮在飞请求（旧 decide/sessions 即使晚到也会被 gen/disposed 守卫丢弃）
  if (bootCtrl) { try { bootCtrl.abort() } catch (e) { /* 忽略 */ } }
  const ctrl = new AbortController()
  bootCtrl = ctrl
  booting.value = true
  err.value = ''
  sessStatus.value = ''
  needGesture.value = false
  dropGuard = createDropGuard()
  dropPlayStart = 0
  dropHintFired = false
  dropHint.value = false
  stallTicks = 0
  lastTickPos = -1
  lastPlaylistUrl = ''
  lastHlsError.value = ''
  // 切画质/音轨/字幕烧录时保持当前播放位置：
  // 仅“非显式起播”（seek/续播/从头开始已预设目标）才用实时位置；用后即消耗 resumePos，
  // 否则残留的旧目标会让切档跳回上次 seek 点。
  const fromZero = startFromZero
  startFromZero = false
  if (!seekPending.value && !resumePos && !fromZero) {
    try {
      const cur = Math.floor(absPos())
      if (cur > 5) resumePos = cur
    } catch (e) { /* 忽略 */ }
  }
  // 换会话前抓一帧冻结画面：窗口不塌、无图像窗口不再出现
  freezeFrame.value = captureFrame()
  const previousSid = sessionId
  await closeSession()
  destroyHls()
  manifestReady = false   // 旧 master 已失效，新挂载解析前不再认为可切 rendition
  const v = videoEl.value
  if (!v || disposed) { revokeMp4Blob(previousSid); booting.value = false; return }   // 关窗/换元素后不再起新一轮
  v.autoplay = !paused
  try { v.pause() } catch (e) { /* 忽略 */ }
  v.removeAttribute('src'); v.load()
  revokeMp4Blob(previousSid)
  let d
  // 图片字幕：默认客户端渲染（PGS→libpgs）；VobSub/解码降级走烧录（服务端 subtitle_mode）
  const wantBurn = imageSubSelected()
  const burnSub = wantBurn ? Number(subIdx.value) : -1
  // 本地临时字幕不在服务端轨清单里：decide/sessions 一律传 null（防 subtitle_not_found）
  const serverSub = burnSub >= 0 ? burnSub : (isLocalSub(selectedSub()) ? null : (subIdx.value >= 0 ? subIdx.value : null))
  try {
    d = await decidePlayback(serverSub, ctrl.signal)
  } catch (e) {
    if (disposed || gen !== reloadGen || ctrl.signal.aborted) return
    err.value = '无法播放：' + e.message
    return
  }
  if (disposed || gen !== reloadGen) return   // 新一轮 reload/关窗已接管，放弃本轮（防两个 hls 实例互踩）
  burnOn = d.subtitle_mode ? d.subtitle_mode === 'burn' : wantBurn
  method.value = d.method
  reasons.value = d.reasons || []
  audios.value = d.media?.audio || []
  // 合并服务端轨 + 自动选默认轨（打开时一次；用户手动选过后不再覆盖）
  syncForSession(d.media?.subs || [])
  planHeight.value = Number(d.plan?.height) || 0
  directUrl.value = d.direct_url || ''
  directFailUrl.value = ''
  srcHeight.value = Number(d.media?.height) || 0
  sourceMedia = d.media || null
  outputPlan = d.plan || null
  outputFormat.value = outputPlan?.seg || ''
  p5Playback.value = isDoviP5Playback(outputPlan, sourceMedia, reasons.value)
  if (d.method === 'blocked') {
    sessStatus.value = ''
    err.value = blockedPlaybackMessage(d.reasons)
    return
  }
  // 片源比例随宽度自适应，低矮视口为标题与控件预留空间。
  // HLS 模式底部额外预留控件条高度，视频区不被遮挡。无数据时容器也不塌陷。
  try {
    const w = Number(d.media?.width) || 0
    const h = Number(d.media?.height) || 0
    const pct = (w > 0 && h > 0)
      ? (Math.round((h / w) * 10000) / 100) + '%'
      : '56.25%'
    const box = 'min(' + pct + ', max(40px, calc(94vh - 174px)))'
    // 与 CSS 的两行控件高度同源，视频和字幕都避开控件区。
    videoPadding.value = 'calc(' + box + ' + var(--pvb))'
  } catch (e) { videoPadding.value = 'calc(min(56.25%, max(40px, calc(94vh - 174px))) + var(--pvb))' }
  try {
    decidedDuration.value = Number(d.media?.duration) || 0
  const startAt = fromZero ? 0 : (resumePos || 0)
  resumePos = 0
  // A paused restore must land at the acknowledged bookmark. Rounding it down
  // makes an idle tab look like a deliberate rewind when it closes later.
  lastStartAt = paused || (d.method !== 'direct' && p5Playback.value) ? startAt : Math.floor(startAt)
  if (savedProgressMillis === undefined) {
    savedProgressMillis = Math.round(lastStartAt * 1000)
  }
  startOffset.value = lastStartAt
  mediaStart = d.method === 'direct' ? 0 : lastStartAt
  applySubs()
  mediaErrLogged = ''
  if (d.method === 'direct') {
    engine = 'direct'
    logEvt('engine:direct', '')
    // 服务端已编码路径和查询参数，再 encodeURI 会把中文路径中的 % 重复编码。
    v.src = d.direct_url + (lastStartAt > 0 ? `#t=${lastStartAt}` : '')
    tryPlay()
  } else {
    // 渐进式会话：服务端按计划等待首批分片，首画面不等整片
    sessStatus.value = (d.method === 'remux' || d.method === 'audio_transcode')
      ? '正在换封装…' : '正在转码（前分片生成中，稍候即播）…'
    let s
    try {
      s = prepared || await createPlayerSession({ quality: quality.value, audio: audioIdx.value,
                               start: lastStartAt,
                               sub: burnSub >= 0 ? burnSub : null,
                               caps: activeCaps,
                               force_burn: forceBurn.value, kind: props.kind,
                               client_id: playbackClientId, request_seq: gen }, ctrl.signal)
    } catch (e) {
      if (disposed || gen !== reloadGen || ctrl.signal.aborted) return
      sessStatus.value = ''
      err.value = String(e.message || '').startsWith('429')
        ? '服务器转码通道已满（最多 2 路），请稍后重试或先关闭其他播放'
        : '无法播放：' + e.message
      return
    }
    if (disposed || gen !== reloadGen) {
      // 晚到会话：本轮已被关窗/新档接管，立即回收，防孤儿 ffmpeg + 泄漏心跳（服务端
      // 另有 unclaimed 快速收割兜底客户端 abort 拿不到 sid 的情况）
      const late = s && s.session_id
      if (late) {
        revokeMp4Blob(late)
        releaseSession(late)
      }
      return
    }
    sessionId = s.session_id
    heldMp4Sessions.delete(sessionId)
    method.value = s.method || d.method
    reasons.value = s.reasons || d.reasons || []
    outputPlan = s.plan || d.plan || null
    outputFormat.value = outputPlan?.seg || ''
    p5Playback.value = isDoviP5Playback(outputPlan, sourceMedia, reasons.value)
    planHeight.value = Number(outputPlan?.height) || 0
    // 服务端实际媒体起点（copy 会话=目标前关键帧，可能早于请求 start）：字幕按它平移
    const ms = Number(s.media_start)
    if (Number.isFinite(ms) && Math.abs(ms - startOffset.value) > 0.01) {
      startOffset.value = ms
      mediaStart = ms
      applySubs()
    }
    const initialTime = Math.max(0, Number(s.initial_time) || 0)
    startPing()
    const url = s.blob_url || s.media_url || s.playlist_url
    lastPlaylistUrl = url
    recoverCount = 0
    stallTicks = 0
    lastTickPos = -1
    const onPlaying = () => { sessStatus.value = ''; booting.value = false }
    v.addEventListener('playing', onPlaying, { once: true })
    if (outputPlan?.seg === 'mp4') {
      mountMp4(v, url, initialTime, gen, Number(s.clip_duration))
    } else if (canUseNativeHls()) {
      mountNativeHls(v, url, initialTime, gen)
    } else {
      engine = 'hls'
      logEvt('engine:hls', '')
      const mounted = await mountHls(v, url, initialTime, { fromStart: true, gen, signal: ctrl.signal })
      if (!mounted && !disposed && gen === reloadGen) await closeSession()
    }
    }
  } catch (e) {
    // 兜底：起播链路任何意外都不再静默 0:00，直接显示人话错误（关窗/新档接管后不报）
    if (disposed || gen !== reloadGen) return
    sessStatus.value = ''
    err.value = '播放失败：' + (e && e.message ? e.message : e)
  }
  } finally {
    if (prepared?.session_id && heldMp4Sessions.delete(prepared.session_id)) {
      revokeMp4Blob(prepared.session_id)
      releaseSession(prepared.session_id)
    }
  }
}
// 字幕子系统（选轨/本地临时字幕/VTT 自绘/ASS/PGS/延迟/外观）：见 ../useSubtitles.js
// （R13-Q1/R14-Q1 自本组件抽离；对外标识符与原实现同名，模板/调用点不变）
const {
  subs, subIdx, localSubs, subStyle, forceBurn, compatSub,
  subIsAss, subIsVtt, subDelayText, subDelayVisible, undoDegradeDisabled,
  selectedSub, isLocalSub, imageSubSelected,
  syncForSession, applySubs, onSubChange, onLoadSubFile, removeLocalSubs,
  onSubStyleSet, onCompatSet, undoDegrade, shiftSubDelay,
  destroyAss, destroyPgs, destroyAll, dispose,
  attachVideo: attachSubtitleVideo, detachVideo: detachSubtitleVideo,
  debugInfo: subtitleDebugInfo, assInstance, pgsInstance,
} = useSubtitles({
  videoEl, videoKey,
  versionId: () => props.versionId,
  kindParam: () => kindParam.value,
  isEpisode: () => isEpisode.value,
  delayKeyPrefix: () => (isExtra.value ? 'x.' : (isEpisode.value ? 'ep.' : '')),
  getMethod: () => method.value,
  getMediaStart: () => mediaStart,
  getBurnOn: () => burnOn,
  reload: () => reload(),
  toast: (t) => { posHint.value = t },
  logEvt: (kind, detail) => logEvt(kind, detail),
})
const castingTrackProps = computed(() => {
  const selected = selectedSub()
  return { audioLabel: audios.value[audioIdx.value] ? audioLabel(audios.value[audioIdx.value], audioIdx.value) : '',
    subtitleLabel: selected ? subLabel(selected, subIdx.value) : '',
    hasSelectedSubtitle: subIdx.value >= 0, localSubtitle: isLocalSub(selected) }
})

// 角落工具位于视频容器内，窗口/全屏条件实例共享父级菜单和偏好。
const settingsProps = computed(() => ({
  disabled: castHeld.value,
  panelHeight: settingsPanelHeight.value,
  reasonLine: reasonLine.value,
  bufferLine: bufLine.value,
  previewBusy: previews.busy.value,
  previewReady: previews.ready.value,
  previewStatus: previews.status.value,
  open: settingsOpen.value,
  quality: quality.value,
  subDelayVisible: subDelayVisible.value,
  subDelayText: subDelayText.value,
  subIsVtt: subIsVtt.value,
  subIsAss: subIsAss.value,
  forceBurn: forceBurn.value,
  undoDisabled: undoDegradeDisabled.value,
  compatSub: compatSub.value,
  directFailUrl: directFailUrl.value,
  debugFailText: debugFailText.value,
  methodLine: methodLine.value,
  qualityLine: qualityLine.value,
  subStyle: subStyle.value,
}))
const settingsEvents = {
  'open-tracks': () => togglePlayerMenu('tracks'),
  'copy-debug': copyDebug,
  'preview-start': previews.start,
  'preview-cancel': previews.cancel,
  'toggle-settings': toggleSettings,
  'quality-change': onQualityChange,
  'shift-delay': shiftSubDelay,
  'update:sub-style': onSubStyleSet,
  'undo-degrade': undoDegrade,
  'compat-change': onCompatSet,
  'copy-direct': copyDirectLink,
}

// 选完即失焦：否则焦点停在下拉框/滑块，方向键会去改控件而不是 seek/音量
function blurPick(e) {
  try {
    const el = e && e.target
    if (el && el.blur) el.blur()
  } catch (err) { /* 忽略 */ }
}
function onQualityChange(v) {
  quality.value = v
  dropHint.value = false
  reload()
}
// 掉帧看门狗采样（每 2s 一拍，挂在 bufTimer 上）：原画直通持续丢帧 → 提示 + 手点降档。
// 触发条件见 dropGuard.js（30s 窗口 ≥5 帧、起播 15s 后、仅视频 copy 路径）。
function sampleDropGuard() {
  const v = videoEl.value
  if (dropHintFired || !v || !v.getVideoPlaybackQuality) return
  if (!isCopyVideoPath(method.value, srcHeight.value)) return
  const playing = !v.paused && !v.seeking && !v.ended && (v.readyState || 0) >= 2
  if (playing && !dropPlayStart) dropPlayStart = Date.now()
  let q = null
  try { q = v.getVideoPlaybackQuality() } catch (e) { return }
  const r = tickDropGuard(dropGuard,
    { dropped: q.droppedVideoFrames, total: q.totalVideoFrames },
    { now: Date.now(), playing, startedAt: dropPlayStart })
  if (r.fire) {
    dropHintFired = true
    dropHint.value = true
    dropDrops.value = r.drops
    logEvt('drops:detected', 'd30=' + r.drops + ' f30=' + r.frames)
  }
}
function switchTo1080() {
  clearDropCountdown()
  onQualityChange('1080p')
  posHint.value = '已按建议切换到 1080p 转码；如仍想原画，可在「设置」里切回'
}
// 音轨切换：fMP4 rendition 已在会话里 → 切 hls.audioTrack 即刻生效（视频不重编不重开）；
// 原生 Safari 用 video.audioTracks；会话尚未就绪时只改选择，等 MANIFEST_PARSED 应用；
// 都不支持（TS 回滚单轨产物）才回退重开会话。
function onAudioChange(v) {
  audioIdx.value = v
  logEvt('audio-change', 'ref=' + (Number(audioIdx.value) || 0) + ' ready=' + manifestReady)
  if (applyAudioTrack()) return
  if (applyNativeAudioTrack()) return
  if (isHls.value && outputPlan?.seg !== 'ts' && !manifestReady) return
  reload()
}
// 复制原文件直链（VLC/Kodi/电视播放器）：HDR/DV 等浏览器难处理的片源走这条路
async function copyDirectLink() {
  const url = directUrl.value
  if (!url) { posHint.value = '直链暂不可用，请稍后重试'; return }
  directFailUrl.value = ''
  const abs = new URL(url, location.origin).href
  if (await copyText(abs)) {
    posHint.value = '直链已复制：可在 VLC/Kodi/电视播放器里打开'
  } else {
    directFailUrl.value = abs
    posHint.value = p5Error.value ? '自动复制失败，请选择下方链接手动复制'
      : '自动复制失败（浏览器限制），已显示链接，点框后 Ctrl+C 手动复制'
  }
}
// Reuse the existing version planner only after a P5 error. Late results cannot
// change a replacement stream, closed modal, or a different failure generation.
watch(err, async message => {
  if (!message || !p5Playback.value || props.preview || !['movie', 'episode'].includes(props.kind)) return
  const gen = reloadGen
  try {
    const result = await api('/api/stream/versions', { method: 'POST',
      body: JSON.stringify({ movie_id: props.versionId, kind: props.kind, quality: 'auto', caps: activeCaps }) })
    if (disposed || pageLifecycle.isAway() || gen !== reloadGen || !err.value) return
    compatibleVersion.value = compatiblePlaybackVersion(result.versions, props.versionId)
  } catch { /* The direct link stays available when version discovery fails. */ }
})
function playCompatibleVersion() {
  const version = compatibleVersion.value
  if (!version) return
  const label = props.kind === 'episode' && version.display_title != null && version.show_title
    ? episodePlaybackLabel(version, version.show_title)
    : String(version.file_path || '').split('/').pop() || props.title
  pageLifecycle.leave()
  emit('version-change', { id: Number(version.version_id), kind: props.kind,
    label })
}
// 总时长统一用探测值：HLS 增长型清单里 v.duration 只是“已产出片段之和”（如 30s），
// 用它算剩余会一开播就误判“已看”、存档 duration 也会写坏导致详情页看不到续播。
function mediaDuration(v) {
  const real = Number(decidedDuration.value) || 0
  if (real > 0) return real
  return (v && Number.isFinite(v.duration) && v.duration > 0) ? v.duration : 0
}
// Serialize writes from this player. A paused/closed tab must leave another device's
// newer bookmark alone, even when the old position is sampled again on final exit.
let savePromise = Promise.resolve()
let queuedProgress = null
let latestProgress = null
let savedProgressMillis
let lastSaveAttempt = 0
// 取关闭/上报这一刻的存档内容（pos==null 表示无有效位置，不写）
function progressPayload(v) {
  if (timelineDetached.value || (!seekPending.value && ['native', 'mp4'].includes(engine)
      && detachedMediaTimeline(v) && !(v.currentTime > 0.05))) return null
  const pos = pickProgressPosition({
    seekPending: seekPending.value, seekPreview: seekPreview.value,
    absPos: absPos(), currentTime: v.currentTime
  })
  return pos == null ? null : { pos, dur: mediaDuration(v) }
}
async function postProgress(p) {
  if (props.preview || castHeld.value) return
  const millis = Math.round(p.pos * 1000)
  if (millis === savedProgressMillis) return
  // A failed response may still have committed. Permit a retry or an intentional
  // seek back to the position that preceded the uncertain write.
  savedProgressMillis = null
  try {
    await api(`/api/stream/progress?version_id=${props.versionId}${kindSuffix.value}`, {
      method: 'POST', body: JSON.stringify({ position: p.pos, duration: p.dur || 0 }),
      keepalive: true,   // 关页/刷新时也能把最后一次进度发出去（评审 B8/R14-D3）
      timeout: 15000     // 单行 UPSERT：慢/挂起时及时放弃，别拖住关播后的「上次看到」刷新
    })
    savedProgressMillis = millis
    lastSave = Date.now()
  } catch (e) { /* 进度上报失败不打扰播放 */ }
}
function queueProgress(p, final = false) {
  if (!p) return savePromise
  latestProgress = p
  if (!final && queuedProgress) {
    queuedProgress.payload = p
    return savePromise
  }
  // Keep only the latest unsent sample behind a slow write. A final snapshot
  // stays separate so it can retry an unacknowledged last pause or seek.
  const slot = { payload: p }
  queuedProgress = final ? null : slot
  savePromise = savePromise.then(() => {
    if (queuedProgress === slot) queuedProgress = null
    return postProgress(slot.payload)
  })
  return savePromise
}
function saveNow() {
  if (props.preview || castHeld.value || castPreparing.value || pageLifecycle.isAway() || playbackFinished) return savePromise
  lastSaveAttempt = Date.now()
  const v = videoEl.value
  return queueProgress(v ? progressPayload(v) : null)
}
// 关闭时保留这一刻的快照，排在旧请求之后，已有成功存档的同一位置不再重写。
// 幂等：父级关窗时先调一次、卸载钩子再调返回同一 Promise，不会双发。
let finalSavePromise = null
function saveFinal() {
  if (props.preview || castHeld.value) return Promise.resolve()
  if (finalSavePromise) return finalSavePromise
  const v = videoEl.value
  const p = v ? progressPayload(v) : null
  finalSavePromise = queueProgress(p || latestProgress, true)
  return finalSavePromise
}
function onTime() {
  if (castHeld.value || castPreparing.value || pageLifecycle.isAway() || playbackFinished) return
  if (timelineDetached.value) return
  const v = videoEl.value
  if (!seekPending.value && !seekDragging.value) seekPos.value = absPos()
  // 播放状态自愈：play/pause 事件若在监听绑定前/元素替换间隙丢失，timeupdate 低频校正
  if (v && isPlaying.value !== (!v.paused && !v.ended)) onPlayState()
  if (!props.preview && v && !doneWatched) {
    const dur = mediaDuration(v)
    const pos = absPos()
    // 短片也必须先看足比例；真正结束仍由 ended 事件处理连播。
    if (isPlaybackComplete(pos, dur)) {
      doneWatched = true
      emit('watched')
    }
  }
  if (!props.preview && Date.now() - Math.max(lastSave, lastSaveAttempt) > 10000) saveNow()   // 成功后 10s 间隔；失败也不密集重试
}
function onSeekInput(e) {
  clearTimeout(keyboardSeekTimer)
  keyboardSeekTarget = null
  // 拖动中：只更新本地预览值（进度条不被播放回调重置），不触发重开会话
  const t = Math.max(0, Math.floor(Number((e.target || {}).value) || 0))
  seekDragging.value = true
  seekPreview.value = t
}
function onSeekCommit(e) {
  // 松手才提交；优先复用当前会话，顺带失焦让方向键回到快捷键
  const raw = Number((e.target || {}).value)
  const t = seekDragging.value ? seekPreview.value
    : Math.max(0, Math.floor(Number.isFinite(raw) ? raw : seekPos.value))
  seekDragging.value = false
  blurPick(e)
  doSeek(t)
}
function doSeek(t) {
  if (castHeld.value) return
  clearTimeout(keyboardSeekTimer)
  keyboardSeekTarget = null
  clearTimeout(seekFallbackTimer)
  t = Math.max(0, Math.min(Math.max(0, decidedDuration.value - 0.25), Math.floor(Number(t) || 0)))
  if (t === Math.floor(absPos())) return
  clearResumeTimer()   // 用户已 seek：连倒计时一起清，防残留回调把画面拉回断点
  resumeOffer.value = ''
  seekPos.value = t
  seekPreview.value = t
  if (method.value === 'direct') {
    const v = videoEl.value
    if (v) {
      try {
        v.currentTime = t
        if (v.paused) queueProgress({ pos: t, dur: mediaDuration(v) })
      } catch (e) { /* 忽略 */ }
    }
    return
  }
  const localTime = reusableSeekTime(videoEl.value, t, mediaStart)
  if (!seekPending.value && localTime !== null) {
    const v = videoEl.value
    try {
      v.currentTime = localTime
      if (v.paused) queueProgress({ pos: t, dur: mediaDuration(v) })
      logEvt('seek:reuse', fmt(t))
      const gen = reloadGen
      seekFallbackTimer = setTimeout(() => {
        if (!disposed && gen === reloadGen && (v.seeking || Math.abs(absPos() - t) > 5) && v.readyState < 3) restartSeek(t)
      }, 8000)
      return
    } catch (e) { logEvt('seek:reuse-error', e.message) }
  }
  restartSeek(t)
}
function restartSeek(t) {
  const paused = !localPlaybackWanted(videoEl.value)
  resumePos = t
  seekPending.value = true
  seekPendingSince = Date.now()
  try { videoEl.value && videoEl.value.pause() } catch (err) { /* 忽略 */ }
  sessStatus.value = '正在转码…'
  reload({ paused })
}
async function onEnded() {
  if (castHeld.value || disposed || pageLifecycle.isAway() || playbackFinished) return
  if (engine === 'mp4') {
    if (booting.value) return
    if (timelineDetached.value || !mp4AtEnd(videoEl.value, mp4Duration)) return
    if (mp4AdvanceGen === reloadGen) return
    mp4AdvanceGen = reloadGen
    if (mp4End == null) {
      err.value = '无法确定兼容片段结束位置，请重新加载；不会将短片段标记为整部电影结束'
      return
    }
  }
  if (engine === 'mp4' && mp4End != null && mp4End < decidedDuration.value - 0.25) {
    const gen = reloadGen
    const end = mp4End
    booting.value = true
    const next = await mp4Queue.take(end, gen)
    if (disposed || gen !== reloadGen) return
    preparedMp4 = next
    resumePos = end
    reload()
    return
  }
  const saved = saveFinal()
  seekPos.value = Math.max(0, absPos())
  playbackFinished = true
  freezeFrame.value = captureFrame()
  stopPlayback()
  const endingGen = reloadGen
  if (props.preview) return
  await saved
  if (disposed || pageLifecycle.isAway() || !playbackFinished || endingGen !== reloadGen) return
  emit('watched')
  emit('ended')   // 剧集连播：父级据此切下一集（watched 可能在片尾前 5% 触发，不可用于连播）
}
function resumePlay() {
  // 起播时会话已按断点 start 开流（direct 靠 #t），这里只需消条；
  // direct 且浏览器没吃 #t（仍在片头附近）才补跳一次，点晚了也不把画面倒回断点。
  clearResumeTimer()
  resumeOffer.value = ''
  const v = videoEl.value
  if (v && method.value === 'direct' && lastStartAt > 0) {
    const cur = Number(v.currentTime) || 0
    if (cur < lastStartAt - 5) {
      try { v.currentTime = lastStartAt } catch (e) { /* 忽略 */ }
    }
  }
}
async function restartPlay() {
  clearResumeTimer()
  resumeOffer.value = ''
  resumePos = 0
  startFromZero = true
  startOffset.value = 0
  seekPos.value = 0
  if (!props.preview) {
    seekPreview.value = 0
    seekPending.value = true
    latestProgress = { pos: 0, dur: mediaDuration(videoEl.value) }
    queuedProgress = null
    savePromise = savePromise.then(async () => {
      savedProgressMillis = null
      try {
        await api(`/api/stream/progress?version_id=${props.versionId}${kindSuffix.value}`, { method: 'DELETE' })
        savedProgressMillis = 0
      } catch (e) { /* 下次保存时重试当前进度 */ }
    })
    await savePromise
  }
  reload()
}
function onVideoError() {
  if (castHeld.value || castPreparing.value) return
  noteMediaError()
  if (!err.value && !booting.value) err.value = '播放中断，请检查连接后重试'
}
function onPlayingHide(event) {
  if (disposed || castHeld.value || (event?.currentTarget && event.currentTarget !== videoEl.value)) return
  err.value = ''
  if (sessStatus.value.startsWith('检测到停滞')) sessStatus.value = ''
  needGesture.value = false
  seekPending.value = false
  seekPendingSince = 0
  seekDragging.value = false
  freezeFrame.value = ''
  booting.value = false
}
// 冻结当前帧（MSE 同源分片不污染画布，可安全 toDataURL）；无画面返回 ''
function captureFrame() {
  try {
    const v = videoEl.value
    if (!v || !v.videoWidth || v.readyState < 2) return ''
    const c = document.createElement('canvas')
    c.width = v.videoWidth
    c.height = v.videoHeight
    const ctx = c.getContext('2d')
    if (!ctx) return ''
    ctx.drawImage(v, 0, 0, c.width, c.height)
    return c.toDataURL('image/jpeg', 0.72)
  } catch (e) { return '' }
}
function onFullChange() {
  touchTaps.reset(); clearTimeout(surfaceClickTimer)
  closePlayerMenu({ restoreFocus: false })
  isFull.value = !!document.fullscreenElement
  // 进入全屏视为同意继续播放（用户 2026-09）：立即消条
  if (isFull.value && resumeOffer.value) resumePlay()
  showOverlay()
  if (!isFull.value) {
    unlockOrientation()
  }
}
// 键盘快捷键（输入框/下拉聚焦时不拦截）：
// 空格=播放/暂停；←/→ = ±10s；↑/↓ = 音量 ±5%；Esc：全屏时只退全屏，非全屏才关播放器
function notePointerDown(event) {
  if (event.target !== videoEl.value) { touchTaps.clear(); return }
  touchTaps.pointerDown(event)
  if (event.pointerType === 'touch') { touchInput.value = true; return }
  if (event.pointerType === 'mouse') touchInput.value = false
  overlayAtPointerDown = overlayVisible.value
  showOverlay()
}
function showOverlay() {
  if (disposed) return
  if (hideTimer) { clearTimeout(hideTimer); hideTimer = 0 }
  overlayHiddenByTouch.value = false
  mouseActive.value = true
  hideTimer = setTimeout(() => { mouseActive.value = false }, 3000)
}
function hideOverlay() {
  clearTimeout(hideTimer); hideTimer = 0
  mouseActive.value = false
  overlayHiddenByTouch.value = true
}
function seekBy(delta) {
  if (castHeld.value) return
  const cur = keyboardSeekTarget ?? (seekPending.value ? seekPreview.value : absPos())
  const dur = Number(decidedDuration.value) || 0
  let t = Math.floor(cur + delta)
  if (t < 0) t = 0
  if (dur > 0 && t > Math.floor(dur) - 1) t = Math.floor(dur) - 1
  if (t === Math.floor(cur)) return
  logEvt('kbd:seek', fmt(t))
  keyboardSeekTarget = t
  seekPreview.value = t
  seekDragging.value = true
  clearTimeout(keyboardSeekTimer)
  keyboardSeekTimer = setTimeout(() => { seekDragging.value = false; doSeek(t) }, 180)
}
function volumeBy(delta) {
  const v = videoEl.value
  if (!v || !volumeSupported.value) return
  const x = Math.max(0, Math.min(1, Number(v.volume ?? 1) + delta))
  v.volume = x
  v.muted = x <= 0
  volume.value = x
  muted.value = v.muted
  logEvt('kbd:vol', Math.round(x * 100) + '%')
}
function onKeydown(e) {
  if (!playerFocus.isTop() || casting.open.value) return
  const hidden = !overlayVisible.value
  showOverlay()
  // The focus trap may prevent Tab while every fullscreen control is inert.
  // Reveal first, then focus a visible control on the same key press.
  if (e.key === 'Tab' && hidden && isFull.value) {
    e.preventDefault()
    nextTick(() => {
      if (disposed || !isFull.value) return
      if (e.shiftKey) quickControlsRef.value?.focus('tracks')
      else settingsRef.value?.focus()
    })
    return
  }
  if (e.defaultPrevented) return
  const t = e.target || {}
  const tag = String(t.tagName || '').toLowerCase()
  const typing = tag === 'input' || tag === 'select' || tag === 'textarea' || t.isContentEditable
  if (e.key === 'Escape' && activePanel.value) {
    e.preventDefault()
    closePlayerMenu()
    return
  }
  // 设置里的下拉、折叠项与按钮保留原生键盘行为。
  if (e.key !== 'Escape' && t.closest?.('.pd-set, .quick-panel, .volume-panel')) return
  if (e.code === 'Space' && !typing && !['button', 'summary', 'a'].includes(tag)) {
    e.preventDefault()   // 直发也走自绘控件：空格统一播放/暂停
    showOverlay()
    togglePlay()
    return
  }
  if ((e.key === 'ArrowRight' || e.key === 'ArrowLeft') && !typing) {
    e.preventDefault()
    showOverlay()
    seekBy(e.key === 'ArrowRight' ? 10 : -10)
    return
  }
  if ((e.key === 'ArrowUp' || e.key === 'ArrowDown') && !typing) {
    e.preventDefault()
    showOverlay()
    volumeBy(e.key === 'ArrowUp' ? 0.05 : -0.05)
    return
  }
  if (e.key === 'Escape') {
    if (document.fullscreenElement) return // 浏览器先退全屏，再由用户决定是否关闭
    requestClose()
  }
}
function togglePlay() {
  if (castHeld.value) { openCasting(); return }
  const v = videoEl.value
  if (!v) return
  showOverlay()
  if (playbackFinished) { restartPlay(); return }
  pauseOnReady = false
  if (v.paused) { needGesture.value = false; wantPlaying = true; lastPlayAttempt = Date.now(); v.play().catch(() => { needGesture.value = true }) }
  else { wantPlaying = false; v.pause() }
}
function toggleMute() {
  const v = videoEl.value
  if (!v) return
  v.muted = !v.muted
  muted.value = v.muted
}
function setVolume(e) {
  const v = videoEl.value
  if (!v || !volumeSupported.value) return
  const x = Math.max(0, Math.min(1, Number(e) || 0))
  try {
    v.volume = x
    volume.value = v.volume
    v.muted = x <= 0
    muted.value = v.muted
  } catch { volumeSupported.value = false }
}
function toggleFull() {
  closePlayerMenu({ restoreFocus: false })
  const el = pvWrapEl.value
  try {
    if (document.fullscreenElement) {
      document.exitFullscreen().catch(() => {})
      unlockOrientation()
    } else if (el && el.requestFullscreen) {
      const done = el.requestFullscreen()
      const afterFull = () => {
        if (!document.fullscreenElement) return
        // 手机竖屏进全屏：能锁则转横屏，不支持锁（如 iOS）给一次弱提示
        const env = orientationEnv()
        if (landscapeLockWanted(env)) lockLandscape()
        else if (env.coarse && env.portrait) posHint.value = '旋转设备以横屏观看'
      }
      if (done && typeof done.then === 'function') done.then(afterFull).catch(() => {})
      else if (done === undefined) setTimeout(afterFull, 350)
    }
  } catch (e) { /* 忽略 */ }
}
function onPlayState() {
  const v = videoEl.value
  isPlaying.value = !!(v && !v.paused && !v.ended)
  if (isPlaying.value) booting.value = false   // direct 起播早于 bindVideo 时也要收浮层
  if (v) { muted.value = !!v.muted; volume.value = Number(v.volume ?? 1) }
  if (!booting.value) void heartbeat.send()
}
async function copyDebug() {
  debugFailText.value = ''
  const info = debugSnapshot()
  try {
    const v = videoEl.value
    if (v && v.getVideoPlaybackQuality) {
      const q = v.getVideoPlaybackQuality()
      info.dropped = q.droppedVideoFrames
      info.totalFrames = q.totalVideoFrames
      info.corruptedFrames = q.corruptedVideoFrames
    }
  } catch (e) { /* 忽略 */ }
  try {
    if (sessionId) {
      const d = await api(`/api/stream/sessions/${sessionId}/debug`)
      info.debug = { running: d.running, exit: d.exit_code, segs: d.segments,
        items: d.playlist_items, finished: d.finished, complete: !!d.complete,
        decoder: d.decoder, color_pipeline: d.color_pipeline, encoder: d.encoder,
        processing_speed: d.processing_speed, failure_code: d.failure_code,
        failure_reason: d.failure_reason, recommended_height: d.recommended_height }
    }
  } catch (e) { info.debugError = String(e.message || e) }
  const text = JSON.stringify(info)
  if (await copyText(text)) posHint.value = '诊断信息已复制，贴给开发者即可定位'
  else {
    debugFailText.value = text
    posHint.value = '复制受浏览器限制，请在“更多选项”长按诊断信息手动复制'
  }
}
onMounted(() => {
  // Bind exit and media events before casting/progress/session requests can suspend.
  pageLifecycle.bind(window)
  touchInput.value = !!window.matchMedia?.('(pointer: coarse)').matches
  observePlayerSize()
  bindVideo(videoEl.value)
  document.addEventListener('fullscreenchange', onFullChange)
  document.addEventListener('click', onDocClick)
  window.addEventListener('keydown', onKeydown)
  try {
    // 调试口收进命名空间（评审 B8/R14-D4）；__jzPlayerDebug 保留兼容
    window.__jzPlayer = { snapshot: () => debugSnapshot(), hls: () => hls,
                          ass: () => assInstance(), pgs: () => pgsInstance() }
    window.__jzPlayerDebug = () => debugSnapshot()
  } catch (e) { /* 忽略 */ }
  bufTimer = setInterval(() => {
    try {
      if (pageLifecycle.isAway() || playbackFinished) return
      const v = videoEl.value
      if (engine === 'mp4' && v?.ended && !booting.value) onEnded()
      const offset = method.value === 'direct' ? 0 : startOffset.value
      bufferedSections.value = bufferedRanges().map(([start, end]) => [start + offset, end + offset])
      if (v && v.buffered && v.buffered.length && Number.isFinite(v.currentTime)) {
        bufSecs.value = Math.max(0, v.buffered.end(v.buffered.length - 1) - v.currentTime)
      } else {
        bufSecs.value = 0
      }
      // 媒体级错误（v.error 有时不触发 error 事件）：元素已中毒，直通元素级恢复
      if (noteMediaError() && isHls.value && !booting.value && Date.now() - lastRecoverAt > 8000 && recoverCount < 3) {
        recoverStream(true)
      }
      watchStall()
      sampleDropGuard()
    } catch (e) { bufSecs.value = 0 }
  }, 2000)
  void initializePlayback()
})
async function initializePlayback() {
  const initialGen = reloadGen
  if (canCast.value) await casting.restore()
  if (disposed || pageLifecycle.isAway() || initialGen !== reloadGen) return
  if (!props.preview && !castHeld.value) {
    try {
      const p = await api(`/api/stream/progress?version_id=${props.versionId}${kindSuffix.value}`)
      if (disposed || pageLifecycle.isAway() || initialGen !== reloadGen) return
      const pos = Number(p.position) || 0
      let dur = Number(p.duration) || 0
      // 旧版本用 HLS 增长清单时长（如 30s）写坏过存档：dur < pos 视为不可信，按未看完处理
      if (dur > 0 && dur < pos) dur = 0
      if (pos > 15 && !isPlaybackComplete(pos, dur)) {
        resumePos = pos
        resumeOffer.value = p.position_text || fmt(pos)
        // 弹窗打开即计时：10s 内未点任一按钮 = 同意续播，自动消条（direct 缺 #t 会在到点时补跳）
        clearResumeTimer()
        resumeTimer = setTimeout(() => { resumeTimer = 0; resumePlay() }, 10000)
      }
    } catch (e) { /* 无断点直接播 */ }
  }
  if (disposed || pageLifecycle.isAway() || initialGen !== reloadGen) return
  await reload()
}
function watchStall() {
  if (p5Failed.value || castHeld.value || castPreparing.value || booting.value || compatPending || playbackFinished || pageLifecycle.isAway()) return
  if (timelineDetached.value || document.visibilityState === 'hidden') return
  // 每 2s 一拍。判定条件（不再看缓冲量——缓冲充足也可能楔死）：
  // HLS 会话存活、非 seek 切换中、元素声称在播(!paused && !ended)、有数据(readyState>=2)、
  // currentTime 连续 3 拍(约6s)不动 → 判定卡死。seeking 恒 true 约 10s、媒体错误同样自救。
  try {
    const v = videoEl.value
    if ((!isHls.value && !['mp4', 'direct'].includes(engine))
        || (engine !== 'direct' && (!sessionId || !lastPlaylistUrl))) { stallTicks = 0; return }
    if (seekPending.value) {
      if (!seekPendingSince) seekPendingSince = Date.now()
      if (Date.now() - seekPendingSince > 30000) {
        logEvt('watchdog', 'seekPending 超时放行')
        seekPending.value = false
        seekPendingSince = 0
      } else {
        return // seek 重开进行中，不跟它抢
      }
    }
    if (!v || v.ended) { stallTicks = 0; lastTickPos = -1 }
    else if (v.paused) {
      stallTicks = 0; lastTickPos = -1
      if (v.error) {
        // 元素级致命错误：重试播放永远无效，直接元素级恢复
        if (Date.now() - lastRecoverAt > 8000 && recoverCount < 3) {
          logEvt('watchdog', 'media-error 元素级恢复')
          recoverStream(true)
        }
      } else if (wantPlaying && (v.readyState || 0) >= 2 && Date.now() - lastPlayAttempt > 5000) {
        logEvt('watchdog', 'paused-but-wanted 重试播放')
        tryPlay()
      }
    }
    else if ((v.readyState || 0) >= 2) {
      const cur = Number(v.currentTime) || 0
      const moved = lastTickPos >= 0 && Math.abs(cur - lastTickPos) > 0.05
      lastTickPos = cur
      if (moved) { stallTicks = 0 }
      else {
        stallTicks += 1
        if (stallTicks >= 3) {
          stallTicks = 0
          if (['native', 'mp4', 'direct'].includes(engine) && detachedMediaTimeline(v)) handleDetachedTimeline()
          else recoverStream()
        }
      }
    } else {
      stallTicks = 0 // 没数据（readyState<2）是真缺片，等分片而非自救
    }
    // seeking 恒定 true 超过约 10s（定位永远完不成）同样自救
    try {
      const vk = videoEl.value
      if (vk && vk.seeking && !vk.paused) {
        seekStuckTicks += 1
        if (seekStuckTicks >= 5) { seekStuckTicks = 0; recoverStream() }
      } else {
        seekStuckTicks = 0
      }
    } catch (e) { /* 忽略 */ }
  } catch (e) { /* 看门狗自身永不抛错 */ }
}
const _evtHandlers = {
  loadedmetadata: () => { restorePlaybackRate(); if (engine === 'direct') applyNativeAudioTrack() },
  ratechange: syncPlaybackRate,
  waiting: () => logEvt('video:waiting', 't=' + fmtT(videoEl.value)),
  stalled: () => logEvt('video:stalled', 't=' + fmtT(videoEl.value)),
  seeking: () => logEvt('video:seeking', 'to=' + fmtT(videoEl.value)),
  seeked: () => { clearTimeout(seekFallbackTimer); logEvt('video:seeked', 't=' + fmtT(videoEl.value)) },
  emptied: () => logEvt('video:emptied', ''),
  suspend: () => logEvt('video:suspend', ''),
  abort: () => logEvt('video:abort', ''),
  canplay: () => logEvt('video:canplay', ''),
}
function bindVideo(v) {
  volumeSupported.value = supportsMediaVolume(v)
  if (!v) return
  if (volumeSupported.value) {
    try { v.volume = volume.value } catch { volumeSupported.value = false }
  }
  v.muted = muted.value
  restorePlaybackRate()
  v.addEventListener('timeupdate', onTime)
  attachSubtitleVideo(v)
  v.addEventListener('pause', saveNow)
  v.addEventListener('pause', onPlayState)
  v.addEventListener('ended', onEnded)
  v.addEventListener('playing', onPlayingHide)
  v.addEventListener('play', onPlayState)
  for (const [ev, h] of Object.entries(_evtHandlers)) v.addEventListener(ev, h)
  muted.value = !!v.muted
  volume.value = Number(v.volume ?? 1)
  // 起播竞态：reload 里的 tryPlay/autoplay 的 play 事件可能早于本函数绑定监听，
  // 绑定后立即同步一次，否则播放中按钮仍显示 ▶（用户反馈：播放/暂停图标一样）
  onPlayState()
}
function unbindVideo(v) {
  if (!v) return
  v.removeEventListener('timeupdate', onTime)
  detachSubtitleVideo(v)
  v.removeEventListener('pause', saveNow)
  v.removeEventListener('pause', onPlayState)
  v.removeEventListener('ended', onEnded)
  v.removeEventListener('playing', onPlayingHide)
  v.removeEventListener('play', onPlayState)
  for (const [ev, h] of Object.entries(_evtHandlers)) v.removeEventListener(ev, h)
}
function fmtT(v) {
  try { return (Number(v.currentTime) || 0).toFixed(1) } catch (e) { return '?' }
}
function bufferedRanges() {
  try {
    const v = videoEl.value
    const out = []
    if (v && v.buffered) {
      for (let i = 0; i < v.buffered.length; i++) {
        out.push([Math.round(v.buffered.start(i) * 10) / 10, Math.round(v.buffered.end(i) * 10) / 10])
      }
    }
    return out
  } catch (e) { return [] }
}
function debugSnapshot() {
  const v = videoEl.value
  const info = {
    version: props.versionId, method: method.value, session: sessionId,
    pos: Math.floor(absPos()), buffered: Math.floor(bufSecs.value),
    hlsError: lastHlsError.value || '', quality: quality.value,
    recoverCount, engine, playing: isPlaying.value,
    dovi: { downgraded: p5Downgraded, failure_code: p5FailureCode },
    freeze: !!freezeFrame.value, seekPending: seekPending.value,
    browser: navigator.userAgent, caps: activeCaps, error: err.value,
    output: outputPlan,
    media: sourceMedia && { container: sourceMedia.container, vcodec: sourceMedia.vcodec,
      bit_depth: sourceMedia.bit_depth, width: sourceMedia.width, height: sourceMedia.height,
      audio: (sourceMedia.audio || []).map(a => ({ codec: a.codec, channels: a.channels })) },
    timelineDetached: timelineDetached.value, mp4End, mp4Duration, mp4Prefetch: mp4Queue.debug(),
    mp4Source: videoEl.value?.currentSrc?.startsWith('blob:') ? 'blob' : 'http',
    mp4BlobCount: mp4BlobUrls.size,
  }
  try {
    if (v) {
      info.el = { ready: v.readyState, net: v.networkState, paused: v.paused,
        duration: Number.isFinite(v.duration) ? v.duration : String(v.duration),
        rate: v.playbackRate,
        seeking: v.seeking, ended: v.ended, ct: Math.round((Number(v.currentTime) || 0) * 10) / 10,
        err: (v.error && (v.error.code + ':' + (v.error.message || ''))) || '' }
      info.ranges = bufferedRanges()
    }
  } catch (e) { /* 忽略 */ }
  try {
    if (hls) {
      let lat = null, edge = null
      try { lat = hls.latency } catch (e) { /* 忽略 */ }
      try { edge = hls.liveSyncPosition } catch (e) { /* 忽略 */ }
      info.hls = { latency: lat, liveEdge: edge }
      try {
        const ats = hls.audioTracks || []
        info.hls.audio = {
          tracks: ats.map(t => `${t.name || ''}|${t.lang || ''}|${t.default ? 'D' : ''}`),
          current: hls.audioTrack,
        }
      } catch (e) { /* 忽略 */ }
      const lv = (((hls.levels || [])[hls.currentLevel] || {}).details) || null
      if (lv) {
        info.hls.level = { live: !!lv.live, frags: (lv.fragments || []).length,
          total: Math.round(lv.totalduration || 0), target: lv.targetduration,
          endSN: lv.endSN ?? null }
      }
    }
  } catch (e) { /* 忽略 */ }
  Object.assign(info, subtitleDebugInfo())
  info.drops = { hint: dropHint.value, fired: dropHintFired,
    win: { at: dropGuard.at, dropped: dropGuard.dropped, total: dropGuard.total } }
  info.events = evtLog.slice(-25)
  return info
}
async function recoverStream(forceElement = false) {
  // 同会话自救（不杀转码进程，分片继续产）：
  // 常规：重建 hls 实例；媒体级致命错误(forceElement)或第 3 次：连 <video> 元素一起换新。
  if (p5Failed.value || disposed || castHeld.value || playbackFinished || pageLifecycle.isAway()) return
  if (engine === 'mp4') {
    err.value = '兼容播放停滞，请重新加载或切换 720p'
    return
  }
  const gen = reloadGen
  if (recoverCount >= 3) {
    err.value = '多次自动恢复失败，请关闭重进或切 720p'
    return
  }
  if (!lastPlaylistUrl) {
    err.value = '无法自动恢复（缺少播放地址），请关闭重进'
    return
  }
  recoverCount += 1
  lastRecoverAt = Date.now()
  const target = Math.max(0, absPos() - startOffset.value)
  const useElement = forceElement || recoverCount >= 3
  logEvt('recover', 'attempt=' + recoverCount + ' element=' + useElement + ' target=' + target.toFixed(1))
  console.warn('[play-recover] attempt', recoverCount, 'element=', useElement)
  sessStatus.value = '检测到停滞，正在恢复（第' + recoverCount + '次）…'
  try {
    if (useElement) {
      // 元素级楔死/媒体解析错误：换全新 video 节点再挂 hls
      const old = videoEl.value
      try { unbindVideo(old) } catch (e) { /* 忽略 */ }
      destroyHls()
      try { if (old) { old.pause() } } catch (e) { /* 忽略 */ }
      videoKey.value += 1
      mediaErrLogged = ''
      await nextTick()
      const nv = videoEl.value
      if (disposed || gen !== reloadGen || !nv) return
      bindVideo(nv)
      // 换过 <video> 元素：JASSUB/libpgs 的 canvas 挂在旧元素后面，必须重建
      destroyAss()
      destroyPgs()
      if (canUseNativeHls()) mountNativeHls(nv, lastPlaylistUrl, Math.max(0, target - 0.5), gen)
      else await mountHls(nv, lastPlaylistUrl, Math.max(0, target - 0.5), { gen })
      if (disposed || gen !== reloadGen) return
      applySubs(true)
      return
    }
    destroyHls()
    const v = videoEl.value
    if (!v) return
    if (canUseNativeHls()) mountNativeHls(v, lastPlaylistUrl, Math.max(0, target - 0.5), gen)
    else await mountHls(v, lastPlaylistUrl, Math.max(0, target - 0.5), { gen })
  } catch (e) { /* 恢复失败等下次节拍或转 err */ }
}
function stopPlayback() {
  seekPos.value = Math.max(0, absPos())
  reloadGen++
  touchTaps.reset(); clearTimeout(surfaceClickTimer)
  bootCtrl?.abort()
  bootCtrl = null
  wantPlaying = false
  clearTimeout(seekFallbackTimer)
  clearTimeout(keyboardSeekTimer)
  clearResumeTimer()
  const closing = [closeSession()]
  mp4Queue.clear()
  for (const sid of heldMp4Sessions) closing.push(releaseSession(sid))
  heldMp4Sessions.clear()
  if (preparedMp4?.session_id) closing.push(releaseSession(preparedMp4.session_id))
  preparedMp4 = null
  destroyHls()
  const v = videoEl.value
  if (v) {
    try { v.pause() } catch (e) { /* 忽略 */ }
    try { v.removeAttribute('src'); v.load() } catch (e) { /* 忽略 */ }
  }
  isPlaying.value = false
  for (const url of mp4BlobUrls.values()) URL.revokeObjectURL(url)
  mp4BlobUrls.clear()
  return Promise.allSettled(closing)
}
const pageLifecycle = createPlaybackPageLifecycle({
  capture: () => ({ position: Math.max(0, absPos() || seekPos.value || resumePos),
    paused: !wantPlaying || !!videoEl.value?.paused }),
  save: () => saveFinal(),
  stop: stopPlayback,
  restore: async snapshot => {
    if (disposed || castHeld.value) return
    castHandoff = null
    castPreparing.value = false
    clearResumeTimer()
    resumeOffer.value = ''
    finalSavePromise = null
    resumePos = snapshot.position
    seekPos.value = snapshot.position
    startFromZero = snapshot.position === 0
    await reload({ paused: snapshot.paused })
  },
})
function requestClose() {
  pageLifecycle.leave()
  emit('close')
}
const unregisterViewingCleanup = registerViewingPlaybackCleanup(async () => {
  const finalProgress = pageLifecycle.leave()
  const stoppedCast = casting.active.value ? casting.control('stop') : Promise.resolve()
  await Promise.allSettled([finalProgress, stoppedCast])
  emit('close')
})
onBeforeUnmount(() => {
  unregisterViewingCleanup()
  pageLifecycle.leave()
  pageLifecycle.unbind()
  playerResizeObserver?.disconnect()
  clearTimeout(surfaceClickTimer)
  clearTimeout(toastTimer)
  clearTimeout(keyboardSeekTimer)
  clearTimeout(seekFallbackTimer)
  // Vue 在 unmount 阶段先 setRef(null) 再跑 onUnmounted：videoEl 在 onUnmounted 已为 null，
  // 最终进度必须在这里上报（用户 2026-09：拖进度后关闭，重开回到旧断点）。
  // 走 closeStream 关闭时父级已先调过 saveFinal（同一 Promise）；这里覆盖路由切换等直接卸载。
  saveFinal()
  const v = videoEl.value
  if (v) {
    // 显式停掉媒体元素：节点被移出文档后浏览器不显示画面但会继续放音频（HTML 规范），
    // 晚到的 hls 挂载正是“关窗后海报墙出声”的入口，这里先断源再让 destroyHls 收尾。
    try { v.pause() } catch (e) { /* 忽略 */ }
    try { v.removeAttribute('src') } catch (e) { /* 忽略 */ }
    try { v.load() } catch (e) { /* 忽略 */ }
  }
  for (const url of mp4BlobUrls.values()) URL.revokeObjectURL(url)
  mp4BlobUrls.clear()
  try { unbindVideo(videoEl.value) } catch (e) { /* 忽略 */ }
})
onUnmounted(() => {
  // 先作废在飞 reload：晚到的 decide/sessions 响应不得再 startPing/挂 hls（音频泄漏根因）
  disposed = true
  casting.dispose()
  reloadGen += 1
  wantPlaying = false
  if (bootCtrl) { try { bootCtrl.abort() } catch (e) { /* 忽略 */ } bootCtrl = null }
  closeSession()
  document.removeEventListener('fullscreenchange', onFullChange)
  document.removeEventListener('click', onDocClick)
  window.removeEventListener('keydown', onKeydown)
  if (hideTimer) clearTimeout(hideTimer)
  if (bufTimer) clearInterval(bufTimer)
  if (saveTimer) clearTimeout(saveTimer)
  clearDropCountdown()
  clearResumeTimer()
  destroyHls()
  dispose()
})
// 父级关窗时先取最终存档 Promise：落库后再刷新详情页「上次看到」（卸载后 emit 会被 Vue 丢弃）
defineExpose({ saveFinal })
</script>
<style scoped>
.player-mask { background: rgba(5,5,8,.86); backdrop-filter: blur(12px); padding: 16px; box-sizing: border-box; }
.player-dlg {
  --player-accent: var(--jz-accent, #e50914);
  color: var(--jz-text); background: var(--jz-bg); border: 1px solid #ffffff15; border-radius: var(--jz-radius-dialog);
  width: min(1120px, 94vw); max-height: 94vh; max-height: 94dvh; overflow: auto;
  box-shadow: 0 24px 100px #0009; box-sizing: border-box;
}
.pd-head { display: flex; gap: 16px; align-items: center; padding: 16px 20px; }
.pd-heading { flex: 1; min-width: 0; }
.pd-eyebrow { display: block; font-size: .625rem; letter-spacing: .12em; color: var(--jz-text-faint); line-height: 1.4; margin-bottom: 4px; }
.pd-head h3 { margin: 0; font-size: 1rem; font-weight: 500; line-height: 1.5; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.quality-badge { padding: 3px 7px; border: 1px solid #ffffff25; border-radius: 5px; font-size: .625rem; font-weight: 600; color: var(--jz-text-dim); }
.pd-close { color: var(--jz-text-dim); }
.pv-wrap { position: relative; background: #000; overflow: hidden; width: 100%; }
.pv-wrap.has-bar { --pvb: 88px; }
.pv-wrap.hide-cursor { cursor: none; }
.player-video, .freeze-frame { position: absolute; top: 0; left: 0; width: 100%; height: calc(100% - var(--pvb)); object-fit: contain; background: #000; display: block; }
.player-video { touch-action: manipulation; }
.freeze-frame { pointer-events: none; }
.stage-state { position: absolute; inset: 0 0 var(--pvb); display: flex; flex-direction: column; gap: 12px;
  align-items: center; justify-content: center; background: #0005; font-size: .8125rem; z-index: 4; }
.stage-state strong { font-weight: 500; font-size: .9375rem; }
.stage-state > span { color: var(--jz-text-dim); font-size: .75rem; }
.cast-stage { inset: 0; text-align: center; padding: 16px; box-sizing: border-box; }
.cast-stage > strong, .cast-stage > span { max-width: 100%; overflow-wrap: anywhere; }
.seek-ov { background: #08080b99; }
.center-state { pointer-events: none; background: transparent; }
.pause-state { background: linear-gradient(transparent, #0003); }
.center-play { position: absolute; left: 50%; top: var(--pause-center); transform: translate(-50%, -50%);
  pointer-events: auto; display: grid; place-items: center; width: var(--pause-size); height: var(--pause-size); padding: 0;
  border: 1px solid #ffffff40; border-radius: 50%; color: var(--jz-on-accent); background: #16161a99; backdrop-filter: blur(8px);
  box-shadow: 0 4px 28px #0005; touch-action: manipulation; transition: background .2s; }
.center-play:hover { background: #ffffff30; }
.pause-hint { position: absolute; top: calc(var(--pause-center) + var(--pause-size) / 2 + 6px);
  left: 8px; right: 8px; text-align: center; }
.pv-ctl { position: absolute; left: 0; right: 0; bottom: 0; height: 88px; padding: 4px 20px 12px;
  display: flex; flex-direction: column; box-sizing: border-box; background: var(--jz-bg); z-index: 6; }
.ctl-row { display: flex; align-items: center; justify-content: space-between; gap: 16px; min-height: 44px; }
.ctl-row .player-icon-btn { width: 44px; height: 44px; }
.ctl-group { display: flex; align-items: center; gap: 4px; min-width: 0; }
.ctl-options { flex: none; gap: 6px; }
.ctl-time { display: flex; gap: 8px; margin-left: 12px; font-size: .75rem; font-variant-numeric: tabular-nums; white-space: nowrap; color: var(--jz-text-faint); }
.ctl-time > span:first-child { color: var(--jz-text); }
.time-divider { color: #626267; }
.pv-top-scrim { position: absolute; inset: 0 0 auto; height: min(116px, calc(100% - var(--pvb)));
  z-index: 5; pointer-events: none; opacity: 0; transition: opacity .2s;
  background: linear-gradient(to bottom, #0009 0%, rgba(0, 0, 0, .46) 52%, rgba(0, 0, 0, .24) 78%, transparent 100%); }
.pv-top-scrim.show { opacity: 1; }
.player-corner-controls { position: absolute; inset: 12px 12px auto; display: flex; justify-content: flex-end; gap: 8px;
  z-index: 8; opacity: 0; visibility: hidden; pointer-events: none; transition: opacity .2s, visibility 0s .2s; }
.player-corner-controls > * { pointer-events: none; }
.player-corner-controls.show { opacity: 1; visibility: visible; transition-delay: 0s; }
.player-corner-controls.show > * { pointer-events: auto; }
.player-corner-controls :deep(.player-corner-btn) { position: relative; width: 44px; height: 44px; border: 0;
  color: var(--jz-on-accent); background: transparent; border-radius: var(--jz-radius-m); }
.player-corner-controls :deep(.player-corner-btn svg) { filter: drop-shadow(0 1px 2px #0009); }
.player-corner-controls :deep(.player-corner-btn:is(:hover, :focus-visible, :active)),
.player-corner-controls :deep(.settings-trigger.on) { background: rgba(0, 0, 0, .22); }
.player-corner-btn.connected::after { content: ''; position: absolute; top: 6px; right: 6px; width: 6px; height: 6px;
  border-radius: 50%; background: var(--player-accent); }
.pv-top { display: none; }
.pv-heading { flex: 1; min-width: 0; }
.pv-title { display: block; font-size: 1rem; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.resume-bar { position: absolute; left: 20px; bottom: calc(var(--pvb) + 18px); z-index: 5; display: flex; align-items: center; flex-wrap: wrap;
  gap: 8px; max-width: calc(100% - 40px); box-sizing: border-box; padding: 10px 12px; border: 1px solid #ffffff20; border-radius: 10px;
  background: #1c1c20ee; box-shadow: 0 6px 20px #0004; font-size: .75rem; color: var(--jz-text-dim); }
.resume-bar > span { margin-right: 8px; }
.resume-bar strong { color: var(--jz-on-accent); font-weight: 500; font-variant-numeric: tabular-nums; }
.player-toast { position: absolute; left: 50%; bottom: calc(var(--pvb) + 20px); transform: translateX(-50%); z-index: 7;
  width: max-content; max-width: calc(100% - 40px); padding: 9px 14px; border: 1px solid #ffffff18; border-radius: 9px;
  color: var(--jz-text); background: #202024ed; font-size: .75rem; line-height: 1.6; box-sizing: border-box; overflow-wrap: anywhere; pointer-events: none; }
.status-card { display: flex; flex-direction: column; align-items: center; gap: 12px; width: min(380px, calc(100% - 40px));
  max-height: calc(100% - 24px); overflow: auto; box-sizing: border-box; padding: 24px; border: 1px solid #ffffff20;
  border-radius: var(--jz-radius-dialog); background: #1c1c20f2; text-align: center; box-shadow: 0 12px 40px #0006; }
.status-card strong, .status-card > .player-action, .prompt-actions { flex-shrink: 0; }
.status-card strong { font-size: 1rem; font-weight: 500; }
.status-card p { min-height: 0; overflow: auto; margin: 0; color: var(--jz-text-dim); font-size: .8125rem; line-height: 1.7; overflow-wrap: anywhere; }
.drop-prompt { position: absolute; left: 50%; top: calc((100% - var(--pvb)) / 2); transform: translate(-50%, -50%); z-index: 8; }
.prompt-actions { display: flex; align-items: center; justify-content: center; flex-wrap: wrap; gap: 8px; }
.error-copy-url { width: 100%; min-width: 0; min-height: var(--jz-control-current); box-sizing: border-box; color: var(--jz-text);
  background: var(--jz-surface-2); border: 1px solid var(--jz-border-strong); border-radius: var(--jz-radius-s);
  padding: 8px; font: inherit; font-size: .75rem; }
/* An unavailable P5 stream needs room for recovery, independent of its aspect ratio. */
.pv-wrap.p5-error { min-height: min(680px, calc(94dvh - 80px)); box-sizing: border-box; }
.p5-error-stage { inset: 72px 0 calc(var(--pvb) + 16px); }
.p5-error-card { max-height: 100%; }
.p5-error-card > * { flex-shrink: 0; }
.p5-error-card p { overflow: visible; }
.p5-error-card .error-feedback { font-size: .75rem; }
.pv-wrap.p5-error:fullscreen { min-height: 0; height: 100dvh; }
.pv-wrap.p5-error:fullscreen .p5-error-stage { bottom: 144px; }
.drop-count { margin-left: 4px; color: var(--jz-text-faint); font-variant-numeric: tabular-nums; }
/* 窗口态为字幕保留画面区；全屏控件悬浮，视频铺满容器。 */
.pv-wrap:fullscreen { padding-top: 0 !important; width: 100vw; height: 100vh; --pvb: 0px; }
.pv-wrap:fullscreen .pv-ctl { height: 112px; padding: 24px 32px 16px; background: linear-gradient(transparent, #000c);
  opacity: 0; pointer-events: none; transition: opacity .2s; }
.pv-wrap:fullscreen .pv-ctl.show { opacity: 1; pointer-events: auto; }
.pv-wrap:fullscreen .pv-top { display: flex; gap: 20px; align-items: center; position: absolute; inset: 0 0 auto;
  padding: 16px 224px 36px 20px; opacity: 0; pointer-events: none; transition: opacity .2s; z-index: 6; }
.pv-wrap:fullscreen .pv-top.show { opacity: 1; }
.pv-wrap:fullscreen .resume-bar, .pv-wrap:fullscreen .player-toast { bottom: 118px; }
@media (max-width: 700px) {
  .player-mask { padding: 10px; }
  .player-dlg { width: 100%; border-radius: 12px; }
  .pd-head { padding: 12px 14px; gap: 10px; }
  .pd-head h3 { font-size: .875rem; }
  .ctl-time { margin-left: 6px; gap: 5px; font-size: .6875rem; }
  .pv-ctl { padding-left: 12px; padding-right: 12px; }
  .ctl-row { gap: 4px; }
  .ctl-group, .ctl-options { gap: 2px; }
  .resume-bar { left: 12px; max-width: calc(100% - 24px); gap: 6px; padding: 8px; }
  .status-card { padding: 14px; gap: 8px; }
  .status-card > svg { display: none; }
  .pv-wrap:fullscreen .pv-ctl { padding-left: 16px; padding-right: 16px; }
  .pv-wrap:fullscreen .pv-top { padding: 16px 224px 30px 20px; }
}
/* Six 44px controls fit at 320px. Time owns a separate line; utilities live on the picture. */
@media (max-width: 600px) {
  .pv-wrap.has-bar:not(:fullscreen) { --pvb: 104px; }
  .pv-ctl { height: 104px; padding: 4px 8px 12px; }
  .ctl-row { position: relative; padding-top: 16px; min-height: 44px; }
  .ctl-time { position: absolute; top: 0; left: 0; margin: 0; font-size: .6875rem; }
  .quality-badge { display: none; }
  .pv-wrap:fullscreen .pv-ctl { height: 128px; padding-left: 8px; padding-right: 8px; }
}

@media (prefers-reduced-motion: reduce) {
  .center-play, .player-corner-controls, .pv-top-scrim, .pv-wrap:fullscreen .pv-ctl, .pv-wrap:fullscreen .pv-top { transition: none; }
}
</style>
