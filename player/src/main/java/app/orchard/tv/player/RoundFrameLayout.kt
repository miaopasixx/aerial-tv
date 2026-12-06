package app.orchard.tv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 真正能在 Android 9 电视上裁剪子 View（如大剧照海报）的圆角容器。
 *
 * 为什么需要它：Android 9 的 ViewGroup.setClipToOutline(true) 不会裁剪子视图，
 * 导致 HeroCard 里的海报右侧直角溢出到圆角卡片外面。
 * 在 dispatchDraw() 里显式 clipPath 才能保证所有子视图都被严格限制在圆角内。
 */
class RoundFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val path = Path()
    private val rect = RectF()
    var cornerRadius: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                updatePath()
                invalidate()
            }
        }

    init {
        cornerRadius = resources.getDimension(R.dimen.r_lg)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updatePath()
    }

    private fun updatePath() {
        path.reset()
        if (width > 0 && height > 0 && cornerRadius > 0f) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            val r = minOf(cornerRadius, minOf(width, height) / 2f)
            path.addRoundRect(rect, r, r, Path.Direction.CW)
        }
    }

    override fun draw(canvas: Canvas) {
        if (cornerRadius > 0f && !path.isEmpty) {
            val save = canvas.save()
            canvas.clipPath(path)
            super.draw(canvas)
            canvas.restoreToCount(save)
        } else {
            super.draw(canvas)
        }
    }
}
