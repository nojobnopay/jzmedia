package org.jzmedia.tv.ui

import org.jzmedia.tv.data.OnlineCategory
import org.junit.Assert.*
import org.junit.Test

class OnlineTaxonomyTest {
    private val rows = listOf(
        OnlineCategory("sport", "体育赛事"), OnlineCategory("short", "短剧大全"),
        OnlineCategory("movie", "电影片"), OnlineCategory("tv", "连续剧"), OnlineCategory("anime", "动漫片"),
        OnlineCategory("variety", "综艺片"), OnlineCategory("action", "动作片", "movie"),
        OnlineCategory("comedy", "喜剧片", "movie"), OnlineCategory("domestic", "国产剧", "tv"),
        OnlineCategory("special", "特别篇", "domestic"), OnlineCategory("urban", "都市脑洞", "short"),
    )

    @Test fun searchRootLabelsExplainAllDescendantsWhileDirectoryLabelsStayExact() {
        val tree = onlineTaxonomy(rows)
        val whole = OnlineCatalogSelection("source", "片名", "tv", categoryScope = "descendants")
        assertEquals("连续剧（全部子分类）", onlineSearchCategoryLabel(tree, whole))
        assertEquals("连续剧 / 国产剧", onlineSearchCategoryLabel(tree, whole.copy(categoryId = "domestic", categoryScope = "exact")))
        assertEquals("连续剧综合条目", onlineTaxonomyLabel(tree, "tv"))
        assertNull(onlineSearchCategoryLabel(tree, whole.copy(categoryId = "")))
    }

    @Test fun emptyFlatAndInvalidRowsNeverInventCategories() {
        assertTrue(onlineTaxonomy(emptyList()).channels.isEmpty())
        val tree = onlineTaxonomy(listOf(OnlineCategory("one", "电影"), OnlineCategory("two", "剧集", "missing"),
            OnlineCategory("one", "重复"), OnlineCategory("../bad", "不安全"), OnlineCategory("bad\n", "换行"),
            OnlineCategory("blank", "  ")))
        assertEquals(listOf("one", "two"), tree.categories.map { it.id })
        assertEquals(listOf("one", "two"), tree.channels.map { it.id })
        assertEquals(listOf(OnlineCategoryChoice("two", "剧集")), onlineCategoryChoices(tree.channels[1], false))
        assertEquals("电影", onlineTaxonomyLabel(tree, "one"))
        assertTrue(onlineRootChoices(tree).none { it.hasChildren })
    }

    @Test fun sourceAliasesOrderChannelsAndKeepUnknownLateSelectionReachable() {
        val tree = onlineTaxonomy(rows)
        val choices = onlineRootChoices(tree)
        assertEquals(listOf("全部分类", "电影", "剧集", "动漫", "综艺", "短剧", "体育赛事"), choices.map { it.label })
        assertEquals(listOf("", "movie", "tv", "anime", "variety", "short", "sport"), choices.map { it.id })
        assertEquals("电影片", tree.categories.first { it.id == "movie" }.name)
        assertEquals(listOf("movie", "tv", "short"), choices.filter { it.hasChildren }.map { it.id })
    }

    @Test fun descendantsAndRealParentEntriesHaveAccurateLabelsAndStableRequests() {
        val tree = onlineTaxonomy(rows)
        val tv = tree.channels.first { it.id == "tv" }
        assertEquals(listOf("domestic", "special"), tv.children.map { it.id })
        assertEquals("tv", tree.rootByCategory["special"])
        val choices = onlineCategoryChoices(tv, false)
        assertEquals(listOf("domestic", "special", "tv"), choices.map { it.id })
        assertEquals(listOf("国产剧", "国产剧 / 特别篇", "连续剧综合条目"), choices.map { it.label })
        assertEquals("剧集 / 国产剧 / 特别篇", onlineCategoryButtonLabel(tree, "special", false))
        assertEquals("连续剧综合条目", onlineCategoryButtonLabel(tree, "tv", false))
        assertEquals("剧集 / 全部子分类", onlineCategoryButtonLabel(tree, "tv", true))
        assertEquals(listOf("tv", "domestic", "special"), onlineCategoryChoices(tv, true).map { it.id })
        assertEquals("全部子分类", onlineCategoryChoices(tv, true).first().label)
    }

    @Test fun resetAndFlatCategoriesCanApplyWithoutEnteringTheSecondColumn() {
        val tree = onlineTaxonomy(rows)
        assertEquals(listOf(OnlineCategoryChoice("", "全部分类")), onlineCategoryChoices(null, false))
        assertEquals("全部分类", onlineCategoryButtonLabel(tree, "", true))
        assertEquals("动漫", onlineCategoryButtonLabel(tree, "anime", false))
        assertEquals("所选分类", onlineCategoryButtonLabel(tree, "unknown", true))
    }

    @Test fun everyChildAndTheRealParentRemainReachableInLongLists() {
        val tree = onlineTaxonomy(listOf(OnlineCategory("root", "电影")) +
            (1..255).map { OnlineCategory("c$it", "分类$it", "root") })
        val choices = onlineCategoryChoices(tree.channels.single(), false)
        assertEquals(256, choices.size)
        assertEquals("c255", choices[254].id)
        assertEquals(OnlineCategoryChoice("root", "电影综合条目"), choices.last())
    }

    @Test fun pickersKeepEveryRootAndEveryChildWithoutRepeatedEntries() {
        val tree = onlineTaxonomy(rows)
        for (search in listOf(false, true)) {
            val ids = tree.channels.flatMap { onlineCategoryChoices(it, search) }.map { it.id }
            assertEquals(rows.map { it.id }.toSet(), ids.toSet())
            assertEquals(ids.size, ids.distinct().size)
        }
    }

    @Test fun missingSelfAndCyclicParentsCannotLoseRowsOrLoop() {
        val tree = onlineTaxonomy(listOf(OnlineCategory("a", "A", "b"), OnlineCategory("b", "B", "a"),
            OnlineCategory("child", "Child", "a"), OnlineCategory("self", "Self", "self"),
            OnlineCategory("orphan", "Orphan", "missing")))
        assertEquals(setOf("a", "b", "child", "self", "orphan"), tree.rootByCategory.keys)
        assertEquals("a", tree.rootByCategory["a"])
        assertEquals("b", tree.rootByCategory["b"])
        assertEquals("a", tree.rootByCategory["child"])
        assertEquals("self", tree.rootByCategory["self"])
        assertEquals("orphan", tree.rootByCategory["orphan"])
    }

    @Test fun categoryBudgetAndOpaqueIdsAreRespected() {
        val tree = onlineTaxonomy((1..300).map { OnlineCategory("id-$it", "分类_$it") })
        assertEquals(256, tree.categories.size)
        assertTrue(tree.categories.any { it.id == "id-256" })
        assertFalse(tree.categories.any { it.id == "id-257" })
        assertEquals("id-256", onlineRootChoices(tree).last().id)
    }
}
