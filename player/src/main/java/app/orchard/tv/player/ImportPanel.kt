package app.orchard.tv.player

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.orchard.tv.system.CatalogPool
import app.orchard.tv.system.ConfigStore
import app.orchard.tv.system.SiteHealthStore
import app.orchard.tv.system.SourceCatalog
import app.orchard.tv.player.Resume

/**
 * 「设置与片源」页面（TV 优先）。
 *
 * 两条铁律，改动前先读：
 *
 * 1. **这里是深色页**。底色是 `PlayTheme` 的 `bg_gradient`（暖炭 #1C1714 → #0C0A09），
 *    所以文字必须用深色页的 token（`label` / `label_dim` / `label_mute` / `brand` / `green`…），
 *    不能用 `light_*`。`light_label`（#16130F）画在暖炭上对比度只有 1.0，肉眼就是一整片黑——
 *    1.95 那版设置页「什么都没有」就是这个原因。
 *
 * 2. **一屏两列**。设置项按「我改什么」分成两列，左列是播放/数据/关于，右列是片源（配置仓 + 站点）。
 *    以前一整屏铺满的行：内容从 x=40 铺到 x=1880、两条发丝线横穿全屏、组间空 100px，
 *    读起来没有分组感，而且站点列表被切在屏幕下边缘。
 *
 * 焦点：只有「行」可以聚焦，背景用 `row_bg`（聚焦 = 面变亮 + 2dp 白描边）。
 * 小胶囊按钮（开/关、删除）套在行里，不再单独占一个焦点位——遥控器一路「下」就能走完。
 */
