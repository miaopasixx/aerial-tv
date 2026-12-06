package app.orchard.tv.player

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.widget.HorizontalScrollView

/**
 * 横向货架/筛选条：照常裁掉滚出视口的卡片，但左右各留一线余地。
 *
 * 焦点卡片会被放大（1.04–1.06 倍），最左那张的描边和投影正好压在滚动视口的边界上，
 * 被裁掉一条直边。整块放开裁切是不行的 —— 那样滚出去的卡片会停在屏幕上不动。
 *
 * 所以裁切区左右各放宽 [slack] 像素：既盖住滚出视口的内容（只多露一条几乎看不见的边），
 * 又让放大后的描边完整画出来。调用方必须同时把 clipChildren 设成 false，
 * 否则系统会在本类的裁切之前先按视口裁一次。
 */
class FocusRowScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : HorizontalScrollView(context, attrs, defStyleAttr) {

    /** 左右放宽的像素。默认 5dp，够覆盖 2:3 海报卡放大 1.06 倍后的溢出。 */
    var slack: Int = (context.resources.displayMetrics.density * 5f).toInt()

    override fun dispatchDraw(canvas: Canvas) {
        val save = canvas.save()
        // dispatchDraw runs in the scroll view's local coordinates, while child content
        // is translated by -scrollX. Keep the viewport clip anchored to the viewport,
        // not to the scrolling content, or later cards disappear as scrollX increases.
        canvas.clipRect(
            (scrollX - slack).toFloat(),
            0f,
            (scrollX + width + slack).toFloat(),
            height.toFloat(),
        )
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }
}
