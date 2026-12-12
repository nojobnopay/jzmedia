<template>
  <EmptyState v-if="!settings" :state="error ? 'error' : 'loading'" :text="error || '正在读取直播设置…'" :retry="!!error" @retry="load" />
  <template v-else>
    <div class="live-toolbar">
      <JzButton :variant="settings.sources.length ? 'primary' : 'secondary'" icon="plus" :disabled="locked"
        @click="canManage ? confirm('choose') : openImport('url')">{{ canManage ? '添加来源' : '添加订阅' }}</JzButton>
      <router-link v-if="settings.enabled" to="/live">前往直播</router-link>
      <HelpLink page="user-guide/watch-live" label="直播使用指南" />
    </div>
    <p v-if="!dialog && error" class="live-source-error" role="alert">{{ error }} <JzButton size="compact" @click="load" :disabled="locked">重读设置</JzButton></p>
    <p v-if="notice" role="status" class="hint">{{ notice }}</p>
    <section class="live-settings-panel" aria-label="直播来源">
      <div class="live-service">
        <div>
          <h3>直播服务</h3>
          <p class="hint">{{ settings.enabled ? '已开启' : '已关闭' }} · {{ settings.sources.length }} 个来源</p>
        </div>
        <JzButton :variant="settings.enabled ? 'ghost' : 'secondary'" :disabled="locked" :loading="busy === 'service'"
          @click="settings.enabled ? confirm('close') : change('service', '/settings', 'PATCH', { enabled: true })">
          {{ settings.enabled ? '关闭直播' : '开启直播' }}
        </JzButton>
        <p v-if="!settings.sources.length" class="hint">只看电视台官网时，开启直播即可。要在 JZMedia 内播放，请启用内置频道或添加来源。</p>
      </div>

      <LiveSettingSection v-for="row in sourceRows" :key="row.source.id" class="live-source-row" :title="row.source.name"
        :description="row.info.description" :status="row.info.status" :tone="row.info.tone">
        <p v-if="row.source.pending_hosts.length" class="hint">核对候选台名和域名。只批准你信任且有权使用的主机，未批准的主机不会用于播放。</p>
        <p v-if="row.source.error && row.source.pending_hosts.length" class="warn-text">{{ row.source.error }}</p>
        <p class="hint">{{ curated(row.source) ? '精选目录' : kinds[row.source.kind] }} · {{ row.source.enabled ? '已启用' : '已停用' }} · {{ row.source.count }} 个频道</p>
        <p v-if="row.source.summary && row.source.enabled && settings.enabled" class="hint">线路检测 · {{ summaryText(row.source.summary) }}</p>
        <p v-if="row.source.updated_at" class="hint">上次更新 {{ formatDate(row.source.updated_at) }}</p>
        <div class="live-source-actions">
          <JzButton v-if="row.source.pending_hosts.length" :disabled="locked" @click="confirm('hosts', row.source)">审核主机（{{ row.source.pending_hosts.length }}）</JzButton>
          <JzButton v-if="settings.enabled && row.source.enabled && row.source.count" :disabled="locked" @click="checks.showChecks()">查看线路检测</JzButton>
          <JzButton :disabled="locked || !row.source.enabled || !settings.enabled || !row.source.count"
            :loading="busy === 'source' + row.source.id" @click="probe('source', row.source)">检测来源</JzButton>
          <JzButton v-if="row.source.kind !== 'file' && !curated(row.source)" :disabled="locked || !row.source.enabled || !settings.enabled"
            icon="refresh" :loading="busy === 'refresh' + row.source.id" @click="change('refresh' + row.source.id, endpoint(row.source) + '/refresh', 'POST', {})">刷新</JzButton>
          <JzButton :disabled="locked" :loading="busy === 'toggle' + row.source.id"
            @click="row.source.enabled ? confirm('disable', row.source) : change('toggle' + row.source.id, endpoint(row.source), 'PATCH', { enabled: true })">
            {{ row.source.enabled ? '停用' : '启用' }}
          </JzButton>
          <JzButton variant="danger" icon="delete" :disabled="locked" @click="confirm('remove', row.source)">删除</JzButton>
        </div>
      </LiveSettingSection>

      <LiveSettingSection v-if="directories.length" title="内置频道" :initially-open="!settings.sources.length"
        :status="directories.length + ' 个可选目录'" :description="settings.sources.length ? directories.map(d => d.name).join('、') : ''">
        <p class="hint">请只启用你有权观看的频道。启用后会开启直播，并逐条检测线路。</p>
        <div v-for="item in directories" :key="item.id" class="live-source-option">
          <div><strong>{{ item.name }}</strong><p class="hint">{{ item.hint }}</p></div>
          <JzButton :variant="!settings.sources.length && item.id === 'domestic' ? 'primary' : 'secondary'" icon="tv"
            :disabled="locked" :loading="busy === item.id" @click="change(item.id, '/sources/' + item.id, 'POST', {})">{{ item.action }}</JzButton>
        </div>
      </LiveSettingSection>
    </section>

    <h3 class="live-other">其他设置</h3>
    <section class="live-settings-panel" aria-label="其他直播设置">
      <LiveSettingSection v-if="canManage" ref="pages" title="官网直播" :status="settings.official_pages.length + ' 个入口'">
        <p class="hint">设备会用浏览器打开官网。所有普通观影设备都能看到完整地址。最多保留 64 个入口。</p>
        <div class="live-source-actions">
          <JzButton icon="plus" :disabled="locked || settings.official_pages.length >= 64" @click="confirm('addPage')">添加官网</JzButton>
          <JzButton v-if="settings.pages_modified" :disabled="locked" @click="confirm('resetPages')">恢复默认</JzButton>
        </div>
        <p v-if="!settings.official_pages.length" class="hint">还没有官网入口，可添加官网或恢复默认。</p>
        <article v-for="page in settings.official_pages" :key="page.id" class="live-source-option">
          <div>
            <strong>{{ page.name }}</strong>
            <p class="hint">{{ page.custom ? '自定义' : '内置' }} · <bdi dir="ltr">{{ websiteHost(page.url) }}</bdi></p>
          </div>
          <div class="live-source-actions">
            <JzButton :disabled="locked" :aria-label="'编辑官网 ' + page.name" @click="confirm('editPage', page)">编辑</JzButton>
            <JzButton variant="danger" :disabled="locked" :aria-label="'删除官网 ' + page.name" @click="confirm('removePage', page)">删除</JzButton>
          </div>
        </article>
      </LiveSettingSection>
      <LiveSettingSection v-if="canManage" title="备份与迁移" status="加密文件">
        <p class="hint">将来源和官网入口迁移到另一台服务器。目标服务器保留已有订阅，导入前可查看冲突项。</p>
        <div class="live-source-actions">
          <JzButton :disabled="locked" @click="confirm('export')">导出备份</JzButton>
          <JzButton :disabled="locked" @click="confirm('restore')">导入备份</JzButton>
        </div>
      </LiveSettingSection>
      <LiveChecks ref="checks" :enabled="settings.enabled" :channels="channels" :summary="summary" :loading="loading" :error="checkError"
        :busy="busy" @probe="probe('channel', $event)" @reload="catalog.refresh(true, true)" @busy="networkBusy = $event" />
    </section>

    <JzDialog v-if="dialog === 'choose'" title="添加来源" size="small" :assistant-entry="false" @close="dismiss">
      <div class="live-choices">
        <JzButton v-for="item in additions" :key="item.id" :aria-label="item.title"
          :aria-describedby="'live-add-' + item.id" :disabled="locked || (item.id === 'addPage' && settings.official_pages.length >= 64)"
          @click="choose(item.id)">
          <span><strong>{{ item.title }}</strong><small :id="'live-add-' + item.id">{{ item.id === 'addPage' && settings.official_pages.length >= 64 ? '已达到 64 个官网入口上限' : item.hint }}</small></span>
          <AppIcon name="chevron-right" :size="18" />
        </JzButton>
      </div>
      <template #footer><JzButton @click="dismiss">取消</JzButton></template>
    </JzDialog>
    <LiveBackupDialog v-else-if="dialog === 'export' || dialog === 'restore'" :mode="dialog" @busy="busy = $event ? 'backup' : ''"
      @close="dismiss" @done="afterBackup" />
    <JzDialog v-else-if="dialog === 'import'" :title="kind === 'single' ? '添加单频道' : '添加直播订阅'" :busy="!!busy" :assistant-entry="false" @close="dismiss">
      <form v-if="!preview" id="live-import" @submit.prevent="inspect">
        <JzField id="live-source-name" :label="kind === 'single' ? '频道名称' : '来源名称'"><input id="live-source-name" required v-model.trim="name" maxlength="60" :disabled="!!busy" /></JzField>
        <JzField v-if="kind !== 'single'" id="live-kind" label="添加方式">
          <select id="live-kind" v-model="kind" :disabled="!!busy" @change="url = ''; file = null">
            <option value="url">M3U 订阅地址</option><option value="file">本地 M3U 文件</option>
          </select>
        </JzField>
        <JzField v-if="kind !== 'file'" id="live-url" :label="kind === 'single' ? 'HLS 直播地址' : '公网订阅地址'"
          :hint="kind === 'single' ? '粘贴单个频道的公网 M3U8 地址。电视台网页请使用“添加官网”。' : '服务器会定期读取此地址。请保管好含有访问凭证的链接。'">
          <input id="live-url" type="url" v-model.trim="url" maxlength="4096" :placeholder="kind === 'single' ? 'https://example.com/live.m3u8' : 'https://example.com/channels.m3u'"
            autocomplete="off" spellcheck="false" aria-describedby="live-url-description" :disabled="!!busy" required />
        </JzField>
        <JzField v-else id="live-file" label="选择文件" hint="UTF-8 编码，最多 2 MiB 和 5,000 条记录。">
          <input id="live-file" type="file" accept=".m3u,.m3u8" aria-describedby="live-file-description" :disabled="!!busy" required
            @change="file = $event.target.files[0]" />
        </JzField>
      </form>
      <template v-else>
        <strong>{{ name }} · {{ preview.channels.length }} 个频道</strong>
        <p v-if="preview.skipped">已跳过 {{ preview.skipped }} 条不支持或无效的记录。</p>
        <ul class="live-source-preview"><li v-for="(row, index) in preview.channels" :key="index">{{ row.group }} · {{ row.name }}</li></ul>
        <p>确认导入会开启直播，并允许服务器为此来源访问以下公网主机。请核对这些主机是否可信。</p>
        <ul class="live-source-preview"><li v-for="host in preview.hosts" :key="host">{{ host }}</li></ul>
      </template>
      <p v-if="error" class="live-source-error" role="alert">{{ error }}</p>
      <template #footer>
        <JzButton :disabled="!!busy" @click="dismiss">取消</JzButton>
        <JzButton v-if="!preview" type="submit" form="live-import" variant="primary" :disabled="!name || !(kind === 'file' ? file : url)" :loading="!!busy">预览频道</JzButton>
        <template v-else>
          <JzButton :disabled="!!busy" @click="preview = null; file = null; error = ''">返回修改</JzButton>
          <JzButton variant="primary" :loading="!!busy" :disabled="!preview.channels.length" @click="change('add', '/sources', 'POST', { ticket: preview.ticket })">确认导入并启用</JzButton>
        </template>
      </template>
    </JzDialog>

    <JzDialog v-else-if="editingPage" :title="actions[dialog]" size="small" :assistant-entry="false" :busy="!!busy" @close="dismiss">
      <form id="live-page-editor" @submit.prevent="savePage">
        <JzField id="live-page-name" label="频道名称">
          <input id="live-page-name" v-model.trim="name" maxlength="60" :disabled="!!busy" required />
        </JzField>
        <JzField id="live-page-url" label="官网地址" hint="填写 HTTPS 公开直播网页。所有观看设备都能看到完整地址，请勿填写密码、令牌或临时播放链接。">
          <input id="live-page-url" v-model.trim="url" type="url" maxlength="4096" placeholder="https://example.com/live/" @input="error = ''"
            autocomplete="off" spellcheck="false" aria-describedby="live-page-url-description" :disabled="!!busy" required />
        </JzField>
        <p v-if="websiteHost(url)">请核对官网域名 <bdi dir="ltr">{{ websiteHost(url) }}</bdi></p>
        <p v-if="error" class="live-source-error" role="alert">{{ error }}</p>
      </form>
      <template #footer>
        <JzButton :disabled="!!busy" @click="dismiss">取消</JzButton>
        <JzButton variant="primary" form="live-page-editor" type="submit" :loading="!!busy" :disabled="!name || !url">保存官网</JzButton>
      </template>
    </JzDialog>
    <JzDialog v-else-if="dialog" :title="actions[dialog]" size="small" :assistant-entry="false" :busy="!!busy" @close="dismiss">
      <template v-if="dialog === 'hosts'">
        <p>「{{ selected.name }}」需要访问新的媒体主机。请只勾选你信任的主机。</p>
        <ul class="live-source-preview">
          <li v-for="host in selected.pending_hosts" :key="host">
            <label><input type="checkbox" :value="host" v-model="approved" :disabled="!!busy" />{{ host }}</label>
            <div v-if="selected.pending_channels?.[host]?.length" class="live-host-channels">
              {{ selected.pending_channels[host].slice(0, 6).join('、') }}
              <details v-if="selected.pending_channels[host].length > 6">
                <summary>另有 {{ selected.pending_channels[host].length - 6 }} 个频道</summary>
                {{ selected.pending_channels[host].slice(6).join('、') }}
              </details>
            </div>
            <div v-else class="live-host-channels">媒体分片主机</div>
          </li>
        </ul>
      </template>
      <p v-else-if="dialog === 'removePage'">从所有设备的官网列表中删除「{{ selected.name }}」（<bdi dir="ltr">{{ websiteHost(selected.url) }}</bdi>）？已打开的网页不会关闭。</p>
      <p v-else-if="dialog === 'resetPages'">将所有设备的官网列表恢复为内置入口。已删除的内置入口会重新出现，自定义入口和修改将丢失。其他直播来源不受影响。</p>
      <p v-else-if="dialog === 'close'">所有设备在 JZMedia 内的直播都会停止。已保存的来源和收藏会保留。已打开的官网需在浏览器中单独关闭。</p>
      <p v-else>{{ dialog === 'remove' ? '删除' : '停用' }}「{{ selected.name }}」会中断所有设备通过此来源观看的直播。其他来源会保留。{{ dialog === 'remove' ? '下次使用需要重新添加。' : '之后可以重新启用。' }}</p>
      <p v-if="error" class="live-source-error" role="alert">{{ error }}</p>
      <template #footer>
        <JzButton :disabled="!!busy" @click="dismiss">取消</JzButton>
        <JzButton :variant="dialog === 'hosts' ? 'primary' : 'danger'" :loading="!!busy"
          :disabled="dialog === 'hosts' && !approved.length" @click="apply">{{ dialog === 'hosts' ? '允许选中主机' : actions[dialog] }}</JzButton>
      </template>
    </JzDialog>
  </template>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { api } from '../api.js'
