<template>
  <div class="browse-toolbar" :class="{ 'browse-toolbar--embedded': embedded }" role="search" :aria-label="label">
    <div class="q-wrap" :class="{ 'q-smart': aiOpen, 'q-clearable': clearable && !aiOpen }">
      <input ref="input" :id="inputId || id + '-input'" name="q" :value="modelValue" :aria-label="label" :placeholder="placeholder" :maxlength="maxlength"
        :disabled="disabled" :aria-busy="loading || undefined"
        :role="suggestionsEnabled ? 'combobox' : undefined" :aria-autocomplete="suggestionsEnabled ? 'list' : undefined"
        :aria-expanded="suggestionsEnabled ? suggestOpen : undefined"
        :aria-controls="suggestionsEnabled ? id + '-suggestions' : undefined" :aria-activedescendant="activeOption" autocomplete="off"
        @input="onInput" @compositionstart="onComposition(true, $event)" @compositionend="onComposition(false, $event)"
        @keyup.enter="onEnter"
        @keydown.down="moveSuggestion($event, 1)" @keydown.up="moveSuggestion($event, -1)"
        @keydown.esc="closeSuggestions" @keydown.enter="markEnter" @blur="$emit('blur')" />
      <JzButton class="search-submit" :variant="aiOpen ? 'primary' : 'ghost'" :icon-only="!aiOpen" :aria-label="submitLabel || label" :disabled="disabled || searchDisabled" :loading="loading" @click="$emit('search')"><AppIcon v-if="!loading" :name="aiOpen ? 'ai' : 'search'" :size="19" /><span v-if="aiOpen">{{ submitLabel }}</span></JzButton>
      <JzButton v-if="clearable && !aiOpen && (modelValue || submitted)" class="search-clear" variant="ghost" icon-only icon="close"
        aria-label="清除搜索" :disabled="disabled || loading" @click="clear" />
      <ul v-if="suggestionsEnabled" v-show="suggestOpen" :id="id + '-suggestions'" class="suggest" role="listbox" :aria-label="label + '建议'">
        <li v-if="suggestNoMatch" class="s-empty" role="presentation">无匹配</li>
        <li v-if="suggestItems.length" class="s-head" role="presentation">{{ itemHeading }}</li>
        <li v-for="(item, i) in suggestItems" :id="optionId(i)" :key="'item-' + item.id"
          role="option" :aria-selected="suggestIdx === i" :class="{ on: suggestIdx === i }"
          @mousedown.prevent="$emit('pick-item', item)" @mouseenter="$emit('hover', i)">
          <span class="s-title">{{ item.title }}</span><span v-if="item.year" class="s-year">({{ item.year }})</span>
        </li>
        <li v-if="suggestPersons.length" class="s-head" role="presentation">{{ personHeading }}</li>
        <li v-for="(person, j) in suggestPersons" :id="optionId(suggestItems.length + j)"
          :key="'person-' + (person.tmdb_id || person.name)" role="option"
          :aria-selected="suggestIdx === suggestItems.length + j" :class="{ on: suggestIdx === suggestItems.length + j }"
          @mousedown.prevent="$emit('pick-person', person)" @mouseenter="$emit('hover', suggestItems.length + j)">
          <span class="s-title">{{ person.name }}</span><span class="s-year">库内 {{ person.count }} 部</span>
        </li>
      </ul>
    </div>
    <slot v-if="!aiOpen" name="filters">
      <JzButton class="browse-tool" :aria-expanded="filtersOpen && !filtersDisabled" :aria-controls="filtersId" :disabled="filtersDisabled" @click="$emit('update:filtersOpen', !filtersOpen)">
        筛选<span v-if="activeCount"> · {{ activeCount }}</span><AppIcon :name="filtersOpen ? 'chevron-up' : 'chevron-down'" :size="16" />
      </JzButton>
    </slot>
    <JzButton v-if="aiEnabled" :icon="aiOpen ? 'search' : 'ai'" class="browse-tool" variant="ghost" :aria-expanded="aiOpen" :aria-controls="id + '-ai'" @click="$emit('update:aiOpen', !aiOpen)">{{ aiOpen ? '普通搜索' : '智能搜索' }}</JzButton>
    <slot />
  </div>
</template>
<script setup>
import { computed, ref } from 'vue'
import JzButton from './JzButton.vue'
import AppIcon from './AppIcon.vue'

