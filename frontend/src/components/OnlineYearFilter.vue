<template>
  <div class="online-year-controls">
    <JzField id="online-year" label="年份"><template #default="field"><select :id="field.id" :value="yearChoice" :disabled="disabled" data-online-year @change="choose($event.target.value)"><option value="">全部年份</option><option v-for="value in recentYears" :key="value" :value="value">{{ value }} 年</option><option value="custom">其他年份…</option></select></template></JzField>
    <form v-if="yearChoice === 'custom'" class="online-custom-year" data-online-year-form @submit.prevent="submit">
      <JzField id="online-year-custom" label="指定年份" :error="customYearError"><template #default="field"><input ref="input" :id="field.id" v-model="customYear" inputmode="numeric" maxlength="4" autocomplete="off" placeholder="如 2018" :disabled="disabled" :aria-invalid="field.invalid || undefined" :aria-describedby="field.describedby" data-online-year-custom @input="customYearError = ''" /></template></JzField>
      <JzButton v-if="!deferred" type="submit" :disabled="disabled">应用年份</JzButton>
    </form>
  </div>
</template>

<script setup>
import { ref, watch } from 'vue'
import { validOnlineYear } from '../onlineCategories.js'
import JzField from './JzField.vue'
import JzButton from './JzButton.vue'

const props = defineProps({ year: { type: String, required: true }, disabled: Boolean, deferred: Boolean })
const emit = defineEmits(['apply'])
const recentYears = Array.from({ length: 6 }, (_, index) => String(new Date().getFullYear() - index))
const input = ref(null), yearChoice = ref(''), customYear = ref(''), customYearError = ref('')
function reset(value) {
  yearChoice.value = value && !recentYears.includes(value) ? 'custom' : value
  customYear.value = value
  customYearError.value = ''
}
watch(() => props.year, reset, { immediate: true })

function choose(value) {
  if (props.disabled) return
  yearChoice.value = value
  customYearError.value = ''
  if (value !== 'custom') submit()
}
function readYear() {
  const value = yearChoice.value === 'custom' ? customYear.value : yearChoice.value
  if (!validOnlineYear(value) || yearChoice.value === 'custom' && !value) {
    customYearError.value = '请输入 1000 至 9999 的四位年份'
    input.value?.focus?.()
    return null
  }
  return value
}
function submit() {
  if (props.disabled || props.deferred) return
  const value = readYear()
  if (value === null) return
  reset(value)
  emit('apply', value)
}
defineExpose({ readYear })
</script>
