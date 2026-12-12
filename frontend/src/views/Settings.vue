<template>
  <div class="settings-layout" :style="{ '--settings-mobile-header-height': mobileHeaderHeight + 'px' }" :class="{ 'settings-home': active === 'sec-status', 'settings-files': active === 'sec-files' }">
    <header ref="mobileHeader" class="settings-mobile-header">
      <router-link class="settings-back" :to="active === 'sec-status' ? browseReturn : pageTarget(currentPage.parent || 'sec-status')" @click="rememberScroll">
        <AppIcon name="back" :size="20" /><span>{{ active === 'sec-status' ? '返回浏览' : currentPage.parent ? '访问保护' : '设置' }}</span>
      </router-link>
      <div class="settings-mobile-title"><h1 tabindex="-1" ref="mobileTitle">{{ active === 'sec-status' ? '设置' : currentPage.label }}</h1><p v-if="active !== 'sec-status'">{{ settingsScope }}</p></div>
      <HelpLink v-if="active === 'sec-live'" page="user-guide/watch-live" label="直播使用指南" icon="help" aria-label="直播使用指南（在新标签页打开）" />
      <HelpLink v-else page="user-guide/settings" label="帮助" icon="help" aria-label="设置帮助（在新标签页打开）" />
    </header>
    <aside class="side-nav" aria-label="设置导航">
      <h1>设置</h1><router-link class="setup-link" to="/setup">新手配置</router-link>
      <nav class="desktop-categories" aria-label="设置分区">
        <section v-for="(group, i) in navGroups" :key="group.name" :aria-labelledby="'settings-group-' + i">
          <h2 :id="'settings-group-' + i" class="nav-group">{{ group.name }}</h2>
          <button v-for="n in group.pages" :key="n.id" :class="{ on: active === n.id }" :aria-current="active === n.id ? 'page' : undefined"
            @click="go(n.id)"><AppIcon :name="n.icon" :size="18" />{{ n.label }}</button>
        </section>
      </nav>
    </aside>
    <main class="settings-main">
      <header class="settings-heading">
        <div><div class="settings-title-line"><h2>{{ currentPage.label }}</h2><span class="settings-scope">{{ settingsScope }}</span></div><p>{{ currentPage.description }}</p></div>
        <span v-if="busy" class="activity-label" role="status">任务进行中</span>
      </header>
      <p v-if="loadError" class="settings-notice" role="alert">{{ loadError }} <JzButton @click="loadSettings" type="button" icon="refresh">重新加载</JzButton></p>

      <div v-show="active === 'sec-status'" id="sec-status">
        <details class="card-block overview-tasks" :open="!isPhone">
          <summary class="overview-task-summary"><span>需要处理</span><span>{{ !stats || !tvStats ? statsError || tvStatsError ? '加载失败 · 展开重试' : '正在加载…' : todoCount ? `${todoCount} 项待办` : '暂无待办' }}</span><AppIcon name="forward" :size="18" /></summary>
          <div class="section-heading"><div><h3>需要处理</h3><p class="hint">按视频库核对匹配与失效文件。</p></div><JzButton @click="loadStats" type="button" icon="refresh">刷新统计</JzButton></div>
          <div v-for="row in movieTodos" :key="'movie-' + row.library_id" class="overview-task">
            <div><strong>{{ libraryName(row.library_id) }}</strong><span>{{ row.pending }} 项匹配待办 · {{ row.missing_files }} 个失效文件</span></div>
            <router-link :to="{ path: '/settings', query: { sec: row.pending ? 'sec-pending' : 'sec-sync', library: row.library_id } }">处理待办</router-link>
          </div>
          <div v-for="row in tvTodos" :key="'tv-' + row.library_id" class="overview-task">
            <div><strong>{{ libraryName(row.library_id) }}</strong><span>{{ row.pending }} 部剧待处理</span></div>
            <router-link :to="{ path: '/settings', query: { sec: 'sec-pending', library: row.library_id } }">处理剧集待办</router-link>
          </div>
          <p v-if="stats && tvStats && !movieTodos.length && !tvTodos.length" class="overview-clear">当前没有匹配或失效文件待办。</p>
          <p v-else-if="!stats || !tvStats" class="hint" role="status">{{ statsError || tvStatsError || '正在加载待办…' }}</p>
        </details>
        <nav class="settings-directory" aria-label="设置分类">
          <section v-for="(group, index) in directoryGroups" :key="group.name" :aria-labelledby="'settings-directory-' + index">
            <h2 :id="'settings-directory-' + index">{{ group.name }}</h2>
            <router-link v-for="item in group.pages" :key="item.id" :to="pageTarget(item.id)" class="settings-directory-link" @click="rememberScroll">
              <AppIcon :name="item.icon" :size="21" /><span>{{ item.label }}</span><AppIcon name="forward" :size="18" />
            </router-link>
          </section>
          <div class="settings-directory-help"><router-link to="/setup"><AppIcon name="plus" :size="18" />新手配置</router-link><router-link :to="browseReturn">返回浏览</router-link></div>
        </nav>
        <details class="overview-statistics" :open="!isPhone"><summary>媒体库统计</summary>
        <div class="overview-collections">
          <section class="card-block"><h3>电影库概况</h3>
            <div v-if="stats" class="stat-grid">
              <div class="stat"><b>{{ stats.grouped }}</b><span>电影</span></div>
              <div class="stat"><b>{{ stats.versions }}</b><span>文件版本</span></div>
            </div>
            <p v-else class="hint" role="status">{{ statsError || '正在加载统计…' }}</p>
            <p v-if="stats" class="overview-detail">{{ stats.needs_review }} 项匹配待确认 · {{ stats.no_match }} 项未匹配 · {{ stats.missing_files }} 个失效记录</p>
          </section>
          <section class="card-block"><h3>剧集库概况</h3>
            <div v-if="tvStats" class="stat-grid">
              <div class="stat"><b>{{ tvStats.shows }}</b><span>剧集</span></div>
              <div class="stat"><b>{{ tvStats.seasons }}</b><span>季</span></div>
              <div class="stat"><b>{{ tvStats.episodes }}</b><span>分集文件</span></div>
            </div>
            <p v-else class="hint" role="status">{{ tvStatsError || '正在加载统计…' }}</p>
            <p v-if="tvStats" class="overview-detail">{{ tvStats.pending }} 部待处理 · {{ tvStats.episode_review }} 个分集待确认</p>
          </section>
        </div>
        <details v-if="stats || dataUsage" class="settings-details overview-storage"><summary>存储与缓存统计{{ dataUsage?.ok ? ` · ${fmtBytes(dataUsage.total_bytes)} / ${fmtBytes(dataUsage.warning_bytes)}` : '' }}</summary>
          <dl class="info-grid">
            <template v-if="dataUsage?.ok"><dt>数据库（含写入日志）</dt><dd>{{ fmtBytes(dataUsage.categories.database) }}</dd><dt>海报与图片</dt><dd>{{ fmtBytes(dataUsage.categories.posters) }}</dd><dt>进度缩略图</dt><dd>{{ fmtBytes(dataUsage.categories.previews) }}</dd><dt>播放缓存</dt><dd>{{ fmtBytes(dataUsage.categories.transcode) }}</dd><dt>其他应用数据</dt><dd>{{ fmtBytes(dataUsage.categories.other) }}</dd></template>
            <template v-if="stats"><dt>资料缓存</dt><dd>{{ stats.tmdb_cache }} 条（计入数据库）</dd><dt>人物</dt><dd>{{ stats.persons }} 位</dd></template>
          </dl>
          <p v-if="dataUsageError || (dataUsage && !dataUsage.ok)" class="hint" role="status">{{ dataUsageError || dataUsage.error }}</p>
          <p v-if="dataUsage?.over_limit" class="warn-text">已达到 {{ fmtBytes(dataUsage.warning_bytes) }} 总预算，请到“系统维护”重新分配容量或清理缓存。</p>
          <JzButton @click="go('sec-index')" type="button">打开系统维护</JzButton>
        </details>
        </details>
        <div class="settings-shortcuts">
          <button @click="go('sec-libraries')"><b><AppIcon name="library" />媒体库连接</b><span>添加存储位置或检查连接</span></button>
          <button @click="go('sec-libtools')"><b><AppIcon name="organize" />扫描与整理</b><span>导入新文件，核对匹配，整理目录</span></button>
        </div>
      </div>

      <div v-if="visited.has('sec-libraries')" v-show="active === 'sec-libraries'">
        <LibrariesPanel ref="librariesRef" @changed="onLibrariesChanged" />
      </div>

      <div v-if="visited.has('sec-online')" v-show="active === 'sec-online'" id="sec-online" :inert="assistantSourceSaving"><OnlineSourcesPanel ref="onlinePanel" /></div>
      <div v-if="active === 'sec-live'" id="sec-live"><LiveSourcesPanel /></div>

      <div v-if="visited.has('sec-tmdb')" v-show="active === 'sec-tmdb'" id="sec-tmdb">
        <TmdbSettingsPanel :settings="s" @saved="s = $event" />
        <details class="settings-details provider-status"><summary>来源运行状态 <span v-if="unavailableProviders" class="warn-text">{{ unavailableProviders }} 个暂不可用</span></summary>
        <section class="card-block">
          <div class="section-heading"><h3>来源运行状态</h3><JzButton @click="loadProviders" type="button" icon="refresh">刷新状态</JzButton></div>
          <p class="hint">各视频库共享连接状态。暂不可用的来源会自动重试。</p>
          <p v-if="unavailableProviders" class="warn-text">{{ unavailableProviders }} 个来源暂不可用</p>
          <div class="provider-row" v-for="p in providers" :key="p.name">
            <span class="p-name">{{ p.label }}</span><span :class="{ 'warn-text': !p.available }">{{ providerStateText(p) }}</span>
            <JzButton v-if="!p.available" @click="resetProvider(p.name)" :disabled="!!busy" type="button" icon="refresh">立即允许重试</JzButton>
            <details v-if="p.last_error" class="provider-error"><summary>错误详情</summary><p>{{ p.last_error }}</p></details>
          </div>
          <p v-if="providerMsg" class="feedback" role="status">{{ providerMsg }}</p>
          <details class="settings-details"><summary>自动重试机制</summary><p class="hint">连续失败 {{ providerInfo?.fail_threshold ?? 3 }} 次后暂停使用，约 {{ Math.round((providerInfo?.cooldown_sec ?? 600) / 60) }} 分钟后重试。</p></details>
          <div class="bar"><JzButton @click="go('sec-matching')" type="button" icon="match">设置视频库匹配规则</JzButton></div>
        </section></details>
        <router-link class="settings-task-link" :to="pageTarget('sec-maintenance')"><span>剧集播出资料与儿童筛选维护</span><AppIcon name="forward" :size="18" /></router-link>
      </div>

      <div v-show="active === 'sec-matching'" id="sec-matching">
        <section class="card-block">
          <h3>来源与优先级</h3>
          <p class="hint">依次尝试已启用的来源，找到候选后停止。规则保存后仅对选中的视频库生效。</p>
          <div v-if="libList.length" class="settings-form">
            <label for="source-library">视频库</label>
            <select id="source-library" v-model.number="chainLibId"><option v-for="l in libList" :key="l.id" :value="l.id">{{ l.media_name ? l.media_name + ' · ' : '' }}{{ l.name }} · {{ l.kind === 'tv' ? '剧集' : '电影' }}</option></select>
            <div class="source-options"><label v-for="name in CHAIN_PROVIDERS" :key="name"><input type="checkbox" :checked="chainSel.includes(name)" @change="toggleChain(name, $event.target.checked)" />{{ CHAIN_LABELS[name] }}</label></div>
            <ol class="source-order" aria-label="已启用来源的匹配顺序">
              <li v-for="(name, index) in chainSel" :key="name">
                <span>{{ index + 1 }}. {{ CHAIN_LABELS[name] }}</span>
                <div><JzButton :disabled="index === 0" :aria-label="'上移 ' + CHAIN_LABELS[name]" @click="moveChain(index, -1)" type="button" icon="arrow-up">上移</JzButton><JzButton :disabled="index === chainSel.length - 1" :aria-label="'下移 ' + CHAIN_LABELS[name]" @click="moveChain(index, 1)" type="button" icon="arrow-down">下移</JzButton></div>
              </li>
            </ol>
            <p class="hint">{{ chainSel.length ? chainOrderText : '至少选择一个来源。' }}</p>
            <p v-if="chainDraftCount" class="hint" role="status">{{ chainDraftCount }} 个视频库有未保存修改。切换视频库保留草稿；离开此分区前会提示处理未保存修改。</p>
            <SettingsFormActions :dirty="chainDirty" :busy="savingChain" label="匹配规则操作"><JzButton class="primary" @click="saveChain" :disabled="savingChain || chainLibId == null || !chainSel.length" type="button" variant="primary" icon="match">{{ savingChain ? '保存中…' : '保存匹配规则' }}</JzButton><JzButton @click="chainSel = [...DEFAULT_CHAIN]" type="button" icon="undo">恢复默认选择</JzButton><JzButton v-if="chainDirty" @click="discardChain" type="button" icon="edit">放弃本库修改</JzButton></SettingsFormActions>
            <p v-if="chainMsg" class="feedback" role="status">{{ chainMsg }}</p>
          </div>
          <p v-else class="hint">添加视频库后即可设置匹配来源。<JzButton @click="go('sec-libraries')" type="button" icon="plus">添加媒体库</JzButton></p>
        </section>
        <details v-if="chainLibrary" class="settings-details matching-test"><summary>测试当前视频库匹配</summary><section class="card-block">
          <p class="hint">{{ libraryName(chainLibId) }} · {{ chainLibrary.kind === 'tv' ? '剧集' : '电影' }}。使用本库已保存的来源顺序查找候选，不会修改媒体资料。</p>
          <form class="settings-form" @submit.prevent="testChain">
            <label for="matching-query">{{ chainLibrary.kind === 'tv' ? '剧集名称' : '电影名称' }}</label>
            <input id="matching-query" v-model="chainQuery" :placeholder="chainLibrary.kind === 'tv' ? '例如：三体' : '例如：阿凡达'" />
            <p v-if="chainDirty" class="hint">本库规则有修改，请保存后再测试。</p>
            <div class="bar"><JzButton :disabled="chainDirty || savingChain || testingChain || !chainQuery.trim()" type="submit" icon="search">{{ testingChain ? '查找中…' : '测试已保存规则' }}</JzButton><JzButton type="button" @click="go('sec-tmdb')">查看来源状态</JzButton></div>
          </form>
          <p v-if="chainTestMsg" class="feedback" role="status">{{ chainTestMsg }}</p>
          <ul v-if="chainTestResult?.items?.length" class="matching-results"><li v-for="(item, index) in chainTestResult.items.slice(0, 5)" :key="index">{{ item.title || item.name }} <span class="hint">{{ item.year || item.release_date?.slice(0, 4) }} · {{ CHAIN_LABELS[item.source] || item.source || '未标注来源' }}</span></li></ul>
        </section></details>
      </div>

      <div v-if="visited.has('sec-ai')" v-show="active === 'sec-ai'" id="sec-ai"><AiSettingsPanel :open-service-request="openServiceRequest" @saved="assistantSettingsVersion++" /></div>

      <section v-show="active === 'sec-offline'" id="sec-offline" class="card-block">
        <h3>IMDb 离线数据</h3>
        <p class="hint">用于离线查找标题、年份与 IMDb 编号。先将 title.basics.tsv 或 .gz 文件放到服务器可读目录；容器部署时填写容器内的挂载路径。</p>
        <label class="field-label" for="imdb-path">服务器文件路径</label><input id="imdb-path" v-model="imdbPath" class="wide-input" placeholder="留空使用服务器预设路径" />
        <div class="bar">
          <JzButton @click="doImportImdb" :disabled="!!busy || imdbChecking" type="button">导入离线数据</JzButton>
          <JzButton v-if="imdbJobId" @click="cancelImportImdb" :loading="imdbCancelSending" :disabled="imdbCancelAccepted" type="button">取消导入</JzButton>
        </div>
        <p v-if="imdbMsg" class="feedback" role="status">{{ imdbMsg }}</p>
        <p v-if="imdbCancelError" class="feedback" role="alert">{{ imdbCancelError }}</p>
        <p class="hint">导入后，在“匹配规则”中启用“本地索引”，即可用于该视频库的资料查找。</p>
      </section>

      <section v-if="visited.has('sec-auth')" v-show="active === 'sec-auth'" id="sec-auth" class="card-block">
        <ProtectionSettings />
        <router-link class="settings-task-link" :to="pageTarget('sec-token')"><span><strong>访问令牌</strong><small>{{ s?.jzmedia_token_masked ? '已启用写操作保护' : '为播放与修改操作设置令牌' }}</small></span><AppIcon name="forward" :size="18" /></router-link>
        <router-link class="settings-task-link" :to="pageTarget('sec-maintenance')"><span>补全儿童筛选资料</span><AppIcon name="forward" :size="18" /></router-link>
      </section>
      <section v-if="visited.has('sec-token')" v-show="active === 'sec-token'" id="sec-token" class="card-block">
        <div class="section-heading"><h3>写操作保护</h3><span class="status-label">{{ s?.jzmedia_token_masked ? '已启用' : '未启用' }}</span></div>
        <p class="hint">作用于整个服务。启用后，修改内容、启动网页播放和保存进度需要令牌。观看模式的内容保护独立生效，隐私内容需要保护密码解锁。</p>
        <p v-if="s?.jzmedia_token_source === 'env'" class="hint">当前令牌由服务器配置提供。如需关闭保护，请在服务器移除 JZMEDIA_TOKEN；在此可保存新令牌替换。</p>
        <form class="settings-form" @submit.prevent="saveAuth()">
          <label for="access-token">{{ s?.jzmedia_token_masked ? '更换访问令牌' : '设置访问令牌' }}</label>
          <input id="access-token" :disabled="busy === 'auth'" v-model="authForm.token" type="password" minlength="8" pattern="[ -~]{8,}" required placeholder="至少 8 位英文、数字或半角符号" title="请使用至少 8 位英文字母、数字或半角符号" autocomplete="new-password" />
          <SettingsFormActions :dirty="!!authForm.token" :busy="busy === 'auth'" label="访问令牌操作"><JzButton class="primary" type="submit" :disabled="!!busy || !s" variant="primary">{{ busy === 'auth' ? '保存中…' : '保存并启用保护' }}</JzButton><JzButton v-if="s?.jzmedia_token_source === 'db'" type="button" @click="armDisableAuth = true" :disabled="!!busy" icon="delete">移除已保存令牌…</JzButton><JzButton v-if="authForm.token" :disabled="!!busy" @click="authForm.token = ''; authMsg = ''">放弃修改</JzButton></SettingsFormActions>
        </form>
        <JzDialog v-if="armDisableAuth && active === 'sec-token'" title="移除访问令牌" size="small" :busy="busy === 'auth'" @close="armDisableAuth = false"><p>将移除此处保存的令牌。若服务器仍配置了令牌，将恢复使用；否则关闭保护，任何能访问服务的人都可以修改内容。</p><template #footer><JzButton @click="armDisableAuth = false" :disabled="!!busy">取消</JzButton><JzButton @click="saveAuth(true)" :loading="busy === 'auth'" variant="danger">确认移除令牌</JzButton></template></JzDialog>
        <p v-if="authMsg" class="feedback" role="status">{{ authMsg }}</p>
        <details class="settings-details"><summary>其他浏览器如何使用</summary><p class="hint">其他浏览器首次播放或修改内容时会要求输入令牌，并在该浏览器中记住。此处保存新令牌后，当前浏览器会自动更新。</p></details>
      </section>

      <section v-show="active === 'sec-display'" id="sec-display" class="card-block">
        <h3>显示偏好</h3>
        <div class="slider-row"><label for="font-size">字体大小 <b>{{ prefs.fontSize }} px</b></label><input id="font-size" type="range" :min="DISPLAY_FIELDS.fontSize.min" :max="DISPLAY_FIELDS.fontSize.max" :step="DISPLAY_FIELDS.fontSize.step" v-model.number="prefs.fontSize" @input="saveDisplay" /></div>
        <div class="slider-row"><label for="poster-size">海报大小 <b>{{ prefs.posterMin }} px</b></label><input id="poster-size" type="range" :min="DISPLAY_FIELDS.posterMin.min" :max="DISPLAY_FIELDS.posterMin.max" :step="DISPLAY_FIELDS.posterMin.step" v-model.number="prefs.posterMin" @input="saveDisplay" /><span class="hint">越小，每行显示越多</span></div>
        <div class="settings-form"><label for="tv-updates-preference">剧集更新推荐</label><select id="tv-updates-preference" v-model="prefs.tvUpdates" @change="saveDisplay"><option value="weekly">每周提醒一次</option><option value="off">关闭推荐</option></select><p class="hint">仅影响当前浏览器。剧集海报页推荐已播但尚未收藏的新集；关闭后仍可在详情页查看播出资料。</p></div>
        <div class="bar"><JzButton @click="resetDisplay" type="button" icon="undo">恢复默认显示</JzButton><span v-if="displayMsg" role="status">{{ displayMsg }}</span></div>
      </section>

      <div v-show="active === 'sec-index'" id="sec-index">
        <StorageUsagePanel />
        <router-link class="settings-task-link" :to="pageTarget('sec-maintenance')"><span>资料补全与搜索索引维护</span><AppIcon name="forward" :size="18" /></router-link>
      </div>
      <div v-if="visited.has('sec-maintenance')" v-show="active === 'sec-maintenance'" id="sec-maintenance">
        <details class="settings-details maintenance-task" open><summary>剧集播出资料</summary><TvAiringMaintenance :active="active === 'sec-maintenance'" /></details>
        <details class="settings-details maintenance-task"><summary>儿童筛选资料</summary><ChildrenMetadataRefresh :active="active === 'sec-maintenance'" :libs="libList" :libraries-ready="ready" :libraries-error="librariesError" @retry-libraries="loadLibraries(true)" /></details>
        <section class="card-block maintenance-action"><div><h3>搜索索引</h3><p class="hint">搜索结果缺失或与资料不一致时，重建全部媒体库的索引。</p></div><div class="bar"><JzButton @click="doRebuildFts" :disabled="!!busy" type="button" icon="search">{{ busy === 'fts' ? '重建中…' : '重建搜索索引' }}</JzButton></div><p v-if="ftsMsg" class="feedback" role="status">{{ ftsMsg }}</p></section>
      </div>

      <div v-if="visited.has('sec-libtools') || visited.has('sec-files')" v-show="active === 'sec-libtools' || active === 'sec-files'">
        <LibraryToolsPanel ref="toolsRef" :libs="libList" :current-media-id="currentId" :libraries-ready="ready" :libraries-error="librariesError"
          :active="active === 'sec-libtools' || active === 'sec-files'" @changed="onToolsChanged" @add-library="go('sec-libraries')" @retry-libraries="loadLibraries(true)" />
      </div>
    </main>
    <SettingsLeaveDialog v-if="draftGuard.pending.value" :busy="draftGuard.dialogBusy.value" :items="draftGuard.dialogItems.value"
      @stay="draftGuard.stay" @discard="draftGuard.discardAndLeave" />
  </div>
