<template>
  <a class="skip-link" href="#main-content">跳到主要内容</a>
  <nav class="app-nav" :class="{ 'app-nav--online': !isChildren, 'app-nav--settings': route.path === '/settings' && viewing.ready && !managementBlocked }" aria-label="主导航">
    <div class="nav-identity">
      <router-link :to="navTarget('/')" custom v-slot="{ href, navigate }">
        <a :href="href" class="brand" aria-label="jzmedia 电影" @click="navigate"><img src="/favicon.svg" alt="" width="26" height="26" /><span>jzmedia</span></a>
      </router-link>
      <div id="phone-nav-context"></div>
      <div id="phone-nav-assistant"></div>
    </div>
    <div class="nav-channels">
      <router-link v-for="item in channels" :key="item.key" :to="navTarget(item.path)" custom v-slot="{ href, navigate }">
        <a :href="href" class="nav-link" :class="{ 'is-current': activeSection === item.key }"
          :aria-current="activeSection === item.key ? 'page' : undefined" @click="navigate">
          <span>{{ item.label }}</span>
        </a>
      </router-link>
    </div>
    <div class="nav-tools">
      <component :is="compactNav ? ActionMenu : 'div'" class="nav-secondary" :label="compactNav ? '更多' : undefined">
        <router-link :to="navTarget('/search')" class="nav-link" :class="{ 'is-current': route.path === '/search' }">
          <AppIcon name="search" /><span>统一搜索</span>
        </router-link>
        <router-link v-if="!isChildren" :to="navTarget('/settings')" custom v-slot="{ href, navigate }">
          <a :href="href" class="nav-link" :class="{ 'is-current': activeSection === 'settings' }"
            :aria-current="activeSection === 'settings' ? 'page' : undefined" @click="navigate">
            <AppIcon name="settings" /><span>设置</span>
          </a>
        </router-link>
        <HelpLink label="帮助" icon="help" class="nav-link" />
      </component>
      <Teleport defer to="#phone-nav-context" :disabled="!compactNav">
        <div v-if="viewingReady" class="nav-context">
          <label v-if="showSwitch" class="nav-library" title="切换媒体库">
            <AppIcon name="library" />
            <select class="lib-switch" :value="currentId" aria-label="切换媒体库" @change="onSwitch">
              <option v-for="m in libs" :key="m.id" :value="m.id">{{ optionLabel(m) }}</option>
            </select>
          </label>
          <span v-else-if="!independentPage && libs.length === 1" class="nav-single-library" :title="optionLabel(libs[0])">
            <AppIcon name="library" /><span>{{ optionLabel(libs[0]) }}</span>
          </span>
          <ViewingModeControls />
        </div>
      </Teleport>
    </div>
  </nav>
  <div v-if="viewingReady && failedRoute" class="app-route-alert" role="alert">
    <span>页面加载失败，请检查连接后重试。</span>
    <a :href="failedRoute">重新打开</a>
  </div>
  <div v-if="viewingReady && !isChildren && (!viewing.enabled || viewing.management_unlocked) && dataUsage?.over_limit" class="app-storage-alert" role="alert">
    <span>应用数据已使用 {{ fmtBytes(dataUsage.total_bytes) }}，达到 {{ fmtBytes(dataUsage.warning_bytes) }} 总预算。可在系统维护中重新分配容量或清理缓存。</span>
    <router-link to="/settings?sec=sec-index">前往系统维护</router-link>
  </div>
  <div id="main-content" class="app-content" tabindex="-1">
    <p v-if="viewingReady && viewing.notice" class="viewing-notice" role="status">{{ viewing.notice }} <JzButton variant="ghost" size="compact" @click="viewing.notice = ''">关闭</JzButton></p>
    <EmptyState v-if="viewing.reconnectRequired" state="error" title="设备会话已失效"
      :text="viewing.error || '重新连接后将以普通模式继续浏览。'">
      <JzButton variant="primary" :loading="viewing.reconnecting" @click="reconnectDevice">重新连接设备</JzButton>
    </EmptyState>
    <EmptyState v-else-if="!viewingReady" :state="viewing.error ? 'error' : 'loading'" :title="viewing.error ? '观看模式加载失败' : '正在加载观看模式'"
      :text="viewing.error || '请稍候…'" :retry="!!viewing.error" @retry="initializeViewing" />
    <EmptyState v-else-if="viewing.locallyLocked" state="empty" title="隐私内容已锁定"
      text="正在等待服务器确认锁定，连接恢复后继续浏览，也可手动重试。" retry @retry="initializeViewing" />
    <EmptyState v-else-if="managementBlocked" state="empty" :title="isChildren ? '儿童模式无法打开管理页面' : '验证保护密码以管理内容'"
      :text="isChildren ? '退出儿童模式后可使用管理功能。' : '管理页面包含全部内容，包括隐私内容。验证不会改变当前观看模式。'">
      <JzButton v-if="!isChildren" variant="primary" icon="lock" @click="ensureManagement">验证保护密码</JzButton>
      <router-link :to="navTarget('/')">返回电影</router-link>
    </EmptyState>
    <template v-else>
      <SetupWelcome v-if="route.matched.length && !isChildren && !viewing.enabled && (route.path === '/' || route.path === '/tv')" />
      <router-view :key="isManagementRoute(route) ? 'management' : viewing.revision" />
    </template>
  </div>
  <AppAssistant ref="assistant" :channel="activeSection" :scope="assistantScope" :blocked="assistantBlocked"
    :viewing-mode="viewing.mode" />
  <BackToTop />
  <TvIngestReviewHost :context-key="ingestContextKey" :allowed="ingestAllowed" :library-ids="ingestLibraryIds" />
  <JzDialog v-if="viewing.suspended" title="正在验证保护会话" layer="auth" size="small" busy mask-class="viewing-verification-mask">
    <p>验证完成后恢复隐私内容，请稍候…</p>
  </JzDialog>
  <JzDialog v-if="viewingReady && authAsk" title="需要访问令牌" size="small" layer="auth" class="auth-dlg" mask-class="auth-mask" @close="authAsk = false">
    <p class="auth-hint">请输入此服务设置的访问令牌，继续当前操作。</p>
    <label for="access-token">访问令牌
      <input id="access-token" v-model="authInput" name="access-token" type="password" placeholder="粘贴访问令牌…" autocomplete="off" :spellcheck="false" @keyup.enter="saveAuth" />
    </label>
    <p class="auth-hint">令牌仅保存在当前浏览器，用于向此服务验证身份。</p>
    <template #footer>
      <JzButton @click="authAsk = false">取消</JzButton>
      <JzButton variant="primary" @click="saveAuth" :disabled="!authInput.trim()">保存并重试</JzButton>
    </template>
  </JzDialog>
