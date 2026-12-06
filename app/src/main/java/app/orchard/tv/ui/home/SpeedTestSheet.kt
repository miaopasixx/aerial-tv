package app.orchard.tv.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orchard.tv.R
import app.orchard.tv.system.ShowProbe
import app.orchard.tv.system.StreamVerdict
import app.orchard.tv.system.TvBoxHistory
import app.orchard.tv.system.TvBoxPlaying
import app.orchard.tv.system.TvBoxTitle
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.consumeTaps
import app.orchard.tv.ui.components.dismissOnTap
import app.orchard.tv.ui.components.liquidGlass
import app.orchard.tv.ui.theme.Glyph
import app.orchard.tv.ui.theme.GlyphIcon
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One measured source of a show. */
data class SourceRow(
    val site: String,
    val rank: Int,
    val ttfbMs: Int?,
    val kbps: Int?,
    val url: String?,
    val note: String,
    val headroom: Double? = null,
    val key: String = "",
    val vodId: String = "",
    val episodes: Int = 0,
    /** 三点采样的判定；null 表示还没验（只做过快速初筛）。 */
    val verdict: String? = null,
    /** 最紧那一段的供需比（素材秒数 ÷ 下载耗时）。 */
    val supply: Double? = null,
) {
    val mbps: String? get() = kbps?.let { String.format("%.1f", it * 8.0 / 1024.0) }
    val latency: String? get() = ttfbMs?.let { "$it ms" }

    /** 绿/黄/红；没验过就按速度粗判，别让面板出现空白。 */
    val grade: StreamVerdict.Grade
        get() = when (verdict) {
            "GREEN" -> StreamVerdict.Grade.GREEN
            "AMBER" -> StreamVerdict.Grade.AMBER
            "RED" -> StreamVerdict.Grade.RED
            else -> if (kbps != null && kbps >= 60) StreamVerdict.Grade.AMBER else StreamVerdict.Grade.RED
        }
}

data class SpeedTest(
    val show: String,
    val updated: String,
    val rows: List<SourceRow>,
    val probed: Int = 0,
    val have: Int = 0,
    val playable: Int = 0,
)

private fun List<SourceRow>.rerank(): List<SourceRow> =
    mapIndexed { i, r -> r.copy(rank = i + 1) }

/**
 * 把验过的结论套回行里，并按「能不能不卡」重排。
 * 未验的行排在后面但不删——用户可能就想看看还有哪些站有这片。
 */
private fun arrange(rows: List<SourceRow>, seen: Map<String, StreamVerdict.Verdict>): List<SourceRow> =
    rows.map { row ->
        val v = seen[row.site] ?: return@map row
        row.copy(
            verdict = v.grade.name,
            supply = v.floor,
            note = v.reason.ifBlank { row.note },
        )
    }.sortedWith(
        compareBy(
            { if (it.verdict == null) 3 else it.grade.ordinal },
            { -(it.supply ?: 0.0) },
            { -(it.kbps ?: 0) },
        )
    ).rerank()

/** Reads the last measured list from the app's own files dir; null when there is none yet. */
private fun readSpeedTest(context: android.content.Context): SpeedTest? = runCatching {
    val file = File(context.getExternalFilesDir(null), "speedtest.json")
    if (!file.exists()) return null
    val root = JSONObject(file.readText())
    val shows = root.optJSONArray("shows") ?: return null
    if (shows.length() == 0) return null
    val show = shows.getJSONObject(0)
    val list = show.optJSONArray("rows") ?: return null
    val rows = ArrayList<SourceRow>()
    for (i in 0 until list.length()) {
        val o = list.getJSONObject(i)
        rows += SourceRow(
            site = o.optString("site"),
            rank = o.optInt("rank", i + 1),
            ttfbMs = if (o.isNull("ttfbMs")) null else o.optInt("ttfbMs"),
            kbps = if (o.isNull("kbps")) null else o.optInt("kbps"),
            url = o.optString("url").takeIf { it.isNotBlank() && !o.isNull("url") },
            note = o.optString("note"),
            headroom = if (o.isNull("headroom")) null else o.optDouble("headroom"),
            key = o.optString("key"),
            verdict = o.optString("verdict").takeIf { it in setOf("GREEN", "AMBER", "RED") },
            supply = if (o.isNull("supply")) null else o.optDouble("supply"),
            vodId = o.optString("vodId"),
            episodes = o.optInt("episodes"),
        )
    }
    val stats = show.optJSONObject("stats")
    SpeedTest(
        show = show.optString("name"),
        updated = root.optString("updated"),
        rows = rows,
        probed = stats?.optInt("probed") ?: rows.size,
        have = stats?.optInt("have") ?: rows.size,
        playable = stats?.optInt("playable") ?: rows.count { it.kbps != null },
    )
}.getOrNull()

