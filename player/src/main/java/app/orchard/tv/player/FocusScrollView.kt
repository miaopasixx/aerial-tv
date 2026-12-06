package app.orchard.tv.player

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.widget.ScrollView

/**
 * 焦点自动滚动的 ScrollView（TV 页面标准件）。
 *
 * 普通 ScrollView 不跟焦点：遥控器把焦点移到屏幕外的子 View，它「知道」焦点在哪
 * 但不滚过去——用户按了「下」画面不动，以为遥控器坏了。设置页这种长页面
 * （29 个站行 + 仓列表）必须靠它才能用遥控器走完全部内容。
 */
class FocusScrollView(context: Context) : ScrollView(context) {

    private val rect = Rect()

    init {
        isFillViewport = true
    }

    override fun requestChildFocus(child: View, focused: View) {
        super.requestChildFocus(child, focused)
        if (focused == null) return
        // focused 的矩形换算到本 ScrollView 的坐标系，再决定往哪滚。
        focused.getDrawingRect(rect)
        offsetDescendantRectToMyCoords(focused, rect)
        val y = rect.top.toInt() + paddingTop - 48
        if (y < scrollY || y + focused.height > scrollY + height) {
            smoothScrollTo(0, y.coerceAtLeast(0))
        }
    }
}
