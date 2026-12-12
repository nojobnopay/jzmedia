<template>
  <EmptyState v-if="!settings" :state="error ? 'error' : 'loading'" :text="error || '正在读取直播设置…'" :retry="!!error" @retry="load" />
  <template v-else>
    <section class="card-block">
      <div class="section-heading">
        <h3>直播服务 · {{ settings.enabled ? '已开启' : '已关闭' }}</h3>
        <div class="live-source-actions">
          <HelpLink page="user-guide/watch-live" label="直播使用指南" />
          <router-link v-if="settings.enabled" to="/live">前往直播</router-link>
          <JzButton :disabled="locked" :loading="busy === 'service'"
            @click="settings.enabled ? confirm('close') : change('service', '/settings', 'PATCH', { enabled: true })">
            {{ settings.enabled ? '关闭直播' : '开启直播' }}
          </JzButton>
        </div>
      </div>
      <p class="hint">开启后可在频道列表中打开电视台官网，无需导入订阅。关闭直播会停止所有设备在 JZMedia 内的直播播放，保留来源和收藏。儿童模式无法观看直播。</p>
      <div v-if="!domestic?.enabled || !settings.enabled" class="live-source-row">
        <div><strong>国内电视台精选</strong><p class="hint">从已核对的电视台公开线路中检测可用台，目录随版本更新。请先确认你有权访问这些频道。</p></div>
        <JzButton variant="primary" icon="tv" :disabled="locked" :loading="busy === 'domestic'"
          @click="change('domestic', '/sources/domestic', 'POST', {})">启用精选频道</JzButton>
      </div>
      <div v-if="!builtin?.enabled || !settings.enabled" class="live-source-row">
        <div><strong>iptv-org 社区目录</strong><p class="hint">从 iptv-org 获取国内频道。仅启用已核对的电视台主机，其他候选请核实来源后再批准。实际画质以播放为准。</p></div>
        <JzButton icon="tv" :disabled="locked" :loading="busy === 'builtin'"
          @click="change('builtin', '/sources/builtin', 'POST', {})">一键启用国内频道</JzButton>
      </div>
    </section>

    <section class="card-block">
      <div class="section-heading">
        <h3>直播来源</h3>
        <JzButton icon="plus" :disabled="locked" @click="openImport">添加订阅</JzButton>
      </div>
      <p class="hint">只导入有权使用的公网 M3U 频道列表。社区目录和网络订阅每天刷新，文件导入后不会自动更新。</p>
      <p v-if="!settings.sources.length" class="hint">还没有添加直播来源。</p>
      <article v-for="source in settings.sources" :key="source.id" class="live-source-row">
        <div>
          <strong>{{ source.name }}</strong>
          <p class="hint">{{ source.directory === 'domestic' ? '精选目录' : kinds[source.kind] }} · {{ source.enabled ? '已启用' : '已停用' }} · {{ source.count }} 个频道</p>
          <p v-if="source.summary && source.enabled && settings.enabled" class="hint">线路检测 · {{ summaryText(source.summary) }}</p>
          <p v-if="source.updated_at" class="hint">上次更新 {{ formatDate(source.updated_at) }}</p>
          <p v-if="source.pending_hosts.length" class="hint">有新增主机待审核。查看候选台名，只批准你信任且有权使用的主机。</p>
          <p v-if="source.error" class="warn-text">{{ source.error }}</p>
        </div>
        <div class="live-source-actions">
          <JzButton v-if="source.pending_hosts.length" :disabled="locked" @click="confirm('hosts', source)">审核主机（{{ source.pending_hosts.length }}）</JzButton>
          <JzButton :disabled="locked || !source.enabled || !settings.enabled || !source.count"
            :loading="busy === 'source' + source.id" @click="probe('source', source)">检测来源</JzButton>
          <JzButton v-if="source.kind !== 'file' && source.directory !== 'domestic'" :disabled="locked || !source.enabled || !settings.enabled"
            icon="refresh" :loading="busy === 'refresh' + source.id" @click="change('refresh' + source.id, endpoint(source) + '/refresh', 'POST', {})">刷新</JzButton>
          <JzButton :disabled="locked" :loading="busy === 'toggle' + source.id"
            @click="source.enabled ? confirm('disable', source) : change('toggle' + source.id, endpoint(source), 'PATCH', { enabled: true })">
            {{ source.enabled ? '停用' : '启用' }}
          </JzButton>
          <JzButton variant="danger" icon="delete" :disabled="locked" @click="confirm('remove', source)">删除</JzButton>
        </div>
      </article>
    </section>
    <p v-if="!dialog && error" class="live-source-error" role="alert">{{ error }} <JzButton size="compact" @click="load" :disabled="!!busy">重读设置</JzButton></p>
    <p v-if="notice" role="status" class="hint">{{ notice }}</p>
    <LiveChecks :enabled="settings.enabled" :channels="channels" :summary="summary" :loading="loading" :error="checkError"
      :busy="busy" @probe="probe('channel', $event)" @reload="catalog.refresh(true, true)" @busy="networkBusy = $event" />

    <JzDialog v-if="dialog === 'import'" title="添加直播订阅" :busy="!!busy" :assistant-entry="false" @close="dismiss">
      <form v-if="!preview" id="live-import" @submit.prevent="inspect">
        <JzField id="live-source-name" label="来源名称"><input id="live-source-name" required v-model.trim="name" maxlength="60" :disabled="!!busy" /></JzField>
        <JzField id="live-kind" label="添加方式">
          <select id="live-kind" v-model="kind" :disabled="!!busy" @change="url = ''; file = null">
            <option value="url">M3U 订阅地址</option><option value="file">本地 M3U 文件</option>
          </select>
        </JzField>
        <JzField v-if="kind === 'url'" id="live-url" label="公网订阅地址" hint="服务器会定期读取此地址。请保管好含有访问凭证的链接。">
          <input id="live-url" type="url" v-model.trim="url" maxlength="4096" placeholder="https://example.com/channels.m3u"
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
        <JzButton v-if="!preview" type="submit" form="live-import" variant="primary" :disabled="!name || !(kind === 'url' ? url : file)" :loading="!!busy">预览频道</JzButton>
        <template v-else>
          <JzButton :disabled="!!busy" @click="preview = null; file = null; error = ''">返回修改</JzButton>
          <JzButton variant="primary" :loading="!!busy" :disabled="!preview.channels.length" @click="change('add', '/sources', 'POST', { ticket: preview.ticket })">确认导入并启用</JzButton>
        </template>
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
      <p v-else-if="dialog === 'close'">所有设备在 JZMedia 内的直播都会停止。已保存的来源和收藏会保留。已打开的官网需在浏览器中单独关闭。</p>
      <p v-else>{{ dialog === 'remove' ? '删除' : '停用' }}「{{ selected.name }}」将中断正在使用此来源的直播。{{ dialog === 'remove' ? '重新添加需要再次导入来源。' : '之后可以重新启用。' }}</p>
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
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { api } from '../api.js'
import { useSettingsDraft } from '../settingsDrafts.js'
import { summaryText, useLiveCatalog } from '../liveCatalog.js'
import LiveChecks from './LiveChecks.vue'
import EmptyState from './EmptyState.vue'
import HelpLink from './HelpLink.vue'
import JzButton from './JzButton.vue'
import JzDialog from './JzDialog.vue'
import JzField from './JzField.vue'

