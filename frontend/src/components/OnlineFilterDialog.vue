<template>
  <JzDialog title="筛选内容" close-label="取消并关闭筛选" @close="$emit('close')">
    <div class="online-class-dialog" data-online-categories-dialog>
      <OnlineYearFilter v-if="canFilterYear" ref="yearInput" deferred :year="year" :disabled="disabled" />
      <template v-if="tree.channels.length">
        <JzField id="online-category-query" label="查找分类"><template #default="field"><input :id="field.id" v-model="query" maxlength="80" autocomplete="off" placeholder="输入分类名称" data-online-category-query /></template></JzField>
        <p class="online-scope">{{ searching ? '在搜索结果中筛选，大类包含全部子分类。' : '综合条目与子分类分开浏览。' }}</p>
        <JzButton :aria-pressed="!selected" :disabled="disabled" @click="selected = ''">不限分类</JzButton>
        <EmptyState v-if="!channels.length" state="no-results" title="没有匹配的分类" text="换个分类名称试试。" />
        <section v-for="channel in channels" :key="channel.id" class="online-class-group" :aria-label="channel.name">
          <h3>{{ channel.name }}</h3>
          <div class="online-class-options" role="group" :aria-label="channel.name + '分类'">
            <JzButton v-if="channel.showRoot" :data-online-category="channel.id" :aria-pressed="selected === channel.id"
              :disabled="disabled" @click="selected = channel.id">{{ channel.children.length ? channel.name + (searching ? '全部' : '综合条目') : channel.name }}</JzButton>
            <JzButton v-for="category in channel.children" :key="category.id" :data-online-category="category.id"
              :aria-pressed="selected === category.id" :disabled="disabled" @click="selected = category.id">{{ category.name }}</JzButton>
          </div>
        </section>
      </template>
    </div>
    <template #footer>
      <JzButton variant="ghost" data-online-filters-cancel @click="$emit('close')">取消</JzButton>
      <JzButton variant="primary" :disabled="disabled" data-online-filters-apply @click="apply">应用筛选</JzButton>
    </template>
  </JzDialog>
</template>

<script setup>
import { computed, ref } from 'vue'
import { filterOnlineChannels } from '../onlineCategories.js'
import EmptyState from './EmptyState.vue'
import JzButton from './JzButton.vue'
import JzDialog from './JzDialog.vue'
import JzField from './JzField.vue'
import OnlineYearFilter from './OnlineYearFilter.vue'

const props = defineProps({
  tree: { type: Object, required: true }, categoryId: String, year: String,
  canFilterYear: Boolean, searching: Boolean, disabled: Boolean,
})
const emit = defineEmits(['apply', 'close'])
// Only the applied filters live outside the dialog. Closing drops all drafts.
const query = ref(''), selected = ref(props.categoryId)
const channels = computed(() => filterOnlineChannels(props.tree, query.value))
const yearInput = ref(null)
function apply() {
  if (props.disabled) return
  const value = yearInput.value ? yearInput.value.readYear() : ''
  if (value !== null) emit('apply', selected.value, value)
}
</script>
