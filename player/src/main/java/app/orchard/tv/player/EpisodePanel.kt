package app.orchard.tv.player

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.orchard.tv.system.HlsArbiter
import app.orchard.tv.system.MacCms
import app.orchard.tv.system.SiteHealthStore
import app.orchard.tv.system.StreamVerdict

/**
 * 播放页里的「选集 / 换源」面板。
 *
 * 第一阶段升级：
 * - 源列表 chip 显示详情页已测或实时已知的健康度（绿/黄/红圆点 + 实测速率，或「当前优选」「已锁定」标签）；
 * - `columnsFor` 改为纯 dp 与屏幕宽比例计算，摆脱系统字体缩放 (`sp`) 造成的列数失真；
 * - 保持完整的二维 `nextFocus*Id` 焦点闭环，不穿出面板。
 */
class EpisodePanel(
    private val activity: Activity,
    private val root: ViewGroup,
    private val showName: String,
    private val showKey: String,
    private val sessionIdProvider: () -> String,
    private val sources: MutableList<MacCms.Hit>,
    private var site: String,
    private var episodes: List<Pair<String, String>>,
    private val currentAt: Int,
    private val isLocked: () -> Boolean = { false },
    private val onToggleLock: (() -> Unit)? = null,
    private val onPlay: (site: String, siteKey: String, episodes: List<Pair<String, String>>, at: Int) -> Unit,
    private val onClose: () -> Unit,
) {

    private val overlay: FrameLayout
    private var lockHeaderBtn: TextView? = null
    private lateinit var sourceRow: LinearLayout
    private lateinit var sourceLabel: TextView
    private lateinit var sourceScroller: HorizontalScrollView
    private lateinit var epBox: LinearLayout
    private lateinit var scroller: ScrollView
    private lateinit var epTitle: TextView
    private val tileRows = ArrayList<List<TextView>>()
    private val chips = ArrayList<View>()
    private var firstEp: TextView? = null

    init {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        overlay = FrameLayout(activity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(activity.getColor(R.color.scrim))
            isClickable = true
            setOnClickListener { close() }
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card_video)
            setPadding(dp(28), dp(22), dp(28), dp(24))
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER; leftMargin = dp(56); rightMargin = dp(56) }
            isClickable = true
        }

        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val title = TextView(activity).apply {
            text = activity.getString(R.string.panel_episodes, showName, episodes.size)
            setTextColor(activity.getColor(R.color.label))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(12)
            }
        }
        head.addView(title)

        onToggleLock?.let { toggle ->
            val btn = TextView(activity).apply {
                id = View.generateViewId()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setBackgroundResource(R.drawable.chip_bg)
                isClickable = true
                isFocusable = true
                setTextColor(activity.getColorStateList(R.color.chip_text_switch))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(14) }
                setOnClickListener {
                    toggle()
                    syncLockHeaderButton()
                    renderSources()
                    linkEpisodes()
                }
            }
            lockHeaderBtn = btn
            syncLockHeaderButton()
            head.addView(btn)
        }

        val hint = TextView(activity).apply {
            text = activity.getString(R.string.panel_hint)
            setTextColor(activity.getColor(R.color.label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        head.addView(hint)
        card.addView(head)

        val sourceLabel = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.label_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(14), 0, dp(4))
            visibility = View.GONE
        }
        this.sourceLabel = sourceLabel
        card.addView(sourceLabel)

        sourceRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        val sourceScroller = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(6), 0, dp(6))
            addView(sourceRow)
            visibility = View.GONE
        }
        this.sourceScroller = sourceScroller
        card.addView(sourceScroller)

        epTitle = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.label_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(16), 0, dp(10))
        }
        card.addView(epTitle)

        epBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroller = ScrollView(activity).apply {
            clipChildren = false
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300)
            )
            addView(epBox)
        }
        this.scroller = scroller
        card.addView(scroller)

        overlay.addView(card)
        root.addView(overlay)
    }

    fun show() {
        syncLockHeaderButton()
        renderSources()
        renderEpisodes()
        overlay.post { grabFocus(6) }
        overlay.postDelayed({ grabFocus(4) }, 150)
        overlay.postDelayed({ grabFocus(4) }, 400)
    }

    private fun syncLockHeaderButton() {
        val btn = lockHeaderBtn ?: return
        val locked = isLocked()
        btn.isSelected = locked
        btn.text = activity.getString(if (locked) R.string.panel_lock_on else R.string.panel_lock_off)
    }

    fun grabFocus(retry: Int = 2) {
        val target = firstEp ?: chips.firstOrNull()
        if (target == null) return
        if (target !== chips.firstOrNull() && target.parent is View) {
            val rowTop = (target.parent as View).top
            scroller.post {
                val targetY = (rowTop - scroller.height / 3).coerceAtLeast(0)
                scroller.scrollTo(0, targetY)
            }
        }
        if (target.requestFocus()) return
        if (retry > 0) overlay.postDelayed({ grabFocus(retry - 1) }, 80)
    }

    fun holdsFocus(view: View?): Boolean {
        var v = view ?: return false
        while (true) {
            if (v === overlay) return true
            v = v.parent as? View ?: return false
        }
    }

    fun close() {
        (overlay.parent as? ViewGroup)?.removeView(overlay)
        onClose()
    }

    fun updateSources(fresh: List<MacCms.Hit>) {
        if (fresh.isEmpty()) return
        sources.clear()
        sources += fresh
        renderSources()
        linkEpisodes()
    }

    fun onKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE)
        ) {
            close()
            return true
        }
        return false
    }

    // ---------- 源（带健康度圆点 + 速率 / 优选标签） ----------

    private data class SourceHealthBadge(
        val dotColorRes: Int,
        val tagText: String,
    )

    private fun healthBadgeFor(
        hit: MacCms.Hit,
        isCurrent: Boolean,
        isPreferred: Boolean,
        verdicts: Map<String, StreamVerdict.Verdict>,
        unplayable: Set<String>,
        liveByKey: Map<String, HlsArbiter.TrackSummary>,
    ): SourceHealthBadge {
        val siteKey = hit.key.ifBlank { hit.site }
        val live = liveByKey[siteKey]
        val v = verdicts[hit.key]
        val summary = SiteHealthStore.summary(activity, siteKey)

        val dotColor = when {
            hit.key in unplayable || !hit.playable -> R.color.red
            live != null && !live.ok -> R.color.red
            live != null && live.lastKbps > 0 -> when {
                live.windowRatio >= 1.3 || live.lastKbps >= 800 -> R.color.green
                live.windowRatio >= 0.85 || live.lastKbps >= 250 -> R.color.amber
                else -> R.color.red
            }
            v?.grade == StreamVerdict.Grade.GREEN -> R.color.green
            v?.grade == StreamVerdict.Grade.AMBER -> R.color.amber
            v?.grade == StreamVerdict.Grade.RED -> R.color.red
            summary != null -> when {
                summary.avgKbps in 1..119 -> R.color.red
                summary.score >= 70.0 -> R.color.green
                summary.score >= 40.0 -> R.color.amber
                else -> R.color.red
            }
            else -> R.color.label_mute
        }

        val speedText = when {
            live != null && live.lastKbps > 0 -> StreamVerdict.speed(live.lastKbps)
            v != null && v.kbps > 0 -> StreamVerdict.speed(v.kbps)
            summary != null && summary.avgKbps > 0 -> StreamVerdict.speed(summary.avgKbps)
            else -> ""
        }

        val roleTag = when {
            isCurrent && isLocked() -> activity.getString(R.string.panel_tag_locked)
            isPreferred -> activity.getString(R.string.panel_tag_preferred)
            else -> ""
        }

        val detail = listOf(roleTag, speedText).filter { it.isNotBlank() }.joinToString(" · ")
        return SourceHealthBadge(dotColor, detail)
    }

    private fun renderSources() {
        sourceRow.removeAllViews()
        chips.clear()
        val many = sources.size > 1
        sourceLabel.visibility = if (many) View.VISIBLE else View.GONE
        sourceScroller.visibility = if (many) View.VISIBLE else View.GONE
        if (many) sourceLabel.text = activity.getString(R.string.panel_sources, sources.size)
        if (!many) return

        val snap = showKey.takeIf { it.isNotBlank() }?.let { SourceVerdictCache.get(it) }
        val verdicts = snap?.verdicts.orEmpty()
        val unplayable = snap?.unplayable.orEmpty()
        val liveTracks = HlsArbiter.trackSummaries(sessionIdProvider())
            .associateBy { it.siteKey }

        // 挑出最优健康度源用于「当前优选」标签
        val preferredKey = sources.filter { it.playable && it.key !in unplayable }.maxByOrNull { hit ->
            val v = verdicts[hit.key]
            val gradeScore = when (v?.grade) {
                StreamVerdict.Grade.GREEN -> 200.0
                StreamVerdict.Grade.AMBER -> 80.0
                StreamVerdict.Grade.RED -> -100.0
                null -> 0.0
            }
            val kbpsScore = (v?.kbps ?: 0) / 100.0
            gradeScore + kbpsScore + SiteHealthStore.score(activity, hit.key.ifBlank { hit.site })
        }?.key

        for (hit in sources) {
            val isCurrent = hit.site == site
            val badge = healthBadgeFor(
                hit = hit,
                isCurrent = isCurrent,
                isPreferred = hit.key == preferredKey,
                verdicts = verdicts,
                unplayable = unplayable,
                liveByKey = liveTracks,
            )

            val chip = LinearLayout(activity).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                setBackgroundResource(R.drawable.chip_bg)
                isClickable = true
                isFocusable = true
                isSelected = isCurrent
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(10) }
                setOnClickListener { switchSource(hit) }
            }

            val dot = View(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(activity.getColor(badge.dotColorRes))
                }
                layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                    rightMargin = dp(8)
                }
            }
            val nameView = TextView(activity).apply {
                text = hit.site
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTypeface(typeface, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
                isDuplicateParentStateEnabled = true
                setTextColor(activity.getColorStateList(R.color.chip_text))
                maxLines = 1
                maxWidth = (180 * activity.resources.displayMetrics.density).toInt()
                ellipsize = TextUtils.TruncateAt.END
            }
            chip.addView(dot)
            chip.addView(nameView)

            if (badge.tagText.isNotBlank()) {
                val metaView = TextView(activity).apply {
                    text = " · ${badge.tagText}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    isDuplicateParentStateEnabled = true
                    setTextColor(activity.getColorStateList(R.color.chip_text))
                    maxLines = 1
                }
                chip.addView(metaView)
            }

            sourceRow.addView(chip)
            chips += chip
            if (isCurrent) {
                chip.post {
                    val visW = sourceScroller.width
                    if (visW > 0 && chip.right > visW) {
                        sourceScroller.scrollTo((chip.left - dp(8)).coerceAtLeast(0), 0)
                    }
                }
            }
        }
        chips.forEachIndexed { i, chip ->
            chip.nextFocusLeftId = chips.getOrNull(i - 1)?.id ?: View.NO_ID
            chip.nextFocusRightId = chips.getOrNull(i + 1)?.id ?: View.NO_ID
            chip.nextFocusUpId = lockHeaderBtn?.id ?: chip.id
            chip.nextFocusDownId = firstEp?.id ?: View.NO_ID
        }
    }

    private fun switchSource(hit: MacCms.Hit) {
        if (hit.episodes.isEmpty()) return
        site = hit.site
        // 换源要重排一遍：不同站的入库顺序不一样，不排的话「第9集」会跑到别的格子去。
        episodes = Episodes.tidy(hit.episodes.map { it.label to it.url })
        renderSources()
        renderEpisodes()
        // 换源不换集：焦点停在同序号那一集上，按一下 OK 就从当前进度切过去。
        (tileRows.firstOrNull()?.firstOrNull())?.post {
            val at = currentAt.coerceIn(0, episodes.size - 1)
            val target = cellAt(at) ?: firstEp
            target?.let { if (!it.requestFocus()) it.requestFocusFromTouch() }
        }
    }

    // ---------- 剧集 ----------

    private fun renderEpisodes() {
        epBox.removeAllViews()
        tileRows.clear()
        firstEp = null
        epTitle.text = activity.getString(R.string.panel_eps_from, episodes.size, site)

        val columns = columnsFor(episodes.map { it.first })
        var start = 0
        while (start < episodes.size) {
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
            }
            val cells = ArrayList<TextView>()
            for (c in 0 until columns) {
                val at = start + c
                if (at < episodes.size) {
                    val currentHitKey = sources.firstOrNull { it.site == site }?.let { it.key.ifBlank { it.site } } ?: site
                    val cell = TextView(activity).apply {
                        id = View.generateViewId()
                        text = episodes[at].first
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        gravity = Gravity.CENTER
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(10), dp(12), dp(10), dp(12))
                        setBackgroundResource(R.drawable.tile_bg)
                        setTextColor(activity.getColorStateList(R.color.tile_text))
                        isClickable = true
                        isFocusable = true
                        isSelected = at == currentAt
                        setOnClickListener { onPlay(site, currentHitKey, episodes, at); close() }
                    }
                    line.addView(cell, cellParams())
                    cells += cell
                    if (at == currentAt) firstEp = cell
                } else {
                    line.addView(View(activity), cellParams())
                }
            }
            epBox.addView(line)
            tileRows += cells
            start += columns
        }
        if (firstEp == null) firstEp = tileRows.firstOrNull()?.firstOrNull()
        linkEpisodes()
        fitHeight()
    }

    /**
     * 按最长集名与面板可用 dp 宽度挑选列数：
     * 使用 dp 与屏幕宽比例计算，避免系统字体放大（sp）导致列数计算失真。
     */
    private fun columnsFor(labels: List<String>): Int {
        val dm = activity.resources.displayMetrics
        val availDp = (dm.widthPixels / dm.density) - 56f * 2f - 28f * 2f
        val longest = labels.maxOfOrNull { it.length } ?: 4
        val perLine = ((longest + 1) / 2).coerceAtLeast(3)
        val tileDp = perLine * 15f + 40f
        return (availDp / (tileDp + 6f)).toInt().coerceIn(3, 9)
    }

    private fun cellAt(at: Int): TextView? {
        val columns = tileRows.firstOrNull()?.size ?: return null
        if (columns == 0) return null
        return tileRows.getOrNull(at / columns)?.getOrNull(at % columns)
    }

    private fun cellParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = (6 * activity.resources.displayMetrics.density).toInt()
            bottomMargin = (6 * activity.resources.displayMetrics.density).toInt()
        }

    private fun linkEpisodes() {
        val upTopId = lockHeaderBtn?.id
        tileRows.forEachIndexed { r, line ->
            line.forEachIndexed { c, cell ->
                cell.nextFocusLeftId = line.getOrNull(c - 1)?.id ?: View.NO_ID
                cell.nextFocusRightId = line.getOrNull(c + 1)?.id ?: View.NO_ID
                cell.nextFocusUpId = tileRows.getOrNull(r - 1)?.getOrNull(c)?.id
                    ?: chips.getOrNull(c)?.id ?: chips.lastOrNull()?.id ?: upTopId ?: cell.id
                cell.nextFocusDownId = tileRows.getOrNull(r + 1)?.getOrNull(c)?.id ?: View.NO_ID
            }
        }
        tileRows.lastOrNull()?.forEach { cell ->
            if (cell.nextFocusDownId == View.NO_ID) {
                cell.nextFocusDownId = chips.firstOrNull()?.id ?: upTopId ?: cell.id
            }
        }
        val firstRow = tileRows.firstOrNull()
        chips.forEachIndexed { i, chip ->
            chip.nextFocusUpId = upTopId ?: chip.id
            chip.nextFocusDownId = firstRow?.getOrNull(i)?.id
                ?: firstRow?.lastOrNull()?.id ?: chip.id
        }
        lockHeaderBtn?.let { lock ->
            lock.nextFocusLeftId = lock.id
            lock.nextFocusRightId = lock.id
            lock.nextFocusUpId = lock.id
            lock.nextFocusDownId = chips.firstOrNull()?.id ?: firstRow?.firstOrNull()?.id ?: lock.id
        }
    }

    private fun fitHeight() {
        scroller.post {
            val content = epBox.height
            if (content <= 0) return@post
            val target = content.coerceAtMost(dp(300))
            if (scroller.layoutParams.height != target) {
                scroller.layoutParams = scroller.layoutParams.also { it.height = target }
                scroller.requestLayout()
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
        ).toInt()
}
