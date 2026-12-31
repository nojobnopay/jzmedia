<template>
  <div class="browse-page online-page">
    <header v-show="browseVisible" class="browse-heading online-heading"><h1>在线</h1><router-link v-if="aiNavigationContext(route.path)" :to="aiNavigationContext(route.path).origin" class="manage-link">返回片单</router-link><div class="online-heading-actions"><JzButton v-if="safeMode" variant="ghost" icon="download" data-online-cache-open @click="showCache()">本地缓存</JzButton><JzButton v-if="safeMode" variant="ghost" icon="history" data-online-records-open @click="showRecords()">我的记录</JzButton><router-link v-if="!isChildren" class="manage-link" to="/settings?sec=sec-online">管理视频源</router-link></div></header>
    <EmptyState v-if="isChildren" state="empty" title="儿童模式暂不支持在线内容" text="切换观看模式后再浏览。" />
    <template v-else-if="safeMode">
      <p v-if="stateNotice" class="online-state-notice" data-online-state-notice role="status">{{ stateNotice }}</p>
      <div v-if="((searching && results.length && browseVisible) || (libraryLoading && libraryRows.length && recordsVisible)) && !categoriesOpen && !hostDialog && !playing" class="online-loading-feedback" data-online-loading-feedback role="status" aria-live="polite" aria-atomic="true"><Spinner :size="20" /><span>{{ recordsVisible ? '正在更新观看记录…' : browseLoadingText }}</span></div>
      <div v-if="nextLoading" class="online-next-state" data-online-next-loading role="status"><span class="online-loading-label"><Spinner :size="20" />正在读取下一集…</span><JzButton @click="cancelNext">取消连续播放</JzButton></div>
      <template v-if="loadingSources && !cacheContext"><OnlineSkeleton v-if="pageView === 'browse'" label="正在加载视频源" /></template>
      <EmptyState v-else-if="sourcesError && !cacheContext" state="error" title="视频源加载失败" :text="sourcesError" retry @retry="loadSources" />
      <EmptyState v-else-if="!enabled && !cacheContext" state="empty" title="在线点播尚未启用" text="在设置中启用在线点播并添加视频源；已有记录仍会保留。"><router-link to="/settings?sec=sec-online">打开在线视频源设置</router-link></EmptyState>
      <EmptyState v-else-if="!sources.length && !cacheContext" state="empty" title="还没有可用的视频源" text="从来源目录选择视频源，即可浏览和搜索；也支持添加自定义接口。"><router-link to="/settings?sec=sec-online">添加视频源</router-link></EmptyState>
      <template v-else>
        <div v-show="browseVisible" ref="browseTools" class="online-browse-tools" data-online-browse-tools>
        <form class="online-search" data-online-search aria-label="搜索在线视频" @submit.prevent="(!searching || searchProgress) && search(1)">
          <JzField id="online-source" label="视频源"><template #default="field"><select ref="sourceSelect" :id="field.id" v-model="sourceId" data-online-source :disabled="loadingSources" @change="sourceChanged"><option v-for="source in sources" :key="source.id" :value="source.id">{{ source.name }}</option></select></template></JzField>
          <BrowseToolbar id="online-search" input-id="online-query" :maxlength="100" embedded v-model="query" label="搜索在线视频" placeholder="搜索电影或剧集" :suggestions-enabled="false" :ai-enabled="false" :clearable="canBrowse" :submitted="loadedQuery" @clear="clearSearch" :disabled="loadingSources || !sourceId" :search-disabled="!canSearch" :loading="searching && !searchProgress" @search="search(1)"><template #filters><span /></template></BrowseToolbar>
          <details class="online-connection"><summary>连接状态</summary><div class="online-health" data-online-health><span>目录：{{ healthLoading ? '读取中' : health ? onlineHealthLabel(health.purposes?.api) : healthError || '尚未使用' }}</span><span>播放：{{ healthLoading ? '读取中' : health ? onlineHealthLabel(health.purposes?.media) : healthError || '尚未使用' }}</span><JzButton variant="ghost" :loading="healthLoading" @click="loadHealth">刷新状态</JzButton><small>卡顿时可在来源网络设置中尝试代理。</small></div></details>
        </form>
        <section v-if="categories.length || canFilterYear && !searchFiltersUnavailable" class="online-discovery-filters" :class="{ 'online-year-only': !categories.length }" aria-label="目录分类与年份">
          <nav class="online-channels" aria-label="内容频道">
            <JzButton v-if="categories.length" variant="tab" :aria-pressed="!channelId && !loadedQuery" :disabled="searching && !searchProgress" data-online-channel="" @click="selectChannel('')">发现</JzButton>
            <JzButton v-for="channel in mainChannels" :key="channel.id" variant="tab" :data-online-channel="channel.id" :data-online-category="!channel.children.length ? channel.id : undefined" :aria-pressed="channelId === channel.id && (!loadedQuery || canSearchFilters)" :disabled="filtersDisabled" @click="selectChannel(channel.id)">{{ channel.label }}</JzButton>
            <JzButton id="online-filters" variant="ghost" icon="filter" data-online-categories-open aria-haspopup="dialog"
              :aria-expanded="categoriesOpen" :disabled="searchFiltersUnavailable" @click="openCategories">筛选</JzButton>
          </nav>
          <div v-if="selectedChannel?.children.length" class="online-subcategories" role="group" :aria-label="selectedChannel.label + '分类'">
            <JzButton :data-online-category="selectedChannel.id" :aria-pressed="categoryId === selectedChannel.id" :disabled="filtersDisabled" @click="selectCategory(selectedChannel.id, committedQuery ? 'descendants' : 'exact')">{{ selectedChannel.name }}{{ committedQuery && canSearchFilters ? '全部' : '综合条目' }}</JzButton>
            <JzButton v-for="category in quickCategories" :key="category.id" :data-online-category="category.id" :aria-pressed="categoryId === category.id" :disabled="filtersDisabled" @click="selectCategory(category.id)">{{ category.name }}</JzButton>
            <JzButton v-if="selectedChannel.children.length > quickCategories.length" variant="ghost" @click="openCategories">更多分类</JzButton>
          </div>
        </section>
        <p v-if="searchFiltersUnavailable" class="online-category-hint" data-online-search-filter-unavailable>当前视频源暂未开放搜索结果筛选；清除搜索词后可浏览分类与年份。</p>
        <OnlineYearFilter v-if="canFilterYear && !categoriesOpen" :key="sourceId" class="online-year-inline" :year="year"
          :disabled="filtersDisabled" @apply="selectCategory(categoryId, searchCategoryScope, $event)" />
        <BrowseFilterSummary class="online-filter-summary" :chips="filterChips" fallback-id="online-filters" :inert="filtersDisabled || undefined"
          :data-online-category-current="categoryId ? '' : undefined" @remove="removeFilter" @clear="selectCategory('', 'exact', '')" />
        <p v-if="!committedQuery && selectedChannel?.children.length && categoryId === selectedChannel.id" class="online-category-hint">综合条目与子分类分别显示，打开“筛选”可选择子分类。</p>
        <OnlineContinueRow v-if="!loadedQuery && !loadedCategoryId && !loadedYear" :rows="continueCards" :loading="continueLoading" :error="continueError" :disabled="loadingSources || !!sourcesError" :starting="starting" :reason-label="availabilityReason" @detail="openSaved($event, false)" @resume="openSaved($event, true)" @retry="loadContinue" @expired="renewPosters('browse')" @all="showRecords('continue')" />
        <OnlineFilterDialog v-if="categoriesOpen" :tree="categoryTree" :category-id="categoryId" :year="year"
          :can-filter-year="canFilterYear" :searching="!!committedQuery && canSearchFilters"
          :disabled="filtersDisabled" @close="categoriesOpen = false" @apply="applyDialogFilters" />
        <p v-if="selectedSource?.provider === 'open_catalog'" class="online-discovery-note">Blender 开放影片</p>
        </div>
        <div v-if="detailLoading"><JzButton variant="ghost" icon="arrow-left" @click="backToResults">{{ detailReturnLabel }}</JzButton><OnlineSkeleton variant="detail" label="正在加载详情" /></div>
        <EmptyState v-else-if="detailError" state="error" title="详情加载失败" :text="detailError" retry @retry="retryDetail"><JzButton @click="backToResults">{{ detailReturnLabel }}</JzButton></EmptyState>
        <section v-else-if="detail" ref="detailRoot" class="online-detail" data-online-detail>
          <JzButton variant="ghost" icon="arrow-left" @click="backToResults">{{ detailReturnLabel }}</JzButton>
          <header class="online-detail-heading" data-online-detail-heading>
            <OnlineArtwork ref="detailPoster" :path="detail.poster_path" :title="detail.item.title" class="online-artwork" />
            <MediaBackdrop>
              <img v-if="detailPoster?.readyImage" class="online-poster-glow" :src="detailPoster.readyImage" alt="" />
              <OnlineArtwork v-if="detailBackdrop" class="online-backdrop-art" :path="detailBackdrop" title="" compact />
            </MediaBackdrop>
            <div class="online-detail-summary">
              <h2 ref="detailTitle" tabindex="-1">{{ detail.item.title }}</h2>
              <div class="online-detail-meta">
                <p class="online-eyebrow">{{ detail.source.name }} · {{ detail.category || (detail.item.kind === 'tv' ? '剧集' : '电影') }}</p>
                <p v-if="detail.year || detail.area || detail.language" class="online-year">{{ [detail.year, detail.area, detail.language].filter(Boolean).join(' · ') }}</p>
              </div>
              <OnlineMetrics :metrics="onlineMetrics(detail)" part="detail" />
              <div class="online-detail-meta">
                <p v-if="detail.remarks" class="online-detail-status" data-online-detail-status>{{ detail.remarks }}</p>
                <ul v-if="detailGenres.length" class="online-genre-tags" aria-label="题材"><li v-for="genre in detailGenres" :key="genre">{{ genre }}</li></ul>
              </div>
              <p v-if="lastEntry" class="online-last-watched" data-online-last-watched>
                <AppIcon name="history" :size="16" />
                <span>{{ itemState.last_progress.completed ? '上次已看完' : '上次观看' }}：{{ lastLine?.label }}<span v-if="detail.item.kind === 'tv'"> · {{ lastEntry.label }}</span><span v-if="!itemState.last_progress.completed"> · {{ fmt(itemState.last_progress.position) }}</span></span>
                <JzButton v-if="lastEntry.identity.line_id !== lineId" variant="ghost" data-online-detail-locate-last :disabled="starting || itemStateLoading || nextLoading" @click="locateLastEntry">定位上次观看</JzButton>
              </p>
              <p v-else-if="itemStateLoading" class="online-scope online-loading-label" data-online-detail-state-loading role="status"><Spinner :size="16" />正在读取观看记录…</p>
            </div>
            <div class="online-detail-actions">
              <JzButton variant="primary" icon="play" data-online-primary-play :data-online-detail-resume="primaryIsResume ? '' : undefined" :disabled="!primaryEntry || itemStateLoading || starting || nextLoading || cacheContext && !enabled" :loading="itemStateLoading || starting" @click="play(primaryEntry)">{{ primaryPlayLabel }}</JzButton>
              <JzButton :data-online-favorite="detail.item.id" :icon="itemState?.favorite ? 'heart-filled' : 'heart'" :disabled="!itemState || mutationBusy.has(detail.item.id)" @click="favoriteDetail">{{ itemState?.favorite ? '取消收藏' : '收藏' }}</JzButton>
              <!-- Keep the trigger focused during the preflight read so Escape can return to it. -->
              <JzButton v-if="selectedLine || isMovie" icon="download" :aria-busy="refreshingCache || undefined" :aria-disabled="refreshingCache || undefined"
                :disabled="itemStateLoading || starting || nextLoading || retryingLine || !enabled || isMovie && !movieEntry" data-online-cache-create @click="openCacheDialog">
                {{ movieCache ? '查看本地缓存' : isMovie ? '缓存电影' : '缓存剧集' }}
              </JzButton>
            </div>
          </header>
          <p v-if="detailCached" class="online-scope online-cache-snapshot" data-online-cache-detail-note><span>本地缓存 · {{ isMovie ? '资料与线路' : '资料与集序' }}来自保存时的快照。</span>
            <JzButton variant="ghost" :disabled="!enabled || starting || nextLoading" data-online-live-episodes @click="openNetworkEpisodes()">{{ isMovie ? '联网查看线路' : '联网查看分集' }}</JzButton>
            <JzButton variant="ghost" icon="refresh" :loading="refreshingCache" :disabled="retryingLine" @click="refreshDetailCache">刷新缓存状态</JzButton>
          </p>
          <p v-if="cacheRefreshError" class="online-scope" role="status">{{ cacheRefreshError }}
            <JzButton v-if="!detailCached" variant="ghost" icon="refresh" :loading="refreshingCache" :disabled="retryingLine" @click="refreshDetailCache">刷新缓存状态</JzButton>
          </p>
          <p v-if="cacheContext && !enabled" class="online-scope" role="status">在线点播已关闭，可删除缓存；重新启用后观看。</p>
          <p v-if="selectedLine && !primaryEntry && !itemStateLoading" class="online-scope" data-online-no-playable role="status">当前线路暂无可直接播放或缓存的内容，请选择其他{{ detail.lines.length > 1 ? '线路' : '视频源' }}。</p>
          <div v-if="needsHostUpdate || detailPosterBlocked" class="online-host-help" data-online-host-help role="status">
            <p>{{ needsHostUpdate ? (detailPosterBlocked ? '部分分集和海报使用的主机尚未获准访问。' : '此来源使用了尚未允许的播放主机。') : '这张海报使用的图片主机尚未获准访问。' }}</p>
            <JzButton data-online-host-repair @click="openHostDialog(false)">{{ needsHostUpdate ? '检查媒体主机' : '检查海报主机' }}</JzButton>
          </div>
          <section class="online-play-selection" aria-label="线路与选集">
            <OnlineEpisodes v-if="selectedLine" ref="episodePicker" :item-key="detail.item.id" :line-id="lineId" :kind="detail.item.kind"
              :entries="selectedLine.entries" :cache-lookup="detailCacheLookup" :playback-disabled="cacheContext && !enabled"
              :busy="starting || itemStateLoading || nextLoading" :current-identity="playing?.identity || null"
              :last-identity="lastEntry?.identity || null" :last-progress="itemState?.last_progress"
              :reason-label="unsupportedReason" @play="play($event)">
              <template #lines>
                <div class="online-lines" role="group" aria-label="播放线路">
                  <JzButton v-for="line in detail.lines" :key="line.id" variant="tab" :data-online-line="line.id"
                    :aria-pressed="line.id === lineId" @click="selectLine(line.id)">{{ line.label }}</JzButton>
                </div>
                <label v-if="!isMovie" class="jz-autoplay online-autoplay" title="按当前来源和线路的原始顺序连播，不跳过片尾，不跨季。">
                  <input v-model="autoplay" type="checkbox" data-online-autoplay @change="autoplayChanged" />
                  <span>在线连播<span class="online-autoplay-scope">（当前浏览器）</span></span>
                </label>
              </template>
              <template #status>
                <OnlineCacheProgress v-if="activeDownload" :entry="activeDownload" />
                <p v-else-if="queuedDownload" class="online-scope" role="status">等待缓存 · {{ isMovie ? queuedDownload.line_label : queuedDownload.label }}，关闭网页后会继续。</p>
                <JzButton v-if="enabled && failedOnLine.length" icon="refresh" :disabled="starting || nextLoading || refreshingCache" :loading="retryingLine"
                  data-online-cache-retry="line" @click="retryLine">重试本线路失败项（{{ failedOnLine.length }}）</JzButton>
                <p v-if="retryResult" class="online-cache-result" role="status" data-online-retry-result>{{ retryResult }}</p>
              </template>
            </OnlineEpisodes>
            <EmptyState v-else state="empty" title="此来源暂无可播放线路" :text="isMovie ? '无法缓存这部电影，请选择其他视频源或稍后重新查询。' : '选择其他来源或稍后重新查询。'" />
          </section>
          <section v-if="detail.description || detailMetadata.length || detail.attribution?.length" class="online-detail-info" aria-label="影片资料" data-online-detail-info>
            <template v-if="detail.description"><h3>简介</h3><MediaOverview :key="detail.item.id" :text="detail.description" :lines="3" /></template>
            <details v-if="detailMetadata.length" class="online-more-metadata" data-online-detail-metadata><summary>演员与更多资料</summary><dl class="online-detail-metadata" data-online-metadata><div v-for="row in detailMetadata" :key="row.label"><dt>{{ row.label }}</dt><dd>{{ row.value }}</dd></div></dl></details>
            <div v-if="detail.attribution?.length" class="online-attribution"><span>内容来源与许可</span><a v-for="credit in detail.attribution" :key="credit.url" :href="safeAttribution(credit.url)" target="_blank" rel="noopener noreferrer">{{ credit.label }}</a></div>
          </section>
          <section v-if="relatedLoading || relatedError || relatedDeferred || relatedGroups.length" class="online-related" aria-label="相关内容" data-online-related>
            <p v-if="relatedLoading" class="online-related-state" data-online-related-loading role="status"><Spinner :size="20" />正在查找相关内容…</p>
            <div v-else-if="relatedError" class="online-related-state" data-online-related-error role="status"><span>{{ relatedError.message }}仍可正常选集播放。</span><JzButton data-online-related-retry @click="loadRelated(true)">重试</JzButton></div>
            <div v-else-if="relatedDeferred" class="online-related-state" data-online-related-deferred><span>相关内容稍后可继续查看。</span><JzButton data-online-related-retry @click="loadRelated(true)">查看相关推荐</JzButton></div>
            <div v-else-if="related?.partial" class="online-related-state" data-online-related-partial role="status"><span>部分相关内容暂时无法读取，已显示可用结果。</span><JzButton data-online-related-retry @click="loadRelated(true)">重试</JzButton></div>
            <section v-for="group in relatedGroups" :key="group.key" class="online-related-group" :data-online-related-group="group.key" :aria-label="group.title">
              <header class="online-related-heading"><h3>{{ group.title }}</h3><span v-if="group.key === 'series' && related.current_season" class="online-related-current" data-online-current-season>当前：第 {{ related.current_season }} 季</span></header>
              <p class="online-related-note">{{ group.note }}</p>
              <div class="online-related-row">
                <OnlineCatalogCard v-for="item in group.items" :key="item.external_id" group="related" :item="item"
                  :series="group.key === 'series'" @detail="openRelated" />
              </div>
            </section>
          </section>
        </section>
        <div v-show="browseVisible" ref="browseRoot" class="online-browser" :aria-busy="searching" data-online-browser>
          <OnlineRecommendations v-if="recommendationsAvailable" :key="sourceId + selectedSource.configuration_token"
            :source="selectedSource" :revision="posterGeneration + recommendationGeneration" :disabled="searching"
            :active="browseVisible && !pageHidden && !searching && !categoriesOpen && !hostDialog && !playing"
            @detail="openDetail($event)" @reload-source="invalidateRefreshBinding" />
          <OnlineBrowseResults :searched="searched" :has-updates="hasUpdates" :searching="searching" :applying-updates="applyingUpdates" :checking-updates="checkingUpdates" :update-check-error="updateCheckError" :checked-at="checkedAt" :checked-time="checkedTime" :search-error="searchError" :results="results" :loaded-query="loadedQuery" :query="query" :selected-source="selectedSource" :loaded-category-name="loadedCategoryName" :loaded-year="loadedYear" :total="total" :poster-generation="posterGeneration" :page-count="pageCount" :last-query="lastQuery" :page="page" :progressive="searchProgress"
            :can-browse="canBrowse" :filtered="!!filterChips.length" @reset-filters="selectCategory('', 'exact', '')" @reset-query="resetResultQuery"
            @poster-check="openHostDialog(false, $event)" @more="loadMoreResults" @apply-update="applyUpdates" @retry="retryResults" @refresh="refreshResults" @detail="openDetail($event)" @page="search($event, loadedQuery)" />
        </div>
      </template>
      <div v-show="recordsVisible" ref="libraryRoot">
        <OnlineRecordsView :rows="libraryCards" :section="librarySection" :offset="libraryOffset" :total="libraryTotal" :loading="libraryLoading" :error="libraryError" :mode-text="modeText" :disabled="loadingSources || !!sourcesError" :starting="starting" :mutation-busy="mutationBusy" :reason-label="availabilityReason" @section="selectLibrary" @page="loadLibrary" @refresh="loadLibrary()" @expired="renewPosters('records')" @back="showBrowse" @detail="openSaved($event, false)" @resume="openSaved($event, true)" @favorite="favoriteRow" @clear="clearHistory" />
      </div>
      <OnlineCacheView v-if="pageView === 'cache'" v-show="cacheVisible" :key="[viewing.mode, viewing.generation, viewing.revision].join(':')" ref="cacheView" :active="cacheVisible && safeMode" :initial-list="lastCacheList" @back="showBrowse" @detail="openCacheItem" @changed="refreshDetailCache" @listed="rememberCacheList" />
    </template>
    <OnlineHostDialog v-if="hostDialog && safeMode && !playing" :key="hostDialog.key" :source-id="hostDialog.source" :external-id="hostDialog.externalId" :title="hostDialog.title" :source-name="hostDialog.sourceName" :posters-only="hostDialog.postersOnly" :from-results="hostDialog.fromResults" :current="hostDialogCurrent" :refresh="refreshHostView" @close="closeHostDialog" />
    <OnlinePlayerModal v-if="playing" ref="onlinePlayer" :key="playing.key" :online-identity="playing.identity" :title="playing.title" :line-title="playing.lineTitle" :initial-position="playing.position" :cache-only="playing.local" :prepared-playback="playing.prepared" :prepare-session="playing.prepareSession" :switch-source="playing.switchSource" @close="playing.close" @failure="playing.failure" @progress="playing.progress" @ended="playing.ended" />
    <OnlineCacheDialog v-if="cacheDialog && detail && selectedLine && safeMode" :key="detail.item.id + lineId" :detail="detail" :line="selectedLine" :entries="detailCacheEntries"
      :initial-group="episodePicker?.groupIndex" :order="episodePicker?.order" @close="cacheDialog = false" @created="cacheCreated" />
    <JzDialog v-if="networkPrompt && safeMode" :title="isMovie ? '此线路尚未缓存' : '此集尚未缓存'" :busy="starting" @close="networkPrompt = null"><p>“{{ isMovie ? selectedLine?.label : networkPrompt.label }}”没有完整的本地缓存。是否连接视频源在线播放？</p><p v-if="networkError" class="online-cache-error" role="alert">{{ networkError }}</p><template #footer><JzButton :disabled="starting" @click="networkPrompt = null">暂不播放</JzButton><JzButton variant="primary" :loading="starting" :disabled="starting" data-online-cache-network-confirm @click="playFromNetwork">联网播放</JzButton></template></JzDialog>
  </div>
