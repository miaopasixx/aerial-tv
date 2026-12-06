package app.orchard.tv.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.orchard.tv.system.ConfigServer
import app.orchard.tv.system.HlsArbiter
import app.orchard.tv.system.MacCms
import app.orchard.tv.system.SiteHealthStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 播放页：播选中的那一集。
 *
 * 第一阶段升级：
 * - 开播前即把当前 `Show.hits` 同集可播源按 [SiteHealthStore] 健康度直接喂给 [HlsArbiter.Session]，
 *   不再等 `ShowProbe` 重搜全网；
 * - [HlsArbiter] 代理层通过滑窗供需比监测静默切往兼容备线；加密流或异构打包源触发缓冲超时 / 错
 *   误时，由本页携带精确 `currentPosition` 无缝切下一健康备线并 `seekTo`，角落 `scrim_pill` 轻提示；
 * - 支持「锁定当前源」（尊重用户锁源，关闭自动切源）；
 * - 启用 `AudioAttributes` + `handleAudioFocus = true`，播放期保持 `keepScreenOn` 防系统屏保弹出。
 */
class PlayerActivity : Activity() {

    private lateinit var view: PlayerView
    private lateinit var overlay: TextView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private lateinit var cornerHint: TextView
    private lateinit var topRightBar: View
    private lateinit var aspectChip: TextView
    private lateinit var speedChip: TextView
    private lateinit var epBar: View
    private lateinit var introChip: TextView
    private lateinit var prevEp: TextView
    private lateinit var nextEp: TextView
    private lateinit var pick: TextView
    private lateinit var timePill: TextView
    private lateinit var timePillText: TextView

    private var bottomBarTuned = false

    private var showKey = ""
    private var siteKey = ""
    private var lockedSource = false
    private var activeSessionId = ""

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var paused = false
    private var retries = 0
    private var lastKnownPosMs = 0L
    private val triedSources = mutableSetOf<String>()
    private var allSources: List<MacCms.Hit> = emptyList()
    private var warmed = false
    private var panel: EpisodePanel? = null

