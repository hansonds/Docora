package com.hanson.scansign

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import androidx.core.content.ContextCompat

/**
 * Real frosted glass for the editor: the bars show a soft, blurred copy of the pages behind
 * them (Android has no built-in "blur what's behind" for ordinary views, so we keep a tiny
 * blurred snapshot of the page view and paint it inside each bar).
 */
object FastBlur {
    /** Blurs [b] in place (a few box-blur passes ≈ a smooth Gaussian blur). */
    fun blur(b: Bitmap, radius: Int, passes: Int = 3) {
        val w = b.width
        val h = b.height
        if (w < 2 || h < 2 || radius < 1) return
        val a = IntArray(w * h)
        val t = IntArray(w * h)
        b.getPixels(a, 0, w, 0, 0, w, h)
        repeat(passes) {
            boxH(a, t, w, h, radius)
            boxV(t, a, w, h, radius)
        }
        b.setPixels(a, 0, w, 0, 0, w, h)
    }

    private fun boxH(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (y in 0 until h) {
            val row = y * w
            var sa = 0; var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val p = src[row + i.coerceIn(0, w - 1)]
                sa += p ushr 24; sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255
            }
            for (x in 0 until w) {
                dst[row + x] = ((sa / div) shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val o = src[row + (x - r).coerceIn(0, w - 1)]
                val n = src[row + (x + r + 1).coerceIn(0, w - 1)]
                sa += (n ushr 24) - (o ushr 24)
                sr += ((n shr 16) and 255) - ((o shr 16) and 255)
                sg += ((n shr 8) and 255) - ((o shr 8) and 255)
                sb += (n and 255) - (o and 255)
            }
        }
    }

    private fun boxV(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (x in 0 until w) {
            var sa = 0; var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val p = src[i.coerceIn(0, h - 1) * w + x]
                sa += p ushr 24; sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255
            }
            for (y in 0 until h) {
                dst[y * w + x] = ((sa / div) shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val o = src[(y - r).coerceIn(0, h - 1) * w + x]
                val n = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
                sa += (n ushr 24) - (o ushr 24)
                sr += ((n shr 16) and 255) - ((o shr 16) and 255)
                sg += ((n shr 8) and 255) - ((o shr 8) and 255)
                sb += (n and 255) - (o and 255)
            }
        }
    }
}

/**
 * Links the glass bars to the page view: a bar redraws whenever the pages move, and also
 * whenever the bar itself moves (sliding in/out), so it always shows what's really behind it.
 */
class GlassBackdrop(val source: PdfDocView) {
    private val bars = ArrayList<GlassBarDrawable>()

    init {
        // every frame: any bar that moved since it last drew must redraw at its new spot
        source.viewTreeObserver.addOnPreDrawListener {
            for (b in bars) if (b.moved()) b.hostView.invalidate()
            true
        }
    }

    fun add(b: GlassBarDrawable) { if (b !in bars) bars.add(b) }

    /** Called as the page view draws: the bars redraw in the same frame. */
    fun requestUpdate() { for (b in bars) b.hostView.invalidate() }
}

