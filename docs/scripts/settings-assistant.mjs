import { readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { SETTINGS_PAGES, SETTINGS_TASK_PAGES } from '../../frontend/src/settingsNavigation.js'
import { docsRoot, isPublicPage } from '../.vitepress/public-pages.mjs'
import { attr, elements, textContent } from './html.mjs'
import { defaultDist } from './server.mjs'

// IDs are the assistant's vocabulary. Each excerpt comes from the body of
// the linked heading in this version of the published user guide.
const topics = [
  ['overview', 'sec-status', 'settings', '设置页的范围', '查看设置概览', '概览 待办 分类 范围 新手'],
  ['assistant', 'sec-status', 'settings', '问设置助手', '使用设置助手', '设置助手 小放映机 悬浮助手 拖动助手 如何提问 教程链接 确认应用 对话'],
  ['assistant-tips', 'sec-status', 'settings', '浏览时使用小映', '浏览时提问和调整提示', '问小映 频道提问 继续追问 新对话 清空聊天 重新提问 播放器 日常提示 主动提示 只在点开时提示 待机动作 待机动画 招手 皱眉 瞌睡 减少动态效果'],
  ['libraries', 'sec-libraries', 'libraries', '创建本地媒体库', '添加本地媒体库', '添加媒体库 本地路径 容器 挂载目录 视频库 子目录'],
  ['smb', 'sec-libraries', 'libraries', 'smb', '连接 SMB 共享', 'smb samba NAS 网络共享 群晖 远程连接'],
  ['nfs', 'sec-libraries', 'libraries', 'nfs', '连接 NFS 导出目录', 'nfs NAS 导出路径 挂载'],
  ['scan', 'sec-libtools', 'metadata', '入库整理的三个步骤', '扫描与整理视频库', '扫描 整理 入库 重新匹配'],
  ['organize-movie', 'sec-libtools', 'organizing', '还原位置', '还原电影文件位置', '还原位置 电影还原 移回原处 还原目录 撤销电影整理'],
  ['organize-tv', 'sec-libtools', 'tv-organizing', '剧集整理历史与撤销', '查看历史并撤销剧集整理', '撤销 整理历史 撤回 恢复目录 剧集整理 还原剧集'],
  ['files', 'sec-files', 'files', '文件浏览器', '打开文件管理', '文件管理 文件浏览 文件夹 移动 改名 复制'],
  ['delete-files', 'sec-files', 'files', '删除与清理的区别', '核对删除和清理的影响', '删除 清理失效 移除文件 删除媒体库 磁盘文件 不可恢复'],
  ['online', 'sec-online', 'watch-online', 'step-1-打开在线点播', '启用在线点播', '在线视频源 在线点播 在线观看'],
  ['online-quality', 'sec-online', 'watch-online', '比较画质和换线', '比较在线视频画质', '在线画质 点播画质 在线视频模糊 点播模糊 比较画质 最高画质 画质优先'],
  ['online-cache-retry', 'sec-online', 'watch-online', '批量重试失败的缓存', '批量重试失败的缓存', '批量重试 一起重试 全部重试 重试全部失败项 重试本剧 重试本片 重试失败项 缓存失败 缓存不了怎么重试 缓存重新排队 定位失败项'],
  ['online-cache', 'sec-online', 'watch-online', '提前缓存剧集到服务器', '缓存在线电影和剧集', '在线缓存 本地缓存 缓存电影 电影缓存 缓存剧集 剧集缓存 缓存电视剧 缓存按钮 缓存选项 缓存的选项 缓存入口'],
  ['online-tv-episodes', 'sec-online', 'watch-online', '在电视上切换缓存分集', '在电视上切换缓存分集', '上一集 下一集 切集 切换分集 切到上一集 切到下一集 播放上一集 播放下一集'],
  ['online-source', 'sec-online', 'watch-online', 'step-2-添加并启用来源', '添加并启用视频源', '视频源 添加来源 资源站 接口 MacCMS'],
  ['online-source-directory', 'sec-online', 'watch-online', 'online-source-directory', '去哪里找视频源？', '去哪里找视频源 哪里找视频源 哪里找片源 找片源 在线资源哪里找 稳定的在线资源 获取接口 来源官网 JSON采集接口 主接口 备用接口 暴风 量子 非凡 开放样例'],
  ['online-source-diagnosis', 'sec-online', 'watch-online', 'online-source-diagnosis', '问小映为什么在线资源无法播放', '为什么在线资源无法播放 在线资源播不了 视频源故障 分集播放失败 播放诊断 检测依据 目录失效 临时直连 同意修改 重新诊断 保存后复测'],
  ['online-source-migration', 'sec-online', 'watch-online', 'online-source-migration', '请小映更新视频源接口', '更新视频源接口 更新量子资源接口 更换接口 更换视频源地址 更新来源地址 换接口 换址 替换旧域名 保留旧域名 主机替换'],
  ['online-host-check', 'sec-online', 'watch-online', '在网页确认', '检查海报或视频主机', '海报加载不出来 海报为空 检查海报主机 检查媒体主机 允许列表 域名授权 视频源主机'],
  ['online-network', 'sec-online', 'watch-online', 'step-3-选择网络方式', '配置视频源网络', '视频源 网络 直连 代理'],
  ['live', 'sec-live', 'watch-live', '第一次启用', '启用国内电视直播', '电视直播 国内频道 直播源 央视 卫视 直播主机 地方台精选 苏州 影像长廊 杭州萧山'],
  ['live-single', 'sec-live', 'watch-live', '添加单个频道', '添加单个频道', '添加单频道 直播地址 M3U8 HLS'],
  ['live-backup', 'sec-live', 'watch-live', '把直播源迁移到-nas', '迁移直播源', '直播源备份 导出备份 导入备份 迁移 NAS jzlive'],
  ['live-pages', 'sec-live', 'watch-live', '管理官网入口', '管理官网入口', '管理官网 添加官网 直播网页 恢复默认官网'],
  ['live-official', 'sec-live', 'watch-live', '打开电视台官网', '打开电视台官网', '官网直播 电视台官网 临安综合 杭州综合 西湖明珠 杭州生活 杭州影视 青少体育'],
  ['live-import', 'sec-live', 'watch-live', '添加自己的订阅', '添加直播订阅', 'M3U 直播订阅 频道表 文件导入'],
  ['live-quality', 'sec-live', 'watch-live', '在网页切换-720p-和-4k', '切换直播画质与线路', '直播画质 画质与线路 720p 2160p 4K 自动选线 手动换线 播放偏好'],
  ['live-motion', 'sec-live', 'watch-live', '运动画面模糊时怎么选', '排查直播运动画面模糊', '直播模糊 运动画面 运动物体 画面模糊 直播码率 直播掉帧 直播帧率'],
  ['live-playback', 'sec-live', 'watch-live', '无法播放或反复缓冲', '检查直播线路', '无法看直播 直播卡顿 频道出错 换线 重新测速'],
  ['tmdb', 'sec-tmdb', 'settings', '在线资料服务', '配置和测试 TMDB 连接', 'tmdb 在线资料 海报 语言 代理 api key read token'],
  ['matching', 'sec-matching', 'settings', '匹配规则', '调整视频库的匹配规则', '匹配 匹配规则 来源顺序 优先级 资料来源 本地索引 TMDB 维基数据 豆瓣 Bangumi TVmaze Wikidata NFO 优先 首位 排第一 放在第一 排在前面'],
  ['ai', 'sec-ai', 'settings', '智能辅助', '配置智能辅助服务', 'ai 大模型 智能辅助 智能搜索 模型 接口 DeepSeek OpenCode'],
  ['ai-provider', 'sec-ai', 'settings', 'step-1-选择服务并填写配置', '填写模型服务和基础地址', '服务商 基础地址 本地模型 模型名称 模型地址 API地址 API地址怎么填'],
  ['ai-check', 'sec-ai', 'settings', 'step-2-保存并测试连接', '测试已保存的模型连接', '测试模型 模型连不上 测试智能辅助 连接模型'],
  ['ai-usage', 'sec-ai', 'settings', '密钥、限额与停用', '调整 AI 限额和超时', 'ai 密钥 限额 超时 调用次数 停用'],
  ['offline', 'sec-offline', 'settings', '导入并测试查找', '导入并测试 IMDb 离线资料', 'IMDb 离线资料 离线数据集 tsv 导入'],
  ['protection', 'sec-auth', 'settings', '管理授权与密码修改', '设置儿童与隐私保护密码', '保护密码 管理授权 儿童模式 隐私模式 修改密码 解锁'],
  ['token', 'sec-token', 'settings', '访问保护', '设置访问令牌', '访问令牌 写操作令牌 鉴权 token'],
  ['display', 'sec-display', 'settings', '界面显示与系统维护', '调整字体、海报和剧集提醒', '界面显示 字体 字号 字太小 字太大 字调大 字调小 字大 字小 放大 缩小 海报 大小 每行 剧集更新推荐 更新推荐 更新提醒 每周提醒 关闭推荐 推荐新剧集 剧集推荐 新剧集'],
  ['cache', 'sec-index', 'settings', '调整应用数据与缓存', '调整应用数据与缓存容量', '系统维护 缓存容量 总预算 额度 播放缓存 缩略图 存储空间 空间不够'],
  ['cache-cleanup', 'sec-index', 'settings', '清理缓存与废弃缩略图', '检查并清理废弃缩略图', '清理缓存 废弃缩略图 回收空间 释放空间 删除缓存 空间满了 空间不足 硬盘满了 磁盘满了'],
  ['maintenance', 'sec-maintenance', 'settings', '剧集播出资料维护', '检查剧集播出资料', '资料维护 播出资料 缺季 新集'],
  ['children-metadata', 'sec-maintenance', 'settings', '补全儿童筛选资料', '补全儿童筛选资料', '儿童筛选 分级 补全资料 家长'],
  ['search-index', 'sec-maintenance', 'settings', '修复搜索索引', '修复搜索索引', '搜索结果缺失 重建索引 搜索索引 找不到影片'],
  ['library-layout', 'sec-libraries', 'libraries', '两层结构', '区分媒体库和视频库', '媒体库和视频库 视频库和媒体库 两层结构'],
  ['storage', 'sec-libraries', 'libraries', '扫描提示核对媒体目录', '核对媒体目录与挂载', '核对媒体目录 挂载异常 挂载中断 媒体库离线 共享不可用'],
  ['missing', 'sec-libtools', 'troubleshooting', '影片或剧集消失', '排查影片或剧集消失', '扫不到 扫不出来 电影不见 剧集不见 影片消失 扫描不到'],
  ['unmatched', 'sec-matching', 'troubleshooting', '多次扫描仍未匹配', '排查未匹配的影片', '未匹配 匹配不上 匹配不到 刮削失败 刮削不到 无法刮削'],
  ['rematch', 'sec-libtools', 'metadata', '案例二-发现匹配错了', '修正匹配错误', '匹配错 匹配不对 错配 海报错 海报不对 匹配资料'],
  ['season', 'sec-libtools', 'tv-bindings', '操作步骤', '调整剧集归属与季号', '分错季 季号 归属与季号 合并剧集'],
  ['episode', null, 'tv-matching', '单集没有对应资料', '修正集号匹配', '集号 集数不对 单集匹配 特典'],
  ['versions', null, 'movie-versions', '准备', '同一部电影如何合并版本', '合并版本 多版本 重复影片 重复电影'],
  ['details', null, 'movie-versions', '查看详情资料', '查看影片信息与相似推荐', '影片信息 影片资料 当前版本 类似影片 库中类似 相似推荐 重新核对版本'],
  ['people', null, 'collections', '按人物继续找片', '按人物继续找片', '人物页 演员页 演员作品 影人作品'],
  ['discover', null, 'find-movies', '智能搜索', '用智能搜索找片', '智能搜索 智能找片 公开片目 沿用当前筛选'],
  ['episodes', null, 'watch-tv', '多版本与连续观看', '剧集连续播放', '自动连播 连续观看 自动播放下一集'],
  ['quality', null, 'playback-controls', '选择倍速与画质', '选择倍速与画质', '转码 原画 直接播放 直接串流 自动画质 降低画质 倍速播放'],
  ['casting', null, 'playback-controls', '投屏到电视', '投屏到电视', '投屏 DLNA 接收方式'],
  ['casting-app', null, 'playback-controls', '改用-jzmedia-tv-app', '使用电视 App 接收投屏', '电视接收 jzmedia-tv 投屏到app'],
  ['progress', null, 'playback-controls', '完成后检查', '查看续播与已看完的判定', '播放进度 续播位置 已看完 进度丢失 断点 从头开始'],
  ['online-progress', null, 'watch-online', '收藏、续播与观看历史', '查看在线续播与观看历史', '在线进度 在线续播 在线记录 在线历史'],
  ['version-progress', null, 'movie-versions', '多版本的断点与已看状态', '区分各版本的进度和已看状态', '多版本的断点 版本进度 已看状态 文件预览'],
  ['preview', null, 'playback-previews', '生成进度缩略图', '生成进度缩略图', '进度缩略图 进度条预览 进度条缩略图 时间轴预览'],
  ['precache', null, 'playback-previews', '为远程播放预缓存', '为远程播放预缓存', '预缓存 远程播放'],
  ['subtitles', null, 'subtitles', '完成后检查', '检查外挂字幕的格式和命名', '外挂字幕 字幕格式 字幕文件 字幕命名 字幕不显示 srt vtt'],
  ['subtitle-timing', null, 'subtitles', 'step-3-调整字幕时间与外观', '调整字幕时间与外观', '字幕延迟 字幕不同步 字幕快 字幕慢 字幕提前 字幕滞后 字幕位置 字幕大小'],
  ['subtitle-issues', null, 'subtitles', '常见问题', '排查字幕显示问题', '字幕关不掉 硬字幕 字幕不出现 临时字幕 全屏黑屏'],
  ['buffering', null, 'troubleshooting', '播放卡顿或-cpu-占用高', '排查卡顿和 CPU 占用', '播放卡顿 反复缓冲 CPU占用 掉帧 视频很卡'],
  ['picture', null, 'troubleshooting', '手机浏览器只能播放部分电影', '排查网页黑屏或无法播放', '黑屏 没画面 没有画面 两套播放条 格式不支持 组件加载失败'],
  ['audio', null, 'troubleshooting', '视频没有声音', '排查视频没有声音', '没声音 没有声音 无声 听不到声音'],
  ['hdr', null, 'troubleshooting', 'hdr-或杜比视界色彩不正常', '排查 HDR 或杜比视界色彩异常', '杜比视界 HDR 偏色 发紫 发绿 Dolby'],
  ['conflict', 'sec-libtools', 'troubleshooting', '整理提示冲突', '核对整理冲突', '整理冲突 整理失败 目标被占用'],
  ['undo', 'sec-libtools', 'troubleshooting', '撤销失败', '排查撤销失败', '撤销失败 无法撤销 撤销冲突'],
]

function excerptFor(heading) {
  const siblings = heading.parentNode.childNodes
  const paragraphs = []
  for (const node of siblings.slice(siblings.indexOf(heading) + 1)) {
    if (/^h[1-6]$/.test(node.tagName || '')) break
    let lines
    if (node.tagName === 'p') lines = [textContent(node)]
    else if (attr(node, 'class') === 'doc-step') {
      const copy = node.childNodes.flatMap(child => child.childNodes || []).find(child => attr(child, 'class') === 'doc-step-copy')
      lines = (copy?.childNodes || []).filter(child => child.tagName === 'p').map(textContent)
    } else if (['ul', 'ol'].includes(node.tagName)) {
      lines = node.childNodes.filter(child => child.tagName === 'li').map(textContent)
    } else if (node.tagName === 'table') {
      const rows = node.childNodes.find(child => child.tagName === 'tbody')?.childNodes || []
      lines = rows.filter(row => row.tagName === 'tr').map(row =>
        row.childNodes.filter(cell => cell.tagName === 'td').map(textContent).join(' · '))
    } else continue
    for (const line of lines) {
      const value = line.trim().replace(/\*\*/g, '')
      if (!value) continue
      if (paragraphs.length && paragraphs.join('\n').length + value.length > 420) return paragraphs.join('\n')
      paragraphs.push(value)
    }
  }
  return paragraphs.join('\n')
}

function renderIndex(dist) {
  const pages = new Map()
  const sections = new Set([...SETTINGS_PAGES, ...SETTINGS_TASK_PAGES].map(item => item.id))
  const covered = new Set()
  const seen = new Set()
  const index = topics.map(([id, section, slug, anchor, title, aliases]) => {
    const page = 'user-guide/' + slug
    // Reading a player or library guide does not require a settings destination.
    if (seen.has(id) || (section !== null && !sections.has(section)) || !isPublicPage(page + '.md')) {
      throw new Error(`设置助手主题无效 ${id}: ${section}, ${page}`)
    }
    seen.add(id)
    covered.add(section)
    if (!pages.has(page)) pages.set(page, elements(readFileSync(path.join(dist, page + '.html'), 'utf8')))
    const heading = pages.get(page).find(node => /^h[1-6]$/.test(node.tagName) && attr(node, 'id') === anchor)
    if (!heading) throw new Error(`设置助手缺少教程章节 ${page}#${anchor}`)
    const excerpt = excerptFor(heading)
    if (!excerpt) throw new Error(`设置助手缺少教程正文 ${page}#${anchor}`)
    return { id, title, page, anchor, section, keywords: aliases.split(' '), excerpt }
  })
  const missing = [...sections].filter(section => !covered.has(section))
  if (missing.length) throw new Error(`设置助手缺少分区教程 ${missing.join(', ')}`)
  return JSON.stringify(index, null, 2) + '\n'
}

const indexPath = path.join(docsRoot, 'settings-assistant-topics.json')

export function checkAssistantTopics(dist = defaultDist) {
  if (readFileSync(indexPath, 'utf8') !== renderIndex(dist)) {
    throw new Error('设置助手摘录与本版手册不符。请在 docs 目录执行 npm run assistant:index 并提交更新。')
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  writeFileSync(indexPath, renderIndex(defaultDist))
}