</template>
<script setup>
import AppIcon from '../components/AppIcon.vue'
import JzButton from '../components/JzButton.vue'
import JzDialog from '../components/JzDialog.vue'
import HelpLink from '../components/HelpLink.vue'
import SettingsFormActions from '../components/SettingsFormActions.vue'
import SettingsLeaveDialog from '../components/SettingsLeaveDialog.vue'
import { useSettingsAssistantHost } from '../settingsAssistantHost.js'
import ProtectionSettings from '../components/ProtectionSettings.vue'
import ChildrenMetadataRefresh from '../components/ChildrenMetadataRefresh.vue'
import { SETTINGS_DRAFTS, createSettingsDraftGuard } from '../settingsDrafts.js'

import { ref, computed, watch, nextTick, onMounted, onUnmounted, provide } from 'vue'
import { useRoute, useRouter, onBeforeRouteLeave, onBeforeRouteUpdate } from 'vue-router'
import TmdbSettingsPanel from '../components/TmdbSettingsPanel.vue'
import TvAiringMaintenance from '../components/TvAiringMaintenance.vue'
import AiSettingsPanel from '../components/AiSettingsPanel.vue'
import LibrariesPanel from '../components/LibrariesPanel.vue'
import OnlineSourcesPanel from '../components/OnlineSourcesPanel.vue'
import LiveSourcesPanel from '../components/LiveSourcesPanel.vue'
import LibraryToolsPanel from '../components/LibraryToolsPanel.vue'
import { fmtBytes } from '../format.js'
import { api, setToken } from '../api.js'
import { currentMediaId, listLibs, loadLibs } from '../libraries.js'
import { DISPLAY_FIELDS, loadPrefs, savePrefs, PREF_DEFAULTS } from '../prefs.js'