</template>

<script setup>
import { useAssistantPage } from '../assistantPage.js'
import { aiNavigationContext } from '../aiDiscoveryNav.js'
import { computed, markRaw, nextTick, onBeforeUnmount, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { catalogScopeChanged, createOnlineCatalogClient, createOnlineRefreshClient, createOnlineHealthClient, onlineHealthLabel, onlineCatalogError, onlineRouteTarget } from '../onlineCatalog.js'
import { createOnlineRelatedClient, onlineRelatedError } from '../onlineRelated.js'
import { createOnlinePlaybackClient, createOnlineProgressMemory, onlineIdentityKey, validateOnlineIdentity } from '../onlinePlayback.js'
import { createOnlineStateClient, createOnlineProgressWriter, loadOnlineAutoplay, saveOnlineAutoplay, nextOnlineEpisode, onlineStateError } from '../onlineState.js'
import { onlineArtworkPath, onlineBackdropPath } from '../onlineArtwork.js'
import { ensureManagement, isChildren, refreshViewing, registerViewingPlaybackCleanup, viewing } from '../viewing.js'
import { onlineBrowseMemory, onlineBrowseScope, clearOnlineBrowse, captureOnlinePosition, restoreOnlinePosition, ONLINE_BROWSE_FRESH_MS, ONLINE_BROWSE_NAVIGATION_MS, onlineBrowseResponseEqual } from '../onlineBrowse.js'
import { onlineCategoryTree, visibleOnlineChannels, onlineCategoryLabel, onlineChannelCategory, visibleOnlineCategories, validOnlineYear } from '../onlineCategories.js'
import { fmtTime as fmt } from '../playerLabels.js'
import EmptyState from '../components/EmptyState.vue'
import BrowseToolbar from '../components/BrowseToolbar.vue'
import OnlineContinueRow from '../components/OnlineContinueRow.vue'
import OnlineRecommendations from '../components/OnlineRecommendations.vue'
import OnlineRecordsView from '../components/OnlineRecordsView.vue'
import OnlineSkeleton from '../components/OnlineSkeleton.vue'
import BrowseFilterSummary from '../components/BrowseFilterSummary.vue'
import OnlineFilterDialog from '../components/OnlineFilterDialog.vue'
import OnlineYearFilter from '../components/OnlineYearFilter.vue'
import OnlineBrowseResults from '../components/OnlineBrowseResults.vue'
import Spinner from '../components/Spinner.vue'
import JzButton from '../components/JzButton.vue'
import JzField from '../components/JzField.vue'
import JzDialog from '../components/JzDialog.vue'
import OnlineCatalogCard from '../components/OnlineCatalogCard.vue'
import OnlineMetrics from '../components/OnlineMetrics.vue'
import { onlineMetrics } from '../onlineMetrics.js'
import OnlinePlayerModal from '../components/OnlinePlayerModal.vue'
import MediaBackdrop from '../components/MediaBackdrop.vue'
import AppIcon from '../components/AppIcon.vue'
import OnlineArtwork from '../components/OnlineArtwork.vue'
import OnlineEpisodes from '../components/OnlineEpisodes.vue'
import MediaOverview from '../components/MediaOverview.vue'
import OnlineHostDialog from '../components/OnlineHostDialog.vue'
import { createOnlineHostReminders } from '../onlineHosts.js'
import { createOnlineCacheClient, indexOnlineCacheEntries, onlineCacheError, onlineCacheMovieEntry, onlineRetrySummary } from '../onlineCache.js'
import OnlineCacheView from '../components/OnlineCacheView.vue'
import OnlineCacheProgress from '../components/OnlineCacheProgress.vue'
import OnlineCacheDialog from '../components/OnlineCacheDialog.vue'
import '../styles/online.css'

const client = createOnlineCatalogClient(), nextClient = createOnlineCatalogClient(), stateClient = createOnlineStateClient()
const continueClient = createOnlineStateClient()
const cacheDetailClient = createOnlineCacheClient(), cacheNextClient = createOnlineCacheClient()
const lastCacheList = shallowRef(null)
const searchProgressClient = createOnlineCatalogClient()
const refreshClient = createOnlineRefreshClient(), refreshSourcesClient = createOnlineCatalogClient()
const route = useRoute(), router = useRouter()
const healthClient = createOnlineHealthClient(), health = ref(null), healthLoading = ref(false), healthError = ref('')
const relatedClient = createOnlineRelatedClient(), related = ref(null), relatedLoading = ref(false), relatedError = ref(null), relatedDeferred = ref(false)
const progress = createOnlineProgressMemory()
const sources = ref([]), sourceId = ref(''), enabled = ref(false), query = ref('')
const sourceSelect = ref(null)
const loadingSources = ref(true), sourcesError = ref(''), searching = ref(false), searched = ref(false), searchError = ref('')
const categories = ref([]), categoryId = ref('')
const loadedCategoryId = ref(''), browseRoot = ref(null)
const searchProgress = ref(null), committedQuery = ref('')
const lastQuery = ref({ page: 1, query: '' })
const searchCategoryScope = ref('exact'), loadedCategoryScope = ref('exact')
const channelId = ref(''), loadedChannelId = ref(''), channelSelections = ref({})
const year = ref(''), loadedYear = ref('')
const categoriesOpen = ref(false)
const posterGeneration = ref(0)
const recommendationGeneration = ref(0)
const checkingUpdates = ref(false), hasUpdates = ref(false), applyingUpdates = ref(false), updateCheckError = ref(''), checkedAt = ref(0)
const checkedTime = computed(() => checkedAt.value ? new Date(checkedAt.value).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) : '')
const results = ref([]), page = ref(1), pageCount = ref(1), total = ref(0), loadedQuery = ref('')
const detailLoading = ref(false), detailError = ref(''), detail = ref(null), lineId = ref(''), lastDetailId = ref(''), itemState = ref(null)
const hostDialog = ref(null), hostReminders = createOnlineHostReminders()
const onlinePlayer = ref(null), lastPlayerFailure = ref(null)
const playing = ref(null), starting = ref(false), nextLoading = ref(false), stateNotice = ref('')
const detailPoster = ref(null)
const itemStateLoading = ref(false), detailRoot = ref(null), detailTitle = ref(null), episodePicker = ref(null)
const browseTools = ref(null), libraryRoot = ref(null)
const pageView = ref(pageViewFor(route.query.view)), cacheView = ref(null)
const detailCached = ref(false), detailCacheEntries = ref([]), cacheItemId = ref(''), cacheDialog = ref(false), networkPrompt = ref(null), networkError = ref('')
const cacheRefreshError = ref('')
const pageHidden = ref(!!globalThis.document?.hidden), refreshingCache = ref(false)
const detailCacheLookup = computed(() => indexOnlineCacheEntries(detailCacheEntries.value))
const failedOnLine = computed(() => detailCacheEntries.value.filter(entry => entry.state === 'failed'
  && entry.identity.line_id === lineId.value && entry.identity.item_id === detail.value?.item.id
  && entry.identity.source_id === detail.value?.source.id))
const retryingLine = ref(false), retryResult = ref('')
const activeDownload = computed(() => detailCacheEntries.value.find(entry => entry.state === 'downloading'))
const queuedDownload = computed(() => detailCacheEntries.value.find(entry => entry.state === 'queued'))
const continueRows = ref([]), continueLoading = ref(true), continueError = ref('')
const librarySection = ref(recordTab(route.query.tab)), libraryRows = ref([]), libraryOffset = ref(0), libraryTotal = ref(0), libraryScope = ref('')
const libraryLoading = ref(true), libraryError = ref(''), mutationBusy = ref(new Set())
const continueCards = computed(() => continueRows.value.map(withBrowsePoster))
const libraryCards = computed(() => libraryRows.value.map(withBrowsePoster))
const safeMode = computed(() => !isChildren.value && !viewing?.locallyLocked && !viewing?.suspended)
const mode = viewing?.mode === 'private' ? 'private' : 'normal'
const modeText = computed(() => viewing.mode === 'private' ? '隐私模式' : '普通模式')
const autoplay = ref(loadOnlineAutoplay(mode))
const selectedSource = computed(() => sources.value.find(source => source.id === sourceId.value))
// A pending or failed filter keeps the previous results on screen. Only show
// source-wide recommendations when the requested and displayed pages agree.
const recommendationsAvailable = computed(() => selectedSource.value?.capabilities?.recommendations === true
  && searched.value && page.value === 1 && results.value.length > 0
  && !loadedQuery.value && !loadedCategoryId.value && !loadedYear.value && !searchProgress.value
  && !committedQuery.value && !categoryId.value && !year.value && !searchError.value
  && (!searching.value || lastQuery.value.page === 1))
