package app.orchard.tv.player

import android.app.Dialog
import android.content.Context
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「设置与片源」页面（TV 优先设计）。
 *
 * 遥控器只有上下左右 + OK，页面规则：
 * - 一行 = 一个完整大目标（整行宽、≥44dp 高），没有小按钮飘着
 * - 焦点从页头开始，按「下」线性走完全部设置项
 * - 单层背景（不灰上加灰），层级靠字号和间距
 */
class ImportPanel(
    context: Context,
    private val onImport: (String) -> Unit,
    private val onReposChanged: (message: String) -> Unit = {},
) : Dialog(context, R.style.InputTheme) {

    private val autoSwitchBtn: LinearLayout
    private val clearCacheBtn: TextView
    private val input: EditText
    private val status: TextView
    private val cancelBtn: TextView
    private val okBtn: TextView
    private val repoSection: LinearLayout
    private val repoHeader: TextView
    private val repoList: LinearLayout

    private val diagLine: TextView
    private val repoDeleteButtons = ArrayList<TextView>()
    private var confirmResetArmed = false
    private var confirmDeleteId: String? = null
    private val siteSection: LinearLayout
    private val siteList: LinearLayout
    private val autoPickBtn: TextView
    private val backBtn: TextView
    private val aboutLine: TextView
    private val typeface = android.graphics.Typeface.DEFAULT_BOLD

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    init {
        // 页面容器：实色深色底（bg），不套 panel_light（浅灰来源），不透明。
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }

        // 页头：整行「‹ 设置与片源」，聚焦高亮，按 OK/返回退出。
        backBtn = rowTextView(
            "‹ " + context.getString(R.string.import_panel_title),
            onClick = { dismiss() },
        )
        column.addView(backBtn, matchWrap().apply { bottomMargin = dp(18) })

        // ── 区块一：播放与缓存 ──
        column.addView(sectionTitle(context.getString(R.string.settings_section_pref)))
        autoSwitchBtn = switchRow(
            context.getString(R.string.settings_auto_switch_label),
            PlayPrefs.autoSwitchEnabled(context),
        ) {
            PlayPrefs.saveAutoSwitchEnabled(context, !PlayPrefs.autoSwitchEnabled(context))
            syncAutoSwitchButton()
        }
        column.addView(autoSwitchBtn, matchWrap().apply { bottomMargin = dp(6) })
        clearCacheBtn = fullButton(
            context.getString(R.string.settings_clear_cache),
            onClick = {
                SiteHealthStore.clear(context)
                CatalogPool.invalidateCache(context)
                SourceVerdictCache.clearAll()
                Poster.clearDisk(context)
                refreshAbout()
                val msg = context.getString(R.string.settings_cache_cleared)
                status.text = msg
                onReposChanged(msg)
            },
        )
        column.addView(clearCacheBtn, matchWrap().apply { bottomMargin = dp(18) })

        // ── 区块二：配置仓 ──
        column.addView(sectionTitle(context.getString(R.string.settings_section_repo)))
        input = EditText(context).apply {
            id = View.generateViewId()
            hint = "https://example.com/config.json"
            setTextColor(context.getColor(R.color.light_label))
            setHintTextColor(context.getColor(R.color.light_label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setSingleLine(true)
            setSelectAllOnFocus(false)
            setMinWidth(dp(280))
        }
        column.addView(input, matchWrap().apply { bottomMargin = dp(4) })
        status = TextView(context).apply {
            setTextColor(context.getColor(R.color.light_label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(6), 0, dp(6))
        }
        column.addView(status)
        val importRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cancelBtn = fullButton(context.getString(R.string.import_cancel), accent = false) { dismiss() }
        okBtn = fullButton(context.getString(R.string.import_submit), accent = true) { submit() }
        importRow.addView(cancelBtn, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) })
        importRow.addView(okBtn, LinearLayout.LayoutParams(0, dp(46), 1f))
        column.addView(importRow, matchWrap().apply { bottomMargin = dp(18) })

        // ── 区块三：站点管理 ──
        column.addView(sectionTitle(context.getString(R.string.settings_section_sites)))
        autoPickBtn = fullButton(
            context.getString(R.string.site_autopick),
            onClick = {
                autoPickFastestSites()
                refreshAbout()
            },
        )
        column.addView(autoPickBtn, matchWrap().apply { bottomMargin = dp(6) })
        siteSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        siteList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        siteSection.addView(siteList)
        column.addView(siteSection)
        renderSites()

        // ── 区块四：观看记录 ──
        column.addView(sectionTitle(context.getString(R.string.settings_section_data)))
        val dataRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dataRow.addView(
            fullButton(
                context.getString(R.string.settings_clear_recent),
                onClick = {
                    Resumes.clear(context)
                    refreshAbout()
                    onReposChanged(context.getString(R.string.data_cleared_recent))
                },
            ),
            LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) },
        )
        dataRow.addView(
            fullButton(
                context.getString(R.string.settings_clear_fav),
                onClick = {
                    Favorites.clear(context)
                    refreshAbout()
                    onReposChanged(context.getString(R.string.data_cleared_fav))
                },
            ),
            LinearLayout.LayoutParams(0, dp(46), 1f),
        )
        column.addView(dataRow, matchWrap().apply { bottomMargin = dp(18) })

        // ── 区块五：关于 ──
        column.addView(sectionTitle(context.getString(R.string.settings_section_about)))
        aboutLine = TextView(context).apply {
            setTextColor(context.getColor(R.color.light_label_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        column.addView(aboutLine)
        refreshAbout()

        // 诊断行（最小字，不参与焦点流）。
        diagLine = TextView(context).apply {
            setTextColor(context.getColor(R.color.light_label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(16), dp(10), dp(16), dp(0))
        }
        column.addView(diagLine)

        // 已导入仓列表。
        repoSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        repoHeader = TextView(context).apply {
            setTextColor(context.getColor(R.color.light_label_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
        repoSection.addView(repoHeader)
        repoList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        repoSection.addView(repoList)
        column.addView(repoSection)
        renderRepos()

        val scroll = FocusScrollView(context).apply {
            isFillViewport = true
        }
        scroll.addView(column)
        // 根容器实色底：Dialog 窗口背景改不掉，用 contentView 根包一层。
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(scroll)
        setContentView(root)
        // setContentView 后重设窗口背景：Dialog 的 setContentView 会清掉主题窗口背景。
        window?.setBackgroundDrawableResource(R.color.bg)
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN,
        )
    }

    // ---------- 布局积木（TV 优先） ----------

    private fun sectionTitle(title: String): TextView = TextView(context).apply {
        text = title
        setTextColor(context.getColor(R.color.light_label))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        includeFontPadding = false
        setPadding(dp(16), dp(14), dp(16), dp(8))
    }

    /** 整行设置行：左标签 + 右胶囊（≥46dp 高，整行聚焦目标）。 */
    private fun switchRow(label: String, on: Boolean, onClick: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            addView(
                TextView(context).apply {
                    this.text = label
                    setTextColor(context.getColor(R.color.light_label))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    includeFontPadding = false
                    gravity = Gravity.CENTER_VERTICAL
                    isFocusable = false
                },
                LinearLayout.LayoutParams(0, dp(46), 1f),
            )
            addView(
                TextView(context).apply {
                    text = if (on) context.getString(R.string.settings_switch_on) else context.getString(R.string.settings_switch_off)
                    setTextColor(context.getColor(R.color.light_brand))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    includeFontPadding = false
                    setPadding(dp(18), 0, dp(18), 0)
                    setOnClickListener { onClick() }
                },
                LinearLayout.LayoutParams(dp(96), dp(46)),
            )
        }

    private fun fullButton(label: String, accent: Boolean = false, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(
                context.getResources().getColorStateList(
                    if (accent) R.color.light_on_color else R.color.light_label,
                    context.theme,
                ),
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun rowTextView(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(context.getColor(R.color.light_label))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun syncAutoSwitchButton() {
        val on = PlayPrefs.autoSwitchEnabled(context)
        // switchRow 的胶囊文字挂在行末（第二个子 View）。
        (autoSwitchBtn.getChildAt(1) as TextView).text =
            if (on) context.getString(R.string.settings_switch_on) else context.getString(R.string.settings_switch_off)
        autoSwitchBtn.alpha = if (on) 1f else 0.6f
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    override fun onStart() {
        super.onStart()
        window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        window?.setGravity(Gravity.TOP or Gravity.LEFT)
        window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window?.setBackgroundDrawableResource(R.color.bg)
        refreshDiagnostics()
        backBtn.post { backBtn.requestFocus() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val confirm = event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER
        if (confirm && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && input.hasFocus()) {
            submit()
            return true
        }
        // EditText 吞下键：从输入框按「下」跳到下方按钮行。
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            event.action == KeyEvent.ACTION_DOWN && input.hasFocus()
        ) {
            cancelBtn.requestFocus()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun renderRepos() {
        val metas = ConfigStore.list(context)
        repoList.removeAllViews()
        repoDeleteButtons.clear()

        if (metas.isEmpty()) {
            repoSection.visibility = View.GONE
            return
        }
        repoSection.visibility = View.VISIBLE
        repoHeader.text = context.getString(R.string.import_repos_title, metas.size)

        for (meta in metas) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
                isClickable = true
                isFocusable = true
            }
            row.addView(
                TextView(context).apply {
                    text = "「${meta.name}」"
                    setTextColor(context.getColor(R.color.light_label))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    includeFontPadding = false
                },
                LinearLayout.LayoutParams(0, dp(44), 1f),
            )
            row.addView(
                TextView(context).apply {
                    text = context.getString(R.string.repo_delete)
                    setTextColor(context.getColor(R.color.light_red))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setPadding(dp(14), 0, dp(14), 0)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (confirmDeleteId == meta.id) {
                            ConfigStore.remove(context, meta.id)
                            SourceCatalog.invalidate()
                            renderRepos()
                            onReposChanged(context.getString(R.string.repo_deleted, meta.name))
                            confirmDeleteId = null
                        } else {
                            confirmDeleteId = meta.id
                            text = context.getString(R.string.repo_delete_confirm)
                        }
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)),
            )
            row.setOnFocusChangeListener { v, has ->
                    if (has) confirmDeleteId = null
                }
            repoList.addView(row)
        }
    }

    private fun renderSites() {
        siteList.removeAllViews()
        val all = runCatching { SourceCatalog.allSites(context) }.getOrDefault(emptyList())
        val enabled = runCatching { SourceCatalog.enabledSites(context) }.getOrDefault(emptyList())
        val enabledKeys = enabled.map { it.key }.toSet()
        if (all.isEmpty()) {
            siteList.addView(TextView(context).apply {
                text = context.getString(R.string.site_list_empty)
                setTextColor(context.getColor(R.color.light_label_mute))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(16), dp(8), dp(16), dp(8))
            })
            return
        }
        for (site in all) {
            val on = site.key in enabledKeys
            val speed = runCatching { SiteHealthStore.summary(context, site.key) }.getOrNull()
            val speedLabel = when {
                speed == null -> ""
                speed.avgKbps >= 500 -> " · 快"
                speed.avgKbps >= 100 -> " · 中"
                else -> " · 慢"
            }
            siteList.addView(TextView(context).apply {
                text = (if (on) "● " else "○ ") + site.name + speedLabel
                setTextColor(context.getColor(if (on) R.color.light_green else R.color.light_label_mute))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                isClickable = true
                isFocusable = true
                setOnFocusChangeListener { v, has ->
                    (v as TextView).setTextColor(context.getColor(if (has) R.color.light_brand else if (on) R.color.light_green else R.color.light_label_mute))
                }
                setOnClickListener {
                    val keys = if (on) enabledKeys - setOf(site.key) else enabledKeys + setOf(site.key)
                    SourceCatalog.setEnabledSites(
                        context,
                        all.filter { it.key in keys }.map { it.key },
                    )
                    renderSites()
                    refreshAbout()
                    onReposChanged(context.getString(R.string.site_toggled, site.name))
                }
            })
        }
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
                            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.93")
                        }
                        conn.inputStream.bufferedReader().use { it.readText() }
                    }.isSuccess
                    val ms = System.currentTimeMillis() - start
                    if (ok) probes += ms
                    SiteHealthStore.recordProbe(context, site.key, ok, ttfbMs = ms.toInt())
                }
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

    /** 关于区块：版本 + 站点统计 + 缓存占用。 */
    private fun refreshAbout() {
        val all = runCatching { SourceCatalog.allSites(context) }.getOrDefault(emptyList())
        val enabled = runCatching { SourceCatalog.enabledSites(context) }.getOrDefault(emptyList())
        val healthy = runCatching {
            all.count { site ->
                runCatching { SiteHealthStore.summary(context, site.key) }.getOrNull()?.let { it.avgKbps >= 100 } == true
            }
        }.getOrDefault(-1)
        val cacheFile = runCatching { CatalogPool.defaultCacheRoot(context) }.getOrNull()
        val cacheKb = if (cacheFile != null && cacheFile.exists()) {
            val kb = cacheFile.listFiles()?.sumOf { it.length() }?.div(1024) ?: 0
            " · 缓存 ${kb / 1024} MB"
        } else ""
        val text = "版本 1.95 · ${enabled.size}/${all.size} 站启用 · $healthy 站健康$cacheKb"
        aboutLine.text = text
    }

    private fun resetToBundled() {
        if (!confirmResetArmed) {
            confirmResetArmed = true
            confirmDeleteId = null
            return
        }
        ConfigStore.clear(context)
        SourceCatalog.invalidate()
        renderRepos()
        onReposChanged(context.getString(R.string.import_reset_done))
        confirmResetArmed = false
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

    private fun refreshDiagnostics() {
        val version = runCatching {
            val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
            "${pkg.versionName} (${pkg.versionCode})"
        }.getOrDefault("1.95")
        diagLine.text = context.getString(R.string.settings_diag_version, version)
    }
}