import StorageUsagePanel from '../components/StorageUsagePanel.vue'
import { SETTINGS_PAGES, SETTINGS_TASK_PAGES, settingsTarget, settingsBrowseTarget } from '../settingsNavigation.js'
import { CHAIN_PROVIDERS, CHAIN_LABELS, DEFAULT_CHAIN, useMatchingSettings } from '../useMatchingSettings.js'
import '../styles/settings.css'

const route = useRoute()
const router = useRouter()
const openServiceRequest = ref(0), assistantSettingsVersion = ref(0)
async function configureAssistant() {
  if (active.value !== 'sec-ai') {
    const failure = await router.push(pageTarget('sec-ai'))
    if (failure || disposed) return false
  }
  openServiceRequest.value++
  return true
}
const draftGuard = createSettingsDraftGuard()
provide(SETTINGS_DRAFTS, draftGuard)
onBeforeRouteLeave(to => draftGuard.requestLeave(to))
onBeforeRouteUpdate((to, from) => settingsTarget(to.query).page === settingsTarget(from.query).page
  ? true : draftGuard.requestLeave(to, settingsTarget(from.query).page))
const removeAfterEach = router.afterEach((to, _from, failure) => draftGuard.finishNavigation(to, failure))

const s = ref(null)
const stats = ref(null)
const dataUsage = ref(null)
const dataUsageError = ref('')
const tvStats = ref(null)
const tvStatsError = ref('')
const movieTodos = computed(() => (stats.value?.by_library || []).filter(row => row.pending || row.missing_files))
const tvTodos = computed(() => (tvStats.value?.by_library || []).filter(row => row.pending))
const otherBusy = ref(null) // auth|fts|providers
const busy = computed(() => otherBusy.value || (imdbStarting.value || imdbJobId.value ? 'imdb' : null))

