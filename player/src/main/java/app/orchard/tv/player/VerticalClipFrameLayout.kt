package app.orchard.tv.player

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 只裁上下的容器。
 *
 * 电视上的「选中」靠整卡放大，卡片会比布局尺寸大出几个像素：第一张卡的左侧描边
 * 正好压在容器的内容边界上，于是被削成一条直边 —— 这是首页货架、频道墙、搜索结果
 * 都会犯的同一个错。
 *
 * 系统只能整块裁（clipChildren）：要么全裁（放大被削），要么全不裁（滚动内容会画到
 * 顶部导航栏上）。两者都不能接受，所以这里自己画一次裁切区：
 * 横向左右各放开 4 个屏宽（足够任何焦点放大和投影），纵向按容器高度照旧裁掉。
 *
 * 用法：页签内容容器（tabContentRoot）用它 + clipChildren=false。
 * 里面的横向滚动容器仍然要自己裁（clipChildren=true），否则滚出视口的历史卡片
 * 会停在屏幕上不动。
 */
class VerticalClipFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    override fun dispatchDraw(canvas: Canvas) {
        val save = canvas.save()
        // 不写 Float.NEGATIVE_INFINITY：某些 GPU 驱动对无限裁切区的处理不一致。
        canvas.clipRect(-width * 4f, 0f, width * 5f, height.toFloat())
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }
}
