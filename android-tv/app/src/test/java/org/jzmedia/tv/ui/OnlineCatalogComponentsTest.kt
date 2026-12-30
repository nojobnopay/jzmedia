package org.jzmedia.tv.ui

import org.jzmedia.tv.data.OnlineMetrics
import org.jzmedia.tv.data.OnlineSearchItem
import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineCatalogComponentsTest {
    private val metrics = OnlineMetrics(8.0, 9.8, 12_345L, 1_234_567_890L)
    private val item = OnlineSearchItem("id", "合成节目", "2026", "tv", "", category = "剧集", metrics = metrics)

    @Test fun ratingsUseOneDecimalAndKeepTheSourceProvenanceAndPreciseDetails() {
        assertEquals(listOf("豆瓣 8.0", "周点击 12,345", "总点击 12.3亿"), onlineMetricLabels(metrics, compact = true))
        assertEquals("片源数据 · 豆瓣 8.0 · 周点击 12,345 · 总点击 1,234,567,890", onlineMetricSummary(metrics, false))
        assertEquals("缓存时的片源数据 · 站评 9.8 · 周点击 12,345 · 总点击 1,234,567,890",
            onlineMetricSummary(metrics.copy(doubanScore = null), true))
        assertEquals(listOf("总点击 123.5万"), onlineMetricLabels(OnlineMetrics(totalClicks = 1_234_567L), true))
        assertEquals("", onlineMetricSummary(OnlineMetrics(), true))
    }

    @Test fun onlyRedundantReasonsAreReplacedAndLegacyCardsKeepTheirReason() {
        for (reason in listOf("片源总点击靠前", "片源周点击靠前", "片源标注豆瓣 8.0")) {
            assertEquals("2026 · 剧集", onlineCatalogCaption(item.copy(reasonLabel = reason)))
            assertEquals(reason, onlineCatalogCaption(item.copy(reasonLabel = reason, metrics = OnlineMetrics())))
        }
        for (reason in listOf("TMDB 周榜第 1 名", "相似题材 · 动作", "同演员 · 小王"))
            assertEquals(reason, onlineCatalogCaption(item.copy(reasonLabel = reason)))
    }
}