const authForm = ref({ token: '' })
const authMsg = ref('')
const armDisableAuth = ref(false)
async function saveAuth(disable = false) {
  if (busy.value || (!disable && authForm.value.token.trim().length < 8)) return
  if (!disable && !/^[\x20-\x7e]{8,}$/.test(authForm.value.token.trim())) {
    authMsg.value = '请使用至少 8 位英文字母、数字或半角符号'
    return
  }
  otherBusy.value = 'auth'
  authMsg.value = ''
  try {
    const v = disable ? '' : authForm.value.token.trim()
    const d = await api('/api/settings', { method: 'PUT', body: JSON.stringify({ jzmedia_token: v }) })
    s.value = d
    setToken(v)            // 本浏览器后续写操作直接带令牌
    authForm.value.token = ''
    armDisableAuth.value = false
    authMsg.value = v ? '已启用保护，当前浏览器已记住令牌'
      : d.jzmedia_token_masked ? '已恢复服务器令牌，下次修改时需要重新输入' : '已关闭写操作保护'
  } catch (e) {
    authMsg.value = '保存失败：' + e.message
  } finally {
    otherBusy.value = null
  }
}

const ftsMsg = ref('')
async function doRebuildFts() {
  otherBusy.value = 'fts'
  ftsMsg.value = ''
  try {
    const d = await api('/api/jobs/rebuild-fts', { method: 'POST' })
    ftsMsg.value = `索引已重建（${d.rows} 行）`
  } catch (e) {
    ftsMsg.value = '重建失败：' + e.message
  } finally {
    otherBusy.value = null
  }
}

