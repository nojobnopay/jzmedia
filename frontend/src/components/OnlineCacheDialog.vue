<template>
  <JzDialog :title="isMovie ? '缓存电影' : '缓存到本地'" :size="isMovie ? 'small' : 'large'" :busy="busy" :focus-active="!viewing.prompt" @close="$emit('close')">
    <div class="online-cache-picker" data-online-cache-dialog>
      <h3>{{ detail.item.title }} · {{ line.label }}</h3>
      <p class="online-scope">保存到服务器磁盘，关闭网页后继续缓存。<template v-if="!isMovie">仅含当前线路已有的集数，自动跳过已有任务。</template></p>
      <p v-if="isMovie && !movieEntry" role="status">当前线路无法缓存电影，请选择其他线路或视频源。</p>
      <p v-else-if="isMovie && existing(movieEntry)" role="status">此线路{{ onlineCacheState(existing(movieEntry).state) }}，可在“本地缓存”中查看。</p>
      <template v-else-if="!isMovie">
        <div class="online-cache-tools online-cache-choices">
          <JzButton v-if="groups.length > 1" :disabled="busy || !pageIds.length" @click="togglePage">{{ pageSelected ? '取消本页' : '全选本页' }}</JzButton>
          <JzButton :disabled="busy || !eligible.length" @click="selectAll">选择整剧</JzButton>
          <JzButton variant="ghost" :disabled="busy || !selected.length" @click="selected = []">清空选择</JzButton>
          <span class="online-scope" role="status" data-online-cache-selection>
            已选 {{ selected.length }} 集 · <template v-if="pageReady">本页 {{ visible.length }} 集均已缓存</template><template v-else>本页可选 {{ pageIds.length }} 集</template>
          </span>
        </div>
        <OnlineEpisodePager v-if="groups.length > 1" cache :groups="groups" :index="groupIndex" :busy="busy" @change="groupIndex = $event" />
        <div class="online-cache-selection-grid">
          <label v-for="row in visible" :key="row.index" class="online-cache-option" :class="{ 'online-cache-option--disabled': !row.selectable }">
            <input v-model="selected" type="checkbox" :value="row.entry.identity?.episode_id" :disabled="busy || !row.selectable" :data-online-cache-select="row.index" />
            <span>{{ row.entry.label }}
              <small v-if="row.state" :class="{ 'sr-only': pageReady }" :data-state="row.state">{{ onlineCacheState(row.state) }}</small>
              <small v-else-if="!row.selectable">此集暂不可缓存</small>
            </span>
          </label>
        </div>
      </template>
    </div>
    <template #footer>
      <span v-if="error" class="online-cache-error" role="alert">{{ error }}</span>
      <JzButton :disabled="busy" @click="$emit('close')">取消</JzButton>
      <JzButton variant="primary" icon="download" :loading="busy" :disabled="busy || !selection" data-online-cache-submit @click="submit">
        {{ isMovie ? '确认缓存' : '缓存所选 ' + selected.length + ' 集' }}
      </JzButton>
    </template>
  </JzDialog>
</template>
<script setup>
import { computed, onUnmounted, ref } from 'vue'
import { ensureManagement, refreshViewing, viewing } from '../viewing.js'
import { createOnlineCacheClient, indexOnlineCacheEntries, onlineCacheError, onlineCacheMovieEntry, onlineCacheState } from '../onlineCache.js'
import { onlineEpisodeGroups, onlineEntryPlayable } from '../onlineEpisodes.js'
import JzDialog from './JzDialog.vue'
import JzButton from './JzButton.vue'
import OnlineEpisodePager from './OnlineEpisodePager.vue'
import '../styles/onlineCache.css'
const props = defineProps({
  detail: { type: Object, required: true }, line: { type: Object, required: true }, entries: { type: Array, default: () => [] },
  initialGroup: { type: Number, default: 0 }, order: { type: String, default: 'asc' },
})
const emit = defineEmits(['close', 'created'])
const busy = ref(false), error = ref(''), selected = ref([])
let disposed = false
const client = createOnlineCacheClient({ authorize: async () => {
  await refreshViewing()
  return !disposed && (!viewing.enabled || viewing.management_unlocked || await ensureManagement())
} })
const groups = computed(() => onlineEpisodeGroups(props.line.entries, props.order))
const groupIndex = ref(groups.value.some(group => group.index === props.initialGroup) ? props.initialGroup : groups.value[0]?.index || 0)
const isMovie = computed(() => props.detail.item.kind === 'movie')
const movieEntry = computed(() => onlineCacheMovieEntry(props.detail, props.line))
const lookup = computed(() => indexOnlineCacheEntries(props.entries))
function existing(entry) { return lookup.value(entry.identity) }
function canSelect(entry) { return onlineEntryPlayable(entry, props.detail.item.id, props.line.id) && !existing(entry) }
const eligible = computed(() => props.line.entries.filter(canSelect))
const visible = computed(() => {
  const rows = groups.value.find(group => group.index === groupIndex.value)?.entries || []
  return rows.map(row => ({ ...row, state: existing(row.entry)?.state, selectable: canSelect(row.entry) }))
})
const pageReady = computed(() => visible.value.length > 0 && visible.value.every(row => row.state === 'ready'))
const pageIds = computed(() => visible.value.filter(row => row.selectable).map(row => row.entry.identity.episode_id))
const pageSelected = computed(() => {
  const ids = new Set(selected.value)
  return pageIds.value.length > 0 && pageIds.value.every(id => ids.has(id))
})
function togglePage() {
  if (busy.value) return
  const ids = new Set(selected.value)
  for (const id of pageIds.value) {
    if (pageSelected.value) ids.delete(id)
    else ids.add(id)
  }
  selected.value = [...ids]
}
function selectAll() { selected.value = eligible.value.map(entry => entry.identity.episode_id) }
const selection = computed(() => {
  const line = { source_id: props.detail.source.id, item_id: props.detail.item.id, line_id: props.line.id }
  if (isMovie.value) return movieEntry.value && !existing(movieEntry.value) ? { ...line, kind: 'movie' } : null
  const ids = new Set(eligible.value.map(entry => entry.identity.episode_id))
  const episodes = selected.value.filter(id => ids.has(id))
  return episodes.length ? { ...line, episode_ids: episodes } : null
})
async function submit() {
  if (busy.value || !selection.value) return
  busy.value = true; error.value = ''
  try {
    const result = await client.enqueue(selection.value)
    if (!disposed && result) emit('created', result)
  } catch (problem) { if (!disposed) error.value = onlineCacheError(problem) }
  finally { if (!disposed) busy.value = false }
}
onUnmounted(() => { disposed = true; client.close() })
</script>
