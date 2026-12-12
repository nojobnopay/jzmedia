<template>
  <JzDialog :title="preview ? '核对直播源备份' : exporting ? '导出直播源备份' : '导入直播源备份'"
    :busy="busy" :assistant-entry="false" @close="emit('close')">
    <form v-if="!preview" id="live-backup" @submit.prevent="submit">
      <p v-if="exporting">备份可能包含带凭据的订阅地址。请设置独立密码，并将密码与文件分开保管。忘记密码将无法恢复。</p>
      <JzField v-else id="live-backup-file" label="备份文件" hint="请选择来自可信服务器的 .jzlive 文件，最大 64 MiB。">
        <input id="live-backup-file" type="file" accept=".jzlive" aria-describedby="live-backup-file-description"
          required :disabled="busy" @change="file = $event.target.files[0]; error = ''" />
      </JzField>
      <JzField id="live-backup-password" label="备份密码" :hint="exporting ? '使用 8 至 128 个字符。' : '请输入导出这份备份时设置的密码。'">
        <input id="live-backup-password" type="password" v-model="password" :disabled="busy" autocomplete="off"
          aria-describedby="live-backup-password-description" required @input="error = ''" />
      </JzField>
      <JzField v-if="exporting" id="live-backup-repeat" label="确认备份密码">
        <input id="live-backup-repeat" type="password" v-model="repeat" :disabled="busy" autocomplete="new-password"
          required @input="error = ''" />
      </JzField>
    </form>
    <template v-else>
      <p ref="summary" tabindex="-1" class="backup-summary">将导入 {{ sourceCount }} 个来源、{{ pageCount }} 个官网入口。跳过 {{ skipped }} 项。</p>
      <p v-if="preview.enable_changed" class="backup-warning">导入后会{{ preview.enabled ? '开启' : '关闭' }}本服务器的直播服务。</p>
      <p v-if="preview.replace_pages" class="backup-warning">导入后，官网列表将与备份一致。</p>
      <p v-if="!canConfirm">没有需要导入的变更。</p>
      <p v-else>请逐项核对来源与主机。仅导入你信任且有权使用的直播源。预览有效期为 5 分钟。</p>
      <h3 v-if="preview.sources.length">直播来源</h3>
      <div v-for="(source, index) in preview.sources" :key="index" class="backup-item">
        <strong>{{ source.name }}</strong>
        <span>{{ kinds[source.kind] }} · {{ source.count }} 个频道 · {{ source.enabled ? '已启用' : '已停用' }}</span>
        <span v-if="source.skipped">跳过 · {{ source.reason }}</span>
        <template v-else>
          <span v-if="source.hosts.length">允许访问 · <bdi dir="ltr">{{ source.hosts.join('、') }}</bdi></span>
          <span v-if="source.pending_hosts?.length">仍待审核 · <bdi dir="ltr">{{ source.pending_hosts.join('、') }}</bdi></span>
        </template>
      </div>
      <h3 v-if="preview.pages.length">官网直播</h3>
      <div v-for="(page, index) in preview.pages" :key="index" class="backup-item">
        <strong>{{ page.name }}</strong>
        <span v-if="page.skipped">跳过 · {{ page.reason }}</span>
        <bdi v-else dir="ltr">{{ page.url }}</bdi>
      </div>
    </template>
    <p v-if="error" role="alert" class="backup-error">{{ error }}</p>
    <template #footer>
      <JzButton :disabled="busy" @click="emit('close')">取消</JzButton>
      <template v-if="preview">
        <JzButton :disabled="busy" @click="preview = null; error = ''">重新选择</JzButton>
        <JzButton variant="primary" :disabled="!canConfirm" :loading="busy" @click="submit">确认导入</JzButton>
      </template>
      <JzButton v-else variant="primary" type="submit" form="live-backup" :disabled="!password || !(exporting ? repeat : file)" :loading="busy">
        {{ exporting ? '加密并下载' : '预览备份' }}
      </JzButton>
    </template>
  </JzDialog>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { api } from '../api.js'
import { useSettingsDraft } from '../settingsDrafts.js'
import JzButton from './JzButton.vue'
import JzDialog from './JzDialog.vue'
import JzField from './JzField.vue'

const props = defineProps({ mode: String })
const emit = defineEmits(['busy', 'close', 'done'])
const exporting = computed(() => props.mode === 'export')
const kinds = { builtin: '内置目录', url: '订阅', file: '本地导入' }
const file = ref(null), password = ref(''), repeat = ref(''), error = ref('')
const preview = ref(null), busy = ref(false), summary = ref(null)
const sourceCount = computed(() => preview.value.sources.filter(item => !item.skipped).length)
const pageCount = computed(() => preview.value.pages.filter(item => !item.skipped).length)
const skipped = computed(() => preview.value.sources.length + preview.value.pages.length - sourceCount.value - pageCount.value)
const canConfirm = computed(() => !!(sourceCount.value || pageCount.value || preview.value.enable_changed || preview.value.replace_pages))
const ctrl = new AbortController()
useSettingsDraft({
  section: 'sec-live', label: '直播源备份',
  dirty: () => !!(file.value || password.value || repeat.value || preview.value),
  discard: () => emit('close'),
})
function post(action, body) {
  return api('/api/live/backup/' + action, { method: 'POST', signal: ctrl.signal, body: JSON.stringify(body) })
}
function download(content) {
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([content], { type: 'application/octet-stream' }))
  link.download = 'jzmedia-live-' + new Date().toISOString().slice(0, 10) + '.jzlive'
  try { link.click() } finally { setTimeout(() => URL.revokeObjectURL(link.href), 1000) }
}
async function submit() {
  if (busy.value) return
  busy.value = true
  emit('busy', true)
  error.value = ''
  let message
  try {
    if (preview.value) {
      if (!canConfirm.value) return
      const result = await post('confirm', { ticket: preview.value.ticket })
      message = `已导入 ${result.added_sources} 个来源、${result.added_pages} 个官网入口。跳过 ${result.skipped} 项。`
    } else {
      const length = Array.from(password.value).length
      if (!password.value.trim() || length < 8 || length > 128) throw new Error('请使用 8 至 128 个字符的备份密码。')
      if (exporting.value) {
        if (password.value !== repeat.value) throw new Error('两次输入的备份密码不一致。')
        const { content } = await post('export', { password: password.value })
        if (ctrl.signal.aborted) return
        download(content)
        message = '已请求下载加密备份，请检查浏览器的下载记录。'
      } else {
        if (!file.value?.size || file.value.size > 64 * 1024 * 1024) throw new Error('请选择非空且不超过 64 MiB 的备份文件。')
        const content = await file.value.text()
        if (ctrl.signal.aborted) return
        preview.value = await post('preview', { password: password.value, content })
        password.value = ''
        file.value = null
        await nextTick()
        summary.value?.focus?.()
      }
    }
  } catch (err) {
    if (!ctrl.signal.aborted) error.value = err.message
  } finally {
    busy.value = false
    emit('busy', false)
  }
  if (message && !ctrl.signal.aborted) emit('done', message)
}
onBeforeUnmount(() => ctrl.abort())
</script>

<style scoped>
.backup-summary { font-weight: 600; }
.backup-item { display: grid; gap: var(--jz-gap-xs); padding-block: var(--jz-gap-m); border-top: 1px solid var(--jz-border); color: var(--jz-text-dim); font-size: var(--jz-font-s); overflow-wrap: anywhere; }
.backup-item strong { color: var(--jz-text); font-size: var(--jz-font-m); }
.backup-warning { color: var(--jz-warn); }
.backup-error { color: var(--jz-danger); }
</style>