const prefs = ref(loadPrefs())
const displayMsg = ref('')
function saveDisplay() {
  savePrefs({ ...prefs.value })
  displayMsg.value = '已保存到当前浏览器'
}
function resetDisplay() {
  prefs.value = { ...PREF_DEFAULTS }
  savePrefs({ ...prefs.value })
  displayMsg.value = '已恢复默认显示'
}

// 元数据降级链状态（E 阶段补全）：provider 冷却/最近错误 + 重置
const providerInfo = ref(null)
const providerMsg = ref('')
const unavailableProviders = computed(() => providers.value.filter(p => !p.available).length)
const providers = computed(() => providerInfo.value?.providers || [])
async function loadProviders() {
  try { providerInfo.value = await api('/api/metadata/providers') } catch (e) { providerMsg.value = '状态加载失败：' + e.message }
}
function providerStateText(p) {
  if (!p.available) {
    const s = p.cooldown_remaining || 0
    return s >= 60 ? `冷却中 · 约 ${Math.ceil(s / 60)} 分钟后重试` : `冷却中 · ${s}s 后重试`
  }
  if (p.fails) return `连续失败 ${p.fails} 次`
  if (p.last_ok_at) return '正常'
  return '未使用'
}
async function resetProvider(name) {
  otherBusy.value = 'providers'
  providerMsg.value = ''
  try {
    providerInfo.value = await api('/api/metadata/providers/reset', {
      method: 'POST', body: JSON.stringify({ name }) })
  } catch (e) { providerMsg.value = '操作失败：' + e.message }
  finally { otherBusy.value = null }
}