const canSearchFilters = computed(() => selectedSource.value?.capabilities?.search_filters === true)
const searchFiltersUnavailable = computed(() => !!committedQuery.value && !canSearchFilters.value)
const filtersDisabled = computed(() => searchFiltersUnavailable.value || searching.value && !searchProgress.value)
const canFilterYear = computed(() => selectedSource.value?.capabilities?.year_filter === true || !!committedQuery.value && canSearchFilters.value)
const categoryTree = computed(() => onlineCategoryTree(categories.value))
const mainChannels = computed(() => visibleOnlineChannels(categoryTree.value, channelId.value))
const selectedChannel = computed(() => categoryTree.value.channels.find(channel => channel.id === channelId.value))
const quickCategories = computed(() => visibleOnlineCategories(selectedChannel.value, categoryId.value))
const selectedCategoryName = computed(() => categorySelectionLabel(categoryId.value, searchCategoryScope.value))
const filterChips = computed(() => {
  const chips = []
  if (categoryId.value) {
    const channel = selectedChannel.value?.label, name = selectedCategoryName.value || '所选分类'
    chips.push({ key: 'category', value: categoryId.value, label: channel && channel !== name ? channel + ' / ' + name : name })
  }
  if (year.value) chips.push({ key: 'year', value: year.value, label: year.value + ' 年' })
  return chips
})
const loadedCategoryName = computed(() => categorySelectionLabel(loadedCategoryId.value, loadedCategoryScope.value) || (loadedCategoryId.value ? '所选分类' : ''))
const canBrowse = computed(() => selectedSource.value?.capabilities?.browse || selectedSource.value?.provider === 'open_catalog')
const canSearch = computed(() => !!sourceId.value && (query.value.trim().length > 0 || canBrowse.value))
const selectedLine = computed(() => {
  const line = detail.value?.lines.find(line => line.id === lineId.value)
  return line && detailCached.value ? { ...line, entries: line.entries.map(entry => detailCacheLookup.value(entry.identity)?.state === 'ready' ? { ...entry, supported: true, reason: '' } : entry) } : line
})
const isMovie = computed(() => detail.value?.item.kind === 'movie')
const movieEntry = computed(() => onlineCacheMovieEntry(detail.value, selectedLine.value))
const movieCache = computed(() => movieEntry.value && detailCacheLookup.value(movieEntry.value.identity))
const needsHostUpdate = computed(() => !detailCached.value && detail.value?.lines.some(line => line.entries.some(entry => ['host_not_allowed', 'target_host_not_allowed'].includes(entry.reason))))
const detailPosterBlocked = computed(() => !detailCached.value && detail.value?.poster_host_blocked === true)
const detailBackdrop = computed(() => detailCached.value ? '' : onlineBackdropPath(detail.value))
const browseLoadingText = computed(() => lastQuery.value.query.trim() ? '正在搜索…' : `正在加载第 ${lastQuery.value.page} 页…`)
const surfaceVisible = computed(() => !detail.value && !detailLoading.value && !detailError.value)
const browseVisible = computed(() => pageView.value === 'browse' && surfaceVisible.value)
const recordsVisible = computed(() => pageView.value === 'records' && surfaceVisible.value)
const cacheVisible = computed(() => pageView.value === 'cache' && surfaceVisible.value)
const cacheContext = computed(() => pageView.value === 'cache' || detailCached.value)
const detailReturnLabel = computed(() => pageView.value === 'cache' ? '返回本地缓存' : pageView.value === 'records' ? '返回我的记录' : '返回搜索结果')
const lastEntry = computed(() => findEntry(detail.value, itemState.value?.last_progress?.identity) || null)
const lastLine = computed(() => detail.value?.lines.find(line => line.id === lastEntry.value?.identity.line_id))
const resumeEntry = computed(() => !itemState.value?.last_progress?.completed ? lastEntry.value : null)
const primaryEntry = computed(() => resumeEntry.value?.identity.line_id === lineId.value ? resumeEntry.value
  : selectedLine.value?.entries.find(entry => entry.supported && entry.identity) || null)
