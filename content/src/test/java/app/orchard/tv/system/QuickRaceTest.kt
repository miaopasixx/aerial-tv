package app.orchard.tv.system

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class QuickRaceTest {

    @Before
    fun setUp() {
        SiteHealthStore.clear()
    }

    @Test
    fun prioritizePlacesHealthyAndRememberedPlayableSourcesFirst() {
        val now = 5_000_000L
        SiteHealthStore.recordProbe(null, "bad", ok = false, nowMs = now)
        SiteHealthStore.recordProbe(null, "bad", ok = false, nowMs = now)
        SiteHealthStore.recordProbe(null, "great", ok = true, ttfbMs = 90, kbps = 2500, nowMs = now)

        val ordered = QuickRace.prioritize(
            context = null,
            candidates = listOf(
                QuickRace.Candidate("parse", "解析站", "https://ex.test/play", 40, remembered = true),
                QuickRace.Candidate("bad", "烂站", "https://bad.test/1.m3u8", 40, remembered = true),
                QuickRace.Candidate("great", "稳站", "https://great.test/1.m3u8", 40, remembered = false),
            ),
            nowMs = now,
        )
        assertEquals(listOf("great", "bad", "parse"), ordered.map { it.key })
    }

    @Test
    fun raceSelectsGreenWinnerAndUpdatesHealthStore() = runBlocking {
        val candidates = listOf(
            QuickRace.Candidate("slow", "慢站", "https://slow.test/a.m3u8", 24),
            QuickRace.Candidate("fast", "快站", "https://fast.test/a.m3u8", 24),
            QuickRace.Candidate("dead", "挂站", "https://dead.test/a.m3u8", 24),
        )
        val result = QuickRace.race(
            context = null,
            candidates = candidates,
            concurrency = 3,
            budgetMs = 1500L,
            probeFn = { c ->
                when (c.key) {
                    "fast" -> {
                        delay(40)
                        StreamVerdict.Verdict(
                            StreamVerdict.Grade.GREEN,
                            listOf(StreamVerdict.Check("初筛", 3.2, 3.2, 2400)),
                            "2.3 MB/s · 极速",
                            quick = true,
                            ttfbMs = 80,
                        )
                    }
                    "slow" -> {
                        delay(90)
                        StreamVerdict.Verdict(
                            StreamVerdict.Grade.AMBER,
                            listOf(StreamVerdict.Check("初筛", 1.05, 1.05, 320)),
                            "320 KB/s · 可播",
                            quick = true,
                            ttfbMs = 450,
                        )
                    }
                    else -> {
                        delay(30)
                        StreamVerdict.Verdict(StreamVerdict.Grade.RED, emptyList(), "连不上", quick = true)
                    }
                }
            },
        )
        assertNotNull(result.winner)
        assertEquals("fast", result.winner!!.candidate.key)
        assertEquals(3, result.outcomes.size)
        assertTrue(SiteHealthStore.score(null, "fast") > SiteHealthStore.score(null, "dead"))
    }
}
