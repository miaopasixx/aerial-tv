package app.orchard.tv.system

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ln

/**
 * 动态健康池 + 多站共识片库引擎（第二阶段）。
 *
 * 彻底告别「写死 1~2 个固定主站」的脆弱做法：
 * 1. **全站分类自适配 (`?ac=list`) 与脏分类过滤**：拉取并缓存（24h）每个启用站点的分类表，
 *    通过正则自动映射到统一频道（精选 / 电影 / 电视剧 / 动漫 / 综艺）及常见子类型，
 *    自动剔除 `伦理|福利|写真|成人|情色|里番|解说|预告|资讯` 等脏分类与脏条目；
 * 2. **动态健康池并发抽样 + 故障自动替补**：按 [SiteHealthStore.sortByHealth] 挑选 Top-K
 *    高健康度站点并发请求（单站 ~3.5s 超时），失败/超时立刻记入 [SiteHealthStore] 并短时冷却，
 *    不足目标健康站数时自动顺延启用替补站点；
 * 3. **多站共识合并与降噪排序**：按去标点片名合并不同站点条目，综合多站共现次数（共识热度）、
 *    有效海报、近期更新与可直连 `.m3u8` 能力排序，死链/无图/独站垃圾条目自然沉底；
 * 4. **0ms 冷启动 SWR 缓存**：精选与各频道最新聚合结果原子落盘至 `filesDir/catalog_cache/`，
 *    开机秒出完整海报墙，同时后台静默刷新并平滑更新。
 */
object CatalogPool {
    private const val TAG = "CatalogPool"
    private const val UA = "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.93"

    const val CATEGORY_TTL_MS = 24L * 3600 * 1000L
    const val FEED_SWR_STALE_MS = 15L * 60 * 1000L
    const val SITE_TIMEOUT_MS = 3_500L
    const val DEFAULT_POOL_SIZE = 6
    const val MIN_HEALTHY_SITES = 4
    private const val FAIL_COOLDOWN_MS = 5L * 60 * 1000L

    enum class Channel(val id: String, val label: String) {
        FEATURED("featured", "精选"),
        MOVIE("movie", "电影"),
        SERIES("series", "电视剧"),
        ANIME("anime", "动漫"),
        VARIETY("variety", "综艺");

        companion object {
            fun fromId(id: String): Channel = values().firstOrNull { it.id == id } ?: FEATURED
        }
    }

    enum class SortOrder(val id: String, val label: String) {
        CONSENSUS("consensus", "综合热度"),
        LATEST("latest", "最新更新");

        companion object {
            fun fromId(id: String): SortOrder = values().firstOrNull { it.id == id } ?: CONSENSUS
        }
    }

    data class RawCategory(
        val typeId: String,
        val typeName: String,
        val parentId: String = "",
    )

    data class MappedCategory(
        val typeId: String,
        val typeName: String,
        val channel: Channel,
        val subGenres: List<String>,
        val isParent: Boolean = false,
    )

    data class SiteCategories(
        val siteKey: String,
        val fetchedAtMs: Long,
        val categories: List<MappedCategory>,
    ) {
        fun typeIdsFor(channel: Channel, subGenre: String = "全部"): List<String> {
            val byChannel = categories.filter { it.channel == channel }
            if (byChannel.isEmpty()) return emptyList()
            if (subGenre.isNotBlank() && subGenre != "全部") {
                val matched = byChannel.filter { subGenre in it.subGenres || it.typeName.contains(subGenre) }
                if (matched.isNotEmpty()) return matched.map { it.typeId }.distinct()
            }
            // 多数采集站的父分类是空壳：`t=电影` 只回 0~1 条，`t=电视剧` 干脆回 0 条，
            // 真内容全挂在子分类（动作片/喜剧片/欧美剧…）下面。所以父类只当第一枪，
            // 打不中就顺着子分类补。
            val parents = byChannel.filter { it.isParent }.map { it.typeId }
            val children = byChannel.filterNot { it.isParent }.map { it.typeId }
            return (parents + children).distinct().take(MAX_TYPE_IDS_PER_SITE)
        }
    }

    data class ConsensusItem(
        val key: String,
        val name: String,
        val channel: Channel,
        val pic: String,
        val year: String,
        val area: String,
        val type: String,
        val remarks: String,
        val content: String,
        val actor: String,
        val director: String,
        val maxEpisodes: Int,
        val consensusCount: Int,
        val consensusScore: Double,
        val updatedAtMs: Long,
        val playable: Boolean,
        val hits: List<MacCms.Hit>,
        /** 备用封面：同一部片在其他采集站的图。主图所在的图床连不上时依次换着试。 */
        val picAlts: List<String> = emptyList(),
    ) {
        val siteNames: List<String> get() = hits.map { it.site }.distinct()
    }

    /** 某个频道的候选片：共识里够 8 条就直接用，不够再去各站补拉分类页。 */
    private suspend fun channelCandidates(
        allConsensus: List<ConsensusItem>,
        context: Context?,
        sites: List<SourceCatalog.Site>,
        channel: Channel,
        cacheRoot: File?,
        fetcher: HttpFetcher,
        poolSize: Int,
        minHealthySites: Int,
        timeoutMs: Long,
        nowMs: Long,
    ): List<ConsensusItem> {
        val base = allConsensus.filter { it.channel == channel }
        val list = if (base.size >= 8) {
            base
        } else {
            (base + fetchChannelFallback(context, sites, channel, cacheRoot, fetcher, poolSize, minHealthySites, timeoutMs, nowMs))
                .distinctBy { it.key }
        }
        return list.take(CANDIDATES_PER_SHELF)
    }

    private const val CANDIDATES_PER_SHELF = 40

    /** 一个站最多试多少个 typeId（父类第一枪 + 子分类补充）。 */
    private const val MAX_TYPE_IDS_PER_SITE = 5

    /** 单站攒够这么多条就不再补子分类，避免为了几个空分类白跑一堆请求。 */
    private const val TYPE_ID_GOAL = 40

    /**
     * 货架编排规则改了就加一。
     *
     * 首页货架缓存要留 15 分钟做「先用旧的、后台再刷」，如果规则修好了却还读旧文件，
     * 用户会看到修之前那批重复条目一直到缓存过期，看起来像没改。
     */
    private const val FEATURED_CACHE_VERSION = 4

    private fun featuredCacheName(): String = "feed_featured_v$FEATURED_CACHE_VERSION.json"

    /**
     * 「12月4日26-27赛季…」这类同一事件被拆成上百条时，一整屏货架都是同一张封面，
     * 看着像是列表没刷新。同一架里「只差数字」的名字出现 3 次以上，就按同一条处理只留第一条。
     *
     * 阈值取 3 而不是 2：正常续集最多两条（《流浪地球 1/2》），不能被吞掉。
     */
    private fun collapseLookalikes(items: List<ConsensusItem>): List<ConsensusItem> {
        if (items.size < 3) return items
        val keys = items.map { lookKey(it) }
        val counts = HashMap<String, Int>(keys.size * 2)
        for (key in keys) counts[key] = (counts[key] ?: 0) + 1
        val kept = ArrayList<ConsensusItem>(items.size)
        val seen = HashSet<String>(keys.size * 2)
        for (i in items.indices) {
            val key = keys[i]
            if ((counts[key] ?: 0) >= 3 && !seen.add(key)) continue
            kept.add(items[i])
        }
        return kept
    }

    /**
     * 片名以日期开头（「12月4日26-27赛季…」）的基本都是赛事/直播回放，不是影视剧。
     * 只看开头，不搜全文：真片子也可能在简介里提日期，但不会把日期放在最前面。
     */
    private fun isEventTitle(name: String): Boolean = EVENT_TITLE_PREFIX.containsMatchIn(name)

