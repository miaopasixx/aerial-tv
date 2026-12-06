package app.orchard.tv.system

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class CatalogPoolTest {

    @Before
    fun setUp() {
        SiteHealthStore.clear()
        CatalogPool.clearSessionCooldownsForTest()
    }

    @Test
    fun categoryMappingCoversUnifiedChannelsAndFiltersDirtyCategories() {
        val sampleJson = """
            {
              "code": 1,
              "class": [
                {"type_id": 1, "type_pid": 0, "type_name": "电影"},
                {"type_id": 6, "type_pid": 1, "type_name": "动作片"},
                {"type_id": 7, "type_pid": 1, "type_name": "喜剧片"},
                {"type_id": 11, "type_pid": 1, "type_name": "纪录片"},
                {"type_id": 2, "type_pid": 0, "type_name": "连续剧"},
                {"type_id": 13, "type_pid": 2, "type_name": "国产剧"},
                {"type_id": 15, "type_pid": 2, "type_name": "日韩剧"},
                {"type_id": 3, "type_pid": 0, "type_name": "综艺"},
                {"type_id": 4, "type_pid": 0, "type_name": "动漫"},
                {"type_id": 91, "type_pid": 0, "type_name": "伦理片"},
                {"type_id": 92, "type_pid": 0, "type_name": "福利写真"},
                {"type_id": 93, "type_pid": 0, "type_name": "成人情色"},
                {"type_id": 94, "type_pid": 0, "type_name": "里番"},
                {"type_id": 95, "type_pid": 0, "type_name": "电影解说"},
                {"type_id": 96, "type_pid": 0, "type_name": "热门预告"},
                {"type_id": 97, "type_pid": 0, "type_name": "影视资讯"}
              ]
            }
        """.trimIndent()

        val parsed = CatalogPool.parseCategoriesResponse("siteA", sampleJson, nowMs = 1_000L)
        assertNotNull(parsed)
        val cats = parsed!!.categories
        assertEquals(9, cats.size)
        val names = cats.map { it.typeName }
        assertFalse(names.any { it.contains("伦理") || it.contains("福利") || it.contains("解说") || it.contains("预告") || it.contains("资讯") || it.contains("里番") })

        // 「全部」= 父分类当第一枪 + 顺子分类补（父分类常是空壳，t=电影 只回 0~1 条）
        assertEquals(listOf("1", "6", "7", "11"), parsed.typeIdsFor(CatalogPool.Channel.MOVIE, "全部"))
        assertEquals(listOf("6"), parsed.typeIdsFor(CatalogPool.Channel.MOVIE, "动作"))
        assertEquals(listOf("11"), parsed.typeIdsFor(CatalogPool.Channel.MOVIE, "纪录片"))
        assertEquals(listOf("2", "13", "15"), parsed.typeIdsFor(CatalogPool.Channel.SERIES, "全部"))
        assertEquals(listOf("15"), parsed.typeIdsFor(CatalogPool.Channel.SERIES, "日韩"))
        assertEquals(listOf("4"), parsed.typeIdsFor(CatalogPool.Channel.ANIME, "全部"))
        assertEquals(listOf("3"), parsed.typeIdsFor(CatalogPool.Channel.VARIETY, "全部"))
    }

    @Test
    fun consensusMergingRanksMultiSitePlayableWithPosterAboveSingleDeadItems() {
        val now = 1_796_000_000_000L
        fun hit(
            site: String,
            name: String,
            pic: String,
            m3u8: Boolean,
            eps: Int = 12,
            updatedAtMs: Long = now,
            type: String = "国产剧",
        ) = MacCms.Hit(
            site = site,
            key = site,
            api = "https://$site.test/api",
            vodId = "100",
            name = name,
            pic = pic,
            year = "2026",
            area = "中国大陆",
            type = type,
            remarks = "更新至${eps}集",
            actor = "主演",
            director = "导演",
            content = "简介",
            episodes = (1..eps).map {
                EpisodeSource.Episode(
                    "第${it}集",
                    if (m3u8) "https://$site.test/$it.m3u8" else "https://$site.test/parse/$it",
                )
            },
            match = 0,
            updatedAtMs = updatedAtMs,
        )

        val rawHits = listOf(
            // 3-site consensus, valid poster, m3u8, recent
            hit("s1", "《三体》", "https://img.test/3body.jpg", true, 30, now),
            hit("s2", "三体", "", true, 28, now - 3600_000L),
            hit("s3", "三体！", "https://img.test/3body_b.jpg", true, 30, now),
            // 1-site valid playable with poster
            hit("s1", "冷门佳作", "https://img.test/niche.jpg", true, 12, now - 2 * 24 * 3600_000L),
            // 1-site missing poster
            hit("s2", "无图独站片", "", true, 10, now),
            // 1-site unplayable (no m3u8) + no poster
            hit("s3", "死链解析片", "", false, 1, now),
            // Dirty item must be dropped
            hit("s1", "某伦理电影解说", "https://img.test/bad.jpg", true, 1, now, type = "伦理片"),
        )

        val merged = CatalogPool.mergeConsensus(rawHits, CatalogPool.Channel.SERIES, nowMs = now)
        assertEquals(4, merged.size)
        assertEquals("三体", MacCms.squashName(merged[0].name))
        assertEquals(3, merged[0].consensusCount)
        assertEquals("https://img.test/3body.jpg", merged[0].pic)
        assertEquals("冷门佳作", merged[1].name)
        assertEquals("无图独站片", merged[2].name)
        assertEquals("死链解析片", merged[3].name)
        assertTrue(merged[0].consensusScore > merged[1].consensusScore)
        assertTrue(merged[1].consensusScore > merged[2].consensusScore)
        assertTrue(merged[2].consensusScore > merged[3].consensusScore)
    }

    @Test
    fun swrCacheRoundTripAndHealthySiteFailoverRotation() = runBlocking {
        val cacheDir = File.createTempFile("catalog-cache", "").apply {
            delete()
            mkdirs()
        }
        try {
            val sites = (1..7).map { i ->
                SourceCatalog.Site("site$i", "站点$i", "https://site$i.test/vod")
            }
            // site1, site2 are dead/down; site3..site7 are healthy
            val fetcher = CatalogPool.HttpFetcher { url, _ ->
                val host = url.substringAfter("://").substringBefore('.')
                if (host == "site1" || host == "site2") return@HttpFetcher null
                if (url.contains("ac=list")) {
                    return@HttpFetcher """
                        {
                          "code": 1,
                          "class": [
                            {"type_id": 1, "type_pid": 0, "type_name": "电影"},
                            {"type_id": 6, "type_pid": 1, "type_name": "动作片"},
                            {"type_id": 2, "type_pid": 0, "type_name": "电视剧"}
                          ]
                        }
                    """.trimIndent()
                }
                val isAction = url.contains("t=6") || url.contains("t=1")
                val typeName = if (isAction) "动作片" else "国产剧"
                """
                    {
                      "code": 1,
                      "list": [
                        {
                          "vod_id": "101",
                          "vod_name": "流浪地球2",
                          "vod_pic": "https://img.test/earth2.jpg",
                          "vod_year": "2023",
                          "vod_area": "中国大陆",
                          "type_name": "$typeName",
                          "vod_class": "科幻,动作",
                          "vod_remarks": "4K",
                          "vod_time": "2026-11-30 12:00:00",
                          "vod_play_url": "正片${'$'}https://$host.test/earth2.m3u8"
                        }
                      ]
                    }
                """.trimIndent()
            }

            val t0 = 1_796_000_000_000L
            val feed = CatalogPool.loadChannel(
                context = null,
                channel = CatalogPool.Channel.MOVIE,
                subGenre = "动作",
                area = "大陆",
                sitesOverride = sites,
                cacheRoot = cacheDir,
                fetcher = fetcher,
                poolSize = 4,
                minHealthySites = 3,
                nowMs = t0,
                forceRefresh = true,
            )

            // Failed site1 & site2 triggered wave-2 backup rotation so we still got healthy sites
            assertTrue(feed.activeSites >= 3)
            assertEquals(2, feed.failedSites)
            assertFalse(feed.fromCache)
            assertEquals(1, feed.items.size)
            assertEquals("流浪地球2", feed.items[0].name)
            assertTrue(feed.items[0].consensusCount >= 3)
            assertTrue(SiteHealthStore.score(null, "site1", t0) < SiteHealthStore.score(null, "site3", t0))

            // Second call within stale window hits 0ms SWR cache without calling network
            var cacheSeen: CatalogPool.ChannelFeed? = null
            val cachedFeed = CatalogPool.loadChannel(
                context = null,
                channel = CatalogPool.Channel.MOVIE,
                subGenre = "动作",
                area = "大陆",
                sitesOverride = sites,
                cacheRoot = cacheDir,
                fetcher = CatalogPool.HttpFetcher { _, _ -> throw AssertionError("Should hit fresh SWR cache") },
                nowMs = t0 + 1_000L,
                onCached = { cacheSeen = it },
            )
            assertNotNull(cacheSeen)
            assertTrue(cacheSeen!!.fromCache)
            assertEquals(1, cachedFeed.items.size)

            // Stale SWR cache fallback when all sites fail on network refresh
            var staleEmitted: CatalogPool.ChannelFeed? = null
            val degraded = CatalogPool.loadChannel(
                context = null,
                channel = CatalogPool.Channel.MOVIE,
                subGenre = "动作",
                area = "大陆",
                sitesOverride = sites,
                cacheRoot = cacheDir,
                fetcher = CatalogPool.HttpFetcher { _, _ -> null },
                nowMs = t0 + CatalogPool.FEED_SWR_STALE_MS + 10_000L,
                onCached = { staleEmitted = it },
            )
            assertNotNull(staleEmitted)
            assertEquals(1, degraded.items.size)
            assertEquals("流浪地球2", degraded.items[0].name)

            // Invalidate clears cache files
            CatalogPool.invalidateCache(null, cacheDir)
            assertNull(CatalogPool.readChannelCache(cacheDir, CatalogPool.channelCacheName(CatalogPool.Channel.MOVIE, "动作", "大陆", CatalogPool.SortOrder.CONSENSUS)))
        } finally {
            cacheDir.deleteRecursively()
        }
    }
}
