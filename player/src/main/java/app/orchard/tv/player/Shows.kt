package app.orchard.tv.player

import app.orchard.tv.system.CatalogPool
import app.orchard.tv.system.EpisodeSource
import app.orchard.tv.system.MacCms

/**
 * 一部片，跨所有源合并后的样子。
 *
 * 同一个片名在不同站上可能集数、年份都不一样（有的是合集、有的是单集、有的是同名不同片），
 * 所以每一条 [MacCms.Hit] 都留着：详情页把差异直接摊开给用户看，而不是替他合并掉。
 */
data class Show(
    val key: String,
    val name: String,
    val year: String,
    val area: String,
    val type: String,
    val remarks: String,
    val content: String,
    val actor: String,
    val director: String,
    val pic: String,
    val maxEpisodes: Int,
    val hits: List<MacCms.Hit>,
) {
    val sourceCount: Int get() = hits.size

    /**
     * 真正「能播」的源数。
     *
     * 卡片角标、详情页标题、选源面板标题都只报这一个数字：以前三处各用各的口径
     * （站点数 / 全部源 / 能播源），同一部片能同时写成「4 源」「3 源」「4 个」。
     * 不能播的源在面板里折叠成一行说明，不再参与计数。
     */
    val playableSourceCount: Int get() = hits.count { it.playable }

    /** 「2024 · 内地 · 综艺」这类一行元信息，缺的部分跳过。 */
    fun meta(): String = listOf(year, area, type, remarks)
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" · ")
}

/**
 * 搜索结果的临时存放处。
 *
 * 电视上没有 Parcelable 的必要：点一个卡片进详情页时，数据就在同一个进程里，
 * 记一份按 key 取的缓存比把整包 JSON 塞进 Intent 干净得多。
 */
object Shows {
    private val byKey = LinkedHashMap<String, Show>()

    // 只留汉字/字母/数字：不同站对同一部片的标点不一致（有的写全角逗号「，」、
    // 有的写全角冒号「：」），按「去掉标点后的名字」归桶，否则同一部片裂成两张卡。
    // 不用 \p{IsHan}：Android 9 的 ICU 不支持脚本类语法（实测 PatternSyntaxException
    // U_ILLEGAL_ARGUMENT_ERROR，进详情/播放页直接崩）。纯码点范围，无正则依赖。
    fun squash(text: String): String = buildString {
        for (c in text) {
            val cp = c.code
            val keep = cp in 0x2E80..0x9FFF || cp in 0xF900..0xFAFF ||
                cp in 0x20000..0x2FA1F ||
                cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code ||
                cp in '0'.code..'9'.code
            if (keep) append(c)
        }
    }

    /** 按片名合并：同名不同源归成一部片，集数最多的排前面。 */
    fun group(hits: List<MacCms.Hit>): List<Show> {
        val buckets = LinkedHashMap<String, MutableList<MacCms.Hit>>()
        for (hit in hits) {
            if (hit.name.isBlank()) continue
            buckets.getOrPut(squash(hit.name)) { ArrayList() }.add(hit)
        }
        val shows = buckets.map { (key, raw) ->
            // 同一个站可能被配了多条采集接口（走的还是同一个域名），搜出来就是同一个
            // 站名出现两三次、集数还不一样。用户看到「光速资源 40 集」「光速资源 40 集」
            // 只会觉得这 App 有 bug，所以这里按站名去重，留集数最多的那条。
            val list = raw.groupBy { it.site.ifBlank { it.key } }.values.map { same ->
                same.maxWithOrNull(
                    compareBy<MacCms.Hit> { it.episodes.size }.thenBy { it.match }
                ) ?: same.first()
            }
            val sorted = list.sortedWith(
                compareByDescending<MacCms.Hit> { it.episodes.size }.thenByDescending { it.match }
            )
            // 展示名用最长的那条（「狂飙之路不可挡 AI」比「狂飙」更能说明这是哪一部）
            val longest = list.maxByOrNull { it.name.length } ?: sorted.first()
            Show(
                key = key,
                name = longest.name,
                year = commonest(list) { it.year },
                area = commonest(list) { it.area },
                type = commonest(list) { it.type },
                remarks = commonest(list) { it.remarks },
                content = list.maxByOrNull { it.content.length }?.content.orEmpty(),
                actor = commonest(list) { it.actor },
                director = commonest(list) { it.director },
                pic = list.firstOrNull { it.pic.isNotBlank() }?.pic.orEmpty(),
                // 用去重整理后的集数：首页写「最多 53 集」、详情页却只有 39 格，用户会以为漏了集。
                maxEpisodes = list.maxOfOrNull { Episodes.tidyEpisodes(it.episodes).size } ?: 1,
                hits = sorted,
            )
        }
        return shows.sortedWith(
            compareByDescending<Show> { it.sourceCount }.thenByDescending { it.maxEpisodes }
        )
    }