/** The next opening shows what was measured last time without asking anything. */
private fun writeSpeedTest(context: android.content.Context, doc: SpeedTest) = runCatching {
    val rows = JSONArray()
    doc.rows.forEach { r ->
        rows.put(
            JSONObject()
                .put("site", r.site).put("key", r.key).put("vodId", r.vodId)
                .put("rank", r.rank).put("ttfbMs", r.ttfbMs).put("kbps", r.kbps)
                .put("url", r.url).put("note", r.note).put("episodes", r.episodes)
                .put("headroom", r.headroom)
                .put("verdict", r.verdict ?: JSONObject.NULL)
                .put("supply", r.supply ?: JSONObject.NULL)
        )
    }
    val show = JSONObject().put("name", doc.show).put("rows", rows)
        .put("stats", JSONObject().put("probed", doc.probed).put("have", doc.have).put("playable", doc.playable))
    val root = JSONObject().put("updated", doc.updated).put("shows", JSONArray().put(show))
    File(context.getExternalFilesDir(null), "speedtest.json").writeText(root.toString())
}.isSuccess

/**
 * Source speed test: which source of the show in hand answers fastest, measured from this TV.
 *
 * The show name comes from what TVBox last put on screen ([TvBoxTitle]) and everything else is done
 * here — searching each plain-JSON site and timing its line ([ShowProbe]) — so nothing has to be
 * running on a computer. Picking a row opens that title's own page *inside TVBox* ([onOpen]),
 * which is the only place the full episode list and next-episode playback exist.
 */