const kinds = { builtin: '社区目录', file: '文件', url: '订阅' }
const actions = { disable: '停用直播源', remove: '删除直播源', close: '关闭直播', hosts: '审核新增主机' }
const settings = ref(null), busy = ref(''), error = ref(''), notice = ref('')
const builtin = computed(() => settings.value?.sources.find(source => source.kind === 'builtin' && source.directory !== 'domestic'))
const domestic = computed(() => settings.value?.sources.find(source => source.directory === 'domestic'))
const networkBusy = ref(false), locked = computed(() => !!busy.value || networkBusy.value)
const catalog = useLiveCatalog({ all: true, onUpdate: syncSources })
const { channels, summary, loading, error: checkError, afterProbe } = catalog
const dialog = ref(''), selected = ref(null), approved = ref([])
const preview = ref(null), name = ref(''), url = ref(''), file = ref(null), kind = ref('url')
const ctrl = new AbortController()
let sourcePoll
const endpoint = source => '/sources/' + encodeURIComponent(source.id)
const formatDate = seconds => new Date(seconds * 1000).toLocaleString('zh-CN')
useSettingsDraft({
  section: 'sec-live', label: '直播订阅', busy: () => !!busy.value && busy.value !== 'load',
  dirty: () => dialog.value === 'import' && !!(name.value || file.value || url.value), discard: dismiss,
})
function dismiss() {
  dialog.value = ''
  name.value = url.value = error.value = ''
  file.value = selected.value = preview.value = null
  approved.value = []
}
function openImport() { dismiss(); kind.value = 'url'; dialog.value = 'import'; notice.value = '' }
function confirm(action, source) {
  dismiss()
  selected.value = source
  dialog.value = action
  notice.value = ''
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
      if (!/^https?:\/\//i.test(url.value)) throw new Error('请输入 HTTP 或 HTTPS 公网订阅地址。')
      body.url = url.value
    }
    preview.value = await api('/api/live/sources/preview', { method: 'POST', signal: ctrl.signal, body: JSON.stringify(body) })
  })
}
function change(key, path, method, data) {
  return run(key, async () => {
    update(await api('/api/live' + path, { method, signal: ctrl.signal, body: JSON.stringify(data) }))
    dismiss()
    notice.value = '直播设置已更新。'
  })
}
function apply() {
  if (dialog.value === 'close') return change('service', '/settings', 'PATCH', { enabled: false })
  const path = endpoint(selected.value)
  if (dialog.value === 'remove') return change('remove', path, 'DELETE')
  if (dialog.value === 'hosts') return change('hosts', path, 'PATCH', { allow_hosts: approved.value })
  return change('disable', path, 'PATCH', { enabled: false })
}
onMounted(load)
onBeforeUnmount(() => { ctrl.abort(); sourcePoll?.abort(); catalog.cancel() })
</script>

