<template>
  <section v-if="stats?.height" class="playback-quality" aria-label="当前播放数据">
    <dl>
      <div><dt>分辨率</dt><dd>{{ stats.width }} × {{ stats.height }}</dd></div>
      <div><dt>编码</dt><dd>{{ stats.codec || '未提供' }}</dd></div>
      <div><dt>帧率</dt><dd>{{ frameRate(stats) || '未提供' }}</dd></div>
      <div><dt>媒体码率<template v-if="mediaRate(stats)">（{{ rateBasis(stats) }}）</template></dt><dd>{{ mediaRate(stats) || '未提供' }}</dd></div>
      <div><dt>掉帧</dt><dd>{{ stats.total > 0 ? stats.dropped + ' / ' + stats.total : '未提供' }}</dd></div>
      <div><dt>可选画质</dt><dd>{{ stats.levels ? stats.levels + ' 档' : '未知' }}</dd></div>
    </dl>
    <p v-if="stats.engine === 'native-hls'">浏览器自动选择画质，无法手动固定档位。</p>
    <p v-else-if="stats.levels === 1">{{ cached ? '本地缓存只保留一档画质。' : '当前线路只有一档画质，想提高清晰度可尝试其他线路。' }}</p>
  </section>
</template>

<script setup>
import { frameRate, mediaRate, rateBasis } from '../mediaQuality.js'
defineProps({ stats: Object, cached: Boolean })
</script>

<style scoped>
.playback-quality { margin-block: var(--jz-gap-m); font-size: var(--jz-font-m); }
dl { display: grid; grid-template-columns: 1.45fr 1fr 1fr; gap: var(--jz-gap-s); margin: 0; }
dt { font-size: var(--jz-font-s); }
dt, p { color: var(--jz-text-dim); }
dd { margin: 0; font-variant-numeric: tabular-nums; }
p { margin: var(--jz-gap-s) 0 0; }
</style>
