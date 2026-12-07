package app.orchard.tv.player

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.orchard.tv.system.CatalogPool
import app.orchard.tv.system.ConfigStore
import app.orchard.tv.system.MacCms
import app.orchard.tv.system.SiteHealthStore
import app.orchard.tv.system.SourceCatalog
import app.orchard.tv.system.TvBoxConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Aerial Play 主界面（第二阶段重构）：
 *
 * 1. **顶部轻导航栏**：精选 | 电影 | 电视剧 | 动漫 | 综艺 | 🔍 搜索 | 导入配置；
 * 2. **「精选」首页**：顶部 Hero 焦点横幅（续播优先 + 多站共识热播左右切换）+ 最近在看 + 我的追剧 + 多站共识货架；
 * 3. **频道海报墙**：子类型 / 地区 / 排序筛选 + 5 列标准 2:3 竖版海报网格 + 触底自动翻页；
 * 4. **「🔍 搜索」页签**：保留原搜索框、手机输入提示、历史词、2 列结果与 `-e q` / `--es cfg` 深链；
 * 5. **全链路遥控器焦点闭环**：顶栏 ↔ Hero ↔ 续播/追剧 ↔ 货架 / 5 列网格精准衔接，不丢焦、不乱跳。
 */
class HomeActivity : android.app.Activity() {

    // 两档动效曲线，全界面共用：进入用「快起慢收」把视线一把推到位，
    // 退出用对称曲线慢慢退，避免焦点左右扫时像在抖。
    private val EASE_OUT = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    private val EASE_IN_OUT = PathInterpolator(0.4f, 0f, 0.2f, 1f)


    private enum class Tab(val channel: CatalogPool.Channel?) {
        FEATURED(CatalogPool.Channel.FEATURED),
        MOVIE(CatalogPool.Channel.MOVIE),
        SERIES(CatalogPool.Channel.SERIES),
        ANIME(CatalogPool.Channel.ANIME),
        VARIETY(CatalogPool.Channel.VARIETY),
        SEARCH(null),
    }

    private sealed class HeroSlide {
        data class FromResume(val resume: Resume) : HeroSlide()
        data class FromConsensus(val item: CatalogPool.ConsensusItem) : HeroSlide()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var searchJob: Job? = null
    private var searchGeneration = 0

    /** 搜索是不是真的还在跑。协程体里看 searchJob.isActive 永远是 true（自己还没返回），
     *  导致「搜完没命中」时停止键不消失、空态也出不来。 */
    private var searchRunning = false
    private var featuredJob: Job? = null
    private var channelJob: Job? = null
    private var favLookupJob: Job? = null

    // 顶部轻导航栏
    private lateinit var navFeatured: TextView
    private lateinit var navMovie: TextView
    private lateinit var navSeries: TextView
    private lateinit var navAnime: TextView
    private lateinit var navVariety: TextView
    private lateinit var navSearch: TextView
    private lateinit var importBtn: TextView
    private lateinit var navControls: List<TextView>

    // 三个主内容容器
    private lateinit var featuredContainer: ScrollView
    private lateinit var featuredBody: ViewGroup
    private lateinit var channelContainer: LinearLayout
    private lateinit var searchContainer: LinearLayout

    // 精选首页控件
    private lateinit var heroCard: View
    private lateinit var heroPoster: ImageView
    private lateinit var heroBadge: TextView
    private lateinit var heroDots: LinearLayout
    private lateinit var heroTitle: TextView
    private lateinit var heroMeta: TextView
    private lateinit var heroSynopsis: TextView
    private lateinit var heroCorner: TextView
    private lateinit var tabContentRoot: View
    private lateinit var firstShelfBox: LinearLayout
    private lateinit var recentBox: View
    private lateinit var recentRow: LinearLayout
    private lateinit var favBox: View
    private lateinit var favRow: LinearLayout
    private lateinit var shelvesBox: LinearLayout
    private lateinit var featuredStatusBox: View
    private lateinit var featuredProgress: View
    private lateinit var featuredStatusText: TextView
    private lateinit var featuredActionRow: View
    private lateinit var featuredRetryBtn: TextView
    private lateinit var featuredSettingsBtn: TextView
    private lateinit var featuredSearchBtn: TextView

    // 频道海报墙控件
    private lateinit var genreRow: LinearLayout
    private lateinit var areaRow: LinearLayout
    private lateinit var yearRow: LinearLayout
    private lateinit var statusRow: LinearLayout
    private lateinit var sortChip: TextView
    private lateinit var channelStatus: TextView
    private lateinit var channelProgress: ProgressBar
    private lateinit var channelGrid: RecyclerView
    private lateinit var channelLoadMorePill: TextView
    private lateinit var channelEmptyBox: View
    private lateinit var channelEmptyProgress: View
    private lateinit var channelEmpty: TextView
    private lateinit var channelActionRow: View
    private lateinit var channelRetryBtn: TextView
    private lateinit var channelSettingsBtn: TextView
    private lateinit var channelAdapter: PosterWallAdapter

    // 搜索页签控件
    private lateinit var query: EditText
    private lateinit var pinyinBtn: TextView
    private lateinit var phoneBtn: TextView
    private lateinit var stopSearchBtn: TextView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var list: RecyclerView
    private lateinit var clear: TextView
    private lateinit var historyBox: View
    private lateinit var historyBar: View
    private lateinit var historyRow: LinearLayout
    private lateinit var tip: TextView
    private lateinit var idleBox: View
    private lateinit var idleIcon: ImageView
    private lateinit var idleTitle: TextView
    private lateinit var idleSamples: LinearLayout
    private val sampleChips = ArrayList<TextView>()

    /** 上一次搜完一个源都没命中时的关键词；非空时空态改成「没找到 xxx」并给热门片名。 */
    private var searchMiss: String? = null

    private val searchAdapter = ShowAdapter(
        onClick = { show -> openShow(show) },
        upTarget = { query.id },
    )

    // 运行态
    private var activeTab: Tab = Tab.FEATURED
    private var suppressTabFocusSwitch = false

    /** 每个频道页签上次的状态：筛选条件 + 卡片 + 焦点位置。切回时瞬间还原，
     * 不清屏、不闪「正在聚合片库」——那才是「每次切换都重新加载」观感的来源。 */
    private val tabState = HashMap<Tab, TabSnapshot>()
    private var channelPreloaded = false
    private var channelPersonalRows: LinearLayout? = null
    /** 个人行数据签名：没变就不重建（原来每次切页签都重建 12 张迷你卡）。 */
    private var personalRowsSig: String = ""
    /** 预热结果：切过去直接接上，不重复拉取（重复拉 = 两边抢带宽，白等）。 */
    private val preloadedFeeds = HashMap<Tab, CatalogPool.ChannelFeed>()
    private val preloadingTabs = HashSet<Tab>()
    /** 最近一次 loadChannel 的站点统计：快照还原时状态行照实显示，不写死 0。 */
    private var lastActiveSites = 0
    private var lastFailedSites = 0
    private data class TabSnapshot(
        val subGenre: String,
        val area: String,
        val year: String,
        val status: String,
        val sort: CatalogPool.SortOrder,
        val focusAt: Int,
        val page: Int,
        val hasMore: Boolean,
        val activeSites: Int,
        val failedSites: Int,
        val items: ArrayList<CatalogPool.ConsensusItem>,
        val updatedAtMs: Long,
    )
    private var featuredFeed: CatalogPool.FeaturedFeed? = null
    private var heroSlides: List<HeroSlide> = emptyList()
    private var heroIndex: Int = 0
    /** 续播列表签名：没变就不重建 Hero（回首页不闪海报）。 */
    private var heroResumeSig: String = "-"
    /** 精选页上次拉取时间：切回超过 10s 就后台强制拉新（内容要最新）。 */
    private var featuredFetchedAtMs: Long = 0L

    /**
     * 纹理缓存（切换顺滑的最后一步）：离开页签时把内容烤成 RGB_565 位图，
     * 切回来先「贴图」——GPU 零重绘，切换变成翻页。贴图下一帧再后台重建真内容。
     */
    private val tabBitmaps = LinkedHashMap<Tab, android.graphics.Bitmap>(8, 0.75f)
    /** 贴图期间推迟的重建（tab, feed）：切换帧零重建，撤贴图后补。 */
    private var deferredRebuild: Pair<Tab, CatalogPool.ChannelFeed>? = null
    private lateinit var tabOverlay: ImageView
    private val recentCards = ArrayList<View>()
    private val favCards = ArrayList<View>()
    private val firstShelfCards = ArrayList<View>()
    /** 货架分批渲染的代际：刷新时递增，旧的分帧任务会被丢弃。 */
    private var shelfGeneration = 0
    private val shelfRows = ArrayList<List<View>>()

    private var currentSubGenre: String = "全部"
    private var currentArea: String = "全部"
    private var currentYear: String = "全部"
    private var currentStatus: String = "全部"
    private var currentSort: CatalogPool.SortOrder = CatalogPool.SortOrder.CONSENSUS
    /** 上一次为哪个频道建过筛选 chip：同频道切回来时不重建（重建十几个 TextView
     *  + 布局 pass 是切换卡顿的主要来源之一）。 */
    private var lastFiltersChannel: CatalogPool.Channel? = null
    private var currentPage: Int = 1
    private var channelHasMore: Boolean = false
    private var channelLoadingMore: Boolean = false
    private var channelFocusAt: Int = 0
    private val channelItems = ArrayList<CatalogPool.ConsensusItem>()
    private val genreChips = ArrayList<TextView>()
    private val areaChips = ArrayList<TextView>()
    private val yearChips = ArrayList<TextView>()
    private val statusChips = ArrayList<TextView>()

    // 搜索状态
    private var pendingSearchFocus = false
    private var searchFocusAt = 0
    private var userMovedSearch = false
    private val historyChips = ArrayList<TextView>()
    private var imeOpen = false
    private var clearArmed = false
    private var swallowOkUp = false
    private val clearHandler = Handler(Looper.getMainLooper())
    private var importPanel: ImportPanel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        Glass.requestWindowBlur(this)

        bindViews()
        Poster.warm(this)
        // 首页聚合缓存几百 KB，先在后台读进内存，首屏请求直接命中，不用现读现解析。
        CatalogPool.warm(this)
        setupTopNav()
        setupHero()
        setupChannelGrid()
        setupSearchTab()

        unclipTree(findViewById(R.id.homeRoot))

        // 优先处理命令行深链：-e q <词> 自动切搜索页；--es cfg <地址> 导入配置
        val initConfigUrl = intent?.getStringExtra("cfg")?.takeIf { it.isNotBlank() }
        val initQuery = intent?.getStringExtra("q")?.takeIf { it.isNotBlank() }

        renderResume()
        renderHistory()

        if (initQuery != null) {
            selectTab(Tab.SEARCH, moveFocusToContent = false)
            query.setText(initQuery)
            query.setSelection(initQuery.length)
            search()
        } else {
            selectTab(Tab.FEATURED, moveFocusToContent = false)
            navFeatured.requestFocus()
        }

        // 无论当前停在哪个页签，后台都预热精选 SWR 缓存与健康池片库（带 cfg 深链时等配置落盘后再拉，避免撞旧站超时）
        if (initConfigUrl != null) {
            importConfig(initConfigUrl)
        } else {
            loadFeatured(forceRefresh = false)
            // 频道页签预热跟精选页**并行**跑：精选要聚合十几秒，只等它跑完再预热的话，
            // 用户中途切页签还是冷缓存。并行后首次切页大概率已热。
            preloadChannelTabs()
            // 首次启动：按实测速度选默认启用站（而不是内置清单顺序）。用户手动改过就不跑。
            maybePickFastestSites()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent?.getStringExtra("cfg")?.takeIf { it.isNotBlank() }?.let { url ->
            importConfig(url)
        }
        intent?.getStringExtra("q")?.takeIf { it.isNotBlank() }?.let { word ->
            selectTab(Tab.SEARCH, moveFocusToContent = false)
            query.setText(word)
            query.setSelection(word.length)
            search()
        }
    }

    override fun onResume() {
        super.onResume()
        PhoneInput.start(this)
        PhoneInput.setListener(
            onWord = { word -> runOnUiThread { applyPhoneWord(word) } },
            onConfig = { url -> runOnUiThread { importConfig(url) } },
        )

        // 从播放页/详情页返回：同步续播、追剧与 Hero 第一张续播卡。
        renderResume()
        // rebuildHeroSlides 只在这期间续播列表真的变了才跑：每次返回都重建会让
        // Hero 海报重下、画面闪一下，像「回首页要重新加载」。
        val resumeNow = Resumes.list(this)
        val resumeSig = if (resumeNow.isEmpty()) "-" else "${resumeNow.first().show}:${resumeNow.size}"
        if (resumeSig != heroResumeSig) {
            heroResumeSig = resumeSig
            rebuildHeroSlides()
        }

        if (activeTab == Tab.SEARCH) {
            searchAdapter.notifyDataSetChanged()
            if (searchAdapter.itemCount > 0) {
                searchFocusAt = searchFocusAt.coerceIn(0, searchAdapter.itemCount - 1)
                list.post { focusSearchCardAt(searchFocusAt, force = true) }
                list.postDelayed({ focusSearchCardAt(searchFocusAt, force = true) }, 120)
            }
        } else if (activeTab == Tab.FEATURED) {
            // 从详情页/播放页回来：先把滚动位置和焦点还给走之前那一张卡，
            // 找不到（重新聚合后数据换了）才退到 Hero 主按钮。
            featuredContainer.post {
                if (!restoreHomeFocus()) {
                    if (currentFocus == null) {
                        val target = if (heroCard.visibility == View.VISIBLE) heroCard else navFeatured
                        if (!target.requestFocus()) target.requestFocusFromTouch()
                    }
                }
            }
        }
    }

    /** 离开首页前停在哪儿、滚到哪儿。 */
    private var pendingFocusKey: String? = null
    private var pendingScrollY: Int = -1

    private fun rememberHomePosition() {
        val focused = currentFocus ?: return
        if (featuredContainer.visibility != View.VISIBLE) return
        if (!focused.isShown) return
        val key = focused.getTag(R.id.tag_card_key) as? String ?: return
        pendingFocusKey = key
        pendingScrollY = featuredContainer.scrollY
    }