const imdbJobsPath = '/api/jobs/import-imdb'
const imdbPath = ref('')
const imdbMsg = ref('')
const imdbJobId = ref('')
const imdbChecking = ref(false)
const imdbStarting = ref(false)
const imdbCancelSending = ref(false)
const imdbCancelAccepted = ref(false)
const imdbCancelError = ref('')
const imdbRequests = new AbortController()
let imdbTimer = null

function applyImdbStatus(job) {
  const count = job.done ?? job.total ?? 0
  if (job.state === 'running' || job.state === 'cancelling') {
    imdbJobId.value = job.job_id
    if (job.state === 'cancelling') {
      imdbCancelAccepted.value = true
      imdbCancelError.value = ''
    }
    imdbMsg.value = imdbCancelAccepted.value ? '正在取消导入，等待任务停止…' : `导入中… 已处理 ${count} 条`
    return
  }
  const wasTracked = !!imdbJobId.value
  imdbJobId.value = ''
  imdbCancelAccepted.value = false
  imdbCancelSending.value = false
  imdbCancelError.value = ''
  if (job.state === 'done') imdbMsg.value = `导入完成：${count} 条`
  else if (job.state === 'cancelled') imdbMsg.value = `导入已取消，已写入的 ${count} 条保留`
  else if (job.state === 'failed') imdbMsg.value = '导入失败：' + (job.error || '未知错误')
  else imdbMsg.value = wasTracked ? '导入任务已不可查询，请核对已导入的数据' : ''
}

function scheduleImdbPoll(jid) {
  imdbTimer = setTimeout(() => pollImportImdb(jid), 1500)
}

async function pollImportImdb(jid) {
  try {
    const job = await api(`${imdbJobsPath}/${encodeURIComponent(jid)}`, { signal: imdbRequests.signal, cache: 'no-store' })
    if (!disposed && imdbJobId.value === jid && job.job_id === jid) applyImdbStatus(job)
  } catch (e) {
    if (!disposed && imdbJobId.value === jid) imdbMsg.value = '暂时无法读取导入进度，正在重试：' + e.message
  }
  if (!disposed && imdbJobId.value === jid) scheduleImdbPoll(jid)
}

async function recoverImportImdb() {
  if (imdbChecking.value || imdbStarting.value || imdbJobId.value) return
  imdbChecking.value = true
  try {
    const job = await api(imdbJobsPath, { signal: imdbRequests.signal, cache: 'no-store' })
    if (disposed) return
    applyImdbStatus(job)
    if (imdbJobId.value) scheduleImdbPoll(imdbJobId.value)
  } catch (e) {
    if (!disposed) imdbMsg.value = '无法读取导入任务：' + e.message
  } finally { imdbChecking.value = false }
}