const primaryIsResume = computed(() => !!resumeEntry.value && sameIdentity(primaryEntry.value?.identity, resumeEntry.value.identity))
const primaryPlayLabel = computed(() => {
  if (itemStateLoading.value) return '正在读取观看记录'
  if (starting.value) return '正在读取续播位置'
  if (!primaryEntry.value) return '暂无可播放内容'
  const watched = itemState.value?.last_progress
  const action = primaryIsResume.value ? '继续播放' : watched?.completed && sameIdentity(primaryEntry.value.identity, watched.identity) ? '重新播放' : '立即播放'
  return action + (detail.value?.item.kind === 'tv' ? ' · ' + primaryEntry.value.label : '')
})
const detailGenres = computed(() => textValues(detail.value?.genres).slice(0, 8))
const detailMetadata = computed(() => [
  { label: '导演', value: textValues(detail.value?.directors).join(' / ') },
  { label: '演员', value: textValues(detail.value?.actors).join(' / ') },
  { label: '别名', value: typeof detail.value?.subtitle === 'string' ? detail.value.subtitle : '' },
].filter(row => row.value))
const relatedGroups = computed(() => [
  { key: 'series', title: '同系列其他季', note: '根据片名与季号整理，请以具体内容为准。' },
  { key: 'related', title: '相关推荐', note: '来自当前视频源的同类内容。' },
  { key: 'name_related', title: '名称相关', note: '根据名称整理，可能并非同一系列。' },
].map(group => {
  const items = related.value?.[group.key] || []
  return { ...group, items: group.key === 'series' ? [...items].sort((a, b) => a.season - b.season) : items }
}).filter(group => group.items.length))
let disposed = false, generation = 0, libraryGeneration = 0, healthGeneration = 0, playIntent = 0, nextIntent = 0, runId = 0, activeRun = null
let relatedGeneration = 0, itemStateGeneration = 0, lineSelectionIntent = 0, detailReturnFocus = null
let lastSourceId = ''
let continueGeneration = 0, navigationGeneration = 0, homeReturn = null, detailOrigin = null, handledRoute = routeKey(route.query)
const recordSurfaces = new Map()
let cacheScope = '', categoryScope = '', loadedAt = 0, browsePosition = null, positionIntent = 0, suspendedWork = null
let refreshGeneration = 0, refreshTimer = null, progressTimer = null
function cancelCatalogue() { client.cancel(); stopProgressPolling() }
function stopProgressPolling() { clearTimeout(progressTimer); progressTimer = null; searchProgressClient.cancel() }
function categorySelectionLabel(id, scope) {
  const category = categoryTree.value.byId.get(id)
  return category && scope === 'descendants' ? category.name + '全部' : onlineCategoryLabel(categoryTree.value, id)
}
function current(turn) { return !disposed && turn === generation && safeMode.value }
function navigationCurrent(ticket) { return !disposed && safeMode.value && ticket === navigationGeneration }
function pageViewFor(value) { return ['records', 'cache'].includes(value) ? value : 'browse' }
function recordTab(value) { return ['continue', 'favorites', 'history'].includes(value) ? value : 'continue' }
function routeKey(value) { return JSON.stringify([value.view || '', value.tab || '', value.source || '', value.item || '', value.cache_item || '']) }
function writeRoute(value, replace = false) {
  handledRoute = routeKey(value)
  const navigate = replace ? router.replace : router.push
  return navigate.call(router, { path: '/online', query: value })
}
function surfaceQuery(view = pageView.value) {
  return { ...(sourceId.value ? { source: sourceId.value } : {}),
    ...(view === 'records' ? { view: 'records', tab: librarySection.value } : view === 'cache' ? { view: 'cache' } : {}) }
}
function captureSurface() {
  if (browseVisible.value) rememberBrowse()
  const active = globalThis.document?.activeElement
  const recordAttribute = ['data-online-library-detail', 'data-online-resume', 'data-online-favorite',
    'data-online-history-delete', 'data-online-library-section'].find(name => active?.hasAttribute?.(name))
  const recordItem = active?.closest?.('[data-online-state-item]')?.getAttribute?.('data-online-state-item')
  return { view: pageView.value, section: librarySection.value, offset: libraryOffset.value,
    scope: cacheScope, sourceId: sourceId.value, configuration: selectedSource.value?.configuration_token,
    scrollTop: globalThis.window?.scrollY || 0, focus: active && active !== globalThis.document?.body ? active : null,
    recordFocus: recordAttribute ? { attribute: recordAttribute, key: active.getAttribute(recordAttribute) }
      : recordItem ? { attribute: 'data-online-library-detail', key: recordItem } : null,
    browse: { ...browseSelection(), sourceId: sourceId.value, channelSelections: { ...channelSelections.value },
      inputQuery: query.value, loadedAt, position: browsePosition,
      response: searched.value ? { ...browseResponse(), categories: categories.value } : null } }
}
function rememberRecordsSurface() {
  if (recordsVisible.value && safeMode.value && cacheScope) recordSurfaces.set(librarySection.value, captureSurface())
}
function rememberDetailOrigin() {
  if (detailOrigin || !surfaceVisible.value) return
  detailOrigin = captureSurface()
}
async function restoreSurface(origin, ticket) {
  if (!navigationCurrent(ticket)) return
  if (origin && origin.scope !== cacheScope) origin = null
  const position = ++positionIntent
  let staleBrowse = null
  pageView.value = origin?.view || pageView.value
  if (origin) {
    if (origin.view === 'records') {
      if (librarySection.value !== origin.section || libraryOffset.value !== origin.offset) {
        libraryRows.value = []; libraryTotal.value = 0
      }
      librarySection.value = origin.section; libraryOffset.value = origin.offset
    }
    const source = sources.value.find(item => item.id === origin.sourceId)
    if (source) {
      const changedSource = sourceId.value !== source.id
      sourceId.value = lastSourceId = source.id
      if (source.configuration_token === origin.configuration && origin.browse.response) {
        if (Date.now() - origin.browse.loadedAt < ONLINE_BROWSE_NAVIGATION_MS) applyBrowse(origin.browse)
        else { staleBrowse = origin.browse; applyBrowse({ ...origin.browse, response: null }) }
      } else resetBrowse()
      if (changedSource) { healthGeneration++; healthClient.cancel(); health.value = null; void loadHealth() }
    } else resetBrowse()
  }
  if (pageView.value === 'records') await loadLibrary()
  else if (pageView.value === 'browse') {
    if (staleBrowse) await search(staleBrowse.page, staleBrowse.query, { force: true, position: staleBrowse.position, navigationTicket: ticket })
    else if (!searched.value && canBrowse.value) await search(1, '', { navigationTicket: ticket })
  }
  await nextTick()
  if (!navigationCurrent(ticket) || !surfaceVisible.value || hostDialog.value || playing.value) return
  if (origin) {
    globalThis.window?.scrollTo?.({ top: origin.scrollTop, behavior: 'instant' })
    let element = origin.focus
    if ((!element?.isConnected || element.disabled) && recordsVisible.value
      && origin.recordFocus && /^[A-Za-z0-9_-]{1,128}$/.test(origin.recordFocus.key)) {
      element = libraryRoot.value?.querySelector?.('[' + origin.recordFocus.attribute + '="' + origin.recordFocus.key + '"]')
    }
    if (element?.isConnected && !element.disabled) element.focus?.({ preventScroll: true })
    else if (cacheVisible.value) cacheView.value?.focus?.()
    else if (recordsVisible.value) libraryRoot.value?.querySelector?.('h1')?.focus?.({ preventScroll: true })
  } else if (position === positionIntent && browseVisible.value) await restoreBrowse()
  scheduleAutomaticRefresh()
}
async function showRecords(section = 'continue', navigate = true, navigationTicket = null) {
  const ticket = navigationTicket ?? ++navigationGeneration
  if (!navigationCurrent(ticket)) return
  rememberRecordsSurface()
  if (browseVisible.value) homeReturn = captureSurface()
  cancelAutomaticRefresh(); categoriesOpen.value = false
  if (searching.value) { generation++; cancelCatalogue(); searching.value = false }
  const selected = recordTab(section), saved = recordSurfaces.get(selected)
  if (saved?.scope === cacheScope) {
    const restoring = restoreSurface(saved, ticket)
    if (navigate) void writeRoute(surfaceQuery('records'))
    await restoring
    return
  }
  recordSurfaces.delete(selected)
  pageView.value = 'records'; librarySection.value = selected; libraryOffset.value = 0
  libraryRows.value = []; libraryTotal.value = 0
  if (navigate) void writeRoute(surfaceQuery('records'))
  await loadLibrary(0)
  await nextTick()
  if (navigationCurrent(ticket) && recordsVisible.value) {
    globalThis.window?.scrollTo?.({ top: 0, behavior: 'instant' })
    libraryRoot.value?.querySelector?.('h1')?.focus?.({ preventScroll: true })
  }
}
async function showBrowse(navigate = true, navigationTicket = null) {
  const ticket = navigationTicket ?? ++navigationGeneration
  if (!navigationCurrent(ticket)) return
  rememberRecordsSurface()
  pageView.value = 'browse'
  if (!sources.value.length && !loadingSources.value) { homeReturn = null; if (navigate) void writeRoute(surfaceQuery('browse')); await loadSources(); return }
  await restoreSurface(homeReturn, ticket)
  if (navigate && navigationCurrent(ticket)) void writeRoute(surfaceQuery('browse'))
}
async function showCache(navigate = true, navigationTicket = null) {
  const ticket = navigationTicket ?? ++navigationGeneration
  if (!navigationCurrent(ticket)) return
  if (browseVisible.value) homeReturn = captureSurface()
  rememberRecordsSurface()
  cancelAutomaticRefresh(); cancelRelated(true); categoriesOpen.value = false
  if (searching.value) { generation++; cancelCatalogue(); searching.value = false }
  pageView.value = 'cache'
  if (navigate) void writeRoute(surfaceQuery('cache'))
  await nextTick()
  if (navigationCurrent(ticket) && cacheVisible.value) { globalThis.window?.scrollTo?.({ top: 0, behavior: 'instant' }); cacheView.value?.focus?.() }
}
function applyCacheSnapshot(value) {
  cacheStatus(value.enabled !== false)
  cacheRefreshError.value = ''
  detailCacheEntries.value = value.entries
  detail.value = { ...value.detail, lines: value.detail.lines.map(line => ({ ...line,
    entries: line.entries.map(entry => detailCacheLookup.value(entry.identity)?.state === 'ready' ? { ...entry, supported: true, reason: '' } : entry) })) }
  detailCached.value = true; cacheItemId.value = value.detail.item.id
  refreshContinuePoster(value.detail)
  lastDetailId.value = value.external_id || detail.value.item.external_id || lastDetailId.value
}
async function openCacheItem(item, selectedEntry = null, options = {}) {
  const navigation = options.navigationTicket ?? ++navigationGeneration
  if (!navigationCurrent(navigation)) return
  rememberDetailOrigin(); cancelAutomaticRefresh(); cancelRelated(true); cancelCatalogue(); closeHostDialog(false)
  const turn = ++generation
  loadingSources.value = false
  positionIntent++; itemStateGeneration++; cacheDialog.value = false; networkPrompt.value = null
  pageView.value = 'cache'; cacheItemId.value = item.item_id; detailCached.value = true
  void closePlayer(); detail.value = null; itemState.value = null; detailLoading.value = true; detailError.value = ''
  if (!options.routeSync) void writeRoute({ ...surfaceQuery('cache'), cache_item: item.item_id })
  try {
    const value = await cacheDetailClient.detail(item.item_id)
    if (!current(turn) || !navigationCurrent(navigation) || !value) return
    applyCacheSnapshot(value); sourceId.value = value.detail.source.id
    const wanted = selectedEntry && findEntry(detail.value, selectedEntry.identity)
    lineId.value = wanted?.identity.line_id || detail.value.lines.find(line => line.entries.some(entry => detailCacheLookup.value(entry.identity)?.state === 'ready'))?.id || detail.value.lines[0]?.id || ''
    detailLoading.value = false; void showDetailTop(turn)
    const selection = lineSelectionIntent
    await readItemState(detail.value, turn)
    if (!current(turn) || !navigationCurrent(navigation) || selection !== lineSelectionIntent) return
    if (!wanted && resumeEntry.value && detailCacheLookup.value(resumeEntry.value.identity)?.state === 'ready') lineId.value = resumeEntry.value.identity.line_id
    if (wanted) await play(wanted)
  } catch (problem) { if (current(turn) && navigationCurrent(navigation)) detailError.value = onlineCacheError(problem) }
  finally { if (current(turn) && navigationCurrent(navigation)) detailLoading.value = false }
}
function retryDetail() { if (pageView.value === 'cache' && cacheItemId.value) void openCacheItem({ item_id: cacheItemId.value }); else void openDetail(lastDetailId.value) }
// Poll just the open item's task summaries. A manual read or a change of
// viewing scope cancels the in-flight poll before it can replace newer data.
const progressItem = computed(() => {
  if (!safeMode.value || pageHidden.value || refreshingCache.value || retryingLine.value || detailLoading.value || cacheDialog.value
      || playing.value || starting.value || !activeDownload.value && !queuedDownload.value) return ''
  return detail.value?.item.id || ''
})
watch(progressItem, (id, _previous, onCleanup) => {
  if (!id) return
  const client = createOnlineCacheClient(), source = detail.value.source.id
  let timer
  onCleanup(() => { clearTimeout(timer); client.close() })
  async function poll() {
    try {
      const value = await client.progress(id, source)
      if (!value || progressItem.value !== id) return
      detailCacheEntries.value = value.entries
      cacheStatus(value.enabled !== false)
      cacheRefreshError.value = ''
    } catch (error) {
      if (progressItem.value !== id) return
      if (error.status === 404 || error.status === 401 || error.status === 403) {
        detailCacheEntries.value = []
        cacheRefreshError.value = error.status === 404 ? '此节目的缓存已删除。' : '当前观看身份无法读取缓存进度。'
        return
      }
      cacheRefreshError.value = '暂时无法更新缓存进度，正在重试。'
    }
    if (progressItem.value === id) timer = setTimeout(poll, 2000)
  }
  timer = setTimeout(poll, 2000)
})
watch(() => detail.value?.item.id, () => { cacheRefreshError.value = '' })
let lineRetryClient
function clearLineRetry() {
  lineRetryClient?.close()
  lineRetryClient = null
  retryingLine.value = false
  retryResult.value = ''
}
watch([() => detail.value?.item.id, lineId, safeMode], clearLineRetry, { flush: 'sync' })
async function retryLine() {
  if (retryingLine.value || refreshingCache.value || !safeMode.value || !enabled.value || !failedOnLine.value.length) return
  // Retrying explicitly chooses the displayed line, even while history is
  // loading. A late resume preference must not switch lines and abort the POST.
  lineSelectionIntent++
  const client = lineRetryClient = createOnlineCacheClient({ authorize: async () => {
    await refreshViewing()
    return lineRetryClient === client && (!viewing.enabled || viewing.management_unlocked || await ensureManagement())
  } })
  retryingLine.value = true
  retryResult.value = ''
  try {
    const results = await client.retryFailed(failedOnLine.value)
    if (!results || lineRetryClient !== client) return
    retryResult.value = onlineRetrySummary(results)
    // Preserve the receipt even if the following status refresh is unavailable.
    const queued = new Set(results.filter(row => row.retried).map(row => row.id))
    detailCacheEntries.value = detailCacheEntries.value.map(row => row.state === 'failed' && queued.has(row.task_id || row.id)
      ? { ...row, state: 'queued', error_code: '' } : row)
    await refreshDetailCache()
  } catch (problem) {
    if (lineRetryClient === client) retryResult.value = onlineCacheError(problem)
  } finally {
    client.close()
    if (lineRetryClient === client) { lineRetryClient = null; retryingLine.value = false }
  }
}
async function refreshDetailCache() {
  const id = detail.value?.item.id, turn = generation
  if (!id || refreshingCache.value) return
  refreshingCache.value = true
  try {
    const value = await cacheDetailClient.detail(id)
    if (!value || !current(turn) || detail.value?.item.id !== id) return
    detailCacheEntries.value = value.entries
    refreshContinuePoster(value.detail)
    cacheRefreshError.value = ''
    cacheStatus(value.enabled !== false)
  } catch (error) {
    if (!current(turn) || detail.value?.item.id !== id) return
    if (error.status === 404) {
      detailCacheEntries.value = []
      cacheRefreshError.value = detailCached.value ? '此节目的缓存已删除。' : ''
    } else cacheRefreshError.value = '暂时无法刷新缓存状态，显示的进度可能有延迟。'
  } finally { refreshingCache.value = false }
}
async function openCacheDialog() {
  if (cacheDialog.value || refreshingCache.value || retryingLine.value) return
  if (movieCache.value) return router.push({ path: '/online', query: surfaceQuery('cache') })
  const turn = generation, line = lineId.value
  await refreshDetailCache()
  if (current(turn) && enabled.value && line === lineId.value && detail.value && selectedLine.value
      && !playing.value && !starting.value && !networkPrompt.value) cacheDialog.value = true
}
function cacheStatus(value) { enabled.value = value; if (!value) { cacheDialog.value = false; networkPrompt.value = null } }
function rememberCacheList(value) {
  lastCacheList.value = value?.items.length ? value : null
  if (value) cacheStatus(value.enabled !== false)
}
function cacheCreated(result) {
  cacheDialog.value = false
  stateNotice.value = ''
  const entries = new Map(detailCacheEntries.value.map(entry => [entry.id, entry]))
  for (const task of result.tasks) entries.set(task.id, task)
  detailCacheEntries.value = [...entries.values()]
  void refreshDetailCache()
}
function playFromNetwork() {
  if (networkPrompt.value) return openNetworkEpisodes(networkPrompt.value)
}
async function openNetworkEpisodes(wanted = null) {
  const turn = generation, item = detail.value?.item
  if (!item || !detailCached.value || !safeMode.value || starting.value || !enabled.value) return
  const intent = ++playIntent
  starting.value = true; networkError.value = ''; stateNotice.value = ''
  try {
    const value = await client.detail(item.source_id, lastDetailId.value)
    if (!current(turn) || intent !== playIntent || !enabled.value || networkPrompt.value !== wanted || !value) return
    if (value.item.id !== item.id || value.item.source_id !== item.source_id) throw new Error('unexpected catalogue item')
    const entry = wanted && findEntry(value, wanted.identity)
    if (wanted && !entry) { networkError.value = '当前来源已无法播放此内容，请选择其他线路。'; return }
    applyCatalogueDetail(value); detailCached.value = false; networkPrompt.value = null
    if (entry) {
      lineId.value = entry.identity.line_id; starting.value = false
      await play(entry)
    } else if (!value.lines.some(line => line.id === lineId.value)) {
      lineId.value = value.lines.find(line => line.entries.some(option => option.supported))?.id || value.lines[0]?.id || ''
    }
  } catch (problem) {
    if (current(turn) && intent === playIntent && networkPrompt.value === wanted) {
      if (wanted) networkError.value = onlineCatalogError(problem)
      else stateNotice.value = (isMovie.value ? '联网读取线路失败，仍显示缓存线路。' : '联网读取分集失败，仍显示缓存分集。') + onlineCatalogError(problem)
    }
  }
  finally { if (current(turn) && intent === playIntent) starting.value = false }
}
async function syncRoute() {
  const query = { ...route.query }, key = routeKey(query)
  if (handledRoute === key || !safeMode.value) return
  categoriesOpen.value = false
  const ticket = ++navigationGeneration
  if (query.view === 'cache') {
    handledRoute = key
    if (typeof query.cache_item === 'string' && /^itm_[0-9a-f]{32}$/.test(query.cache_item)) {
      if (detail.value?.item.id !== query.cache_item) await openCacheItem({ item_id: query.cache_item }, null, { routeSync: true, navigationTicket: ticket })
    } else {
      if (!surfaceVisible.value) await backToResults(false, ticket)
      if (navigationCurrent(ticket)) await showCache(false, ticket)
    }
    return
  }
  const records = query.view === 'records', target = onlineRouteTarget(query)
  if (loadingSources.value) return // The pending source read consumes the latest route, not its initial target.
  handledRoute = key
  if (target?.externalId) {
    if (detail.value && lastDetailId.value === target.externalId && sourceId.value === target.sourceId) {
      pageView.value = records ? 'records' : 'browse'; librarySection.value = recordTab(query.tab)
      return
    }
    rememberDetailOrigin()
    pageView.value = records ? 'records' : 'browse'; librarySection.value = recordTab(query.tab)
    if (sources.value.some(source => source.id === target.sourceId)) {
      sourceId.value = lastSourceId = target.sourceId
      await openDetail(target.externalId, { routeSync: true, navigationTicket: ticket })
    }
    return
  }
  if (!surfaceVisible.value) await backToResults(false, ticket)
  if (!navigationCurrent(ticket)) return
  if (records) {
    if (!recordsVisible.value || librarySection.value !== recordTab(query.tab)) await showRecords(recordTab(query.tab), false, ticket)
  } else if (!browseVisible.value) await showBrowse(false, ticket)
  if (!navigationCurrent(ticket)) return
  if (target?.sourceId && target.sourceId !== sourceId.value && sources.value.some(source => source.id === target.sourceId)) {
    sourceId.value = target.sourceId; sourceChanged(true, ticket)
  }
}
function browseSelection() {
  return { categoryId: loadedCategoryId.value, channelId: loadedChannelId.value, year: loadedYear.value,
    query: loadedQuery.value, page: page.value, categoryScope: loadedCategoryScope.value }
}
function browseResponse() {
  return { items: results.value, categories: categories.value, page: page.value, page_count: pageCount.value, total: total.value,
    ...(searchProgress.value ? { progressive: searchProgress.value } : {}) }
}
function refreshBinding() { return JSON.stringify([cacheScope, selectedSource.value?.id, selectedSource.value?.configuration_token, browseSelection()]) }
function cancelAutomaticRefresh(clear = false) {
  refreshGeneration++; clearTimeout(refreshTimer); refreshTimer = null
  refreshClient.cancel(); refreshSourcesClient.cancel(); checkingUpdates.value = false
  if (clear) { hasUpdates.value = false; updateCheckError.value = ''; checkedAt.value = 0 }
}
function canCheckUpdates() {
  return !disposed && safeMode.value && route.path === '/online' && !globalThis.document?.hidden
    && !searchProgress.value && enabled.value && !!selectedSource.value && !!cacheScope && !!loadedAt && searched.value
    && browseVisible.value && !loadingSources.value && !sourcesError.value && !searching.value && !searchError.value
    && !starting.value && !playing.value && !nextLoading.value && !categoriesOpen.value && !hostDialog.value && !applyingUpdates.value
}
function syncRefreshState(snapshot = onlineBrowseMemory.read(cacheScope, selectedSource.value, browseSelection())) {
  if (snapshot) {
    checkedAt.value = snapshot.lastAttemptAt || snapshot.loadedAt || 0
    hasUpdates.value = !!snapshot.hasUpdate
  } else if (!loadedAt) { checkedAt.value = 0; hasUpdates.value = false }
}
function scheduleAutomaticRefresh() {
  clearTimeout(refreshTimer); refreshTimer = null
  if (!canCheckUpdates() || checkingUpdates.value) return
  const snapshot = onlineBrowseMemory.read(cacheScope, selectedSource.value, browseSelection())
  const previous = Math.max(checkedAt.value, snapshot?.lastAttemptAt || 0, loadedAt)
  refreshTimer = setTimeout(() => { refreshTimer = null; void checkForUpdates() }, Math.max(0, previous + ONLINE_BROWSE_FRESH_MS - Date.now()))
}
function invalidateRefreshBinding() {
  const preferredSource = sourceId.value
  cancelAutomaticRefresh(true); clearOnlineBrowse(); cacheScope = ''
  generation++; cancelCatalogue(); resetBrowse()
  void loadSources(preferredSource)
}
async function validateRefreshBinding(source, scope, valid) {
  const response = await refreshSourcesClient.sources()
  if (!valid() || !response) return false
  const latest = response.items?.find(item => item.id === source.id)
  if (!response.enabled || onlineBrowseScope(response.scope_token, viewing) !== scope
      || !latest || latest.configuration_token !== source.configuration_token) {
    invalidateRefreshBinding()
    return false
  }
  return true
}
async function checkForUpdates() {
  if (!canCheckUpdates() || checkingUpdates.value) return
  const source = selectedSource.value, scope = cacheScope, selection = browseSelection(), binding = refreshBinding()
  const turn = ++refreshGeneration, view = generation
  const valid = () => !disposed && turn === refreshGeneration && view === generation && canCheckUpdates() && refreshBinding() === binding
  rememberBrowse(source, false)
  const attemptedAt = Date.now()
  onlineBrowseMemory.recordAttempt(scope, source, selection, attemptedAt)
  checkedAt.value = attemptedAt; updateCheckError.value = ''; checkingUpdates.value = true
  try {
    if (!await validateRefreshBinding(source, scope, valid)) return
    const response = await (selection.query ? refreshClient.search(source.id, selection.query, selection.page)
      : refreshClient.browse(source.id, selection.page, selection.categoryId, selection.year))
    if (!valid() || !response) return
    if (response.status === 'deferred') return
    if (response.configuration_token !== source.configuration_token) { invalidateRefreshBinding(); return }
    const checked = Date.now()
    const staged = onlineBrowseMemory.stage(scope, source, selection, response, checked)
    hasUpdates.value = staged ? staged.changed : !onlineBrowseResponseEqual(browseResponse(), response)
    checkedAt.value = checked
    if (!hasUpdates.value) loadedAt = checked
    // A pending response stays in the bounded cache. The displayed rows and
    // their successful artwork remain untouched until an explicit apply.
  } catch (error) {
    if (!valid()) return
    if (catalogScopeChanged(error)) {
      invalidateRefreshBinding(); return
    }
    updateCheckError.value = onlineCatalogError(error)
  } finally {
    if (!disposed && turn === refreshGeneration) { checkingUpdates.value = false; scheduleAutomaticRefresh() }
  }
}
async function applyUpdates() {
  if (!canCheckUpdates() || !hasUpdates.value) return
  cancelAutomaticRefresh()
  const turn = refreshGeneration, view = generation, source = selectedSource.value, scope = cacheScope, binding = refreshBinding()
  const valid = () => !disposed && turn === refreshGeneration && view === generation && safeMode.value && browseVisible.value && refreshBinding() === binding
  applyingUpdates.value = true
  let appliedView = view, appliedRefresh = turn
  try {
    if (!await validateRefreshBinding(source, scope, valid)) return
    rememberBrowse()
    let position = browsePosition
    const inputQuery = query.value, active = globalThis.document?.activeElement
    const activeId = active?.getAttribute?.('data-online-result')
    if (activeId && typeof active.getBoundingClientRect === 'function') {
      const bounds = active.getBoundingClientRect()
      if (bounds.bottom > 0 && bounds.top < (globalThis.window?.innerHeight || Infinity)) {
        position = { scrollTop: globalThis.window?.scrollY || 0, anchor: { id: activeId, offset: bounds.top } }
      }
    }
    const focus = { element: active && active !== globalThis.document?.body && !active.hasAttribute?.('data-online-apply-update') ? active : null,
      source: source.id, attribute: 'data-online-result', key: activeId || position?.anchor?.id || results.value[0]?.external_id || '' }
    const snapshot = onlineBrowseMemory.applyPending(scope, source, browseSelection())
    if (snapshot?.response) {
      applyBrowse(snapshot, inputQuery); browsePosition = position
      recommendationGeneration.value++
      rememberBrowse(source, false)
      await restoreBrowse(position)
    } else {
      appliedView = view + 1
      const work = search(page.value, loadedQuery.value, { force: true, position })
      appliedRefresh = refreshGeneration
      await work
    }
    const focused = globalThis.document?.activeElement
    const ownsFocus = !focused || focused === globalThis.document?.body || focused === focus.element
      || focused.hasAttribute?.('data-online-apply-update')
    if (!disposed && appliedView === generation && appliedRefresh === refreshGeneration && safeMode.value
        && browseVisible.value && !searchError.value && !categoriesOpen.value && !hostDialog.value
        && !playing.value && !starting.value && ownsFocus) focusDetailReturn(focus)
  } catch (error) {
    if (valid()) updateCheckError.value = onlineCatalogError(error)
  } finally {
    applyingUpdates.value = false
    if (!disposed) scheduleAutomaticRefresh()
  }
}
function visibilityChanged() {
  pageHidden.value = !!globalThis.document?.hidden
  if (globalThis.document?.hidden) cancelAutomaticRefresh()
  else scheduleAutomaticRefresh()
}
function cancelRelated(clear = false, defer = false) {
  const interrupted = relatedLoading.value
  relatedGeneration++; relatedClient.cancel(); relatedLoading.value = false
  if (clear) { related.value = null; relatedError.value = null; relatedDeferred.value = false }
  else if (defer && interrupted && !related.value) { relatedError.value = null; relatedDeferred.value = true }
}
async function loadRelated(immediate = false) {
  if (!safeMode.value || !detail.value || detailCached.value || detailLoading.value || hostDialog.value || playing.value || starting.value || nextLoading.value || selectedSource.value?.capabilities?.related !== true) return
  const turn = ++relatedGeneration, view = generation, source = sourceId.value, externalId = lastDetailId.value
  relatedLoading.value = true; relatedError.value = null; relatedDeferred.value = false
  try {
    const value = await relatedClient.read(source, externalId, { immediate })
    if (!current(view) || turn !== relatedGeneration || source !== sourceId.value || externalId !== lastDetailId.value || !value) return
    if (value.status === 'ready') related.value = value
    else if (value.status === 'unsupported') related.value = null
    relatedDeferred.value = value.status === 'deferred'
  } catch (error) { if (current(view) && turn === relatedGeneration) relatedError.value = onlineRelatedError(error) }
  finally { if (turn === relatedGeneration) relatedLoading.value = false }
}
function hostViewScope() { return JSON.stringify([cacheScope, viewing.mode, viewing.generation, viewing.revision, !!viewing.locallyLocked]) }
function hostReminderKey() { return JSON.stringify([hostViewScope(), sourceId.value, lastDetailId.value, selectedSource.value?.configuration_token || '']) }
function matchesHostView(context) {
  if (!context || !current(context.view) || context.source !== sourceId.value || context.scope !== hostViewScope()
    || playing.value || starting.value) return false
  return context.fromResults ? browseVisible.value && results.value.some(item => item.external_id === context.externalId)
    : context.externalId === lastDetailId.value && context.itemId === detail.value?.item.id
}
function hostDialogCurrent() { return matchesHostView(hostDialog.value) }
async function restoreHostDialogFocus(context) {
  if (!context) return
  try {
    // The authorization dialog temporarily suspends the host dialog's trap.
    // Keep the original detail origin through that suspension, and wait until
    // both the host child and its JzDialog have actually unmounted.
    await nextTick()
    await nextTick()
    if (!matchesHostView(context) || hostDialog.value || nextLoading.value || categoriesOpen.value || viewing.prompt
      || globalThis.document?.querySelector?.('[role="dialog"][aria-modal="true"]')) return
    if (context.fromResults) {
      focusDetailReturn({ element: context.focusElement, attribute: 'data-online-result', key: context.externalId, source: context.source })
      return
    }
    const origin = context.focusElement
    if (origin?.isConnected && !origin.disabled && detailRoot.value?.contains?.(origin) && typeof origin.focus === 'function') {
      origin.focus({ preventScroll: true })
    } else detailTitle.value?.focus?.({ preventScroll: true })
  } finally { context.focusElement = null }
}
function closeHostDialog(resume = true) {
  const context = hostDialog.value
  hostDialog.value = null
  if (resume) { void restoreHostDialogFocus(context); void loadRelated(); scheduleAutomaticRefresh() }
  else if (context) context.focusElement = null
}
function openHostDialog(automatic = false, row = null) {
  if (row) {
    if (!browseVisible.value || searching.value || !results.value.includes(row) || row.poster_host_blocked !== true) return
  } else if (!needsHostUpdate.value && (automatic || !detailPosterBlocked.value)) return
  if (!safeMode.value || detailLoading.value || itemStateLoading.value
    || playing.value || starting.value || nextLoading.value || hostDialog.value) return
  const key = row ? JSON.stringify([hostViewScope(), sourceId.value, row.external_id, 'poster']) : hostReminderKey()
  if (automatic && !hostReminders.claim(key)) return
  if (!row && !automatic) hostReminders.remember(key)
  cancelAutomaticRefresh()
  cancelRelated(false, true)
  const origin = globalThis.document?.activeElement
  hostDialog.value = { key, scope: hostViewScope(), view: generation, source: sourceId.value,
    fromResults: !!row, postersOnly: !!row || !needsHostUpdate.value,
    externalId: row ? row.external_id : lastDetailId.value, itemId: row ? null : detail.value.item.id,
    title: row ? row.title : detail.value.item.title, sourceName: selectedSource.value?.name, focusElement: origin && typeof origin === 'object' ? markRaw(origin) : null }
}
async function refreshHostView() {
  if (!hostDialogCurrent()) throw new Error('stale host dialog')
  const context = hostDialog.value, originalLine = lineId.value
  // Keep navigation conditions and anchors, but never reuse old artwork leases
  // or catalogue responses after the allowlist changes its configuration token.
  clearOnlineBrowse()
  if (searched.value) loadedAt = context.fromResults ? 0 : 1
  const response = await client.sources()
  if (!hostDialogCurrent() || hostDialog.value !== context) throw new Error('stale host dialog')
  const source = response?.items?.find(item => item.id === context.source)
  if (!response?.enabled || !source) throw new Error('source unavailable')
  if (cacheScope && onlineBrowseScope(response.scope_token, viewing) !== cacheScope) throw new Error('viewing scope changed')
  sources.value = response.items
  cacheScope = onlineBrowseScope(response.scope_token, viewing)
  acceptCategories()
  context.scope = hostViewScope()
  if (context.fromResults) {
    const turn = generation + 1
    // The normal refresh owns the new request, its retry action and its cache.
    const position = captureOnlinePosition(browseRoot.value) || browsePosition
    await refreshResults(position)
    if (current(turn) && browseVisible.value && !hostDialog.value && !viewing.prompt && !playing.value) {
      focusDetailReturn({ source: context.source, attribute: 'data-online-result', key: context.externalId })
    }
    return
  }
  if (detailOrigin?.sourceId === source.id && detailOrigin.browse.response) {
    detailOrigin.configuration = source.configuration_token
    detailOrigin.browse.loadedAt = 1
  }
  hostReminders.remember(hostReminderKey())
  const refreshed = await client.detail(context.source, context.externalId)
  if (!hostDialogCurrent() || hostDialog.value !== context || refreshed?.item.id !== context.itemId) throw new Error('stale host detail')
  applyCatalogueDetail(refreshed)
  lineId.value = preferredLine(refreshed.lines, originalLine)
  await readItemState(refreshed, context.view)
  if (!hostDialogCurrent() || hostDialog.value !== context) throw new Error('stale host detail')
  void loadHealth()
}
function sameIdentity(a, b) { try { return onlineIdentityKey(a) === onlineIdentityKey(b) } catch { return false } }
function findEntry(data, identity) { return data?.lines?.flatMap(line => line.entries).find(entry => entry.supported && entry.identity && sameIdentity(entry.identity, identity)) || null }
function cancelNext() { nextIntent++; nextLoading.value = false; nextClient.cancel(); cacheNextClient.cancel() }
function autoplayChanged() { saveOnlineAutoplay(autoplay.value, mode); if (!autoplay.value) cancelNext() }
function availabilityReason(reason) { return reason === 'online_source_disabled' || reason === 'online_disabled' ? '来源或在线功能已停用，记录仍会保留' : '当前内容暂不可播放，记录仍会保留' }
function textValues(values) { return Array.isArray(values) ? [...new Set(values.filter(value => typeof value === 'string' && value))].slice(0, 32) : [] }
function setYear(value) {
  year.value = canFilterYear.value && validOnlineYear(value) ? value : ''
}
function syncChannel() {
  channelId.value = categoryTree.value.rootByCategory.get(categoryId.value) || channelId.value
  if (!categoryId.value) channelId.value = ''
  if (channelId.value && categoryId.value) channelSelections.value = { ...channelSelections.value, [channelId.value]: categoryId.value }
}
function acceptCategories(rows) {
  const scope = JSON.stringify([cacheScope, viewing.mode, viewing.generation, viewing.revision,
    sourceId.value, selectedSource.value?.configuration_token || ''])
  if (categoryScope !== scope) { categories.value = []; categoryScope = scope }
  // A filtered page can succeed while its optional taxonomy lookup times out.
  // Only a nonempty source tree replaces the last verified tree in this scope.
  if (Array.isArray(rows) && rows.length) categories.value = rows
}
function rememberBrowse(source = selectedSource.value, capture = true) {
  if (!browseVisible.value || !safeMode.value || !searched.value || !cacheScope || !source || !loadedAt
    || cacheScope !== onlineBrowseScope(cacheScope.slice(0, 64), viewing)) return
  if (capture && browseVisible.value) browsePosition = captureOnlinePosition(browseRoot.value) || browsePosition
  onlineBrowseMemory.save({ scope: cacheScope, source, categoryId: loadedCategoryId.value, channelId: loadedChannelId.value,
    channelSelections: channelSelections.value, year: loadedYear.value, query: loadedQuery.value, categoryScope: loadedCategoryScope.value,
    inputQuery: query.value, loadedAt, position: browsePosition,
    response: browseResponse() })
}
function applyBrowse(snapshot, inputQuery = snapshot.inputQuery) {
  categoryId.value = loadedCategoryId.value = snapshot.categoryId
  searchCategoryScope.value = loadedCategoryScope.value = snapshot.categoryScope || 'exact'
  committedQuery.value = snapshot.query
  searchProgress.value = snapshot.response?.progressive || null
  searchError.value = searchProgress.value?.error_code ? onlineCatalogError({ code: searchProgress.value.error_code }) : ''
  channelId.value = loadedChannelId.value = snapshot.channelId || ''
  channelSelections.value = { ...(snapshot.channelSelections || {}), ...channelSelections.value }
  setYear(snapshot.year || ''); loadedYear.value = year.value
  query.value = inputQuery; loadedQuery.value = snapshot.query
  browsePosition = snapshot.position; loadedAt = snapshot.loadedAt
  acceptCategories(snapshot.categories || snapshot.response?.categories)
  if (!snapshot.response) return false
  results.value = snapshot.response.items || []
  syncChannel(); loadedChannelId.value = channelId.value
  page.value = snapshot.response.page; pageCount.value = snapshot.response.page_count
  total.value = snapshot.response.total; searched.value = true
  syncRefreshState(snapshot)
  return true
}
async function restoreBrowse(position = browsePosition, { top = false } = {}) {
  const ticket = ++positionIntent
  await nextTick()
  if (!disposed && ticket === positionIntent && safeMode.value && browseVisible.value) {
    if (top) browseRoot.value?.scrollIntoView?.({ block: 'start', behavior: 'instant' })
    else restoreOnlinePosition(position, browseRoot.value)
    rememberBrowse()
    scheduleAutomaticRefresh()
  }
}
function resetBrowse() {
  cancelAutomaticRefresh(true)
  categoryScope = ''; stopProgressPolling()
  searchProgress.value = null; committedQuery.value = ''; searchCategoryScope.value = loadedCategoryScope.value = 'exact'
  results.value = []; categories.value = []; categoryId.value = loadedCategoryId.value = ''; loadedQuery.value = ''
  channelId.value = loadedChannelId.value = ''; channelSelections.value = {}; categoriesOpen.value = false
  setYear(''); loadedYear.value = ''
  searched.value = false; searchError.value = ''; searching.value = false; page.value = pageCount.value = 1; total.value = 0
  loadedAt = 0; browsePosition = null; positionIntent++
}
let discoveryTitle = aiNavigationContext(route.path)?.title || ''
async function loadSources(preferredSourceId = '') {
  cancelAutomaticRefresh()
  closeHostDialog(false)
  cancelRelated(true)
  const turn = ++generation
  const preferred = typeof preferredSourceId === 'string' ? preferredSourceId : ''
  const initialNavigation = navigationGeneration
  let target = null, restored = null
  loadingSources.value = true; sourcesError.value = ''
  try {
    const response = await client.sources()
    if (!current(turn) || !response) return
    // A browser back/forward while the source list was pending owns the target.
    // A source-picker request keeps its explicit source only if no newer
    // navigation occurred while reading it.
    const usePreferred = preferred && initialNavigation === navigationGeneration
    target = usePreferred ? null : onlineRouteTarget(route.query)
    if (!usePreferred) {
      pageView.value = pageViewFor(route.query.view)
      librarySection.value = recordTab(route.query.tab)
      handledRoute = routeKey(route.query)
    }
    enabled.value = response.enabled; sources.value = response.items || []
    cacheScope = onlineBrowseScope(response.scope_token, viewing)
    if (!response.enabled || !cacheScope) clearOnlineBrowse()
    // A forward visit after changing libraries must not revive its old title via the general online cache.
    const expiredHandoff = !usePreferred && globalThis.history?.state?.aiVisit && !aiNavigationContext(route.path)
    restored = response.enabled && !expiredHandoff
      ? onlineBrowseMemory.last(cacheScope, sources.value, target?.sourceId || (usePreferred ? preferred : '')) : null
    if (target && sources.value.some(source => source.id === target.sourceId)) sourceId.value = target.sourceId
    else if (usePreferred && sources.value.some(source => source.id === preferred)) sourceId.value = preferred
    else if (!target && restored) sourceId.value = restored.sourceId
    if (!sources.value.some(source => source.id === sourceId.value)) sourceId.value = sources.value[0]?.id || ''
    acceptCategories()
    if (!canFilterYear.value) setYear('')
    if (restored?.sourceId === sourceId.value) applyBrowse(restored)
    lastSourceId = sourceId.value
    void loadHealth()
  } catch (error) { if (current(turn)) sourcesError.value = onlineCatalogError(error) }
  finally {
    if (current(turn)) {
      loadingSources.value = false
      if (!sourcesError.value && enabled.value) {
        if (pageView.value === 'cache') { if (route.query.cache_item) void openCacheItem({ item_id: route.query.cache_item }, null, { routeSync: true }) }
        else if (target?.externalId && sourceId.value === target.sourceId) void openDetail(target.externalId, { routeSync: true, navigationTicket: navigationGeneration })
        else if (target?.externalId) stateNotice.value = '该来源已停用或不存在，请选择其他来源。'
        else if (pageView.value === 'records') void loadLibrary()
        else if (discoveryTitle && sourceId.value && aiNavigationContext(route.path)) {
          categoryId.value = channelId.value = ''
          searchCategoryScope.value = 'exact'
          setYear('')
          query.value = discoveryTitle.slice(0, 100)
          discoveryTitle = ''
          void search(1, query.value, { navigationTicket: navigationGeneration })
        }
        else if (restored?.response) void restoreBrowse()
        else if (restored) void search(restored.page, restored.query, { position: restored.position, navigationTicket: navigationGeneration })
        else if (selectedSource.value?.capabilities?.browse) void search(1, '', { navigationTicket: navigationGeneration })
      }
    }
  }
}
async function loadHealth() {
  const turn = ++healthGeneration, selected = sourceId.value
  if (!selected || !safeMode.value || !enabled.value) { health.value = null; healthLoading.value = false; return }
  healthLoading.value = true; healthError.value = ''
  try {
    const response = await healthClient.read(selected)
    if (!disposed && turn === healthGeneration && sourceId.value === selected && safeMode.value && response) health.value = response
  } catch { if (!disposed && turn === healthGeneration && safeMode.value) { health.value = null; healthError.value = '状态暂不可读' } }
  finally { if (turn === healthGeneration) healthLoading.value = false }
}
function withBrowsePoster(row) {
  // A provider can reuse an external ID for a movie and a series. Never match on title.
  if (!row.available || row.item.source_id !== sourceId.value) return row
  const item = results.value.find(item => item.external_id === row.item.external_id && item.kind === row.item.kind)
  return item?.poster_path && item.poster_path !== row.poster_path ? { ...row, browsePoster: item.poster_path } : row
}
// Several cards can encounter expired leases together, e.g. after server restart.
// Re-read the local records page at most once per minute, never individual details.
const lastPosterRenewal = { browse: -Infinity, records: -Infinity }
function renewPosters(view) {
  if (disposed || !safeMode.value || !surfaceVisible.value || pageView.value !== view
      || (view === 'browse' ? continueLoading.value : libraryLoading.value)) return
  const now = Date.now()
  if (now - lastPosterRenewal[view] < 60000) return
  lastPosterRenewal[view] = now
  if (view === 'browse') void loadContinue()
  else void loadLibrary()
}
async function loadLibrary(offset = libraryOffset.value) {
  const turn = ++libraryGeneration, section = librarySection.value
  libraryLoading.value = true; libraryError.value = ''
  try {
    const response = await stateClient.library(section, offset)
    if (disposed || turn !== libraryGeneration || !safeMode.value || !response) return
    if (offset > 0 && offset >= response.total) return await loadLibrary(Math.max(0, Math.ceil(response.total / 20) * 20 - 20))
    libraryRows.value = response.items || []; libraryOffset.value = response.offset; libraryTotal.value = response.total
    libraryScope.value = response.scope_token
  } catch (error) { if (!disposed && turn === libraryGeneration && safeMode.value) libraryError.value = onlineStateError(error) }
  finally { if (!disposed && turn === libraryGeneration) libraryLoading.value = false }
}
async function loadContinue() {
  const turn = ++continueGeneration
  continueLoading.value = true; continueError.value = ''
  try {
    const response = await continueClient.library('continue', 0)
    if (disposed || turn !== continueGeneration || !safeMode.value || !response) return
    continueRows.value = (response.items || []).slice(0, 12)
  } catch (error) { if (!disposed && turn === continueGeneration && safeMode.value) continueError.value = onlineStateError(error) }
  finally { if (!disposed && turn === continueGeneration) continueLoading.value = false }
}
function refreshRecords() {
  void loadContinue()
  if (pageView.value === 'records') void loadLibrary()
}
function selectLibrary(section) {
  void showRecords(section)
}
function sourceChanged(discover = true, navigationTicket = null) {
  if (!navigationCurrent(navigationTicket ?? navigationGeneration)) return
  if (discover && sourceId.value === lastSourceId) { scheduleAutomaticRefresh(); return }
  if (navigationTicket === null) navigationGeneration++
  const fromList = aiNavigationContext(route.path)?.title?.slice(0, 100)
  if (discover && fromList && committedQuery.value === fromList) discoveryTitle = fromList
  closeHostDialog(false)
  cancelAutomaticRefresh()
  clearDetailReturnFocus()
  cancelRelated(true)
  rememberBrowse(sources.value.find(source => source.id === lastSourceId))
  lastSourceId = sourceId.value
  if (route.query.source || route.query.item) {
    const target = { ...route.query, source: sourceId.value }
    delete target.item
    void writeRoute(target, true)
  }
  healthGeneration++; healthClient.cancel(); health.value = null; void loadHealth()
  itemStateGeneration++; itemStateLoading.value = false
  generation++; cancelCatalogue(); void closePlayer(); detail.value = null; itemState.value = null; detailError.value = ''; detailLoading.value = false
  resetBrowse()
  if (discover) void loadSources(sourceId.value)
}
function selectCategory(id, scope = 'exact', selectedYear = year.value) {
  if (filtersDisabled.value || id === categoryId.value && scope === searchCategoryScope.value && selectedYear === year.value && searched.value) return
  rememberBrowse()
  categoryId.value = id; searchCategoryScope.value = scope; syncChannel(); setYear(selectedYear)
  if (committedQuery.value && canSearchFilters.value) void search(1, committedQuery.value, { filter: true })
  else void search(1, '')
}
function selectChannel(id) {
  if (searching.value && !searchProgress.value) return
  if (!id) {
    rememberBrowse(); channelId.value = ''; categoryId.value = ''; searchCategoryScope.value = 'exact'; setYear(''); query.value = ''; void search(1, '')
    return
  }
  if (searchFiltersUnavailable.value) return
  const channel = categoryTree.value.channels.find(value => value.id === id)
  if (!channel) return
  if (committedQuery.value && canSearchFilters.value) selectCategory(id, 'descendants')
  else selectCategory(onlineChannelCategory(channel, channelSelections.value[id]))
}
function openCategories() {
  if (!searchFiltersUnavailable.value) categoriesOpen.value = true
}
function applyDialogFilters(id, value) {
  categoriesOpen.value = false
  const root = categoryTree.value.channels.some(channel => channel.id === id)
  selectCategory(id, committedQuery.value && root ? 'descendants' : 'exact', value)
}
function removeFilter(chip) {
  if (chip.key === 'category') selectCategory('')
  else selectCategory(categoryId.value, searchCategoryScope.value, '')
}
function retryResults() {
  const attempt = lastQuery.value
  const terminal = searchProgress.value?.status === 'error' && !searchProgress.value.can_continue
  categoryId.value = attempt.categoryId || ''; searchCategoryScope.value = attempt.categoryScope || 'exact'
  channelId.value = attempt.channelId || ''; setYear(attempt.year || '')
  void search(attempt.page, attempt.query, { force: !!attempt.force || terminal, more: !!attempt.more && !terminal,
    offset: terminal ? 0 : attempt.offset || 0, filter: !!attempt.filter, position: attempt.position, retry: true })
}
function loadMoreResults() {
  if (searching.value || !searchProgress.value?.has_more) return
  categoryId.value = loadedCategoryId.value; searchCategoryScope.value = loadedCategoryScope.value
  channelId.value = loadedChannelId.value; setYear(loadedYear.value)
  void search(1, loadedQuery.value, { more: true, offset: results.value.length, position: captureOnlinePosition(browseRoot.value) || browsePosition })
}
async function progressiveSearch(text, requested, turn, navigation, options, changingView) {
  const source = selectedSource.value
  const conditions = { category_id: requested.categoryId, category_scope: requested.categoryScope,
    year: requested.year, offset: options.force ? 0 : options.offset || 0, limit: 20 }
  const valid = () => current(turn) && navigationCurrent(navigation)
  let base = options.more && !options.force ? results.value.slice(0, conditions.offset) : []
  const retainFailedRefresh = options.force && results.value.length > 0 && loadedQuery.value === text
    && loadedCategoryId.value === requested.categoryId && loadedCategoryScope.value === requested.categoryScope && loadedYear.value === requested.year
  const cached = onlineBrowseMemory.read(cacheScope, source, { ...requested, query: text, page: 1 })
  const previous = searchProgress.value?.query === text && searchProgress.value.source?.id === source.id
    && searchProgress.value.configuration_token === source.configuration_token ? searchProgress.value : cached?.response?.progressive
  let response, rebuilt = false
  const session = options.force ? null : previous
  const rebuild = async () => {
    if (rebuilt) throw Object.assign(new Error('在线搜索会话已过期'), { code: 'online_search_session_expired' })
    rebuilt = true; base = []; conditions.offset = 0
    return client.createSearchSession(source.id, text, conditions, true)
  }
  const accept = value => {
    if (!valid() || !value) return
    if (value.query !== text || value.source.id !== source.id || value.configuration_token !== source.configuration_token) {
      throw Object.assign(new Error('在线搜索响应范围无效'), { code: 'online_source_changed' })
    }
    if (searchProgress.value?.session_id === value.session_id && value.version < searchProgress.value.version) return false
    if (retainFailedRefresh && value.status === 'error' && value.scanned === 0) {
      searchError.value = onlineCatalogError({ code: value.error_code })
      return false
    }
    const { items, categories: taxonomy, ...metadata } = value
    results.value = [...base, ...items]
    searchProgress.value = { ...metadata, displayed: results.value.length }
    acceptCategories(taxonomy)
    page.value = 1; pageCount.value = 1; total.value = value.total ?? value.found
    loadedQuery.value = text; loadedCategoryId.value = requested.categoryId; loadedCategoryScope.value = requested.categoryScope
    loadedChannelId.value = requested.channelId; loadedYear.value = requested.year; searched.value = true
    loadedAt = value.validated_at || Date.now()
    searchError.value = value.error_code ? onlineCatalogError({ code: value.error_code }) : ''
    checkedAt.value = 0; hasUpdates.value = false; updateCheckError.value = ''
    rememberBrowse(source, false)
    return true
  }
  try {
    let created = !session
    if (session) {
      try { response = await client.readSearchSession(session.session_id, conditions, source.id) }
      catch (error) {
        if (error?.code !== 'online_search_session_expired' || !valid()) throw error
        response = await rebuild(); created = true
      }
    }
    else if (valid()) response = await client.createSearchSession(source.id, text, conditions, !!options.force)
    if (!valid() || !response) return
    if (accept(response) === false) return
    const shouldContinue = response.items.length < conditions.limit && response.can_continue
      && (!response.error_code || options.more || options.retry) && (!created || !!requested.categoryId || !!requested.year)
    if (shouldContinue) {
      const id = response.session_id
      let advancing = true
      const poll = () => {
        progressTimer = setTimeout(async () => {
          if (!advancing || !valid()) return
          try {
            const update = await searchProgressClient.readSearchSession(id, conditions, source.id)
            if (advancing && valid() && update) accept(update)
          } catch { /* The bounded main request owns failure and retry feedback. */ }
          finally { if (advancing && valid()) poll() }
        }, 2000)
      }
      poll()
      try {
        try { response = await client.moreSearchSession(id, conditions, source.id) }
        catch (error) {
          if (error?.code !== 'online_search_session_expired' || !valid()) throw error
          advancing = false; stopProgressPolling()
          response = await rebuild()
        }
        if (valid() && response) accept(response)
      } finally { advancing = false; if (valid()) stopProgressPolling() }
    }
    if (!valid()) return
    if (options.force) posterGeneration.value++
    browsePosition = options.position || (options.force || options.more ? browsePosition : null)
    await restoreBrowse(browsePosition, { top: changingView && !options.filter && !options.more && !options.position && !options.force })
  } finally { if (valid()) stopProgressPolling() }
}
function resetResultQuery() {
  // A draft can differ from the query that produced the empty result.
  if (!canBrowse.value || query.value.trim() !== loadedQuery.value) {
    const field = browseTools.value?.querySelector?.('#online-query')
    field?.focus()
    field?.select()
    return
  }
  clearSearch()
}
function clearSearch() {
  query.value = ''
  if (committedQuery.value || loadedQuery.value) void search(1, '')
}