</template>
<script setup>
import HelpLink from './components/HelpLink.vue'
import ActionMenu from './components/ActionMenu.vue'
import AppAssistant from './components/AppAssistant.vue'
import { assistantAccess } from './assistantPage.js'
import SetupWelcome from './components/SetupWelcome.vue'
import BackToTop from './components/BackToTop.vue'
import TvIngestReviewHost from './components/TvIngestReviewHost.vue'
import { canAutomaticallyIngest } from './useTvIngestFlow.js'
import JzDialog from './components/JzDialog.vue'
import JzButton from './components/JzButton.vue'
import AppIcon from './components/AppIcon.vue'
import EmptyState from './components/EmptyState.vue'
import ViewingModeControls from './components/ViewingModeControls.vue'
import { viewing, isChildren, refreshViewing, reconnectViewing, startViewingLifecycle, setViewingChangeHandler,
  isManagementRoute, ensureManagement } from './viewing.js'
import { computed, onMounted, onUnmounted, provide, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { failedRoute } from './routeRecovery.js'
import { setToken, api } from './api.js'
import { clearBrowse } from './browseHistory.js'
import { fmtBytes } from './format.js'
import { listMediaLibs, currentMediaId, loadLibs, onLibChange, switchMedia } from './libraries.js'

const authAsk = ref(false)
const authInput = ref('')
const libs = ref([])          // 媒体库列表
const currentId = ref(null)   // 当前媒体库 id
const viewingReady = computed(() => viewing.ready && !viewing.reconnectRequired)
const ingestContextKey = computed(() => `${route.path}|${route.query.library || ''}|${route.query.media || ''}|${currentId.value || ''}|${viewing.revision}|${viewing.generation}`)
const ingestAllowed = computed(() => viewingReady.value && canAutomaticallyIngest() && currentId.value != null && !authAsk.value && !viewing.prompt)
const ingestLibraryIds = computed(() => (libs.value.find(library => Number(library.id) === Number(currentId.value))?.video_libraries || [])
  .filter(library => library.kind === 'tv').map(library => Number(library.id)))
const dataUsage = ref(null)
const router = useRouter()
const route = useRoute()
const navViewport = window.matchMedia('(max-width: 700px)')
const compactNav = ref(navViewport.matches)
function syncNavViewport(event) { compactNav.value = event.matches }
let offLibChange = null
let usageTimer = null
let initialUsageTimer = null
let stopViewing = null
const managementBlocked = computed(() => isManagementRoute(route) &&
  (isChildren.value || viewing.enabled && !viewing.management_unlocked))
const independentPage = computed(() => ['/online', '/live'].includes(route.path))
const assistantBlocked = computed(() => !viewingReady.value || viewing.locallyLocked || viewing.suspended ||
  !!viewing.prompt || authAsk.value || managementBlocked.value || route.path === '/live' || (isChildren.value && route.path === '/online'))
const assistant = ref(null)
const assistantScope = computed(() => JSON.stringify([viewing.mode, viewing.revision, viewing.generation, viewing.management_unlocked, currentId.value]))
provide(assistantAccess, {
  available: computed(() => !assistantBlocked.value),
  open: trigger => assistant.value?.openFrom(trigger),
})
async function initializeViewing() {
  try { await refreshViewing() } catch { /* 展示重试入口 */ }
}
async function reconnectDevice() {
  if (await reconnectViewing()) location.reload()
}
async function loadDataUsage() {
  window.clearTimeout(initialUsageTimer)
  if (!viewingReady.value || isChildren.value || viewing.enabled && !viewing.management_unlocked) { dataUsage.value = null; return }
  const revision = viewing.revision
  try {
    const data = await api('/api/data-usage')
    if (viewingReady.value && viewing.revision === revision) dataUsage.value = data
  }
  catch { /* 容量查询失败不阻断导航；设置页可手动重试 */ }
}
const channels = computed(() => [
  { key: 'movie', path: '/', label: '电影' },
  { key: 'tv', path: '/tv', label: '剧集' },
  { key: 'collections', path: '/collections', label: '合集' },
  ...(!isChildren.value ? [{ key: 'online', path: '/online', label: '在线' }, { key: 'live', path: '/live', label: '直播' }] : []),
])
const activeSection = computed(() => {
  const path = route.path
  if (path === '/tv' || path.startsWith('/tv/')) return 'tv'
  if (path === '/collections' || path.startsWith('/c/')) return 'collections'
  if (path === '/online') return 'online'
  if (path === '/live') return 'live'
  if (path === '/search') return 'search'
  if (path === '/settings' || path === '/setup') return 'settings'
  if (path === '/' || path.startsWith('/m/') || path.startsWith('/p/')) return 'movie'
  return ''
})
function navTarget(path) {
  if (path === '/online' || path === '/live') return { path }
  if (path === '/settings') return { path, query: { sec: 'sec-status', ...(currentId.value ? { media: currentId.value } : {}) } }
  return currentId.value ? { path, query: { media: currentId.value } } : { path }
}

const showSwitch = computed(() => !independentPage.value && libs.value.length > 1)
function optionLabel(m) {
  return m.name + (m.read_only ? ' · 只读' : '')
}

function onUnauthorized() {
  if (!viewingReady.value || authAsk.value) return
  authInput.value = ''
  authAsk.value = true
}
function saveAuth() {
  const t = authInput.value.trim()
  if (!t) return
  setToken(t)
  authAsk.value = false
  location.reload()   // 简单可靠：带令牌重载，正在失败的请求由页面自行重试
}
function onSwitch(e) {
  const id = Number(e.target.value)
  const path = route.path.startsWith('/tv') ? '/tv'
    : route.path.startsWith('/c/') || route.path === '/collections' ? '/collections'
      : ['/search', '/setup', '/settings'].includes(route.path) ? route.path : '/'
  const query = path === '/settings' ? { sec: 'sec-libtools', media: id }
    : path === '/search' ? { ...route.query, media: id, local_page: undefined } : { media: id }
  // URL 先更新，避免旧 query 的 media 参数把选择切回旧库。
  router.push({ path, query })
    .then(failure => {
      // A file-review guard may redirect back to scan the original library.
      if (!failure && Number(router.currentRoute.value.query.media) === id) switchMedia(id)
      else e.target.value = currentId.value
    })
}
watch(viewingReady, async (ready, previous, onCleanup) => {
  if (!ready) {
    libs.value = []
    currentId.value = null
    dataUsage.value = null
    authAsk.value = false
    authInput.value = ''
    return
  }
  // 首页容量告警稍后查询，避免完整统计与首屏争用磁盘。容量变动仍立即刷新。
  initialUsageTimer = window.setTimeout(loadDataUsage, 1500)
  onCleanup(() => window.clearTimeout(initialUsageTimer))
  try { await loadLibs(api); syncLibs() }
  catch { /* 库接口不可用时保持旧行为（后端报错会在页面自现） */ }
})
onMounted(() => {
  navViewport.addEventListener('change', syncNavViewport)
  stopViewing = startViewingLifecycle()
  setViewingChangeHandler(({ modeChanged }) => {
    dataUsage.value = null
    const path = independentPage.value && !isChildren.value ? route.path
      : route.path.startsWith('/tv') ? '/tv'
      : route.path.startsWith('/c/') || route.path === '/collections' ? '/collections' : '/'
    if (modeChanged && (!['/settings', '/setup'].includes(route.path) || isChildren.value)) {
      router.replace(navTarget(path)).then(() => clearBrowse())
    }
  })
  usageTimer = window.setInterval(loadDataUsage, 5 * 60 * 1000)
  window.addEventListener('jzmedia:data-usage-changed', loadDataUsage)
  offLibChange = onLibChange(syncLibs)
  window.addEventListener('jzmedia:unauthorized', onUnauthorized)
  window.addEventListener('jzmedia:libraries-changed', syncLibs)
  void initializeViewing()
})
onUnmounted(() => {
  navViewport.removeEventListener('change', syncNavViewport)
  stopViewing?.()
  setViewingChangeHandler(null)
  if (usageTimer) window.clearInterval(usageTimer)
  window.removeEventListener('jzmedia:data-usage-changed', loadDataUsage)
  if (offLibChange) offLibChange()
  window.removeEventListener('jzmedia:unauthorized', onUnauthorized)
  window.removeEventListener('jzmedia:libraries-changed', syncLibs)
})
function syncLibs() {
  if (!viewingReady.value) return
  libs.value = listMediaLibs()
  currentId.value = currentMediaId()
}
</script>