async function doImportImdb() {
  if (busy.value || imdbChecking.value) return
  imdbStarting.value = true
  imdbCancelError.value = ''
  imdbMsg.value = '启动导入…'
  try {
    const { job_id: jid, resumed } = await api(imdbJobsPath, {
      method: 'POST', mayContinue: true,
      body: JSON.stringify({ path: imdbPath.value.trim() || null }),
    })
    if (disposed) return
    if (!jid) throw new Error('服务器未返回导入任务编号')
    imdbJobId.value = jid
    imdbMsg.value = resumed ? '正在读取已有导入任务…' : '导入中…'
    pollImportImdb(jid)
  } catch (e) {
    if (!disposed) imdbMsg.value = '无法确认导入是否启动：' + e.message
  } finally { imdbStarting.value = false }
}

async function cancelImportImdb() {
  const jid = imdbJobId.value
  if (!jid || imdbCancelSending.value || imdbCancelAccepted.value) return
  imdbCancelSending.value = true
  imdbCancelError.value = ''
  try {
    const job = await api(`${imdbJobsPath}/${encodeURIComponent(jid)}/cancel`, { method: 'POST' })
    if (disposed || imdbJobId.value !== jid) return
    if (job.job_id !== jid) throw new Error('服务器返回的导入任务编号不一致')
    imdbCancelAccepted.value = job.state === 'cancelling' || job.state === 'cancelled'
    imdbMsg.value = imdbCancelAccepted.value ? '正在取消导入，等待任务停止…' : '正在核对导入结果…'
  } catch (e) {
    if (!disposed && imdbJobId.value === jid && !imdbCancelAccepted.value) imdbCancelError.value = '取消请求失败，可重试：' + e.message
  } finally {
    if (imdbJobId.value === jid) imdbCancelSending.value = false
  }
}

const statsError = ref('')
function libraryName(id) {
  const lib = libList.value.find(l => Number(l.id) === Number(id))
  return lib ? `${lib.media_name ? lib.media_name + ' / ' : ''}${lib.name}` : `视频库 ${id}`
}
async function loadStats() {
  statsError.value = ''
  tvStatsError.value = ''
  await Promise.all([
    api('/api/jobs/stats').then(d => { stats.value = d }).catch(e => { statsError.value = '统计加载失败：' + e.message }),
    api('/api/tv/stats').then(d => { tvStats.value = d }).catch(e => { tvStatsError.value = '统计加载失败：' + e.message }),
    loadDataUsage(),
  ])
}
async function loadDataUsage() {
  dataUsageError.value = ''
  try { dataUsage.value = await api('/api/data-usage') }
  catch (e) { dataUsageError.value = '空间统计失败：' + e.message }
}

// 媒体库工具（按视频库标签页）：库列表来自全局状态，库变动后同步
const toolsRef = ref(null)
const libList = ref(listLibs())
const currentId = ref(currentMediaId())
const {
  libraryId: chainLibId, library: chainLibrary, selection: chainSel,
  dirty: chainDirty, dirtyLibraries: chainDirtyLibraries, discardAll: discardAllChains, draftCount: chainDraftCount, message: chainMsg, orderText: chainOrderText,
  saving: savingChain, testing: testingChain, query: chainQuery,
  testMessage: chainTestMsg, testResult: chainTestResult,
  toggle: toggleChain, move: moveChain, discard: discardChain, save: saveChain, testSearch: testChain, reflectSavedRules,
} = useMatchingSettings(libList, api, async () => { await loadLibs(api); syncLibs() })
function syncLibs() {
  libList.value = listLibs()
  currentId.value = currentMediaId()
}
async function refreshAssistantLibraries() {
  await loadLibs(api, { force: true })
  syncLibs()
}
async function onLibrariesChanged() {
  syncLibs()
  await loadStats()
}
async function onLibrariesLoaded() {
  syncLibs()
  const firstLoad = !ready.value
  ready.value = true
  librariesError.value = ''
  await Promise.all([loadStats(), firstLoad ? activate(route.query) : Promise.resolve()])
}
async function onToolsChanged() {
  await loadStats()
}

const librariesRef = ref(null)

// Panels stay mounted after first use so switching pages retains forms and job progress.
const navs = [...SETTINGS_PAGES, ...SETTINGS_TASK_PAGES]
const navGroups = [...new Set(SETTINGS_PAGES.map(n => n.group))].map(name => ({ name, pages: SETTINGS_PAGES.filter(n => n.group === name) }))
const directoryGroups = navGroups.map(group => ({ ...group, pages: group.pages.filter(page => page.id !== 'sec-status') }))
const isPhone = ref(false)
const mobileTitle = ref(null), mobileHeader = ref(null), mobileHeaderHeight = ref(0)
let headerObserver
function measureHeader() { mobileHeaderHeight.value = mobileHeader.value?.getBoundingClientRect?.().height || 0 }
let phoneQuery
const syncPhone = () => { isPhone.value = !!phoneQuery?.matches }
const browseReturn = settingsBrowseTarget(typeof window === 'undefined' ? null : window.history?.state?.back, route.query.media)
const pageScroll = new Map()
function rememberScroll() { if (typeof window !== 'undefined') pageScroll.set(active.value, window.scrollY) }
function pageTarget(id) {
  const query = { ...route.query, sec: id }
  for (const key of ['ids', 'library', 'media', 'files_from', 'files_return', 'files_path']) delete query[key]
  return { path: '/settings', query }
}
const todoCount = computed(() => movieTodos.value.reduce((n, row) => n + Number(row.pending || 0) + Number(row.missing_files || 0), 0) + tvTodos.value.reduce((n, row) => n + Number(row.pending || 0), 0))
const active = ref(settingsTarget(route.query).page)
const currentPage = computed(() => navs.find(n => n.id === active.value) || navs[0])
const assistantContext = computed(() => JSON.stringify([active.value, currentId.value, route.query.library,
  active.value === 'sec-matching' ? chainLibId.value : null]))
