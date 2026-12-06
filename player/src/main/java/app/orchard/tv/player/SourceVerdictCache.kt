package app.orchard.tv.player

import app.orchard.tv.system.StreamVerdict

/**
 * 源验速结论的进程内缓存，按片存，**一小时有效**。
 */
object SourceVerdictCache {
    private const val FRESH_MS = 60 * 60 * 1000L

    class Snapshot(
        val verdicts: Map<String, StreamVerdict.Verdict>,
        val unplayable: Set<String>,
        val complete: Boolean,
    )

    private data class Entry(val at: Long, val snap: Snapshot)

    private val byShow = HashMap<String, Entry>()

    /** 一小时内的结论；过期返回 null（顺带把过期条目清掉）。 */
    @Synchronized
    fun get(showKey: String): Snapshot? {
        val entry = byShow[showKey] ?: return null
        return if (System.currentTimeMillis() - entry.at < FRESH_MS) {
            entry.snap
        } else {
            byShow.remove(showKey)
            null
        }
    }

    @Synchronized
    fun put(showKey: String, snap: Snapshot) {
        byShow[showKey] = Entry(System.currentTimeMillis(), snap)
    }

    @Synchronized
    fun clear(showKey: String) {
        byShow.remove(showKey)
    }

    @Synchronized
    fun clearAll() {
        byShow.clear()
    }
}
