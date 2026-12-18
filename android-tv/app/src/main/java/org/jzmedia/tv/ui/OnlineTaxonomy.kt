package org.jzmedia.tv.ui

import org.jzmedia.tv.data.OnlineCategory

private val catalogCategoryId = Regex("[A-Za-z0-9_-]{1,128}")
private val commonChannels = listOf(
    "电影" to setOf("电影", "电影片"),
    "剧集" to setOf("剧集", "电视剧", "连续剧"),
    "动漫" to setOf("动漫", "动漫片"),
    "综艺" to setOf("综艺", "综艺片"),
    "短剧" to setOf("短剧", "短剧大全"),
)

internal data class OnlineTaxonomyChannel(val id: String, val name: String, val label: String,
                                          val children: List<OnlineCategory>)
internal data class OnlineTaxonomy(val categories: List<OnlineCategory>, val channels: List<OnlineTaxonomyChannel>,
                                   val rootByCategory: Map<String, String>)

/** Build shortcuts only from the source's real taxonomy; never invent aggregate categories. */
internal fun onlineTaxonomy(rows: List<OnlineCategory>): OnlineTaxonomy {
    val byId = linkedMapOf<String, OnlineCategory>()
    rows.take(256).forEach { row ->
        val name = row.name.trim()
        if (catalogCategoryId.matches(row.id) && name.isNotEmpty() && row.id !in byId) {
            val parent = row.parentId.takeIf { catalogCategoryId.matches(it) && it != row.id }.orEmpty()
            byId[row.id] = OnlineCategory(row.id, name.take(128), parent)
        }
    }
    // Missing parents and cycles are detached so every valid item remains reachable.
    byId.keys.toList().forEach { id ->
        val row = byId.getValue(id)
        if (row.parentId !in byId) byId[id] = row.copy(parentId = "")
    }
    byId.keys.toList().forEach { id ->
        val path = mutableListOf<String>()
        var current = id
        while (current.isNotEmpty()) {
            val repeated = path.indexOf(current)
            if (repeated >= 0) {
                path.drop(repeated).forEach { member -> byId[member] = byId.getValue(member).copy(parentId = "") }
                break
            }
            path.add(current)
            current = byId[current]?.parentId.orEmpty()
        }
    }
    val roots = byId.values.associate { category ->
        var current = category
        while (current.parentId.isNotEmpty()) current = byId.getValue(current.parentId)
        category.id to current.id
    }
    val channels = byId.values.filter { it.parentId.isEmpty() }.mapIndexed { index, row ->
        val rank = commonChannels.indexOfFirst { row.name in it.second }
        val label = if (rank >= 0) commonChannels[rank].first else row.name
        val descendants = byId.values.filter { it.id != row.id && roots[it.id] == row.id }
        Triple(if (rank >= 0) rank else commonChannels.size + index, index,
            OnlineTaxonomyChannel(row.id, row.name, label, descendants))
    }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
    return OnlineTaxonomy(byId.values.toList(), channels, roots)
}

internal fun onlineTaxonomyLabel(tree: OnlineTaxonomy, id: String): String {
    val category = tree.categories.firstOrNull { it.id == id } ?: return "全部分类"
    return if (tree.channels.any { it.id == id && it.children.isNotEmpty() }) "${category.name}综合条目" else category.name
}

/** Search roots cover their descendants; directory roots retain their exact meaning. */
internal fun onlineSearchCategoryLabel(tree: OnlineTaxonomy, selection: OnlineCatalogSelection?): String? {
    val id = selection?.categoryId?.takeIf { it.isNotEmpty() } ?: return null
    val category = tree.categories.firstOrNull { it.id == id } ?: return "所选分类"
    return if (selection.categoryScope == "descendants") "${category.name}（全部子分类）"
        else onlineCategoryLabel(tree.categories, id)
}

internal data class OnlineCategoryChoice(val id: String, val label: String, val hasChildren: Boolean = false)

internal fun onlineRootChoices(tree: OnlineTaxonomy) = listOf(OnlineCategoryChoice("", "全部分类")) +
    tree.channels.map { OnlineCategoryChoice(it.id, it.label, it.children.isNotEmpty()) }

/** A directory's parent is an exact upstream ID. Search can cover the entire branch. */
internal fun onlineCategoryChoices(channel: OnlineTaxonomyChannel?, searchMode: Boolean): List<OnlineCategoryChoice> {
    if (channel == null) return listOf(OnlineCategoryChoice("", "全部分类"))
    if (channel.children.isEmpty()) return listOf(OnlineCategoryChoice(channel.id, channel.label))
    val children = channel.children.map { OnlineCategoryChoice(it.id, onlineCategoryLabel(channel.children, it.id)) }
    return if (searchMode) listOf(OnlineCategoryChoice(channel.id, "全部子分类")) + children
        else children + OnlineCategoryChoice(channel.id, "${channel.name}综合条目")
}

internal fun onlineCategoryButtonLabel(tree: OnlineTaxonomy, id: String, searchMode: Boolean): String {
    if (id.isEmpty()) return "全部分类"
    val channel = tree.channels.firstOrNull { it.id == tree.rootByCategory[id] } ?: return "所选分类"
    if (channel.id != id) return "${channel.label} / ${onlineCategoryLabel(channel.children, id)}"
    if (channel.children.isEmpty()) return channel.label
    return if (searchMode) "${channel.label} / 全部子分类" else "${channel.name}综合条目"
}