    private val EVENT_TITLE_PREFIX = Regex("^\\s*\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日")

    /**
     * 不能只看名字：队名（篮网 vs 魔术）被卡片截掉了，数据里却全不一样。
     * 所以用「同一张封面 + 去掉数字后的前六个字」当组键。
     */
    private fun lookKey(item: ConsensusItem): String = item.pic + "|" + stemOf(item.name).take(6)

    /** 去掉数字后的片名，用来把「12月4日26-27赛季」和「12月3日26-27赛季」看成同一个。 */
    private fun stemOf(name: String): String {
        val sb = StringBuilder(name.length)
        for (ch in name) if (!ch.isDigit()) sb.append(ch)
        return sb.toString().trim()
    }

    data class FeaturedFeed(
        val hero: List<ConsensusItem>,
        val hot: List<ConsensusItem>,
        val movies: List<ConsensusItem>,
        val series: List<ConsensusItem>,
        val anime: List<ConsensusItem>,
        val variety: List<ConsensusItem>,
        val fromCache: Boolean,
        val activeSites: Int,
        val failedSites: Int,
        val updatedAtMs: Long,
    ) {
        val isEmpty: Boolean
            get() = hero.isEmpty() && hot.isEmpty() && movies.isEmpty() &&
                series.isEmpty() && anime.isEmpty() && variety.isEmpty()
    }

    data class ChannelFeed(
        val channel: Channel,
        val subGenre: String,
        val area: String,
        val sort: SortOrder,
        val page: Int,
        val items: List<ConsensusItem>,
        val fromCache: Boolean,
        val activeSites: Int,
        val failedSites: Int,
        val hasMore: Boolean,
        val updatedAtMs: Long,
    )

    fun interface HttpFetcher {
        fun get(url: String, timeoutMs: Int): String?
    }