class ImportPanel(
    context: Context,
    private val onImport: (String) -> Unit,
    private val onReposChanged: (message: String) -> Unit = {},
) : Dialog(context, R.style.InputTheme) {

    private val backBtn: TextView
    private val autoChip: TextView
    private val clearCacheRow: LinearLayout
    private val input: EditText
    private val status: TextView
    private val cancelBtn: TextView
    private val okBtn: TextView
    private val repoEmpty: TextView
    private val repoList: LinearLayout
    private val siteCountView: TextView
    private val siteEmpty: TextView
    private val siteList: LinearLayout
    private val autoPickRow: LinearLayout
    private val verLine: TextView
    private val sitesLine: TextView
    private val healthyLine: TextView
    private val cacheLine: TextView

    private var confirmDeleteId: String? = null
    private var confirmResetArmed = false
    private val typeface = Typeface.DEFAULT_BOLD

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // 跟首页同一个主题渐变；窗口在 onStart 里设成透明，不叠第二层。
            background = context.getDrawable(R.drawable.bg_gradient)
            setPadding(dp(24), dp(14), dp(24), dp(14))
        }

        // ── 页头：左「‹ 设置与片源」，右「上下选择 · OK 确认 · 返回退出」──
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backBtn = chip(
            "‹ " + context.getString(R.string.import_panel_title),
            heightDp = 40,
            bold = true,
        ).apply {
            setPadding(dp(18), 0, dp(18), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            isFocusable = true
            isClickable = true
            setOnClickListener { dismiss() }
        }
        header.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
        header.addView(View(context), LinearLayout.LayoutParams(0, dp(1), 1f))
        header.addView(
            label(context.getString(R.string.settings_nav_hint), 12f, R.color.label_mute, Gravity.END),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)),
        )
        root.addView(header, matchWrap().apply { bottomMargin = dp(10) })

        // ── 两列 ──
        val body = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val left = FocusScrollView(context).apply { clipToPadding = false }
        val leftColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        left.addView(leftColumn)

        val right = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        body.addView(
            left,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(16) },
        )
        body.addView(
            right,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f),
        )
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ══ 左列 ══

        // 卡一：播放与缓存
        val playCard = card(context.getString(R.string.settings_section_pref))
        autoChip = chip(
            if (PlayPrefs.autoSwitchEnabled(context)) context.getString(R.string.settings_value_on)
            else context.getString(R.string.settings_value_off),
            heightDp = 28,
            bold = true,
        )
        syncAutoSwitch()
        val autoRow = actionRow(
            context.getString(R.string.settings_auto_switch_label),
            trailing = autoChip,
        ) {
            PlayPrefs.saveAutoSwitchEnabled(context, !PlayPrefs.autoSwitchEnabled(context))
            syncAutoSwitch()
        }
        addRow(playCard, autoRow)
        clearCacheRow = actionRow(context.getString(R.string.settings_clear_cache)) {
            SiteHealthStore.clear(context)
            CatalogPool.invalidateCache(context)
            SourceVerdictCache.clearAll()
            Poster.clearDisk(context)
            refreshAbout()
            val msg = context.getString(R.string.settings_cache_cleared)
            status.text = msg
            onReposChanged(msg)
        }
        addRow(playCard, clearCacheRow)
        leftColumn.addView(playCard, matchWrap().apply { bottomMargin = dp(10) })

        // 卡二：观看记录
        val dataCard = card(context.getString(R.string.settings_section_data))
        addRow(
            dataCard,
            actionRow(context.getString(R.string.settings_clear_recent)) {
                Resumes.clear(context)
                refreshAbout()
                onReposChanged(context.getString(R.string.data_cleared_recent))
            },
        )
        addRow(
            dataCard,
            actionRow(context.getString(R.string.settings_clear_fav)) {
                Favorites.clear(context)
                refreshAbout()
                onReposChanged(context.getString(R.string.data_cleared_fav))
            },
        )
        leftColumn.addView(dataCard, matchWrap().apply { bottomMargin = dp(10) })

        // 卡三：关于（不可聚焦，只读）
        val aboutCard = card(context.getString(R.string.settings_section_about))
        verLine = aboutLine()
        sitesLine = aboutLine()
        healthyLine = aboutLine()
        cacheLine = aboutLine()
        for (v in listOf(verLine, sitesLine, healthyLine, cacheLine)) {
            aboutCard.addView(v, matchWrap().apply { leftMargin = dp(16); rightMargin = dp(16); bottomMargin = dp(3) })
        }
        leftColumn.addView(aboutCard, matchWrap().apply { bottomMargin = dp(4) })

        // ══ 右列 ══

        // 卡四：配置仓管理
        val repoCard = card(
            context.getString(R.string.settings_section_repo),
            note = context.getString(R.string.settings_repo_note),
        )
        input = EditText(context).apply {
            id = View.generateViewId()
            hint = "https://example.com/config.json"
            setTextColor(context.getColor(R.color.label))
            setHintTextColor(context.getColor(R.color.label_soft))
            background = context.getDrawable(R.drawable.field_bg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setSingleLine(true)
            setSelectAllOnFocus(false)
            setPadding(dp(14), 0, dp(14), 0)
        }
        repoCard.addView(
            input,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                leftMargin = dp(8); rightMargin = dp(8)
            },
        )
        status = label("", 12f, R.color.label_soft)
        repoCard.addView(
            status,
            matchWrap().apply { leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(4) },
        )

        val buttonRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        cancelBtn = button(
            context.getString(R.string.import_cancel),
            primary = false,
        ) { dismiss() }
        okBtn = button(context.getString(R.string.import_submit), primary = true) { submit() }
        buttonRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) },
        )
        buttonRow.addView(okBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        repoCard.addView(
            buttonRow,
            matchWrap().apply { leftMargin = dp(8); rightMargin = dp(8); topMargin = dp(6) },
        )

        repoEmpty = label(context.getString(R.string.import_using_builtin), 12f, R.color.label_soft)
        repoCard.addView(
            repoEmpty,
            matchWrap().apply { leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(6) },
        )
        repoList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        repoCard.addView(repoList, matchWrap().apply { topMargin = dp(4); bottomMargin = dp(6) })
        right.addView(repoCard, matchWrap().apply { bottomMargin = dp(10) })

        // 卡五：站点管理（这张卡吃掉右列剩下的高度，站点列表自己滚）
        siteCountView = label("", 12f, R.color.label_dim, Gravity.END)
        val siteCard = card(
            context.getString(R.string.settings_section_sites_short),
            note = context.getString(R.string.settings_sites_note),
            trailing = siteCountView,
        )
        autoPickRow = actionRow(context.getString(R.string.site_autopick)) {
            autoPickFastestSites()
            refreshAbout()
        }
        addRow(siteCard, autoPickRow)
        siteEmpty = label(context.getString(R.string.site_list_empty), 13f, R.color.label_soft)
        siteCard.addView(siteEmpty, matchWrap().apply { leftMargin = dp(16); topMargin = dp(4) })
        siteList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val siteScroll = FocusScrollView(context)
        siteScroll.addView(siteList, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        siteCard.addView(
            siteScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(6) },
        )
        right.addView(siteCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN,
        )

        renderRepos()
        renderSites()
        refreshAbout()
    }

    // ---------- 布局积木 ----------

    /** 文字：深色页上的四级层次，字号按 960×540 画布给，电视 3 米外也读得清。 */
    private fun label(text: String, sizeSp: Float, colorRes: Int, gravity: Int = Gravity.START, bold: Boolean = false) =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(context.getColor(colorRes))
            includeFontPadding = false
            this.gravity = gravity or Gravity.CENTER_VERTICAL
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    /** 一张卡：标题行（标题 + 灰说明 + 右侧统计）+ 由调用方继续 addView 的内容。 */
    private fun card(title: String, note: String? = null, trailing: TextView? = null): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.getDrawable(R.drawable.settings_card)
            setPadding(0, dp(2), 0, dp(4))
        }
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }
        head.addView(
            label(title, 13f, R.color.label_dim, bold = true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(18)),
        )
        if (note != null) {
            head.addView(
                label(note, 12f, R.color.label_soft),
                LinearLayout.LayoutParams(0, dp(18), 1f).apply { marginStart = dp(10) },
            )
        } else {
            head.addView(View(context), LinearLayout.LayoutParams(0, dp(1), 1f))
        }
        if (trailing != null) {
            head.addView(
                trailing,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(18)).apply { marginStart = dp(8) },
            )
        }
        box.addView(head, matchWrap().apply { bottomMargin = dp(4) })
        return box
    }

    private fun addRow(cardBox: LinearLayout, row: View) {
        cardBox.addView(
            row,
            matchWrap().apply { leftMargin = dp(8); rightMargin = dp(8); bottomMargin = dp(2) },
        )
    }

    /**
     * 一行 = 一个完整设置项（整行可聚焦，44dp 高，左标签右值）。
     * 焦点背景是 `row_bg`：面变亮 + 2dp 白描边——这是电视上唯一需要的焦点语汇。
     */
    private fun actionRow(labelText: String, trailing: View? = null, onClick: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.getDrawable(R.drawable.row_bg)
            setPadding(dp(16), 0, dp(14), 0)
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
            addView(
                label(labelText, 16f, R.color.label),
                LinearLayout.LayoutParams(0, dp(44), 1f),
            )
            if (trailing != null) {
                addView(
                    trailing,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginStart = dp(10) },
                )
            } else {
                addView(
                    label("›", 18f, R.color.label_mute, Gravity.END),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)),
                )
            }
        }

    /** 小胶囊（开/关、删除）：套在行里，不单独占焦点位。 */
    private fun chip(text: String, heightDp: Int = 28, bold: Boolean = false) =
        TextView(context).apply {
            this.text = text
            background = context.getDrawable(R.drawable.chip_bg)
            setTextColor(
                context.resources.getColorStateList(R.color.chip_text, context.theme),
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(heightDp)
        }

    /** 页面上真正的按钮（关闭 / 导入）：整块实心，聚焦反白。 */
    private fun button(text: String, primary: Boolean, onClick: () -> Unit) =
        TextView(context).apply {
            this.text = text
            background = context.getDrawable(
                if (primary) R.drawable.cta_primary_bg else R.drawable.chip_bg,
            )
            setTextColor(
                context.resources.getColorStateList(
                    if (primary) R.color.cta_primary_text else R.color.chip_text,
                    context.theme,
                ),
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun aboutLine() = label("", 13f, R.color.label_dim)

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    // ---------- 生命周期 / 按键 ----------

    override fun onStart() {
        super.onStart()
        window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        window?.setGravity(Gravity.TOP or Gravity.LEFT)
        window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        // 窗口透明：Dialog 自带默认深色底，会跟主题渐变叠成「多出来的一块」。
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        refreshDiagnostics()
        backBtn.post { backBtn.requestFocus() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val confirm = event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER
        if (confirm && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && input.hasFocus()) {
            submit()
            return true
        }
        // EditText 自己吞方向键：从输入框按「下」跳到按钮行。
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            event.action == KeyEvent.ACTION_DOWN && input.hasFocus()
        ) {
            cancelBtn.requestFocus()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun syncAutoSwitch() {
        val on = PlayPrefs.autoSwitchEnabled(context)
        autoChip.text = if (on) {
            context.getString(R.string.settings_value_on)
        } else {
            context.getString(R.string.settings_value_off)
        }
        // 开=绿、关=灰。不用 state_selected：胶囊的「已选中」是紫色描边，
        // 和焦点描边太像，电视上看不出哪个是「这一行有焦点」。
        autoChip.setTextColor(context.getColor(if (on) R.color.green else R.color.label_dim))
    }

    // ---------- 配置仓 ----------

    private fun renderRepos() {
        val metas = ConfigStore.list(context)
        repoList.removeAllViews()
        if (metas.isEmpty()) {
            repoEmpty.visibility = View.VISIBLE
            return
        }
        repoEmpty.visibility = View.GONE

        for (meta in metas) {
            val deleteChip = chip(context.getString(R.string.repo_delete))
            deleteChip.isFocusable = true
            deleteChip.isClickable = true
            deleteChip.setOnClickListener {
                if (confirmDeleteId == meta.id) {
                    ConfigStore.remove(context, meta.id)
                    SourceCatalog.invalidate()
                    confirmDeleteId = null
                    renderRepos()
                    renderSites()
                    onReposChanged(context.getString(R.string.repo_deleted, meta.name))
                } else {
                    confirmDeleteId = meta.id
                    deleteChip.text = context.getString(R.string.repo_delete_confirm)
                }
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.getDrawable(R.drawable.row_bg)
                setPadding(dp(16), 0, dp(10), 0)
                isFocusable = true
                isClickable = true
                setOnFocusChangeListener { _, has -> if (has) confirmDeleteId = null }
            }
            row.addView(
                label("「${meta.name}」", 14f, R.color.label),
                LinearLayout.LayoutParams(0, dp(40), 1f),
            )
            row.addView(deleteChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)))
            repoList.addView(
                row,
                matchWrap().apply { leftMargin = dp(8); rightMargin = dp(8); bottomMargin = dp(2) },
            )
        }

        // 有外部仓时才出现的「恢复内置」：清空全部仓，回到自带的 29 个站。
        val resetRow = actionRow(context.getString(R.string.import_reset_builtin)) {}
        resetRow.setOnClickListener {
            if (!confirmResetArmed) {
                confirmResetArmed = true
                confirmDeleteId = null
                (resetRow.getChildAt(0) as TextView).text = context.getString(R.string.import_reset_confirm)
            } else {
                confirmResetArmed = false
                ConfigStore.clear(context)
                SourceCatalog.invalidate()
                renderRepos()
                renderSites()
                refreshAbout()
                onReposChanged(
                    context.getString(
                        R.string.import_reset_done,
                        runCatching { SourceCatalog.allSites(context) }.getOrDefault(emptyList()).size,
                    ),
                )
            }
        }
        resetRow.setOnFocusChangeListener { _, has -> if (has) confirmResetArmed = false }
        repoList.addView(
            resetRow,
            matchWrap().apply { leftMargin = dp(8); rightMargin = dp(8); topMargin = dp(4) },
        )
    }

    private fun submit() {
        val url = input.text.toString().trim()
        if (TextUtils.isEmpty(url)) {
            status.text = context.getString(R.string.import_empty_url)
            return
        }
        if (!url.startsWith("http")) {
            status.text = context.getString(R.string.import_bad_url)
            return
        }
        input.setText("")
        status.text = ""
        onImport(url)
    }

    // ---------- 站点 ----------

    private fun renderSites() {
        siteList.removeAllViews()
        val all = runCatching { SourceCatalog.allSites(context) }.getOrDefault(emptyList())
        val enabled = runCatching { SourceCatalog.enabledSites(context) }.getOrDefault(emptyList())
        val enabledKeys = enabled.map { it.key }.toSet()
        refreshSiteCount(all.size, enabledKeys.size)

        if (all.isEmpty()) {
            siteEmpty.visibility = View.VISIBLE
            return
        }
        siteEmpty.visibility = View.GONE

        for (site in all) {
            val on = site.key in enabledKeys
            val dot = label(if (on) "●" else "○", 12f, if (on) R.color.green else R.color.label_soft)
            val name = label(site.name, 14f, if (on) R.color.label else R.color.label_soft)
            val speed = speedLabel(site.key)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.getDrawable(R.drawable.row_bg)
                setPadding(dp(14), 0, dp(14), 0)
                isFocusable = true
                isClickable = true
                setOnClickListener {
                    val current = runCatching { SourceCatalog.enabledSites(context) }
                        .getOrDefault(emptyList()).map { it.key }.toSet()
                    val next = if (site.key in current) current - site.key else current + site.key
                    SourceCatalog.setEnabledSites(
                        context,
                        all.filter { it.key in next }.map { it.key },
                    )
                    // 就地改这一行：整屏重建会把焦点丢掉（用户按一次跳一下）。
                    val nowOn = site.key in next
                    dot.text = if (nowOn) "●" else "○"
                    dot.setTextColor(context.getColor(if (nowOn) R.color.green else R.color.label_soft))
                    name.setTextColor(context.getColor(if (nowOn) R.color.label else R.color.label_soft))
                    refreshSiteCount(all.size, next.size)
                    refreshAbout()
                    onReposChanged(context.getString(R.string.site_toggled, site.name))
                }
            }
            row.addView(dot, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
            row.addView(
                name,
                LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(8) },
            )
            row.addView(
                speed,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)),
            )
            siteList.addView(
                row,
                matchWrap().apply { leftMargin = dp(8); rightMargin = dp(8); bottomMargin = dp(2) },
            )
        }
    }

    private fun refreshSiteCount(total: Int, on: Int) {
        siteCountView.text = context.getString(R.string.settings_about_sites, on, total)
    }

    /** 该站实测速度：快 / 中 / 慢。没测过吞吐的站不标——以前 avgKbps=0 被当成「慢」，
     * 其实只是「还没播过、探测也没记速度」。 */
    private fun speedLabel(key: String): TextView {
        val summary = runCatching { SiteHealthStore.summary(context, key) }.getOrNull()
        val (text, colorRes) = when {
            summary == null || summary.avgKbps <= 0 -> "" to R.color.label_soft
            summary.avgKbps >= 500 -> context.getString(R.string.site_speed_fast) to R.color.green
            summary.avgKbps >= 100 -> context.getString(R.string.site_speed_mid) to R.color.amber
            else -> context.getString(R.string.site_speed_slow) to R.color.red
        }
        return label(text, 13f, colorRes, Gravity.END, bold = true)
    }

    /** 按实测速度自动选默认启用站（后台并行探全部站，各 2.5s 超时）。 */
    private fun autoPickFastestSites() {
        val all = runCatching { SourceCatalog.allSites(context) }.getOrDefault(emptyList())
        if (all.isEmpty()) return
        val latch = java.util.concurrent.CountDownLatch(all.size)
        val results = java.util.concurrent.ConcurrentHashMap<String, Long>()
        for (site in all) {
            Thread {
                val probes = ArrayList<Long>()
                repeat(3) {
                    val url = site.api + if (site.api.contains("?")) "&" else "?" +
                        "ac=detail&wd=probe&pg=1"
                    val start = System.currentTimeMillis()
                    val ok = runCatching {
                        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                            connectTimeout = 2500
                            readTimeout = 2500
                            instanceFollowRedirects = true
                            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.95")
                        }
                        conn.inputStream.bufferedReader().use { it.readText() }
                        true
                    }.getOrDefault(false)
                    val ms = System.currentTimeMillis() - start
                    if (ok) probes += ms
                    // 探测端点只回几十字节，不记吞吐：记了会把「没播过」的站
                    // 标成假速度。真正的吞吐只在播片时记（recordSegment）。
                    SiteHealthStore.recordProbe(context, site.key, ok, ttfbMs = ms.toInt())
                }
                // 按延迟中位数排名。注意：探测端点（wd=probe）只回几十字节，
                // 按吞吐排名会偏向「把整个库倒出来」的站，不是「快」。
                // 真正的吞吐只在播片时记（recordSegment）。
                val median = probes.sorted()
                val score = if (median.size >= 2) median[median.size / 2] else -1L
                results[site.key] = score
                latch.countDown()
            }.start()
        }
        Thread {
            latch.await()
            val top = results.entries.sortedBy { it.value }.take(5).map { it.key }
            Handler(Looper.getMainLooper()).post {
                if (top.isNotEmpty()) {
                    SourceCatalog.setEnabledSites(context, top)
                    renderSites()
                    refreshAbout()
                    onReposChanged(context.getString(R.string.site_autopicked, top.size))
                }
            }
        }.start()
    }

    // ---------- 关于 ----------

    private fun refreshAbout() {
        val all = runCatching { SourceCatalog.allSites(context) }.getOrDefault(emptyList())
        val enabled = runCatching { SourceCatalog.enabledSites(context) }.getOrDefault(emptyList())
        val healthy = runCatching {
            all.count { site ->
                runCatching { SiteHealthStore.summary(context, site.key) }.getOrNull()
                    ?.let { it.avgKbps >= 100 } == true
            }
        }.getOrDefault(-1)
        sitesLine.text = context.getString(R.string.settings_about_sites, enabled.size, all.size)
        healthyLine.text = context.getString(R.string.settings_about_healthy, healthy)
        val cacheRoot = runCatching { CatalogPool.defaultCacheRoot(context) }.getOrNull()
        val cacheMb = if (cacheRoot != null && cacheRoot.exists()) {
            (cacheRoot.listFiles()?.sumOf { it.length() } ?: 0L) / 1024 / 1024
        } else {
            0L
        }
        cacheLine.text = context.getString(R.string.settings_about_cache, cacheMb)
    }

    private fun refreshDiagnostics() {
        val version = runCatching {
            val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode.toLong()
            "${pkg.versionName} ($code)"
        }.getOrDefault("1.95")
        verLine.text = context.getString(R.string.settings_diag_version, version)
    }
}
