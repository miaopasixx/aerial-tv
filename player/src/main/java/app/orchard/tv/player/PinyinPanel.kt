package app.orchard.tv.player

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 遥控器内置中文九宫格 / 英文数字键盘（兜底输入法）。
 *
 * 解决电视无中文输入法 + 手机不在同 Wi-Fi 时完全无法搜中文片名的痛点：
 * - T9 九宫格（2=ABC .. 9=WXYZ）匹配 `assets/pinyin.json` 的 400 个合法音节；
 * - 音节行实时列出可能音节（如 `58264` -> `kuang`），选字即上屏并清空拼音缓冲；
 * - 一键切换「英文/数字」全键矩阵，兼顾 `731`、`F1` 等片名；
 * - 全按键严格双向 `nextFocus*Id` 闭环，遥控器方向键不会跳飞。
 */
class PinyinPanel(
    context: Context,
    initialText: String = "",
    private val recommendedTitles: List<String>,
    private val onSubmit: (String) -> Unit,
) : Dialog(context, R.style.InputTheme) {

    private val textBuf = StringBuilder(initialText)
    private var t9Digits = ""
    private var selectedSyllable = ""
    private var candPage = 0
    private var englishMode = false

    private val previewView: TextView
    private val modeBtn: TextView
    private val backCharBtn: TextView
    private val clearTextBtn: TextView
    private val searchBtn: TextView

    private val t9InfoView: TextView
    private val syllableRow: LinearLayout
    private val candRow: LinearLayout
    private val keypadBox: LinearLayout

    private val syllableBtns = ArrayList<TextView>()
    private val candBtns = ArrayList<TextView>()
    private val padRows = ArrayList<List<TextView>>()
    private var firstPadFocus: View? = null

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = context.getDrawable(R.drawable.panel_solid)
            clipChildren = false
            clipToPadding = false
        }

        // 标题 + 预览 + 顶部操作行
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        previewView = TextView(context).apply {
            id = View.generateViewId()
            setBackgroundResource(R.drawable.field_bg)
            setTextColor(context.getColor(R.color.label))
            setHintTextColor(context.getColor(R.color.label_mute))
            hint = "输入片名（2–9 拼汉字或词组）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            isFocusable = false
        }
        topRow.addView(previewView, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) })

        modeBtn = actionChip("英文/123") {
            englishMode = !englishMode
            t9Digits = ""
            selectedSyllable = ""
            candPage = 0
            refreshAll()
            firstPadFocus?.requestFocus()
        }
        backCharBtn = actionChip("删字") {
            if (t9Digits.isNotEmpty()) {
                t9Digits = t9Digits.dropLast(1)
                selectedSyllable = ""
                candPage = 0
                refreshCandidates()
            } else if (textBuf.isNotEmpty()) {
                textBuf.deleteCharAt(textBuf.length - 1)
                refreshPreview()
                refreshCandidates()
            }
        }
        clearTextBtn = actionChip("清空") {
            t9Digits = ""
            selectedSyllable = ""
            candPage = 0
            textBuf.setLength(0)
            refreshAll()
        }
        searchBtn = actionChip("搜索", accent = true) {
            val word = textBuf.toString().trim()
            if (word.isEmpty()) {
                t9InfoView.text = "先拼几个字再搜"
            } else {
                dismiss()
                onSubmit(word)
            }
        }

        val topGap = dp(8)
        topRow.addView(modeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = topGap })
        topRow.addView(backCharBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = topGap })
        topRow.addView(clearTextBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = topGap })
        topRow.addView(searchBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        root.addView(topRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 拼音音节缓冲 + 候选项
        t9InfoView = TextView(context).apply {
            setTextColor(context.getColor(R.color.label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(2), dp(10), 0, dp(4))
        }
        root.addView(t9InfoView)

        syllableRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        root.addView(syllableRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        candRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        root.addView(candRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        keypadBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        root.addView(keypadBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(dp(860), ViewGroup.LayoutParams.WRAP_CONTENT)
        window?.setGravity(Gravity.CENTER)
        // 浮层以外的首页也压暗一点，视线才会落到键盘上（windowIsFloating=false 时主题的 backgroundDim 不生效）
        window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window?.setDimAmount(0.5f)
        firstPadFocus?.post { firstPadFocus?.requestFocus() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DEL) {
            backCharBtn.performClick()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun refreshAll() {
        modeBtn.text = if (englishMode) "拼音九宫格" else "英文/123"
        refreshPreview()
        buildKeypad()
        refreshCandidates()
    }

    private fun refreshPreview() {
        previewView.text = textBuf.toString()
    }

    private fun refreshCandidates() {
        syllableRow.removeAllViews()
        syllableBtns.clear()
        candRow.removeAllViews()
        candBtns.clear()

        if (englishMode) {
            t9InfoView.text = "英文与数字直输模式（点下面按键直接上屏，点「拼音九宫格」切回汉字）"
            syllableRow.visibility = View.GONE
            candRow.visibility = View.GONE
            linkAllFocus()
            return
        }

        syllableRow.visibility = View.VISIBLE
        candRow.visibility = View.VISIBLE

        val prevChar = textBuf.lastOrNull()?.toString()

        if (t9Digits.isEmpty()) {
            val assoc = prevChar?.let { PinyinInput.nextChars(context, it, limit = 8) }.orEmpty()
            if (assoc.isNotEmpty()) {
                t9InfoView.text = "联想"
                syllableRow.visibility = View.GONE
                for (ch in assoc) {
                    val btn = TextView(context).apply {
                        id = View.generateViewId()
                        text = ch
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        isClickable = true
                        isFocusable = true
                        background = context.getDrawable(R.drawable.tile_bg)
                        setTextColor(context.getResources().getColorStateList(R.color.tile_text, context.theme))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                        setTypeface(typeface, Typeface.BOLD)
                        setOnClickListener {
                            textBuf.append(ch)
                            refreshPreview()
                            refreshCandidates()
                        }
                    }
                    candRow.addView(btn, LinearLayout.LayoutParams(dp(56), dp(44)).apply { marginEnd = dp(6) })
                    candBtns += btn
                }
            } else {
                t9InfoView.text = if (recommendedTitles.isEmpty()) {
                    "按 2–9 拼拼音 / 简拼"
                } else {
                    "热搜直选（或按 2–9 拼拼音 / 简拼）"
                }
                syllableRow.visibility = View.GONE
                // Share the search page's visible recommendations, including history filtering.
                for (phrase in recommendedTitles) {
                    val btn = TextView(context).apply {
                        id = View.generateViewId()
                        text = phrase
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        isClickable = true
                        isFocusable = true
                        background = context.getDrawable(R.drawable.tile_bg)
                        setTextColor(context.getResources().getColorStateList(R.color.tile_text, context.theme))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                        setTypeface(typeface, Typeface.BOLD)
                        // Catalog titles can be long; keep the row one line tall like the search page.
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        maxWidth = dp(300)
                        setPadding(dp(14), 0, dp(14), 0)
                        setOnClickListener {
                            textBuf.append(phrase)
                            refreshPreview()
                            refreshCandidates()
                        }
                    }
                    candRow.addView(
                        btn,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                            marginEnd = dp(6)
                        },
                    )
                    candBtns += btn
                }
            }
            linkAllFocus()
            return
        }

        val phraseMatches = if (candPage == 0) PinyinInput.matchPhrases(context, t9Digits, limit = 3) else emptyList()
        val matches = PinyinInput.matchT9(context, t9Digits, prevChar = prevChar)
        t9InfoView.text = "按键：$t9Digits" + if (matches.isEmpty() && phraseMatches.isEmpty()) "（无匹配，点「删字」调整）" else ""

        if (selectedSyllable !in matches) {
            selectedSyllable = matches.firstOrNull().orEmpty()
            candPage = 0
        }

        matches.take(8).forEach { syl ->
            val btn = TextView(context).apply {
                id = View.generateViewId()
                text = syl
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                isSelected = syl == selectedSyllable
                background = context.getDrawable(R.drawable.chip_bg)
                setTextColor(context.getResources().getColorStateList(R.color.chip_text, context.theme))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener {
                    selectedSyllable = syl
                    candPage = 0
                    refreshCandidates()
                }
            }
            syllableRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply {
                marginEnd = dp(8)
            })
            syllableBtns += btn
        }

        val chars = if (selectedSyllable.isNotEmpty()) {
            PinyinInput.charsFor(context, selectedSyllable, prevChar = prevChar)
        } else {
            emptyList()
        }
        val pageSize = 9
        val totalPages = ((chars.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        candPage = candPage.coerceIn(0, totalPages - 1)
        val slice = chars.drop(candPage * pageSize).take(pageSize)

        if (candPage > 0) {
            candRow.addView(candNavBtn("◀") {
                candPage--
                refreshCandidates()
            }.also { candBtns += it }, LinearLayout.LayoutParams(dp(48), dp(44)).apply { marginEnd = dp(6) })
        }

        for (word in phraseMatches) {
            val btn = TextView(context).apply {
                id = View.generateViewId()
                text = word
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                background = context.getDrawable(R.drawable.tile_bg)
                setTextColor(context.getResources().getColorStateList(R.color.chip_text_accent, context.theme))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener {
                    textBuf.append(word)
                    t9Digits = ""
                    selectedSyllable = ""
                    candPage = 0
                    refreshPreview()
                    refreshCandidates()
                    firstPadFocus?.requestFocus()
                }
            }
            candRow.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                    marginEnd = dp(6)
                },
            )
            candBtns += btn
        }

        for (ch in slice) {
            val btn = TextView(context).apply {
                id = View.generateViewId()
                text = ch.toString()
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                background = context.getDrawable(R.drawable.tile_bg)
                setTextColor(context.getResources().getColorStateList(R.color.tile_text, context.theme))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    textBuf.append(ch)
                    t9Digits = ""
                    selectedSyllable = ""
                    candPage = 0
                    refreshPreview()
                    refreshCandidates()
                    firstPadFocus?.requestFocus()
                }
            }
            candRow.addView(btn, LinearLayout.LayoutParams(dp(56), dp(44)).apply { marginEnd = dp(6) })
            candBtns += btn
        }

        if (candPage < totalPages - 1) {
            candRow.addView(candNavBtn("▶") {
                candPage++
                refreshCandidates()
            }.also { candBtns += it }, LinearLayout.LayoutParams(dp(48), dp(44)))
        }

        linkAllFocus()
    }

    private fun candNavBtn(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        id = View.generateViewId()
        text = label
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        background = context.getDrawable(R.drawable.chip_bg)
        setTextColor(context.getResources().getColorStateList(R.color.chip_text, context.theme))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setOnClickListener { onClick() }
    }

    private fun buildKeypad() {
        keypadBox.removeAllViews()
        padRows.clear()
        firstPadFocus = null

        if (!englishMode) {
            val t9Keys = listOf(
                listOf("1\n清拼" to "CLEAR_T9", "2\nABC" to "2", "3\nDEF" to "3"),
                listOf("4\nGHI" to "4", "5\nJKL" to "5", "6\nMNO" to "6"),
                listOf("7\nPQRS" to "7", "8\nTUV" to "8", "9\nWXYZ" to "9"),
                listOf("← 删音" to "DEL_T9", "0\n空格" to "SPACE", "搜索 ✓" to "SEARCH"),
            )
            t9Keys.forEachIndexed { r, rowSpec ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                    gravity = Gravity.CENTER_VERTICAL
                    clipChildren = false
                }
                val views = ArrayList<TextView>(3)
                rowSpec.forEachIndexed { c, (label, action) ->
                    val btn = TextView(context).apply {
                        id = View.generateViewId()
                        text = label
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        isClickable = true
                        isFocusable = true
                        background = context.getDrawable(R.drawable.tile_bg)
                        setTextColor(
                            context.getResources().getColorStateList(
                                if (action == "SEARCH") R.color.chip_text_accent else R.color.tile_text,
                                context.theme,
                            )
                        )
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.contains('\n')) 15f else 17f)
                        setTypeface(typeface, Typeface.BOLD)
                        setOnClickListener {
                            when (action) {
                                "CLEAR_T9" -> {
                                    t9Digits = ""
                                    selectedSyllable = ""
                                    candPage = 0
                                    refreshCandidates()
                                }
                                "DEL_T9" -> {
                                    if (t9Digits.isNotEmpty()) {
                                        t9Digits = t9Digits.dropLast(1)
                                        selectedSyllable = ""
                                        candPage = 0
                                        refreshCandidates()
                                    } else if (textBuf.isNotEmpty()) {
                                        textBuf.deleteCharAt(textBuf.length - 1)
                                        refreshPreview()
                                    }
                                }
                                "SPACE" -> {
                                    textBuf.append(' ')
                                    refreshPreview()
                                }
                                "SEARCH" -> searchBtn.performClick()
                                else -> {
                                    if (t9Digits.length < 7) {
                                        t9Digits += action
                                        candPage = 0
                                        refreshCandidates()
                                    }
                                }
                            }
                        }
                    }
                    if (r == 0 && c == 1) firstPadFocus = btn
                    row.addView(btn, LinearLayout.LayoutParams(0, dp(62), 1f).apply {
                        if (c < 2) marginEnd = dp(8)
                    })
                    views += btn
                }
                keypadBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (r < t9Keys.lastIndex) bottomMargin = dp(8)
                })
                padRows += views
            }
        } else {
            val rowsSpec = listOf(
                listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
                listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"),
                listOf("A", "S", "D", "F", "G", "H", "J", "K", "L", "-"),
                listOf("Z", "X", "C", "V", "B", "N", "M", "空格", "←", "搜"),
            )
            rowsSpec.forEachIndexed { r, keys ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                    gravity = Gravity.CENTER_VERTICAL
                    clipChildren = false
                }
                val views = ArrayList<TextView>(keys.size)
                keys.forEachIndexed { c, k ->
                    val btn = TextView(context).apply {
                        id = View.generateViewId()
                        text = k
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        isClickable = true
                        isFocusable = true
                        background = context.getDrawable(R.drawable.tile_bg)
                        setTextColor(
                            context.getResources().getColorStateList(
                                if (k == "搜") R.color.chip_text_accent else R.color.tile_text,
                                context.theme,
                            )
                        )
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (k.length > 1) 14f else 17f)
                        setTypeface(typeface, Typeface.BOLD)
                        setOnClickListener {
                            when (k) {
                                "空格" -> {
                                    textBuf.append(' ')
                                    refreshPreview()
                                }
                                "←" -> backCharBtn.performClick()
                                "搜" -> searchBtn.performClick()
                                else -> {
                                    textBuf.append(k)
                                    refreshPreview()
                                }
                            }
                        }
                    }
                    if (r == 1 && c == 0) firstPadFocus = btn
                    row.addView(btn, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        if (c < keys.lastIndex) marginEnd = dp(6)
                    })
                    views += btn
                }
                keypadBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (r < rowsSpec.lastIndex) bottomMargin = dp(6)
                })
                padRows += views
            }
        }
    }

    private fun linkAllFocus() {
        val topBtns = listOf(modeBtn, backCharBtn, clearTextBtn, searchBtn)
        val firstAfterTop = syllableBtns.firstOrNull()
            ?: candBtns.firstOrNull()
            ?: padRows.firstOrNull()?.firstOrNull()
            ?: modeBtn
        topBtns.forEachIndexed { i, b ->
            b.nextFocusLeftId = topBtns.getOrNull(i - 1)?.id ?: b.id
            b.nextFocusRightId = topBtns.getOrNull(i + 1)?.id ?: b.id
            b.nextFocusUpId = b.id
            b.nextFocusDownId = firstAfterTop.id
        }

        val firstPad = padRows.firstOrNull()?.firstOrNull()?.id ?: modeBtn.id
        syllableBtns.forEachIndexed { i, b ->
            b.nextFocusLeftId = syllableBtns.getOrNull(i - 1)?.id ?: b.id
            b.nextFocusRightId = syllableBtns.getOrNull(i + 1)?.id ?: b.id
            b.nextFocusUpId = modeBtn.id
            b.nextFocusDownId = candBtns.firstOrNull()?.id ?: firstPad
        }

        candBtns.forEachIndexed { i, b ->
            b.nextFocusLeftId = candBtns.getOrNull(i - 1)?.id ?: b.id
            b.nextFocusRightId = candBtns.getOrNull(i + 1)?.id ?: b.id
            b.nextFocusUpId = syllableBtns.firstOrNull()?.id ?: modeBtn.id
            b.nextFocusDownId = firstPad
        }

        val upFromPad = candBtns.firstOrNull()?.id ?: syllableBtns.firstOrNull()?.id ?: modeBtn.id
        padRows.forEachIndexed { r, row ->
            row.forEachIndexed { c, btn ->
                btn.nextFocusLeftId = row.getOrNull(c - 1)?.id ?: btn.id
                btn.nextFocusRightId = row.getOrNull(c + 1)?.id ?: btn.id
                btn.nextFocusUpId = padRows.getOrNull(r - 1)?.let { it.getOrNull(c) ?: it.last() }?.id ?: upFromPad
                btn.nextFocusDownId = padRows.getOrNull(r + 1)?.let { it.getOrNull(c) ?: it.last() }?.id ?: btn.id
            }
        }
    }

    private fun actionChip(label: String, accent: Boolean = false, onClick: () -> Unit): TextView = TextView(context).apply {
        id = View.generateViewId()
        text = label
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        background = context.getDrawable(R.drawable.chip_bg)
        setTextColor(
            context.getResources().getColorStateList(
                if (accent) R.color.chip_text_accent else R.color.chip_text,
                context.theme,
            )
        )
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()
}
