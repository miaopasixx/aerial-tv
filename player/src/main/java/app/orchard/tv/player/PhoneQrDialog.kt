package app.orchard.tv.player

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 「手机输入」浮层：只放二维码 + 一句怎么用。
 *
 * 以前这张二维码卡跟搜索框、拼音键盘、空态插画平铺在同一屏上，四个东西抢眼；
 * 地址 `http://192.168.3.5:9991/s/<token>` 也直接铺在正文里，3 米外读不出来。
 * 现在二维码收进按需打开的浮层，页面上只留一个「手机输入」按钮。
 */
class PhoneQrDialog(context: Context) : Dialog(context, R.style.InputTheme) {

    init {
        val url = PhoneInput.url(context)

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(36), dp(28), dp(36), dp(28))
            background = context.getDrawable(R.drawable.panel_solid)
        }

        column.addView(TextView(context).apply {
            text = context.getString(R.string.phone_qr_title)
            setTextColor(context.getColor(R.color.label))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
        })

        column.addView(TextView(context).apply {
            text = context.getString(R.string.phone_qr_tip)
            setTextColor(context.getColor(R.color.label_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(18))
        })

        val qrBox = ImageView(context).apply {
            contentDescription = context.getString(R.string.phone_qr_desc)
            scaleType = ImageView.ScaleType.FIT_CENTER
            // 电视上要能隔着 2~3 米扫出来，260dp（1080p 下约 780px）比原来的 132dp 稳
            val side = dp(248)
            layoutParams = LinearLayout.LayoutParams(side, side)
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val bitmap = url?.let { QrCode.toBitmap(it, dp(248)) }
        if (bitmap != null) {
            qrBox.setImageBitmap(bitmap)
            column.addView(qrBox)
        }

        if (!url.isNullOrBlank()) {
            column.addView(TextView(context).apply {
                text = url
                setTextColor(context.getColor(R.color.label))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
                maxLines = 2
                setLineSpacing(dp(2).toFloat(), 1f)
                setBackgroundResource(R.drawable.field_bg)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                setTextIsSelectable(false)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(16) }
            })
        }

        column.addView(TextView(context).apply {
            text = context.getString(R.string.phone_qr_close)
            setTextColor(context.getColor(R.color.label_mute))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })

        setContentView(column)
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window?.setDimAmount(0.6f)
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(dp(480), ViewGroup.LayoutParams.WRAP_CONTENT)
        window?.setGravity(Gravity.CENTER)
    }

    private fun dp(v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()
}