const settingsScope = computed(() => {
  if (active.value === 'sec-display') return '当前浏览器 · 自动保存'
  if (active.value === 'sec-auth') return '全部媒体库'
  if (active.value === 'sec-online') return '此服务的在线点播'
  if (active.value === 'sec-live') return '此服务的全部设备'
  if (['sec-libtools', 'sec-files', 'sec-matching'].includes(active.value)) return '选中的视频库'
  if (active.value === 'sec-status') return '全部媒体库'
  return '此服务的全部媒体库'
})
draftGuard.register({
  section: 'sec-token', label: '访问令牌', dirty: () => !!authForm.value.token,
  busy: () => busy.value === 'auth',
  discard: () => { authForm.value.token = ''; armDisableAuth.value = false; authMsg.value = '' },
})
draftGuard.register({
  section: 'sec-matching', label: '视频库匹配规则', dirty: () => chainDraftCount.value > 0,
  busy: () => savingChain.value, discard: discardAllChains,
  items: () => chainDirtyLibraries.value.length ? chainDirtyLibraries.value.map(lib => ({
    label: '匹配规则 · ' + libraryName(lib.id),
    edit: () => { chainLibId.value = lib.id; document.getElementById('source-library')?.focus() },
  })) : [{ label: '视频库匹配规则正在保存' }],
})
const visited = ref(new Set([active.value]))
const ready = ref(false)
const librariesError = ref('')
const loadError = ref('')
let navigationGeneration = 0
let disposed = false
const onlinePanel = ref(null), assistantSourceSaving = ref(false)
const assistantSources = {
  get blocked() { return onlinePanel.value?.assistantBlockReason || '' },
  setBusy(value) { assistantSourceSaving.value = value },
  saved(source) { onlinePanel.value?.assistantSourceSaved(source) },
}
useSettingsAssistantHost({
  get dialogProps() {
    return {
      section: active.value,
      onlineSources: assistantSources,
      diagnosisContext: active.value === 'sec-online' && onlinePanel.value?.assistantSourceId ? { source_id: onlinePanel.value.assistantSourceId } : null,
      contextKey: assistantContext.value,
      settingsVersion: assistantSettingsVersion.value,
      libraries: libList.value,
      librariesReady: ready.value,
      librariesError: librariesError.value,
      refreshLibraries: refreshAssistantLibraries,
      dirtyLibraries: chainDirtyLibraries.value,
      rulesBusy: savingChain.value,
    }
  },
  configure: configureAssistant,
  rulesSaved: reflectSavedRules,
  displaySaved: updated => { prefs.value = updated },
})
async function activate(query) {
  const generation = ++navigationGeneration
  const target = settingsTarget(query)
  const changed = active.value !== target.page
  if (changed) rememberScroll()
  active.value = target.page
  visited.value.add(target.page)
  await nextTick()
  if (generation !== navigationGeneration) return
  if (changed && isPhone.value) {
    window.scrollTo({ top: pageScroll.get(target.page) || 0 })
    mobileTitle.value?.focus({ preventScroll: true })
  }
  if (target.page === 'sec-libraries') librariesRef.value?.ensure()
  if ((target.page === 'sec-libtools' || target.page === 'sec-files') && ready.value) {
    await toolsRef.value?.focus(target)
  }
  if (target.page === 'sec-matching' && target.library && libList.value.some(lib => lib.id === target.library)) {
    chainLibId.value = target.library
  }
}
async function go(id) {
  rememberScroll()
  const failure = await router.push(pageTarget(id))
  if (!failure && !isPhone.value) window.scrollTo({ top: 0 })
}
watch(() => route.query, activate)
watch(active, page => { if (page === 'sec-offline') recoverImportImdb() })

async function loadSettings() {
  loadError.value = ''
  try {
    s.value = await api('/api/settings')
  } catch (e) { loadError.value = '设置加载失败：' + e.message }
}
async function loadLibraries(force = false) {
  librariesError.value = ''
  try {
    await loadLibs(api, { force })
    if (disposed) return
    syncLibs()
    if (!ready.value) {
      ready.value = true
      await activate(route.query)
    }
  } catch (e) {
    if (!disposed) librariesError.value = e.message
  }
}
onMounted(async () => {
  phoneQuery = window.matchMedia?.('(max-width: 700px)')
  syncPhone()
  phoneQuery?.addEventListener('change', syncPhone)
  await nextTick()
  measureHeader()
  if (window.ResizeObserver && mobileHeader.value) { headerObserver = new window.ResizeObserver(measureHeader); headerObserver.observe(mobileHeader.value) }
  window.addEventListener('jzmedia:data-usage-changed', loadDataUsage)
  window.addEventListener('jzmedia:libraries-changed', onLibrariesLoaded)
  window.addEventListener('beforeunload', draftGuard.beforeUnload)
  if (active.value === 'sec-offline') recoverImportImdb()
  await Promise.all([
    loadSettings(),
    loadLibraries(),
    loadStats(), loadProviders(),
  ])
})
onUnmounted(() => {
  phoneQuery?.removeEventListener('change', syncPhone)
  headerObserver?.disconnect()
  window.removeEventListener('jzmedia:data-usage-changed', loadDataUsage)
  disposed = true
  removeAfterEach()
  draftGuard.dispose()
  window.removeEventListener('beforeunload', draftGuard.beforeUnload)
  navigationGeneration++
  clearTimeout(imdbTimer)
  imdbRequests.abort()
  window.removeEventListener('jzmedia:libraries-changed', onLibrariesLoaded)
})
</script>
