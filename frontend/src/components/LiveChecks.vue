<template>
  <LiveSettingSection title="直播网络" :status="networkStatus" :tone="networkError || dirty ? 'warn' : ''">
    <router-link class="live-network-link" to="/settings?sec=sec-online">管理共享代理</router-link>
    <EmptyState v-if="!network" :state="networkError ? 'error' : 'loading'" :retry="!!networkError"
      :text="networkError || '正在读取直播网络…'" @retry="loadNetwork" />
    <template v-else>
      <p class="hint">当前使用{{ network.effective === 'proxy' ? '代理' : '直连' }}。此设置用于所有设备的直播订阅与播放。</p>
      <div class="live-check-fields">
        <JzField id="live-mode" label="直播连接方式">
          <select id="live-mode" v-model="mode" :disabled="locked">
            <option value="inherit">跟随服务默认</option>
            <option value="direct">直连</option>
            <option value="profile" :disabled="!network.profiles.length">使用共享代理</option>
          </select>
        </JzField>
        <JzField v-if="mode === 'profile'" id="live-profile" label="共享代理">
          <select id="live-profile" v-model="profile" :disabled="locked">
            <option disabled value="">请选择代理</option>
            <option v-for="item in network.profiles" :key="item.id" :value="item.id">{{ item.name }}</option>
          </select>
        </JzField>
      </div>
      <p v-if="!network.profiles.length" class="hint">尚无可用代理。可在“在线视频源”的“共享代理与服务默认”中添加，再回来测试。</p>
      <p v-if="networkError" role="alert" class="live-check-error">{{ networkError }}</p>
      <p v-if="dirty" class="warn-text">保存会中断所有设备正在播放的直播，并重新检测线路。</p>
      <p v-else-if="saved" role="status" class="hint">已保存直播网络。</p>
      <div v-if="dirty" class="live-check-actions">
        <JzButton variant="primary" :disabled="locked || (mode === 'profile' && !profile)" :loading="saving" @click="save">保存直播网络</JzButton>
        <JzButton :disabled="locked" @click="reset">取消</JzButton>
      </div>
    </template>
  </LiveSettingSection>

  <LiveSettingSection v-if="enabled" ref="checks" title="频道线路检测" :status="checkStatus"
    :tone="error || summary.failed ? 'warn' : ''">
    <JzButton size="compact" icon="refresh" :disabled="locked || loading" @click="emit('reload')">更新结果</JzButton>
    <EmptyState v-if="error" state="error" :text="error" retry @retry="emit('reload')" />
    <EmptyState v-else-if="loading" state="loading" text="正在读取线路检测结果…" />
    <EmptyState v-else-if="!channels.length" state="empty" title="暂无可检测的线路" text="请先启用直播来源，或核对来源中的待审核主机。" />
    <template v-else>
      <p class="hint">{{ summaryText(summary) }}。检测通过后仍需设备支持相应的音视频格式。</p>
      <div class="live-check-fields">
        <JzField id="live-check-search" label="查找频道">
          <input id="live-check-search" type="search" v-model="term" placeholder="输入台名或台号" maxlength="100" />
        </JzField>
        <JzField id="live-check-state" label="检测状态">
          <select id="live-check-state" v-model="state">
            <option value="">全部线路</option>
            <option v-for="(label, key) in lineStates" :key="key" :value="key">{{ label }}</option>
          </select>
        </JzField>
      </div>
      <EmptyState v-if="!matching.length" state="no-results" title="未找到符合条件的线路" text="换个台名或检测状态试试。">
        <JzButton @click="term = state = ''">清除筛选</JzButton>
      </EmptyState>
      <article v-for="channel in matching.slice(0, limit)" :key="channel.id" class="live-check-row">
        <div class="live-check-item">
          <strong>{{ channel.number }} · {{ channel.name }}</strong>
          <JzButton size="compact" :disabled="locked" :loading="busy === 'channel' + channel.id"
            @click="emit('probe', channel)">重新检测</JzButton>
        </div>
        <div v-for="line in channel.lines" :key="line.id" class="live-check-item">
          <div>
            <span>{{ line.name }}{{ line.height ? ' · ' + line.height + 'p' : '' }}</span>
            <p :class="lineState(line) === 'failed' ? 'warn-text' : 'hint'">{{ lineResult(line) }}</p>
            <p v-if="line.checked_at" class="hint">上次检测 {{ new Date(line.checked_at * 1000).toLocaleString('zh-CN') }}</p>
          </div>
          <JzButton v-if="network?.profiles.length" size="compact" :disabled="locked"
            @click="openComparison(channel, line)">对照测试</JzButton>
        </div>
      </article>
      <JzButton v-if="limit < matching.length" @click="limit += pageSize">查看更多频道（剩余 {{ matching.length - limit }} 个）</JzButton>
    </template>
  </LiveSettingSection>

  <JzDialog v-if="selected" title="直连与代理对照测试" size="small" :assistant-entry="false" :busy="testing" @close="selected = null">
    <strong>{{ selected.channel.name }} · {{ selected.line.name }}</strong>
    <p class="jz-dim">服务器将分别通过直连和所选代理读取这条线路。测试不会更改直播设置或切换播放线路。</p>
    <JzField id="live-test-profile" label="测试代理">
      <select id="live-test-profile" v-model="testProfile" :disabled="testing" @change="comparison = null; testError = ''">
        <option disabled value="">请选择代理</option>
        <option v-for="item in network.profiles" :key="item.id" :value="item.id">{{ item.name }}</option>
      </select>
    </JzField>
    <p v-if="testError" role="alert" class="live-check-error">{{ testError }}</p>
    <p v-else-if="testing" role="status">正在分别测试两种连接…</p>
    <div v-else-if="comparison" role="status">
      <p v-for="(label, key) in { direct: '直连', proxy: '代理' }" :key="key" class="live-check-result">
        <strong>{{ label }} · {{ comparison[key].ok ? '通过' : '未通过' }} · {{ comparison[key].ms }} 毫秒</strong>
        <span v-if="comparison[key].reason">{{ comparison[key].reason }}</span>
      </p>
    </div>
    <template #footer>
      <JzButton :disabled="testing" @click="selected = null">返回</JzButton>
      <JzButton variant="primary" :disabled="!testProfile || locked" :loading="testing" @click="compare">{{ comparison ? '重新测试' : '开始测试' }}</JzButton>
    </template>
  </JzDialog>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api.js'
