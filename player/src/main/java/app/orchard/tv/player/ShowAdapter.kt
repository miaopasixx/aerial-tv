package app.orchard.tv.player

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.orchard.tv.system.SiteHealthStore

/** 搜索结果卡片：海报 + 片名 + 元信息 + 有几个源。 */
class ShowAdapter(
    private val onClick: (Show) -> Unit,
    /** 第一排往上应该回到搜索框，而不是回到历史 chip 里。 */
    private val upTarget: () -> Int = { View.NO_ID },
) :
    RecyclerView.Adapter<ShowAdapter.Holder>() {

    private val shows = ArrayList<Show>()

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val poster: ImageView = view.findViewById(R.id.poster)
        val name: TextView = view.findViewById(R.id.name)
        val meta: TextView = view.findViewById(R.id.meta)
        val sources: TextView = view.findViewById(R.id.sources)
        val watch: TextView = view.findViewById(R.id.watch)
    }
    /** 按片名的 key 找它在当前列表里的下标；焦点链要用。 */
    fun indexOf(key: String): Int = shows.indexOfFirst { it.key == key }

    fun submit(list: List<Show>) {
        shows.clear()
        shows.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = shows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.row_show, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val show = shows[position]
        val ctx = holder.itemView.context
        // 卡片刷新时靠这个 tag 把焦点还给同一部片（列表边问边长，不带走焦点）。
        holder.itemView.tag = show.key
        holder.name.text = show.name

        val meta = show.meta().ifBlank { ctx.getString(R.string.card_eps, show.maxEpisodes) }
        holder.meta.text = meta
        // 最优源优先反馈：卡片直接写「站名·健康度」，让用户不点进去就知道这片的源卡不卡。
        val topHit = show.hits.maxByOrNull { hit ->
            runCatching { SiteHealthStore.score(ctx, hit.key.ifBlank { hit.site }) }.getOrDefault(-1.0)
        }
        val topLabel = if (topHit == null || topHit.site.isBlank()) "" else {
            val s = runCatching { SiteHealthStore.score(ctx, topHit.key.ifBlank { topHit.site }) }.getOrDefault(-1.0)
            val grade = when {
                s >= 70.0 -> "稳"
                s >= 40.0 -> "可用"
                else -> "较慢"
            }
            "${topHit.site}·$grade"
        }
        holder.sources.text = ctx.getString(
            R.string.card_sources, show.playableSourceCount, show.maxEpisodes,
        ) + if (topLabel.isNotBlank()) "  " + topLabel else ""

        Poster.bind(holder.poster, show.pic, holder.poster.width, show.name)

        // 看过的话直接告诉看到第几集，不用点进去再找。
        val last = Progress.lastEpisode(ctx, show.name)
        if (last >= 0) {
            holder.watch.text = ctx.getString(R.string.card_watch, last + 1)
            holder.watch.visibility = View.VISIBLE
        } else {
            holder.watch.visibility = View.GONE
        }

        holder.itemView.setOnClickListener { onClick(show) }
        holder.itemView.nextFocusUpId = if (position < 2) upTarget() else View.NO_ID

        // 遥控器没有鼠标指针，「我到底停在哪一张」全靠焦点反馈。
        // 只变边框不够：整块放大一点，隔两米也看得出光标在移动。
        holder.itemView.setOnFocusChangeListener { v, has ->
            v.animate().cancel()
            v.animate()
                .scaleX(if (has) FOCUS_SCALE else 1f)
                .scaleY(if (has) FOCUS_SCALE else 1f)
                .setDuration(if (has) 130 else 110)
                .start()
            v.elevation = if (has) v.resources.displayMetrics.density * 14f else 0f
        }
        // 视图被回收去显示别的片子时，缩放状态不能跟着带走。
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
    }

    private companion object {
        const val FOCUS_SCALE = 1.04f
    }
}
