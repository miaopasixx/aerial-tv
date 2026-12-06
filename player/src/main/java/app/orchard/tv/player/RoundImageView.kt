package app.orchard.tv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.ImageView

/**
 * 真正能在 Android 9 电视上生效的圆角 ImageView。
 *
 * 为什么需要它：Android 9 (API 28) 上，View.clipToOutline 只裁背景和阴影，
 * 不裁 ImageView 在 onDraw() 里画的 Bitmap，导致海报永远是直角。
 * 必须在 draw() 里显式 clipPath，才能保证位图四角真正被切成圆角。
 */
class RoundImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ImageView(context, attrs, defStyleAttr) {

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
        cornerRadius = resources.getDimension(R.dimen.r_card)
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
