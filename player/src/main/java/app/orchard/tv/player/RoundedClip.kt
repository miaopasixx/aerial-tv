package app.orchard.tv.player

import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider

/**
 * 把视图按圆角裁切（含位图）。
 *
 * 为什么要写这段：`android:clipToOutline` 这个 XML 属性是 API 31 才有的，
 * 而我们的电视普遍是 Android 9，属性被静默忽略 —— 于是剧照四角是直角、卡片是圆角，
 * 四个角上各漏一个白三角。只能在代码里设：`clipToOutline = true` 是 API 21 就有的方法。
 *
 * 圆角半径一律显式给：卡片有内边距时图片的圆角要小一点（外圆角减内边距），
 * 不然角上的缝隙宽窄不一，看着像没对齐。
 */
fun View.clipRound(radiusPx: Float = -1f) {
    val r = if (radiusPx > 0f) radiusPx else resources.getDimension(R.dimen.r_card)
    if (this is RoundImageView) {
        this.cornerRadius = r
    } else if (this is RoundFrameLayout) {
        this.cornerRadius = r
    }
    val prev = getTag(R.id.tag_round_radius) as? Float
    if (prev == r && clipToOutline) return
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val radius = minOf(r, minOf(view.width, view.height) / 2f)
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }
    clipToOutline = true
    setTag(R.id.tag_round_radius, r)
}
