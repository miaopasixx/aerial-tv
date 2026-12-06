package app.orchard.tv.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.orchard.tv.system.EpisodeSource
import app.orchard.tv.system.MacCms
import app.orchard.tv.system.QuickRace
import app.orchard.tv.system.SiteHealthStore
import app.orchard.tv.system.SourceCatalog
import app.orchard.tv.system.StreamVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 详情页：这部片是什么 + 无感优选默认源 + 源列表 + 每一集。
 *
 * 第一阶段优化：
 * 1. 0ms 按 [SiteHealthStore] + 上次记忆 + 集数完整度立即确定可播放默认源，顶部展示醒目主按钮；
 * 2. 后台并发执行两段式探测：先跑 1~2.5s [QuickRace] 极速初筛并按需无感切优，再做低开销三点精验；
 * 3. `onStop()` 立即取消所有测速协程并断开网络套接字，绝不与 `PlayerActivity` 抢带宽；
 * 4. 支持「重测本页源」与「锁定此源」（按钮或长按源卡片），补齐顶栏焦点闭环。
 */
class DetailActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var probeJob: Job? = null

    private lateinit var poster: ImageView
    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var preferStatus: TextView
    private lateinit var synopsis: TextView
    private lateinit var stars: TextView
    private lateinit var resume: TextView
    private lateinit var lockToggle: TextView
    private lateinit var sourceLabel: TextView
    private lateinit var sourceBox: LinearLayout
    private lateinit var back: TextView
    private lateinit var retestBtn: TextView
    private lateinit var sortToggle: TextView
    private lateinit var favToggle: TextView
    private lateinit var epLabel: TextView
    private lateinit var epStatus: TextView
    private lateinit var epBox: LinearLayout

    private var show: Show? = null
    private var source: MacCms.Hit? = null
    private var episodes: List<EpisodeSource.Episode> = emptyList()
    private var sort = Sort.SMART
    private var manualPick = false
    private var lockedSite: String? = null
    private var racing = false
    private var supplementDone = false
    private var supplementJob: Job? = null

    private val rows = HashMap<String, View>()
    private val sourceRows = ArrayList<List<View>>()
    private val tileRows = ArrayList<List<TextView>>()
    private val verdicts = HashMap<String, StreamVerdict.Verdict>()
    private val testing = HashSet<String>()
    private val unplayable = HashSet<String>()

    private enum class Sort { SMART, EPISODES, SPEED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)
        Glass.requestWindowBlur(this)
        poster = findViewById(R.id.poster)
        title = findViewById(R.id.title)
        meta = findViewById(R.id.meta)
        preferStatus = findViewById(R.id.preferStatus)
        synopsis = findViewById(R.id.synopsis)
        stars = findViewById(R.id.stars)
        resume = findViewById(R.id.resume)
        lockToggle = findViewById(R.id.lockToggle)
        sourceLabel = findViewById(R.id.sourceLabel)
        sourceBox = findViewById(R.id.sourceList)
        back = findViewById(R.id.back)
        retestBtn = findViewById(R.id.retestBtn)
        sortToggle = findViewById(R.id.sortToggle)
        favToggle = findViewById(R.id.favToggle)
        applySourceHint()
        epLabel = findViewById(R.id.epLabel)
        epStatus = findViewById(R.id.epStatus)
        epBox = findViewById(R.id.epList)

        back.setOnClickListener { finish() }
        sortToggle.setOnClickListener { cycleSort() }
        favToggle.setOnClickListener { toggleFavorite() }
        lockToggle.setOnClickListener { toggleLockCurrent() }
        retestBtn.setOnClickListener { retestAll() }

        val key = intent.getStringExtra(EXTRA_KEY).orEmpty()
        val loaded = Shows.get(key)
        if (loaded == null) {
            finish()
            return
        }
        show = loaded
        bind(loaded)
    }

    private fun releaseDetailViews() {
        epBox.removeAllViews()
        sourceBox.removeAllViews()
        tileRows.clear()
        sourceRows.clear()
    }

    private fun rebuildDetailViews() {
        renderSources()
        renderEpisodes(episodes)
    }

    private fun bind(loaded: Show) {
        title.text = loaded.name
        meta.text = if (loaded.meta().isBlank()) {
            getString(R.string.card_eps, loaded.maxEpisodes)
        } else {
            loaded.meta() + " · " + getString(R.string.card_eps, loaded.maxEpisodes)
        }
        synopsis.text = loaded.content.ifBlank { getString(R.string.detail_synopsis_none) }
        synopsis.setOnClickListener {
            val open = synopsis.maxLines != Int.MAX_VALUE
            synopsis.maxLines = if (open) Int.MAX_VALUE else 3
            synopsis.ellipsize = if (open) null else android.text.TextUtils.TruncateAt.END
        }
        synopsis.setOnFocusChangeListener { _, has ->
            synopsis.setTextColor(getColor(if (has) R.color.label else R.color.label_dim))
        }

        val cast = listOf(
            getString(R.string.detail_director) + "：" + loaded.director,
            getString(R.string.detail_stars) + "：" + loaded.actor,
        ).filter { it.substringAfter("：").isNotBlank() }.joinToString("   ·   ")
        stars.text = cast
        stars.visibility = if (cast.isBlank()) View.GONE else View.VISIBLE

        Poster.bind(poster, loaded.pic, poster.width, loaded.name)

        lockedSite = PlayPrefs.lockedSite(this, loaded.name)
        val cached = SourceVerdictCache.get(loaded.key)
        if (cached != null) {
            verdicts.putAll(cached.verdicts)
            unplayable.addAll(cached.unplayable)
        }

        sourceLabel.text = getString(R.string.detail_sources_title, loaded.playableSourceCount)
        updateSortToggle()
        updateFavToggle()

        val initial = chooseInitialSource(loaded)
        if (initial != null) {
            pickSource(initial, jumpToEpisodes = false, userAction = false)
        }
        renderSources()
        showResume()
        updateLockToggle()
        updatePreferStatus()

        if (initial != null) {
            // 0ms 即有可用默认源与主操作按钮，无需干等测速
            sourceBox.post { focusRow(resume.takeIf { it.isShown } ?: rows[initial.key]) }
        }
    }

    private fun chooseInitialSource(loaded: Show): MacCms.Hit? {
        val hits = loaded.hits
        if (hits.isEmpty()) return null
        lockedSite?.let { locked ->
            hits.firstOrNull { it.site == locked }?.let { return it }
        }
        val remembered = Progress.site(this, loaded.name)
        val maxEps = hits.maxOfOrNull { Episodes.tidyEpisodes(it.episodes).size }?.coerceAtLeast(1) ?: 1
        return hits.maxByOrNull { hit ->
            val playable = if (hit.playable) 1000.0 else 0.0
            val health = SiteHealthStore.score(this, hit.siteKey())
            val remBonus = if (hit.site == remembered && health >= 30.0) 18.0 else 0.0
            val eps = Episodes.tidyEpisodes(hit.episodes).size
            val completeness = (eps.toDouble() / maxEps.toDouble()) * 25.0
            val verdictBonus = when (verdicts[hit.key]?.grade) {
                StreamVerdict.Grade.GREEN -> 40.0
                StreamVerdict.Grade.AMBER -> 10.0
                StreamVerdict.Grade.RED -> -40.0
                null -> 0.0
            }
            playable + health + remBonus + completeness + verdictBonus
        }
    }

    /** 顶栏主 CTA：「▶ 接着看第 N 集 · 12:34」或「▶ 立即播放」。 */
    private fun showResume() {
        val loaded = show ?: return
        val last = Progress.lastEpisode(this, loaded.name)
        if (last >= 0 && last < episodes.size) {
            val at = Progress.position(this, loaded.name, last)
            resume.text = if (at > 0) {
                getString(R.string.detail_resume, last + 1, clock(at))
            } else {
                getString(R.string.detail_resume_start, last + 1)
            }
            resume.setOnClickListener { play(last, at) }
        } else {
            resume.text = getString(R.string.detail_play_now)
            resume.setOnClickListener {
                val playAt = episodes.indexOfFirst { it.url.contains(".m3u8", ignoreCase = true) }
                    .let { if (it >= 0) it else 0 }
                play(playAt, 0L)
            }
        }
        resume.visibility = View.VISIBLE
    }

    private fun updatePreferStatus() {
        val loaded = show ?: return
        val current = source ?: return
        val playableCount = loaded.playableSourceCount
        val v = verdicts[current.key]
        val speedNote = v?.reason?.takeIf { it.isNotBlank() }
        val isLocked = lockedSite == current.site
        preferStatus.text = when {
            isLocked && speedNote != null -> getString(R.string.detail_prefer_locked, current.site, speedNote)
            isLocked -> getString(R.string.detail_prefer_locked_plain, current.site, playableCount)
            racing -> getString(R.string.detail_prefer_racing, current.site)
            speedNote != null -> getString(R.string.detail_prefer_ready, current.site, speedNote, playableCount)
            else -> getString(R.string.detail_prefer_default, current.site, playableCount)
        }
    }

    // ---------- 源列表 ----------

    private fun sortedHits(): List<MacCms.Hit> {
        val list = show?.hits ?: return emptyList()
        val maxEps = list.maxOfOrNull { Episodes.tidyEpisodes(it.episodes).size }?.coerceAtLeast(1) ?: 1
        return when (sort) {
            Sort.SMART -> list.sortedByDescending { hit ->
                val playable = if (hit.playable) 1000.0 else 0.0
                val health = SiteHealthStore.score(this, hit.siteKey())
                val eps = Episodes.tidyEpisodes(hit.episodes).size
                val completeness = (eps.toDouble() / maxEps.toDouble()) * 25.0
                val lockBonus = if (hit.site == lockedSite) 200.0 else 0.0
                val gradeBonus = when (verdicts[hit.key]?.grade) {
                    StreamVerdict.Grade.GREEN -> 45.0
                    StreamVerdict.Grade.AMBER -> 12.0
                    StreamVerdict.Grade.RED -> -45.0
                    null -> 0.0
                }
                playable + lockBonus + health + completeness + gradeBonus
            }
            Sort.EPISODES -> list.sortedWith(
                compareByDescending<MacCms.Hit> { Episodes.tidyEpisodes(it.episodes).size }
                    .thenByDescending { it.match }
            )
            Sort.SPEED -> list.sortedWith(
                compareByDescending<MacCms.Hit> { verdicts[it.key]?.grade == StreamVerdict.Grade.GREEN }
                    .thenByDescending { verdicts[it.key]?.floor ?: -1.0 }
                    .thenByDescending { SiteHealthStore.score(this, it.siteKey()) }
                    .thenByDescending { Episodes.tidyEpisodes(it.episodes).size }
            )
        }
    }

    private fun renderSources() {
        sourceBox.removeAllViews()
        sourceBox.clipChildren = false
        rows.clear()
        sourceRows.clear()
        // 没有 m3u8 剧集的源根本点不开（MacCms.Hit.playable），摆成卡片只会让人白试一次，
        // 还会让标题里的源数和面板里的格子数对不上。这里只排能播的，其余折叠成一行说明。
        val allHits = sortedHits()
        val hits = allHits.filter { it.playable }
        val hiddenCount = allHits.size - hits.size
        var start = 0
        while (start < hits.size) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
            }
            val cells = ArrayList<View>()
            for (c in 0 until SOURCE_COLUMNS) {
                val at = start + c
                if (at < hits.size) {
                    val hit = hits[at]
                    val card = layoutInflater.inflate(R.layout.row_source, line, false)
                    card.id = View.generateViewId()
                    bindSource(card, hit)
                    card.setOnClickListener {
                        manualPick = true
                        pickSource(hit, jumpToEpisodes = true, userAction = true)
                    }
                    card.setOnLongClickListener {
                        lockSource(hit)
                        true
                    }
                    // 遥控器长按 OK 锁定此源（防抬起误触发点击）
                    var longFired = false
                    card.setOnKeyListener { v, code, event ->
                        if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER) {
                            return@setOnKeyListener false
                        }
                        when (event.action) {
                            KeyEvent.ACTION_DOWN -> {
                                if (event.repeatCount >= 1 && !longFired) {
                                    longFired = true
                                    v.performLongClick()
                                }
                                true
                            }
                            KeyEvent.ACTION_UP -> {
                                if (!longFired) v.performClick()
                                longFired = false
                                true
                            }
                            else -> false
                        }
                    }
                    card.setOnFocusChangeListener { v, has ->
                        v.elevation = if (has) v.resources.displayMetrics.density * 6f else 0f
                        val canPlay = hit.playable && hit.key !in unplayable
                        v.alpha = if (has || canPlay) 1f else 0.52f
                    }
                    line.addView(card, cellParams())
                    cells += card
                    rows[hit.key] = card
                } else {
                    line.addView(View(this), cellParams())
                }
            }
            sourceBox.addView(line)
            sourceRows += cells
            start += SOURCE_COLUMNS
        }
        if (hiddenCount > 0) {
            sourceBox.addView(
                TextView(this).apply {
                    text = getString(R.string.detail_sources_hidden, hiddenCount)
                    setTextColor(getColor(R.color.light_label_mute))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    includeFontPadding = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8) }
                },
            )
        }
        linkSourceFocus()
        linkEpisodesToSource()
    }

    private fun bindSource(card: View, hit: MacCms.Hit) {
        card.findViewById<TextView>(R.id.site).text = hit.site
        // 卡片代表的是站点。parseEpisodes 只取一个播放组（有的组只有 1 集），
        // 直接显示会让每张卡都写「1 集」而页头写「69 集」，用户以为这站只有一集。
        // 站点真实集数以 show.maxEpisodes 为准，取两者较大者。
        val epsShown = maxOf(
            Episodes.tidyEpisodes(hit.episodes).size,
            show?.maxEpisodes ?: 1,
        )
        card.findViewById<TextView>(R.id.meta).text =
            getString(R.string.row_meta, epsShown)

        val active = hit.key == source?.key
        val locked = hit.site == lockedSite
        val canPlay = hit.playable && hit.key !in unplayable
        card.alpha = if (canPlay || card.hasFocus()) 1f else 0.52f
        val currentView = card.findViewById<TextView>(R.id.current)
        if (locked) {
            currentView.setText(R.string.row_locked)
            currentView.setTextColor(getColor(R.color.light_amber))
            currentView.visibility = View.VISIBLE
        } else if (active) {
            currentView.setText(R.string.row_current)
            currentView.setTextColor(getColor(R.color.light_brand))
            currentView.visibility = View.VISIBLE
        } else {
            currentView.visibility = View.GONE
        }
        card.isSelected = active

        val badge = card.findViewById<TextView>(R.id.badge)
        val check = card.findViewById<TextView>(R.id.check)
        val verdict = verdicts[hit.key]
        // 徽标三件套：文案、字色、浅底。以前是「纯色块 + 白字」，在白卡上像一排贴纸；
        // 浅底 + 深字才像标注，也不会跟「当前」两个字抢视线。
        val (label, tone, wash) = when {
            hit.key in unplayable ->
                Triple(R.string.verdict_parsing, R.color.light_label_mute, R.color.light_surface_alt)
            hit.key in testing ->
                Triple(R.string.verdict_testing, R.color.light_amber, R.color.light_amber_wash)
            verdict?.grade == StreamVerdict.Grade.GREEN ->
                Triple(R.string.verdict_green, R.color.light_green, R.color.light_green_wash)
            verdict?.grade == StreamVerdict.Grade.AMBER ->
                Triple(R.string.verdict_amber, R.color.light_amber, R.color.light_amber_wash)
            verdict?.grade == StreamVerdict.Grade.RED ->
                Triple(R.string.verdict_red, R.color.light_red, R.color.light_red_wash)
            else ->
                Triple(R.string.verdict_unknown, R.color.light_label_mute, R.color.light_surface_alt)
        }
        badge.setText(label)
        badge.setTextColor(getColor(tone))
        badge.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(wash))

        val healthFallback = SiteHealthStore.summary(this, hit.siteKey())?.let { sum ->
            if (sum.avgKbps > 0) "历史 ${StreamVerdict.speed(sum.avgKbps)}" else ""
        }.orEmpty()
        val note = when {
            hit.key in unplayable -> getString(R.string.row_not_m3u8)
            hit.key in testing -> ""
            verdict != null -> verdict.reason
            else -> healthFallback
        }
        check.text = note
        check.setTextColor(
            getColor(
                when (verdict?.grade) {
                    StreamVerdict.Grade.GREEN -> R.color.light_label
                    StreamVerdict.Grade.AMBER -> R.color.light_amber
                    StreamVerdict.Grade.RED -> R.color.light_red
                    else -> R.color.light_label_mute
                },
            ),
        )
        check.visibility = if (note.isBlank()) View.GONE else View.VISIBLE
    }

    private fun focusRow(row: View?, attempt: Int = 0) {
        if (row == null) return
        if (!hasWindowFocus()) {
            if (attempt < 20) sourceBox.post { focusRow(row, attempt + 1) }
            return
        }
        if (!row.requestFocus()) row.requestFocusFromTouch()
    }

    private fun focusCell(cell: View?, attempt: Int = 0) {
        if (cell == null) return
        if (!hasWindowFocus()) {
            if (attempt < 20) epBox.post { focusCell(cell, attempt + 1) }
            return
        }
        if (!cell.requestFocus()) cell.requestFocusFromTouch()
    }

    /** 完整 D-pad 焦点闭环：顶栏（返回/追剧/播放/锁定）↔ 简介 ↔ 源控制行（重测/排序）↔ 源网格 ↔ 剧集网格。 */
    private fun linkSourceFocus() {
        val firstRow = sourceRows.firstOrNull()
        val firstSource = firstRow?.firstOrNull()

        // 顶栏四按钮左右闭环 & 向下进入简介
        back.nextFocusLeftId = back.id
        back.nextFocusRightId = favToggle.id
        back.nextFocusDownId = synopsis.id
        back.nextFocusUpId = back.id

        favToggle.nextFocusLeftId = back.id
        favToggle.nextFocusRightId = resume.id
        favToggle.nextFocusDownId = synopsis.id
        favToggle.nextFocusUpId = favToggle.id

        resume.nextFocusLeftId = favToggle.id
        resume.nextFocusRightId = lockToggle.id
        resume.nextFocusDownId = synopsis.id
        resume.nextFocusUpId = resume.id

        lockToggle.nextFocusLeftId = resume.id
        lockToggle.nextFocusRightId = lockToggle.id
        lockToggle.nextFocusDownId = synopsis.id
        lockToggle.nextFocusUpId = lockToggle.id

        // 简介 ↔ 顶栏 / 源控制行 / 源首卡
        synopsis.nextFocusUpId = resume.id
        synopsis.nextFocusDownId = firstSource?.id ?: retestBtn.id
        synopsis.nextFocusRightId = retestBtn.id
        synopsis.nextFocusLeftId = back.id

        // 重测 / 排序 ↔ 顶栏 / 简介 / 源首排
        retestBtn.nextFocusLeftId = synopsis.id
        retestBtn.nextFocusRightId = sortToggle.id
        retestBtn.nextFocusUpId = lockToggle.id
        retestBtn.nextFocusDownId = firstRow?.getOrNull(1)?.id ?: firstSource?.id ?: View.NO_ID

        sortToggle.nextFocusLeftId = retestBtn.id
        sortToggle.nextFocusRightId = sortToggle.id
        sortToggle.nextFocusUpId = lockToggle.id
        sortToggle.nextFocusDownId = firstRow?.lastOrNull()?.id ?: firstSource?.id ?: View.NO_ID

        // 源二维网格
        sourceRows.forEachIndexed { r, line ->
            line.forEachIndexed { c, card ->
                card.nextFocusLeftId = line.getOrNull(c - 1)?.id ?: card.id
                card.nextFocusRightId = line.getOrNull(c + 1)?.id ?: card.id
                card.nextFocusUpId = sourceRows.getOrNull(r - 1)?.getOrNull(c)?.id
                    ?: when (c) {
                        0 -> synopsis.id
                        1 -> retestBtn.id
                        else -> sortToggle.id
                    }
                card.nextFocusDownId = sourceRows.getOrNull(r + 1)?.getOrNull(c)?.id
                    ?: sourceRows.getOrNull(r + 1)?.lastOrNull()?.id
                    ?: card.id
            }
        }
    }

    private fun linkEpisodesToSource() {
        val row = source?.let { rows[it.key] } ?: sourceRows.firstOrNull()?.firstOrNull() ?: return
        tileRows.forEachIndexed { r, line ->
            line.forEachIndexed { c, cell ->
                cell.nextFocusLeftId = line.getOrNull(c - 1)?.id ?: View.NO_ID
                cell.nextFocusRightId = line.getOrNull(c + 1)?.id ?: View.NO_ID
                cell.nextFocusUpId = tileRows.getOrNull(r - 1)?.getOrNull(c)?.id
                    ?: if (r == 0) row.id else View.NO_ID
                cell.nextFocusDownId = tileRows.getOrNull(r + 1)?.getOrNull(c)?.id
                    ?: tileRows.getOrNull(r + 1)?.lastOrNull()?.id
                    ?: View.NO_ID
            }
        }
        val firstTile = tileRows.firstOrNull()?.firstOrNull()
        if (firstTile != null) {
            sourceRows.forEachIndexed { r, line ->
                line.forEach { card ->
                    if (r == sourceRows.lastIndex || card.nextFocusDownId == View.NO_ID) {
                        card.nextFocusDownId = firstTile.id
                    }
                }
            }
            row.nextFocusDownId = firstTile.id
        }
    }

    private fun pickSource(hit: MacCms.Hit, jumpToEpisodes: Boolean, userAction: Boolean) {
        source = hit
        if (userAction) {
            show?.let { Progress.saveSite(this, it.name, hit.site) }
        }
        rows.forEach { (key, row) -> bindSource(row, showHit(key)) }
        episodes = Episodes.tidyEpisodes(hit.episodes)
        epLabel.text = getString(R.string.detail_eps_from, episodes.size, hit.site)
        renderEpisodes(episodes)
        epStatus.text = if (hit.episodes.any { it.url.contains(".m3u8", ignoreCase = true) }) {
            getString(R.string.eps_pick_first)
        } else {
            getString(R.string.eps_none_playable)
        }
        showResume()
        updateLockToggle()
        updatePreferStatus()
        if (jumpToEpisodes) {
            epBox.post { focusCell(tileRows.firstOrNull()?.firstOrNull()) }
        }
    }

    private fun showHit(key: String): MacCms.Hit =
        show?.hits?.firstOrNull { it.key == key } ?: MacCms.Hit(
            key, key, "", "", "", "", "", "", "", "", "", "", "", emptyList(), 0,
        )

    // ---------- 剧集表 ----------

    private fun renderEpisodes(list: List<EpisodeSource.Episode>) {
        epBox.removeAllViews()
        epBox.clipChildren = false
        tileRows.clear()
        if (list.isEmpty()) {
            linkEpisodesToSource()
            return
        }
        if (list.none { it.url.contains(".m3u8", ignoreCase = true) }) {
            epBox.addView(hintTile(getString(R.string.eps_not_direct_hint)))
            linkEpisodesToSource()
            return
        }
        val last = show?.let { Progress.lastEpisode(this, it.name) } ?: -1
        val columns = columnsFor(list)
        var start = 0
        while (start < list.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
            }
            val cells = ArrayList<TextView>()
            for (c in 0 until columns) {
                val at = start + c
                if (at < list.size) {
                    val cell = layoutInflater.inflate(R.layout.row_episode, row, false) as TextView
                    cell.id = View.generateViewId()
                    cell.text = list[at].label
                    cell.isSelected = at == last
                    cell.setTextColor(getColorStateList(R.color.tile_text))
                    cell.setOnClickListener { play(at, 0L) }
                    row.addView(cell, cellParams())
                    cells += cell
                } else {
                    row.addView(View(this), cellParams())
                }
            }
            epBox.addView(row)
            tileRows += cells
            start += columns
        }
        linkEpisodesToSource()
    }

    private fun hintTile(text: String): View = TextView(this).apply {
        this.text = text
        setTextColor(getColor(R.color.label_mute))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setBackgroundResource(R.drawable.card_bg)
        val padV = dp(16)
        setPadding(dp(18), padV, dp(18), padV)
    }

    private fun cellParams(): LinearLayout.LayoutParams {
        val params = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        val pad = dp(8)
        params.marginStart = 0
        params.marginEnd = pad
        params.bottomMargin = pad
        return params
    }

    private fun columnsFor(list: List<EpisodeSource.Episode>): Int {
        val longest = list.maxOfOrNull { it.label.length } ?: 2
        return when {
            longest <= 3 -> 10
            longest <= 5 -> 8
            longest <= 8 -> 5
            longest <= 12 -> 4
            else -> 3
        }
    }

    // ---------- 两段式极速探测 ----------

    private fun startProbingIfNeeded(loaded: Show, force: Boolean = false) {
        if (!force && probeJob?.isActive == true) return
        val cached = if (force) null else SourceVerdictCache.get(loaded.key)
        if (cached != null && cached.complete) return

        probeJob?.cancel()
        probeJob = scope.launch {
            try {
                // 第一段：并发极速初筛（1~2.5s 目标）
                val pendingQuick = loaded.hits.filter { hit ->
                    if (!hit.playable) {
                        unplayable.add(hit.key)
                        refresh(hit)
                        false
                    } else {
                        hit.key !in verdicts && hit.key !in unplayable
                    }
                }
                if (pendingQuick.isNotEmpty()) {
                    racing = true
                    updatePreferStatus()
                    val remembered = Progress.site(this@DetailActivity, loaded.name)
                    val candidates = pendingQuick.mapNotNull { hit ->
                        val ep = hit.episodes.firstOrNull { it.url.contains(".m3u8", ignoreCase = true) }
                            ?: return@mapNotNull null
                        QuickRace.Candidate(
                            key = hit.siteKey(),
                            site = hit.key,
                            url = ep.url,
                            episodes = Episodes.tidyEpisodes(hit.episodes).size,
                            remembered = hit.site == remembered,
                        )
                    }
                    candidates.take(6).forEach { c ->
                        testing.add(c.site)
                        showHitByKey(c.site)?.let { refresh(it) }
                    }
                    val hitByKey = pendingQuick.associateBy { it.key }
                    val raceResult = QuickRace.race(
                        context = this@DetailActivity,
                        candidates = candidates,
                        concurrency = 4,
                        maxCandidates = 6,
                        budgetMs = QUICK_RACE_BUDGET_MS,
                        stopOnGreen = false,
                        onOutcome = { outcome ->
                            withContext(Dispatchers.Main) {
                                val hitKey = outcome.candidate.site
                                testing.remove(hitKey)
                                if (outcome.verdict.checks.isNotEmpty() || outcome.verdict.grade == StreamVerdict.Grade.RED) {
                                    verdicts[hitKey] = outcome.verdict
                                }
                                // 不逐条 refresh：每来一个结果就重渲整列源卡，徽标会「测速中→稳→待验」
                                // 随机乱跳，看着像 bug。赛跑期间保持「测速中」，结束后统一刷新一次。
                                SourceVerdictCache.put(
                                    loaded.key,
                                    SourceVerdictCache.Snapshot(verdicts.toMap(), unplayable.toSet(), complete = false),
                                )
                                maybePromoteWinner(loaded, outcome)
                            }
                        },
                    )
                    testing.clear()
                    racing = false
                    raceResult.winner?.let { maybePromoteWinner(loaded, it) }
                    updatePreferStatus()
                    pendingQuick.forEach { refresh(it) }
                }

                // 第二段：后台轻量补全剩余源 & 对已有「初筛」做更稳三点确认（只在停留详情页时跑）。
                // 只对前 3 个源做：9 个源串行各 10 秒，徽标要挂一分多钟，看着像卡死；
                // 并发跑，总共约 10 秒，其余源保持诚实的「待验」。
                coroutineScope {
                    sortedHits().take(3).map { hit ->
                        async<Unit> {
                            if (!isActive) return@async
                            val existing = verdicts[hit.key]
                            if (hit.key in unplayable) return@async
                            if (existing != null && !existing.quick) return@async
                            deepCheck(hit)
                            SourceVerdictCache.put(
                                loaded.key,
                                SourceVerdictCache.Snapshot(verdicts.toMap(), unplayable.toSet(), complete = false),
                            )
                        }
                    }.awaitAll()
                }
                if (isActive) {
                    SourceVerdictCache.put(
                        loaded.key,
                        SourceVerdictCache.Snapshot(verdicts.toMap(), unplayable.toSet(), complete = true),
                    )
                }
            } catch (_: CancellationException) {
                testing.clear()
                racing = false
            }
        }
    }

    private fun maybePromoteWinner(loaded: Show, outcome: QuickRace.Outcome) {
        if (manualPick || lockedSite != null) return
        val winnerHit = loaded.hits.firstOrNull { it.key == outcome.candidate.site } ?: return
        val cur = source ?: return
        val curVerdict = verdicts[cur.key]
        val curRank = gradeRank(curVerdict?.grade)
        val newRank = gradeRank(outcome.verdict.grade)
        val curEps = Episodes.tidyEpisodes(cur.episodes).size
        val newEps = Episodes.tidyEpisodes(winnerHit.episodes).size
        val shouldSwitch = when {
            cur.key == winnerHit.key -> false
            curVerdict?.grade == StreamVerdict.Grade.RED && newRank >= 1 -> true
            curRank < 2 && newRank == 2 && newEps * 10 >= curEps * 8 -> true
            else -> false
        }
        if (shouldSwitch) {
            Log.i(TAG, "QuickRace promoted ${winnerHit.site} (${outcome.verdict.reason}) over ${cur.site}")
            pickSource(winnerHit, jumpToEpisodes = false, userAction = false)
        } else {
            updatePreferStatus()
        }
    }

    private fun gradeRank(g: StreamVerdict.Grade?): Int = when (g) {
        StreamVerdict.Grade.GREEN -> 2
        StreamVerdict.Grade.AMBER -> 1
        StreamVerdict.Grade.RED -> 0
        null -> 1
    }

    private suspend fun deepCheck(hit: MacCms.Hit) {
        val ep = hit.episodes.firstOrNull { it.url.contains(".m3u8", ignoreCase = true) }
        if (ep == null) {
            unplayable.add(hit.key)
            refresh(hit)
            return
        }
        testing.add(hit.key)
        refresh(hit)
        if (hit.key == source?.key) epStatus.text = getString(R.string.eps_checking, hit.site)
        val verdict = withContext(Dispatchers.IO) {
            runCatching {
                StreamVerdict.check(ep.url, count = 3, rounds = 1, budgetMs = DEEP_BUDGET_MS)
            }.getOrNull()
        }
        testing.remove(hit.key)
        if (hit.key == source?.key) {
            epStatus.text = if (hit.episodes.any { it.url.contains(".m3u8", ignoreCase = true) }) {
                getString(R.string.eps_pick_first)
            } else {
                getString(R.string.eps_none_playable)
            }
        }
        if (verdict != null && verdict.checks.isNotEmpty()) {
            verdicts[hit.key] = verdict
            SiteHealthStore.recordProbe(
                context = this,
                siteKey = hit.siteKey(),
                ok = verdict.kbps > 0,
                ttfbMs = verdict.ttfbMs.takeIf { it > 0 },
                kbps = verdict.kbps.takeIf { it > 0 },
            )
            if (hit.key == source?.key) updatePreferStatus()
        }
        refresh(hit)
    }

    private fun showHitByKey(key: String): MacCms.Hit? = show?.hits?.firstOrNull { it.key == key }

    private fun refresh(hit: MacCms.Hit) {
        rows[hit.key]?.let { bindSource(it, hit) }
    }

    // ---------- 交互 ----------

    private fun retestAll() {
        val loaded = show ?: return
        probeJob?.cancel()
        testing.clear()
        verdicts.clear()
        unplayable.clear()
        SourceVerdictCache.clear(loaded.key)
        manualPick = false
        renderSources()
        NoticePill.show(this, getString(R.string.detail_retesting))
        startProbingIfNeeded(loaded, force = true)
    }

    private fun toggleLockCurrent() {
        val hit = source ?: return
        lockSource(hit)
    }

    private fun lockSource(hit: MacCms.Hit) {
        val loaded = show ?: return
        val newLocked = if (lockedSite == hit.site) null else hit.site
        lockedSite = newLocked
        PlayPrefs.saveLockedSite(this, loaded.name, newLocked)
        if (newLocked != null && source?.key != hit.key) {
            manualPick = true
            pickSource(hit, jumpToEpisodes = false, userAction = true)
        } else {
            rows.forEach { (key, row) -> bindSource(row, showHit(key)) }
            updateLockToggle()
            updatePreferStatus()
        }
        NoticePill.show(
            this,
            if (newLocked != null) getString(R.string.detail_locked_notice, newLocked)
            else getString(R.string.detail_unlocked_notice),
        )
    }

    private fun updateLockToggle() {
        val currentSite = source?.site
        val locked = currentSite != null && lockedSite == currentSite
        lockToggle.isSelected = locked
        lockToggle.text = getString(if (locked) R.string.detail_lock_active else R.string.detail_lock_on)
    }

    private fun cycleSort() {
        sort = when (sort) {
            Sort.SMART -> Sort.EPISODES
            Sort.EPISODES -> Sort.SPEED
            Sort.SPEED -> Sort.SMART
        }
        updateSortToggle()
        val focused = currentFocus
        val focusedKey = rows.entries.firstOrNull { it.value === focused }?.key
        renderSources()
        val backRow = focusedKey?.let { rows[it] } ?: rows[sortedHits().firstOrNull()?.key]
        backRow?.requestFocus()
    }

    private fun toggleFavorite() {
        val loaded = show ?: return
        val added = Favorites.toggle(
            this,
            Favorite(
                show = loaded.name,
                key = loaded.key,
                site = source?.site.orEmpty(),
                pic = loaded.pic,
                savedAt = System.currentTimeMillis(),
            ),
        )
        updateFavToggle()
        NoticePill.show(this, getString(if (added) R.string.home_fav_on else R.string.home_fav_off))
    }

    private fun updateFavToggle() {
        val on = show?.let { Favorites.has(this, it.name) } == true
        favToggle.text = getString(if (on) R.string.home_fav_added else R.string.home_fav_add)
        favToggle.isSelected = on
    }

    /**
     * 图例的色点要真是那个颜色。只写「绿 稳·黄 可用」在深色底上就是一行灰字，
     * 用户对不上源卡片上的徽标。
     */
    private fun applySourceHint() {
        val hint = findViewById<TextView>(R.id.sourceHint) ?: return
        val entries = listOf(
            R.color.light_green to getString(R.string.verdict_good),
            R.color.light_amber to getString(R.string.verdict_ok),
            R.color.light_red to getString(R.string.verdict_slow),
        )
        val plain = StringBuilder()
        entries.forEachIndexed { idx, (_, label) ->
            if (idx > 0) plain.append("  ")
            plain.append("● ").append(label)
        }
        plain.append("   ·  ").append(getString(R.string.detail_hint_lock))

        val span = SpannableString(plain.toString())
        var at = 0
        entries.forEach { (colorRes, label) ->
            val dotStart = at
            val dotEnd = at + 1
            span.setSpan(
                ForegroundColorSpan(getColor(colorRes)),
                dotStart, dotEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            at = dotEnd + 1 + label.length + 2
        }
        hint.text = span
    }

    private fun updateSortToggle() {
        sortToggle.text = when (sort) {
            Sort.SMART -> getString(R.string.sort_smart)
            Sort.EPISODES -> getString(R.string.sort_episodes)
            Sort.SPEED -> getString(R.string.sort_speed)
        }
    }

    private fun play(episodeAt: Int, startMs: Long) {
        val hit = source ?: return
        val loaded = show ?: return
        val ep = episodes.getOrNull(episodeAt) ?: return
        if (!ep.url.contains(".m3u8", ignoreCase = true)) {
            NoticePill.show(this, getString(R.string.eps_not_direct))
            return
        }
        // 把详情页已知测速写进缓存，PlayerActivity 打开换源面板时秒出健康度
        SourceVerdictCache.put(
            loaded.key,
            SourceVerdictCache.Snapshot(verdicts.toMap(), unplayable.toSet(), complete = false),
        )
        startActivity(
            PlayerActivity.intent(
                this,
                show = loaded.name,
                showKey = loaded.key,
                site = hit.site,
                siteKey = hit.siteKey(),
                pic = loaded.pic,
                episodes = episodes.map { it.label to it.url },
                index = episodeAt,
                startMs = startMs,
                locked = lockedSite == hit.site,
            )
        )
    }

    override fun onStart() {
        super.onStart()
        val loaded = show ?: return
        lockedSite = PlayPrefs.lockedSite(this, loaded.name)
        showResume()
        updateLockToggle()
        updatePreferStatus()
        rows.forEach { (key, row) -> bindSource(row, showHit(key)) }
        startProbingIfNeeded(loaded, force = false)
        startSupplementIfNeeded(loaded)
    }

    /**
     * 从片库海报进入时已携带健康池多站片源；此处在后台按需补全其余未扫站点，
     * 不阻塞 0ms 起播与 [QuickRace]，离开详情页（进播放页）立即取消不抢带宽。
     */
    private fun startSupplementIfNeeded(loaded: Show) {
        if (supplementDone || !intent.getBooleanExtra(EXTRA_SUPPLEMENT, false)) return
        if (supplementJob?.isActive == true) return
        val existingKeys = loaded.hits.map { it.key.ifBlank { it.site } }.toSet()
        val existingSites = loaded.hits.map { it.site }.toSet()
        val remaining = SourceCatalog.sites(this).filter { site ->
            site.key !in existingKeys && site.name !in existingSites
        }
        if (remaining.isEmpty()) {
            supplementDone = true
            return
        }
        supplementJob = scope.launch {
            try {
                // 等首轮 QuickRace 起播竞速收口后再补全其余未扫站点，不抢初始优选带宽
                while (racing && isActive) kotlinx.coroutines.delay(250)
                val extra = MacCms.searchSites(remaining, loaded.name)
                if (!isActive) return@launch
                supplementDone = true
                val exact = extra.filter {
                    it.playable && MacCms.squashName(it.name) == MacCms.squashName(loaded.name)
                }
                if (exact.isEmpty()) return@launch
                val updated = Shows.mergeMore(loaded.key, exact) ?: return@launch
                if (updated.hits.size <= (show?.hits?.size ?: 0)) return@launch
                show = updated
                sourceLabel.text = getString(R.string.detail_sources_title, updated.playableSourceCount)
                val focusedKey = rows.entries.firstOrNull { it.value === currentFocus }?.key
                renderSources()
                updatePreferStatus()
                if (focusedKey != null) rows[focusedKey]?.requestFocus()
                Log.i(TAG, "supplemented +${exact.size} hits for ${loaded.name}, total=${updated.sourceCount}")
            } catch (_: CancellationException) {
            }
        }
    }

    override fun onStop() {
        supplementJob?.cancel()
        supplementJob = null
        // 离开详情页（尤其是跳去播放页）立刻停止后台测速，把 100% 带宽留给 PlayerActivity
        if (probeJob?.isActive == true) {
            Log.i(TAG, "onStop: cancelling background probing to yield bandwidth")
            probeJob?.cancel()
            probeJob = null
            testing.clear()
            racing = false
            show?.let { loaded ->
                SourceVerdictCache.put(
                    loaded.key,
                    SourceVerdictCache.Snapshot(verdicts.toMap(), unplayable.toSet(), complete = false),
                )
            }
            rows.forEach { (key, row) -> bindSource(row, showHit(key)) }
            updatePreferStatus()
        }
        super.onStop()
        if (!isFinishing) releaseDetailViews()
    }

    override fun onResume() {
        super.onResume()
        if (tileRows.isEmpty() && episodes.isNotEmpty()) rebuildDetailViews()
    }

    override fun onDestroy() {
        supplementJob?.cancel()
        probeJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun MacCms.Hit.siteKey(): String = key.ifBlank { site }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
        ).toInt()

    private fun clock(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }

    companion object {
        private const val TAG = "DetailActivity"
        private const val EXTRA_KEY = "key"
        private const val EXTRA_SUPPLEMENT = "supplement"
        private const val SOURCE_COLUMNS = 3
        private const val QUICK_RACE_BUDGET_MS = 2_500L
        private const val DEEP_BUDGET_MS = 10_000L

        fun intent(context: Context, key: String, supplementSources: Boolean = false): Intent =
            Intent(context, DetailActivity::class.java)
                .putExtra(EXTRA_KEY, key)
                .putExtra(EXTRA_SUPPLEMENT, supplementSources)
    }
}