import { useSettingsDraft } from '../settingsDrafts.js'
import { lineResult, lineState, lineStates, summaryText } from '../liveCatalog.js'
import { channelsIn } from '../livePlayback.js'
import EmptyState from './EmptyState.vue'
import JzButton from './JzButton.vue'
import JzDialog from './JzDialog.vue'
import JzField from './JzField.vue'
import LiveSettingSection from './LiveSettingSection.vue'

const props = defineProps({ enabled: Boolean, channels: Array, summary: Object, loading: Boolean, error: String, busy: String })
const emit = defineEmits(['probe', 'reload', 'busy'])
const ctrl = new AbortController(), options = { signal: ctrl.signal }
const checks = ref(null)
defineExpose({ showChecks: () => checks.value?.reveal() })
const checkStatus = computed(() => {
  if (props.error) return '读取失败'
  if (props.loading) return '读取中'
  const { ready, pending, failed } = props.summary
  if (failed) return failed + ' 条未通过'
  if (pending) return '检测中'
  return ready ? ready + ' 条已通过' : '暂无线路'
})
const pageSize = 12
const term = ref(''), state = ref(''), limit = ref(pageSize)
const matching = computed(() => {
  const found = channelsIn(props.channels, '全部', term.value)
  if (!state.value) return found
  return found.map(row => ({ ...row, lines: row.lines.filter(line => lineState(line) === state.value) }))
    .filter(row => row.lines.length)
})
watch([term, state], () => { limit.value = pageSize })

const network = ref(null), mode = ref('inherit'), profile = ref(''), saving = ref(false), saved = ref(false), networkError = ref('')
const testing = ref(false), testProfile = ref(''), comparison = ref(null), testError = ref(''), selected = ref(null)
const locked = computed(() => !!props.busy || saving.value || testing.value)
const dirty = computed(() => network.value && (mode.value !== network.value.mode ||
  (mode.value === 'profile' && profile.value !== network.value.profile_id)))
const networkStatus = computed(() => {
  if (networkError.value) return '需处理'
  if (saving.value) return '保存中'
  if (dirty.value) return '尚未保存'
  if (!network.value) return '读取中'
  return { inherit: '跟随服务默认', direct: '直连', profile: '使用共享代理' }[network.value.mode]
})
useSettingsDraft({ section: 'sec-live', label: '直播网络', dirty: () => !!dirty.value, busy: () => saving.value || testing.value, discard: reset })
function reset() {
  mode.value = network.value.mode
  profile.value = network.value.profile_id || ''
  saved.value = false
  networkError.value = ''
}
async function loadNetwork() {
  networkError.value = ''
  try {
    network.value = await api('/api/live/network', options)
    reset()
  } catch (err) { networkError.value = err.message }
}
async function save() {
  if (locked.value || !dirty.value) return
  saving.value = true
  emit('busy', true)
  networkError.value = ''
  try {
    const body = { mode: mode.value, profile_id: mode.value === 'profile' ? profile.value : null }
    network.value = await api('/api/live/network', { ...options, method: 'PATCH', body: JSON.stringify(body) })
    if (ctrl.signal.aborted) return
    reset()
    saved.value = true
    if (props.enabled) emit('reload')
  } catch (err) { networkError.value = err.message }
  finally { saving.value = false; emit('busy', false) }
}
function openComparison(channel, line) {
  testProfile.value = testError.value = ''
  comparison.value = null
  selected.value = { channel, line }
}
async function compare() {
  if (!testProfile.value || locked.value) return
  testing.value = true
  emit('busy', true)
  testError.value = ''
  comparison.value = null
  const { channel, line } = selected.value
  try {
    const body = { channel_id: channel.id, line_id: line.id, profile_id: testProfile.value }
    comparison.value = await api('/api/live/network/compare', { ...options, method: 'POST', body: JSON.stringify(body), timeout: 18000 })
  } catch (err) { testError.value = err.message }
  finally { testing.value = false; emit('busy', false) }
}
onMounted(loadNetwork)
onBeforeUnmount(() => ctrl.abort())
</script>

<style scoped>
.live-network-link { display: inline-flex; align-items: center; min-height: var(--jz-touch-target); color: var(--jz-link); }
.live-check-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 240px), 1fr)); column-gap: var(--jz-gap-l); }
.live-check-row { border-top: 1px solid var(--jz-border); padding-block: var(--jz-gap-m); overflow-wrap: anywhere; }
.live-check-item, .live-check-actions { display: flex; flex-wrap: wrap; align-items: center; gap: var(--jz-gap-m); margin-block: var(--jz-gap-s); }
.live-check-item { justify-content: space-between; }
.live-check-item > :first-child { flex: 1 1 155px; min-width: 0; }
.live-check-item p { margin-block: var(--jz-gap-xs); }
.live-check-result { display: grid; gap: var(--jz-gap-xs); overflow-wrap: anywhere; }
.live-check-error { color: var(--jz-danger); overflow-wrap: anywhere; }
</style>
