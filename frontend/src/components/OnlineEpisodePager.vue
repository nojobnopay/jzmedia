<template>
  <nav ref="nav" class="online-episode-pager" :aria-label="cache ? '缓存选集分页' : '播放条目分页'">
    <JzButton aria-label="上一页" :disabled="busy || position <= 0" @click="change(groups[position - 1])">
      <AppIcon name="chevron-left" :size="16" /><span>上一页</span>
    </JzButton>
    <select :aria-label="cache ? '缓存条目范围' : '条目范围'" :value="String(index)" :disabled="busy"
      :data-online-entry-group="cache ? undefined : ''" :data-online-cache-group="cache ? '' : undefined"
      @change="change(groups.find(group => String(group.index) === $event.target.value))">
      <option v-for="group in groups" :key="group.index" :value="String(group.index)">{{ group.label }}</option>
    </select>
    <JzButton aria-label="下一页" :disabled="busy || position >= groups.length - 1" @click="change(groups[position + 1])">
      <span>下一页</span><AppIcon name="chevron-right" :size="16" />
    </JzButton>
    <span class="online-episode-page-count" aria-live="polite">{{ position + 1 }} / {{ groups.length }} 页</span>
  </nav>
</template>

<script setup>
import { computed, ref } from 'vue'
import AppIcon from './AppIcon.vue'
import JzButton from './JzButton.vue'

const props = defineProps({
  groups: { type: Array, required: true },
  index: { type: Number, required: true },
  busy: Boolean,
  cache: Boolean,
})
const emit = defineEmits(['change'])
const nav = ref(null)
// The range ID stays in provider order even when the displayed list is reversed.
const position = computed(() => props.groups.findIndex(group => group.index === props.index))
function change(group) {
  if (props.busy || !group || group.index === props.index) return
  const bar = nav.value
  const top = bar?.closest?.('.jz-dialog-body')?.getBoundingClientRect().top ?? 0
  if (bar?.getBoundingClientRect?.().top <= top + 1) {
    bar.parentElement.scrollIntoView({ block: 'start', behavior: 'instant' })
  }
  emit('change', group.index)
}
</script>