    private val speedValues = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f, 0.5f)
    private val speedLabels = arrayOf("1.0", "1.25", "1.5", "2.0", "0.75", "0.5")
    private var speedAt = 0

    private val aspectModes = intArrayOf(
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT,
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL,
    )
    private val aspectLabelRes = intArrayOf(
        R.string.player_aspect_fit,
        R.string.player_aspect_fill,
        R.string.player_aspect_stretch,
    )
    private var aspectAt = 0
    private var pendingAutoNext = false
    private var pendingIntroSkip = false
    private val autoNextRunnable = Runnable {
        pendingAutoNext = false
        val next = index + 1
        if (!isFinishing && next < episodes.size) {
            play(next, 0L)
        }
    }

    private var player: ExoPlayer? = null

    private var statusSticky = false
    private var statusToken = 0

    private val autoHideControls: Runnable = Runnable {
        if (panel != null) return@Runnable
        // A buffer stall flips isPlaying off; retry instead of dropping the hide forever.
        if (player?.isPlaying != true) {
            view.removeCallbacks(autoHideControls)
            view.postDelayed(autoHideControls, 1500)
            return@Runnable
        }
        fadeControls(0f, 360)
    }

    /**
     * 缓冲超时兜底（8 秒）：
     * - 同签名/非加密源通常已在代理层无感切走；
     * - 若遇加密流或异构分片源确实发生长时转圈，且未锁定当前源，则携带精确播放进度自动切下一优源。
     */
    private val bufferTimer = Runnable {
        if (isFinishing) return@Runnable
        val exo = player ?: return@Runnable
        if (exo.playbackState != Player.STATE_BUFFERING || paused) return@Runnable
        SiteHealthStore.recordStall(this, currentSiteKey())
        if (!lockedSource && autoSwitchSource(preservePos = true, reason = "缓冲超时")) {
            return@Runnable
        }
        say(getString(R.string.player_buffer_slow))
    }

    private val controllerLayer: View? by lazy {
        view.findViewById(androidx.media3.ui.R.id.exo_controller)
    }

    private fun fadeControls(alpha: Float, duration: Long) {
        val out = alpha < 1f
        val interp = android.view.animation.DecelerateInterpolator(1.6f)
        for (v in arrayOf<View>(epBar, topRightBar, timePill)) {
            v.animate().cancel()
            v.animate()
                .alpha(alpha)
                .translationY(if (out) dpF(12) else 0f)
                .setDuration(duration)
                .setInterpolator(interp)
                .start()
        }
        overlay.animate().cancel()
        overlay.animate()
            .alpha(alpha)
            .setDuration(duration)
            .setInterpolator(interp)
            .start()
        val layer = controllerLayer ?: return
        layer.animate().cancel()
        layer.animate()
            .alpha(alpha)
            .setDuration(duration)
            .setInterpolator(interp)
            .withEndAction {
                if (!out) return@withEndAction
                layer.alpha = 1f
                val focused = currentFocus
                if (focused == null || isInside(layer, focused) ||
                    isInside(epBar, focused) || isInside(topRightBar, focused)
                ) {
                    view.requestFocus()
                }
                runCatching { view.hideController() }
            }
            .start()
    }

    private fun isInside(parent: View, child: View?): Boolean {
        var v = child ?: return false
        while (true) {
            if (v === parent) return true
            v = v.parent as? View ?: return false
        }
    }

    private fun dpF(value: Int): Float = value * resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showControls() {
        if (panel != null) return
        if (epBar.visibility != View.VISIBLE) return
        // fadeControls 只改 alpha；控制条上次是被 hideController() 真正隐藏的，
        // 不叫醒它的话，按上键只回来我们自己那几个按钮，进度条永远不出现。
        if (controllerLayer?.visibility != View.VISIBLE) {
            runCatching { view.showController() }
            controllerLayer?.alpha = 0f
        }
        if (epBar.alpha < 1f || epBar.translationY != 0f || overlay.alpha < 1f) fadeControls(1f, 200)
        view.removeCallbacks(autoHideControls)
        view.postDelayed(autoHideControls, 4000)
        updateRemain()
        timePill.removeCallbacks(remainPoll)
        timePill.postDelayed(remainPoll, 1000)
    }

    /**
     * 左下角那一格的时间：平时是「剩余 04:21」+ 细进度条，
     * 按左右键时临时换成「▶▶ 快进 10 秒 · 01:23 / 10:06」，停手 1.4 秒后自己变回去。
     */
    private val remainPoll = object : Runnable {
        override fun run() {
            updateRemain()
            if (!isFinishing && timePill.alpha > 0.5f) timePill.postDelayed(this, 1000)
        }
    }

    private fun updateRemain() {
        if (isFinishing || !::timePill.isInitialized) return
        val exo = player ?: return
        val pos = exo.currentPosition
        val dur = exo.duration
        if (dur <= 0L) {
            timePillText.text = getString(R.string.player_seek_at, clock(pos))
            return
        }
        val left = (dur - pos).coerceAtLeast(0L)
        timePillText.text = if (left > 0L) {
            getString(R.string.player_remaining, clock(left))
        } else {
            getString(R.string.player_total, clock(dur))
        }
    }

    private fun showSeekFeedback(deltaMs: Long, target: Long, duration: Long) {
        // 先叫出控件（它会顺手把文字刷成剩余时间），再写落点，顺序不能反。
        showControls()
        timePill.removeCallbacks(remainPoll)
        val secs = (kotlin.math.abs(deltaMs) / 1000).toInt()
        timePillText.text = when {
            duration <= 0L -> clock(target)
            deltaMs >= 0 -> getString(R.string.player_seek_ahead, secs, clock(target), clock(duration))
            else -> getString(R.string.player_seek_back, secs, clock(target), clock(duration))
        }
        Log.i(TAG, "seek feedback $deltaMs -> ${clock(target)} / ${clock(duration)}")
        timePill.postDelayed({
            if (isFinishing) return@postDelayed
            updateRemain()
            timePill.postDelayed(remainPoll, 1000)
        }, 2200)
    }

    private fun maskControls() {
        view.removeCallbacks(autoHideControls)
        controllerLayer?.animate()?.cancel()
        controllerLayer?.alpha = 1f
        runCatching { view.hideController() }
        for (v in arrayOf<View>(epBar, topRightBar, timePill)) {
            v.animate().cancel()
            v.alpha = 0f
            v.visibility = View.GONE
            v.translationY = 0f
        }
        status.visibility = View.GONE
        hint.visibility = View.GONE
        cornerHint.visibility = View.GONE
        overlay.animate().cancel()
        overlay.animate().alpha(0f).setDuration(160).start()
    }

    private fun unmaskControls() {
        for (v in arrayOf<View>(epBar, topRightBar, timePill)) v.visibility = View.VISIBLE
        controllerLayer?.alpha = 1f
        runCatching { view.showController() }
        if (paused) setStatus(getString(R.string.player_paused), sticky = true)
        showControls()
    }

    private var show = ""
    private var site = ""
    private var pic = ""
    private var episodes: List<Pair<String, String>> = emptyList()
    private var index = 0
    private var startMs = 0L
    private var recorded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        view = findViewById(R.id.player)
        overlay = findViewById(R.id.overlay)
        status = findViewById(R.id.status)
        hint = findViewById(R.id.hint)
        cornerHint = findViewById(R.id.cornerHint)
        topRightBar = findViewById(R.id.topRightBar)
        aspectChip = findViewById(R.id.aspect)
        speedChip = findViewById(R.id.speed)
        epBar = findViewById(R.id.epBar)
        introChip = findViewById(R.id.introSkip)
        prevEp = findViewById(R.id.prevEp)
        nextEp = findViewById(R.id.nextEp)
        pick = findViewById(R.id.pick)
        timePill = findViewById(R.id.timePill)
        timePillText = timePill

        introChip.setOnClickListener {
            toggleIntroSkip()
            showControls()
        }
        introChip.setOnLongClickListener {
            PlayPrefs.saveIntroSkipMs(this, show, 0L)
            updateIntroChip()
            flash(getString(R.string.player_intro_cleared))
            showControls()
            true
        }
        pick.setOnClickListener { togglePanel() }
        prevEp.setOnClickListener { switchTo(index - 1) }
        nextEp.setOnClickListener { switchTo(index + 1) }
        for (chip in arrayOf(introChip, pick, prevEp, nextEp)) {
            chip.setOnFocusChangeListener { v, has ->
                v.animate().cancel()
                v.animate().alpha(1f).setDuration(120).start()
                if (has) showControls()
            }
        }
        epBar.setOnFocusChangeListener { _, has -> if (has) showControls() }
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            if (visibility == View.VISIBLE) {
                hideBuiltInButtons()
                linkPlayerFocus()
            }
        })
        view.post {
            if (!view.requestFocus()) view.requestFocusFromTouch()
            showControls()
        }
        runCatching { view.controllerShowTimeoutMs = 20_000 }
        view.post {
            hideBuiltInButtons()
            linkPlayerFocus()
        }

        aspectChip.setOnClickListener {
            cycleAspect()
            showControls()
        }
        aspectChip.setOnFocusChangeListener { v, has ->
            v.animate().cancel()
            v.animate().alpha(1f).setDuration(110).start()
            if (has) showControls()
        }
        speedChip.setOnClickListener {
            cycleSpeed()
            showControls()
        }
        speedChip.setOnLongClickListener {
            speedAt = 0
            applySpeed()
            flash(getString(R.string.player_speed_reset))
            showControls()
            true
        }
        speedChip.setOnFocusChangeListener { v, has ->
            v.animate().cancel()
            v.animate().alpha(1f).setDuration(110).start()
            if (has) showControls()
        }

        show = intent.getStringExtra(EXTRA_SHOW).orEmpty()
        showKey = intent.getStringExtra(EXTRA_KEY).orEmpty()
        site = intent.getStringExtra(EXTRA_SITE).orEmpty()
        siteKey = intent.getStringExtra(EXTRA_SITE_KEY).orEmpty()
        pic = intent.getStringExtra(EXTRA_PIC).orEmpty()
        episodes = readEpisodes(intent)
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, maxOf(0, episodes.size - 1))
        startMs = intent.getLongExtra(EXTRA_START, 0L)
        lockedSource = intent.getBooleanExtra(EXTRA_LOCKED, false) ||
            (PlayPrefs.lockedSite(this, show) == site && site.isNotBlank())

        // 启用电视规范音频焦点，避免语音助手/系统提示音与视频抢声音
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val exo = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttrs, true)
            .build()
        player = exo
        view.player = exo

        val remembered = PlayPrefs.speed(this)
        speedAt = speedValues.indexOfFirst { kotlin.math.abs(it - remembered) < 0.01f }
            .let { if (it >= 0) it else 0 }
        applySpeed()

        aspectAt = PlayPrefs.aspectMode(this).coerceIn(0, aspectModes.lastIndex)
        applyAspect()
        updateIntroChip()

        view.post { tuneSeekStep() }

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // 播片期间常亮屏，防止电视固件弹出系统屏保；暂停时放开
                view.keepScreenOn = isPlaying
                val pos = exo.currentPosition
                if (pos > 0L) lastKnownPosMs = pos
            }

            override fun onPlaybackStateChanged(state: Int) {
                val pos = exo.currentPosition
                if (pos > 0L) lastKnownPosMs = pos
                when (state) {
                    Player.STATE_BUFFERING -> {
                        say(getString(R.string.player_loading))
                        view.removeCallbacks(bufferTimer)
                        view.postDelayed(bufferTimer, BUFFER_FAILOVER_MS)
                    }
                    Player.STATE_READY -> {
                        view.removeCallbacks(bufferTimer)
                        if (!paused) setStatus(null)
                        if (pendingIntroSkip) {
                            pendingIntroSkip = false
                            val skipMs = PlayPrefs.introSkipMs(this@PlayerActivity, show)
                            val dur = exo.duration
                            if (skipMs in 10_000L..300_000L && (dur <= 0L || dur > skipMs + 30_000L)) {
                                exo.seekTo(skipMs)
                                cornerFlash(getString(R.string.player_intro_skipped, clock(skipMs)))
                            }
                        }
                        if (!paused && epBar.alpha < 0.5f) {
                            overlay.animate().cancel()
                            overlay.animate().alpha(0f).setDuration(500).setStartDelay(3000).start()
                        }
                    }
                    Player.STATE_ENDED -> {
                        view.keepScreenOn = false
                        val next = index + 1
                        if (next < episodes.size) {
                            pendingAutoNext = true
                            say(getString(R.string.player_next_countdown, episodes[next].first))
                            view.removeCallbacks(autoNextRunnable)
                            view.postDelayed(autoNextRunnable, 2200)
                        } else {
                            say(getString(R.string.player_ended))
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(
                    TAG,
                    "playback error code=${error.errorCode} " +
                        "cause=${error.cause?.javaClass?.simpleName} msg=${error.message}",
                )
                view.removeCallbacks(bufferTimer)
                SiteHealthStore.recordStall(this@PlayerActivity, currentSiteKey())
                if (!NetCheck.isOnline(this@PlayerActivity)) {
                    say(getString(R.string.net_offline))
                    return
                }
                if (retries < MAX_RETRY && retryable(error.errorCode)) {
                    retries++
                    say(getString(R.string.player_retry, retries))
                    view.postDelayed({ if (!isFinishing) player?.prepare() }, 800L * retries)
                    return
                }
                if (!lockedSource && autoSwitchSource(preservePos = true, reason = "播放报错")) return
                say(
                    getString(
                        if (lockedSource) R.string.player_failed_locked else R.string.player_failed
                    )
                )
            }
        })

        play(index, startMs)
        if (cachedShow() == null) warmSources()
    }

    private fun togglePanel() {
        panel?.let { it.close(); panel = null; return }
        maskControls()
        val loaded = cachedShow()
        val sources = (loaded?.hits ?: allSources).toMutableList()
        panel = EpisodePanel(
            activity = this,
            root = findViewById(android.R.id.content),
            showName = show,
            showKey = showKey.ifBlank { loaded?.key.orEmpty() },
            sessionIdProvider = { activeSessionId },
            sources = sources,
            site = site,
            episodes = episodes,
            currentAt = index,
            isLocked = { lockedSource },
            onToggleLock = { toggleLockInPlayer() },
            onPlay = { newSite, newSiteKey, newEpisodes, at ->
                val keepPos = if (newSite != site && at == index) {
                    (player?.currentPosition ?: 0L).coerceAtLeast(0L)
                } else {
                    0L
                }
                if (newSite != site) {
                    Progress.saveSite(this, show, newSite)
                    site = newSite
                    siteKey = newSiteKey
                    if (lockedSource) PlayPrefs.saveLockedSite(this, show, newSite)
                }
                episodes = newEpisodes
                play(at, keepPos)
            },
            onClose = {
                panel = null
                unmaskControls()
                pick.post { pick.requestFocus() }
            },
        ).also { it.show() }
        if (sources.size <= 1) warmSources()
    }

    private fun toggleLockInPlayer() {
        lockedSource = !lockedSource
        val saveSite = if (lockedSource) site else null
        PlayPrefs.saveLockedSite(this, show, saveSite)
        if (activeSessionId.isNotBlank()) {
            HlsArbiter.setLocked(activeSessionId, lockedSource)
        }
        refreshOverlayText()
        cornerFlash(
            if (lockedSource) getString(R.string.detail_locked_notice, site)
            else getString(R.string.detail_unlocked_notice)
        )
    }

    private fun cachedShow(): Show? {
        showKey.takeIf { it.isNotBlank() }?.let { key ->
            Shows.get(key)?.let { return it }
        }
        return Shows.findByName(show)
    }

    private fun warmSources() {
        if (warmed) return
        warmed = true
        scope.launch {
            runCatching {
                val found = MacCms.search(this@PlayerActivity, show)
                if (found.isEmpty()) return@runCatching
                val shows = Shows.group(found)
                Shows.keep(shows)
                val mine = shows.firstOrNull { Shows.squash(it.name) == Shows.squash(show) }
                    ?: return@runCatching
                allSources = mine.hits
                showKey = mine.key
                panel?.updateSources(mine.hits)
                // 把后补齐的同集源也立刻喂进当前 HlsArbiter 会话
                val currentUrl = episodes.getOrNull(index)?.second.orEmpty()
                if (currentUrl.contains(".m3u8", ignoreCase = true)) {
                    seedArbiterForEpisode(index, currentUrl, mine.hits)
                }
            }
        }
    }

    /**
     * 把当前已知同集全部可播源按 [SiteHealthStore] 健康度排好序喂给 [HlsArbiter.Session]。
     *
     * 只传元数据（m3u8 地址 + 站名/key），[HlsArbiter] 后台线程仅解析各站 m3u8 文本做
     * signature 匹配，不会并发拉大视频分片。
     */
    private fun seedArbiterForEpisode(
        epIndex: Int,
        primaryUrl: String,
        hitsOverride: List<MacCms.Hit>? = null,
    ) {
        val hits = hitsOverride ?: cachedShow()?.hits ?: allSources
        if (hits.isEmpty()) {
            activeSessionId = ConfigServer.sessionId(primaryUrl, epIndex)
            HlsArbiter.setLocked(activeSessionId, lockedSource || !PlayPrefs.autoSwitchEnabled(this))
            return
        }
        val orderedHits = SiteHealthStore.sortByHealth(
            context = this,
            items = hits.filter { it.playable },
            keyOf = { it.key.ifBlank { it.site } },
            episodesOf = { Episodes.tidyEpisodes(it.episodes).size },
        )
        val candidates = ArrayList<HlsArbiter.Candidate>()
        for (hit in orderedHits) {
            val tidy = Episodes.tidyEpisodes(hit.episodes)
            val ep = tidy.getOrNull(epIndex) ?: continue
            if (!ep.url.contains(".m3u8", ignoreCase = true)) continue
            if (ep.url == primaryUrl) continue
            candidates += HlsArbiter.Candidate(
                siteKey = hit.key.ifBlank { hit.site },
                siteName = hit.site,
                url = ep.url,
            )
        }
        activeSessionId = ConfigServer.seedEpisodeSources(
            upstream = primaryUrl,
            index = epIndex,
            primarySiteKey = currentSiteKey(),
            primarySiteName = site,
            candidates = candidates,
            locked = lockedSource || !PlayPrefs.autoSwitchEnabled(this),
        )
    }

    private fun currentSiteKey(): String = siteKey.ifBlank { site }

    /**
     * 加密流或异构打包源遇到缓冲超时 / 播放错时，带精确进度自动切到下一条健康备线。
     */
    private fun autoSwitchSource(preservePos: Boolean = true, reason: String = ""): Boolean {
        if (lockedSource || !PlayPrefs.autoSwitchEnabled(this)) return false
        val loaded = cachedShow()
        val hits = loaded?.hits ?: allSources
        if (hits.isEmpty() && !warmed) {
            warmSources()
            say(getString(R.string.player_finding_source))
            view.postDelayed({
                if (isFinishing) return@postDelayed
                if (!autoSwitchSource(preservePos, reason)) say(getString(R.string.player_failed))
            }, 6000)
            return true
        }
        if (hits.isEmpty()) return false
        triedSources += site
        val ordered = SiteHealthStore.sortByHealth(
            context = this,
            items = hits.filter { hit ->
                hit.site != site && hit.site !in triedSources && hit.playable
            },
            keyOf = { it.key.ifBlank { it.site } },
            episodesOf = { Episodes.tidyEpisodes(it.episodes).size },
        )
        var pickedHit: MacCms.Hit? = null
        var pickedEps: List<Pair<String, String>> = emptyList()
        for (hit in ordered) {
            val tidy = Episodes.tidy(hit.episodes.map { it.label to it.url })
            val ep = tidy.getOrNull(index) ?: continue
            if (!ep.second.contains(".m3u8", ignoreCase = true)) continue
            pickedHit = hit
            pickedEps = tidy
            break
        }
        val next = pickedHit ?: return false
        val currentPos = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
        val resumePos = if (preservePos) maxOf(currentPos, lastKnownPosMs) else 0L
        site = next.site
        siteKey = next.key.ifBlank { next.site }
        episodes = pickedEps
        retries = 0
        Progress.saveSite(this, show, site)
        Log.i(TAG, "auto switch ($reason) -> ${next.site} for ep #${index + 1} at ${resumePos}ms")
        play(index, resumePos, resetTried = false)
        cornerFlash(getString(R.string.player_auto_source, site))
        return true
    }

    private fun retryable(code: Int): Boolean = when {
        code in 2001..2007 -> true
        code == 3001 || code == 3002 -> true
        else -> false
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it > 0 } ?: 0L
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, if (duration > 0) duration else Long.MAX_VALUE)
        exo.seekTo(target)
        showSeekFeedback(deltaMs, target, duration)
    }

    private fun clock(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    private fun togglePlay() {
        val exo = player ?: return
        if (exo.isPlaying) {
            exo.pause()
            paused = true
            setStatus(getString(R.string.player_paused), sticky = true)
        } else {
            exo.play()
            paused = false
            setStatus(null)
            showControls()
            return
        }
        showControls()
    }

    private fun cycleSpeed() {
        speedAt = (speedAt + 1) % speedValues.size
        applySpeed()
        flash(getString(R.string.player_speed, speedLabels[speedAt]))
    }

    private fun cycleAspect() {
        aspectAt = (aspectAt + 1) % aspectModes.size
        applyAspect()
        flash(getString(R.string.player_aspect_label, getString(aspectLabelRes[aspectAt])))
    }

    private fun toggleIntroSkip() {
        val pos = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
        val current = PlayPrefs.introSkipMs(this, show)
        val next = when {
            pos in 10_000L..300_000L && kotlin.math.abs(pos - current) > 5_000L -> pos
            current == 0L -> 90_000L
            current == 90_000L -> 120_000L
            current == 120_000L -> 60_000L
            else -> 0L
        }
        PlayPrefs.saveIntroSkipMs(this, show, next)
        updateIntroChip()
        flash(
            if (next > 0L) getString(R.string.player_intro_saved, clock(next))
            else getString(R.string.player_intro_cleared)
        )
    }

    private fun clearIntroSkip() {
        PlayPrefs.saveIntroSkipMs(this, show, 0L)
        updateIntroChip()
        flash(getString(R.string.player_intro_cleared))
    }

    private fun updateIntroChip() {
        val showIntro = episodes.size > 1
        introChip.visibility = if (showIntro) View.VISIBLE else View.GONE
        introChip.isFocusable = showIntro
        if (!showIntro) {
            linkPlayerFocus()
            return
        }
        val ms = PlayPrefs.introSkipMs(this, show)
        introChip.text = if (ms > 0L) getString(R.string.player_intro_set, clock(ms)) else getString(R.string.player_intro_off)
        introChip.isSelected = ms > 0L
        linkPlayerFocus()
    }

    private fun linkPlayerFocus() {
        val bar = view.findViewById<View>(androidx.media3.ui.R.id.exo_progress) ?: return
        val row = listOf(introChip, pick, prevEp, nextEp).filter {
            it.visibility == View.VISIBLE && it.isFocusable
        }
        val leftMost = row.firstOrNull() ?: pick
        val rightMost = row.lastOrNull() ?: pick
        row.forEachIndexed { i, chip ->
            chip.nextFocusLeftId = row.getOrNull(i - 1)?.id ?: chip.id
            chip.nextFocusRightId = row.getOrNull(i + 1)?.id ?: chip.id
            chip.nextFocusUpId = if (chip === rightMost) speedChip.id else aspectChip.id
            chip.nextFocusDownId = bar.id
        }
        aspectChip.nextFocusLeftId = leftMost.id
        aspectChip.nextFocusRightId = speedChip.id
        aspectChip.nextFocusUpId = aspectChip.id
        aspectChip.nextFocusDownId = (if (pick.visibility == View.VISIBLE) pick else leftMost).id
        speedChip.nextFocusLeftId = aspectChip.id
        speedChip.nextFocusRightId = speedChip.id
        speedChip.nextFocusUpId = speedChip.id
        speedChip.nextFocusDownId = rightMost.id
        bar.nextFocusUpId = rightMost.id
        bar.nextFocusDownId = bar.id
    }

    private fun hideBuiltInButtons() {
        arrayOf(
            androidx.media3.ui.R.id.exo_center_controls,
            androidx.media3.ui.R.id.exo_rew,
            androidx.media3.ui.R.id.exo_ffwd,
            androidx.media3.ui.R.id.exo_rew_with_amount,
            androidx.media3.ui.R.id.exo_ffwd_with_amount,
            androidx.media3.ui.R.id.exo_prev,
            androidx.media3.ui.R.id.exo_next,
            androidx.media3.ui.R.id.exo_settings,
            androidx.media3.ui.R.id.exo_fullscreen,
            androidx.media3.ui.R.id.exo_vr,
        ).forEach { id ->
            runCatching { view.findViewById<View>(id)?.visibility = View.GONE }
        }
        tuneBottomBar()
    }

    /**
     * 内置控制条默认贴着屏幕底边，进度条和时间常常落在电视的过扫描区里被切掉。
     * 统一给底部控制区留出边距，并把时间字号提到 16sp（1080p 上原生的 14sp 偏小）。
     */
    private fun tuneBottomBar() {
        if (bottomBarTuned) return
        val bottomBar = view.findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar)
            ?: return
        bottomBarTuned = true
        bottomBar.setPadding(0, bottomBar.paddingTop, 0, dp(16))
        // 进度条靠 margin 缩进：DefaultTimeBar 自己画轨道，容器 padding 管不住它。
        val inset = dp(26)
        view.findViewById<View>(androidx.media3.ui.R.id.exo_progress)?.let { bar ->
            (bar.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.leftMargin = inset
                lp.rightMargin = inset
                bar.layoutParams = lp
            }
        }
        for (id in intArrayOf(
            androidx.media3.ui.R.id.exo_position,
            androidx.media3.ui.R.id.exo_duration,
        )) {
            val text = view.findViewById<android.widget.TextView>(id) ?: continue
            text.textSize = 16f
            text.alpha = 1f
            text.setTextColor(getColor(R.color.label))
        }
        // 时间跟进度条左端对齐，不要各往各的贴边。
        view.findViewById<android.widget.TextView>(androidx.media3.ui.R.id.exo_position)
            ?.setPadding(inset, 0, dp(6), dp(2))
    }

    private fun switchTo(at: Int) {
        if (at !in episodes.indices) {
            flash(getString(if (at < 0) R.string.player_first_ep else R.string.player_last_ep))
            return
        }
        flash(getString(R.string.player_switch) + "：" + episodes[at].first)
        play(at, 0L)
    }

    private fun updateEpBar() {
        val multi = episodes.size > 1
        for ((chip, ok) in arrayOf(prevEp to (index > 0), nextEp to (index < episodes.size - 1))) {
            chip.visibility = if (multi) View.VISIBLE else View.GONE
            chip.isEnabled = multi && ok
            chip.isFocusable = multi && ok
            chip.alpha = if (ok) 1f else 0.35f
        }
        linkPlayerFocus()
    }

    private fun preferredBottomFocus(): View = when {
        nextEp.visibility == View.VISIBLE && nextEp.isFocusable -> nextEp
        prevEp.visibility == View.VISIBLE && prevEp.isFocusable -> prevEp
        else -> pick
    }

    private fun say(text: String?) {
        setStatus(text)
    }

    /**
     * 屏幕中央的单行提示。[sticky] 给「已暂停」这类需要一直挂着看的用；
     * 其余（缓冲慢、重试、切源）几秒后自己淡出，不能一直挡着画面。
     */
    private fun setStatus(text: String?, sticky: Boolean = false) {
        view.removeCallbacks(bufferTimer)
        statusToken++
        val token = statusToken
        if (text == null) {
            statusSticky = false
            status.animate().cancel()
            status.alpha = 1f
            status.text = ""
            status.visibility = View.GONE
        } else {
            statusSticky = sticky
            status.animate().cancel()
            status.alpha = 1f
            status.text = text
            status.visibility = View.VISIBLE
            if (!sticky) {
                status.postDelayed({
                    if (!isFinishing && token == statusToken && !statusSticky) {
                        status.animate().alpha(0f).setDuration(220)
                            .withEndAction { status.visibility = View.GONE }.start()
                    }
                }, 5000)
            }
        }
    }

    private fun flash(text: String) {
        hint.text = text
        hint.visibility = View.VISIBLE
        hint.animate().cancel()
        hint.alpha = 1f
        hint.postDelayed({
            if (!isFinishing) hint.animate().alpha(0f).setDuration(220)
                .withEndAction { hint.visibility = View.GONE }.start()
        }, 1400)
    }

    /** 角落 `scrim_pill` 轻提示：自动切换到更稳线路等无感提示，不遮挡画面中央。 */
    private fun cornerFlash(text: String) {
        if (panel != null) return
        val token = Any()
        cornerHint.tag = token
        cornerHint.text = text
        cornerHint.visibility = View.VISIBLE
        cornerHint.animate().cancel()
        cornerHint.alpha = 0f
        cornerHint.animate().alpha(1f).setDuration(180).start()
        cornerHint.postDelayed({
            if (isFinishing || cornerHint.tag !== token) return@postDelayed
            cornerHint.animate().alpha(0f).setDuration(260)
                .withEndAction {
                    if (cornerHint.tag === token) cornerHint.visibility = View.GONE
                }.start()
        }, 3200)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        panel?.let { p ->
            if (p.onKey(event)) return true
            if (!p.holdsFocus(currentFocus) && event.action == KeyEvent.ACTION_DOWN) p.grabFocus(3)
        }
        if (event.action == KeyEvent.ACTION_DOWN) showControls()
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (event.repeatCount == 0) switchTo(index + 1)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (event.repeatCount == 0) switchTo(index - 1)
                    return true
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && pendingAutoNext) {
                cancelPendingAutoNext()
                say(null)
                flash(getString(R.string.player_next_cancelled))
                return true
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (event.repeatCount == 0) togglePlay()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    val focused = currentFocus
                    val onControl = focused === pick || focused === prevEp ||
                        focused === nextEp || focused === speedChip ||
                        focused === aspectChip || focused === introChip
                    if (!onControl) {
                        if (event.repeatCount == 0) togglePlay()
                        return true
                    }
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && panel == null) {
            val onContent = currentFocus == null || currentFocus === view
            if (onContent) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        showControls()
                        val target = preferredBottomFocus()
                        target.post { if (!target.requestFocus()) target.requestFocusFromTouch() }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        showControls()
                        findTimeBar(view)?.post {
                            val bar = findTimeBar(view) ?: return@post
                            if (!bar.requestFocus()) bar.requestFocusFromTouch()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND,
                    KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> {
                        seekBy(-SEEK_STEP); return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                    KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> {
                        seekBy(SEEK_STEP); return true
                    }
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            currentFocus is androidx.media3.ui.DefaultTimeBar
        ) {
            preferredBottomFocus().requestFocus()
            showControls()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun cancelPendingAutoNext() {
        pendingAutoNext = false
        view.removeCallbacks(autoNextRunnable)
    }

    private fun applySpeed() {
        player?.setPlaybackSpeed(speedValues[speedAt])
        speedChip.text = getString(R.string.player_speed, speedLabels[speedAt])
        PlayPrefs.saveSpeed(this, speedValues[speedAt])
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun applyAspect() {
        view.resizeMode = aspectModes[aspectAt]
        aspectChip.text = getString(R.string.player_aspect_label, getString(aspectLabelRes[aspectAt]))
        PlayPrefs.saveAspectMode(this, aspectAt)
    }

    private fun readEpisodes(intent: Intent): List<Pair<String, String>> {
        val names = intent.getStringArrayListExtra(EXTRA_NAMES)
            ?: intent.getStringArrayExtra(EXTRA_NAMES)?.toList()
        val urls = intent.getStringArrayListExtra(EXTRA_URLS)
            ?: intent.getStringArrayExtra(EXTRA_URLS)?.toList()
        return (names ?: emptyList()).zip(urls ?: emptyList())
    }

    private fun tuneSeekStep() {
        val bar = findTimeBar(view) ?: return
        runCatching { bar.setKeyTimeIncrement(10_000L) }
    }

    private fun findTimeBar(root: View): androidx.media3.ui.DefaultTimeBar? {
        if (root is androidx.media3.ui.DefaultTimeBar) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findTimeBar(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun refreshOverlayText() {
        val epInfo = getString(R.string.player_ep_of, index + 1, episodes.size)
        val sourceParts = buildList {
            if (site.isNotBlank()) add(site)
            if (lockedSource) add("已锁")
        }.joinToString(" · ")
        overlay.text = if (sourceParts.isBlank()) {
            "$show · $epInfo"
        } else {
            "$show · $epInfo · $sourceParts"
        }
    }

    private fun play(at: Int, fromMs: Long, resetTried: Boolean = true) {
        val exo = player ?: return
        val (_, url) = episodes.getOrNull(at) ?: run {
            say(getString(R.string.player_failed))
            return
        }
        if (!url.contains(".m3u8")) {
            say(getString(R.string.player_failed))
            return
        }

        view.removeCallbacks(autoNextRunnable)
        pendingAutoNext = false
        if (at != index) remember()
        index = at
        recorded = false
        retries = 0
        val introMs = if (fromMs <= 0L && episodes.size > 1) PlayPrefs.introSkipMs(this, show) else 0L
        pendingIntroSkip = introMs > 0L
        lastKnownPosMs = fromMs.coerceAtLeast(0L)
        if (resetTried) triedSources.clear()

        // 立刻将当前已知全部可播源喂给 HlsArbiter，不再每次等 ShowProbe 重搜全网
        seedArbiterForEpisode(at, url)

        refreshOverlayText()
        overlay.animate().cancel()
        overlay.alpha = 1f
        say(if (fromMs > 0) getString(R.string.player_from_last)
        else getString(R.string.player_loading))

        exo.setMediaItem(MediaItem.fromUri(ConfigServer.streamUrl(show, at, url)))
        exo.prepare()
        if (fromMs > 0) exo.seekTo(fromMs)
        exo.playWhenReady = true
        updateEpBar()
        rememberResume(fromMs)
    }

    private fun remember() {
        val exo = player ?: return
        if (recorded) return
        val ms = exo.currentPosition
        if (ms > 0 && exo.duration > 0 && ms >= exo.duration - 3000) {
            return
        }
        Progress.save(this, show, index, ms)
        rememberResume(ms)
        recorded = true
    }

    private fun rememberResume(position: Long = 0L) {
        if (show.isBlank() || episodes.isEmpty()) return
        val at = if (position > 0) position else player?.currentPosition ?: 0L
        Resumes.save(
            this,
            Resume(
                show = show,
                site = site,
                pic = pic,
                index = index,
                positionMs = at,
                episodes = episodes,
                savedAt = System.currentTimeMillis(),
            ),
        )
    }

    override fun onStart() {
        super.onStart()
        player?.playWhenReady = true
    }

    override fun onPause() {
        super.onPause()
        view.keepScreenOn = false
        remember()
        player?.playWhenReady = false
    }

    override fun onStop() {
        super.onStop()
        view.keepScreenOn = false
        player?.playWhenReady = false
    }

    override fun onDestroy() {
        view.keepScreenOn = false
        scope.cancel()
        view.removeCallbacks(bufferTimer)
        view.removeCallbacks(autoNextRunnable)
        remember()
        player?.release()
        player = null
        view.player = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AerialPlay"
        private const val MAX_RETRY = 2
        private const val BUFFER_FAILOVER_MS = 8_000L
        private const val SEEK_STEP = 10_000L
        private const val EXTRA_SHOW = "show"
        private const val EXTRA_KEY = "showKey"
        private const val EXTRA_SITE = "site"
        private const val EXTRA_SITE_KEY = "siteKey"
        private const val EXTRA_PIC = "pic"
        private const val EXTRA_NAMES = "names"
        private const val EXTRA_URLS = "urls"
        private const val EXTRA_INDEX = "index"
        private const val EXTRA_START = "start"
        private const val EXTRA_LOCKED = "locked"

        fun intent(
            context: Context,
            show: String,
            site: String,
            siteKey: String = "",
            showKey: String = "",
            pic: String = "",
            episodes: List<Pair<String, String>>,
            index: Int,
            startMs: Long = 0L,
            locked: Boolean = false,
        ): Intent = Intent(context, PlayerActivity::class.java)
            .putExtra(EXTRA_SHOW, show)
            .putExtra(EXTRA_KEY, showKey)
            .putExtra(EXTRA_SITE, site)
            .putExtra(EXTRA_SITE_KEY, siteKey)
            .putExtra(EXTRA_PIC, pic)
            .putStringArrayListExtra(EXTRA_NAMES, ArrayList(episodes.map { it.first }))
            .putStringArrayListExtra(EXTRA_URLS, ArrayList(episodes.map { it.second }))
            .putExtra(EXTRA_INDEX, index)
            .putExtra(EXTRA_START, startMs)
            .putExtra(EXTRA_LOCKED, locked)
    }
}
