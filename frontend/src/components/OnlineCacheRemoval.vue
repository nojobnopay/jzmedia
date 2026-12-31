<template>
  <div class="online-cache-confirm">
    <p v-if="error" class="online-cache-error" role="alert">{{ error }}</p>
    <template v-if="!selection.unknown">
      <p>{{ selection.label ? '即将删除“' + selection.label + '”的缓存。' : '即将删除 ' + works.length + ' 部作品的缓存。' }}<template v-if="selection.pages > 1">跨 {{ selection.pages }} 页，</template>共 {{ selection.ids.length }} {{ selection.unit }}，占用 <span class="online-cache-size">{{ onlineCacheBytes(selection.bytes) }}</span>。</p>
      <template v-for="group in activeGroups" :key="group.label">
        <p class="online-cache-issue">{{ group.label }}（{{ group.tasks.length }} 项）</p>
        <ul>
          <li v-for="task in group.tasks" :key="task.id">{{ task.name }}</li>
        </ul>
      </template>
      <p>删除服务器上的缓存文件并取消对应下载任务，同一服务器的其他设备也会失去这些缓存。删除正在播放的内容会停止相关设备的播放。观看记录会保留。</p>
    </template>
    <details v-for="work in works" :key="work.id" :open="works.length === 1" data-online-cache-delete-work>
      <summary>
        <strong>{{ work.title }}</strong> · {{ work.count }} {{ work.movie ? '条线路' : '集' }}
        <span>{{ work.source }}</span>
      </summary>
      <ul>
        <li v-for="line in work.lines" :key="line.id">
          <strong>{{ line.label }}</strong><template v-if="!work.movie"> · {{ line.episodes.join('、') }}</template>
        </li>
      </ul>
    </details>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import { onlineCacheBytes } from '../onlineCache.js'

const props = defineProps({ selection: { type: Object, required: true }, error: { type: String, default: '' }, showSessions: Boolean })
// Group by stable IDs, including when different sources use the same title or line label.
const works = computed(() => props.selection.works.map(item => {
  const lines = new Map()
  for (const entry of item.entries) {
    const id = entry.identity.line_id
    if (!lines.has(id)) lines.set(id, { id, label: entry.line_label, episodes: [] })
    lines.get(id).episodes.push(entry.label)
  }
  return { id: item.item_id, movie: item.kind === 'movie', title: item.title, source: item.source_name,
    count: item.entries.length, lines: [...lines.values()] }
}))
function activeTasks(matches) {
  return props.selection.works.flatMap(item => item.entries.filter(matches)
    .map(entry => ({ id: entry.id, name: [item.title, entry.line_label, item.kind === 'tv' && entry.label].filter(Boolean).join(' · ') })))
}
const activeGroups = computed(() => [
  { label: '有播放会话的缓存', tasks: props.showSessions ? activeTasks(entry => entry.in_use === true) : [] },
  { label: '将停止正在下载的任务', tasks: activeTasks(entry => entry.state === 'downloading') },
].filter(group => group.tasks.length))
</script>
