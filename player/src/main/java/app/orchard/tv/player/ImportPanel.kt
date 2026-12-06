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
import app.orchard.tv.player.Resume
import app.orchard.tv.system.CatalogPool
import app.orchard.tv.system.ConfigStore
import app.orchard.tv.system.SiteHealthStore
import app.orchard.tv.system.SourceCatalog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「设置与片源」浮层：
 * 1. 播放与缓存：播中自动优选切线开关、一键清空片库与测速缓存；
 * 2. 配置仓管理：粘贴仓地址导入（支持多仓展开），管理已导入仓或恢复内置站点。
 */
class ImportPanel(
    context: Context,
    private val onImport: (String) -> Unit,
    private val onReposChanged: (message: String) -> Unit = {},
) : Dialog(context, R.style.InputTheme) {

    private val autoSwitchBtn: TextView
    private val clearCacheBtn: TextView
    private val input: EditText
    private val status: TextView
    private val cancelBtn: TextView
    private val okBtn: TextView
    private val repoSection: LinearLayout
    private val repoHeader: TextView
    private val repoList: LinearLayout
    private val resetBtn: TextView

    private val diagLine: TextView
    private val repoDeleteButtons = ArrayList<TextView>()
    private var confirmResetArmed = false
    private var confirmDeleteId: String? = null
    private val siteSection: LinearLayout
    private val siteList: LinearLayout
    private val autoPickBtn: TextView
    private val backBtn: TextView
    private val aboutLine: TextView

    init {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(22), dp(28), dp(22))
            background = context.getDrawable(R.drawable.panel_light)
            clipChildren = false
            clipToPadding = false
        }

        column.addView(TextView(context).apply {
            text = context.getString(R.string.import_panel_title)
            setTextColor(context.getColor(R.color.light_label))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            includeFontPadding = false
        })

        column.addView(TextView(context).apply {
            text = context.getString(R.string.import_panel_desc)
            setTextColor(context.getColor(R.color.light_label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(6), 0, dp(14))
        })

        // TV 页头：「‹ 返回」+ 标题，遥控器一看出这是页面不是弹窗
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(10))
        }
        backBtn = TextView(context).apply {
            text = "‹ " + context.getString(R.string.import_panel_title)
            setTextColor(context.getColor(R.color.light_label))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            isClickable = true
            isFocusable = true
            setOnClickListener { dismiss() }
        }
        header.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(header)

        // 区块一：播放与缓存设置
        column.addView(sectionLabel(context.getString(R.string.settings_section_pref)))
        val prefRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        autoSwitchBtn = switchButton("").apply {
            setOnClickListener {
                val next = !PlayPrefs.autoSwitchEnabled(context)
                PlayPrefs.saveAutoSwitchEnabled(context, next)
                syncAutoSwitchButton()
            }
        }
        syncAutoSwitchButton()

        clearCacheBtn = button(context.getString(R.string.settings_clear_cache)) {
            SiteHealthStore.clear(context)
            CatalogPool.invalidateCache(context)
            SourceVerdictCache.clearAll()
            Poster.clearDisk(context)
            refreshAbout()
            val msg = context.getString(R.string.settings_cache_cleared)
            status.text = msg
            onReposChanged(msg)
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(16), 0, dp(16), 0)
        }

        // 开关不能自己扛标签：整行白底聚焦时像输入框，看不出「这是个开关」。
        // 左边是不可聚焦的标签，右边固定宽度的胶囊只显示开/关。
        prefRow.addView(
            TextView(context).apply {
                text = context.getString(R.string.settings_auto_switch_label)
                setTextColor(context.getColor(R.color.light_label_dim))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                includeFontPadding = false
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = false
            },
            LinearLayout.LayoutParams(0, dp(42), 1f),
        )
        prefRow.addView(autoSwitchBtn, LinearLayout.LayoutParams(dp(84), dp(42)).apply { marginEnd = dp(10) })
        prefRow.addView(clearCacheBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)))
        column.addView(prefRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        // 区块二：配置仓导入与管理
        column.addView(sectionLabel(context.getString(R.string.settings_section_repo)))
        input = EditText(context).apply {
            id = View.generateViewId()
            hint = "https://example.com/config.json"
            setTextColor(context.getColor(R.color.light_label))
            setHintTextColor(context.getColor(R.color.light_label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setSingleLine(true)
            setSelectAllOnFocus(false)
            background = context.getDrawable(R.drawable.field_light_bg)
            setPadding(dp(14), dp(11), dp(14), dp(11))
        }
        column.addView(
            input,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        status = TextView(context).apply {
            setTextColor(context.getColor(R.color.light_label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(10), 0, dp(10))
        }
        column.addView(status)

        // 按钮行：左弱操作（恢复内置），右主操作（关闭 + 导入）
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        resetBtn = button(context.getString(R.string.import_reset_builtin)) { resetToBundled() }.apply {
            setTextColor(context.getResources().getColorStateList(R.color.light_amber, context.theme))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(16), 0, dp(16), 0)
            visibility = View.GONE
        }
        val spacer = View(context)
        cancelBtn = button(context.getString(R.string.import_cancel)) { dismiss() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        okBtn = button(context.getString(R.string.import_submit), accent = true) { submit() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

        row.addView(resetBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        row.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        row.addView(cancelBtn, LinearLayout.LayoutParams(dp(104), dp(44)).apply { marginEnd = dp(10) })
        row.addView(okBtn, LinearLayout.LayoutParams(dp(116), dp(44)))
        column.addView(row)

        // 区块三：站点管理（用户手动增减：展示只用启用的 3~6 个，搜索用全部 29 个）
        column.addView(sectionLabel(context.getString(R.string.settings_section_sites)))
        autoPickBtn = button(context.getString(R.string.site_autopick), accent = true) {
            autoPickFastestSites()
            refreshAbout()
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        column.addView(autoPickBtn)
        siteSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        siteList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        siteSection.addView(siteList)
        column.addView(siteSection)
        renderSites()

        // 区块四：观看记录管理（数据可删）
        column.addView(sectionLabel(context.getString(R.string.settings_section_data)))
        val dataRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        dataRow.addView(
            button(context.getString(R.string.settings_clear_recent)) {
                Resumes.clear(context)
                refreshAbout()
                onReposChanged(context.getString(R.string.data_cleared_recent))
            }.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(14), 0, dp(14), 0)
            },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) },
        )
        dataRow.addView(
            button(context.getString(R.string.settings_clear_fav)) {
            Favorites.clear(context)
                refreshAbout()
                onReposChanged(context.getString(R.string.data_cleared_fav))
            }.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(14), 0, dp(14), 0)
            },
            LinearLayout.LayoutParams(0, dp(44), 1f),
        )
        column.addView(dataRow)

        // 区块五：关于（版本 + 站点统计 + 缓存占用）
        column.addView(sectionLabel(context.getString(R.string.settings_section_about)))
        aboutLine = TextView(context).apply {
            setTextColor(context.getColor(R.color.light_label_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = context.getDrawable(R.drawable.field_light_bg)
        }
        column.addView(aboutLine)
        refreshAbout()

        // 海报失败诊断 + 版本：用户看到占位字时，这里要能回答「到底卡在哪一步」。
        diagLine = TextView(context).apply {
            setTextColor(context.getColor(R.color.light_label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(14), 0, 0)
        }
        column.addView(diagLine)

        // 已导入仓列表（只有导过仓时显示）
        repoSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, 0)
            visibility = View.GONE
        }
        repoHeader = TextView(context).apply {
            setTextColor(context.getColor(R.color.light_label_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        }
        repoSection.addView(repoHeader)
        repoList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        repoSection.addView(repoList)
        column.addView(repoSection)

        val scroll = FocusScrollView(context).apply { isFillViewport = true }
        scroll.addView(column)
        setContentView(scroll)
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN,
        )

        renderRepos()
    }

    private fun sectionLabel(title: String): TextView = TextView(context).apply {
        text = title
        setTextColor(context.getColor(R.color.light_label))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        includeFontPadding = false
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = context.getDrawable(R.drawable.field_light_bg)
        setOnFocusChangeListener { v, has ->
            (v as TextView).setTextColor(context.getColor(if (has) R.color.light_brand else R.color.light_label))
        }
    }

    private fun switchButton(label: String): TextView = TextView(context).apply {
        id = View.generateViewId()
        text = label
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(context.getResources().getColorStateList(R.color.light_chip_text_switch, context.theme))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        isFocusable = true
        background = context.getDrawable(R.drawable.chip_light_bg)
    }

    private fun refreshDiagnostics() {
        val fails = Poster.failures()
        val head = if (fails.isEmpty()) {
            context.getString(R.string.diag_posters_ok)
        } else {
            val detail = fails.entries.take(3).joinToString("；") { "${it.key}（${it.value}）" }
            val more = if (fails.size > 3) " 等 ${fails.size} 个图床" else ""
            context.getString(R.string.diag_posters_fail, detail + more)
        }
        val ver = runCatching {
            val pm = context.packageManager
            val info = pm.getPackageInfo(context.packageName, 0)
            "${info.versionName} (${info.longVersionCode})"
        }.getOrDefault("")
        diagLine.text = "Aerial Play $ver" + "\n" + head
    }

    private fun syncAutoSwitchButton() {
        val on = PlayPrefs.autoSwitchEnabled(context)
        autoSwitchBtn.isSelected = on
        autoSwitchBtn.text = context.getString(
            if (on) R.string.settings_switch_on else R.string.settings_switch_off,
        )
    }

    override fun onStart() {
        super.onStart()
        // TV 页面式全屏：不是弹窗浮层，居中 720dp 小窗在遥控器上没法用。
        window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        window?.setGravity(Gravity.TOP or Gravity.LEFT)
        window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        refreshDiagnostics()
        backBtn.post { backBtn.requestFocus() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val confirm = event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER
        if (confirm && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && input.hasFocus()) {
            submit()
            return true
        }
        // EditText 吞下键：从输入框按「下」跳到下方按钮行，不然焦点卡死在输入框。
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
            resetBtn.visibility = View.GONE
            val currentCount = runCatching { SourceCatalog.sites(context).size }.getOrDefault(0)
            if (status.text.isNullOrBlank()) {
                status.text = context.getString(R.string.import_using_builtin, currentCount)
            }
            linkFocus()
            return
        }

        repoSection.visibility = View.VISIBLE
        repoHeader.text = context.getString(R.string.import_repos_header, metas.size)
        resetBtn.visibility = View.VISIBLE
        resetBtn.text = context.getString(
            if (confirmResetArmed) R.string.import_reset_confirm else R.string.import_reset_builtin,
        )
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

        metas.forEachIndexed { idx, meta ->
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.getDrawable(R.drawable.source_card_light)
                setPadding(dp(14), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (idx < metas.lastIndex) bottomMargin = dp(8)
                }
            }

            val info = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            }
            info.addView(TextView(context).apply {
                text = "${meta.name} · ${meta.usable}/${meta.sites} 站可用 · ${fmt.format(Date(meta.importedAt))}"
                setTextColor(context.getColor(R.color.light_label))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            info.addView(TextView(context).apply {
                text = meta.url
                setTextColor(context.getColor(R.color.light_label_mute))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(2), 0, 0)
            })

            val armed = confirmDeleteId == meta.id
            val delLabel = context.getString(if (armed) R.string.import_remove_confirm else R.string.import_remove_repo)
            val del = button(delLabel) {
                if (confirmDeleteId != meta.id) {
                    confirmDeleteId = meta.id
                    confirmResetArmed = false
                    renderRepos()
                    repoDeleteButtons.getOrNull(idx)?.requestFocus()
                } else {
                    confirmDeleteId = null
                    removeRepo(meta)
                }
            }.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(12), 0, dp(12), 0)
                setTextColor(context.getResources().getColorStateList(R.color.light_amber, context.theme))
            }

            item.addView(info)
            item.addView(del, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)))
            repoList.addView(item)
            repoDeleteButtons += del
        }
        linkFocus()
    }

    private fun removeRepo(meta: ConfigStore.Meta) {
        ConfigStore.remove(context, meta.id)
        SourceCatalog.invalidate()
        CatalogPool.invalidateCache(context)
        val nowCount = runCatching { SourceCatalog.sites(context).size }.getOrDefault(0)
        val msg = context.getString(R.string.import_removed_repo, meta.name, nowCount)
        status.text = msg
        renderRepos()
        (repoDeleteButtons.firstOrNull() ?: okBtn).requestFocus()
        onReposChanged(msg)
    }

    /**
     * 站点管理：列出全部 29 个站，OK/点击切换启用状态。
     * 启用的（3~6 个）用于展示/聚合；搜索始终用全部。
     */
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
                setPadding(0, dp(6), 0, dp(6))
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
                setPadding(dp(10), dp(8), dp(10), dp(8))
                isClickable = true
                isFocusable = true
                setOnFocusChangeListener { v, has ->
                    (v as TextView).setTextColor(context.getColor(if (has) R.color.light_green else R.color.light_label_mute))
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

    /**
     * 按实测速度自动选默认启用站（后台并行探全部站，各 2.5s 超时）。
     * 探完写回 enabled-sites，首页内容自动刷新。
     */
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
            resetBtn.text = context.getString(R.string.import_reset_confirm)
            return
        }
        confirmResetArmed = false
        ConfigStore.clear(context)
        SourceCatalog.invalidate()
        CatalogPool.invalidateCache(context)
        val nowCount = runCatching { SourceCatalog.sites(context).size }.getOrDefault(0)
        val msg = context.getString(R.string.import_reset_done, nowCount)
        status.text = msg
        renderRepos()
        okBtn.requestFocus()
        onReposChanged(msg)
    }

    private fun linkFocus() {
        autoSwitchBtn.nextFocusUpId = autoSwitchBtn.id
        autoSwitchBtn.nextFocusDownId = input.id
        autoSwitchBtn.nextFocusLeftId = autoSwitchBtn.id
        autoSwitchBtn.nextFocusRightId = clearCacheBtn.id

        clearCacheBtn.nextFocusUpId = clearCacheBtn.id
        clearCacheBtn.nextFocusDownId = input.id
        clearCacheBtn.nextFocusLeftId = autoSwitchBtn.id
        clearCacheBtn.nextFocusRightId = clearCacheBtn.id

        val firstRepo = repoDeleteButtons.firstOrNull()
        val actionDown = firstRepo?.id ?: View.NO_ID

        input.nextFocusUpId = autoSwitchBtn.id
        input.nextFocusDownId = okBtn.id

        val actions = buildList {
            if (resetBtn.visibility == View.VISIBLE) add(resetBtn)
            add(cancelBtn)
            add(okBtn)
        }
        actions.forEachIndexed { idx, btn ->
            btn.nextFocusUpId = input.id
            btn.nextFocusDownId = actionDown
            btn.nextFocusLeftId = actions.getOrNull(idx - 1)?.id ?: btn.id
            btn.nextFocusRightId = actions.getOrNull(idx + 1)?.id ?: btn.id
        }

        repoDeleteButtons.forEachIndexed { idx, btn ->
            btn.nextFocusLeftId = btn.id
            btn.nextFocusRightId = btn.id
            btn.nextFocusUpId = if (idx == 0) okBtn.id else repoDeleteButtons[idx - 1].id
            btn.nextFocusDownId = repoDeleteButtons.getOrNull(idx + 1)?.id ?: btn.id
        }
    }

    private fun submit() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) {
            status.text = context.getString(R.string.import_empty_hint)
            return
        }
        status.text = context.getString(R.string.import_reading)
        onImport(text)
    }

    /** 外部回填结果（成功/失败）后更新或关闭。 */
    fun finish(message: String, success: Boolean) {
        status.text = message
        renderRepos()
        if (success) dismiss()
    }

    private fun button(label: String, accent: Boolean = false, onClick: () -> Unit): TextView = TextView(context).apply {
        id = View.generateViewId()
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
        background = context.getDrawable(if (accent) R.drawable.cta_primary_light_bg else R.drawable.chip_light_bg)
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
}