async function search(nextPage = 1, text = query.value, options = {}) {
  const navigation = options.navigationTicket ?? ++navigationGeneration
  if (!navigationCurrent(navigation)) return
  closeHostDialog(false)
  if (!sourceId.value || !safeMode.value || !text.trim() && !canBrowse.value) return
  cancelAutomaticRefresh()
  cancelRelated(true)
  rememberBrowse()
  const progressive = !!text.trim() && canSearchFilters.value
  if (text.trim() && !progressive) { categoryId.value = ''; channelId.value = ''; searchCategoryScope.value = 'exact'; setYear('') }
  committedQuery.value = text.trim()
  const requestedCategory = categoryId.value
  const requestedYear = canFilterYear.value ? year.value : ''
  const requestedChannel = channelId.value
  const requestedScope = progressive && categoryTree.value.channels.some(channel => channel.id === requestedCategory && channel.children.length)
    ? 'descendants' : progressive ? searchCategoryScope.value : 'exact'
  searchCategoryScope.value = requestedScope
  const changingView = searched.value && (nextPage !== page.value || requestedCategory !== loadedCategoryId.value || requestedScope !== loadedCategoryScope.value || requestedYear !== loadedYear.value || text.trim() !== loadedQuery.value)
  const turn = ++generation
  positionIntent++
  cancelCatalogue()
  itemStateGeneration++; itemStateLoading.value = false
  void closePlayer(); detail.value = null; itemState.value = null; detailError.value = ''; detailLoading.value = false
  searching.value = true; searchError.value = ''; lastQuery.value = { page: nextPage, query: text,
    categoryId: requestedCategory, categoryScope: requestedScope, year: requestedYear, channelId: requestedChannel,
    more: !!options.more, offset: options.offset || 0, filter: !!options.filter,
    force: !!options.force, position: options.position || (options.force ? browsePosition : null) }
  try {
    if (progressive) {
      await progressiveSearch(text.trim(), { categoryId: requestedCategory, categoryScope: requestedScope,
        year: requestedYear, channelId: requestedChannel }, turn, navigation, options, changingView)
      return
    }
    searchProgress.value = null
    const cached = !options.force && onlineBrowseMemory.read(cacheScope, selectedSource.value,
      { page: nextPage, categoryId: requestedCategory, year: requestedYear, channelId: requestedChannel, query: text.trim() })
    if (cached?.response) {
      applyBrowse(cached, query.value)
      browsePosition = options.position || (changingView ? null : cached.position)
      await restoreBrowse(browsePosition, { top: changingView && !options.position })
      return
    }
    const browsing = !text.trim() && selectedSource.value?.capabilities?.browse
    const response = await (browsing ? client.browse(sourceId.value, nextPage, requestedCategory, requestedYear) : client.search(sourceId.value, text, nextPage))
    if (!current(turn) || !navigationCurrent(navigation) || !response) return
    results.value = response.items || []; page.value = response.page; pageCount.value = response.page_count
    acceptCategories(browsing ? response.categories : undefined)
    total.value = response.total; loadedQuery.value = text.trim(); loadedCategoryId.value = requestedCategory; loadedCategoryScope.value = 'exact'; searched.value = true; loadedAt = Date.now()
    syncChannel(); loadedChannelId.value = channelId.value; loadedYear.value = requestedYear
    if (options.force) posterGeneration.value++
    browsePosition = options.position || (options.force ? browsePosition : null)
    onlineBrowseMemory.clearPending(cacheScope, selectedSource.value, browseSelection())
    rememberBrowse(selectedSource.value, false)
    onlineBrowseMemory.recordAttempt(cacheScope, selectedSource.value, browseSelection(), loadedAt)
    checkedAt.value = loadedAt; hasUpdates.value = false; updateCheckError.value = ''
    await restoreBrowse(browsePosition, { top: changingView && !options.position && !options.force })
  } catch (error) { if (current(turn) && navigationCurrent(navigation)) searchError.value = onlineCatalogError(error) }
  finally { if (current(turn) && navigationCurrent(navigation)) { searching.value = false; void loadHealth(); scheduleAutomaticRefresh() } }
}
function refreshResults(position = null) {
  if (!loadedQuery.value && !continueLoading.value) void loadContinue()
  categoryId.value = loadedCategoryId.value; searchCategoryScope.value = loadedCategoryScope.value
  channelId.value = loadedChannelId.value; setYear(loadedYear.value)
  return search(page.value, loadedQuery.value, { force: true, position })
}
async function readItemState(data, turn) {
  const ticket = ++itemStateGeneration
  itemStateLoading.value = true
  try {
    const response = await stateClient.item(data.item.id)
    if (current(turn) && ticket === itemStateGeneration && detail.value?.item.id === data.item.id && response) itemState.value = response
  } catch (error) { if (current(turn) && ticket === itemStateGeneration) stateNotice.value = onlineStateError(error) }
  finally { if (current(turn) && ticket === itemStateGeneration && detail.value?.item.id === data.item.id) itemStateLoading.value = false }
}
function clearDetailReturnFocus() {
  if (detailReturnFocus) detailReturnFocus.element = null
  detailReturnFocus = null
}
function rememberDetailReturnFocus(externalId, options) {
  if (!surfaceVisible.value) return // Another season retains the original browse target.
  clearDetailReturnFocus()
  const active = globalThis.document?.activeElement
  const attributes = ['data-online-result', 'data-online-recommendation', 'data-online-library-detail', 'data-online-resume']
  const attribute = attributes.find(name => active?.hasAttribute?.(name))
  const fallback = options.itemId ? options.resume ? 'data-online-resume' : 'data-online-library-detail' : 'data-online-result'
  detailReturnFocus = { element: attribute ? active : null, source: sourceId.value,
    attribute: attribute || fallback, key: attribute ? active.getAttribute(attribute) : options.itemId || externalId }
}
function focusDetailReturn(target) {
  if (!target || target.source !== sourceId.value) return
  const available = element => element?.isConnected && !element.disabled && typeof element.focus === 'function'
  let element = target.element
  if (!available(element) && /^[A-Za-z0-9_-]{1,128}$/.test(target.key)) {
    const root = ['data-online-result', 'data-online-recommendation'].includes(target.attribute) ? browseRoot.value
      : pageView.value === 'records' ? libraryRoot.value : browseTools.value
    element = root?.querySelector?.('[' + target.attribute + '="' + target.key + '"]')
  }
  if (!available(element)) element = browseTools.value?.querySelector?.('#online-query')
  if (available(element)) element.focus({ preventScroll: true })
}
async function showDetailTop(turn) {
  const position = positionIntent
  await nextTick()
  if (!current(turn) || position !== positionIntent || !detail.value || hostDialog.value || playing.value || starting.value) return
  detailTitle.value?.focus?.({ preventScroll: true })
  detailRoot.value?.scrollIntoView?.({ block: 'start', behavior: 'instant' })
}
function preferredLine(lines, previousId) {
  if (previousId && lines.some(line => line.id === previousId)) return previousId
  return lines.find(line => line.entries.some(entry => entry.supported && entry.identity))?.id || lines[0]?.id || ''
}
function applyCatalogueDetail(response) {
  detail.value = response
  refreshContinuePoster(response)
}
function refreshContinuePoster(response) {
  if (!onlineArtworkPath(response.poster_path)) return
  // A renewed lease can keep its URL. A fresh records read lets only failed
  // cards retry, while successful downloads stay mounted.
  const { id, source_id: source } = response.item
  if (continueLoading.value || continueRows.value.some(row => row.available
    && row.item.id === id && row.item.source_id === source)) void loadContinue()
}
async function openDetail(externalId, options = {}) {
  const navigation = options.navigationTicket ?? ++navigationGeneration
  if (!navigationCurrent(navigation)) return
  cancelAutomaticRefresh(); stopProgressPolling()
  closeHostDialog(false)
  rememberDetailReturnFocus(externalId, options)
  cancelRelated(true)
  rememberDetailOrigin()
  if (!options.routeSync) void writeRoute({ ...surfaceQuery(), item: externalId })
  positionIntent++
  const turn = ++generation, source = sourceId.value
  searching.value = false
  lineSelectionIntent = 0; itemStateGeneration++; itemStateLoading.value = false; categoriesOpen.value = false
  cacheDialog.value = false; networkPrompt.value = null; detailCached.value = false; detailCacheEntries.value = []; cacheItemId.value = ''
  void closePlayer(); detail.value = null; itemState.value = null; detailError.value = ''; detailLoading.value = true; lastDetailId.value = externalId
  try {
    const cached = options.verifiedDetail ? null : await cacheDetailClient.lookup(source, externalId)
    if (!current(turn) || !navigationCurrent(navigation)) return
    const response = options.verifiedDetail || cached?.detail || await client.detail(source, externalId)
    if (!current(turn) || !navigationCurrent(navigation) || !response) return
    if (cached) applyCacheSnapshot(cached)
    else applyCatalogueDetail(response)
    const cachedMovie = isMovie.value ? cached?.entries.find(entry => entry.state === 'ready') : null
    lineId.value = cachedMovie?.identity.line_id || preferredLine(detail.value.lines)
    detailLoading.value = false
    void showDetailTop(turn)
    if (options.prepared) itemState.value = options.prepared.state
    else await readItemState(response, turn)
    if (!current(turn) || !navigationCurrent(navigation)) return
    if (!lineSelectionIntent && resumeEntry.value && (!cachedMovie || options.resume
        || detailCacheLookup.value(resumeEntry.value.identity)?.state === 'ready')) lineId.value = resumeEntry.value.identity.line_id
    if (!options.resume || lineSelectionIntent) return
    if (options.itemId && options.itemId !== response.item.id) { stateNotice.value = '来源内容已变化，请在详情中重新选择。'; return }
    const entry = findEntry(response, options.identity)
    if (!entry) { stateNotice.value = '上次线路或分集已变化，请在详情中重新选择。'; return }
    lineId.value = entry.identity.line_id
    await play(entry, { prepared: options.prepared })
  } catch (error) { if (current(turn) && navigationCurrent(navigation)) detailError.value = onlineCatalogError(error) }
  finally { if (current(turn) && navigationCurrent(navigation)) { detailLoading.value = false; if (!detailCached.value) { void loadHealth(); if (detail.value && !detailError.value) { openHostDialog(true); void loadRelated() } } } }
}
async function openSaved(row, resume) {
  if (!row.available || !safeMode.value || loadingSources.value || sourcesError.value) return
  const ticket = ++navigationGeneration
  rememberDetailOrigin()
  sourceId.value = lastSourceId = row.source.id
  await openDetail(row.item.external_id, { resume: resume && !!row.progress, identity: row.progress?.identity, itemId: row.item.id, navigationTicket: ticket })
}
function openRelated(externalId) {
  void openDetail(externalId)
}
async function backToResults(navigate = true, navigationTicket = null) {
  const ticket = navigationTicket ?? ++navigationGeneration
  if (!navigationCurrent(ticket)) return
  closeHostDialog(false)
  const target = detailReturnFocus
  const origin = detailOrigin
  detailOrigin = null
  cancelRelated(true)
  cacheDialog.value = false; networkPrompt.value = null; cacheDetailClient.cancel(); detailCached.value = false; detailCacheEntries.value = []
  itemStateGeneration++; itemStateLoading.value = false
  generation++; cancelCatalogue(); void closePlayer(); detail.value = null; itemState.value = null; detailError.value = ''; detailLoading.value = false; searching.value = false
  if (origin) {
    await restoreSurface(origin, ticket)
    if (!navigationCurrent(ticket)) return
    if (navigate) void writeRoute(surfaceQuery(), true)
    if (current(generation) && surfaceVisible.value && !origin.focus?.isConnected) focusDetailReturn(target)
    if (detailReturnFocus === target) clearDetailReturnFocus()
    return
  }
  if (navigate && (route.query.item || route.query.cache_item)) void writeRoute(surfaceQuery(), true)
  if (pageView.value === 'records') { await loadLibrary(); return }
  let restoring
  if (!searched.value && canBrowse.value) restoring = search(1, '', { navigationTicket: ticket })
  else if (loadedAt && Date.now() - loadedAt >= ONLINE_BROWSE_NAVIGATION_MS) restoring = search(page.value, loadedQuery.value, { force: true, position: browsePosition, navigationTicket: ticket })
  else restoring = restoreBrowse()
  const turn = generation
  await restoring
  const position = positionIntent
  await nextTick()
  // A later navigation, modal or focused user control owns focus from here.
  const active = globalThis.document?.activeElement
  if (current(turn) && navigationCurrent(ticket) && position === positionIntent && browseVisible.value && !categoriesOpen.value
    && (!active || active === globalThis.document?.body)) focusDetailReturn(target)
  if (detailReturnFocus === target) clearDetailReturnFocus()
}
function selectLine(id) {
  if (!detail.value?.lines.some(line => line.id === id)) return
  lineSelectionIntent++
  cancelRelated(false, true); void closePlayer(); lineId.value = id
}
async function locateLastEntry() {
  const entry = lastEntry.value
  if (!entry || itemStateLoading.value || starting.value || !safeMode.value) return
  const turn = generation, item = detail.value.item.id, identity = entry.identity
  selectLine(identity.line_id)
  const selection = lineSelectionIntent
  await nextTick()
  if (current(turn) && detail.value?.item.id === item && lineSelectionIntent === selection
    && lineId.value === identity.line_id && sameIdentity(lastEntry.value?.identity, identity)) await episodePicker.value?.locateLast?.()
}
async function stopRun(run) {
  if (!run) return
  if (run.stopping) return run.stopping
  run.cancelSelection?.()
  run.stopping = (async () => {
    if (playing.value?.key === run.key) playing.value = null
    await nextTick() // the child's beforeUnmount emits its final decoded snapshot
    await run.writer.close()
    recommendationGeneration.value++
    if (run.prepared) void run.prepared.client.close()
    if (activeRun === run) activeRun = null
  })()
  return run.stopping
}
async function closePlayer() {
  playIntent++; cancelNext(); starting.value = false
  const run = activeRun
  await stopRun(run)
  if (run && !disposed && safeMode.value) { refreshRecords(); if (!run.local) void loadHealth() }
}
async function switchToAlternative(run, candidate, signal) {
  const view = generation
  const stillPlaying = () => !disposed && activeRun === run && !run.stopping && safeMode.value && generation === view
  if (!stillPlaying() || run.local || run.cancelSelection || signal?.aborted) return
  const target = validateOnlineIdentity(candidate.identity)
  if (!/^[A-Za-z0-9_-]{32,128}$/.test(candidate.recommendation_token || '')) throw new Error('invalid recommendation')
  const catalog = createOnlineCatalogClient(), records = createOnlineStateClient()
  const client = createOnlinePlaybackClient(), pending = new AbortController()
  const cancel = () => { pending.abort(); catalog.close(); records.close(); void client.close() }
  run.cancelSelection = cancel
  signal?.addEventListener('abort', cancel, { once: true })
  let prepared
  try {
    const fresh = await catalog.detail(target.source_id, candidate.external_id)
    if (pending.signal.aborted || !stillPlaying()) return
    const entry = findEntry(fresh, target)
    if (!entry || fresh.item.title !== candidate.title || entry.label !== candidate.entry_label) {
      throw Object.assign(new Error(), { code: 'online_recommendation_changed' })
    }
    if (!sources.value.some(source => source.id === target.source_id)) {
      const refreshed = await catalog.sources()
      if (pending.signal.aborted || !stillPlaying()) return
      if (!refreshed?.enabled || onlineBrowseScope(refreshed.scope_token, viewing) !== cacheScope
          || !refreshed.items.some(source => source.id === target.source_id)) throw new Error('source unavailable')
      sources.value = refreshed.items
    }
    // The server verifies the recommendation against the actual target of this session.
    const [descriptor, state] = await Promise.all([
      client.create(target, { signal: pending.signal, recommendation: candidate.recommendation_token }),
      records.item(target.item_id, target),
    ])
    if (pending.signal.aborted || !stillPlaying()) return
    if (!state || state.item_id !== target.item_id || !state.available || !state.scope_token
        || (run.scopeToken && state.scope_token !== run.scopeToken)) throw new Error('state changed')
    prepared = markRaw({ descriptor, client, state, claimed: false })
    // Stopping the original run now commits the handoff; it no longer owns the new lease.
    run.cancelSelection = null
    signal?.removeEventListener('abort', cancel)
    sourceId.value = lastSourceId = target.source_id
    await openDetail(candidate.external_id, { resume: true, identity: target, itemId: target.item_id, verifiedDetail: fresh, prepared })
  } finally {
    if (!prepared?.claimed) cancel()
    catalog.close(); records.close()
    signal?.removeEventListener('abort', cancel)
    if (run.cancelSelection === cancel) run.cancelSelection = null
  }
}
async function play(entry, { automatic = false, prepared = null } = {}) {
  if (!entry?.supported || !entry.identity || !safeMode.value || !detail.value) return
  if (cacheContext.value && !enabled.value) return
  if (detailCached.value && detailCacheLookup.value(entry.identity)?.state !== 'ready') {
    networkError.value = ''; networkPrompt.value = entry; return
  }
  cancelAutomaticRefresh()
  closeHostDialog(false)
  cancelRelated(false, true)
  if (!automatic) cancelNext()
  const intent = ++playIntent, view = generation, data = detail.value
  const identity = validateOnlineIdentity(entry.identity)
  starting.value = true; stateNotice.value = ''
  await stopRun(activeRun)
  if (disposed || intent !== playIntent || view !== generation || !safeMode.value) return
  let state = prepared?.state
  try { if (!prepared) state = await stateClient.item(identity.item_id, identity) }
  catch (error) { if (intent === playIntent && safeMode.value) stateNotice.value = onlineStateError(error) }
  if (disposed || intent !== playIntent || view !== generation || !safeMode.value) return
  const saved = state?.selected_progress
  const remembered = progress.get(identity)
  const position = state ? saved?.updated_at > 0 ? saved.completed ? 0 : saved.position : 0 : remembered?.position || 0
  const run = { key: ++runId, intent, identity, source: identity.source_id, externalId: lastDetailId.value,
    itemId: data.item.id, scopeToken: state?.scope_token, prepared, local: detailCached.value, endedHandled: false, stopping: null, writer: null }
  run.writer = createOnlineProgressWriter({ identity, scopeToken: state?.scope_token,
    revision: saved?.writer_revision || 0,
    onNotice: (message, code) => {
      if (code === 'online_state_scope_changed') progress.clear(identity)
      if (!disposed && activeRun === run && playIntent === run.intent && safeMode.value) stateNotice.value = message
    },
    onSaved: value => { if (!disposed && activeRun === run && safeMode.value && itemState.value?.item_id === identity.item_id) itemState.value = { ...itemState.value, last_progress: value, selected_progress: value } },
  })
  activeRun = run
  if (prepared) prepared.claimed = true
  lastPlayerFailure.value = null
  playing.value = { key: run.key, identity, local: run.local, title: data.item.title + (data.item.kind === 'tv' ? ' · ' + entry.label : ''), position,
    lineTitle: [sources.value.find(source => source.id === identity.source_id)?.name,
      data.lines.find(line => line.id === identity.line_id)?.label].filter(Boolean).join(' · '),
    prepared,
    switchSource: (candidate, signal) => switchToAlternative(run, candidate, signal),
    failure: (code, cached) => {
      if (activeRun === run) lastPlayerFailure.value = code ? { view, identity, code, cached, replay: () => {
        if (!disposed && view === generation && safeMode.value && !playing.value && lineId.value === identity.line_id) {
          void play(findEntry(detail.value, identity))
        }
      } } : null
    },
    prepareSession: value => activeRun === run && !run.stopping ? run.writer.session(value) : false,
    progress: value => {
      if (activeRun !== run || !sameIdentity(value.identity, identity) || value.first_frame !== true) return
      progress.save(identity, { ...value, position: value.completed ? 0 : value.position })
      run.writer.update(value)
    },
    close: () => { if (activeRun === run) void closePlayer() },
    ended: value => { void onEnded(run, value) },
  }
  if (state && detail.value?.item.id === identity.item_id) itemState.value = { ...state, last_progress: state.last_progress }
  starting.value = false
}
async function onEnded(run, identity) {
  if (disposed || activeRun !== run || run.endedHandled || !sameIdentity(run.identity, identity) || !safeMode.value) return
  run.endedHandled = true
  const shouldContinue = autoplay.value && identity.kind === 'episode'
  const ticket = ++nextIntent, view = generation
  nextLoading.value = shouldContinue
  await stopRun(run)
  if (!disposed && safeMode.value) { refreshRecords(); if (!run.local) void loadHealth() }
  if (!shouldContinue || disposed || ticket !== nextIntent || view !== generation || !safeMode.value || !autoplay.value) return
  try {
    if (run.local) {
      const snapshot = await cacheNextClient.detail(run.itemId)
      if (disposed || ticket !== nextIntent || view !== generation || !safeMode.value || !autoplay.value || !snapshot) return
      applyCacheSnapshot(snapshot)
      // Keep the picker usable when a refresh removed the playing line.
      // Only the original identity can authorize automatic continuation.
      lineId.value = preferredLine(detail.value.lines, identity.line_id)
      const entries = detail.value.lines.find(line => line.id === identity.line_id)?.entries || []
      const index = entries.findIndex(entry => sameIdentity(entry.identity, identity)), entry = index >= 0 ? entries[index + 1] : null
      if (!entry) { stateNotice.value = index < 0 ? '当前缓存的线路或分集已变化，请手动选集。' : '当前线路已播放完毕。'; return }
      nextLoading.value = false
      if (detailCacheLookup.value(entry.identity)?.state !== 'ready') { networkError.value = ''; networkPrompt.value = entry; return }
      await play(entry, { automatic: true }); return
    }
    const fresh = await nextClient.detail(run.source, run.externalId)
    if (disposed || ticket !== nextIntent || view !== generation || !safeMode.value || !autoplay.value || !fresh) return
    const entry = nextOnlineEpisode(fresh, identity)
    applyCatalogueDetail(fresh)
    lineId.value = preferredLine(fresh.lines, identity.line_id)
    if (!entry) {
      const entries = fresh.lines?.find(value => value.id === identity.line_id)?.entries || []
      const index = entries.findIndex(value => sameIdentity(value.identity, identity))
      stateNotice.value = index < 0 ? '当前线路或分集已变化，请手动选集。'
        : index + 1 < entries.length ? '下一集暂不支持播放，请手动选择。' : '当前线路已播放完毕。'
      return
    }
    nextLoading.value = false
    await play(entry, { automatic: true })
  } catch (error) { if (!disposed && ticket === nextIntent && safeMode.value) stateNotice.value = '下一集未能加载，请手动选集。' + onlineCatalogError(error) }
  finally { if (ticket === nextIntent) nextLoading.value = false }
}
async function mutateItem(id, work) {
  if (mutationBusy.value.has(id) || !safeMode.value) return
  mutationBusy.value = new Set([...mutationBusy.value, id])
  const view = generation, playback = playIntent
  try {
    await work()
    recommendationGeneration.value++
    if (!disposed && view === generation && safeMode.value) { if (playback === playIntent) stateNotice.value = ''; refreshRecords() }
  }
  catch (error) { if (!disposed && view === generation && playback === playIntent && safeMode.value) stateNotice.value = onlineStateError(error) }
  finally { mutationBusy.value = new Set([...mutationBusy.value].filter(value => value !== id)) }
}
function favoriteDetail() {
  const item = detail.value?.item, state = itemState.value
  if (!item || !state) return
  const favorite = !state.favorite, scope = state.scope_token
  void mutateItem(item.id, async () => {
    await stateClient.favorite(item.id, favorite, scope)
    if (detail.value?.item.id === item.id && itemState.value?.scope_token === scope && safeMode.value) itemState.value = { ...itemState.value, favorite }
  })
}
function favoriteRow(row, favorite) {
  const scope = libraryScope.value
  void mutateItem(row.item.id, () => stateClient.favorite(row.item.id, favorite, scope))
}
function clearHistory(row) {
  const scope = libraryScope.value, view = generation
  void mutateItem(row.item.id, async () => {
    const response = await stateClient.deleteHistory(row.item.id, scope)
    if (disposed || view !== generation || !safeMode.value) return
    progress.clearAll()
    if (libraryScope.value === scope) libraryScope.value = response.scope_token
    if (itemState.value?.scope_token === scope) itemState.value = { ...itemState.value, scope_token: response.scope_token,
      ...(itemState.value.item_id === row.item.id ? { last_progress: null, selected_progress: null } : {}) }
  })
}
function safeAttribution(value) { try { const url = new URL(value); return url.protocol === 'https:' && !url.username && !url.password ? url.href : undefined } catch { return undefined } }
function unsupportedReason(reason) { return ['host_not_allowed', 'target_host_not_allowed'].includes(reason) ? '媒体主机尚未加入此来源允许列表' : '当前线路不支持直接播放，请选择其他线路' }
const stopCleanup = registerViewingPlaybackCleanup(async () => {
  navigationGeneration++
  closeHostDialog(false); hostReminders.clear()
  clearDetailReturnFocus()
  recordSurfaces.clear()
  cancelRelated(true)
  clearCacheWork()
  clearOnlineBrowse(); cacheScope = ''; positionIntent++; homeReturn = detailOrigin = null; continueRows.value = []; continueError.value = ''; suspendedWork = null
  generation++; libraryGeneration++; continueGeneration++; playIntent++; cancelNext(); cancelCatalogue(); stateClient.cancel(); continueClient.cancel()
  healthGeneration++; healthClient.cancel(); health.value = null; healthError.value = ''; healthLoading.value = false
  const closing = stopRun(activeRun)
  itemStateGeneration++; itemStateLoading.value = false
  detail.value = null; itemState.value = null; resetBrowse(); libraryRows.value = []; libraryScope.value = ''; libraryTotal.value = 0; libraryOffset.value = 0
  stateNotice.value = ''; searching.value = detailLoading.value = starting.value = false
  await closing
})
watch(browseVisible, visible => { if (!visible && hostDialog.value?.fromResults) closeHostDialog(false) })
watch(() => [viewing.mode, viewing.generation, viewing.revision, viewing.locallyLocked], () => {
  navigationGeneration++
  closeHostDialog(false); hostReminders.clear()
  clearDetailReturnFocus()
  recordSurfaces.clear()
  cancelRelated(true)
  clearCacheWork()
  clearOnlineBrowse(); cacheScope = ''; positionIntent++
  homeReturn = detailOrigin = null; continueRows.value = []; continueError.value = ''; continueLoading.value = false
  generation++; libraryGeneration++; continueGeneration++; cancelCatalogue(); stateClient.cancel(); continueClient.cancel(); cancelNext()
  healthGeneration++; healthClient.cancel(); health.value = null; healthLoading.value = false; healthError.value = ''
  itemStateGeneration++; itemStateLoading.value = false
  detail.value = null; itemState.value = null; detailError.value = ''; detailLoading.value = false; resetBrowse()
  libraryRows.value = []; libraryScope.value = ''; libraryTotal.value = 0; libraryOffset.value = 0
  void closePlayer()
  suspendedWork = { type: 'sources' }
  const turn = generation
  if (safeMode.value) void nextTick(() => { if (current(turn)) { suspendedWork = null; loadPage() } })
}, { flush: 'sync' })
watch(() => viewing.suspended, suspended => {
  positionIntent++
  if (suspended) {
    navigationGeneration++
    lastCacheList.value = null
    cancelAutomaticRefresh()
    closeHostDialog(false)
    cancelRelated(true)
    cacheDetailClient.cancel(); cacheNextClient.cancel(); cacheDialog.value = false; networkPrompt.value = null
    categoriesOpen.value = false
    // Verification temporarily hides content. It does not revoke an otherwise
    // unchanged session or discard the selected detail and active player.
    if (!detail.value && !detailLoading.value && !detailError.value) browsePosition = captureOnlinePosition(browseRoot.value) || browsePosition
    if (loadingSources.value) suspendedWork = { type: 'sources' }
    else if (detailLoading.value && !detail.value) suspendedWork = detailCached.value && cacheItemId.value
      ? { type: 'cache-detail', itemId: cacheItemId.value } : { type: 'detail', id: lastDetailId.value }
    else if (searching.value) suspendedWork = { type: 'search', page: lastQuery.value.page, query: lastQuery.value.query,
      category: lastQuery.value.categoryId, categoryScope: lastQuery.value.categoryScope, year: lastQuery.value.year, channelId: lastQuery.value.channelId,
      more: lastQuery.value.more, offset: lastQuery.value.offset, filter: lastQuery.value.filter,
      force: lastQuery.value.force, position: lastQuery.value.position }
    generation++; libraryGeneration++; continueGeneration++; cancelCatalogue(); stateClient.cancel(); continueClient.cancel(); cancelNext()
    healthGeneration++; healthClient.cancel(); healthLoading.value = false
    itemStateGeneration++; itemStateLoading.value = false
    searching.value = detailLoading.value = starting.value = libraryLoading.value = continueLoading.value = false
    return
  }
  if (!safeMode.value) return
  const work = suspendedWork
  suspendedWork = null
  if (routeKey(route.query) !== handledRoute) {
    // Back/forward remains available while verification hides the page. That
    // newer destination wins over the cancelled detail or catalogue request.
    if (work?.type === 'sources' || loadingSources.value) { pageView.value = pageViewFor(route.query.view); loadPage() }
    else {
      // A cancelled detail is still a navigation surface until syncRoute
      // restores its origin; it must not capture a new origin from empty UI.
      if (['detail', 'cache-detail'].includes(work?.type) && !detail.value) detailLoading.value = true
      void syncRoute()
    }
    refreshRecords()
    return
  }
  if (work?.type === 'sources') loadPage()
  else if (work?.type === 'cache-detail') void openCacheItem({ item_id: work.itemId }, null, { routeSync: true })
  else if (work?.type === 'detail') void openDetail(work.id)
  else if (work?.type === 'search') { categoryId.value = work.category; searchCategoryScope.value = work.categoryScope || 'exact'; channelId.value = work.channelId || ''; setYear(work.year || ''); void search(work.page, work.query, { force: work.force, more: work.more, offset: work.offset, filter: work.filter, position: work.position }) }
  else {
    if (!detailCached.value) void loadHealth()
    if (detail.value) {
      const turn = generation
      // Refresh the current detail before the secondary history shelf. Both
      // remain cancellable if another verification or user intent intervenes.
      void readItemState(detail.value, turn).then(() => { if (current(turn)) { refreshRecords(); void loadRelated() } })
      return
    }
    void restoreBrowse()
  }
  refreshRecords()
}, { flush: 'sync' })
onMounted(() => {
  globalThis.document?.addEventListener?.('visibilitychange', visibilityChanged)
  if (safeMode.value) loadPage()
  else loadingSources.value = libraryLoading.value = continueLoading.value = false
})
onBeforeUnmount(() => rememberBrowse())
onUnmounted(() => {
  navigationGeneration++
  cancelAutomaticRefresh()
  refreshClient.close(); refreshSourcesClient.close()
  globalThis.document?.removeEventListener?.('visibilitychange', visibilityChanged)
  closeHostDialog(false); hostReminders.clear()
  clearDetailReturnFocus()
  cancelRelated(true); relatedClient.close()
  clearCacheWork(); cacheDetailClient.close(); cacheNextClient.close()
  disposed = true; generation++; libraryGeneration++; healthGeneration++; playIntent++; cancelNext(); client.close(); searchProgressClient.close(); stopProgressPolling(); nextClient.close(); stateClient.close(); continueClient.close(); healthClient.close(); stopCleanup()
  void stopRun(activeRun)
})
function clearCacheWork() {
  clearLineRetry()
  lastCacheList.value = null
  cacheDetailClient.cancel(); cacheNextClient.cancel(); cacheDialog.value = false; networkPrompt.value = null
  detailCacheEntries.value = []; detailCached.value = false; cacheItemId.value = ''; networkError.value = ''
}
function loadPage() {
  if (pageView.value === 'cache') {
    handledRoute = routeKey(route.query)
    loadingSources.value = continueLoading.value = libraryLoading.value = false
    if (typeof route.query.cache_item === 'string' && /^itm_[0-9a-f]{32}$/.test(route.query.cache_item)) void openCacheItem({ item_id: route.query.cache_item }, null, { routeSync: true })
  } else { void loadSources(); refreshRecords() }
}
watch(() => route.query, () => { void syncRoute() }, { deep: true })
watch(() => [browseVisible.value, safeMode.value, loadingSources.value, searching.value,
  starting.value, !!playing.value, nextLoading.value, categoriesOpen.value, !!hostDialog.value], () => {
  if (canCheckUpdates()) scheduleAutomaticRefresh()
  else if (!applyingUpdates.value) cancelAutomaticRefresh()
}, { flush: 'post' })
function diagnosisContext() {
  if (!safeMode.value || viewing.mode !== 'normal') return null
  const current = playing.value, source = current?.identity.source_id || detail.value?.source?.id || sourceId.value
  if (!source) return null
  const context = { source_id: source }
  if (!surfaceVisible.value || current) {
    context.item_id = current?.identity.item_id || detail.value?.item?.id
    context.external_id = detail.value?.item?.external_id || lastDetailId.value
    context.line_id = current?.identity.line_id || selectedLine.value?.id
    context.episode_id = current?.identity.episode_id
    context.cache_only = current ? current.local || !!onlinePlayer.value?.cachedPlayback : detailCached.value
    const last = lastPlayerFailure.value
    if (last?.view === generation && last.identity.source_id === source &&
        last.identity.item_id === context.item_id && last.identity.line_id === context.line_id) {
      context.episode_id = last.identity.episode_id
      context.error_code = last.code
      if (last.cached) context.cache_only = true
      if (!current) context.replay = last.replay
    }
  }
  if (current && onlinePlayer.value) context.replay = onlinePlayer.value.retry
  return context
}
useAssistantPage('online', () => {
  if (!safeMode.value || !browseVisible.value || playing.value || starting.value || nextLoading.value
      || hostDialog.value || categoriesOpen.value || networkPrompt.value || cacheDialog.value) return { blocked: true, tips: [] }
  if (loadingSources.value || sourcesError.value) return { tips: [] }
  const tips = []
  if (enabled.value && continueRows.value.some(row => row.available && row.progress && !row.progress.completed)) tips.push({
    id: 'online-continue', text: '上次在线没看完的内容，在「我的记录」的「继续观看」里可以接着看。',
    actionLabel: '查看继续观看', run: () => showRecords('continue'),
  })
  if (enabled.value && sources.value.length > 1) tips.push({
    id: 'online-sources', manualOnly: !searched.value || !!searchError.value || searching.value || !!results.value.length || !committedQuery.value,
    text: '在线搜索只查当前选中的视频源。没找到想看的片，可以换个源再搜。',
    actionLabel: '选择视频源', run: () => sourceSelect.value?.focus(),
  })
  tips.push({
    id: 'online-favorites', manualOnly: true, text: '在线详情里收藏的电影和剧集，可以在本设备的「我的记录」里找到。',
    actionLabel: '查看我的收藏', run: () => showRecords('favorites'),
  })
  return { tips }
}, { getDiagnosis: diagnosisContext })
</script>
