<template>
  <label class="jz-autoplay" title="本地剧集播放结束后，按当前版本的集序继续播放。">
    <input type="checkbox" data-tv-autoplay :checked="enabled" @change="$emit('change', $event.target.checked)" />
    本地剧集连播（当前浏览器）
  </label>
</template>

<script setup>
defineProps({ enabled: Boolean })
defineEmits(['change'])
</script>
