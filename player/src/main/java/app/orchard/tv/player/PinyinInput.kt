package app.orchard.tv.player

import android.content.Context
import app.orchard.tv.system.MiniJson

/**
 * 读取随包 `assets/pinyin.json`（由 `tools/gen_pinyin.py` 生成：400 合法音节 + 6763 GB2312 汉字 + 词频权重 + 二元联想），
 * 提供九宫格数字串（2~9）到合法拼音音节、候选字与后续字联想的匹配。
 */
object PinyinInput {

    data class Phrase(
        val word: String,
        val initT9: String,
        val fullT9: String,
        val score: Int,
    )

    data class Dict(
        val syllables: List<String>,
        val t9BySyllable: Map<String, String>,
        val chars: Map<String, List<String>>,
        val weights: Map<String, Int> = emptyMap(),
        val nextChars: Map<String, List<String>> = emptyMap(),
        val phrases: List<Phrase> = emptyList(),
    )

    @Volatile
    private var cached: Dict? = null

    fun dict(context: Context): Dict {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val text = context.assets.open("pinyin.json").bufferedReader().use { it.readText() }
            return parseJson(text).also { cached = it }
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun parseJson(text: String): Dict {
        val root = MiniJson.parseObject(text).orEmpty()
        val syllables = MiniJson.strList(root, "syllables")
        val t9Map = HashMap<String, String>(syllables.size)
        for (s in syllables) t9Map[s] = toT9(s)

        val charsRaw = root["chars"] as? Map<String, Any?> ?: emptyMap()
        val charsMap = HashMap<String, List<String>>(charsRaw.size)
        for ((k, v) in charsRaw) {
            val arr = (v as? List<Any?>).orEmpty().mapNotNull { it?.toString() }
            charsMap[k] = arr
        }

        val weightsRaw = root["weights"] as? Map<String, Any?> ?: emptyMap()
        val weightsMap = HashMap<String, Int>(weightsRaw.size)
        for ((k, v) in weightsRaw) {
            val num = when (v) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull() ?: 0
                else -> 0
            }
            weightsMap[k] = num
        }

        val nextRaw = root["nextChars"] as? Map<String, Any?> ?: emptyMap()
        val nextMap = HashMap<String, List<String>>(nextRaw.size)
        for ((k, v) in nextRaw) {
            val arr = when (v) {
                is String -> v.map { it.toString() }
                is List<*> -> v.mapNotNull { it?.toString()?.takeIf(String::isNotEmpty) }
                else -> emptyList()
            }
            if (arr.isNotEmpty()) nextMap[k] = arr
        }

        val phrasesRaw = root["phrases"] as? List<Any?> ?: emptyList()
        val phraseList = ArrayList<Phrase>(phrasesRaw.size)
        for (item in phrasesRaw) {
            val arr = item as? List<*> ?: continue
            val word = arr.getOrNull(0)?.toString()?.takeIf { it.isNotEmpty() } ?: continue
            val initT9 = arr.getOrNull(1)?.toString().orEmpty()
            val fullT9 = arr.getOrNull(2)?.toString().orEmpty()
            val score = (arr.getOrNull(3) as? Number)?.toInt() ?: 0
            phraseList += Phrase(word, initT9, fullT9, score)
        }

        return Dict(syllables, t9Map, charsMap, weightsMap, nextMap, phraseList)
    }

    /**
     * 给定 2..9 数字序列，返回完全匹配的音节在前、前缀匹配在后的候选音节列表（最多 [limit] 个）。
     * - 同等命中下按音节最高频词权重降序排列，不再机械按字母表；
     * - 若提供 [prevChar]，能与前字组成高频联想词的音节直接置顶（例如「狂」+ `2426` -> `biao` 排第一）。
     */
    fun matchT9(
        context: Context,
        digits: String,
        limit: Int = 12,
        prevChar: String? = null,
    ): List<String> = matchT9(dict(context), digits, limit, prevChar)

