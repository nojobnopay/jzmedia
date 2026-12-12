<template>
  <section class="live-guide" aria-label="频道列表" @keydown="navigate">
    <div class="live-actions">
      <label class="live-search">
        <AppIcon name="search" />
        <input ref="search" v-model="term" type="search" aria-label="搜索频道" placeholder="搜索频道或台号" maxlength="100" />
      </label>
      <span class="live-count">{{ rows.length + visiblePages.length }} 个频道</span>
      <slot name="tools" />
    </div>
    <slot name="feedback" />
    <div class="live-columns">
      <div ref="rail" class="live-groups" role="group" aria-label="频道分类">
        <JzButton v-for="name in categories" :key="name" variant="ghost"
          :aria-pressed="group === name" @click="group = name">{{ name }}</JzButton>
      </div>
      <div ref="list" class="live-list" :style="{ '--live-number-width': numberWidth }" @focusin="remember">
        <EmptyState v-if="!rows.length && !visiblePages.length" state="no-results" :title="term ? '没有匹配的频道' : group === '收藏' ? '还没有收藏频道' : group === '最近' ? '暂无观看记录' : '此分类暂无频道'"
          :text="term ? '试试别的关键词或分类。' : '可以在全部频道中选台。'">
          <JzButton @click="term = ''; group = '全部'">查看全部</JzButton>
        </EmptyState>
        <div v-for="row in rows" :key="row.id">
          <JzButton class="live-row" variant="ghost" :data-channel="row.id" :title="row.name"
            :aria-current="row.id === active ? 'true' : undefined" @click="$emit('select', row)">
            <span class="live-number">{{ String(row.number).padStart(2, '0') }}</span>
            <span class="live-name">{{ row.name }}</span>
            <AppIcon v-if="row.favorite" class="live-favorite" name="heart-filled" :size="15" />
            <span v-if="playing && row.id === active" class="live-playing">
              <AppIcon name="play" :size="16" /><span>正在看</span>
            </span>
            <span v-else-if="!row.lines.some(l => l.available)" class="live-availability">尝试播放</span>
            <span v-else-if="showAll && row.lines.length > 1" class="live-availability">{{ row.lines.length }} 线</span>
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
        <section v-if="visiblePages.length" class="live-pages" aria-label="官网直播">
          <p>官网将在新标签页打开，当前直播会停止。</p>
          <a v-for="page in visiblePages" :key="page.url" :href="page.url" :data-channel="page.url" target="_blank" rel="noopener noreferrer"
            @click="$emit('external')" @auxclick.middle="$emit('external')">
            <span class="live-name">{{ page.name }}<small v-if="page.host" class="live-page-host" dir="ltr">{{ page.host }}</small></span>
            <span>前往官网</span>
          </a>
        </section>
      </div>
    </div>
  </section>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { groups, pagesIn } from '../livePlayback.js'
import { lineResult } from '../liveCatalog.js'
import AppIcon from './AppIcon.vue'
import JzButton from './JzButton.vue'
import EmptyState from './EmptyState.vue'

const props = defineProps({ active: String, playing: Boolean, rows: Array, pages: Array, showAll: Boolean, probing: String })
defineEmits(['select', 'probe', 'external'])
const group = defineModel('group')
const term = defineModel('term')
const search = ref(null), rail = ref(null), list = ref(null)
const categories = computed(() => props.pages.length ? [...groups, '官网直播'] : groups)
const visiblePages = computed(() => pagesIn(props.pages, group.value, term.value))
const numberWidth = computed(() => props.rows.reduce((width, row) => Math.max(width, String(row.number).length), 2) + 'ch')
const lastFocused = new Map()

function remember({ target }) {
  if (target.dataset.channel) lastFocused.set(group.value, target.dataset.channel)
}
function channelTarget() {
  const id = lastFocused.get(group.value)
  return (id && list.value.querySelector(`[data-channel="${window.CSS.escape(id)}"]`)) ||
    list.value.querySelector('[aria-current]') || list.value.querySelector('button, a')
}
function focusList() { channelTarget()?.focus() }
defineExpose({ focusList })

// Arrow keys inside the guide browse without interrupting playback. Enter and
// Space use the native button action, links keep their usual Enter behavior.
function navigate(event) {
  const { key, target } = event
  if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || event.isComposing) return
  if (target === search.value) {
    if (key !== 'ArrowDown') return
    event.preventDefault()
    focusList()
    return
  }
  const inRail = rail.value.contains(target)
  if (!inRail && !list.value.contains(target)) return
  if (key === 'ArrowLeft' || key === 'ArrowRight') {
    event.preventDefault()
    if (inRail && key === 'ArrowRight') focusList()
    if (!inRail && key === 'ArrowLeft') rail.value.querySelector('[aria-pressed="true"]')?.focus()
    return
  }
  if (!['ArrowUp', 'ArrowDown', 'Home', 'End'].includes(key)) return
  event.preventDefault()
  const column = inRail ? rail.value : list.value
  const items = [...column.querySelectorAll('button:not(:disabled), a')]
  const index = items.indexOf(target)
  if (key === 'ArrowUp' && index === 0) {
    search.value.focus()
    return
  }
  const next = { Home: 0, End: items.length - 1, ArrowUp: index - 1, ArrowDown: index + 1 }[key]
  items[next]?.focus()
  if (inRail && items[next]) group.value = categories.value[next]
}
function reveal(container, target) {
  if (!target) return
  const rect = target.getBoundingClientRect(), view = container.getBoundingClientRect()
  if (rect.top < view.top) container.scrollTop += rect.top - view.top
  else if (rect.bottom > view.bottom) container.scrollTop += rect.bottom - view.bottom
}
function showCurrent() { reveal(list.value, list.value.querySelector('[aria-current]')) }
watch([group, term], () => { list.value.scrollTop = 0 }, { flush: 'post' })
watch(() => props.active, showCurrent, { flush: 'post' })
onMounted(() => {
  showCurrent()
  reveal(rail.value, rail.value.querySelector('[aria-pressed="true"]'))
})
</script>