    private fun commonest(list: List<MacCms.Hit>, pick: (MacCms.Hit) -> String): String =
        list.map(pick).filter { it.isNotBlank() }
            .groupingBy { it }.eachCount()
            .maxByOrNull { it.value }?.key.orEmpty()

    /**
     * 记下这批结果。是**合并**不是清空：搜索是边问边出的，
     * 清空会让用户已经点进去的那部片在下一批到达时从缓存里消失。
     */
    fun keep(shows: List<Show>) {
        shows.forEach { byKey[it.key] = it }
    }

    /** 将多站共识片库条目直接转为 [Show] 并存入进程内缓存，点进详情即带全部已合并片源。 */
    fun fromConsensus(item: CatalogPool.ConsensusItem): Show {
        val sortedHits = item.hits.sortedWith(
            compareByDescending<MacCms.Hit> { Episodes.tidyEpisodes(it.episodes).size }
                .thenByDescending { it.playable }
        )
        return Show(
            key = item.key,
            name = item.name,
            year = item.year,
            area = item.area,
            type = item.type,
            remarks = item.remarks,
            content = item.content,
            actor = item.actor,
            director = item.director,
            pic = item.pic,
            maxEpisodes = sortedHits.maxOfOrNull { Episodes.tidyEpisodes(it.episodes).size }
                ?: item.maxEpisodes.coerceAtLeast(1),
            hits = sortedHits,
        )
    }

    fun keepConsensus(items: List<CatalogPool.ConsensusItem>): List<Show> =
        items.map { fromConsensus(it) }.also { keep(it) }

    /** 把详情页后台新补全的站点并入现有 [Show]，按站名去重并保留原有片源。 */
    fun mergeMore(key: String, extraHits: List<MacCms.Hit>): Show? {
        val existing = byKey[key] ?: return null
        if (extraHits.isEmpty()) return existing
        val merged = group(existing.hits + extraHits).firstOrNull { it.key == key }
            ?: existing.copy(
                hits = (existing.hits + extraHits)
                    .distinctBy { it.site.ifBlank { it.key } }
                    .sortedByDescending { Episodes.tidyEpisodes(it.episodes).size },
            )
        byKey[key] = merged
        return merged
    }

    /** 换了新词，上一次的结果不要再留着。 */
    fun clear() = byKey.clear()

    fun get(key: String): Show? = byKey[key]

    /**
     * 按片名反查。
     *
     * 「最近在看」直接拉起播放页时手里只有片名（历史记录里只存了片名，没存 key），
     * 拿不到 Show 就不知道这部片还有哪些源，换源面板会退化成只有一个源。
     * 这里按 squash 后的片名再找一遍，让这种情况也能列出全部源。
     */
    fun findByName(name: String): Show? {
        if (name.isBlank()) return null
        byKey[squash(name)]?.let { return it }
        val key = squash(name)
        return byKey.values.firstOrNull { squash(it.name) == key }
    }
}

/**
 * 剧集清单的整理：去重 + 自然排序。
 *
 * 采集站给的顺序是按入库时间排的，所以「第01集」后面跟着「彩蛋1」「彩蛋10」「彩蛋2」这种东西，
 * 53 集的片子在电视上一屏 8 个格子，用户根本找不到「第9集」。
 * 这里统一成：正片（以「第」开头）按数字从小到大，花絮/彩蛋垫在后面，同样按数字排。
 */
object Episodes {
    /** 「第20261022期第03期」「彩蛋10」里的数字，取最后一段（有多个数字时以最靠后的为准）。 */
    private fun number(label: String): Int =
        Regex("[0-9]+").findAll(label).lastOrNull()?.value?.toIntOrNull() ?: Int.MAX_VALUE

    /** 详情页手里的剧集是 [EpisodeSource.Episode]，单独排一遍再交给渲染和播放。 */
    fun tidyEpisodes(episodes: List<EpisodeSource.Episode>): List<EpisodeSource.Episode> {
        val seen = HashSet<String>()
        val kept = ArrayList<EpisodeSource.Episode>(episodes.size)
        for (ep in episodes) {
            if (!seen.add(ep.label)) continue
            kept += ep
        }
        return kept.sortedWith(
            compareBy<EpisodeSource.Episode> { if (it.label.startsWith("第")) 0 else 1 }
                .thenBy { number(it.label) }
                .thenBy { it.label }
        )
    }

    fun tidy(episodes: List<Pair<String, String>>): List<Pair<String, String>> {
        val seen = HashSet<String>()
        val kept = ArrayList<Pair<String, String>>(episodes.size)
        for (ep in episodes) {
            val label = ep.first.trim()
            // 同名集重复出现（有的站把同一集挂了两条地址）只留第一条能播的。
            if (!seen.add(label)) continue
            kept += label to ep.second
        }
        return kept.sortedWith(
            compareBy<Pair<String, String>> { if (it.first.startsWith("第")) 0 else 1 }
                .thenBy { number(it.first) }
                .thenBy { it.first }
        )
    }
}
