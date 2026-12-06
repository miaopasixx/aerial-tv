package app.orchard.tv.player

import android.app.Activity
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 大屏统一的轻提示浮层（替代原生手机尺寸的 Toast）。
 *
 * 挂在当前 Activity 的 `android.R.id.content` 底部中央，使用 `@drawable/scrim_pill`
 * 深色玻璃胶囊 + 18sp 大字，不抢焦点、不拦截遥控器按键，停留约 2.4 秒后平滑淡出。
 */
object NoticePill {
    private const val TAG_KEY = 0x4E50494C

    fun show(activity: Activity, message: String, durationMs: Long = 2400L) {
        if (message.isBlank() || activity.isFinishing) return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        var pill = root.findViewWithTag<TextView>(TAG_KEY)
        if (pill == null) {
            val density = activity.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            pill = TextView(activity).apply {
                tag = TAG_KEY
                setBackgroundResource(R.drawable.scrim_pill)
                setTextColor(activity.getColor(R.color.label))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(dp(22), dp(12), dp(22), dp(12))
                elevation = dp(10).toFloat()
                isFocusable = false
                isClickable = false
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(48)
                    leftMargin = dp(48)
                    rightMargin = dp(48)
                }
            }
            root.addView(pill)
        }
        val hideToken = Any()
        pill.setTag(R.id.notice_token, hideToken)
        pill.text = message
        pill.animate().cancel()
        pill.visibility = View.VISIBLE
        pill.alpha = 0f
        pill.animate().alpha(1f).setDuration(160).start()
        pill.postDelayed({
            if (activity.isFinishing) return@postDelayed
            if (pill.getTag(R.id.notice_token) !== hideToken) return@postDelayed
            pill.animate()
                .alpha(0f)
                .setDuration(240)
                .withEndAction {
                    if (pill.getTag(R.id.notice_token) === hideToken) {
                        pill.visibility = View.GONE
                    }
                }
                .start()
        }, durationMs)
    }
}
