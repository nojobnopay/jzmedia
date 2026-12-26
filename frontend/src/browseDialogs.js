import { computed, defineAsyncComponent, h } from 'vue'

let readyPlayer
export async function loadPlayer() {
  const module = await import('./components/PlayerModal.vue')
  readyPlayer = module.default
  return module
}
export function loadUpload() { return import('./components/UploadDialog.vue') }

// 只预取播放器模块，不创建播放会话。点击时复用浏览器缓存，失败由弹窗处理。
export function preloadPlayer() {
  if (!readyPlayer) void loadPlayer().catch(() => {})
}

// 加载中和失败时也允许关闭。加载完成后 ref 直接指向实际播放器，保留 saveFinal。
export function lazyDialog(loader, Dialog, title, onClose, playing) {
  const status = (text, role) => ({
    // 异步组件会把播放器的事件也传给加载占位。取消加载时只关闭占位，避免触发存档和列表刷新。
    inheritAttrs: false,
    setup: () => () => h(Dialog, { title, size: 'small', onClose }, () => h('p', { role }, text)),
  })
  const deferred = defineAsyncComponent({
    loader,
    loadingComponent: status('正在加载…', 'status'),
    errorComponent: status('加载失败，请检查连接后刷新页面重试。', 'alert'),
  })
  // 播放前已经预取完成时直接挂载，避免先渲染一轮空弹窗。
  // 仅在播放目标改变时重新选择组件，迟到的预取不会把当前播放器挂载两次。
  return playing ? computed(() => (playing.value && readyPlayer) || deferred) : deferred
}