    /**
     * 把滚动位置和焦点还原到 [rememberHomePosition] 记下的那一条。
     *
     * 卡片本身每次重组都会换 id（id 是 inflate 时生成的），所以只能靠挂在卡上的
     * 片子 key 反查；查不到就算了，不要退回顶部又弹一下。
     */
    private fun restoreHomeFocus(): Boolean {
        val key = pendingFocusKey ?: return false
        if (featuredContainer.visibility != View.VISIBLE) return false

        if (key == "hero") {
            if (pendingScrollY >= 0) featuredContainer.scrollTo(0, pendingScrollY)
            pendingFocusKey = null
            return heroCard.requestFocus()
        }

        val target = findByCardKey(featuredBody, key) ?: return false
        if (pendingScrollY >= 0) featuredContainer.scrollTo(0, pendingScrollY)
        pendingFocusKey = null
        return target.requestFocus()
    }

    private fun findByCardKey(root: ViewGroup, key: String): View? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child.getTag(R.id.tag_card_key) == key) return child
            if (child is ViewGroup) findByCardKey(child, key)?.let { return it }
        }
        return null
    }

    override fun onPause() {
        rememberHomePosition()
        PhoneInput.setListener(null, null)
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Poster.trimMemory(level)
    }

    override fun onDestroy() {
        searchJob?.cancel()
        featuredJob?.cancel()
        channelJob?.cancel()
        favLookupJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /** 频道海报网格内的方向键导航（由焦点卡片拦截后回调）；处理了返回 true。 */
    private fun handleChannelGridKey(code: Int, fromPos: Int): Boolean {
        val count = channelAdapter.itemCount
        if (count <= 0 || fromPos < 0) return false

        val cols = 5
        val row = fromPos / cols
        val col = fromPos % cols
        val rows = (count + cols - 1) / cols

        val target = when {
            code == KeyEvent.KEYCODE_DPAD_DOWN && row + 1 < rows ->
                minOf((row + 1) * cols + col, count - 1)
            code == KeyEvent.KEYCODE_DPAD_UP && row > 0 ->
                (row - 1) * cols + col
            code == KeyEvent.KEYCODE_DPAD_RIGHT && col + 1 < cols && fromPos + 1 < count ->
                fromPos + 1
            code == KeyEvent.KEYCODE_DPAD_LEFT && col > 0 ->
                fromPos - 1
            else -> -1
        }

        if (target >= 0) {
            focusChannelCardAt(target)
            return true
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP && row == 0) {
            val up = areaChips.firstOrNull { it.isSelected }
                ?: areaChips.firstOrNull()
                ?: sortChip
            up.requestFocus()
            return true
        }
        return false
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (imeOpen) {
            hideIme()
            return
        }
        if (activeTab == Tab.SEARCH && searchRunning) {
            stopActiveSearch()
            return
        }
        if (activeTab.channel != null && activeTab != Tab.FEATURED) {
            if (channelGrid.hasFocus() && (channelFocusAt >= 5 || channelGrid.canScrollVertically(-1))) {
                channelFocusAt = 0
                channelGrid.scrollToPosition(0)
                currentNavTabView().requestFocus()
                return
            }
            selectTab(Tab.FEATURED, moveFocusToContent = false)
            navFeatured.requestFocus()
            return
        }
        if (activeTab != Tab.FEATURED) {
            selectTab(Tab.FEATURED, moveFocusToContent = false)
            navFeatured.requestFocus()
            return
        }
        // 精选首页：返回把焦点交回顶部导航栏，再按一次才退出。
        // 原来这里是「滚到顶 + 聚焦继续播放」，焦点落在内容区里，用户找不到「上一级」。
        val onTopBar = (currentFocus as? View)?.let { v -> navControls.any { it === v } } == true
        if (!onTopBar) {
            if (featuredContainer.scrollY > 0) featuredContainer.smoothScrollTo(0, 0)
            currentNavTabView().requestFocus()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------- 视图绑定与导航 ----------------

    private fun bindViews() {
        navFeatured = findViewById(R.id.navFeatured)
        navMovie = findViewById(R.id.navMovie)
        navSeries = findViewById(R.id.navSeries)
        navAnime = findViewById(R.id.navAnime)
        navVariety = findViewById(R.id.navVariety)
        navSearch = findViewById(R.id.navSearch)
        importBtn = findViewById(R.id.importBtn)
        navControls = listOf(navSearch, navFeatured, navMovie, navSeries, navAnime, navVariety, importBtn)

        featuredContainer = findViewById(R.id.featuredContainer)
        featuredBody = findViewById(R.id.featuredBody)
        channelContainer = findViewById(R.id.channelContainer)
        searchContainer = findViewById(R.id.searchContainer)

        heroCard = findViewById(R.id.heroCard)
        // heroCard 的底是 layer-list（hero_bg），拿不到圆角 outline，只能显式给一个；
        // 否则右侧那半张剧照的右上、右下是直角，压在卡片的圆角上。
        heroCard.clipRound(resources.getDimension(R.dimen.r_lg))
        heroPoster = findViewById(R.id.heroPoster)
        heroBadge = findViewById(R.id.heroBadge)
        heroDots = findViewById(R.id.heroDots)
        heroTitle = findViewById(R.id.heroTitle)
        heroMeta = findViewById(R.id.heroMeta)
        heroSynopsis = findViewById(R.id.heroSynopsis)
        heroCorner = findViewById(R.id.heroCorner)
        tabContentRoot = findViewById(R.id.tabContentRoot)
        // 纹理缓存的贴图层：最后添加 = 画在最上层，切换瞬间盖住整页。
        tabOverlay = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        (tabContentRoot as ViewGroup).addView(
            tabOverlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        heroCard.setTag(R.id.tag_card_key, "hero")
        firstShelfBox = findViewById(R.id.firstShelfBox)
        recentBox = findViewById(R.id.recentBox)
        recentRow = findViewById(R.id.recentRow)
        favBox = findViewById(R.id.favBox)
        favRow = findViewById(R.id.favRow)
        shelvesBox = findViewById(R.id.shelvesBox)
        featuredStatusBox = findViewById(R.id.featuredStatusBox)
        featuredProgress = findViewById(R.id.featuredProgress)
        featuredStatusText = findViewById(R.id.featuredStatusText)
        featuredActionRow = findViewById(R.id.featuredActionRow)
        featuredRetryBtn = findViewById(R.id.featuredRetryBtn)
        featuredSettingsBtn = findViewById(R.id.featuredSettingsBtn)
        featuredSearchBtn = findViewById(R.id.featuredSearchBtn)

        genreRow = findViewById(R.id.genreRow)
        areaRow = findViewById(R.id.areaRow)
        yearRow = findViewById(R.id.yearRow)
        statusRow = findViewById(R.id.statusRow)
        sortChip = findViewById(R.id.sortChip)
        channelStatus = findViewById(R.id.channelStatus)
        channelProgress = findViewById(R.id.channelProgress)
        channelGrid = findViewById(R.id.channelGrid)
        channelLoadMorePill = findViewById(R.id.channelLoadMorePill)
        channelEmptyBox = findViewById(R.id.channelEmptyBox)
        channelEmptyProgress = findViewById(R.id.channelEmptyProgress)
        channelEmpty = findViewById(R.id.channelEmpty)
        channelActionRow = findViewById(R.id.channelActionRow)
        channelRetryBtn = findViewById(R.id.channelRetryBtn)
        channelSettingsBtn = findViewById(R.id.channelSettingsBtn)

        query = findViewById(R.id.query)
        pinyinBtn = findViewById(R.id.pinyinBtn)
        phoneBtn = findViewById(R.id.phoneBtn)
        stopSearchBtn = findViewById(R.id.stopSearchBtn)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        list = findViewById(R.id.list)
        clear = findViewById(R.id.clear)
        historyBox = findViewById(R.id.historyBox)
        historyBar = findViewById(R.id.historyBar)
        historyRow = findViewById(R.id.historyRow)
        tip = findViewById(R.id.tip)
        idleBox = findViewById(R.id.idleBox)
        idleIcon = findViewById(R.id.idleIcon)
        idleTitle = findViewById(R.id.idleTitle)
        idleSamples = findViewById(R.id.idleSamples)
        buildIdleSamples()
    }

    /**
     * 「热门片名」优先用当前片库里真实的热播片名，取不到才退回内置的 5 个。
     * 写死的词过半年就全是老剧，用户点进去搜不到，比没有更难用。
     */
    private fun buildIdleSamples(feed: CatalogPool.FeaturedFeed? = null) {
        idleSamples.removeAllViews()
        sampleChips.clear()
        // 只留「像片名」的：片库里混着「12月3日26-27赛季NBA常规赛步行者VS老鹰」这种
        // 四十几字的赛程标题，当热门词会直接把 chip 撑出屏幕。
        val live = feed?.hot?.map { it.name }.orEmpty()
            .map { it.trim() }
            .filter { it.isNotBlank() && it.length <= 14 }
            .distinct()
        val fallback = resources.getStringArray(R.array.search_samples).toList()
        (live + fallback).distinct().take(6).forEach { word ->
            val chip = TextView(this).apply {
                id = View.generateViewId()
                text = word
                gravity = Gravity.CENTER
                setTextColor(resources.getColorStateList(R.color.chip_text, theme))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                maxLines = 1
                maxWidth = dp(300)
                ellipsize = android.text.TextUtils.TruncateAt.END
                background = resources.getDrawable(R.drawable.chip_bg, theme)
                val pad = dp(18)
                setPadding(pad, dp(10), pad, dp(10))
                minimumHeight = dp(44)
                setOnFocusChangeListener { v, has ->
                    v.animate().cancel()
                    v.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f)
                        .setDuration(110).start()
                    v.elevation = if (has) v.resources.displayMetrics.density * 6f else 0f
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(10) }
                setOnClickListener {
                    query.setText(word)
                    query.setSelection(word.length)
                    search()
                }
            }
            idleSamples.addView(chip)
            sampleChips.add(chip)
        }
    }

    private fun setupTopNav() {
        val tabs = mapOf(
            navFeatured to Tab.FEATURED,
            navMovie to Tab.MOVIE,
            navSeries to Tab.SERIES,
            navAnime to Tab.ANIME,
            navVariety to Tab.VARIETY,
            navSearch to Tab.SEARCH,
        )

        navControls.forEachIndexed { idx, view ->
            view.nextFocusLeftId = navControls.getOrNull(idx - 1)?.id ?: view.id
            view.nextFocusRightId = navControls.getOrNull(idx + 1)?.id ?: view.id
            view.nextFocusUpId = view.id
            view.setOnFocusChangeListener { v, has ->
                // 页签尺寸固定：焦点只用底色/描边区分，不做缩放，避免「选中的那个看起来更大」。
                v.elevation = if (has) v.resources.displayMetrics.density * 6f else 0f
                // 焦点落在页签上直接切页（切回过的页签瞬间还原，见 tabState）。
                // 以前「焦点经过不切」是因为当时切页要重新拉十几秒、路过会闪；现在有
                // 内存快照，还原是瞬时的，标准电视行为就是焦点即切页。
                if (has && !suppressTabFocusSwitch) {
                    val tab = tabs[view]
                    if (tab != null && tab != activeTab) {
                        selectTab(tab, moveFocusToContent = false)
                    } else if (activeTab == Tab.FEATURED && v === navFeatured) {
                        featuredContainer.smoothScrollTo(0, 0)
                    }
                }
            }
            // 按下主动把焦点交到当前激活页签的首个可读内容元素，绝不让焦点盲掉
            view.setOnKeyListener { _, code, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        focusCurrentContentFromNav()
                        return@setOnKeyListener true
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                        val tab = tabs[view]
                        if (tab != null) {
                            selectTab(tab, moveFocusToContent = false)
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
        }

        tabs.forEach { (view, tab) ->
            view.setOnClickListener {
                selectTab(tab, moveFocusToContent = false)
            }
        }

        importBtn.setOnClickListener { showImport() }
    }

    private fun currentNavTabView(): TextView = when (activeTab) {
        Tab.FEATURED -> navFeatured
        Tab.MOVIE -> navMovie
        Tab.SERIES -> navSeries
        Tab.ANIME -> navAnime
        Tab.VARIETY -> navVariety
        Tab.SEARCH -> navSearch
    }

    private fun selectTab(tab: Tab, moveFocusToContent: Boolean) {
        // 三个内容容器一起抑制布局：可见性切换、chip 重建、网格重绑各自触发 requestLayout，
        // 分开就是好几帧卡顿；合成一帧完成再放行（焦点请求在放行后，布局已就绪）。
        featuredContainer.suppressLayout(true)
        channelContainer.suppressLayout(true)
        searchContainer.suppressLayout(true)
        try {
            selectTabInner(tab)
        } finally {
            featuredContainer.suppressLayout(false)
            channelContainer.suppressLayout(false)
            searchContainer.suppressLayout(false)
        }
        // 贴图不急着撤：切到没缓存的页签时，旧贴图留住当「新内容加载中」的底，
        // 新内容 apply 后再撤（否则容器空白 = 切过去黑一下）。
        if (tabOverlay.visibility == View.VISIBLE && deferredRebuild != null) {
            tabOverlay.post {
                tabOverlay.visibility = View.GONE
                tabOverlay.setImageBitmap(null)
                val deferred = deferredRebuild
                deferredRebuild = null
                if (deferred != null && activeTab == deferred.first) {
                    renderChannelFilters(deferred.first.channel!!)
                    applyChannelFeed(deferred.second, append = false)
                    channelFocusAt = 0
                    linkChannelControls()
                    ensureChannelPersonalRows()
                }
            }
        }
        // 焦点明确留在导航页签上（哪怕已在页签上）：频道页签首访要拉十几秒，
        // 期间焦点若掉进内容区或丢失，用户按方向键毫无反应，像遥控器失灵。
        if (!moveFocusToContent) {
            currentNavTabView().requestFocus()
        }

        if (moveFocusToContent) {
            focusCurrentContentFromNav()
        }
    }

    private fun selectTabInner(tab: Tab) {
        val changed = activeTab != tab
        // 纹理缓存：离开旧页签前把它烤成位图（此刻还可见、已布局好）。
        if (changed) snapshotTab(activeTab)
        // 有烤好的位图就先贴图：GPU 零重绘，切换瞬间完成；真内容在贴图背后重建。
        val instant = tabBitmaps.remove(tab)
        val overlayShown = instant != null && tab != Tab.SEARCH
        if (overlayShown) {
            tabOverlay.setImageBitmap(instant)
            tabOverlay.visibility = View.VISIBLE
        }
        // 离开旧页签前把它的状态存下来（含筛选条件和卡片），切回时瞬间还原。
        if (changed && activeTab.channel != null && channelItems.isNotEmpty()) {
            tabState[activeTab] = TabSnapshot(
                subGenre = currentSubGenre,
                area = currentArea,
                year = currentYear,
                status = currentStatus,
                sort = currentSort,
                focusAt = channelFocusAt,
                page = currentPage,
                hasMore = channelHasMore,
                activeSites = lastActiveSites,
                failedSites = lastFailedSites,
                items = ArrayList(channelItems),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        val snap = tabState.remove(tab)
        activeTab = tab

        suppressTabFocusSwitch = true
        try {
            navFeatured.isSelected = tab == Tab.FEATURED
            navMovie.isSelected = tab == Tab.MOVIE
            navSeries.isSelected = tab == Tab.SERIES
            navAnime.isSelected = tab == Tab.ANIME
            navVariety.isSelected = tab == Tab.VARIETY
            navSearch.isSelected = tab == Tab.SEARCH

            featuredContainer.visibility = if (tab == Tab.FEATURED) View.VISIBLE else View.GONE
            channelContainer.visibility = if (tab.channel != null && tab != Tab.FEATURED) View.VISIBLE else View.GONE
            searchContainer.visibility = if (tab == Tab.SEARCH) View.VISIBLE else View.GONE
        } finally {
            suppressTabFocusSwitch = false
        }

        if (tab != Tab.SEARCH && imeOpen) hideIme()

        when {
            tab == Tab.FEATURED -> {
                linkFeaturedBlocks()
                if (featuredFeed == null && featuredJob?.isActive != true) {
                    loadFeatured(forceRefresh = false)
                } else if (featuredFeed != null &&
                    System.currentTimeMillis() - featuredFetchedAtMs > 10_000L
                ) {
                    // 「所有内容展示为最新」：切回精选页超过 10s 就后台强制拉新，
                    // 拉到新货架后整体重渲（用户看到的永远是最新）。
                    scope.launch { loadFeatured(forceRefresh = true) }
                }
            }
            tab.channel != null -> {
                val ready = preloadedFeeds.remove(tab)
                if (ready != null) {
                    // 预热已完成：瞬间接上，不重新拉取（重复拉 = 两边抢带宽，白等十几秒）。
                    currentSubGenre = "全部"
                    currentArea = "全部"
                    currentYear = "全部"
                    currentStatus = "全部"
                    currentSort = CatalogPool.SortOrder.CONSENSUS
                    if (overlayShown) {
                        // 贴图那一帧不做任何重建（那是残余卡顿的来源）：真内容等贴图撤下再建。
                        deferredRebuild = tab to ready
                    } else {
                        renderChannelFilters(tab.channel)
                        applyChannelFeed(ready, append = false)
                        channelFocusAt = 0
                        linkChannelControls()
                        ensureChannelPersonalRows()
                    }
                } else if (snap != null && snap.items.isNotEmpty()) {
                    // 这个页签之前看过：瞬间还原筛选条件和卡片，不重新拉取。
                    currentSubGenre = snap.subGenre
                    currentArea = snap.area
                    currentYear = snap.year
                    currentStatus = snap.status
                    currentSort = snap.sort
                    channelFocusAt = snap.focusAt.coerceAtLeast(0)
                    if (overlayShown) {
                        deferredRebuild = tab to CatalogPool.ChannelFeed(
                            channel = tab.channel!!,
                            subGenre = snap.subGenre,
                            area = snap.area,
                            sort = snap.sort,
                            page = snap.page,
                            items = snap.items,
                            fromCache = true,
                            activeSites = snap.activeSites,
                            failedSites = snap.failedSites,
                            hasMore = snap.hasMore,
                            updatedAtMs = snap.updatedAtMs,
                        )
                    } else {
                        renderChannelFilters(tab.channel)
                        applyChannelFeed(
                            CatalogPool.ChannelFeed(
                                channel = tab.channel!!,
                                subGenre = snap.subGenre,
                                area = snap.area,
                                sort = snap.sort,
                                page = snap.page,
                                items = snap.items,
                                fromCache = true,
                                activeSites = snap.activeSites,
                                failedSites = snap.failedSites,
                                hasMore = snap.hasMore,
                                updatedAtMs = snap.updatedAtMs,
                            ),
                            append = false,
                        )
                        linkChannelControls()
                        ensureChannelPersonalRows()
                    }
                } else {
                    // 首次切换也瞬时：loadChannel 是 SWR——磁盘缓存有就瞬间上屏
                    // （旧内容闪现），没有才等网络。不再清屏闪加载态。
                    // 不再拿旧页签的截图当「加载中」的底：那是一张鬼影（精选页的海报
                    // 整页铺过来），看着就是一层雾。内容区是透明的，加载期间透出的
                    // 是页面自己的渐变，干净；内容流式上屏后自然替换。
                    currentSubGenre = "全部"
                    currentArea = "全部"
                    currentYear = "全部"
                    currentStatus = "全部"
                    currentSort = CatalogPool.SortOrder.CONSENSUS
                    renderChannelFilters(tab.channel)
                    loadChannel(tab.channel, page = 1, forceRefresh = false)
                    ensureChannelPersonalRows()
                }
            }
            tab == Tab.SEARCH -> {
                syncSearchEmptyBlocks()
                linkSearchBlocks()
            }
        }

        val navDown = findContentEntryForTab(tab)?.id ?: View.NO_ID
        navControls.forEach { it.nextFocusDownId = navDown }
    }

    private fun findContentEntryForTab(tab: Tab): View? = when (tab) {
        Tab.FEATURED -> when {
            heroCard.visibility == View.VISIBLE -> heroCard
            firstShelfCards.isNotEmpty() -> firstShelfCards.first()
            recentBox.visibility == View.VISIBLE -> recentCards.firstOrNull()
            favBox.visibility == View.VISIBLE -> favCards.firstOrNull()
            shelfRows.firstOrNull()?.firstOrNull() != null -> shelfRows.first().first()
            featuredActionRow.visibility == View.VISIBLE -> featuredRetryBtn
            else -> null
        }
        Tab.SEARCH -> query
        else -> genreChips.firstOrNull { it.isSelected } ?: genreChips.firstOrNull()
            ?: areaChips.firstOrNull() ?: sortChip
    }

    private fun focusCurrentContentFromNav() {
        val target = findContentEntryForTab(activeTab) ?: return
        target.post {
            if (!target.requestFocus()) target.requestFocusFromTouch()
        }
    }

    // ---------------- 「精选」首页 ----------------

    private fun setupHero() {
        val heroRadius = resources.getDimension(R.dimen.r_lg)
        heroCard.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, heroRadius)
            }
        }
        heroCard.clipToOutline = true

        // 整卡轮播：卡片自己收方向键（左=上一张、右=下一张、OK=选中）
        heroCard.isFocusable = true
        heroCard.setOnKeyListener { _, code, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (heroSlides.size > 1) swipeHero(-1)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (heroSlides.size > 1) swipeHero(1)
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    selectHero()
                    true
                }
                else -> false
            }
        }
        heroCard.setOnClickListener { selectHero() }
        heroCard.setOnFocusChangeListener { v, has ->
            v.animate().cancel()
            // 获焦反馈 = 描边（hero_bg 无 state_focus，靠圆点/标题高亮），不做 scale。
            v.scaleX = 1f
            v.scaleY = 1f
            v.elevation = 0f
            if (has) featuredContainer.smoothScrollTo(0, 0)
        }

        featuredRetryBtn.setOnClickListener { loadFeatured(forceRefresh = true) }
        featuredSettingsBtn.setOnClickListener { showImport() }
        featuredSearchBtn.setOnClickListener {
            selectTab(Tab.SEARCH, moveFocusToContent = true)
        }

    }

    private fun loadFeatured(forceRefresh: Boolean) {
        featuredJob?.cancel()
        featuredJob = scope.launch {
            if (featuredFeed == null) {
                featuredStatusBox.visibility = View.VISIBLE
                featuredProgress.visibility = View.VISIBLE
                featuredActionRow.visibility = View.GONE
                featuredStatusText.text = getString(R.string.pool_status_loading)
                // 骨架货架：等聚合的那几秒不能是「黑底 + 中间一张卡」，
                // 灰骨架读得出「正在加载」。feed 到手 renderShelves 会整个换掉。
                renderSkeletonShelves()
            }

            if (!NetCheck.isOnline(this@HomeActivity) && featuredFeed == null) {
                featuredStatusBox.visibility = View.VISIBLE
                featuredProgress.visibility = View.GONE
                featuredActionRow.visibility = View.VISIBLE
                featuredStatusText.text = getString(R.string.net_offline)
                linkFeaturedBlocks()
                return@launch
            }

            val feed = withContext(Dispatchers.IO) {
                CatalogPool.loadFeatured(
                    context = this@HomeActivity,
                    forceRefresh = forceRefresh,
                    onCached = { cached ->
                        runOnUiThread {
                            if (!isFinishing && featuredFeed == null) {
                                applyFeaturedFeed(cached)
                            }
                        }
                    },
                )
            }

            applyFeaturedFeed(feed)
            if (feed.isEmpty) {
                featuredStatusBox.visibility = View.VISIBLE
                featuredProgress.visibility = View.GONE
                featuredActionRow.visibility = View.VISIBLE
                featuredStatusText.text = if (NetCheck.isOnline(this@HomeActivity)) {
                    getString(R.string.pool_status_empty)
                } else {
                    getString(R.string.net_offline)
                }
                linkFeaturedBlocks()
            } else {
                featuredStatusBox.visibility = View.GONE
                featuredActionRow.visibility = View.GONE
            }
        }
    }

    private fun applyFeaturedFeed(feed: CatalogPool.FeaturedFeed) {
        featuredFeed = feed
        featuredFetchedAtMs = System.currentTimeMillis()
        tabBitmaps.remove(Tab.FEATURED)
        hideOverlayIfShown()
        val allItems = (feed.hero + feed.hot + feed.movies + feed.series + feed.anime + feed.variety)
            .distinctBy { it.key }
        Shows.keepConsensus(allItems)

        rebuildHeroSlides()
        renderShelves(feed)
        linkFeaturedBlocks()
        // 四个频道页签的首页数据在后台预热：用户切过去时磁盘缓存已热，
        // 秒级还原（stale-while-revalidate），而不是干等十几秒的「正在聚合片库」。
        preloadChannelTabs()
        // 货架是重新聚合出来的：上一张卡可能刚到、可能刚换。在这里再试一次，
        // 比在 onResume 里定时重试干净（数据到了才有得还原）。
        featuredContainer.post {
            if (!restoreHomeFocus() && (!heroFocusSeeded || currentFocus == null)) {
                // 默认焦点落在顶级菜单（精选页签）：一按方向键就知道自己在哪。
                // Hero 卡不抢焦点——它是内容，按「下」自然进入。
                if (navFeatured.requestFocus()) heroFocusSeeded = true
            }
        }
    }

    /** 首屏只在第一次拿到数据时抢一次焦点，之后用户停在哪就不能再动。 */
    private var heroFocusSeeded = false

    /**
     * 后台预热四个频道页签的首页数据（只写磁盘缓存，不碰 UI）。用户切过去时
     * loadChannel 读缓存秒级还原；以后每次冷启动只等一次精选页，其余页签都热着。
     */
    private fun preloadChannelTabs() {
        if (channelPreloaded) return
        channelPreloaded = true
        listOf(Tab.MOVIE, Tab.SERIES, Tab.ANIME, Tab.VARIETY).forEach { tab ->
            val channel = tab.channel ?: return@forEach
            preloadingTabs += tab
            scope.launch {
                val feed = runCatching {
                    CatalogPool.loadChannel(
                        context = this@HomeActivity,
                        channel = channel,
                        subGenre = "全部",
                        area = "全部",
                        sort = CatalogPool.SortOrder.CONSENSUS,
                        page = 1,
                        forceRefresh = false,
                        onCached = { cached ->
                            // 预热期间用户切过来了：缓存命中就立刻上屏。
                            runOnUiThread {
                                if (activeTab == tab) applyChannelFeed(cached, append = false)
                            }
                        },
                        onPartialItems = { items ->
                            // 流式：预热第一波站点回来就上卡，不等全部 14 站。
                            runOnUiThread {
                                if (activeTab == tab && items.isNotEmpty()) {
                                    applyChannelFeed(
                                        CatalogPool.ChannelFeed(
                                            channel = channel,
                                            subGenre = "全部",
                                            area = "全部",
                                            sort = CatalogPool.SortOrder.CONSENSUS,
                                            page = 1,
                                            items = items,
                                            fromCache = false,
                                            activeSites = 0,
                                            failedSites = 0,
                                            hasMore = false,
                                            updatedAtMs = System.currentTimeMillis(),
                                        ),
                                        append = false,
                                    )
                                }
                            }
                        },
                    )
                }.getOrNull()
                preloadingTabs -= tab
                if (feed != null) {
                    preloadedFeeds[tab] = feed
                    runOnUiThread {
                        if (activeTab == tab) applyChannelFeed(feed, append = false)
                    }
                }
            }
        }
    }

    /**
     * 首启速度选站：并行探一遍全部站点（各 2.5s 超时），按实测速度选默认启用站。
     * 用户手动改过（有 enabled-sites.json）就不跑。
     */
    private fun maybePickFastestSites() {
        if (runCatching { ConfigStore.enabledSiteKeys(this) }.isSuccess) return
        val sites = runCatching { SourceCatalog.allSites(this) }.getOrDefault(emptyList())
        if (sites.isEmpty()) return
        scope.launch {
            val scored = sites.map { site ->
            async {
                val t = runCatching { measureSiteMs(site) }.getOrDefault(-1L)
                site.key to t
            }
            }.awaitAll()
            val ok = scored.filter { (_, ms) -> ms > 0 }
            val top = ok.sortedBy { it.second }.take(5).map { it.first }
            val fallback = if (top.isEmpty()) sites.take(5).map { it.key } else top
            SourceCatalog.setEnabledSites(this@HomeActivity, fallback)
            val feed = featuredFeed
            if (activeTab == Tab.FEATURED && feed != null) {
                renderShelves(feed)
                linkFeaturedBlocks()
            }
        }
    }

    private fun hideOverlayIfShown() {
        if (tabOverlay.visibility == View.VISIBLE) {
            tabOverlay.visibility = View.GONE
            tabOverlay.setImageBitmap(null)
        }
    }

    private fun containerForTab(tab: Tab): View? = when (tab) {
        Tab.FEATURED -> featuredContainer
        Tab.SEARCH -> searchContainer
        else -> channelContainer
    }

    /** 把页签内容烤成 RGB_565 位图（半内存）。搜索页内容随输入变，不缓存。 */
    private fun snapshotTab(tab: Tab) {
        if (tab == Tab.SEARCH) return
        val container = containerForTab(tab) ?: return
        if (container.visibility != View.VISIBLE) return
        if (container.width <= 0 || container.height <= 0) return
        // 刚切走时布局可能还没跑完（width=0）：不烤图，宁可不贴也不贴黑图。
        if (container.width < 100 || container.height < 100) return
        runCatching {
            val w = container.width
            val h = container.height
            val bmp = android.graphics.Bitmap.createBitmap(
                w, h, android.graphics.Bitmap.Config.RGB_565,
            )
            val canvas = android.graphics.Canvas(bmp)
            // 先补上窗口那层页面渐变：容器自己是透明的，烤图时不画底，
            // 没被卡片盖住的缝就是纯黑——贴出来就是「整页突然黑一层」。
            // 渐变要按窗口坐标对位（容器有内边距），否则贴图的亮暗和真页面对不上。
            val loc = IntArray(2)
            container.getLocationInWindow(loc)
            val metrics = resources.displayMetrics
            runCatching {
                resources.getDrawable(R.drawable.bg_gradient, theme)?.let { gradient ->
                    gradient.setBounds(
                        -loc[0], -loc[1],
                        metrics.widthPixels - loc[0], metrics.heightPixels - loc[1],
                    )
                    gradient.draw(canvas)
                }
            }
            container.draw(canvas)
            tabBitmaps[tab] = bmp
            // 内存紧：最多留 3 张全屏位图（~12MB），多的丢最旧的。
            if (tabBitmaps.size > 3) {
                val oldest = tabBitmaps.entries.iterator().next()
                tabBitmaps.remove(oldest.key)?.recycle()
            }
        }
    }

    private fun measureSiteMs(site: SourceCatalog.Site): Long {
        // 判定依据：同一探测连发 3 次取中位数——单次抖动大（有的站第一次快第二次挂），
        // 中位数才代表稳定速度；3 次全挂才算这站不可用。
        val probes = ArrayList<Long>()
        repeat(3) { probes += probeSiteMs(site) }
        val ok = probes.filter { it > 0 }
        return if (ok.size >= 2) ok.sorted().let { it[it.size / 2] } else -1L
    }

    private fun probeSiteMs(site: SourceCatalog.Site): Long {
        val url = site.api + if (site.api.contains("?")) "&" else "?" +
            "ac=detail&wd=probe&pg=1"
        val start = System.currentTimeMillis()
        val body = runCatching {
            val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 2500
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 9; TV) Aerial/1.93")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        }.getOrNull()
        val ms = System.currentTimeMillis() - start
        val ok = !body.isNullOrBlank()
        SiteHealthStore.recordProbe(this, site.key, ok, ttfbMs = ms.toInt())
        return if (ok) ms else -1L
    }

    private fun rebuildHeroSlides() {
        val slides = ArrayList<HeroSlide>()
        val seenKeys = HashSet<String>()

        Resumes.list(this).firstOrNull()?.let { latest ->
            slides += HeroSlide.FromResume(latest)
            seenKeys += MacCms.squashName(latest.show)
        }

        val feed = featuredFeed
        if (feed != null) {
            val candidates = (feed.hero + feed.hot).distinctBy { it.key }
            for (item in candidates) {
                if (item.key in seenKeys) continue
                slides += HeroSlide.FromConsensus(item)
                seenKeys += item.key
                if (slides.size >= 5) break
            }
        }

        heroSlides = slides
        if (heroSlides.isEmpty()) {
            heroCard.visibility = View.GONE
            linkFeaturedBlocks()
            return
        }
        heroIndex = heroIndex.coerceIn(0, heroSlides.lastIndex)
        heroCard.visibility = View.VISIBLE
        bindCurrentHero()
        linkFeaturedBlocks()
    }

    private fun bindCurrentHero() {
        val slide = heroSlides.getOrNull(heroIndex) ?: return
        renderHeroDots()

        when (slide) {
            is HeroSlide.FromResume -> {
                val r = slide.resume
                heroBadge.text = getString(R.string.hero_badge_resume)
                heroTitle.text = r.show
                val epNum = (r.index + 1).coerceAtLeast(1)
                // 「能继续看」写在元信息行：按钮取消后，用户不用猜 OK 会做什么。
                heroMeta.text = "▶ " + getString(R.string.hero_continue, epNum) +
                    if (r.positionMs > 0) " · ${clock(r.positionMs)}" else "" +
                    " · ${r.site}"
                heroCorner.visibility = View.GONE
                val matched = findConsensusByName(r.show)
                heroSynopsis.text = matched?.content?.takeIf { it.isNotBlank() }
                    ?: Shows.get(matched?.key ?: "")?.content?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.hero_default_synopsis)
                // Hero 的图贴着 heroCard 的边，圆角用卡片那一档，不然角上会多出一圈
                // 「图自己的 8dp」和「卡片的 12dp」之间的暗缝。
                Poster.bind(
                    heroPoster, r.pic.ifBlank { matched?.pic.orEmpty() }, dp(460), r.show,
                    wantHeight = dp(204), skeleton = true,
                    cornerPx = resources.getDimension(R.dimen.r_lg),
                )
            }
            is HeroSlide.FromConsensus -> {
                val item = slide.item
                heroBadge.text = if (item.consensusCount >= 2) {
                    getString(R.string.hero_badge_consensus, item.consensusCount)
                } else {
                    getString(R.string.hero_badge_hot)
                }
                heroTitle.text = item.name
                val metaParts = listOf(
                    item.year,
                    item.area,
                    item.type,
                    item.remarks.ifBlank { getString(R.string.card_eps, item.maxEpisodes) },
                ).filter { it.isNotBlank() }.distinct()
                heroMeta.text = metaParts.joinToString(" · ")
                heroSynopsis.text = item.content.ifBlank { getString(R.string.hero_default_synopsis) }
                heroCorner.visibility = View.VISIBLE
                Poster.bind(
                    heroPoster, item.pic, dp(460), item.name, wantHeight = dp(204), skeleton = true,
                    alts = item.picAlts, cornerPx = resources.getDimension(R.dimen.r_lg),
                )
            }
        }
        linkHeroButtons()
    }

    /** Hero 分页圆点：当前页实心品牌紫，其余 30% 白。换片时只重画这一行。 */
    private fun renderHeroDots() {
        heroDots.removeAllViews()
        val n = heroSlides.size
        heroDots.visibility = if (n > 1) View.VISIBLE else View.GONE
        if (n <= 1) return
        for (i in 0 until n) {
            val dot = View(this)
            val lp = LinearLayout.LayoutParams(dp(7), dp(7))
            if (i > 0) lp.marginStart = dp(6)
            dot.layoutParams = lp
            dot.setBackgroundResource(
                if (i == heroIndex) R.drawable.hero_dot_on else R.drawable.hero_dot_off
            )
            heroDots.addView(dot)
        }
    }

    private fun linkHeroButtons() {
        val navId = currentNavTabView().id
        val downTarget = firstShelfCards.firstOrNull()?.id
            ?: recentCards.firstOrNull { recentBox.visibility == View.VISIBLE }?.id
            ?: favCards.firstOrNull { favBox.visibility == View.VISIBLE }?.id
            ?: shelfRows.firstOrNull()?.firstOrNull()?.id
            ?: View.NO_ID

        // 整卡轮播：heroCard 自己就是焦点块，左右键在它的 setOnKeyListener 里换卡，
        // 上下键交给系统几何查找（进货架/回导航）。
        heroCard.nextFocusUpId = navId
        heroCard.nextFocusDownId = downTarget
    }

    /**
     * 整卡轮播的换卡：内容换好后从滑动方向「滑进来」。
     * 这台电视 CPU 弱，只做一次 translationX（200ms），不做叠加淡入。
     */
    private fun swipeHero(dir: Int) {
        heroIndex = (heroIndex + dir + heroSlides.size) % heroSlides.size
        bindCurrentHero()
        linkHeroButtons()
        heroCard.animate().cancel()
        heroCard.translationX = dir * dp(60).toFloat()
        heroCard.animate().translationX(0f).setDuration(200).start()
    }

    /** 精选页加载骨架：两架灰卡，读得出「正在加载」而不是一片黑。 */
    private fun renderSkeletonShelves() {
        firstShelfBox.removeAllViews()
        shelvesBox.removeAllViews()
        val cardWidthPx = dp(140)
        val posterHeightPx = (cardWidthPx * 3) / 2
        val posterCorner = resources.getDimension(R.dimen.r_card) - dp(3)
        for (shelfIdx in 0..1) {
            val section = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = if (shelfIdx == 0) dp(4) else dp(12) }
            }
            section.addView(TextView(this).apply {
                text = getString(if (shelfIdx == 0) R.string.shelf_hot else R.string.shelf_movies)
                setTextColor(getColor(R.color.label))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                includeFontPadding = false
            })
            val hScroll = FocusRowScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipChildren = false
                clipToPadding = false
                setPadding(0, dp(8), 0, dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }
            for (idx in 0 until 8) {
                val card = layoutInflater.inflate(R.layout.row_poster, row, false)
                card.layoutParams = LinearLayout.LayoutParams(cardWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = if (idx == 7) 0 else dp(12) }
                card.findViewById<android.widget.FrameLayout>(R.id.posterFrame).let { frame ->
                    frame.layoutParams = frame.layoutParams.apply { height = posterHeightPx }
                }
                card.findViewById<TextView>(R.id.posterTitle).visibility = View.GONE
                card.findViewById<TextView>(R.id.posterMeta).visibility = View.GONE
                card.findViewById<TextView>(R.id.badgeSource).visibility = View.GONE
                card.findViewById<TextView>(R.id.badgeRemark).visibility = View.GONE
                card.findViewById<View>(R.id.posterScrim).visibility = View.GONE
                Poster.bind(
                    card.findViewById(R.id.poster),
                    "",
                    cardWidthPx,
                    "",
                    cornerPx = posterCorner,
                    skeleton = true,
                )
                card.isFocusable = false
                row.addView(card)
            }
            hScroll.addView(row)
            section.addView(hScroll)
            if (shelfIdx == 0) firstShelfBox.addView(section) else shelvesBox.addView(section)
        }
    }

    /** OK 选中：续播卡直接起播（少按一次），其余卡进详情页选集选源。 */
    private fun selectHero() {
        when (val slide = heroSlides.getOrNull(heroIndex)) {
            is HeroSlide.FromResume -> playResume(slide.resume)
            is HeroSlide.FromConsensus -> openConsensus(slide.item)
            null -> Unit
        }
    }

    private fun renderShelves(feed: CatalogPool.FeaturedFeed) {
        // 片库到手了，搜索页的「热门片名」顺手换成真实热播。
        if (sampleChips.isNotEmpty()) buildIdleSamples(feed)
        firstShelfBox.removeAllViews()
        firstShelfCards.clear()
        shelvesBox.removeAllViews()
        shelfRows.clear()
        val generation = ++shelfGeneration
        val deferred = ArrayList<() -> Unit>()

        val shelves = listOf(
            getString(R.string.shelf_hot) to feed.hot,
            getString(R.string.shelf_movies) to feed.movies,
            getString(R.string.shelf_series) to feed.series,
            getString(R.string.shelf_anime) to feed.anime,
            getString(R.string.shelf_variety) to feed.variety,
        ).filter { it.second.isNotEmpty() }

        // 140×210dp（2:3）：864dp 可用宽度里露出 5 张半。
        // 「半张卡」比任何箭头都更能说明右边还有东西，也是大屏上最自然的提示。
        val cardWidthPx = dp(140)
        val posterHeightPx = (cardWidthPx * 3) / 2
        val gapPx = dp(12)

        // Warm only the visible row; off-screen work must not delay its bind callbacks.
        shelves.firstOrNull()?.let { (_, items) ->
            Poster.warmRow(items.take(6).map { it.pic }, cardWidthPx)
        }

        shelves.forEachIndexed { shelfIdx, (title, items) ->
            val section = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = if (shelfIdx <= 1) dp(4) else dp(12) }
            }

            val header = TextView(this).apply {
                text = title
                setTextColor(getColor(R.color.label))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                letterSpacing = -0.01f
                includeFontPadding = false
            }
            section.addView(header)

            // FocusRowScrollView：裁掉滚出视口的卡片，但左右各放宽一线，
            // 否则第一张卡聚焦放大后的描边会被视口切平（见类的注释）。
            val hScroll = FocusRowScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipChildren = false
                clipToPadding = false
                setPadding(0, dp(8), 0, dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2) }
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }

            hScroll.addView(row)
            section.addView(hScroll)
            if (shelfIdx == 0) {
                firstShelfBox.addView(section)
            } else {
                shelvesBox.addView(section)
            }

            // 每架最多二十来张卡，五架加起来一百个 View 在主线程一口气 inflate，
            // 实测能让一次按键处理卡到 2 秒。首架同步出（它就是首屏），
            // 其余每帧补一架，滚到底之前早就备好了。
            val fillShelf = {
                val cards = ArrayList<View>(items.size)
                items.forEachIndexed { idx, item ->
                    val card = layoutInflater.inflate(R.layout.row_poster, row, false)
                    card.id = View.generateViewId()
                    // 货架卡片会被重绘（换页签、回来时重新聚合），装不下焦点本身；
                    // 把片子 key 挂在卡上，回来才能找回同一条。
                    card.setTag(R.id.tag_card_key, item.key)
                    card.layoutParams = LinearLayout.LayoutParams(
                        cardWidthPx,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginEnd = if (idx == items.lastIndex) 0 else gapPx
                    }

                    val poster = card.findViewById<ImageView>(R.id.poster)
                    card.findViewById<android.widget.FrameLayout>(R.id.posterFrame).let { frame ->
                        frame.layoutParams = frame.layoutParams.apply { height = posterHeightPx }
                    }

                    val badgeSource = card.findViewById<TextView>(R.id.badgeSource)
                    val badgeRemark = card.findViewById<TextView>(R.id.badgeRemark)
                    val titleView = card.findViewById<TextView>(R.id.posterTitle)
                    val metaView = card.findViewById<TextView>(R.id.posterMeta)

                    titleView.text = item.name
                    // 年份和类型比地区有信息量：一屏几十张卡，「中国大陆」重复到没有意义。
                    metaView.text = listOf(item.year, item.type, item.area)
                        .filter { it.isNotBlank() }
                        .distinct()
                        .take(2)
                        .joinToString(" · ")
                        .ifBlank { getString(R.string.card_eps, item.maxEpisodes) }
                    metaView.visibility = View.GONE

                    // 角标报「能播几个源」，不再用「几个站收录了它」：后者看起来更像源数，
                    // 但点进详情页又会变成另一个数字（见 Show.playableSourceCount 的注释）。
                    val playableSources = item.hits.count { it.playable }
                    if (playableSources >= 2) {
                        badgeSource.text = getString(R.string.poster_multi_sources, playableSources)
                        badgeSource.visibility = View.VISIBLE
                    } else {
                        badgeSource.visibility = View.GONE
                    }

                    val remark = item.remarks.trim()
                    val scrim = card.findViewById<View>(R.id.posterScrim)
                    // posterFrame 有 3dp 内边距，图片圆角要跟着小 3dp，否则角的缝隙宽窄不齐。
                    val posterCorner = resources.getDimension(R.dimen.r_card) - dp(3)
                    scrim.clipRound(posterCorner)
                    if (remark.isNotBlank()) {
                        badgeRemark.text = remark
                        badgeRemark.visibility = View.VISIBLE
                        scrim.visibility = View.VISIBLE
                    } else {
                        badgeRemark.visibility = View.GONE
                        scrim.visibility = View.GONE
                    }

                    // 占位用冷光骨架，不用「片名首字」：一屏十来张深色字块看着像坏图，
                    // 骨架则读得出「正在加载」。片名就在卡片下面，身份信息不会丢。
                    Poster.bind(
                        poster, item.pic, cardWidthPx, item.name,
                        alts = item.picAlts, cornerPx = posterCorner, skeleton = true,
                    )
                    card.setOnClickListener { openConsensus(item) }
                    card.setOnFocusChangeListener { v, has ->
                        if (has) scrollIntoHorizontalParent(v)
                        v.animate().cancel()
                        // 获焦 = 描边高亮（card_bg state_focus），不做 scale/elevation。
                        v.scaleX = 1f
                        v.scaleY = 1f
                        v.elevation = 0f
                        titleView.setTextColor(getColor(if (has) R.color.label else R.color.label_dim))
                    }

                    row.addView(card)
                    cards += card
                }

                linkRow(cards)
                if (shelfIdx == 0) {
                    firstShelfCards.addAll(cards)
                } else {
                    shelfRows += cards
                }
                linkFeaturedBlocks()
            }

            if (shelfIdx == 0) fillShelf() else deferred += fillShelf
        }

        if (deferred.isNotEmpty()) {
            shelvesBox.post { runPaced(deferred, shelvesBox, generation) }
        }
    }

    /**
     * 把一批「建 View」的活拆到后续帧里做。
     * [generation] 用来丢弃刷新后已经作废的旧任务。
     */
    private fun runPaced(tasks: MutableList<() -> Unit>, anchor: View, generation: Int) {
        if (generation != shelfGeneration) return
        if (tasks.isEmpty()) return
        runCatching { tasks.removeAt(0).invoke() }
        if (tasks.isNotEmpty() && generation == shelfGeneration) {
            anchor.post { runPaced(tasks, anchor, generation) }
        }
    }

    private fun linkFeaturedBlocks() {
        val navId = currentNavTabView().id
        val hasHero = heroCard.visibility == View.VISIBLE
        val hasFirstShelf = firstShelfCards.isNotEmpty()
        val recentVisible = recentBox.visibility == View.VISIBLE && recentCards.isNotEmpty()
        val favVisible = favBox.visibility == View.VISIBLE && favCards.isNotEmpty()
        val firstRestShelf = shelfRows.firstOrNull()?.firstOrNull()

        if (hasHero) linkHeroButtons()

        if (hasFirstShelf) {
            val firstUp = if (hasHero) heroCard.id else navId
            val firstDown = when {
                recentVisible -> recentCards.first().id
                favVisible -> favCards.first().id
                firstRestShelf != null -> firstRestShelf.id
                else -> View.NO_ID
            }
            firstShelfCards.forEach { card ->
                card.nextFocusUpId = firstUp
                card.nextFocusDownId = firstDown
            }
        }

        val recentUp = when {
            hasFirstShelf -> firstShelfCards.first().id
            hasHero -> heroCard.id
            else -> navId
        }
        val recentDown = when {
            favVisible -> favCards.first().id
            firstRestShelf != null -> firstRestShelf.id
            else -> View.NO_ID
        }
        if (recentVisible) {
            recentCards.forEach { card ->
                card.nextFocusUpId = recentUp
                card.nextFocusDownId = recentDown
            }
        }

        val favUp = when {
            recentVisible -> recentCards.first().id
            hasFirstShelf -> firstShelfCards.first().id
            hasHero -> heroCard.id
            else -> navId
        }
        val favDown = firstRestShelf?.id ?: View.NO_ID
        if (favVisible) {
            favCards.forEach { card ->
                card.nextFocusUpId = favUp
                card.nextFocusDownId = favDown
            }
        }

        shelfRows.forEachIndexed { rowIndex, rowCards ->
            val upTargetId = when {
                rowIndex > 0 -> shelfRows[rowIndex - 1].first().id
                favVisible -> favCards.first().id
                recentVisible -> recentCards.first().id
                hasFirstShelf -> firstShelfCards.first().id
                hasHero -> heroCard.id
                else -> navId
            }
            val downTargetId = shelfRows.getOrNull(rowIndex + 1)?.firstOrNull()?.id ?: View.NO_ID
            rowCards.forEach { card ->
                card.nextFocusUpId = upTargetId
                card.nextFocusDownId = downTargetId
            }
        }

        if (featuredActionRow.visibility == View.VISIBLE) {
            val upId = when {
                favVisible -> favCards.first().id
                recentVisible -> recentCards.first().id
                hasFirstShelf -> firstShelfCards.first().id
                hasHero -> heroCard.id
                else -> navId
            }
            val emptyBtns = listOf(featuredRetryBtn, featuredSettingsBtn, featuredSearchBtn)
            emptyBtns.forEachIndexed { idx, b ->
                b.nextFocusUpId = upId
                b.nextFocusDownId = b.id
                b.nextFocusLeftId = emptyBtns.getOrNull(idx - 1)?.id ?: b.id
                b.nextFocusRightId = emptyBtns.getOrNull(idx + 1)?.id ?: b.id
            }
        }

        if (activeTab == Tab.FEATURED) {
            val navDown = findContentEntryForTab(Tab.FEATURED)?.id ?: View.NO_ID
            navControls.forEach { it.nextFocusDownId = navDown }
        }
    }

    // ---------------- 频道海报墙 ----------------

    private fun setupChannelGrid() {
        val dm = resources.displayMetrics
        val gapPx = dp(12)
        val usableWidth = (dm.widthPixels - 2 * resources.getDimensionPixelSize(R.dimen.page_h))
            .coerceAtLeast(dp(640))
        val posterWidthPx = ((usableWidth - 5 * gapPx) / 5).coerceAtLeast(dp(96))

        channelAdapter = PosterWallAdapter(
            posterWidthPx = posterWidthPx,
            upTarget = {
                areaChips.firstOrNull { it.isSelected }?.id
                    ?: areaChips.firstOrNull()?.id
                    ?: sortChip.id
            },
            onClick = { item -> openConsensus(item) },
            onReachEnd = { loadNextChannelPageIfNeeded() },
            onItemFocused = { pos -> channelFocusAt = pos },
            onNavigate = { code, fromPos -> handleChannelGridKey(code, fromPos) },
        )

        channelGrid.layoutManager = GridLayoutManager(this, 5)
        channelGrid.adapter = channelAdapter
        channelGrid.itemAnimator = null
        channelGrid.clipChildren = false
        channelGrid.clipToPadding = false
        val halfGap = gapPx / 2
        channelGrid.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State,
            ) {
                // 首列不留左偏移、末列不留右偏移：网格边缘才和上面的筛选 chip 对齐。
                // 留着的话整个网格比筛选条右移 6dp，2 米外一眼看得出「歪了」。
                val pos = parent.getChildAdapterPosition(view)
                val col = if (pos >= 0) pos % 5 else -1
                outRect.left = if (col == 0) 0 else halfGap
                outRect.right = if (col == 4) 0 else halfGap
                outRect.bottom = dp(12)
            }
        })

        // 5 列精确方向键导航，避免系统几何查找跨栏乱跳
        // 5 列精确方向键导航，避免系统几何查找跨栏乱跳。
        // 不用 RecyclerView 级监听器（收不到焦点在子卡片上的按键）：方向键由焦点
        // 卡片自己在 setOnKeyListener 里拦截（见 PosterWallAdapter），算好目标后
        // 交给 Activity 滚动并落焦点，否则跨行「下」键永远到不了未挂载的下一排。

        channelGrid.setOnFocusChangeListener { _, has ->
            if (has && channelAdapter.itemCount > 0) {
                focusChannelCardAt(channelFocusAt.coerceIn(0, channelAdapter.itemCount - 1), force = true)
            }
        }

        sortChip.setOnClickListener {
            val channel = activeTab.channel ?: return@setOnClickListener
            if (channel == CatalogPool.Channel.FEATURED) return@setOnClickListener
            currentSort = if (currentSort == CatalogPool.SortOrder.CONSENSUS) {
                CatalogPool.SortOrder.LATEST
            } else {
                CatalogPool.SortOrder.CONSENSUS
            }
            sortChip.isSelected = currentSort == CatalogPool.SortOrder.LATEST
            sortChip.text = getString(
                if (currentSort == CatalogPool.SortOrder.LATEST) R.string.sort_latest
                else R.string.sort_consensus
            )
            loadChannel(channel, page = 1, forceRefresh = false)
        }
        sortChip.setOnFocusChangeListener { v, has ->
            v.animate().cancel()
            v.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f)
                .setDuration(110).start()
        }

        channelRetryBtn.setOnClickListener {
            val ch = activeTab.channel ?: return@setOnClickListener
            if (ch != CatalogPool.Channel.FEATURED) {
                loadChannel(ch, page = 1, forceRefresh = true)
            }
        }
        channelSettingsBtn.setOnClickListener { showImport() }
    }

    private fun renderChannelFilters(channel: CatalogPool.Channel) {
        // 同频道的 chip 还在就直接复用：重建十几个 TextView + 背景 drawable 是
        // 切换卡顿的主要来源。选中态和文案在这里同步，不重建视图。
        if (lastFiltersChannel == channel && genreChips.isNotEmpty()) {
            updateSelectedChip(genreChips, currentSubGenre)
            updateSelectedChip(areaChips, currentArea)
            updateSelectedChip(yearChips, currentYear)
            updateSelectedChip(statusChips, currentStatus)
            sortChip.isSelected = currentSort == CatalogPool.SortOrder.LATEST
            sortChip.text = getString(
                if (currentSort == CatalogPool.SortOrder.LATEST) R.string.sort_latest
                else R.string.sort_consensus
            )
            linkChannelControls()
            return
        }
        lastFiltersChannel = channel
        genreRow.removeAllViews()
        genreChips.clear()
        for (genre in CatalogPool.subGenresFor(channel)) {
            val chip = makeFilterChip(genre, selected = genre == currentSubGenre)
            chip.setOnClickListener {
                if (currentSubGenre != genre) {
                    currentSubGenre = genre
                    updateSelectedChip(genreChips, genre)
                    loadChannel(channel, page = 1, forceRefresh = false)
                }
            }
            genreRow.addView(chip)
            genreChips += chip
        }

        areaRow.removeAllViews()
        areaChips.clear()
        for (area in CatalogPool.areasFor(channel)) {
            val label = if (area == "全部") "全部地区" else area
            val chip = makeFilterChip(label, selected = area == currentArea, tagValue = area)
            chip.setOnClickListener {
                if (currentArea != area) {
                    currentArea = area
                    updateSelectedChip(areaChips, area)
                    loadChannel(channel, page = 1, forceRefresh = false)
                }
            }
            areaRow.addView(chip)
            areaChips += chip
        }

        yearRow.removeAllViews()
        yearChips.clear()
        for (year in listOf("全部", "2026", "2025", "2024", "更早")) {
            val chip = makeFilterChip(if (year == "全部") "全部年份" else year, selected = year == currentYear, tagValue = year)
            chip.setOnClickListener {
                if (currentYear != year) {
                    currentYear = year
                    updateSelectedChip(yearChips, year)
                    loadChannel(channel, page = 1, forceRefresh = false)
                }
            }
            yearRow.addView(chip)
            yearChips += chip
        }

        statusRow.removeAllViews()
        statusChips.clear()
        for (status in listOf("全部", "完结", "更新中")) {
            val label = if (status == "全部") "全部状态" else status
            val chip = makeFilterChip(label, selected = status == currentStatus, tagValue = status)
            chip.setOnClickListener {
                if (currentStatus != status) {
                    currentStatus = status
                    updateSelectedChip(statusChips, status)
                    loadChannel(channel, page = 1, forceRefresh = false)
                }
            }
            statusRow.addView(chip)
            statusChips += chip
        }

        sortChip.isSelected = currentSort == CatalogPool.SortOrder.LATEST
        sortChip.text = getString(
            if (currentSort == CatalogPool.SortOrder.LATEST) R.string.sort_latest
            else R.string.sort_consensus
        )

        linkChannelControls()
    }

    private fun updateSelectedChip(list: List<TextView>, selectedTag: String) {
        list.forEach { chip ->
            chip.isSelected = (chip.tag as? String) == selectedTag
        }
    }

    private fun linkChannelControls() {
        val navId = currentNavTabView().id
        val firstAreaId = areaChips.firstOrNull()?.id ?: sortChip.id
        val firstGenre = genreChips.firstOrNull { it.isSelected } ?: genreChips.firstOrNull()
        val firstArea = areaChips.firstOrNull { it.isSelected } ?: areaChips.firstOrNull()
        val gridTarget = when {
            channelAdapter.itemCount > 0 -> channelGrid.id
            channelEmptyBox.visibility == View.VISIBLE && channelActionRow.visibility == View.VISIBLE -> channelRetryBtn.id
            else -> View.NO_ID
        }

        genreChips.forEachIndexed { idx, chip ->
            chip.nextFocusLeftId = genreChips.getOrNull(idx - 1)?.id ?: chip.id
            chip.nextFocusRightId = genreChips.getOrNull(idx + 1)?.id ?: chip.id
            chip.nextFocusUpId = navId
            chip.nextFocusDownId = firstAreaId
        }

        areaChips.forEachIndexed { idx, chip ->
            chip.nextFocusLeftId = areaChips.getOrNull(idx - 1)?.id ?: chip.id
            chip.nextFocusRightId = areaChips.getOrNull(idx + 1)?.id ?: sortChip.id
            chip.nextFocusUpId = firstGenre?.id ?: navId
            chip.nextFocusDownId = yearChips.firstOrNull()?.id ?: sortChip.id
        }

        sortChip.nextFocusLeftId = areaChips.lastOrNull()?.id ?: sortChip.id
        sortChip.nextFocusRightId = sortChip.id
        sortChip.nextFocusUpId = firstGenre?.id ?: navId
        sortChip.nextFocusDownId = yearChips.firstOrNull()?.id ?: gridTarget

        yearChips.forEachIndexed { idx, chip ->
            chip.nextFocusLeftId = yearChips.getOrNull(idx - 1)?.id ?: chip.id
            chip.nextFocusRightId = yearChips.getOrNull(idx + 1)?.id ?: statusChips.firstOrNull()?.id ?: chip.id
            chip.nextFocusUpId = sortChip.id
            chip.nextFocusDownId = statusChips.firstOrNull()?.id ?: gridTarget
        }

        statusChips.forEachIndexed { idx, chip ->
            chip.nextFocusLeftId = statusChips.getOrNull(idx - 1)?.id ?: chip.id
            chip.nextFocusRightId = statusChips.getOrNull(idx + 1)?.id ?: chip.id
            chip.nextFocusUpId = yearChips.lastOrNull()?.id ?: sortChip.id
            chip.nextFocusDownId = gridTarget
        }

        val upToFilter = firstArea?.id ?: sortChip.id
        channelRetryBtn.nextFocusUpId = upToFilter
        channelRetryBtn.nextFocusDownId = channelRetryBtn.id
        channelRetryBtn.nextFocusLeftId = channelRetryBtn.id
        channelRetryBtn.nextFocusRightId = channelSettingsBtn.id

        channelSettingsBtn.nextFocusUpId = upToFilter
        channelSettingsBtn.nextFocusDownId = channelSettingsBtn.id
        channelSettingsBtn.nextFocusLeftId = channelRetryBtn.id
        channelSettingsBtn.nextFocusRightId = channelSettingsBtn.id

        if (activeTab.channel != null && activeTab != Tab.FEATURED) {
            val navDown = findContentEntryForTab(activeTab)?.id ?: View.NO_ID
            navControls.forEach { it.nextFocusDownId = navDown }
        }
    }

    private fun loadChannel(channel: CatalogPool.Channel, page: Int, forceRefresh: Boolean) {
        if (page == 1) {
            channelJob?.cancel()
            currentPage = 1
            channelHasMore = false
            channelLoadingMore = false
        } else {
            if (channelLoadingMore || !channelHasMore) return
            channelLoadingMore = true
        }

        val capturedSub = currentSubGenre
        val capturedArea = currentArea
        val capturedYear = currentYear
        val capturedStatus = currentStatus
        val capturedSort = currentSort

        channelJob = scope.launch {
            if (page == 1 && channelItems.isEmpty() && !NetCheck.isOnline(this@HomeActivity)) {
                channelProgress.visibility = View.GONE
                channelLoadMorePill.visibility = View.GONE
                channelEmptyProgress.visibility = View.GONE
                channelActionRow.visibility = View.VISIBLE
                channelEmpty.text = getString(R.string.net_offline)
                channelEmptyBox.visibility = View.VISIBLE
                channelStatus.text = ""
                linkChannelControls()
                return@launch
            }
            channelProgress.visibility = View.VISIBLE
            if (page == 1 && channelItems.isEmpty()) {
                channelStatus.text = ""
                channelEmptyProgress.visibility = View.VISIBLE
                channelActionRow.visibility = View.GONE
                channelEmpty.text = getString(R.string.pool_status_loading)
                channelEmptyBox.visibility = View.VISIBLE
                channelLoadMorePill.visibility = View.GONE
                // 骨架占位：等网络的这几秒不能是一片黑（遥控器用户会以为坏了）。
                channelAdapter.showSkeleton(12)
            } else if (page > 1) {
                channelStatus.text = getString(R.string.channel_loading_more)
                channelLoadMorePill.text = getString(R.string.channel_loading_page, page)
                channelLoadMorePill.visibility = View.VISIBLE
            }

            val feed = withContext(Dispatchers.IO) {
                CatalogPool.loadChannel(
                    context = this@HomeActivity,
                    channel = channel,
                    subGenre = capturedSub,
                    area = capturedArea,
                    year = capturedYear,
                    status = capturedStatus,
                    sort = capturedSort,
                    page = page,
                    forceRefresh = forceRefresh,
                    onPartialItems = { items ->
                        // 流式渲染：不等全部站点，第一波回来就上卡（只首次加载 path 用）。
                        runOnUiThread {
                            if (activeTab.channel != channel ||
                                currentSubGenre != capturedSub ||
                                currentArea != capturedArea ||
                                currentYear != capturedYear ||
                                currentStatus != capturedStatus ||
                                currentSort != capturedSort
                            ) return@runOnUiThread
                            if (items.isNotEmpty()) {
                                applyChannelFeed(
                                    CatalogPool.ChannelFeed(
                                        channel = channel,
                                        subGenre = capturedSub,
                                        area = capturedArea,
                                        sort = capturedSort,
                                        page = 1,
                                        items = items,
                                        fromCache = false,
                                        activeSites = 0,
                                        failedSites = 0,
                                        hasMore = false,
                                        updatedAtMs = System.currentTimeMillis(),
                                    ),
                                    append = false,
                                )
                            }
                        }
                    },
                    onCached = { cached ->
                        if (page == 1) {
                            runOnUiThread {
                                if (!isFinishing && activeTab.channel == channel &&
                                    currentSubGenre == capturedSub &&
                                    currentArea == capturedArea &&
                                    currentSort == capturedSort
                                ) {
                                    applyChannelFeed(cached, append = false)
                                }
                            }
                        }
                    },
                )
            }

            if (activeTab.channel != channel ||
                currentSubGenre != capturedSub ||
                currentArea != capturedArea ||
                currentSort != capturedSort
            ) {
                channelLoadingMore = false
                channelLoadMorePill.visibility = View.GONE
                return@launch
            }

            channelProgress.visibility = View.GONE
            channelLoadMorePill.visibility = View.GONE
            channelLoadingMore = false
            applyChannelFeed(feed, append = page > 1)
        }
    }

    /** 切频道时先把上一页的卡片、计数和“空态”清干净，否则新页拉十几秒看起来像没切。 */
    private fun clearChannelGridForSwitch() {
        channelItems.clear()
        channelFocusAt = 0
        channelAdapter.submit(emptyList())
        channelStatus.text = ""
        channelEmpty.text = getString(R.string.pool_status_loading)
        channelEmptyBox.visibility = View.VISIBLE
        channelEmptyProgress.visibility = View.VISIBLE
        channelActionRow.visibility = View.GONE
        channelLoadMorePill.visibility = View.GONE
        channelGrid.scrollToPosition(0)
    }

    private fun applyChannelFeed(feed: CatalogPool.ChannelFeed, append: Boolean) {
        val focusedKey = if (append) channelGrid.focusedChild?.tag as? String else null

        if (!append) {
            channelItems.clear()
            channelItems.addAll(feed.items)
            currentPage = feed.page
            channelFocusAt = 0
        } else {
            val seen = channelItems.mapTo(HashSet()) { it.key }
            for (item in feed.items) {
                if (seen.add(item.key)) channelItems += item
            }
            currentPage = feed.page
        }
        channelHasMore = feed.hasMore
        lastActiveSites = feed.activeSites
        lastFailedSites = feed.failedSites
        tabBitmaps.remove(activeTab)
        hideOverlayIfShown()
        Shows.keepConsensus(channelItems)
        channelAdapter.submit(channelItems, append = append)

        channelEmptyProgress.visibility = View.GONE
        channelActionRow.visibility = if (channelItems.isEmpty()) View.VISIBLE else View.GONE
        channelEmpty.text = if (NetCheck.isOnline(this)) {
            getString(R.string.pool_status_empty)
        } else {
            getString(R.string.net_offline)
        }
        channelEmptyBox.visibility = if (channelItems.isEmpty()) View.VISIBLE else View.GONE
        channelStatus.text = when {
            channelItems.isEmpty() -> ""
            else -> getString(R.string.channel_count, channelItems.size, feed.activeSites)
        }
        linkChannelControls()

        if (focusedKey != null) {
            val at = channelAdapter.indexOf(focusedKey)
            if (at >= 0) focusChannelCardAt(at, force = true)
        }
    }

    private fun loadNextChannelPageIfNeeded() {
        val channel = activeTab.channel ?: return
        if (channel == CatalogPool.Channel.FEATURED) return
        if (!channelHasMore || channelLoadingMore) return
        loadChannel(channel, page = currentPage + 1, forceRefresh = true)
    }

    private fun focusChannelCardAt(at: Int, attempt: Int = 0, force: Boolean = false) {
        if (!force && !hasWindowFocus()) return
        val holder = channelGrid.findViewHolderForAdapterPosition(at)
        val view = holder?.itemView
        val attached = view != null && channelGrid.getChildAdapterPosition(view) == at
        if (!attached) {
            // 目标行不在当前可见范围：滚动过去再落焦点。已经在屏内的行不滚动，
            // 否则焦点环永远停在屏幕同一位置、内容在底下跑，看着像「不动」。
            channelGrid.scrollToPosition(at)
            // 这台机器上 RecyclerView 布局很慢：跨行按「下」时目标行还没挂载，
            // 500ms 内没等到就放弃，焦点永远落不下去（实测卡死）。预算给到 4s。
            if (attempt < 40) {
                channelGrid.postDelayed({ focusChannelCardAt(at, attempt + 1, force) }, 100)
            }
            return
        }
        if (!view.requestFocus()) view.requestFocusFromTouch()
    }

    private fun makeFilterChip(
        label: String,
        selected: Boolean,
        tagValue: String = label,
    ): TextView = TextView(this).apply {
        id = View.generateViewId()
        tag = tagValue
        text = label
        isSelected = selected
        isClickable = true
        isFocusable = true
        maxLines = 1
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(resources.getColorStateList(R.color.chip_text_switch, theme))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = resources.getDrawable(R.drawable.chip_bg, theme)
        setPadding(dp(15), dp(7), dp(15), dp(7))
        minimumHeight = dp(36)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(8) }
        setOnFocusChangeListener { v, has ->
            if (has) scrollIntoHorizontalParent(v)
            v.animate().cancel()
            v.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f)
                .setDuration(100).start()
        }
    }

    /**
     * 遥控器把焦点移到横向滚动区的可视范围之外时，把那条滚动条跟着推过去。
     *
     * 以前只有 RecyclerView 会自己滚，首页横向货架和频道筛选 chips 全靠用户手动按，
     * 焦点一走就从屏幕上消失，看着像卡住了。
     */
    private fun scrollIntoHorizontalParent(v: View) {
        var node: View? = v
        var x = 0
        while (node != null && node !is android.widget.HorizontalScrollView) {
            x += node.left - node.scrollX
            node = node.parent as? View
        }
        val scroller = node as? android.widget.HorizontalScrollView ?: return
        val contentWidth = scroller.getChildAt(0)?.width ?: 0
        val max = (contentWidth - scroller.width).coerceAtLeast(0)
        if (max <= 0) return
        // 居中一点：焦点卡在边缘时，下一个卡片就提前进画面了。
        val target = (x + v.width / 2 - scroller.width / 2).coerceIn(0, max)
        if (kotlin.math.abs(target - scroller.scrollX) < dp(4)) return
        scroller.smoothScrollTo(target, 0)
    }

    // ---------------- 「🔍 搜索」页签（保留原有体验与深链） ----------------

    private fun setupSearchTab() {
        list.clipChildren = false
        list.clipToPadding = false
        list.layoutManager = GridLayoutManager(this, 2)
        list.adapter = searchAdapter
        list.itemAnimator = null

        // 搜索结果列表保持系统几何焦点导航（两列、实测跨行可用）；频道网格才需要
        // 卡片级拦截，因为它的行高整排不可见时几何查找找不到目标。

        list.setOnFocusChangeListener { _, has ->
            if (has && searchAdapter.itemCount > 0) {
                focusSearchCardAt(searchFocusAt.coerceIn(0, searchAdapter.itemCount - 1), force = true)
            }
        }

        val gap = dp(8)
        list.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State,
            ) {
                outRect.left = gap / 2
                outRect.right = gap / 2
                outRect.bottom = gap
            }
        })

        query.isFocusable = true
        query.isFocusableInTouchMode = true
        query.showSoftInputOnFocus = false
        query.setOnClickListener {
            if (query.text.isNotBlank()) search() else pinyinBtn.performClick()
        }
        query.setOnKeyListener { _, code, event ->
            if (code == KeyEvent.KEYCODE_DPAD_UP && !imeOpen) {
                if (event.action == KeyEvent.ACTION_DOWN) navSearch.requestFocus()
                return@setOnKeyListener true
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN && !imeOpen) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val target = historyChips.firstOrNull { it.isShown }
                        ?: visibleSamples().firstOrNull { it.isShown }
                        ?: list.takeIf { searchAdapter.itemCount > 0 }
                    if (target != null) {
                        if (!target.requestFocus()) target.requestFocusFromTouch()
                    }
                }
                return@setOnKeyListener true
            }
            if (!imeOpen) {
                val atEnd = query.selectionEnd >= query.text.length
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT && atEnd) {
                    if (event.action == KeyEvent.ACTION_DOWN) pinyinBtn.requestFocus()
                    return@setOnKeyListener true
                }
            }
            if (event.action != KeyEvent.ACTION_UP) return@setOnKeyListener false
            val confirm = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
            if (!confirm) return@setOnKeyListener false
            if (query.text.isNotBlank()) search() else pinyinBtn.performClick()
            true
        }
        query.setOnEditorActionListener { _, _, _ ->
            search()
            true
        }
        query.setOnLongClickListener {
            showSystemIme()
            true
        }
        pinyinBtn.setOnClickListener {
            hideIme()
            PinyinPanel(
                this,
                query.text.toString(),
                recommendedTitles = visibleSamples().map { it.text.toString() },
            ) { word ->
                query.setText(word)
                query.setSelection(word.length)
                search()
            }.show()
        }
        phoneBtn.setOnClickListener {
            hideIme()
            PhoneQrDialog(this).show()
        }
        stopSearchBtn.setOnClickListener { stopActiveSearch() }
        clear.setOnClickListener { askClear() }
        clear.nextFocusUpId = navSearch.id
        clear.nextFocusLeftId = phoneBtn.id

        idleStatus()
    }

    private fun idleStatus() {
        status.visibility = View.GONE
        idleBox.visibility = View.VISIBLE
        syncSearchEmptyBlocks()
    }

    private fun openInput() = showSystemIme()

    private fun showSystemIme() {
        imeOpen = true
        query.showSoftInputOnFocus = true
        query.requestFocusFromTouch()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(query, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideIme() {
        imeOpen = false
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(query.windowToken, 0)
    }

    private fun applyPhoneWord(word: String) {
        selectTab(Tab.SEARCH, moveFocusToContent = false)
        query.setText(word)
        query.setSelection(word.length)
        hideIme()
        search()
    }

    private fun search() {
        val word = query.text.toString().trim()
        if (word.isEmpty()) return

        hideIme()
        if (!NetCheck.isOnline(this)) {
            status.visibility = View.VISIBLE
            status.text = getString(R.string.net_offline)
            progress.visibility = View.GONE
            stopSearchBtn.visibility = View.GONE
            NoticePill.show(this, getString(R.string.net_offline))
            return
        }

        History.add(this, word)
        renderHistory()
        searchMiss = null
        val generation = ++searchGeneration
        searchJob?.cancel()
        userMovedSearch = false
        searchAdapter.submit(emptyList())
        searchRunning = true
        syncSearchEmptyBlocks()
        linkSearchBlocks()

        searchJob = scope.launch {
            progress.visibility = View.VISIBLE
            stopSearchBtn.visibility = View.VISIBLE
            status.visibility = View.VISIBLE
            val total = SourceCatalog.allSites(this@HomeActivity).size
            status.text = getString(R.string.searching_count, 0, total)

            Shows.clear()
            searchAdapter.submit(emptyList())
            syncSearchEmptyBlocks()
            linkSearchBlocks()

            val collected = ArrayList<MacCms.Hit>()
            var asked = 0
            var showedFirst = false

            try {
                val hits = MacCms.search(
                    this@HomeActivity,
                    word,
                    onProgress = progress@{ done, all ->
                        if (generation != searchGeneration) return@progress
                        asked = done
                        status.text = getString(
                            R.string.searching_found, Shows.group(collected).size, collected.size,
                            done, all,
                        )
                    },
                    onHits = batch@{ batch ->
                        if (generation != searchGeneration) return@batch
                        collected += batch
                        val shows = Shows.group(collected)
                        Shows.keep(shows)
                        submitSearchShows(shows, first = !showedFirst)
                        showedFirst = true
                        status.text = getString(
                            R.string.searching_found, shows.size, collected.size, asked, total,
                        )
                    },
                )

                if (generation != searchGeneration) return@launch
                searchRunning = false
                progress.visibility = View.GONE
                stopSearchBtn.visibility = View.GONE
                if (hits.isEmpty()) {
                    searchMiss = word
                    // 空态里已经写了「没找到 xxx」，状态行再写一句就是重复。
                    status.visibility = View.GONE
                    syncSearchEmptyBlocks()
                    linkSearchBlocks()
                    return@launch
                }
                syncSearchEmptyBlocks()
                linkSearchBlocks()
                val shows = Shows.group(hits)
                Shows.keep(shows)
                submitSearchShows(shows, first = false)
                status.text = getString(R.string.found, shows.size, hits.size)
                if (!userMovedSearch) focusSearchCardAt(0)
            } catch (e: CancellationException) {
                // A superseded search must not reset the next search's loading state.
                if (generation != searchGeneration) throw e
                searchRunning = false
                progress.visibility = View.GONE
                stopSearchBtn.visibility = View.GONE
                val shows = Shows.group(collected)
                if (shows.isNotEmpty()) {
                    Shows.keep(shows)
                    submitSearchShows(shows, first = false)
                    status.text = getString(R.string.search_stopped, asked, total, shows.size)
                } else {
                    syncSearchEmptyBlocks()
                    linkSearchBlocks()
                    status.text = getString(R.string.search_stopped, asked, total, 0)
                }
                throw e
            }
        }
    }

    private fun stopActiveSearch() {
        val job = searchJob ?: return
        if (!job.isActive) return
        job.cancel()
        if (searchAdapter.itemCount > 0) {
            focusSearchCardAt(0, force = true)
        } else {
            query.requestFocus()
        }
    }

    private fun submitSearchShows(shows: List<Show>, first: Boolean) {
        if (first || !userMovedSearch) {
            searchFocusAt = 0
        } else {
            val key = list.focusedChild?.tag as? String
            if (key != null) {
                val at = shows.indexOfFirst { it.key == key }
                if (at >= 0) searchFocusAt = at
            }
        }
        searchAdapter.submit(shows)
        syncSearchEmptyBlocks()
        linkSearchBlocks()
        focusSearchCardAt(searchFocusAt)
    }

    private fun focusSearchCardAt(at: Int, attempt: Int = 0, force: Boolean = false) {
        if (!force && !hasWindowFocus()) {
            pendingSearchFocus = true
            return
        }
        val holder = list.findViewHolderForAdapterPosition(at)
        val view = holder?.itemView
        if (view == null || list.getChildAdapterPosition(view) != at) {
            list.scrollToPosition(at)
            // 同频道网格：慢机上布局没完成就放弃会让焦点卡死，预算给到 4s。
            if (attempt < 40) list.postDelayed({ focusSearchCardAt(at, attempt + 1, force) }, 100)
            return
        }
        if (!view.requestFocus()) view.requestFocusFromTouch()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingSearchFocus) {
            pendingSearchFocus = false
            focusSearchCardAt(searchFocusAt)
        }
    }

    private fun syncSearchEmptyBlocks() {
        val hasResults = searchAdapter.itemCount > 0
        val searching = searchRunning
        val show = !hasResults && !searching
        val hasHistory = History.list(this).isNotEmpty()
        val showHistory = show && hasHistory
        historyBox.visibility = if (showHistory) View.VISIBLE else View.GONE
        historyBar.visibility = if (showHistory) View.VISIBLE else View.GONE
        clear.visibility = if (hasHistory) View.VISIBLE else View.GONE
        stopSearchBtn.visibility = if (searching) View.VISIBLE else View.GONE
        idleBox.visibility = if (show) View.VISIBLE else View.GONE

        // 搜过一轮一个源都没命中：空态不能再写「搜个片子」，否则和状态行的「没有源能搜到」打架。
        val miss = searchMiss
        idleTitle.text = if (miss != null) {
            getString(R.string.search_idle_miss, miss)
        } else {
            getString(R.string.search_idle)
        }
        tip.text = if (miss != null) {
            getString(R.string.search_idle_miss_tip)
        } else {
            getString(R.string.home_tip)
        }
        tip.visibility = if (show) View.VISIBLE else View.GONE
        // 历史里已经有的片名不再重复列在热门里，免得同一个「狂飙」出现两次。
        val hist = History.list(this)
        sampleChips.forEach {
            it.visibility = if (hist.any { w -> w == it.text }) View.GONE else View.VISIBLE
        }
        idleSamples.visibility =
            if (show && sampleChips.any { it.visibility == View.VISIBLE }) View.VISIBLE
            else View.GONE
    }

    private fun linkSearchBlocks() {
        val chips = if (historyBox.visibility == View.VISIBLE) historyChips else emptyList()
        val chipFirst = chips.firstOrNull()
        val samples = if (idleBox.visibility == View.VISIBLE && idleSamples.visibility == View.VISIBLE) {
            visibleSamples()
        } else {
            emptyList()
        }
        val listTarget = if (searchAdapter.itemCount > 0) list.id else View.NO_ID
        val downTarget = chipFirst?.id
            ?: samples.firstOrNull()?.id
            ?: listTarget.takeIf { it != View.NO_ID }
            ?: View.NO_ID

        val stopVisible = stopSearchBtn.visibility == View.VISIBLE
        val clearVisible = clear.visibility == View.VISIBLE

        query.nextFocusUpId = navSearch.id
        query.nextFocusDownId = downTarget
        query.nextFocusRightId = pinyinBtn.id

        pinyinBtn.nextFocusUpId = navSearch.id
        pinyinBtn.nextFocusDownId = downTarget
        pinyinBtn.nextFocusLeftId = query.id
        pinyinBtn.nextFocusRightId = phoneBtn.id

        phoneBtn.nextFocusUpId = navSearch.id
        phoneBtn.nextFocusDownId = downTarget
        phoneBtn.nextFocusLeftId = pinyinBtn.id
        phoneBtn.nextFocusRightId = when {
            stopVisible -> stopSearchBtn.id
            clearVisible -> clear.id
            else -> phoneBtn.id
        }

        stopSearchBtn.nextFocusUpId = navSearch.id
        stopSearchBtn.nextFocusDownId = downTarget
        stopSearchBtn.nextFocusLeftId = phoneBtn.id
        stopSearchBtn.nextFocusRightId = if (clearVisible) clear.id else stopSearchBtn.id

        clear.nextFocusUpId = navSearch.id
        clear.nextFocusDownId = downTarget
        clear.nextFocusLeftId = if (stopVisible) stopSearchBtn.id else phoneBtn.id
        clear.nextFocusRightId = clear.id

        val chipDownTarget = samples.firstOrNull()?.id
            ?: listTarget.takeIf { it != View.NO_ID }
            ?: mainNavId()
        chips.forEachIndexed { idx, chip ->
            chip.nextFocusLeftId = chips.getOrNull(idx - 1)?.id ?: chip.id
            chip.nextFocusRightId = chips.getOrNull(idx + 1)?.id ?: chip.id
            chip.nextFocusUpId = query.id
            chip.nextFocusDownId = chipDownTarget
        }

        // Keep the empty-state focus path in visual order: input, history, recommendations.
        samples.forEachIndexed { idx, chip ->
            chip.nextFocusLeftId = samples.getOrNull(idx - 1)?.id ?: chip.id
            chip.nextFocusRightId = samples.getOrNull(idx + 1)?.id ?: chip.id
            chip.nextFocusUpId = chipFirst?.id ?: query.id
            chip.nextFocusDownId = mainNavId()
        }
    }

    private fun visibleSamples(): List<TextView> =
        sampleChips.filter { it.visibility == View.VISIBLE }

    private fun mainNavId(): Int = navSearch.id

    private fun renderHistory() {
        val words = History.list(this)
        historyRow.removeAllViews()
        historyBar.visibility = View.GONE
        if (words.isEmpty()) {
            historyBox.visibility = View.GONE
            clear.visibility = View.GONE
            historyChips.clear()
            syncSearchEmptyBlocks()
            linkSearchBlocks()
            return
        }
        historyChips.clear()
        for (word in words) {
            val chip = makeHistoryChip(word)
            chip.setOnClickListener {
                query.setText(word)
                query.setSelection(word.length)
                search()
            }
            chip.setOnLongClickListener {
                History.remove(this, word)
                renderHistory()
                NoticePill.show(this, getString(R.string.history_removed, word))
                true
            }
            historyRow.addView(chip)
            historyChips.add(chip)
        }
        syncSearchEmptyBlocks()
        linkSearchBlocks()
    }

    private fun makeHistoryChip(label: String): TextView = TextView(this).apply {
        id = View.generateViewId()
        text = label
        gravity = Gravity.CENTER
        setTextColor(resources.getColorStateList(R.color.chip_text, theme))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        includeFontPadding = false
        isClickable = true
        isFocusable = true
        maxLines = 1
        background = resources.getDrawable(R.drawable.chip_bg, theme)
        val pad = dp(18)
        setPadding(pad, dp(10), pad, dp(10))
        minimumHeight = dp(44)
        setOnFocusChangeListener { v, has ->
            v.animate().cancel()
            v.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f)
                .setDuration(110).start()
            v.elevation = if (has) v.resources.displayMetrics.density * 6f else 0f
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(10) }
    }

    private fun clearHistory() {
        History.clear(this)
        renderHistory()
        query.requestFocus()
    }

    private fun askClear() {
        if (clearArmed) {
            clearArmed = false
            clearHandler.removeCallbacksAndMessages(null)
            clear.text = getString(R.string.search_clear)
            clear.setTextColor(getColorStateList(R.color.chip_text))
            clearHistory()
            return
        }
        clearArmed = true
        clear.text = getString(R.string.search_clear_confirm)
        clear.setTextColor(getColorStateList(R.color.chip_text_warn))
        clearHandler.postDelayed({
            clearArmed = false
            clear.text = getString(R.string.search_clear)
            clear.setTextColor(getColorStateList(R.color.chip_text))
        }, 3000)
    }

    // ---------------- 最近在看 & 我的追剧 ----------------

    private fun renderResume() {
        renderRecent()
        renderFavorites()
        linkFeaturedBlocks()
    }

    private fun renderRecent() {
        val items = Resumes.list(this)
        recentRow.removeAllViews()
        recentCards.clear()
        if (items.isEmpty()) {
            recentBox.visibility = View.GONE
            return
        }
        for (item in items) {
            val card = makeMiniCard(
                title = item.show,
                meta = getString(R.string.home_card_ep, item.label) +
                    if (item.positionMs > 0) " · " + clock(item.positionMs) else "",
                pic = item.pic,
                accent = true,
            )
            card.setOnClickListener { playResume(item) }
            card.setTag(R.id.tag_card_key, "recent:" + item.show)
            card.setOnLongClickListener {
                Resumes.remove(this, item.show)
                val at = recentCards.indexOf(card)
                renderResume()
                rebuildHeroSlides()
                focusRecentAt(at)
                NoticePill.show(this, getString(R.string.home_forget_recent))
                true
            }
            recentRow.addView(card)
            recentCards += card
        }
        linkRow(recentCards)
        recentBox.visibility = View.VISIBLE
    }

    private fun renderFavorites() {
        val items = Favorites.list(this)
        favRow.removeAllViews()
        favCards.clear()
        if (items.isEmpty()) {
            favBox.visibility = View.GONE
            return
        }
        for (fav in items) {
            val card = makeMiniCard(
                title = fav.show,
                meta = getString(R.string.home_card_fav_meta),
                pic = fav.pic,
                accent = false,
            )
            card.setOnClickListener { openFavorite(fav) }
            card.setTag(R.id.tag_card_key, "fav:" + fav.show)
            card.setOnLongClickListener {
                Favorites.remove(this, fav.show)
                val at = favCards.indexOf(card)
                renderResume()
                if (favCards.isNotEmpty()) focusCard(favCards, at)
                else focusRecentAt(0)
                NoticePill.show(this, getString(R.string.home_fav_off))
                true
            }
            favRow.addView(card)
            favCards += card
        }
        linkRow(favCards)
        favBox.visibility = View.VISIBLE
    }

    private fun linkRow(cards: List<View>) {
        cards.forEachIndexed { i, view ->
            // 行首/行尾指回自己：留 NO_ID 的话，系统会自己找「右边最近的控件」，
            // 在行尾按右键焦点就掉到下一排去了，看起来像还在继续往右滚。
            view.nextFocusLeftId = (cards.getOrNull(i - 1) ?: view).id
            view.nextFocusRightId = (cards.getOrNull(i + 1) ?: view).id
        }
    }

    private fun focusCard(cards: List<View>, at: Int) {
        val target = cards.getOrNull(at.coerceIn(0, cards.size - 1)) ?: return
        target.post { if (!target.requestFocus()) target.requestFocusFromTouch() }
    }

    /**
     * 频道页签的「最近在看 / 我的追剧」行：精选页有这两架，频道页只有网格，
     * 显得单薄。数据是全局的（续播/追剧），每次激活频道页签重建一次（就几张迷你卡，
     * 开销可忽略），点卡直接进对应详情。
     */
    private fun ensureChannelPersonalRows() {
        val gridIndex = channelContainer.indexOfChild(channelGrid)
        if (gridIndex < 0) return
        val recent = Resumes.list(this)
        val favs = Favorites.list(this)
        val sig = "${recent.size}:${recent.firstOrNull()?.show}:${favs.size}"
        if (sig == personalRowsSig && channelPersonalRows != null) return
        personalRowsSig = sig
        channelPersonalRows?.let {
            channelContainer.removeView(it)
            channelPersonalRows = null
        }
        if (recent.isEmpty() && favs.isEmpty()) return

        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }

        fun addRow(title: String, items: List<Any>, accent: Boolean, pick: (Any) -> Unit) {
            if (items.isEmpty()) return
            section.addView(TextView(this).apply {
                this.text = title
                setTextColor(getColor(R.color.label))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                includeFontPadding = false
                setPadding(0, 0, 0, dp(6))
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }
            for (item in items) {
                val t: String
                val m: String
                val p: String
                if (item is Resume) {
                    t = item.show
                    m = item.label
                    p = item.pic
                } else {
                    val f = item as Favorite
                    t = f.show
                    m = f.site
                    p = f.pic
                }
                val card = makeMiniCard(t, m, p, accent)
                card.setOnClickListener { pick(item) }
                row.addView(card)
            }
            section.addView(row)
        }

        addRow(getString(R.string.home_recent), recent.take(6) as List<Any>, true) { item ->
            openResumeDetail(item as Resume)
        }
        addRow(getString(R.string.home_favorites), favs as List<Any>, false) { item ->
            openFavorite(item as Favorite)
        }

        channelContainer.addView(section, gridIndex)
        channelPersonalRows = section
    }

    /** SWR：内容瞬间还原后，后台静默刷新（超过 30s 没更新过才刷），不闪加载态。 */
    private fun maybeRefreshChannelInBackground(
        channel: CatalogPool.Channel,
        subGenre: String,
        area: String,
        year: String,
        status: String,
        sort: CatalogPool.SortOrder,
        fetchedAtMs: Long,
    ) {
        // 10s 防抖：来回快速切不重复拉；超过 10s 没拉过就拉最新。
        if (System.currentTimeMillis() - fetchedAtMs < 10_000L) return
        scope.launch {
            val fresh = runCatching {
                CatalogPool.loadChannel(
                    context = this@HomeActivity,
                    channel = channel,
                    subGenre = subGenre,
                    area = area,
                    year = year,
                    status = status,
                    sort = sort,
                    page = 1,
                    forceRefresh = false,
                )
            }.getOrNull()
            val staleTab = activeTab.channel != channel ||
                currentSubGenre != subGenre ||
                currentArea != area ||
                currentYear != year ||
                currentStatus != status ||
                currentSort != sort
            val sameKeys = channelItems.map { it.key }.toSet()
            runOnUiThread {
                if (fresh != null && !staleTab) {
                    val freshKeys = fresh.items.map { it.key }.toSet()
                    if (freshKeys != sameKeys) {
                        applyChannelFeed(fresh, append = false)
                    }
                }
            }
        }
    }

    private fun focusRecentAt(at: Int) {
        when {
            recentCards.isNotEmpty() -> focusCard(recentCards, at)
            favCards.isNotEmpty() -> focusCard(favCards, 0)
            heroCard.visibility == View.VISIBLE -> heroCard.requestFocus()
            else -> navFeatured.post { navFeatured.requestFocus() }
        }
    }

    private fun makeMiniCard(
        title: String,
        meta: String,
        pic: String,
        accent: Boolean,
    ): View {
        val card = LinearLayout(this).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.card_bg)
            setPadding(dp(8), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
            gravity = Gravity.CENTER_VERTICAL
        }
        val poster = RoundImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(58))
            background = getDrawable(R.drawable.poster_bg)
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = getString(R.string.card_poster)
        }
        // 40dp 宽的小图用 8dp 圆角占比太大，收到 6dp，和旁边 12dp 的卡片过渡自然些。
        Poster.bind(poster, pic, dp(44), title, cornerPx = dp(6).toFloat())

        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(9) }
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            this.text = title
            setTextColor(getColor(R.color.label))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            maxWidth = dp(240)
            ellipsize = TextUtils.TruncateAt.END
        }
        text.addView(titleView)
        text.addView(TextView(this).apply {
            this.text = meta
            setTextColor(getColor(if (accent) R.color.brand else R.color.label_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            maxWidth = dp(240)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        })
        if (pic.isNotBlank()) card.addView(poster)
        card.addView(text)

        var longFired = false
        card.setOnKeyListener { v, code, event ->
            if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER) {
                return@setOnKeyListener false
            }
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount >= 1 && !longFired) {
                        longFired = true
                        swallowOkUp = true
                        v.performLongClick()
                    }
                    true
                }
                KeyEvent.ACTION_UP -> {
                    if (longFired || swallowOkUp) {
                        swallowOkUp = false
                    } else {
                        v.performClick()
                    }
                    longFired = false
                    true
                }
                else -> false
            }
        }
        card.setOnFocusChangeListener { v, has ->
            v.animate().cancel()
            v.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f)
                .setDuration(if (has) 120 else 100).start()
            v.elevation = if (has) v.resources.displayMetrics.density * 10f else 0f
            titleView.setTextColor(getColor(if (has) R.color.accent else R.color.label))
        }
        return card
    }

    // ---------------- 导入配置 & 跳转播放/详情 ----------------

    private fun importConfig(url: String) {
        if (!NetCheck.isOnline(this)) {
            val offline = getString(R.string.net_offline)
            NoticePill.show(this, offline, 3200L)
            return
        }
        importPanel?.dismiss()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { TvBoxConfig.importUrl(url) }
            }
            result.onSuccess { imported ->
                withContext(Dispatchers.IO) {
                    ConfigStore.save(this@HomeActivity, imported.repos)
                    SourceCatalog.invalidate()
                    CatalogPool.invalidateCache(this@HomeActivity)
                }
                val count = runCatching { SourceCatalog.sites(this@HomeActivity).size }.getOrDefault(0)
                val message = imported.summary + " · 当前可搜 $count 个站"
                importPanel?.dismiss()
                NoticePill.show(this@HomeActivity, message, 3200L)

                refreshAfterSourceChange()
            }.onFailure { e ->
                val message = "导入失败：" + (e.message ?: e.javaClass.simpleName)
                NoticePill.show(this@HomeActivity, message, 3200L)
            }
        }
    }

    private fun refreshAfterSourceChange() {
        loadFeatured(forceRefresh = true)
        val ch = activeTab.channel
        if (ch != null && ch != CatalogPool.Channel.FEATURED) {
            loadChannel(ch, page = 1, forceRefresh = true)
        } else if (activeTab == Tab.SEARCH && query.text.isNotBlank()) {
            search()
        }
    }

    private fun showImport() {
        try {
            val panel = ImportPanel(
                context = this,
                onImport = { url -> importConfig(url) },
                onReposChanged = { message ->
                    refreshAfterSourceChange()
                    NoticePill.show(this, message, 2800L)
                },
            )
            importPanel = panel
            panel.show()
            android.util.Log.d("HomeActivity", "showImport: panel.show() called")
        } catch (e: Throwable) {
            android.util.Log.e("HomeActivity", "showImport failed", e)
            NoticePill.show(this, "设置页打开失败", 3000L)
        }
    }

    private fun openConsensus(item: CatalogPool.ConsensusItem) {
        val show = Shows.fromConsensus(item)
        Shows.keep(listOf(show))
        startActivity(DetailActivity.intent(this, show.key, supplementSources = true))
    }

    private fun playConsensus(item: CatalogPool.ConsensusItem) {
        val show = Shows.fromConsensus(item)
        Shows.keep(listOf(show))
        val playableHits = item.hits.filter { it.playable }
        val ranked = SiteHealthStore.sortByHealth(
            context = this,
            items = playableHits,
            keyOf = { it.key.ifBlank { it.site } },
            episodesOf = { Episodes.tidyEpisodes(it.episodes).size },
        )
        val picked = ranked.firstOrNull()
        val eps = picked?.let { Episodes.tidyEpisodes(it.episodes) }.orEmpty()
        if (picked == null || eps.isEmpty()) {
            openConsensus(item)
            return
        }
        val saved = Resumes.list(this).firstOrNull { MacCms.squashName(it.show) == show.key }
        val epIndex = saved?.index?.coerceIn(0, eps.lastIndex) ?: 0
        val startMs = if (saved != null && saved.index == epIndex) saved.positionMs else 0L
        startActivity(
            PlayerActivity.intent(
                context = this,
                show = show.name,
                site = picked.site,
                siteKey = picked.key.ifBlank { picked.site },
                showKey = show.key,
                pic = show.pic,
                episodes = eps.map { it.label to it.url },
                index = epIndex,
                startMs = startMs,
            )
        )
    }

    private fun findConsensusByName(name: String): CatalogPool.ConsensusItem? {
        val target = MacCms.squashName(name)
        val feed = featuredFeed ?: return null
        val all = feed.hero + feed.hot + feed.movies + feed.series + feed.anime + feed.variety
        return all.firstOrNull { it.key == target }
    }

    private fun openResumeDetail(resume: Resume) {
        findConsensusByName(resume.show)?.let {
            openConsensus(it)
            return
        }
        val key = MacCms.squashName(resume.show)
        Shows.get(key)?.let {
            startActivity(DetailActivity.intent(this, it.key, supplementSources = true))
            return
        }
        openFavorite(Favorite(show = resume.show, key = key, site = resume.site, pic = resume.pic, savedAt = resume.savedAt))
    }

    private fun openFavorite(fav: Favorite) {
        Shows.get(fav.key)?.let {
            startActivity(DetailActivity.intent(this, fav.key, supplementSources = true))
            return
        }
        findConsensusByName(fav.show)?.let {
            openConsensus(it)
            return
        }
        favLookupJob?.cancel()
        NoticePill.show(this, getString(R.string.home_fav_searching, fav.show), 2600L)
        favLookupJob = scope.launch {
            val found = ArrayList<MacCms.Hit>()
            withContext(Dispatchers.IO) {
                MacCms.search(this@HomeActivity, fav.show, onHits = { batch -> found += batch })
            }
            if (found.isEmpty()) {
                NoticePill.show(this@HomeActivity, getString(R.string.home_fav_failed, fav.show))
                return@launch
            }
            val shows = Shows.group(found)
            Shows.keep(shows)
            val target = shows.firstOrNull { it.name == fav.show } ?: shows.first()
            startActivity(DetailActivity.intent(this@HomeActivity, target.key))
        }
    }

    private fun openShow(show: Show) {
        startActivity(DetailActivity.intent(this, show.key))
    }

    private fun playResume(last: Resume) {
        startActivity(
            PlayerActivity.intent(
                this,
                show = last.show,
                site = last.site,
                showKey = MacCms.squashName(last.show),
                pic = last.pic,
                episodes = last.episodes,
                index = last.index,
                startMs = last.positionMs,
            )
        )
    }

    private fun continueLabel(ep: Int, positionMs: Long): String =
        if (positionMs > 0) {
            getString(R.string.hero_continue_ep, ep, clock(positionMs))
        } else {
            getString(R.string.hero_continue_ep_start, ep)
        }

    private fun clock(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }

    private fun unclipTree(target: View?) {
        val vg = target as? ViewGroup ?: return
        if (vg.id == R.id.heroCard || vg.id == R.id.heroPosterBox) return
        // 裁切分工：纵向统一交给 tabContentRoot（VerticalClipFrameLayout，只裁上下），
        // 所以这里把每一层都放开，避免中间某层又把焦点放大的边缘切掉；
        // 横向滚动条自己裁（FocusRowScrollView + clipChildren=false）。
        vg.clipChildren = false
        vg.clipToPadding = false
        for (i in 0 until vg.childCount) unclipTree(vg.getChildAt(i))
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
        ).toInt()

}

