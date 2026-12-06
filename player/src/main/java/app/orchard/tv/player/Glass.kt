package app.orchard.tv.player

import android.app.Activity
import android.os.Build
import android.view.WindowManager
import android.util.Log

/**
 * 「玻璃」在安卓端能做到什么程度，以及做不到什么。
 *
 * 网页上的 `backdrop-filter: blur()` 是「把背后的内容模糊掉再画上来」。
 * 安卓的 View 没有等价能力：`View.setRenderEffect()` 模糊的是**这个 View 自己的内容**，
 * 不是它背后的东西。想在单个窗口里做真背景模糊，只能把背景（含视频帧）截成位图再模糊上来，
 * 1080p 下每帧都要重做一次，电视的 GPU 撑不住。
 *
 * 所以这里的分层策略是：
 *  1. 背景用**预柔化**的径向光晕（`bg_gradient.xml` 里 gradientRadius 800dp+）。
 *     它在视觉上就等价于「已经模糊过的光」，而且零运行时开销 —— API 21 的老电视也一样细腻。
 *  2. 玻璃卡用「半透层 + 白描边 + 竖向光泽」模拟折射感，这是静态的、不用每帧算。
 *  3. API 31+ 且系统支持窗口模糊时，再给窗口加一层 `blurBehindRadius` 做锦上添花；
 *     不支持就静默跳过，界面完全一致（不做假降级、不留半透明空洞）。
 *
 * 一句话：这套「玻璃」是精心摆放的半透明材质，不是真的光学模拟。
 * 别为了追效果往这里塞 RenderEffect 全屏模糊，那会让低端电视掉帧。
 */
object Glass {

    private const val TAG = "Glass"

    /**
     * 尽最大努力开启窗口级背景模糊。[flags] 用默认值即可，只在 API 31+ 生效。
     *
     * 返回 true 只代表「请求发出去了」——很多电视系统根本不实现窗口模糊，
     * 这时界面应该和没调用时完全一样，不需要降级 UI。
     */
    fun requestWindowBlur(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return runCatching {
            val attrs = activity.window.attributes
            attrs.flags = attrs.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            attrs.blurBehindRadius = with(activity.resources.displayMetrics) { 24f * density }.toInt()
            activity.window.attributes = attrs
            true
        }.onFailure { Log.d(TAG, "window blur unavailable: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
    }
}
