import { api } from './api.js'
import { episodePlaybackLabel } from './episodeTitles.js'
import { viewing } from './viewing.js'
import { onScopeDispose, ref, watch } from 'vue'

const autoplayKey = () => `jzmedia.local.autoplay.${viewing.mode}`
function loadAutoplay() {
  try { return globalThis.localStorage?.getItem(autoplayKey()) !== 'false' }
  catch { return true }
}

// All TV playback entry points use the same server-side version/range ordering.
export async function followingPlayback(current, showTitle, request = api, onMissing) {
  if (!current || current.kind && current.kind !== 'episode') return null
  const { next } = await request(`/api/tv/episodes/${current.id}/next`)
  if (!next) return null
  if (next.exists === false || Number(next.missing) === 1) {
    onMissing?.(episodePlaybackLabel(next, showTitle))
    return null
  }
  return { kind: 'episode', id: next.id,
    label: episodePlaybackLabel(next, showTitle) }
}

export function useEpisodeAutoplay(playing, context, request = api) {
  const notice = ref('')
  const autoplay = ref(loadAutoplay())
  let generation = 0
  let advancing = false
  watch([playing, context, () => viewing.revision, () => viewing.mode], () => {
    generation++
    advancing = false
    notice.value = ''
  }, { flush: 'sync' })
  watch(() => viewing.mode, () => { autoplay.value = loadAutoplay() }, { flush: 'sync' })
  onScopeDispose(() => { generation++ })
  function setAutoplay(enabled) {
    autoplay.value = enabled
    try { globalThis.localStorage?.setItem(autoplayKey(), String(enabled)) }
    catch { /* 禁用浏览器存储时，本页的选择仍然生效。 */ }
    if (!enabled && advancing) playing.value = null
  }
  async function onEnded(showTitle) {
    const current = playing.value
    if (advancing || !current || current.kind && current.kind !== 'episode') return
    if (!autoplay.value) {
      playing.value = null
      return
    }
    advancing = true
    const turn = ++generation
    let missing = ''
    try {
      const next = await followingPlayback(current, showTitle, request, label => { missing = label })
      if (turn !== generation) return
      playing.value = next
      if (missing) notice.value = `下一集文件缺失，已停止连播（${missing}）。`
    } catch (error) {
      if (turn !== generation) return
      playing.value = null
      notice.value = '自动连播失败：' + error.message
    }
  }
  return { onEnded, notice, autoplay, setAutoplay }
}
