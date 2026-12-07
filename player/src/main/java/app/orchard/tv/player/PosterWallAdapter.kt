package app.orchard.tv.player

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.orchard.tv.system.CatalogPool

/**
 * 频道 5 列标准 2:3 竖版海报墙适配器。
 *
 * 严格按「每格实际像素宽度 × 1.5」锁死海报高度为 2:3，
 * 并在滑动到倒数第 5 项附近时触发 [onReachEnd] 自动拉取下一页 `pg++`。
 */
class PosterWallAdapter(
    private val posterWidthPx: Int,
    private val upTarget: () -> Int,
    private val onClick: (CatalogPool.ConsensusItem) -> Unit,
    private val onReachEnd: () -> Unit,
    private val onItemFocused: (Int) -> Unit = {},
    private val onNavigate: (code: Int, fromPos: Int) -> Unit = { _, _ -> },
) : RecyclerView.Adapter<PosterWallAdapter.Holder>() {

    private val items = ArrayList<CatalogPool.ConsensusItem>()
    private var skeletonRows = 0
    private val posterHeightPx = (posterWidthPx * 3) / 2

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val poster: ImageView = view.findViewById(R.id.poster)
        val badgeSource: TextView = view.findViewById(R.id.badgeSource)
        val badgeRemark: TextView = view.findViewById(R.id.badgeRemark)
        val title: TextView = view.findViewById(R.id.posterTitle)
        val meta: TextView = view.findViewById(R.id.posterMeta)
    }

    fun submit(list: List<CatalogPool.ConsensusItem>, append: Boolean = false) {
        skeletonRows = 0
        if (append && list.size >= items.size) {
            val oldCount = items.size
            var samePrefix = true
            for (i in 0 until oldCount) {
                if (items[i].key != list[i].key) {
                    samePrefix = false
                    break
                }
            }
            if (samePrefix && list.size > oldCount) {
                items.addAll(list.subList(oldCount, list.size))
                notifyItemRangeInserted(oldCount, list.size - oldCount)
                return
            }
        }
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun itemAt(pos: Int): CatalogPool.ConsensusItem? = items.getOrNull(pos)

    /**
     * 加载占位：骨架行代替「空列表 + 黑底」。遥控器用户看到的是一片黑，
     * 会以为 App 坏了；灰骨架读得出「正在加载」。真实数据 submit 后自动撤。
     */
    fun showSkeleton(rows: Int) {
        skeletonRows = rows.coerceAtLeast(0)
        notifyDataSetChanged()
    }

    fun indexOf(key: String): Int = items.indexOfFirst { it.key == key }

    override fun getItemCount(): Int = items.size + skeletonRows

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.row_poster, parent, false)
        view.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        val poster = view.findViewById<ImageView>(R.id.poster)
        poster.layoutParams = poster.layoutParams.apply {
            height = posterHeightPx
        }
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        if (position >= items.size) {
            bindSkeleton(holder)
            return
        }
        val item = items[position]
        val ctx = holder.itemView.context
        holder.itemView.tag = item.key
        holder.title.text = item.name

        val metaText = listOf(item.year, item.area, item.type)
            .filter { it.isNotBlank() }
            .distinct()
            .take(3)
            .joinToString(" · ")
            .ifBlank { ctx.getString(R.string.card_eps, item.maxEpisodes) }
        holder.meta.text = metaText

        if (item.consensusCount >= 2) {
            holder.badgeSource.text = ctx.getString(R.string.poster_multi_sources, item.consensusCount)
            holder.badgeSource.visibility = View.VISIBLE
        } else {
            holder.badgeSource.visibility = View.GONE
        }

        val remark = item.remarks.trim()
        if (remark.isNotBlank()) {
            holder.badgeRemark.text = remark
            holder.badgeRemark.visibility = View.VISIBLE
        } else {
            holder.badgeRemark.visibility = View.GONE
        }

        // posterFrame 有 3dp 内边距，图片圆角跟着小 3dp（与首页货架一致）。
        val corner = holder.poster.resources.getDimension(R.dimen.r_card) -
            holder.poster.resources.displayMetrics.density * 3f
        Poster.bind(holder.poster, item.pic, posterWidthPx, item.name, alts = item.picAlts, cornerPx = corner)
        // 顺手把后两张图拉进缓存，滚动时直接贴，不用一格一格等。
        for (i in 1..2) {
            items.getOrNull(position + i)?.pic?.takeIf { it.isNotBlank() }?.let { Poster.prefetch(it, posterWidthPx) }
        }
        holder.itemView.setOnClickListener { onClick(item) }
        // 方向键在焦点所在的卡片上拦截：系统焦点搜索只看得见已挂载的行，
        // 跨行「下」键到不了未挂载的下一排（永远不动）。这里自己算目标，
        // 交给 Activity 滚动并落焦点。
        holder.itemView.setOnKeyListener { _, code, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                -> {
                    val pos = holder.bindingAdapterPosition
                    if (pos < 0) return@setOnKeyListener false
                    onNavigate(code, pos)
                    return@setOnKeyListener true
                }
                else -> return@setOnKeyListener false
            }
        }
        holder.itemView.nextFocusUpId = if (position < 5) upTarget() else View.NO_ID
        holder.itemView.setOnFocusChangeListener { v, has ->
            v.animate().cancel()
            // 获焦反馈 = 描边高亮（card_bg 的 state_focus）：不做 scale/elevation——
            // 纹理缓存方案下获焦不能变形（整页是烤死的图），描边在 drawable 里。
            v.scaleX = 1f
            v.scaleY = 1f
            v.elevation = 0f
            holder.title.setTextColor(ctx.getColor(if (has) R.color.accent else R.color.label))
            if (has) onItemFocused(holder.bindingAdapterPosition.takeIf { it >= 0 } ?: position)
        }
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f

        if (position >= items.size - 6) {
            onReachEnd()
        }
    }

    private fun bindSkeleton(holder: Holder) {
        val ctx = holder.itemView.context
        holder.itemView.tag = null
        holder.title.text = ""
        holder.meta.text = ""
        holder.badgeSource.text = ""
        holder.badgeSource.visibility = View.GONE
        holder.badgeRemark.text = ""
        holder.badgeRemark.visibility = View.GONE
        val corner = holder.poster.resources.getDimension(R.dimen.r_card) -
            holder.poster.resources.displayMetrics.density * 3f
        Poster.bind(holder.poster, "", posterWidthPx, "", cornerPx = corner, skeleton = true)
        // 占位行不参与焦点和按键：遥控器一路「下」直接跳过它们。
        holder.itemView.setOnClickListener(null)
        holder.itemView.setOnKeyListener(null)
        holder.itemView.isFocusable = false
        holder.itemView.setOnFocusChangeListener(null)
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
        holder.itemView.elevation = 0f
    }
}