@Composable
fun SpeedTestSheet(
    visible: Boolean,
    pending: String?,
    onOpen: (key: String, vodId: String) -> Unit,
    onPlay: (site: String, url: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    val retestFocus = remember { FocusRequester() }
    BackHandler(enabled = visible, onBack = onDismiss)

    var data by remember { mutableStateOf<SpeedTest?>(null) }
    var busy by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var pendingShow by remember { mutableStateOf<String?>(null) }

    /** Search every measurable site for [show] and time it, right here on the TV. */
    suspend fun measure(show: String) {
        busy = true
        pendingShow = show
        progress = 0f
        stage = context.getString(R.string.speedtest_searching, show)
        try {
            val rows = ShowProbe.probe(context, show) { done, total ->
                progress = done.toFloat() / total
                stage = context.getString(R.string.speedtest_probing_count, done, total)
            }
            var ranked = rows.mapIndexed { i, r ->
                SourceRow(
                    site = r.site, rank = i + 1, ttfbMs = r.ttfbMs, kbps = r.kbps, url = r.url,
                    note = r.note, headroom = r.headroom, key = r.key, vodId = r.vodId,
                    episodes = r.episodes,
                )
            }.rerank()

            /**
             * 阶段 1：速度只管初筛，能不能看由「供需比」定。
             *
             * 按速度从快到慢逐个验，**验到第一个不会卡的就停**——用户只需要一个能看完的链接，
             * 没必要把剩下十几个全测完。全部验完要二十分钟，这样通常两分钟内就有结果。
             */
            val finals = ranked.filter { it.url != null && it.kbps != null }.take(8)
            if (finals.size > 1) {
                stage = context.getString(R.string.speedtest_verifying, finals.size)
                progress = 0f
                val seen = HashMap<String, StreamVerdict.Verdict>()
                var green = false
                for ((idx, row) in finals.withIndex()) {
                    if (green) break
                    // 参数顺序跟着字符串的位置参数走：%1$s 站点、%2$d 第几个、%3$d 共几个
                    stage = context.getString(
                        R.string.speedtest_verifying_count, row.site, idx + 1, finals.size,
                    )
                    val v = StreamVerdict.check(row.url!!)
                    seen[row.site] = v
                    if (v.grade == StreamVerdict.Grade.GREEN) green = true
                    // 每验完一个就刷新面板：不用等全部跑完才看到东西
                    val sofar = seen
                    data = (data ?: SpeedTest(show, "", ranked)).let { d ->
                        d.copy(rows = arrange(ranked, sofar))
                    }
                    progress = (idx + 1).toFloat() / finals.size
                }
                ranked = arrange(ranked, seen)
            }
            val doc = SpeedTest(
                show = show,
                updated = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()),
                rows = ranked,
                probed = ranked.size,
                have = ranked.count { it.vodId.isNotBlank() || it.url != null },
                playable = ranked.count { it.kbps != null },
            )
            data = doc
            withContext(Dispatchers.IO) { writeSpeedTest(context, doc) }
        } finally {
            busy = false
            stage = null
            progress = 1f
        }
    }

    /**
     * 抓到的候选里哪个真能在源站搜到。一个都搜不到就返回 null —— 那说明抓错了名字，
     * 宁可用上一次测过的那部，也不要把「热播 • APP」这种当片名显示出来。
     */
    suspend fun pickCandidate(candidates: List<String>): String? {
        var best: String? = null
        var bestHits = 0
        for (c in candidates.take(3)) {
            val hits = ShowProbe.validate(context, c)
            if (hits > bestHits) { bestHits = hits; best = c }
            if (hits >= 3) break
        }
        // 一个都没搜到也别空着：抓取端已经滤掉了站名/分集名，剩下的最像片名，先按它测。
        return best ?: candidates.firstOrNull()
    }

    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        val saved = withContext(Dispatchers.IO) { readSpeedTest(context) }
        val playing = withContext(Dispatchers.IO) { TvBoxPlaying.read(context) }
        val seen = withContext(Dispatchers.IO) { TvBoxTitle.read(context) }
        var history = withContext(Dispatchers.IO) { TvBoxHistory.cached(context) }
        val fresh = System.currentTimeMillis() - 24 * 3600_000L

        fun candidates(list: List<String>?) = list.orEmpty()
            .filter { it.isNotBlank() && !TvBoxTitle.isJunk(it) }

        // 候选按可信度排：TVBox 播报 → 详情页片名控件 → 历史页 → 上次测过的那部
        val pool = LinkedHashSet<String>()
        playing?.takeIf { it.at > fresh }?.let { if (!TvBoxTitle.isJunk(it.name)) pool += it.name }
        seen?.takeIf { it.at > fresh }?.let {
            if (!TvBoxTitle.isJunk(it.title)) pool += it.title
            pool += candidates(it.candidates)
        }
        history?.let { pool += candidates(it) }
        saved?.show?.let { if (!TvBoxTitle.isJunk(it)) pool += it }

        // 逐个拿源站验证：能搜到的才算数，全部失败就用第一个（至少给个结果）
        suspend fun settle(list: List<String>): String? {
            for (c in list.take(4)) {
                if (ShowProbe.validate(context, c) >= 1) return c
            }
            return list.firstOrNull()
        }
        var show = settle(pool.toList())
        // 一条都验不过：去读一次 TVBox 的历史页（会闪一下），再验一次
        if ((show == null || ShowProbe.validate(context, show) < 1) && history == null) {
            history = withContext(Dispatchers.IO) { TvBoxHistory.fetch(context) }
            pool += candidates(history)
            show = settle(pool.toList()) ?: show
        }

        data = saved?.takeIf { show == null || it.show == show }
        if (show != null && data == null) measure(show)
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }

    val test = data
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200, easing = Motion.EaseOut)) + scaleIn(tween(300, easing = Motion.Drawer), initialScale = 0.94f),
        exit = fadeOut(tween(150, easing = Motion.EaseOut)) + scaleOut(tween(150, easing = Motion.EaseOut), targetScale = 0.97f),
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(
            Modifier.fillMaxSize().dismissOnTap(onDismiss).background(Color.Black.copy(alpha = 0.35f)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .width(720.dp)
                    .consumeTaps()
                    .heightIn(max = 540.dp)
                    .liquidGlass(28.dp)
                    .padding(28.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(stringResource(R.string.speedtest_title), style = Type.LargeTitle, modifier = Modifier.weight(1f))
                    test?.updated?.takeIf { it.isNotBlank() }?.let {
                        BasicText(
                            stringResource(R.string.speedtest_updated, it),
                            style = Type.Caption.copy(color = Palette.SecondaryLabel),
                        )
                    }
                }
                BasicText(
                    when {
                        test != null -> stringResource(R.string.speedtest_show, test.show)
                        pendingShow != null && busy -> stringResource(R.string.speedtest_searching, pendingShow!!)
                        else -> stringResource(R.string.speedtest_nothing_known)
                    },
                    style = Type.Callout.copy(color = Palette.SecondaryLabel),
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (test != null) {
                    BasicText(
                        stringResource(R.string.speedtest_stats, test.have, test.probed, test.playable) +
                            (test.rows.maxOfOrNull { it.episodes }?.takeIf { it > 1 }
                                ?.let { " · " + stringResource(R.string.speedtest_fullest, it) } ?: ""),
                        style = Type.Caption.copy(color = Palette.TertiaryLabel),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                ProgressBar(visible = busy, fraction = progress, label = stage ?: stringResource(R.string.speedtest_retesting))
                Spacer(Modifier.height(14.dp))

                if (test == null) {
                    if (!busy) {
                        Spacer(Modifier.height(8.dp))
                        BasicText(
                            stringResource(R.string.speedtest_empty_hint),
                            style = Type.Caption.copy(color = Palette.TertiaryLabel),
                        )
                    }
                } else {
                    val maxEpisodes = remember(test) { test.rows.maxOfOrNull { it.episodes } ?: 0 }
                    Column(
                        Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 4.dp),
                    ) {
                        test.rows.forEachIndexed { i, row ->
                            SpeedRow(
                                row,
                                maxEpisodes = maxEpisodes,
                                best = i == 0 && row.kbps != null,
                                busy = pending == row.site || pending == row.key,
                                focusRequester = if (i == 0) first else null,
                                onKey = if (i == 0) {
                                    { e ->
                                        if (e.key == Key.DirectionUp && e.type == KeyEventType.KeyDown) {
                                            retestFocus.requestFocus(); true
                                        } else false
                                    }
                                } else null,
                            ) {
                                if (pending == null && !busy) {
                                    if (row.key.isNotBlank() && row.vodId.isNotBlank()) {
                                        onOpen(row.key, row.vodId)
                                    } else {
                                        row.url?.let { onPlay(row.site, it) }
                                    }
                                }
                            }
                        }
                    }
                    TextButton(
                        label = if (busy) stringResource(R.string.speedtest_retesting) else stringResource(R.string.speedtest_retest),
                        busy = busy,
                        enabled = !busy && pending == null,
                        focusRequester = retestFocus,
                        modifier = Modifier.padding(top = 10.dp),
                        onFocusDown = { runCatching { first.requestFocus() } },
                    ) {
                        if (busy) return@TextButton
                        val show = test.show
                        scope.launch { measure(show) }
                    }
                    BasicText(
                        stringResource(R.string.speedtest_hint),
                        style = Type.Caption.copy(color = Palette.TertiaryLabel),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }
}

/** A thin track under the header: how much of the measurement is done. */
@Composable
private fun ProgressBar(visible: Boolean, fraction: Float, label: String) {
    AnimatedVisibility(visible = visible, enter = fadeIn(tween(150)), exit = fadeOut(tween(150))) {
        Column(Modifier.padding(top = 8.dp)) {
            BasicText(label, style = Type.Caption.copy(color = Palette.SecondaryLabel))
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color.White.copy(alpha = 0.14f), RoundedCornerShape(2.dp)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(fraction.coerceIn(0.02f, 1f))
                        .height(3.dp)
                        .background(Palette.Label, RoundedCornerShape(2.dp)),
                )
            }
        }
    }
}

@Composable
private fun TextButton(
    label: String,
    busy: Boolean,
    enabled: Boolean,
    focusRequester: FocusRequester?,
    modifier: Modifier = Modifier,
    onFocusDown: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Pressable(
        onClick = onClick,
        focusRequester = focusRequester,
        enabled = enabled,
        focusedScale = 1.03f,
        modifier = modifier.fillMaxWidth(),
        onKey = { e ->
            if (e.key == Key.DirectionDown && e.type == KeyEventType.KeyDown) {
                onFocusDown?.invoke(); true
            } else false
        },
    ) { state ->
        val bg by animateColorAsState(
            if (state.focused) Palette.Focus else Color.White.copy(alpha = 0.10f),
            tween(140, easing = Motion.EaseOut), label = "btn-bg",
        )
        val fg = if (state.focused) Palette.OnFocus else Palette.Label
        Row(
            Modifier
                .fillMaxWidth()
                .background(bg, RoundedCornerShape(14.dp))
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(18.dp))
            GlyphIcon(if (busy) Glyph.Cast else Glyph.Switches, fg, 16.dp)
            Spacer(Modifier.width(10.dp))
            BasicText(label, style = Type.Callout.copy(color = fg))
        }
    }
}

@Composable
private fun SpeedRow(
    row: SourceRow,
    maxEpisodes: Int,
    best: Boolean,
    busy: Boolean,
    focusRequester: FocusRequester?,
    onKey: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean)? = null,
    onClick: () -> Unit,
) {
    val playable = row.kbps != null || row.url != null
    Pressable(
        onClick = onClick,
        focusRequester = focusRequester,
        focusedScale = 1.02f,
        modifier = Modifier.fillMaxWidth(),
        onKey = onKey,
    ) { state ->
        val bg by animateColorAsState(
            if (state.focused) Palette.Focus else Color.Transparent, tween(140, easing = Motion.EaseOut), label = "row-bg",
        )
        val fg = if (state.focused) Palette.OnFocus else if (playable) Palette.Label else Palette.TertiaryLabel
        Row(
            Modifier
                .fillMaxWidth()
                .background(bg, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                "${row.rank}",
                style = Type.Callout.copy(color = if (state.focused) Palette.OnFocus else Palette.SecondaryLabel),
                modifier = Modifier.width(22.dp),
            )
            GlyphIcon(if (busy) Glyph.Cast else if (playable) Glyph.Play else Glyph.Info, fg, 16.dp)
            Spacer(Modifier.width(10.dp))
            BasicText(
                row.site, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = Type.Callout.copy(color = fg), modifier = Modifier.weight(1f),
            )
            // 验过的源直接标绿/黄/红；没验的只给速度，不假装结论
            if (row.verdict != null) {
                Cell(
                    when (row.grade) {
                        StreamVerdict.Grade.GREEN -> stringResource(R.string.speedtest_grade_green)
                        StreamVerdict.Grade.AMBER -> stringResource(R.string.speedtest_grade_amber)
                        StreamVerdict.Grade.RED -> stringResource(R.string.speedtest_grade_red)
                    },
                    when {
                        state.focused -> Palette.OnFocus
                        row.grade == StreamVerdict.Grade.GREEN -> Palette.Label
                        row.grade == StreamVerdict.Grade.RED -> Palette.SecondaryLabel
                        else -> Palette.SecondaryLabel
                    },
                    Modifier.width(64.dp),
                )
            }
            Cell(row.latency ?: "—", if (state.focused) Palette.OnFocus else Palette.SecondaryLabel, Modifier.width(82.dp))
            Cell(
                when {
                    busy -> stringResource(R.string.speedtest_sending)
                    row.verdict == "RED" && row.supply != null -> row.note
                    row.kbps != null && row.kbps < 60 -> stringResource(R.string.speedtest_too_slow)
                    row.mbps != null && maxEpisodes > 1 && row.episodes < maxEpisodes ->
                        "${
                            row.mbps
                        } Mbps · " + stringResource(R.string.speedtest_episode_short, row.episodes, maxEpisodes)
                    row.mbps != null -> "${
                        row.mbps
                    } Mbps"
                    row.note.isNotBlank() -> row.note
                    row.episodes > 1 -> stringResource(R.string.speedtest_episode_count, row.episodes)
                    else -> "—"
                },
                when {
                    state.focused -> Palette.OnFocus
                    best -> Palette.Label
                    else -> Palette.SecondaryLabel
                },
                Modifier.width(130.dp),
            )
            if (best) {
                Spacer(Modifier.width(6.dp))
                GlyphIcon(Glyph.Check, if (state.focused) Palette.OnFocus else Palette.Label, 16.dp)
            }
        }
    }
}

@Composable
private fun Cell(text: String, color: Color, modifier: Modifier) {
    BasicText(
        text, maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = Type.Caption.copy(color = color, textAlign = TextAlign.End),
        modifier = modifier,
    )
}