<style scoped>
.live-source-row, .live-source-actions { display: flex; flex-wrap: wrap; align-items: center; gap: var(--jz-gap-s); }
.live-source-row { justify-content: space-between; padding: var(--jz-gap-l) 0; border-top: 1px solid var(--jz-border); overflow-wrap: anywhere; }
.live-source-row > div:first-child { flex: 1 1 250px; min-width: 0; }
.live-source-row .hint { margin: var(--jz-gap-xs) 0 0; }
.live-source-actions a { display: inline-flex; align-items: center; min-height: var(--jz-touch-target); color: var(--jz-link); }
.live-source-preview { max-height: 25vh; overflow-y: auto; padding: var(--jz-gap-m); list-style: none; background: var(--jz-surface-2); border-radius: var(--jz-radius-s); font-size: var(--jz-font-m); }
.live-source-preview label { display: flex; align-items: center; min-height: var(--jz-touch-target); gap: var(--jz-gap-s); }
.live-host-channels { padding: 0 0 var(--jz-gap-s) 28px; color: var(--jz-text-dim); font-size: var(--jz-font-s); }
.live-host-channels summary { min-height: var(--jz-touch-target); line-height: var(--jz-touch-target); color: var(--jz-link); cursor: pointer; }
.live-source-error { color: var(--jz-danger); overflow-wrap: anywhere; }
</style>
