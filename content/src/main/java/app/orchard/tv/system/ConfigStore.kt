package app.orchard.tv.system

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 用户导入的 config 仓库：磁盘上一份索引 + 每仓一份站点清单。
 *
 * 为什么不放进 SharedPreferences：一份多仓配置动辄上千个站点、几十个字段，
 * 存成文件既好排查（`adb pull` 直接看）也不会把 prefs 撑爆。
 *
 * 目录：`Android/data/<包名>/files/configs/`
 * - `index.json`    仓的元信息（名字、来源、导入时间、可用站数）——界面只读这个
 * - `repo-<id>.json` 该仓的站点与直播清单——搜索时才读
 */
object ConfigStore {
    private const val TAG = "ConfigStore"
    private const val DIR = "configs"
    private const val INDEX = "index.json"

    class Meta(val id: String, val name: String, val url: String, val importedAt: Long, val sites: Int, val usable: Int, val lives: Int, val note: String)

    private fun dir(context: Context): File = File(context.getExternalFilesDir(null), DIR).apply { mkdirs() }

    private fun indexFile(context: Context): File = File(dir(context), INDEX)

    /** 仓的元信息列表，新导入的在前。 */
    fun list(context: Context): List<Meta> = runCatching {
        val file = indexFile(context)
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Meta(
                id = o.optString("id"),
                name = o.optString("name").ifBlank { o.optString("id") },
                url = o.optString("url"),
                importedAt = o.optLong("at"),
                sites = o.optInt("sites"),
                usable = o.optInt("usable"),
                lives = o.optInt("lives"),
                note = o.optString("note"),
            )
        }
    }.onFailure { Log.w(TAG, "index read failed", it) }.getOrDefault(emptyList())

    /**
     * 保存一次导入的结果。同一个 URL 再导一次视为「更新」：覆盖旧站点，不堆重复仓。
     */
    fun save(context: Context, repos: List<TvBoxConfig.Repo>) {
        val dir = dir(context)
        val metas = list(context).associateBy { it.url }.toMutableMap()
        for (repo in repos) {
            runCatching {
                File(dir, "repo-${repo.id}.json").writeText(encode(repo))
                metas[repo.url] = Meta(
                    id = repo.id, name = repo.name, url = repo.url, importedAt = System.currentTimeMillis(),
                    sites = repo.sites.size, usable = repo.usableSites.size, lives = repo.lives.size, note = repo.note,
                )
            }.onFailure { Log.w(TAG, "save failed ${repo.id}", it) }
        }
        val arr = JSONArray()
        metas.values.sortedByDescending { it.importedAt }.forEach { m ->
            arr.put(
                JSONObject()
                    .put("id", m.id).put("name", m.name).put("url", m.url).put("at", m.importedAt)
                    .put("sites", m.sites).put("usable", m.usable).put("lives", m.lives).put("note", m.note)
            )
        }
        runCatching { indexFile(context).writeText(arr.toString()) }
            .onFailure { Log.w(TAG, "index write failed", it) }
    }

    fun remove(context: Context, id: String) {
        val metas = list(context).filter { it.id != id }
        val dir = dir(context)
        File(dir, "repo-$id.json").delete()
        val arr = JSONArray()
        metas.forEach { m ->
            arr.put(
                JSONObject().put("id", m.id).put("name", m.name).put("url", m.url).put("at", m.importedAt)
                    .put("sites", m.sites).put("usable", m.usable).put("lives", m.lives).put("note", m.note)
            )
        }
        runCatching { indexFile(context).writeText(arr.toString()) }
    }

    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }

    /** 所有仓里可搜索的站点（去重，按 key 保序）。 */
    fun sites(context: Context): List<SourceCatalog.Site> {
        val out = LinkedHashMap<String, SourceCatalog.Site>()
        for (meta in list(context)) {
            val file = File(dir(context), "repo-${meta.id}.json")
            if (!file.exists()) continue
            val sites = runCatching { decode(file.readText()) }.onFailure { Log.w(TAG, "repo read ${meta.id}", it) }.getOrNull() ?: continue
            for (site in sites) {
                if (!site.usable) continue
                out.putIfAbsent("${meta.id}/${site.key}", SourceCatalog.Site(site.key, site.name, site.api))
            }
        }
        return out.values.toList()
    }

    // ------------------------------------------------------------------ 序列化

    /** 用户手动添加的启用站点 key 列表；文件不存在返回 null（首次启动）。 */
    fun enabledSiteKeys(context: Context): List<String>? {
        val file = File(dir(context), "enabled-sites.json")
        if (!file.exists()) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        // 当前写的是 {"keys":[...]}。早期版本写过裸数组，两种都认——
        // 不认对象的那一版会让「停用某个站」在下次打开设置页时静默失踪。
        return runCatching {
            val arr = runCatching { JSONObject(text).getJSONArray("keys") }
                .getOrElse { JSONArray(text) }
            (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
        }.getOrNull()
    }

    fun setEnabledSiteKeys(context: Context, keys: List<String>) {
        val file = File(dir(context), "enabled-sites.json")
        val arr = JSONArray()
        for (k in keys) arr.put(k)
        runCatching { file.writeText(JSONObject().put("keys", arr).toString()) }
    }

    private fun encode(repo: TvBoxConfig.Repo): String {
        val sites = JSONArray()
        for (s in repo.sites) {
            sites.put(
                JSONObject().put("key", s.key).put("name", s.name).put("type", s.type)
                    .put("api", s.api).put("ext", s.ext).put("searchable", s.searchable)
            )
        }
        val lives = JSONArray()
        for (l in repo.lives) {
            lives.put(JSONObject().put("name", l.name).put("url", l.url).put("api", l.api).put("epg", l.epg).put("logo", l.logo))
        }
        return JSONObject()
            .put("id", repo.id).put("name", repo.name).put("url", repo.url)
            .put("note", repo.note).put("at", System.currentTimeMillis())
            .put("sites", sites).put("lives", lives)
            .toString()
    }

    private fun decode(text: String): List<TvBoxConfig.Site>? {
        val root = LenientJson.objectOrNull(text) ?: return null
        val arr = root.optJSONArray("sites") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            TvBoxConfig.Site(
                key = o.optString("key"), name = o.optString("name"), type = o.optInt("type", 1),
                api = o.optString("api"), ext = o.optString("ext"), searchable = o.optBoolean("searchable", true),
            )
        }
    }
}
