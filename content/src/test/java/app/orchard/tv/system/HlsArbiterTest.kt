package app.orchard.tv.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HlsArbiterTest {

    @Before
    fun setUp() {
        HlsArbiter.clearForTest()
        SiteHealthStore.clear()
    }

    private fun makeSegs(count: Int, dur: Double = 4.0): List<HlsArbiter.Seg> =
        (0 until count).map { i -> HlsArbiter.Seg("https://example.com/$i.ts", i * dur, dur) }

    private fun makeTrack(
        url: String,
        key: String,
        segCount: Int = 20,
        sig: String = "1920x1080/avc1",
        keyUri: String = "",
    ): HlsArbiter.Track = HlsArbiter.Track(url, key, key).apply {
        segs = makeSegs(segCount)
        signature = sig
        this.keyUri = keyUri
    }

    @Test
    fun slidingWindowDoesNotTriggerOnSingleDipButTriggersOnConsecutiveSlowSegments() {
        val track = makeTrack("https://a.test/1.m3u8", "siteA")

        // Single slow segment (< 1.1) -> should NOT trigger immediately
        assertFalse(HlsArbiter.recordWindowSample(track, durSec = 4.0, spentMs = 4500L, bytes = 200_000))
        assertEquals(1, track.consecutiveSlow)

        // Second consecutive slow segment -> triggers proactive switch
        assertTrue(HlsArbiter.recordWindowSample(track, durSec = 4.0, spentMs = 4200L, bytes = 200_000))
        assertEquals(2, track.consecutiveSlow)
        assertTrue(track.windowRatio < HlsArbiter.RATIO_THRESHOLD)
    }

    @Test
    fun slidingWindowResetsConsecutiveSlowOnFastRecovery() {
        val track = makeTrack("https://a.test/1.m3u8", "siteA")

        assertFalse(HlsArbiter.recordWindowSample(track, durSec = 4.0, spentMs = 4500L, bytes = 200_000))
        // Fast segment (4s video downloaded in 1s -> ratio 4.0)
        assertFalse(HlsArbiter.recordWindowSample(track, durSec = 4.0, spentMs = 1000L, bytes = 600_000))
        assertEquals(0, track.consecutiveSlow)
        assertTrue(track.windowRatio > 1.1)
    }

    @Test
    fun switchToPrefersHealthiestCompatibleTrackAndSetsCooldown() {
        val session = HlsArbiter.Session("s1", "狂飙", 0)
        val t0 = makeTrack("https://a.test/1.m3u8", "slow_site", segCount = 50)
        val t1 = makeTrack("https://b.test/1.m3u8", "medium_site", segCount = 50)
        val t2 = makeTrack("https://c.test/1.m3u8", "best_site", segCount = 51)
        session.tracks.addAll(listOf(t0, t1, t2))
        session.base = t0.segs
        session.active = 0

        val now = 10_000_000L
        SiteHealthStore.recordProbe(null, "best_site", ok = true, ttfbMs = 80, kbps = 3000, nowMs = now)
        SiteHealthStore.recordProbe(null, "medium_site", ok = true, ttfbMs = 900, kbps = 600, nowMs = now)

        val switched = HlsArbiter.switchTo(session, pos = 12.0, reason = "供需比恶化", preemptive = true, nowMs = now)
        assertTrue(switched)
        assertEquals(2, session.active)
        assertEquals(1, session.switched.get())
        assertTrue(t0.cooldownUntil > now)
    }

    @Test
    fun switchToRefusesAes128EncryptedAndHeterogeneousTracks() {
        // 1) AES-128 encrypted primary must NEVER proxy-switch
        val encSession = HlsArbiter.Session("enc", "剧集", 0)
        val e0 = makeTrack("https://a.test/1.m3u8", "a", segCount = 50, keyUri = "https://a.test/k.key")
        val e1 = makeTrack("https://b.test/1.m3u8", "b", segCount = 50)
        encSession.tracks.addAll(listOf(e0, e1))
        encSession.base = e0.segs
        assertFalse(HlsArbiter.switchTo(encSession, 10.0, "test", preemptive = false, nowMs = 100_000L))
        assertEquals(0, encSession.active)

        // 2) Incompatible signature or segment count must NOT proxy-switch
        val hetSession = HlsArbiter.Session("het", "剧集", 0)
        val h0 = makeTrack("https://a.test/1.m3u8", "a", segCount = 100, sig = "1920x1080/avc1")
        val hDiffSig = makeTrack("https://b.test/1.m3u8", "b", segCount = 100, sig = "1280x720/hev1")
        val hDiffCount = makeTrack("https://c.test/1.m3u8", "c", segCount = 240, sig = "1920x1080/avc1")
        hetSession.tracks.addAll(listOf(h0, hDiffSig, hDiffCount))
        hetSession.base = h0.segs
        assertFalse(HlsArbiter.switchTo(hetSession, 10.0, "test", preemptive = false, nowMs = 100_000L))
        assertEquals(0, hetSession.active)
    }

    @Test
    fun lockedSessionBlocksProxySwitch() {
        val session = HlsArbiter.Session("locked", "剧集", 0).apply { locked = true }
        val t0 = makeTrack("https://a.test/1.m3u8", "a", segCount = 50)
        val t1 = makeTrack("https://b.test/1.m3u8", "b", segCount = 50)
        session.tracks.addAll(listOf(t0, t1))
        session.base = t0.segs
        assertFalse(HlsArbiter.switchTo(session, 8.0, "test", preemptive = true, nowMs = 100_000L))
        assertEquals(0, session.active)
    }
}