import { useSettingsDraft } from '../settingsDrafts.js'
import { summaryText, useLiveCatalog, websiteHost } from '../liveCatalog.js'
import { sourceStatus } from '../liveSourceStatus.js'
import AppIcon from './AppIcon.vue'
import LiveSettingSection from './LiveSettingSection.vue'
import LiveBackupDialog from './LiveBackupDialog.vue'
import LiveChecks from './LiveChecks.vue'
import EmptyState from './EmptyState.vue'
import HelpLink from './HelpLink.vue'
import JzButton from './JzButton.vue'
import JzDialog from './JzDialog.vue'
import JzField from './JzField.vue'

const kinds = { builtin: '社区目录', file: '本地导入', url: '订阅' }
const additions = [
  { id: 'single', title: '单频道', hint: '添加一个公网 M3U8 直播地址' },
  { id: 'url', title: '频道订阅', hint: '使用公网 M3U 地址或文件' },
  { id: 'addPage', title: '电视台官网', hint: '添加在浏览器中观看的直播网页' },
  { id: 'restore', title: '从备份导入', hint: '使用已导出的 .jzlive 文件' },
]
const actions = { disable: '停用直播源', remove: '删除直播源', close: '关闭直播', hosts: '审核新增主机',
  addPage: '添加官网', editPage: '编辑官网', removePage: '删除官网', resetPages: '恢复默认官网' }
