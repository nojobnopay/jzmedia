<template>
  <section class="live-guide" aria-label="频道列表">
    <label class="live-search">
      <AppIcon name="search" />
      <input v-model="term" type="search" aria-label="搜索频道" placeholder="搜索频道名称或台号" maxlength="100" />
    </label>
    <div class="live-groups" role="group" aria-label="频道分类">
      <JzButton v-for="name in groups" :key="name" size="compact" variant="ghost"
        :aria-pressed="group === name" @click="group = name">{{ name }}</JzButton>
    </div>
    <div ref="list" class="live-list">
      <EmptyState v-if="!rows.length" state="no-results" :title="term ? '没有匹配的频道' : group === '收藏' ? '还没有收藏频道' : group === '最近' ? '暂无观看记录' : '此分类暂无频道'"
        :text="term ? '试试别的关键词或分类。' : '可以在全部频道中选台。'">
        <JzButton @click="term = ''; group = '全部'">查看全部</JzButton>
      </EmptyState>
      <div v-for="row in rows" :key="row.id">
        <JzButton class="live-row" variant="ghost"
          :aria-current="row.id === active ? 'true' : undefined" @click="$emit('select', row)">
          <span class="live-number">{{ String(row.number).padStart(2, '0') }}</span>
          <span class="live-name">{{ row.name }}</span>
          <AppIcon v-if="row.favorite" name="heart-filled" :size="16" />
          <span class="live-availability">{{ !row.lines.some(l => l.available) ? '尝试播放' : row.lines.length > 1 ? row.lines.length + ' 线' : '' }}</span>
        </JzButton>
        <div v-if="showAll && row.lines.some(item => !item.available)" class="live-unverified">
          <div v-for="item in row.lines.filter(line => !line.available)" :key="item.id">
            <span>{{ item.name }} · {{ lineResult(item) }}</span>
            <JzButton v-if="row.lines.length > 1" size="compact" variant="ghost"
              :aria-label="'尝试播放' + item.name" @click="$emit('select', row, item.id)">试播</JzButton>
          </div>
          <JzButton size="compact" :disabled="!!probing" :loading="probing === row.id" @click="$emit('probe', row)">重新检测</JzButton>
        </div>
      </div>
    </div>
  </section>
</template>

<script setup>
import { onMounted, ref, watch } from 'vue'
import { groups } from '../livePlayback.js'
import { lineResult } from '../liveCatalog.js'
import AppIcon from './AppIcon.vue'
import JzButton from './JzButton.vue'
import EmptyState from './EmptyState.vue'

const props = defineProps({ active: String, rows: Array, showAll: Boolean, probing: String })
defineEmits(['select', 'probe'])
const group = defineModel('group')
const term = defineModel('term')
const list = ref(null)
function reveal() {
  const container = list.value
  const current = container?.querySelector('[aria-current]')
  if (!current) return
  const rect = current.getBoundingClientRect(), view = container.getBoundingClientRect()
  if (rect.top < view.top || rect.bottom > view.bottom) container.scrollTop += rect.top - view.top
}
watch([group, term], () => { if (list.value) list.value.scrollTop = 0 })
watch(() => props.active, reveal, { flush: 'post' })
onMounted(reveal)
</script>