    internal fun matchT9(
        d: Dict,
        digits: String,
        limit: Int = 12,
        prevChar: String? = null,
    ): List<String> {
        if (digits.isEmpty()) return emptyList()
        val assocSet = prevChar?.let { d.nextChars[it] }.orEmpty().toSet()
        val exact = ArrayList<String>()
        val prefix = ArrayList<String>()
        for (syl in d.syllables) {
            val code = d.t9BySyllable[syl].orEmpty()
            if (code == digits) {
                exact += syl
            } else if (code.startsWith(digits)) {
                prefix += syl
            }
        }

        fun hasAssoc(syl: String): Boolean {
            if (assocSet.isEmpty()) return false
            return d.chars[syl]?.any { it in assocSet } == true
        }

        exact.sortWith(
            compareByDescending<String> { hasAssoc(it) }
                .thenByDescending { d.weights[it] ?: 0 }
                .thenBy { it }
        )
        prefix.sortWith(
            compareByDescending<String> { hasAssoc(it) }
                .thenBy<String> { it.length }
                .thenByDescending { d.weights[it] ?: 0 }
                .thenBy { it }
        )
        return (exact + prefix).take(limit)
    }

    fun charsFor(context: Context, syllable: String, prevChar: String? = null): List<String> =
        charsFor(dict(context), syllable, prevChar)

    internal fun charsFor(d: Dict, syllable: String, prevChar: String? = null): List<String> {
        val base = d.chars[syllable].orEmpty()
        val assoc = prevChar?.let { d.nextChars[it] }.orEmpty()
        if (assoc.isEmpty() || base.isEmpty()) return base
        val assocRank = assoc.withIndex().associate { (idx, ch) -> ch to idx }
        val boosted = base.filter { it in assocRank }.sortedBy { assocRank[it] }
        if (boosted.isEmpty()) return base
        return boosted + base.filterNot { it in assocRank }
    }

    fun nextChars(context: Context, prevChar: String, limit: Int = 8): List<String> =
        nextChars(dict(context), prevChar, limit)

    internal fun nextChars(d: Dict, prevChar: String, limit: Int = 8): List<String> =
        if (prevChar.isEmpty()) emptyList() else d.nextChars[prevChar].orEmpty().take(limit)

    fun hotPhrases(context: Context, limit: Int = 6): List<String> =
        dict(context).phrases.take(limit).map { it.word }

    fun matchPhrases(context: Context, digits: String, limit: Int = 3): List<String> =
        matchPhrases(dict(context), digits, limit)

    internal fun matchPhrases(d: Dict, digits: String, limit: Int = 3): List<String> {
        if (digits.length < 2 || d.phrases.isEmpty()) return emptyList()
        val hits = ArrayList<Pair<Int, Phrase>>()
        for (p in d.phrases) {
            val rank = when {
                p.fullT9 == digits -> 4000
                p.initT9 == digits -> 3000
                digits.length >= 4 && p.fullT9.startsWith(digits) -> 2000
                digits.length >= 2 && p.initT9.startsWith(digits) -> 1000
                else -> 0
            }
            if (rank > 0) hits += (rank + p.score) to p
        }
        return hits.sortedByDescending { it.first }.take(limit).map { it.second.word }
    }

    private fun toT9(s: String): String = buildString(s.length) {
        for (ch in s.lowercase()) {
            append(
                when (ch) {
                    'a', 'b', 'c' -> '2'
                    'd', 'e', 'f' -> '3'
                    'g', 'h', 'i' -> '4'
                    'j', 'k', 'l' -> '5'
                    'm', 'n', 'o' -> '6'
                    'p', 'q', 'r', 's' -> '7'
                    't', 'u', 'v' -> '8'
                    'w', 'x', 'y', 'z' -> '9'
                    else -> ' '
                }
            )
        }
    }
}