    private val defaultFetcher = HttpFetcher { url, timeoutMs ->
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = minOf(timeoutMs, 3000)
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }.onFailure {
            if (it !is CancellationException) {
                Log.d(TAG, "fetch failed ($url): ${it.javaClass.simpleName}")
            }
        }.getOrNull()
    }

    private val DIRTY_CATEGORY_REGEX = Regex(
        "(伦理|福利|写真|成人|情色|里番|解说|预告|资讯|色情|三级|无码|有码|美女|热舞|午夜|偷拍|自拍|主播|诱惑|极品)"
    )

    private val SUB_GENRE_RULES: List<Pair<String, Regex>> = listOf(
        "动作" to Regex("动作|武侠|功夫"),
        "喜剧" to Regex("喜剧|搞笑|幽默"),
        "爱情" to Regex("爱情|言情|恋爱|浪漫"),
        "科幻" to Regex("科幻|未来|太空|赛博"),
        "悬疑" to Regex("悬疑|推理|侦探|罪案"),
        "惊悚" to Regex("惊悚"),
        "恐怖" to Regex("恐怖|鬼片|惊魂"),
        "剧情" to Regex("剧情|家庭|都市|年代|历史"),
        "奇幻" to Regex("奇幻|魔幻|仙侠|玄幻"),
        "纪录片" to Regex("纪录|记录"),
        "战争" to Regex("战争|军事|抗战"),
        "犯罪" to Regex("犯罪|警匪|黑帮"),
        "冒险" to Regex("冒险|探索"),
        "热血" to Regex("热血|战斗|少年"),
        "国产" to Regex("国产|内地|大陆"),
        "港台" to Regex("港剧|香港|台剧|台湾|港台"),
        "日韩" to Regex("日剧|韩剧|日韩|日本|韩国|日漫"),
        "欧美" to Regex("美剧|欧美"),
        "国漫" to Regex("国漫|国产动漫"),
        "日漫" to Regex("日漫|日本动漫"),
        "真人秀" to Regex("真人秀|生活|旅行"),
        "脱口秀" to Regex("脱口秀|喜剧|相声"),
        "音乐" to Regex("音乐|歌唱|音综"),
        "竞技" to Regex("竞技|选秀|闯关"),
        "晚会" to Regex("晚会|盛典|春晚"),
    )

    private val AREA_ALIASES: Map<String, Regex> = mapOf(
        "大陆" to Regex("大陆|中国大陆|内地|国产|中国"),
        "港台" to Regex("香港|台湾|中国香港|中国台湾|港台"),
        "日韩" to Regex("日本|韩国|日韩"),
        "欧美" to Regex("美国|英国|法国|德国|加拿大|澳大利亚|欧美|西班牙|意大利"),
    )

    private val categoryMem = ConcurrentHashMap<String, SiteCategories>()
    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    /** 首页聚合结果的内存副本（含 hits 与 eps，几百 KB），按缓存目录区分。 */
    @Volatile private var featuredMem: FeaturedFeed? = null
    @Volatile private var featuredRoot: String? = null
    private val featuredLoadLock = Any()

    fun subGenresFor(channel: Channel): List<String> = when (channel) {
        Channel.FEATURED -> listOf("全部")
        Channel.MOVIE -> listOf("全部", "动作", "喜剧", "爱情", "科幻", "悬疑", "惊悚", "纪录片", "剧情", "奇幻", "犯罪", "战争")
        Channel.SERIES -> listOf("全部", "国产", "港台", "日韩", "欧美", "悬疑", "喜剧", "爱情", "古装", "科幻", "剧情", "犯罪")
        Channel.ANIME -> listOf("全部", "国漫", "日漫", "欧美", "热血", "奇幻", "搞笑", "冒险", "恋爱", "科幻")
        Channel.VARIETY -> listOf("全部", "真人秀", "脱口秀", "音乐", "竞技", "晚会")
    }

    fun areasFor(channel: Channel): List<String> = when (channel) {
        Channel.FEATURED -> listOf("全部")
        Channel.MOVIE, Channel.SERIES, Channel.ANIME, Channel.VARIETY ->
            listOf("全部", "大陆", "港台", "日韩", "欧美")
    }

    fun isDirtyCategory(name: String): Boolean {
        val clean = name.trim()
        return clean.isNotEmpty() && DIRTY_CATEGORY_REGEX.containsMatchIn(clean)
    }

    fun isDirtyHit(hit: MacCms.Hit): Boolean =
        isDirtyCategory(hit.type) || isDirtyCategory(hit.vodClass) || isDirtyCategory(hit.name) ||
            // 赛事/直播回放（「12月4日26-27赛季NBA常规赛爵士vs开拓者」）混在影视分类里，
            // 一个源就能刷满整页。在入口就丢掉，共识、分类页、搜索都不会再见到。
            isEventTitle(hit.name)

    /**
     * 把单站 `?ac=list` 原始分类映射为干净的统一频道与子类型。
     * 先过脏分类黑名单，再按正则匹配到 电影 / 电视剧 / 动漫 / 综艺。
     */
    fun mapCategory(raw: RawCategory, parentChannel: Channel? = null): MappedCategory? {
        val name = raw.typeName.trim()
        val id = raw.typeId.trim()
        if (id.isEmpty() || name.isEmpty()) return null
        if (isDirtyCategory(name)) return null

        val channel = detectChannel(name) ?: parentChannel ?: return null
        val subGenres = extractSubGenres(name)
        val isParent = isLikelyParentCategory(name, raw.parentId, channel)
        return MappedCategory(
            typeId = id,
            typeName = name,
            channel = channel,
            subGenres = subGenres,
            isParent = isParent,
        )
    }

    fun parseCategoriesResponse(siteKey: String, jsonText: String, nowMs: Long = System.currentTimeMillis()): SiteCategories? {
        val root = MiniJson.parseObject(jsonText) ?: return null
        val arr = MiniJson.objList(root, "class")
        if (arr.isEmpty()) return null
        val raws = arr.map { obj ->
            RawCategory(
                typeId = MiniJson.str(obj, "type_id").trim(),
                typeName = MiniJson.str(obj, "type_name").trim(),
                parentId = MiniJson.str(obj, "type_pid").trim(),
            )
        }
        val dirtyParentIds = raws.filter { isDirtyCategory(it.typeName) }.map { it.typeId }.toSet()
        val resolvedById = HashMap<String, MappedCategory>()
        val mapped = ArrayList<MappedCategory>(raws.size)

        // 第一遍：先识别能独立判断频道的分类
        for (raw in raws) {
            if (raw.parentId in dirtyParentIds) continue
            val direct = mapCategory(raw, null) ?: continue
            resolvedById[direct.typeId] = direct
            mapped += direct
        }
        // 第二遍：把仅写子类型名（如「动作」「悬疑」）的二级分类按 type_pid 继承父频道
        for (raw in raws) {
            if (raw.typeId in resolvedById || raw.parentId in dirtyParentIds) continue
            val parentChannel = resolvedById[raw.parentId]?.channel ?: continue
            val child = mapCategory(raw, parentChannel) ?: continue
            resolvedById[child.typeId] = child
            mapped += child
        }
        return SiteCategories(siteKey, nowMs, mapped)
    }

    private fun detectChannel(name: String): Channel? {
        // 动漫优先于电影，避免「动画电影/动漫片」被误判或漏判
        if (Regex("(动漫|番剧|国漫|日漫|美漫|动画)").containsMatchIn(name)) {
            return if (name.contains("电影") && !name.contains("动漫")) Channel.MOVIE else Channel.ANIME
        }
        if (Regex("(综艺|真人秀|脱口秀|晚会|选秀|相声|曲艺|音综)").containsMatchIn(name)) {
            return Channel.VARIETY
        }
        if (Regex("(电视剧|连续剧|剧集|国产剧|内地剧|大陆剧|港剧|香港剧|台剧|台湾剧|美剧|欧美剧|日剧|韩剧|泰剧|海外剧|日韩剧|港台剧|网剧|短剧)").containsMatchIn(name)) {
            return Channel.SERIES
        }
        if (Regex("(电影|动作片|喜剧片|爱情片|科幻片|恐怖片|惊悚片|剧情片|战争片|纪录片|记录片|犯罪片|奇幻片|灾难片|悬疑片|微电影|武侠片|古装片|家庭片|4K片|蓝光片)").containsMatchIn(name)) {
            return Channel.MOVIE
        }
        return null
    }

    private fun isLikelyParentCategory(name: String, parentId: String, channel: Channel): Boolean {
        val exactParentName = when (channel) {
            Channel.MOVIE -> name == "电影" || name == "电影片"
            Channel.SERIES -> name == "电视剧" || name == "连续剧" || name == "剧集"
            Channel.ANIME -> name == "动漫" || name == "动画" || name == "番剧"
            Channel.VARIETY -> name == "综艺" || name == "综艺节目"
            Channel.FEATURED -> false
        }
        if (exactParentName) return true
        return parentId == "0" && name.length <= 4 && detectChannel(name) == channel
    }

    private fun extractSubGenres(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<String>(3)
        for ((genre, regex) in SUB_GENRE_RULES) {
            if (regex.containsMatchIn(text)) out += genre
        }
        return out
    }

    /**
     * 读取或刷新单站分类表（单站磁盘缓存 24 小时）。
     */
    suspend fun loadSiteCategories(
        context: Context?,
        site: SourceCatalog.Site,
        cacheRoot: File? = defaultCacheRoot(context),
        fetcher: HttpFetcher = defaultFetcher,
        nowMs: Long = System.currentTimeMillis(),
        timeoutMs: Int = SITE_TIMEOUT_MS.toInt(),
    ): SiteCategories? {
        categoryMem[site.key]?.let { cached ->
            if (nowMs - cached.fetchedAtMs < CATEGORY_TTL_MS) return cached
        }
        val diskFile = cacheRoot?.let { File(it, "cat_${hashKey(site.key)}.json") }
        if (diskFile != null && diskFile.exists()) {
            val fromDisk = runCatching { decodeCategories(diskFile.readText()) }.getOrNull()
            if (fromDisk != null && nowMs - fromDisk.fetchedAtMs < CATEGORY_TTL_MS) {
                categoryMem[site.key] = fromDisk
                return fromDisk
            }
        }
        val url = MacCms.buildQueryUrl(site.api, "ac=list")
        val body = withContext(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs.toLong()) { fetcher.get(url, timeoutMs) }
        } ?: return diskFile?.takeIf { it.exists() }?.let { runCatching { decodeCategories(it.readText()) }.getOrNull() }
        val parsed = parseCategoriesResponse(site.key, body, nowMs) ?: return null
        categoryMem[site.key] = parsed
        if (diskFile != null) {
            withContext(Dispatchers.IO) { writeAtomic(diskFile, encodeCategories(parsed)) }
        }
        return parsed
    }

    /**
     * 获取「精选」首页聚合片库：
     * - 首先同步读取本地 SWR 缓存，有则立即回调 `onCached`（0ms 亮屏）；
     * - 随后通过动态健康池并发拉取多站最新数据，按共识合并后回调并返回最新 [FeaturedFeed]。
     */
    suspend fun loadFeatured(
        context: Context?,
        sitesOverride: List<SourceCatalog.Site>? = null,
        cacheRoot: File? = defaultCacheRoot(context),
        fetcher: HttpFetcher = defaultFetcher,
        poolSize: Int = DEFAULT_POOL_SIZE,
        minHealthySites: Int = MIN_HEALTHY_SITES,
        timeoutMs: Long = SITE_TIMEOUT_MS,
        nowMs: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false,
        onCached: (FeaturedFeed) -> Unit = {},
    ): FeaturedFeed {
        val cached = readFeaturedCache(cacheRoot)
        if (cached != null && !cached.isEmpty) {
            onCached(cached)
            if (!forceRefresh && nowMs - cached.updatedAtMs < FEED_SWR_STALE_MS) {
                return cached
            }
        }

        val sites = sitesOverride ?: context?.let { SourceCatalog.enabledSites(it) }.orEmpty()
        if (sites.isEmpty()) {
            return cached ?: FeaturedFeed(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), fromCache = false, activeSites = 0, failedSites = 0, updatedAtMs = nowMs)
        }

        // 先拉取最新 1 页综合（不带 t），再针对未出够各频道的站补拉分类，并发共享同一批健康站
        val batch = fetchPoolHits(
            context = context,
            sites = sites,
            channel = Channel.FEATURED,
            subGenre = "全部",
            page = 1,
            cacheRoot = cacheRoot,
            fetcher = fetcher,
            poolSize = poolSize,
            minHealthySites = minHealthySites,
            timeoutMs = timeoutMs,
            nowMs = nowMs,
        )

        if (batch.hits.isEmpty() && cached != null && !cached.isEmpty) {
            return cached
        }

        val allConsensus = mergeConsensus(
            hits = batch.hits,
            channelHint = Channel.FEATURED,
            sort = SortOrder.CONSENSUS,
            nowMs = nowMs,
            siteCategories = batch.categories,
        )

        // 「12月4日26-27赛季NBA常规赛爵士vs开拓者」这类赛事回放会成片涌进站点分类，
        // 一进货架就是十几张一模一样的篮球图，看起来像列表没刷新。它们不是影视内容，
        // 在精选页直接筛掉；筛完不够数时（片库本来就少）就退回不筛，不能把整个首页筛空。
        val curated = allConsensus.filterNot { isEventTitle(it.name) }
        val shelfSource = if (curated.size >= 24) curated else allConsensus
        android.util.Log.i(
            "CatalogPool",
            "精选候选 ${allConsensus.size} 条，筛掉赛事回放后 ${curated.size} 条",
        )

        // 各频道先留出 40 条候选，等「近期热播」定下来再做跨架去重。
        // 只留 16 条就裁会让去重没有余量：热播取的是全站共识前 16，而剧集/电影本来就是
        // 同一批条目，两架撞掉一半后，后面的架只剩十来张，补都补不回来。
        val (movieCand, seriesCand, animeCand, varietyCand) = coroutineScope {
            val m = async { channelCandidates(shelfSource, context, sites, Channel.MOVIE, cacheRoot, fetcher, poolSize, minHealthySites, timeoutMs, nowMs) }
            val s = async { channelCandidates(shelfSource, context, sites, Channel.SERIES, cacheRoot, fetcher, poolSize, minHealthySites, timeoutMs, nowMs) }
            val a = async { channelCandidates(shelfSource, context, sites, Channel.ANIME, cacheRoot, fetcher, poolSize, minHealthySites, timeoutMs, nowMs) }
            val v = async { channelCandidates(shelfSource, context, sites, Channel.VARIETY, cacheRoot, fetcher, poolSize, minHealthySites, timeoutMs, nowMs) }
            listOf(m.await(), s.await(), a.await(), v.await())
        }

        val hot = collapseLookalikes(shelfSource).take(16)

        // 同一部片只能出现在一个货架上。以前「近期热播」和「热播剧集」前五张完全一样，
        // 用户往下翻三架看到的还是同一批片，会以为列表没刷新。
        val taken = HashSet<String>(64)
        hot.forEach { taken.add(it.key) }
        fun takeFresh(candidates: List<ConsensusItem>): List<ConsensusItem> {
            val out = ArrayList<ConsensusItem>(16)
            for (item in candidates) {
                if (!taken.add(item.key)) continue
                out.add(item)
                if (out.size >= 16) break
            }
            return out
        }
        val movies = takeFresh(collapseLookalikes(movieCand))
        val series = takeFresh(collapseLookalikes(seriesCand))
        val anime = takeFresh(collapseLookalikes(animeCand))
        val variety = takeFresh(collapseLookalikes(varietyCand))
        android.util.Log.i(
            "CatalogPool",
            "货架条数 hot=${hot.size} movie=${movies.size}/${movieCand.size} series=${series.size}/${seriesCand.size} anime=${anime.size}/${animeCand.size} variety=${variety.size}/${varietyCand.size}",
        )
        val heroCandidates = (allConsensus.filter { it.pic.startsWith("http") && it.playable } +
            movies.filter { it.pic.startsWith("http") && it.playable } +
            series.filter { it.pic.startsWith("http") && it.playable })
            .distinctBy { it.key }
            .sortedByDescending { it.consensusScore }
            .take(5)

        val feed = FeaturedFeed(
            hero = heroCandidates,
            hot = hot,
            movies = movies,
            series = series,
            anime = anime,
            variety = variety,
            fromCache = false,
            activeSites = batch.succeededSites,
            failedSites = batch.failedSites,
            updatedAtMs = nowMs,
        )
        if (!feed.isEmpty && cacheRoot != null) {
            withContext(Dispatchers.IO) {
                writeAtomic(File(cacheRoot, featuredCacheName()), encodeFeatured(feed))
                // 刚拉回来的也放进内存，下一轮刷新直接命中，不用再解析一遍
                rememberFeatured(feed, cacheRoot)
            }
        }
        return if (feed.isEmpty && cached != null) cached else feed
    }

    private suspend fun fetchChannelFallback(
        context: Context?,
        sites: List<SourceCatalog.Site>,
        channel: Channel,
        cacheRoot: File?,
        fetcher: HttpFetcher,
        poolSize: Int,
        minHealthySites: Int,
        timeoutMs: Long,
        nowMs: Long,
    ): List<ConsensusItem> {
        val batch = fetchPoolHits(
            context = context,
            sites = sites,
            channel = channel,
            subGenre = "全部",
            page = 1,
            cacheRoot = cacheRoot,
            fetcher = fetcher,
            poolSize = minOf(poolSize, 4),
            minHealthySites = minOf(minHealthySites, 2),
            timeoutMs = timeoutMs,
            nowMs = nowMs,
        )
        return mergeConsensus(
            hits = batch.hits,
            channelHint = channel,
            sort = SortOrder.CONSENSUS,
            nowMs = nowMs,
            siteCategories = batch.categories,
        )
    }

    /**
     * 获取单个频道分类页的海报墙数据（支持子类型、地区、排序与翻页，第 1 页带 0ms SWR 缓存）。
     */
    suspend fun loadChannel(
        context: Context?,
        channel: Channel,
        subGenre: String = "全部",
        area: String = "全部",
        year: String = "全部",
        status: String = "全部",
        sort: SortOrder = SortOrder.CONSENSUS,
        page: Int = 1,
        sitesOverride: List<SourceCatalog.Site>? = null,
        cacheRoot: File? = defaultCacheRoot(context),
        fetcher: HttpFetcher = defaultFetcher,
        poolSize: Int = DEFAULT_POOL_SIZE,
        minHealthySites: Int = MIN_HEALTHY_SITES,
        timeoutMs: Long = SITE_TIMEOUT_MS,
        nowMs: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false,
        onCached: (ChannelFeed) -> Unit = {},
        onPartialItems: (List<ConsensusItem>) -> Unit = {},
    ): ChannelFeed {
        val cacheKey = if (page == 1) channelCacheName(channel, subGenre, area, sort) else null
        val cached = if (cacheKey != null) readChannelCache(cacheRoot, cacheKey) else null
        if (cached != null && cached.items.isNotEmpty()) {
            onCached(cached)
            if (!forceRefresh && nowMs - cached.updatedAtMs < FEED_SWR_STALE_MS) {
                return cached
            }
        }

        val sites = sitesOverride ?: context?.let { SourceCatalog.enabledSites(it) }.orEmpty()
        if (sites.isEmpty()) {
            return cached ?: ChannelFeed(channel, subGenre, area, sort, page, emptyList(), fromCache = false, activeSites = 0, failedSites = 0, hasMore = false, updatedAtMs = nowMs)
        }

        val batch = fetchPoolHits(
            context = context,
            sites = sites,
            channel = channel,
            subGenre = subGenre,
            page = page,
            cacheRoot = cacheRoot,
            fetcher = fetcher,
            poolSize = poolSize,
            minHealthySites = minHealthySites,
            timeoutMs = timeoutMs,
            nowMs = nowMs,
            onPartial = { partialHits, partialCats ->
                // 流式：第一波站点（约 6 站，1~3s）回来就先合并渲染，不等全部 14 站。
                val merged = mergeConsensus(
                    hits = partialHits,
                    channelHint = channel,
                    sort = sort,
                    nowMs = nowMs,
                    siteCategories = partialCats,
                )
                onPartialItems(merged.filter { item ->
                    matchesChannel(item, channel) &&
                        matchesSubGenre(item, subGenre) &&
                        matchesArea(item, area) &&
                        matchesYear(item, year) &&
                        matchesStatus(item, status)
                })
            },
        )

        if (batch.hits.isEmpty() && cached != null && cached.items.isNotEmpty()) {
            return cached
        }

        val merged = mergeConsensus(
            hits = batch.hits,
            channelHint = channel,
            sort = sort,
            nowMs = nowMs,
            siteCategories = batch.categories,
        ).filter { item ->
            matchesChannel(item, channel) &&
                matchesSubGenre(item, subGenre) &&
                matchesArea(item, area) &&
                matchesYear(item, year) &&
                matchesStatus(item, status)
        }

        val feed = ChannelFeed(
            channel = channel,
            subGenre = subGenre,
            area = area,
            sort = sort,
            page = page,
            items = merged,
            fromCache = false,
            activeSites = batch.succeededSites,
            failedSites = batch.failedSites,
            hasMore = batch.rawCount >= 12 && merged.isNotEmpty(),
            updatedAtMs = nowMs,
        )
        if (cacheKey != null && merged.isNotEmpty() && cacheRoot != null) {
            withContext(Dispatchers.IO) {
                writeAtomic(File(cacheRoot, cacheKey), encodeChannel(feed))
            }
        }
        return if (merged.isEmpty() && cached != null) cached else feed
    }

    private data class PoolBatch(
        val hits: List<MacCms.Hit>,
        val categories: Map<String, SiteCategories>,
        val succeededSites: Int,
        val failedSites: Int,
        val rawCount: Int,
    )

    private suspend fun fetchPoolHits(
        context: Context?,
        sites: List<SourceCatalog.Site>,
        channel: Channel,
        subGenre: String,
        page: Int,
        cacheRoot: File?,
        fetcher: HttpFetcher,
        poolSize: Int,
        minHealthySites: Int,
        timeoutMs: Long,
        nowMs: Long,
        onPartial: ((List<MacCms.Hit>, Map<String, SiteCategories>) -> Unit)? = null,
    ): PoolBatch {
        val tried = HashSet<String>()
        val hits = Collections.synchronizedList(ArrayList<MacCms.Hit>())
        val cats = ConcurrentHashMap<String, SiteCategories>()
        val succeeded = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val rawTotal = AtomicInteger(0)

        var wave = 0
        while (wave < 2 && tried.size < sites.size) {
            val need = if (wave == 0) poolSize else (minHealthySites - succeeded.get() + 2).coerceAtLeast(2)
            val batchSites = pickPoolSites(context, sites, tried, need, nowMs)
            if (batchSites.isEmpty()) break
            batchSites.forEach { tried += it.key }

            coroutineScope {
                batchSites.map { site ->
                    async(Dispatchers.IO) {
                        val started = System.currentTimeMillis()
                        // 精选页的 typeId 恒为空，分类表只用于事后把条目分到各频道栏里。
                        // 以前串行发，每站白等一次握手；现在先把它丢出去，列表请求同时发。
                        val catsJob = if (channel == Channel.FEATURED) {
                            async {
                                runCatching {
                                    loadSiteCategories(context, site, cacheRoot, fetcher, nowMs, timeoutMs.toInt())
                                }.getOrNull()
                            }
                        } else null
                        val siteCats = if (catsJob == null) {
                            loadSiteCategories(context, site, cacheRoot, fetcher, nowMs, timeoutMs.toInt())
                        } else null

                        val typeIds = when {
                            channel == Channel.FEATURED -> listOf("")
                            siteCats != null -> siteCats.typeIdsFor(channel, subGenre).ifEmpty { listOf("") }
                            else -> listOf("")
                        }
                        // 父分类常常是空壳（`t=电影` 只回 1 条），一个 typeId 不够：
                        // 按计划依次试，攒够 TYPE_ID_GOAL 条就停，最多 MAX_TYPE_IDS_PER_SITE 次。
                        // 各站从子分类的不同位置开始取，否则每页都是同一类（比如“电影页全是动作片”）。
                        val plan = if (typeIds.size > 1) {
                            val shift = ((site.key.hashCode() % typeIds.size) + typeIds.size) % typeIds.size
                            typeIds.drop(shift) + typeIds.take(shift)
                        } else {
                            typeIds
                        }
                        val collected = ArrayList<MacCms.Hit>()
                        var anyBody = false
                        var lastElapsed = 1
                        for ((attempt, typeId) in plan.withIndex()) {
                            val attemptStart = System.currentTimeMillis()
                            val queryParams = buildString {
                                append("ac=detail&pg=").append(page.coerceAtLeast(1))
                                if (typeId.isNotBlank()) {
                                    append("&t=").append(URLEncoder.encode(typeId, "UTF-8"))
                                }
                            }
                            val url = MacCms.buildQueryUrl(site.api, queryParams)
                            val body = withTimeoutOrNull(timeoutMs) {
                                fetcher.get(url, timeoutMs.toInt())
                            }
                            lastElapsed = (System.currentTimeMillis() - attemptStart).coerceAtLeast(1L).toInt()
                            if (body.isNullOrBlank()) {
                                // 第一枪打空算这站失败（冷却），后面補子分类时打空只是这个分类空。
                                if (attempt == 0) break
                                continue
                            }
                            val parsed = parseDetailList(site, body) ?: continue
                            anyBody = true
                            rawTotal.addAndGet(parsed.size)
                            collected += parsed.filter { !isDirtyHit(it) }
                            if (collected.size >= TYPE_ID_GOAL) break
                        }
                        // 列表已经到手，再把分类的收尾结果放进分栏映射，不让它拖慢首屏。
                        catsJob?.await()?.let { cats[site.key] = it }
                        if (!anyBody) {
                            failed.incrementAndGet()
                            cooldownUntil[site.key] = System.currentTimeMillis() + FAIL_COOLDOWN_MS
                            SiteHealthStore.recordProbe(context, site.key, ok = false, ttfbMs = lastElapsed, nowMs = nowMs)
                            return@async
                        }
                        cooldownUntil.remove(site.key)
                        succeeded.incrementAndGet()
                        SiteHealthStore.recordProbe(context, site.key, ok = true, ttfbMs = lastElapsed, nowMs = nowMs)
                        if (collected.isNotEmpty()) {
                            hits.addAll(collected)
                            // 每站一回来就流一次（不等整波）：首站 1~2s 就上卡。
                            onPartial?.let { cb ->
                                cb(synchronized(hits) { hits.toList() }, cats.toMap())
                            }
                        }
                    }
                }.awaitAll()
            }

            if (succeeded.get() >= minHealthySites) break
            wave++
        }

        return PoolBatch(
            hits = synchronized(hits) { hits.toList() },
            categories = cats,
            succeededSites = succeeded.get(),
            failedSites = failed.get(),
            rawCount = rawTotal.get(),
        )
    }

    /**
     * 从全部站点中按 [SiteHealthStore] 分数挑选本轮健康的候选站；
     * 最近失败并处于冷却窗的站自动后置，保证新站/备用站优先补位。
     */
    fun pickPoolSites(
        context: Context?,
        allSites: List<SourceCatalog.Site>,
        alreadyTried: Set<String> = emptySet(),
        count: Int = DEFAULT_POOL_SIZE,
        nowMs: Long = System.currentTimeMillis(),
    ): List<SourceCatalog.Site> {
        val remaining = allSites.filter { it.key !in alreadyTried }
        if (remaining.isEmpty()) return emptyList()
        val (cooled, healthy) = remaining.partition { site ->
            (cooldownUntil[site.key] ?: 0L) > nowMs
        }
        val rankedHealthy = SiteHealthStore.sortByHealth(
            context = context,
            items = healthy,
            keyOf = { it.key },
            episodesOf = { 1 },
            nowMs = nowMs,
        )
        val rankedCooled = SiteHealthStore.sortByHealth(
            context = context,
            items = cooled,
            keyOf = { it.key },
            episodesOf = { 1 },
            nowMs = nowMs,
        )
        return (rankedHealthy + rankedCooled).take(count.coerceAtLeast(1))
    }

    private fun parseDetailList(site: SourceCatalog.Site, jsonText: String): List<MacCms.Hit>? {
        val root = runCatching { MiniJson.parseObject(jsonText) }.getOrNull() ?: return null
        val list = MiniJson.objList(root, "list")
        if (list.isEmpty()) return emptyList()
        return list.mapNotNull { obj ->
            val hit = MacCms.hitFromMap(site, obj)
            if (hit.name.isBlank()) null else hit
        }
    }

    /**
     * 多站共识合并 + 降噪排序。
     */
    fun mergeConsensus(
        hits: List<MacCms.Hit>,
        channelHint: Channel = Channel.FEATURED,
        sort: SortOrder = SortOrder.CONSENSUS,
        nowMs: Long = System.currentTimeMillis(),
        context: Context? = null,
        siteCategories: Map<String, SiteCategories> = emptyMap(),
    ): List<ConsensusItem> {
        // 健康分在整次合并里不会变。以前直接写在排序比较器里，
        // 一次合并要调几百次 score()，每次都拿全局锁 + 算 7 天衰减，
        // 把主线程之外的 IO 线程全堵在同一把锁上。这里只算一次。
        val scoreCache = HashMap<String, Double>()
        fun healthOf(hit: MacCms.Hit): Double {
            val siteKey = hit.key.ifBlank { hit.site }
            return scoreCache.getOrPut(siteKey) { SiteHealthStore.score(context, siteKey, nowMs) }
        }

        val buckets = LinkedHashMap<String, MutableList<MacCms.Hit>>()
        for (hit in hits) {
            if (hit.name.isBlank() || isDirtyHit(hit)) continue
            val key = MacCms.squashName(hit.name)
            if (key.isBlank()) continue
            buckets.getOrPut(key) { ArrayList() }.add(hit)
        }

        val items = buckets.map { (key, rawHits) ->
            val deduped = rawHits.groupBy { it.site.ifBlank { it.key } }.values.map { sameSite ->
                sameSite.maxWithOrNull(
                    compareBy<MacCms.Hit> { it.playable }.thenBy { it.episodes.size }
                ) ?: sameSite.first()
            }.sortedWith(
                compareByDescending<MacCms.Hit> { it.playable }
                    .thenByDescending { healthOf(it) }
                    .thenByDescending { it.episodes.size }
            )

            val bestName = deduped.maxByOrNull { it.name.length }?.name ?: deduped.first().name
            // 以前只取第一个有效封面，其余站的全丢掉：那张图所在的图床一挂（SSL 重置、
            // 防盗链 403、源站删图），这部片就永远是占位字。现在全部留作备选。
            val picCandidates = deduped
                .map { it.pic.trim() }
                .filter { isValidPosterUrl(it) }
                .distinct()
            val pic = picCandidates.firstOrNull().orEmpty()
            val picAlts = picCandidates.drop(1).take(4)
            val playable = deduped.any { it.playable }
            val maxEps = deduped.maxOfOrNull { it.episodes.distinctBy { ep -> ep.label }.size } ?: 0
            val updatedAt = deduped.maxOfOrNull { it.updatedAtMs } ?: 0L
            val year = commonest(deduped) { it.year }
            val area = commonest(deduped) { it.area }
            val type = commonest(deduped) { it.type }
            val remarks = commonest(deduped) { it.remarks }
            val actor = commonest(deduped) { it.actor }
            val director = commonest(deduped) { it.director }
            val content = deduped.maxByOrNull { it.content.length }?.content.orEmpty()
            val channel = inferChannel(deduped, channelHint, siteCategories)

            val consensusCount = deduped.size
            val healthAvg = deduped.map { healthOf(it) }.average()
            val score = computeConsensusScore(
                consensusCount = consensusCount,
                playable = playable,
                hasValidPic = pic.isNotEmpty(),
                updatedAtMs = updatedAt,
                year = year,
                healthAvg = healthAvg,
                maxEpisodes = maxEps,
                nowMs = nowMs,
            )

            ConsensusItem(
                key = key,
                name = bestName,
                channel = channel,
                pic = pic,
                year = year,
                area = area,
                type = type,
                remarks = remarks,
                content = content,
                actor = actor,
                director = director,
                maxEpisodes = maxEps.coerceAtLeast(1),
                consensusCount = consensusCount,
                consensusScore = score,
                updatedAtMs = updatedAt,
                playable = playable,
                hits = deduped,
                picAlts = picAlts,
            )
        }

        return when (sort) {
            SortOrder.CONSENSUS -> items.sortedWith(
                compareByDescending<ConsensusItem> { it.consensusScore }
                    .thenByDescending { it.consensusCount }
                    .thenByDescending { it.updatedAtMs }
            )
            SortOrder.LATEST -> items.sortedWith(
                compareByDescending<ConsensusItem> { it.playable && it.pic.isNotEmpty() }
                    .thenByDescending { it.playable }
                    .thenByDescending { it.updatedAtMs }
                    .thenByDescending { it.year.toIntOrNull() ?: 0 }
                    .thenByDescending { it.consensusScore }
            )
        }
    }

    private fun computeConsensusScore(
        consensusCount: Int,
        playable: Boolean,
        hasValidPic: Boolean,
        updatedAtMs: Long,
        year: String,
        healthAvg: Double,
        maxEpisodes: Int,
        nowMs: Long,
    ): Double {
        val consensusPart = ln(1.0 + consensusCount) * 45.0 + (consensusCount - 1).coerceAtLeast(0) * 18.0
        val playablePart = if (playable) 60.0 else -120.0
        val picPart = if (hasValidPic) 28.0 else -60.0
        val ageMs = if (updatedAtMs > 0L) (nowMs - updatedAtMs).coerceAtLeast(0L) else Long.MAX_VALUE
        val recencyPart = when {
            ageMs <= 2L * 24 * 3600 * 1000L -> 22.0
            ageMs <= 7L * 24 * 3600 * 1000L -> 15.0
            ageMs <= 30L * 24 * 3600 * 1000L -> 8.0
            else -> 0.0
        } + when (year.trim().toIntOrNull() ?: 0) {
            in 2025..2030 -> 8.0
            in 2022..2024 -> 4.0
            else -> 0.0
        }
        val healthPart = healthAvg * 0.25
        val epPart = minOf(maxEpisodes, 40) * 0.2
        return consensusPart + playablePart + picPart + recencyPart + healthPart + epPart
    }

    fun isValidPosterUrl(pic: String): Boolean {
        val p = pic.trim()
        // 采集站常见 `//img.xxx/a.jpg` 这种协议相对地址，以前直接判非法整条丢掉。
        val full = if (p.startsWith("//")) "https:$p" else p
        if (!full.startsWith("http://") && !full.startsWith("https://")) return false
        val low = full.lowercase()
        return !low.contains("nopic") && !low.contains("default.gif") && !low.contains("err.jpg")
    }

    private fun inferChannel(
        hits: List<MacCms.Hit>,
        channelHint: Channel,
        siteCategories: Map<String, SiteCategories>,
    ): Channel {
        val votes = HashMap<Channel, Int>()
        for (hit in hits) {
            val fromType = detectChannel(hit.type) ?: detectChannel(hit.vodClass)
            if (fromType != null) {
                votes[fromType] = (votes[fromType] ?: 0) + 2
            } else if (hit.episodes.size <= 1 && hit.type.contains("片")) {
                votes[Channel.MOVIE] = (votes[Channel.MOVIE] ?: 0) + 1
            }
            val sc = siteCategories[hit.key]
            if (sc != null && hit.type.isNotBlank()) {
                sc.categories.firstOrNull { it.typeName == hit.type }?.let { mc ->
                    votes[mc.channel] = (votes[mc.channel] ?: 0) + 2
                }
            }
        }
        val voted = votes.maxByOrNull { it.value }?.key
        if (voted != null) return voted
        if (channelHint != Channel.FEATURED) return channelHint
        return if (hits.any { it.episodes.size > 1 }) Channel.SERIES else Channel.MOVIE
    }

    private fun matchesChannel(item: ConsensusItem, channel: Channel): Boolean {
        if (channel == Channel.FEATURED) return true
        return item.channel == channel
    }

    private fun matchesSubGenre(item: ConsensusItem, subGenre: String): Boolean {
        if (subGenre.isBlank() || subGenre == "全部") return true
        val rule = SUB_GENRE_RULES.firstOrNull { it.first == subGenre }?.second
        val combined = buildString {
            append(item.type).append(' ')
            append(item.area).append(' ')
            append(item.hits.joinToString(" ") { it.vodClass + " " + it.type })
        }
        if (combined.contains(subGenre)) return true
        return rule?.containsMatchIn(combined) == true
    }

    private fun matchesArea(item: ConsensusItem, area: String): Boolean {
        if (area.isBlank() || area == "全部") return true
        val rawArea = item.area.trim()
        val combined = rawArea + " " + item.type
        if (combined.contains(area)) return true
        val alias = AREA_ALIASES[area] ?: return false
        return alias.containsMatchIn(combined)
    }

    /** 年份筛选：item.year 是采集站给的年份字符串（有的脏，如「2026」混着别的）。 */
    private fun matchesYear(item: ConsensusItem, year: String): Boolean {
        if (year.isBlank() || year == "全部") return true
        if (year == "更早") return item.year.trim().toIntOrNull()?.let { it < 2024 } == true
        val wanted = year.toIntOrNull() ?: return false
        return item.year.trim().split(' ', ',').any { it.toIntOrNull() == wanted }
    }

    /** 状态筛选：备注里「完结/全集」算完结，「更新至」算更新中。 */
    private fun matchesStatus(item: ConsensusItem, status: String): Boolean {
        if (status.isBlank() || status == "全部") return true
        val r = item.remarks
        return when (status) {
            "完结" -> r.contains("完结") || r.contains("全集")
            "更新中" -> r.contains("更新") || r.contains("第") || r.contains("期")
            else -> true
        }
    }

    private fun commonest(list: List<MacCms.Hit>, pick: (MacCms.Hit) -> String): String =
        list.map(pick).filter { it.isNotBlank() }
            .groupingBy { it }.eachCount()
            .maxByOrNull { it.value }?.key.orEmpty()

    // ---------- 24h 分类缓存 & 0ms SWR 片库缓存 ----------

    fun defaultCacheRoot(context: Context?): File? {
        if (context == null) return null
        val app = context.applicationContext ?: context
        return File(app.filesDir, "catalog_cache").apply { mkdirs() }
    }

    /**
     * 只查内存，绝不读盘、绝不解析。给 UI 线程用：
     * 搜索页要拿真实热播片名当"热门片名"，但 473KB 的 feed 不能在主线程现读。
     */
    fun peekFeatured(cacheRoot: File?): FeaturedFeed? {
        val root = cacheRoot?.absolutePath ?: return null
        return featuredMem?.takeIf { featuredRoot == root }
    }

    fun readFeaturedCache(cacheRoot: File?): FeaturedFeed? {
        val root = cacheRoot?.absolutePath ?: return null
        featuredMem?.let { if (featuredRoot == root) return it }
        // 同一个进程里 feed_featured.json 动辄几百 KB，反复解析很贵，且首屏每刷新一次就一次。
        // 只让一个线程读盘，其余等在锁上；读进来之后后面全是内存命中。
        synchronized(featuredLoadLock) {
            featuredMem?.let { if (featuredRoot == root) return it }
            val file = File(root, featuredCacheName())
            if (!file.exists()) return null
            val t0 = System.currentTimeMillis()
            val text = runCatching { file.readText() }.getOrNull() ?: return null
            val t1 = System.currentTimeMillis()
            val parsed = runCatching { decodeFeatured(text) }.getOrNull() ?: return null
            val t2 = System.currentTimeMillis()
            android.util.Log.i(
                "CatalogPool",
                "feed 缓存 ${text.length / 1024}KB 读盘 ${t1 - t0}ms 解析 ${t2 - t1}ms",
            )
            featuredMem = parsed
            featuredRoot = root
            return parsed
        }
    }

    /** 后台预读首页缓存，让首屏请求直接拿内存结果，而不是现读现解析。 */
    fun warm(context: Context?, cacheRoot: File? = defaultCacheRoot(context)) {
        if (featuredMem != null) return
        val root = cacheRoot ?: return
        // 不要 MIN_PRIORITY：warm 抢的是首屏要用的同一把 featuredLoadLock，
        // 把优先级降到最低等于让首屏干等它把 473KB 解析完。
        Thread({ runCatching { readFeaturedCache(root) } }, "catalog-warm").apply {
            isDaemon = true
            start()
        }
    }

    private fun rememberFeatured(feed: FeaturedFeed, cacheRoot: File?) {
        val root = cacheRoot?.absolutePath ?: return
        synchronized(featuredLoadLock) {
            featuredMem = feed
            featuredRoot = root
        }
    }

    fun readChannelCache(
        cacheRoot: File?,
        cacheName: String,
    ): ChannelFeed? {
        val file = cacheRoot?.let { File(it, cacheName) } ?: return null
        if (!file.exists()) return null
        return runCatching { decodeChannel(file.readText()) }.getOrNull()
    }

    fun channelCacheName(channel: Channel, subGenre: String, area: String, sort: SortOrder): String {
        // 带上版本号：取数方式一改（比如改成父类打空就补子分类），
        // 旧缓存里的「共 1 部」会一直挂在页面上 15 分钟。
        val key = "v${CHANNEL_CACHE_VERSION}_${channel.id}_${subGenre}_${area}_${sort.id}"
        return "feed_${hashKey(key)}.json"
    }

    private const val CHANNEL_CACHE_VERSION = 2

    fun clearSessionCooldownsForTest() {
        cooldownUntil.clear()
        categoryMem.clear()
    }

    /** 切换/导入配置后清空片库与分类缓存，确保新站立即参与聚合。 */
    fun invalidateCache(context: Context?, cacheRoot: File? = defaultCacheRoot(context)) {
        cooldownUntil.clear()
        categoryMem.clear()
        synchronized(featuredLoadLock) {
            featuredMem = null
            featuredRoot = null
        }
        cacheRoot?.listFiles()?.forEach { it.delete() }
    }

    private fun hashKey(raw: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun writeAtomic(file: File, content: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "cache write failed: ${file.name}", it) }
    }

    private fun encodeCategories(sc: SiteCategories): String {
        val cats = sc.categories.map { c ->
            mapOf(
                "id" to c.typeId,
                "name" to c.typeName,
                "ch" to c.channel.id,
                "sub" to c.subGenres,
                "parent" to c.isParent,
            )
        }
        return MiniJson.encode(
            mapOf(
                "siteKey" to sc.siteKey,
                "at" to sc.fetchedAtMs,
                "cats" to cats,
            )
        )
    }

    private fun decodeCategories(text: String): SiteCategories? {
        val root = MiniJson.parseObject(text) ?: return null
        val siteKey = MiniJson.str(root, "siteKey")
        val at = MiniJson.lng(root, "at")
        if (siteKey.isBlank()) return null
        val cats = MiniJson.objList(root, "cats").mapNotNull { m ->
            val id = MiniJson.str(m, "id")
            val name = MiniJson.str(m, "name")
            if (id.isBlank() || name.isBlank() || isDirtyCategory(name)) return@mapNotNull null
            MappedCategory(
                typeId = id,
                typeName = name,
                channel = Channel.fromId(MiniJson.str(m, "ch")),
                subGenres = MiniJson.strList(m, "sub"),
                isParent = (m["parent"] as? Boolean) == true,
            )
        }
        return SiteCategories(siteKey, at, cats)
    }

    private fun encodeFeatured(feed: FeaturedFeed): String = MiniJson.encode(
        mapOf(
            "at" to feed.updatedAtMs,
            "active" to feed.activeSites,
            "failed" to feed.failedSites,
            "hero" to feed.hero.map(::encodeItem),
            "hot" to feed.hot.map(::encodeItem),
            "movies" to feed.movies.map(::encodeItem),
            "series" to feed.series.map(::encodeItem),
            "anime" to feed.anime.map(::encodeItem),
            "variety" to feed.variety.map(::encodeItem),
        )
    )

    private fun decodeFeatured(text: String): FeaturedFeed? {
        val root = MiniJson.parseObject(text) ?: return null
        return FeaturedFeed(
            hero = MiniJson.objList(root, "hero").mapNotNull(::decodeItem),
            hot = MiniJson.objList(root, "hot").mapNotNull(::decodeItem),
            movies = MiniJson.objList(root, "movies").mapNotNull(::decodeItem),
            series = MiniJson.objList(root, "series").mapNotNull(::decodeItem),
            anime = MiniJson.objList(root, "anime").mapNotNull(::decodeItem),
            variety = MiniJson.objList(root, "variety").mapNotNull(::decodeItem),
            fromCache = true,
            activeSites = MiniJson.int(root, "active"),
            failedSites = MiniJson.int(root, "failed"),
            updatedAtMs = MiniJson.lng(root, "at"),
        )
    }

    private fun encodeChannel(feed: ChannelFeed): String = MiniJson.encode(
        mapOf(
            "ch" to feed.channel.id,
            "sub" to feed.subGenre,
            "area" to feed.area,
            "sort" to feed.sort.id,
            "pg" to feed.page,
            "more" to feed.hasMore,
            "at" to feed.updatedAtMs,
            "active" to feed.activeSites,
            "failed" to feed.failedSites,
            "items" to feed.items.map(::encodeItem),
        )
    )

    private fun decodeChannel(text: String): ChannelFeed? {
        val root = MiniJson.parseObject(text) ?: return null
        return ChannelFeed(
            channel = Channel.fromId(MiniJson.str(root, "ch")),
            subGenre = MiniJson.str(root, "sub", "全部"),
            area = MiniJson.str(root, "area", "全部"),
            sort = SortOrder.fromId(MiniJson.str(root, "sort", SortOrder.CONSENSUS.id)),
            page = MiniJson.int(root, "pg", 1),
            items = MiniJson.objList(root, "items").mapNotNull(::decodeItem),
            fromCache = true,
            activeSites = MiniJson.int(root, "active"),
            failedSites = MiniJson.int(root, "failed"),
            hasMore = (root["more"] as? Boolean) != false,
            updatedAtMs = MiniJson.lng(root, "at"),
        )
    }

    private fun encodeItem(item: ConsensusItem): Map<String, Any?> = mapOf(
        "key" to item.key,
        "name" to item.name,
        "ch" to item.channel.id,
        "pic" to item.pic,
        "pics" to item.picAlts,
        "year" to item.year,
        "area" to item.area,
        "type" to item.type,
        "remarks" to item.remarks,
        "content" to item.content,
        "actor" to item.actor,
        "director" to item.director,
        "maxEps" to item.maxEpisodes,
        "cc" to item.consensusCount,
        "score" to item.consensusScore,
        "at" to item.updatedAtMs,
        "playable" to item.playable,
        "hits" to item.hits.take(6).map(::encodeHit),
    )

    private fun decodeItem(m: Map<String, Any?>): ConsensusItem? {
        val key = MiniJson.str(m, "key")
        val name = MiniJson.str(m, "name")
        if (key.isBlank() || name.isBlank() || isDirtyCategory(name)) return null
        val hits = MiniJson.objList(m, "hits").mapNotNull(::decodeHit)
        if (hits.isEmpty()) return null
        return ConsensusItem(
            key = key,
            name = name,
            channel = Channel.fromId(MiniJson.str(m, "ch")),
            pic = MiniJson.str(m, "pic"),
            picAlts = (m["pics"] as? List<*>)?.mapNotNull { (it as? String)?.takeIf(String::isNotBlank) }
                ?: emptyList(),
            year = MiniJson.str(m, "year"),
            area = MiniJson.str(m, "area"),
            type = MiniJson.str(m, "type"),
            remarks = MiniJson.str(m, "remarks"),
            content = MiniJson.str(m, "content"),
            actor = MiniJson.str(m, "actor"),
            director = MiniJson.str(m, "director"),
            maxEpisodes = MiniJson.int(m, "maxEps", 1),
            consensusCount = MiniJson.int(m, "cc", hits.size),
            consensusScore = (m["score"] as? Number)?.toDouble() ?: 0.0,
            updatedAtMs = MiniJson.lng(m, "at"),
            playable = (m["playable"] as? Boolean) == true,
            hits = hits,
        )
    }

    private fun encodeHit(h: MacCms.Hit): Map<String, Any?> = mapOf(
        "site" to h.site,
        "key" to h.key,
        "api" to h.api,
        "vodId" to h.vodId,
        "name" to h.name,
        "pic" to h.pic,
        "year" to h.year,
        "area" to h.area,
        "type" to h.type,
        "remarks" to h.remarks,
        "actor" to h.actor,
        "director" to h.director,
        "content" to h.content,
        "vc" to h.vodClass,
        "at" to h.updatedAtMs,
        "eps" to h.episodes.take(200).map { listOf(it.name, it.url) },
    )

    @Suppress("UNCHECKED_CAST")
    private fun decodeHit(m: Map<String, Any?>): MacCms.Hit? {
        val name = MiniJson.str(m, "name")
        val api = MiniJson.str(m, "api")
        if (name.isBlank() || api.isBlank()) return null
        val rawEps = m["eps"] as? List<Any?> ?: emptyList()
        val eps = rawEps.mapNotNull { entry ->
            val pair = entry as? List<Any?> ?: return@mapNotNull null
            val epName = pair.getOrNull(0)?.toString().orEmpty()
            val epUrl = pair.getOrNull(1)?.toString().orEmpty()
            if (epName.isBlank() || epUrl.isBlank()) null else EpisodeSource.Episode(epName, epUrl)
        }
        return MacCms.Hit(
            site = MiniJson.str(m, "site"),
            key = MiniJson.str(m, "key"),
            api = api,
            vodId = MiniJson.str(m, "vodId"),
            name = name,
            pic = MiniJson.str(m, "pic"),
            year = MiniJson.str(m, "year"),
            area = MiniJson.str(m, "area"),
            type = MiniJson.str(m, "type"),
            remarks = MiniJson.str(m, "remarks"),
            actor = MiniJson.str(m, "actor"),
            director = MiniJson.str(m, "director"),
            content = MiniJson.str(m, "content"),
            episodes = eps,
            match = 0,
            vodClass = MiniJson.str(m, "vc"),
            updatedAtMs = MiniJson.lng(m, "at"),
        )
    }
}
