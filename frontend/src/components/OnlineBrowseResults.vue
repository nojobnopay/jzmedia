<template>
  <div>
    <div v-if="searched && !progressive && (hasUpdates || checkingUpdates || updateCheckError)" class="online-update-state">
      <span v-if="hasUpdates" class="online-update-notice" data-online-update-notice role="status"><span>内容有更新</span><JzButton data-online-apply-update :disabled="searching || applyingUpdates" :loading="applyingUpdates" @click="$emit('apply-update')">查看更新</JzButton></span>
      <span v-if="checkingUpdates" class="online-loading-label" data-online-background-refreshing role="status"><Spinner :size="16" />正在检查更新…</span>
      <span v-else-if="updateCheckError" data-online-refresh-check-error :title="updateCheckError" role="status">检查更新未完成，仍显示上次结果。</span>
    </div>
    <div v-if="searchError && results.length" class="online-refresh-error" role="status"><span>{{ searchError }} {{ progressive ? '已找到的内容仍可查看。' : '以下仍为上次结果。' }}</span><JzButton @click="$emit('retry')">重试</JzButton></div>
    <OnlineSkeleton v-if="searching && !results.length && !progressive" :label="loadedQuery || query.trim() ? '正在搜索' : '正在加载内容'" />
    <EmptyState v-else-if="searchError && !results.length" state="error" :title="progressive ? '搜索未完成' : '搜索失败'" :text="searchError" retry @retry="$emit('retry')" />
    <EmptyState v-else-if="!searched" state="empty" :title="selectedSource?.provider === 'open_catalog' ? '浏览开放样例目录' : '查找想看的内容'" :text="selectedSource?.provider === 'open_catalog' ? '点击“浏览目录”查看开放影片及许可。' : '输入片名，仅向当前选中的来源发起查询。'" />
    <template v-else>
      <div class="online-results-heading">
        <h2>{{ loadedQuery ? '搜索结果' : loadedCategoryName || '最近更新' }}<span v-if="loadedQuery && loadedCategoryName" class="online-results-year"> · {{ loadedCategoryName }}</span><span v-if="loadedYear" class="online-results-year"> · {{ loadedYear }} 年</span></h2>
        <span v-if="!progressive">{{ total }} 项</span>
        <span v-else data-online-search-progress role="status">{{ progressive.status === 'complete' ? `${progressive.total} 项` : `已找到 ${progressive.found} 项，尚未检索完` }}<span v-if="progressive.status !== 'complete'"> · 已检查 {{ progressive.scanned }} 条</span></span>
        <select v-if="!progressive && pageCount > 1 && pageCount <= 1000" :value="page" aria-label="跳转到结果页"
          data-online-page-jump :disabled="searching || !!searchError" @change="$emit('page', Number($event.target.value))">
          <option v-for="n in pageCount" :key="n" :value="n">{{ n }} / {{ pageCount }} 页</option>
        </select>
        <JzButton variant="ghost" icon="refresh" aria-label="刷新" :aria-describedby="checkedAt && !progressive ? 'online-checked-at' : undefined" data-online-refresh :loading="searching && !progressive" @click="$emit('refresh')"><span class="online-refresh-label">刷新<small v-if="checkedAt && !progressive" id="online-checked-at" data-online-checked-at :data-timestamp="checkedAt">上次检查 {{ checkedTime }}</small></span></JzButton>
      </div>
      <div v-if="blockedPoster" class="online-host-help" data-online-poster-help role="status">
        <p>部分海报使用的图片主机尚未获准访问。</p>
        <JzButton data-online-poster-repair :disabled="searching" @click="$emit('poster-check', blockedPoster)">检查海报主机</JzButton>
      </div>
      <p v-if="loadedQuery && loadedQuery !== query.trim()" class="online-search-term" data-online-search-term>搜索：{{ loadedQuery }}</p>
      <EmptyState v-if="!results.length && progressive && progressive.status !== 'complete'" :state="searching ? 'loading' : 'empty'" :title="searching ? '正在查找匹配内容' : '尚未找到匹配内容'" text="还有搜索结果尚未检索，可以继续查找或调整筛选条件。" />
      <EmptyState v-else-if="!results.length" state="no-results" title="没有找到相关内容" text="试试其他片名、清除筛选，或选择其他来源。">
        <JzButton v-if="filtered" icon="filter" data-online-empty-reset @click="$emit('reset-filters')">清空筛选</JzButton>
        <JzButton v-else-if="loadedQuery" icon="search" data-online-empty-query @click="$emit('reset-query')">{{ canBrowse && query.trim() === loadedQuery ? '清除搜索' : '修改搜索词' }}</JzButton>
        <JzButton v-else icon="refresh" @click="$emit('refresh')">刷新目录</JzButton>
      </EmptyState>
      <div v-else class="grid online-results" @keydown="movePosterFocus" :class="{ 'single-result': singleResult }">
        <OnlineCatalogCard v-for="item in results" :key="item.external_id" :item="item" :poster-generation="posterGeneration"
          :disabled="searching && !progressive" @detail="$emit('detail', $event)" />
      </div>
      <nav v-if="!progressive && pageCount > 1" class="online-pagination" aria-label="在线搜索分页"><JzButton icon="arrow-left" data-online-page-prev :loading="searching && lastQuery.page < page" :disabled="searching || !!searchError || page <= 1" @click="$emit('page', page - 1)">上一页</JzButton><span>第 {{ page }} / {{ pageCount }} 页</span><JzButton icon="forward" data-online-page-next :loading="searching && lastQuery.page > page" :disabled="searching || !!searchError || page >= pageCount" @click="$emit('page', page + 1)">下一页</JzButton></nav>
    </template>
    <div v-if="progressive && progressive.has_more" class="online-pagination">
      <JzButton data-online-search-more :loading="searching" @click="$emit('more')">{{ results.length ? '加载更多' : '继续检索' }}</JzButton>
    </div>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import { movePosterFocus } from '../posterFocus.js'
import JzButton from './JzButton.vue'
import EmptyState from './EmptyState.vue'
import OnlineSkeleton from './OnlineSkeleton.vue'
import OnlineCatalogCard from './OnlineCatalogCard.vue'
import Spinner from './Spinner.vue'
const props = defineProps(['filtered', 'canBrowse', 'searched', 'hasUpdates', 'searching', 'applyingUpdates', 'checkingUpdates', 'updateCheckError', 'checkedAt', 'checkedTime', 'searchError', 'results', 'loadedQuery', 'query', 'selectedSource', 'loadedCategoryName', 'loadedYear', 'total', 'posterGeneration', 'pageCount', 'lastQuery', 'page', 'progressive'])
const singleResult = computed(() => props.results.length === 1
  && (props.progressive ? props.progressive.status === 'complete' && props.progressive.total === 1 : props.total === 1))
const blockedPoster = computed(() => props.results.find(item => item.poster_host_blocked === true))
defineEmits(['reset-filters', 'reset-query', 'poster-check', 'apply-update', 'retry', 'refresh', 'detail', 'page', 'more'])
</script>