/** Background of a frosted bar: blurred pages + a light frost, a bright glass rim and a top shine. */
class GlassBarDrawable(
    private val host: View,
    private val backdrop: GlassBackdrop?,
    private val radiusDp: Float,
    /** Only the blurred page (no rim or shine): the strip behind the phone's status bar. */
    private val strip: Boolean = false,
) : Drawable() {
    private val d = host.resources.displayMetrics.density
    private val rect = RectF()
    private val clip = Path()
    private val hl = IntArray(2)
    private val sl = IntArray(2)
    private val frost = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * d }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.8f * d; color = 0x52000000 }
    private val fallback = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB8E4E8EF.toInt() }
    /** Real glass makes colours behind it look a little richer, not washed out. */
    private val vivid = Paint().apply {
        colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply { setSaturation(1.35f) })
    }
    /** Thin bright highlight just inside the top edge — the "wet glass" glint. */
    private val glint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * d }

    val hostView: View get() = host
    /** Where the bar was (relative to the pages) the last time it drew. */
    private var lastDx = Int.MIN_VALUE
    private var lastDy = Int.MIN_VALUE

    init { backdrop?.add(this) }

    /** True if the bar has moved relative to the pages since it last drew. */
    fun moved(): Boolean {
        val bd = backdrop ?: return false
        // a bar without any size never draws: it must not keep asking for a new frame
        if (host.visibility != View.VISIBLE || host.alpha <= 0f || host.width == 0 || host.height == 0) return false
        host.getLocationInWindow(hl)
        bd.source.getLocationInWindow(sl)
        return sl[0] - hl[0] != lastDx || sl[1] - hl[1] != lastDy
    }

    override fun onBoundsChange(b: Rect) {
        super.onBoundsChange(b)
        val top = b.top.toFloat(); val bot = b.bottom.toFloat(); val h = b.height().toFloat()
        // light frosting: enough to read dark icons, still clearly see-through
        frost.shader = LinearGradient(0f, top, 0f, bot, 0x0AFFFFFF, 0x05F2F5FA, Shader.TileMode.CLAMP)
        shine.shader = LinearGradient(0f, top, 0f, top + h * 0.3f, 0x24FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        shade.shader = LinearGradient(0f, bot - h * 0.45f, 0f, bot, 0x00000000, 0x141A2030, Shader.TileMode.CLAMP)
        glint.shader = LinearGradient(0f, top, 0f, top + h * 0.28f, 0xCCFFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
        // glass edge: very bright on top, fading, catching a little light again at the bottom
        rim.shader = LinearGradient(0f, top, 0f, bot,
            intArrayOf(0xFAFFFFFF.toInt(), 0x47FFFFFF, 0x8CFFFFFF.toInt()), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val r = radiusDp * d
        rect.set(b)
        clip.reset()
        clip.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        val bd = backdrop
        if (bd != null && bd.source.width > 0) {
            // the pages behind this bar, blurred, at exactly where they are right now
            host.getLocationInWindow(hl)
            bd.source.getLocationInWindow(sl)
            lastDx = sl[0] - hl[0]
            lastDy = sl[1] - hl[1]
            canvas.saveLayer(rect, vivid)
            canvas.translate(lastDx.toFloat(), lastDy.toFloat())
            bd.source.drawBlurred(canvas)
            canvas.restore()
            canvas.drawRect(rect, frost)
        } else {
            canvas.drawRect(rect, fallback)
        }
        if (strip) { canvas.restore(); return }
        canvas.drawRect(rect, shade)
        canvas.drawRect(rect, shine)
        canvas.restore()
        val hw = rim.strokeWidth / 2
        rect.set(b.left + hw, b.top + hw, b.right - hw, b.bottom - hw)
        canvas.drawRoundRect(rect, r - hw, r - hw, rim)
        val gi = 2.6f * d
        rect.set(b.left + gi, b.top + gi, b.right - gi, b.bottom - gi)
        canvas.drawRoundRect(rect, r - gi, r - gi, glint)
        val ew = edge.strokeWidth / 2
        rect.set(b.left + ew, b.top + ew, b.right - ew, b.bottom - ew)
        canvas.drawRoundRect(rect, r, r, edge)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * A raised 3D glass tile for one icon: clear glass body, glossy top, darker lower lip and a
 * soft shadow. Turns accent-coloured glass for the active tool and brightens when pressed.
 */
class GlassTileDrawable(ctx: Context, private val radiusDp: Float = 14f, private val stateful: Boolean = true) : Drawable() {
    private val d = ctx.resources.displayMetrics.density
    /** The strong version of the accent, in dark mode too, so the white icon on it stays readable. */
    private val accent = ContextCompat.getColor(ctx, Themes.accent(ctx).hero1)
    private val rect = RectF()
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val drop = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x3D1A2030 }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.3f * d }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.8f * d; color = 0x47000000 }
    private var selected = false
    private var pressed = false

    override fun isStateful() = stateful

    override fun onStateChange(state: IntArray): Boolean {
        val s = state.contains(android.R.attr.state_selected)
        val p = state.contains(android.R.attr.state_pressed)
        if (s == selected && p == pressed) return false
        selected = s; pressed = p
        updateShaders(bounds)
        invalidateSelf()
        return true
    }

    override fun onBoundsChange(b: Rect) {
        super.onBoundsChange(b)
        updateShaders(b)
    }

    private fun lighten(c: Int, f: Float) = Color.argb(Color.alpha(c),
        (Color.red(c) + (255 - Color.red(c)) * f).toInt(), (Color.green(c) + (255 - Color.green(c)) * f).toInt(),
        (Color.blue(c) + (255 - Color.blue(c)) * f).toInt())

    private fun updateShaders(b: Rect) {
        if (b.isEmpty) return
        val top = b.top.toFloat()
        val bot = b.bottom - 2.5f * d
        val h = bot - top
        body.shader = when {
            selected -> LinearGradient(0f, top, 0f, bot, lighten(accent, 0.35f), accent, Shader.TileMode.CLAMP)
            pressed -> LinearGradient(0f, top, 0f, bot, 0xFFE9EDF3.toInt(), 0xFFC9D0DB.toInt(), Shader.TileMode.CLAMP)
            // solid white 3D tile (not see-through), so the page never shows behind an icon
            else -> LinearGradient(0f, top, 0f, bot, 0xFFFFFFFF.toInt(), 0xFFDCE1E9.toInt(), Shader.TileMode.CLAMP)
        }
        shine.shader = LinearGradient(0f, top, 0f, top + h * 0.5f, if (selected) 0x80FFFFFF.toInt() else 0xE6FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
        shade.shader = LinearGradient(0f, bot - h * 0.5f, 0f, bot, 0x00000000, if (selected) 0x33000000 else 0x2E202838, Shader.TileMode.CLAMP)
        rim.shader = LinearGradient(0f, top, 0f, bot,
            intArrayOf(0xFFFFFFFF.toInt(), 0x40FFFFFF, 0x99FFFFFF.toInt()), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val r = radiusDp * d
        val lip = 2.5f * d
        // soft shadow / lower lip under the tile = it sits above the glass
        rect.set(b.left + 1.5f * d, b.top + lip, b.right - 1.5f * d, b.bottom.toFloat())
        canvas.drawRoundRect(rect, r, r, drop)
        rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom - lip)
        canvas.drawRoundRect(rect, r, r, body)
        canvas.drawRoundRect(rect, r, r, shade)
        // glossy highlight across the top half
        val inset = 2.2f * d
        val shineRect = RectF(rect.left + inset, rect.top + 1.5f * d, rect.right - inset, rect.top + rect.height() * 0.52f)
        canvas.drawRoundRect(shineRect, r - inset, r - inset, shine)
        val hw = rim.strokeWidth / 2
        val rimRect = RectF(rect.left + hw, rect.top + hw, rect.right - hw, rect.bottom - hw)
        canvas.drawRoundRect(rimRect, r - hw, r - hw, rim)
        canvas.drawRoundRect(rect, r, r, edge)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

object GlassIcons {
    /** A toolbar icon sitting on its own small 3D glass tile, in the dark ink of the other icons. */
    fun tiled(ctx: Context, iconRes: Int): Drawable? {
        val icon = ContextCompat.getDrawable(ctx, iconRes)?.mutate() ?: return null
        icon.setTint(ContextCompat.getColor(ctx, R.color.frost_ink))
        val d = ctx.resources.displayMetrics.density
        val size = (32 * d).toInt()
        val tile = object : Drawable() {
            val inner = GlassTileDrawable(ctx, 11f, stateful = false)
            override fun draw(canvas: Canvas) { inner.bounds = bounds; inner.draw(canvas) }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(cf: ColorFilter?) {}
            @Deprecated("Deprecated in Java")
            override fun getOpacity() = PixelFormat.TRANSLUCENT
            override fun getIntrinsicWidth() = size
            override fun getIntrinsicHeight() = size
        }
        val iconSize = (17 * d).toInt()
        return LayerDrawable(arrayOf(tile, icon)).apply {
            setLayerSize(1, iconSize, iconSize)
            setLayerGravity(1, android.view.Gravity.CENTER)
            setLayerInsetBottom(1, (2 * d).toInt())   // centred on the tile's face, above its lip
        }
    }
}