const props = defineProps({
  id: { type: String, required: true },
  inputId: { type: String, default: '' },
  modelValue: { type: String, default: '' },
  label: { type: String, required: true },
  placeholder: { type: String, default: '' },
  submitLabel: { type: String, default: '' },
  maxlength: { type: Number, default: undefined },
  itemHeading: { type: String, default: '影片' },
  personHeading: { type: String, default: '演员' },
  suggestionsEnabled: { type: Boolean, default: true },
  loading: Boolean,
  clearable: Boolean,
  submitted: { type: String, default: '' },
  disabled: Boolean,
  searchDisabled: Boolean,
  embedded: Boolean,
  suggestOpen: { type: Boolean, default: false },
  suggestNoMatch: { type: Boolean, default: false },
  suggestItems: { type: Array, default: () => [] },
  suggestPersons: { type: Array, default: () => [] },
  suggestIdx: { type: Number, default: -1 },
  filtersId: { type: String, default: 'browse-filters' },
  filtersOpen: { type: Boolean, default: false },
  filtersDisabled: { type: Boolean, default: false },
  aiOpen: { type: Boolean, default: false },
  aiEnabled: { type: Boolean, default: true },
  activeCount: { type: Number, default: 0 },
})
const emit = defineEmits(['update:modelValue', 'update:filtersOpen', 'update:aiOpen', 'input', 'compositionstart', 'clear',
  'compositionend', 'enter', 'move', 'close', 'blur', 'pick-item', 'pick-person', 'hover', 'search'])
const input = ref(null)
function clear() {
  input.value?.focus?.({ preventScroll: true })
  emit('clear')
}
function optionId(index) { return props.id + '-option-' + index }
const activeOption = computed(() => props.suggestionsEnabled && props.suggestOpen && props.suggestIdx >= 0
  && props.suggestIdx < props.suggestItems.length + props.suggestPersons.length ? optionId(props.suggestIdx) : undefined)
function onInput(event) {
  emit('update:modelValue', event.target.value)
  emit('input', event)
}
let composing = false, composingEnter = false
function onComposition(active, event) {
  composing = active
  emit(active ? 'compositionstart' : 'compositionend', event)
}
function markEnter(event) { composingEnter = composing || event.isComposing || event.keyCode === 229 }
function onEnter(event) {
  // Composition can end between keydown and keyup when Enter accepts a Chinese candidate.
  const acceptedCandidate = composingEnter || composing || event.keyCode === 229
  composingEnter = false
  if (!acceptedCandidate && !props.disabled && !props.searchDisabled && !props.loading && !event.isComposing) emit('enter', event)
}
function moveSuggestion(event, direction) {
  if (!props.suggestionsEnabled) return
  event.preventDefault()
  emit('move', direction)
}
function closeSuggestions(event) {
  if (!props.suggestionsEnabled) return
  event.stopPropagation()
  emit('close')
}
</script>
<style scoped>
.browse-toolbar { display: flex; gap: var(--jz-gap-s); flex-wrap: wrap; align-items: center; margin-bottom: var(--jz-gap-l); }
.q-wrap { position: relative; flex: 1 1 280px; max-width: 520px; min-width: 0; }
.q-wrap input { width: 100%; box-sizing: border-box; min-height: var(--jz-control-current); padding-right: 50px; background: var(--jz-surface); }
.search-submit, .search-clear { position: absolute; right: 0; top: 0; min-width: var(--jz-control-current); padding: var(--jz-gap-s); border-radius: 0 var(--jz-radius-s) var(--jz-radius-s) 0; }
.q-clearable input { padding-left: calc(var(--jz-control-current) + var(--jz-gap-xs)); }
.q-clearable:not(:has(.search-clear)) input { padding-right: var(--jz-gap-m); }
.q-clearable .search-submit { left: 0; right: auto; border-radius: var(--jz-radius-s) 0 0 var(--jz-radius-s); }
.q-smart { max-width: 760px; }
.q-smart input { padding-inline-end: 110px; }
.q-smart .search-submit { padding-inline: var(--jz-gap-m); }
.browse-tool[aria-expanded="true"] { background: var(--jz-selected); border-color: var(--jz-accent); color: var(--jz-text); }
.suggest { position: absolute; top: calc(100% + var(--jz-gap-xs)); inset-inline: 0; z-index: 60; list-style: none; margin: 0; padding: var(--jz-gap-xs) 0; max-height: 320px; overflow: auto; background: var(--jz-surface); border: 1px solid var(--jz-border-strong); border-radius: var(--jz-radius-m); }
.suggest li { padding: var(--jz-gap-s) var(--jz-gap-m); cursor: pointer; display: flex; gap: var(--jz-gap-xs); align-items: baseline; overflow-wrap: anywhere; }
.suggest li.on { background: var(--jz-surface-3); }
.suggest .s-head, .suggest .s-empty { color: var(--jz-text-dim); font-size: var(--jz-font-s); cursor: default; }
.s-title { color: var(--jz-text); }
.s-year { color: var(--jz-text-dim); font-size: var(--jz-font-s); }
@media (max-width: 700px) {
  .browse-toolbar { gap: var(--jz-gap-xs); margin-bottom: var(--jz-gap-m); }
  .q-wrap { flex: 1 1 100%; max-width: none; }
  .browse-tool { padding-inline: var(--jz-gap-m); }
}
.browse-toolbar--embedded { margin: 0; }
</style>
