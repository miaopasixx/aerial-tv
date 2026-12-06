package app.orchard.tv.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class SiteHealthStoreTest {

    @Before
    fun setUp() {
        SiteHealthStore.clear()
    }

    @Test
    fun unknownSiteReturnsNeutralScoreAndNullSummary() {
        assertNull(SiteHealthStore.summary(null, "missing"))
        assertEquals(50.0, SiteHealthStore.score(null, "missing"), 0.01)
    }

    @Test
    fun fastHealthySiteOutscoresSlowStallingSite() {
        val now = 1_000_000_000L
        repeat(3) {
            SiteHealthStore.recordProbe(null, "fast", ok = true, ttfbMs = 120, kbps = 2048, nowMs = now)
        }
        SiteHealthStore.recordProbe(null, "slow", ok = true, ttfbMs = 2400, kbps = 180, nowMs = now)
        SiteHealthStore.recordProbe(null, "slow", ok = false, nowMs = now)
        SiteHealthStore.recordStall(null, "slow", nowMs = now)

        val fast = SiteHealthStore.summary(null, "fast", now)!!
        val slow = SiteHealthStore.summary(null, "slow", now)!!
        assertEquals(1.0, fast.connectivity, 0.01)
        assertEquals(2048, fast.avgKbps)
        assertEquals(16.0, fast.avgMbps, 0.01)
        assertTrue(fast.score > 80.0)
        assertTrue(slow.score < 45.0)
        assertTrue(fast.score > slow.score + 30.0)
    }

    @Test
    fun sevenDayDecayHalvesOldWeightsAndLetsFreshDataDominate() {
        val t0 = 1_000_000_000L
        val sevenDays = SiteHealthStore.DECAY_HALF_LIFE_MS

        SiteHealthStore.recordProbe(null, "s1", ok = false, ttfbMs = 3000, kbps = 80, nowMs = t0)
        val atT0 = SiteHealthStore.summary(null, "s1", t0)!!
        assertEquals(1.0, atT0.samples, 0.01)

        val atT7 = SiteHealthStore.summary(null, "s1", t0 + sevenDays)!!
        assertEquals(0.5, atT7.samples, 0.01)

        // Two weeks later + fresh fast probe: fresh data dominates decayed failure
        val t14 = t0 + sevenDays * 2
        SiteHealthStore.recordProbe(null, "s1", ok = true, ttfbMs = 150, kbps = 1800, nowMs = t14)
        val after = SiteHealthStore.summary(null, "s1", t14)!!
        assertTrue(after.connectivity > 0.75)
        assertTrue(after.avgKbps > 1200)
    }

    @Test
    fun jsonPersistenceRoundTripPreservesMetrics() {
        val tmp = File.createTempFile("site-health", ".json")
        try {
            SiteHealthStore.loadFileForTest(tmp)
            val now = 2_000_000_000L
            SiteHealthStore.recordProbe(null, "alpha\"x", ok = true, ttfbMs = 210, kbps = 1536, nowMs = now)
            SiteHealthStore.recordStall(null, "beta", nowMs = now)
            SiteHealthStore.flushSync()

            SiteHealthStore.resetMemoryForTest()
            SiteHealthStore.loadFileForTest(tmp)

            val alpha = SiteHealthStore.summary(null, "alpha\"x", now)
            assertNotNull(alpha)
            assertEquals(210, alpha!!.avgTtfbMs)
            assertEquals(1536, alpha.avgKbps)

            val beta = SiteHealthStore.summary(null, "beta", now)
            assertNotNull(beta)
            assertEquals(1.0, beta!!.stallCount, 0.01)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun sortByHealthBalancesHealthAndCompleteness() {
        val now = 3_000_000_000L
        SiteHealthStore.recordProbe(null, "dead", ok = false, nowMs = now)
        SiteHealthStore.recordProbe(null, "dead", ok = false, nowMs = now)
        SiteHealthStore.recordProbe(null, "good", ok = true, ttfbMs = 100, kbps = 2048, nowMs = now)

        data class Item(val key: String, val eps: Int)
        val sorted = SiteHealthStore.sortByHealth(
            context = null,
            items = listOf(Item("dead", 40), Item("unknown", 30), Item("good", 40)),
            keyOf = { it.key },
            episodesOf = { it.eps },
            nowMs = now,
        )
        assertEquals(listOf("good", "unknown", "dead"), sorted.map { it.key })
    }
}