const settings = ref(null), busy = ref(''), error = ref(''), notice = ref('')
const canManage = computed(() => Array.isArray(settings.value?.official_pages))
const pages = ref(null), checks = ref(null)
const curated = source => ['domestic', 'regional'].includes(source.directory)
const sourceRows = computed(() => settings.value.sources
  .map(source => ({ source, info: sourceStatus(source, settings.value.enabled) }))
  .sort((a, b) => a.info.priority - b.info.priority))
const presets = [
  { id: 'domestic', name: '国内电视台精选', action: '启用精选频道', hint: '央视、卫视和地方台的公开线路，随版本更新。' },
  { id: 'regional', name: '地方台精选', action: '启用地方台', hint: '苏州一至五套、苏州 4K 影像长廊和杭州萧山综合。已导入相同线路时无需重复启用。' },
  { id: 'builtin', name: 'iptv-org 社区目录', action: '一键启用国内频道', hint: '每天读取国内频道表。仅启用已核对的主机，其他候选需要审核。' },
]
const directories = computed(() => {
  const enabled = settings.value.sources.filter(source => source.enabled && source.kind === 'builtin')
    .map(source => curated(source) ? source.directory : 'builtin')
  return presets.filter(item => (canManage.value || item.id !== 'regional') &&
    (!settings.value.enabled || !enabled.includes(item.id)))
})
const networkBusy = ref(false), locked = computed(() => !!busy.value || networkBusy.value)
const catalog = useLiveCatalog({ all: true, onUpdate: syncSources })
const { channels, summary, loading, error: checkError, afterProbe } = catalog
const dialog = ref(''), selected = ref(null), approved = ref([])
const editingPage = computed(() => ['addPage', 'editPage'].includes(dialog.value))
const preview = ref(null), name = ref(''), url = ref(''), file = ref(null), kind = ref('url')
const ctrl = new AbortController()
let sourcePoll
const endpoint = source => '/sources/' + encodeURIComponent(source.id)
const formatDate = seconds => new Date(seconds * 1000).toLocaleString('zh-CN')
useSettingsDraft({
  section: 'sec-live', label: '直播设置', busy: () => !!busy.value && busy.value !== 'load',
  dirty: () => editingPage.value ? name.value !== (selected.value?.name || '') || url.value !== (selected.value?.url || '')
    : dialog.value === 'import' && !!(name.value || file.value || url.value), discard: dismiss,
})
function dismiss() {
  dialog.value = ''
  name.value = url.value = error.value = ''
  file.value = selected.value = preview.value = null
  approved.value = []
}
function openImport(mode) { confirm('import'); kind.value = mode }
async function choose(id) {
  // Restore focus to the launcher before the next dialog starts its focus trap.
  dismiss()
  await nextTick()
  if (id === 'single' || id === 'url') openImport(id)
  else confirm(id)
}
function confirm(action, source) {
  dismiss()
  selected.value = source || null
  if (action === 'editPage') {
    name.value = source.name
    url.value = source.url
  }
  dialog.value = action
  notice.value = ''
}
function savePage() {
  const data = { name: name.value, url: url.value }
  if (!websiteHost(url.value)) {
    error.value = '请填写使用公网域名的 HTTPS 官网网页，不含账号、令牌或直播流地址。'
    return
  }
  return selected.value ? change('page', '/pages/' + encodeURIComponent(selected.value.id), 'PUT', data)
    : change('page', '/pages', 'POST', data)
}
async function run(key, operation) {
  if (locked.value) return
  sourcePoll?.abort()
  busy.value = key
  notice.value = error.value = ''
  try {
    await operation()
  } catch (err) {
    if (!ctrl.signal.aborted) error.value = err.message
  } finally { busy.value = '' }
}
function load() {
  return run('load', async () => {
    update(await api('/api/live/sources', { signal: ctrl.signal }))
  })
}
async function afterBackup(message) {
  const restored = dialog.value === 'restore'
  dismiss()
  if (restored) await load()
  notice.value = message
}
function update(data) {
  if (ctrl.signal.aborted) return
  settings.value = data
  if (data.enabled) catalog.refresh()
  else catalog.clear()
}
async function syncSources(automatic) {
  if (!automatic || busy.value) return
  sourcePoll?.abort()
  const poll = sourcePoll = new AbortController()
  try {
    const data = await api('/api/live/sources', { signal: poll.signal })
    if (!poll.signal.aborted) settings.value = data
  } catch (err) {
    if (!poll.signal.aborted) error.value = err.message
  }
}
function probe(scope, item) {
  return run(scope + item.id, async () => {
    const data = await api('/api/live/' + scope + 's/' + encodeURIComponent(item.id) + '/probe', {
      method: 'POST', signal: ctrl.signal, body: '{}',
    })
    if (ctrl.signal.aborted) return
    notice.value = data.started ? '已请求检测，结果将自动更新。' : '检测正在进行或暂不可用，请稍后再试。'
    afterProbe()
  })
}
function inspect() {
  return run('preview', async () => {
    const body = { name: name.value }
    if (kind.value === 'file') {
      if (file.value.size > 2 * 1024 * 1024) throw new Error('文件过大，请选择不超过 2 MiB 的文件。')
      body.content = await file.value.text()
    } else {
      if (!/^https?:\/\//i.test(url.value)) throw new Error('请输入 HTTP 或 HTTPS 公网地址。')
      if (kind.value === 'single') body.stream_url = url.value
      else body.url = url.value
    }
    preview.value = await api('/api/live/sources/preview', { method: 'POST', signal: ctrl.signal, body: JSON.stringify(body) })
  })
}
function change(key, path, method, data) {
  return run(key, async () => {
    update(await api('/api/live' + path, { method, signal: ctrl.signal, body: JSON.stringify(data) }))
    const revealPage = dialog.value === 'addPage'
    dismiss()
    notice.value = '直播设置已更新。'
    if (revealPage) nextTick(() => pages.value?.reveal())
  })
}
function apply() {
  if (dialog.value === 'close') return change('service', '/settings', 'PATCH', { enabled: false })
  if (dialog.value === 'removePage') return change('page', '/pages/' + encodeURIComponent(selected.value.id), 'DELETE')
  if (dialog.value === 'resetPages') return change('page', '/pages/reset', 'POST', {})
  const path = endpoint(selected.value)
  if (dialog.value === 'remove') return change('remove', path, 'DELETE')
  if (dialog.value === 'hosts') return change('hosts', path, 'PATCH', { allow_hosts: approved.value })
  return change('disable', path, 'PATCH', { enabled: false })
}
onMounted(load)
onBeforeUnmount(() => { ctrl.abort(); sourcePoll?.abort(); catalog.cancel() })
</script>

<style scoped>
.live-toolbar, .live-source-option, .live-source-actions, .live-service { display: flex; flex-wrap: wrap; align-items: center; gap: var(--jz-gap-s); }
.live-toolbar { gap: var(--jz-gap-l); margin-block: var(--jz-gap-l); font-size: var(--jz-font-m); }
.live-toolbar a { display: inline-flex; align-items: center; min-height: var(--jz-touch-target); color: var(--jz-link); }
.live-settings-panel { background: var(--jz-surface); border: 1px solid var(--jz-border-strong); border-radius: var(--jz-radius-dialog); overflow: clip; }
.live-service { justify-content: space-between; padding: var(--jz-gap-l); }
.live-service > p { flex-basis: 100%; }
.live-service h3 { margin: 0; font-size: var(--jz-font-xl); }
.live-service .hint, .live-source-option .hint, .live-source-row .hint { margin: var(--jz-gap-xs) 0 0; }
.live-other { margin: var(--jz-gap-2xl) 0 var(--jz-gap-m); }
.live-source-option { justify-content: space-between; margin-top: var(--jz-gap-m); padding-top: var(--jz-gap-m); border-top: 1px solid var(--jz-border); }
.live-source-option > div:first-child { flex: 1 1 220px; min-width: 0; }
.live-source-row .live-source-actions { margin-top: var(--jz-gap-m); }
.live-choices { display: grid; gap: var(--jz-gap-s); }
.live-choices .jz-button { justify-content: space-between; padding: var(--jz-gap-m); border-color: var(--jz-border-strong); text-align: start; }
.live-choices strong { font-size: var(--jz-font-body); }
.live-choices small { display: block; color: var(--jz-text-dim); margin-top: var(--jz-gap-xs); font-size: var(--jz-font-m); }
.live-source-preview { max-height: 25vh; overflow-y: auto; padding: var(--jz-gap-m); list-style: none; background: var(--jz-surface-2); border-radius: var(--jz-radius-s); font-size: var(--jz-font-m); }
.live-source-preview label { display: flex; align-items: center; min-height: var(--jz-touch-target); gap: var(--jz-gap-s); }
.live-host-channels { padding: 0 0 var(--jz-gap-s) 28px; color: var(--jz-text-dim); font-size: var(--jz-font-s); }
.live-host-channels summary { min-height: var(--jz-touch-target); line-height: var(--jz-touch-target); color: var(--jz-link); cursor: pointer; }
.live-source-error { color: var(--jz-danger); overflow-wrap: anywhere; }
@media (max-width: 700px) {
  .live-toolbar .help-link { display: none; }
}
</style>
