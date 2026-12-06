package app.orchard.tv.system

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections

/**
 * 极速并发起播竞速（第一阶段：1~2.5s 初筛）。
 *
 * 结合 [SiteHealthStore] 历史健康分 + 上次记忆 + 集数完整度先排好候选序，
 * 再并发向 Top 候选发轻量探针（仅拉 m3u8 + 首片前段 ~384KB 或限时采样），
 * 谁先达标（绿/可直连）就立刻汇报，绝不让用户等所有源串行跑完 20 秒三点采样才看片。
 */
object QuickRace {

    data class Candidate(
        val key: String,
        val site: String,
        val url: String,
        val episodes: Int,
        val remembered: Boolean = false,
    )

    data class Outcome(
        val candidate: Candidate,
        val verdict: StreamVerdict.Verdict,
        val healthScore: Double,
        val elapsedMs: Long,
    )

    data class Result(
        val winner: Outcome?,
        val outcomes: List<Outcome>,
    )

    /** 按健康画像 + 记忆 + 集数完整度算出初始排序（0ms）。 */
    fun prioritize(
        context: Context?,
        candidates: List<Candidate>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Candidate> {
        if (candidates.size <= 1) return candidates
        val maxEps = candidates.maxOfOrNull { it.episodes }?.coerceAtLeast(1) ?: 1
        return candidates.sortedByDescending { c ->
            val playableBonus = if (c.url.contains(".m3u8", ignoreCase = true)) 1000.0 else 0.0
            val health = SiteHealthStore.score(context, c.key, nowMs)
            // 记忆源加权前提是健康分没有明显恶化（< 30 说明最近经常卡或连不上，不再盲从记忆）
            val rememberBonus = if (c.remembered && health >= 30.0) 18.0 else 0.0
            val completeness = (c.episodes.toDouble() / maxEps.toDouble()) * 25.0
            playableBonus + health + rememberBonus + completeness
        }
    }

    /**
     * 并发轻量竞速：默认最多并行 4 路、总预算 2500ms。
     *
     * @param stopOnGreen 为 true 时拿到首个绿源后可尽早收口（仍会保留已完成的结果）；
     *   详情页希望 Top 几个候选都能亮出初始徽标，因此默认 false（2.5s 内并发一起跑完）。
     */
    suspend fun race(
        context: Context?,
        candidates: List<Candidate>,
        concurrency: Int = 4,
        maxCandidates: Int = 6,
        budgetMs: Long = 2_500L,
        stopOnGreen: Boolean = false,
        onOutcome: suspend (Outcome) -> Unit = {},
        probeFn: suspend (Candidate) -> StreamVerdict.Verdict = { c ->
            StreamVerdict.quickCheck(c.url, maxBytes = 384 * 1024, timeoutMs = budgetMs)
        },
    ): Result {
        val playable = prioritize(context, candidates)
            .filter { it.url.contains(".m3u8", ignoreCase = true) }
            .take(maxCandidates.coerceAtLeast(1))
        if (playable.isEmpty()) return Result(null, emptyList())

        val outcomes = Collections.synchronizedList(ArrayList<Outcome>())
        val sem = Semaphore(concurrency.coerceAtLeast(1))
        val greenSignal = CompletableDeferred<Outcome>()

        withTimeoutOrNull(budgetMs.coerceAtLeast(500L)) {
            coroutineScope {
                val jobs = playable.map { cand ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            val start = System.currentTimeMillis()
                            val verdict = try {
                                probeFn(cand)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                StreamVerdict.Verdict(
                                    StreamVerdict.Grade.RED,
                                    emptyList(),
                                    "连不上",
                                    quick = true,
                                )
                            }
                            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                            val ok = verdict.checks.isNotEmpty() && verdict.kbps > 0
                            SiteHealthStore.recordProbe(
                                context = context,
                                siteKey = cand.key,
                                ok = ok,
                                ttfbMs = verdict.ttfbMs.takeIf { it > 0 },
                                kbps = verdict.kbps.takeIf { it > 0 },
                            )
                            val score = SiteHealthStore.score(context, cand.key)
                            val outcome = Outcome(cand, verdict, score, elapsed)
                            outcomes += outcome
                            onOutcome(outcome)
                            if (verdict.grade == StreamVerdict.Grade.GREEN) {
                                greenSignal.complete(outcome)
                            }
                            outcome
                        }
                    }
                }
                if (stopOnGreen) {
                    val watcher = async {
                        greenSignal.await()
                        jobs.forEach { if (it.isActive) it.cancel() }
                    }
                    jobs.forEach { runCatching { it.await() } }
                    watcher.cancel()
                } else {
                    jobs.forEach { runCatching { it.await() } }
                }
            }
        }

        val snapshot = synchronized(outcomes) { outcomes.toList() }
        val winner = pickWinner(context, snapshot)
        return Result(winner, snapshot)
    }

    /** 从已有结果里挑最稳的一路：GREEN > AMBER > RED，同档比供需比/健康分/集数。 */
    fun pickWinner(context: Context?, outcomes: List<Outcome>): Outcome? {
        val valid = outcomes.filter { it.verdict.checks.isNotEmpty() && it.verdict.kbps > 0 }
        if (valid.isEmpty()) return null
        return valid.maxWithOrNull(
            compareBy<Outcome>(
                {
                    when (it.verdict.grade) {
                        StreamVerdict.Grade.GREEN -> 2
                        StreamVerdict.Grade.AMBER -> 1
                        StreamVerdict.Grade.RED -> 0
                    }
                },
                { it.candidate.episodes },
                { it.verdict.floor },
                { SiteHealthStore.score(context, it.candidate.key) },
            )
        )
    }
}
