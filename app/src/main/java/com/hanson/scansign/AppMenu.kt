package com.hanson.scansign

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView

/**
 * The one ⋮ menu used everywhere in Docora: a white rounded card with dark text.
 * Every colour is set here directly, never taken from a theme, and the phone is told not to
 * darken it, so it can't turn black in dark mode, pure black mode or night reading.
 */
object AppMenu {

    /** [checked] = null for a plain action, true / false for an on-off one. [danger] = shown in red (deletes something). */
    class Item(val title: CharSequence, val icon: Int, val checked: Boolean? = null, val danger: Boolean = false, val run: () -> Unit)

    private val INK = Color.rgb(27, 30, 37)
    private val ICON = Color.rgb(74, 82, 99)
    private val DANGER = Color.rgb(198, 40, 40)
    private val ACCENT = Color.rgb(36, 87, 245)
    private val CARD = Color.WHITE

    fun show(anchor: View, items: List<Item>) {
        if (items.isEmpty() || !anchor.isAttachedToWindow) return
        val ctx = anchor.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Float) = (v * d).toInt()
        val margin = dp(12f)   // room for the shadow

        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6f), 0, dp(6f)) }
        val scroll = ScrollView(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = 16 * d; setColor(CARD); setStroke(dp(1f).coerceAtLeast(1), Color.argb(31, 27, 30, 37))
            }
            clipToOutline = true
            elevation = 8 * d
            isVerticalScrollBarEnabled = false
            addView(list, FrameLayout.LayoutParams(-1, -2))
        }
        val holder = FrameLayout(ctx).apply {
            clipToPadding = false
            clipChildren = false
            addView(scroll, FrameLayout.LayoutParams(-1, -1).apply { setMargins(margin, margin, margin, margin) })
            if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        }
        val popup = PopupWindow(holder)

        for (it in items) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48f)
                setPadding(dp(16f), 0, dp(18f), 0)
                isClickable = true
                isFocusable = true
                background = RippleDrawable(ColorStateList.valueOf(Color.argb(36, 27, 30, 37)), null, ColorDrawable(Color.WHITE))
                contentDescription = if (it.checked == null) it.title else "${it.title}, ${if (it.checked) "on" else "off"}"
                setOnClickListener { _ -> popup.dismiss(); it.run() }
            }
            row.addView(ImageView(ctx).apply {
                setImageResource(it.icon)
                imageTintList = ColorStateList.valueOf(if (it.danger) DANGER else ICON)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(21f), dp(21f)).apply { marginEnd = dp(14f) })
            row.addView(TextView(ctx).apply {
                text = it.title
                textSize = 16f
                setTextColor(if (it.danger) DANGER else INK)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (it.checked != null) row.addView(ImageView(ctx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 5 * d
                    if (it.checked) setColor(ACCENT) else { setColor(CARD); setStroke(dp(2f), Color.rgb(74, 82, 99)) }
                }
                if (it.checked) {
                    setImageResource(R.drawable.ic_check)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                }
                setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            }, LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { marginStart = dp(20f) })
            list.addView(row, LinearLayout.LayoutParams(-1, -2))
        }

        // as wide as the longest title (weighted titles measure as 0, so ask the text itself)
        var widest = 0
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i) as LinearLayout
            val tv = row.getChildAt(1) as TextView
            val extra = dp(35f) + if (row.childCount > 2) dp(40f) else 0
            widest = maxOf(widest, tv.paint.measureText(tv.text.toString()).toInt() + dp(40f) + extra)
        }
        val frame = android.graphics.Rect().also { anchor.getWindowVisibleDisplayFrame(it) }
        val w = widest.coerceIn(dp(180f), maxOf(dp(180f), frame.width() - dp(24f)).coerceAtMost(dp(340f)))
        list.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val h = list.measuredHeight.coerceAtMost((frame.height() * 0.85f).toInt())

        popup.width = w + 2 * margin
        popup.height = h + 2 * margin
        popup.isFocusable = true
        popup.isOutsideTouchable = true
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        try {
            popup.showAsDropDown(anchor, margin, -margin + dp(2f), Gravity.END)
        } catch (_: Throwable) {}   // the screen is closing
    }
}
