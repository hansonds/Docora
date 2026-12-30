package com.hanson.scansign

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.core.content.ContextCompat
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Continuous-scroll PDF viewer and editor.
 * - Pinch / double-tap zoom with sharp re-rendering of the visible area
 * - Renders only visible pages, so very long documents (1000+ pages) stay smooth
 * - Fast-scroll handle on the right edge
 * - Shows and edits signatures, text boxes and form fields
 */
class PdfDocView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onPageChanged(page: Int)
        fun onItemTapped(item: EditItem)
        fun onFieldTapped(widget: FormWidget)
        fun onItemsChanged()
        /** An item was removed with its delete handle ([index] = where it was in the list). */
        fun onItemDeleted(item: EditItem, index: Int) = onItemsChanged()
        fun onSelectionChanged(item: EditItem?)
        /** Scroll or zoom changed (used to keep the in-place field editor attached). */
        fun onViewportChanged() {}
        /** Any tap on the document (before it is handled). */
        fun onAnyTap() {}
        /** A tap that landed on nothing (no item, field or selection): used to show / hide the bars. */
        fun onEmptyTap() {}
        /** A tap on a link of the PDF. */
        fun onLinkTapped(link: PdfLink) {}
        /** Return true to swallow a tap at (x, y) completely (e.g. a tap next to the typing box). */
        fun consumeTap(x: Float, y: Float): Boolean = false
        /** A pen stroke or shape was just drawn. */
        fun onItemAdded(item: EditItem) {}
        /** Long-press needs the words on [page] (call [setPageWords] when ready). */
        fun onNeedPageText(page: Int) {}
        /** Text selection changed; null = cleared. [anchor] is the selection's screen bounds. */
        fun onTextSelected(text: String?, anchor: RectF?) {}
        /** Edit PDF (beta): a tap on the page that didn't hit an item. Position in page fractions. */
        fun onPagePick(page: Int, fx: Float, fy: Float) {}
    }

    /** A recognised word: text and position as page fractions; [lineEnd] = last word of a line. */
    class Word(val text: String, val r: RectF, val lineEnd: Boolean)

    private val pageWords = HashMap<Int, List<Word>>()
    private var selPage = -1
    private var selA = -1
    private var selB = -1
    private var pendingSel: Pair<Int, PointF>? = null
    private val selFill = Paint().apply { color = Color.argb(70, 36, 87, 245) }
    private val selHandle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(36, 87, 245) }

    fun pageWords(page: Int): List<Word>? = pageWords[page]

    // ---- Edit PDF (beta) ----
    /** Taps that miss the user's items go to [Listener.onPagePick] (instead of form fields). */
    var pickMode = false
        set(v) { field = v; if (!v) { pickOutlines.clear(); pickFocus = null }; invalidate() }
    private val pickOutlines = HashMap<Int, Pair<List<RectF>, List<RectF>>>()
    /** The text / picture being edited right now. */
    var pickFocus: Pair<Int, RectF>? = null
        set(v) { field = v; invalidate() }
    private val outlineText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.argb(110, 36, 87, 245)
        strokeWidth = 1f * context.resources.displayMetrics.density
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(5f * context.resources.displayMetrics.density, 4f * context.resources.displayMetrics.density), 0f)
    }
    private val outlineImage = Paint(outlineText).apply { color = Color.argb(150, 255, 120, 0) }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.rgb(36, 87, 245); strokeWidth = 2.5f * context.resources.displayMetrics.density
    }
    private val focusFill = Paint().apply { color = Color.argb(30, 36, 87, 245) }

    /** Shows what can be edited on [page]: text lines (blue dashes) and pictures (orange dashes). */
    fun setPickOutlines(page: Int, text: List<RectF>, images: List<RectF>) {
        pickOutlines[page] = Pair(text, images)
        invalidate()
    }

    private fun drawPickOutlines(canvas: Canvas, page: Int, pr: RectF) {
        if (!pickMode) return
        fun s(r: RectF) = RectF(pr.left + r.left * pr.width(), pr.top + r.top * pr.height(), pr.left + r.right * pr.width(), pr.top + r.bottom * pr.height())
        pickOutlines[page]?.let { (text, images) ->
            for (r in images) canvas.drawRect(s(r), outlineImage)
            for (r in text) canvas.drawRoundRect(s(r), 2 * density, 2 * density, outlineText)
        }
        pickFocus?.let { (p, r) ->
            if (p == page) { val sr = s(r); sr.inset(-2 * density, -2 * density); canvas.drawRect(sr, focusFill); canvas.drawRect(sr, focusPaint) }
        }
    }

    // ---- find in document ----
    private var searchHits: Map<Int, List<SearchHit>> = emptyMap()
    private var currentHit: SearchHit? = null
    private val hitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(105, 255, 214, 0) }
    private val hitNowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(130, 255, 120, 0) }
    private val hitNowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.rgb(255, 110, 0); strokeWidth = 2f * context.resources.displayMetrics.density
    }

    /** Highlights search matches; [current] is drawn stronger. */
    fun setSearchHits(hits: List<SearchHit>, current: SearchHit?) {
        searchHits = hits.groupBy { it.page }
        currentHit = current
        invalidate()
    }

    /** Scrolls so [hit] is in the middle of the visible area (between the floating bars). */
    fun reveal(hit: SearchHit) {
        if (hit.page !in geoms.indices || pageTop.isEmpty()) return
        scroller.forceFinished(true)
        val pr = pageScreenRect(hit.page)
        val r = hit.rects.first()
        val cx = pr.left + r.centerX() * pr.width()
        val cy = pr.top + r.centerY() * pr.height()
        val midY = insetTop + (height - insetTop - insetBottom) / 2f
        scrollTo(scrollXf + (cx - width / 2f), scrollYf + (cy - midY))
    }

    private fun drawSearchHits(canvas: Canvas, page: Int, pr: RectF) {
        val hits = searchHits[page] ?: return
        val pad = 1.5f * density
        for (h in hits) {
            val now = h === currentHit
            for (r in h.rects) {
                val s = RectF(
                    pr.left + r.left * pr.width() - pad, pr.top + r.top * pr.height() - pad,
                    pr.left + r.right * pr.width() + pad, pr.top + r.bottom * pr.height() + pad
                )
                canvas.drawRoundRect(s, 3 * density, 3 * density, if (now) hitNowPaint else hitPaint)
                if (now) canvas.drawRoundRect(s, 3 * density, 3 * density, hitNowStroke)
            }
        }
    }

    fun setPageWords(page: Int, words: List<Word>) {
        pageWords[page] = words
        val p = pendingSel
        if (p != null && p.first == page) {
            pendingSel = null
            if (words.isEmpty()) listener?.onTextSelected("", null) else selectWordAt(page, p.second)
        }
    }

    fun clearTextSelection() {
        if (selPage < 0 && pendingSel == null) return
        selPage = -1; selA = -1; selB = -1; pendingSel = null
        listener?.onTextSelected(null, null)
        invalidate()
    }

    /** Selects every word on the page that holds the current selection. */
    fun selectAllText() {
        val words = pageWords[selPage] ?: return
        if (words.isEmpty()) return
        selA = 0; selB = words.size - 1
        notifySelection()
        invalidate()
    }

    private fun startTextSelection(x: Float, y: Float) {
        val page = pageAt(x, y) ?: return
        val f = toFrac(page, x, y)
        select(null)
        if (pageWords.containsKey(page)) selectWordAt(page, f)
        else {
            pendingSel = Pair(page, f)
            listener?.onNeedPageText(page)
        }
    }

    private fun nearestWord(page: Int, f: PointF): Int {
        val words = pageWords[page] ?: return -1
        var best = -1
        var bestD = Float.MAX_VALUE
        val g = geoms[page]
        for ((i, w) in words.withIndex()) {
            // distance in points, vertical distance weighted more (stay on the line)
            val dx = when { f.x < w.r.left -> w.r.left - f.x; f.x > w.r.right -> f.x - w.r.right; else -> 0f } * g.dispW
            val dy = when { f.y < w.r.top -> w.r.top - f.y; f.y > w.r.bottom -> f.y - w.r.bottom; else -> 0f } * g.dispH
            val d = dx + dy * 3
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    private fun selectWordAt(page: Int, f: PointF) {
        val i = nearestWord(page, f)
        if (i < 0) { listener?.onTextSelected("", null); return }
        selPage = page; selA = i; selB = i
        notifySelection()
        invalidate()
    }

    private fun selRange(): IntRange? = if (selPage < 0 || selA < 0) null else minOf(selA, selB)..maxOf(selA, selB)

    private fun wordScreen(page: Int, w: Word): RectF {
        val pr = pageScreenRect(page)
        return RectF(pr.left + w.r.left * pr.width(), pr.top + w.r.top * pr.height(),
            pr.left + w.r.right * pr.width(), pr.top + w.r.bottom * pr.height())
    }

    private fun selectionHandles(): Pair<PointF, PointF>? {
        val range = selRange() ?: return null
        val words = pageWords[selPage] ?: return null
        val a = wordScreen(selPage, words[range.first]); val b = wordScreen(selPage, words[range.last])
        return Pair(PointF(a.left, a.bottom + 10 * density), PointF(b.right, b.bottom + 10 * density))
    }

    fun selectionScreenRect(): RectF? {
        val range = selRange() ?: return null
        val words = pageWords[selPage] ?: return null
        val r = RectF(wordScreen(selPage, words[range.first]))
        for (i in range) r.union(wordScreen(selPage, words[i]))
        return r
    }

    private fun selectedText(): String {
        val range = selRange() ?: return ""
        val words = pageWords[selPage] ?: return ""
        val sb = StringBuilder()
        for (i in range) {
            sb.append(words[i].text)
            if (i != range.last) sb.append(if (words[i].lineEnd) "\n" else " ")
        }
        return sb.toString()
    }

    private fun notifySelection() = listener?.onTextSelected(selectedText(), selectionScreenRect())

    private fun dragSelectionHandle(x: Float, y: Float) {
        if (selPage < 0) return
        val i = nearestWord(selPage, toFrac(selPage, x, y - 10 * density))
        if (i < 0) return
        if (mode == Mode.SEL_START) selA = i else selB = i
        invalidate()
    }

    private fun drawTextSelection(canvas: Canvas) {
        val range = selRange() ?: return
        val words = pageWords[selPage] ?: return
        for (i in range) canvas.drawRect(wordScreen(selPage, words[i]), selFill)
        val (a, b) = selectionHandles() ?: return
        for (p in listOf(a, b)) {
            canvas.drawLine(p.x, p.y - 10 * density, p.x, p.y, selHandle.apply { strokeWidth = 2 * density })
            canvas.drawCircle(p.x, p.y + 4 * density, 8 * density, selHandle)
        }
    }

    /** Current drawing tool. [None] = select / move / pan. */
    sealed class Tool {
        object None : Tool()
        class Pen(val color: Int, val widthPt: Float, val alpha: Float) : Tool()
        class Shape(val kind: ShapeKind, val color: Int, val widthPt: Float) : Tool()
    }

    var tool: Tool = Tool.None
        set(v) { field = v; if (v != Tool.None) select(null) }
    private var drawing: EditItem? = null

    var listener: Listener? = null

    // ---- document ----
    private var geoms: List<PageGeom> = emptyList()
    private var renderer: PageRenderer? = null
    private var widgetsByPage: Map<Int, List<FormWidget>> = emptyMap()
    private var items: MutableList<EditItem> = ArrayList()
    /** Clickable links of each page. */
    var links: Map<Int, List<PdfLink>> = emptyMap()
    var selected: EditItem? = null
        private set
    var showFields = true
        set(v) { field = v; invalidate() }
    /** Draw every field value ourselves (when the display copy couldn't bake them in). */
    var drawAllValues = false
        set(v) { field = v; invalidate() }
    /** Field currently being typed into: drawn without its old value underneath. */
    var editingField: FormField? = null
        set(v) { field = v; invalidate() }

    // ---- layout (document coordinates at zoom 1) ----
    private val density = resources.displayMetrics.density
    private val hMargin = 10 * density
    private val gap = 10 * density
    private val topPad = 10 * density
    private val bottomPad = 24 * density
    /** Space taken by the floating bars (screen px); pages scroll underneath them. */
    private var insetTop = 0f
    private var insetBottom = 72 * density
    private var contentW = 0f
    private var pageTop = FloatArray(0)
    private var pageH = FloatArray(0)
    private var totalH = 0f

    // ---- view state ----
    var zoom = 1f
        private set
    private var scrollXf = 0f
    /** Double: a long book zoomed far in is tens of millions of pixels tall, too much for Float. */
    private var scrollYf = 0.0
    private val minZoom = 1f
    /** 30 times the page width: far enough for the smallest print. Tiles keep it sharp all the way. */
    private val maxZoom = 30f
    private var currentPage = -1

    // ---- rendering ----
    private val maxBytes = (Runtime.getRuntime().maxMemory() / 5).toInt().coerceAtLeast(24 * 1024 * 1024)
    private val baseCache = object : LruCache<Int, Bitmap>(maxBytes) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val pending = HashSet<Int>()
    @Volatile private var wantFirst = 0
    @Volatile private var wantLast = 0

    // ---- sharp zoom: the page is cut into 512 px tiles rendered at fixed zoom steps, kept in a
    // cache and drawn over the (softer) whole-page picture. Tiles around the screen are rendered
    // ahead, so scrolling while zoomed stays sharp.
    private val tilePx = 512
    private val levels = floatArrayOf(1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 3.5f, 4f, 5f, 6f, 8f, 10.5f, 14f, 18f, 23f, 30f)   // at most 16 (see tileKey)
    private val tileCache = object : LruCache<Long, Bitmap>((maxBytes * 3 / 4).coerceAtLeast(32 * 1024 * 1024)) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    private val tilePending = HashSet<Long>()
    /** Tiles wanted right now (read on the render thread to skip stale ones). */
    @Volatile private var tileWanted: Set<Long> = emptySet()
    @Volatile private var tileGen = 0
    private val handler = Handler(Looper.getMainLooper())
    private val tileRunnable = Runnable { requestTiles() }

    /** Zoom step used for tiles: the first step at or above the zoom (renders slightly sharper than needed). */
    private fun levelFor(z: Float): Int {
        for (k in levels.indices) if (levels[k] >= z * 0.97f) return k
        return levels.size - 1
    }

    private fun tileKey(page: Int, lvl: Int, tx: Int, ty: Int): Long =
        (page.toLong() shl 32) or (lvl.toLong() shl 28) or (tx.toLong() shl 14) or ty.toLong()

    /** Where a tile sits, measured from its page's corner, in document units (screen px at zoom 1). */
    private fun tileRect(page: Int, lvl: Int, tx: Int, ty: Int): RectF {
        val l = levels[lvl]
        val left = tx * tilePx / l
        val top = ty * tilePx / l
        return RectF(left, top, min(left + tilePx / l, contentW), min(top + tilePx / l, pageH[page]))
    }

    private fun clearTiles() {
        tileGen++
        tileWanted = emptySet()
        tilePending.clear()
        tileCache.evictAll()
    }

    private val sigCache = HashMap<String, Bitmap>()

    // ---- paints ----
    private val bgColor = ContextCompat.getColor(context, R.color.editor_bg)
    // night reading darkens the space around the pages too, so the bars' light text stays readable
    private val bgTop get() = if (nightMode) Color.rgb(30, 32, 38) else ContextCompat.getColor(context, R.color.editor_bg_top)
    private val bgBottom get() = if (nightMode) Color.rgb(18, 19, 23) else ContextCompat.getColor(context, R.color.editor_bg_bottom)
    private val bgPaint = Paint()
    private val pageShadow = Paint().apply { color = Color.argb(28, 0, 0, 0) }
    /** Soft floating shadow under each page (blurred shadows need Android 9+ with hardware drawing). */
    private val softShadow = android.os.Build.VERSION.SDK_INT >= 28
    private val pageGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(14 * resources.displayMetrics.density, 0f, 4 * resources.displayMetrics.density, Color.argb(60, 10, 20, 50))
    }
    private val pageFill = Paint().apply { color = Color.WHITE }
    private val placeholderText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(170, 176, 190); textAlign = Paint.Align.CENTER; textSize = 16 * density
    }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fieldFill = Paint().apply { color = Color.argb(38, 36, 87, 245) }
    private val fieldStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1f * density; color = Color.argb(150, 36, 87, 245)
    }
    private val fieldCover = Paint().apply { color = Color.WHITE }
    private val fieldText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 20, 60) }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        color = Color.rgb(10, 20, 60)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 20, 60) }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 36, 87, 245) }
    private val selBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.6f * density; color = Color.rgb(36, 87, 245)
        pathEffect = DashPathEffect(floatArrayOf(7 * density, 5 * density), 0f)
    }
    private val delPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(229, 72, 77) }
    private val resizePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(36, 87, 245) }
    private val handleIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = 2.2f * density; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = 2f * density; style = Paint.Style.STROKE
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 40, 46, 60) }
    private val thumbGrip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 1.5f * density }
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 36, 87, 245) }
    private val bubbleText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 15 * density; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val handleR = 12 * density

    // ---- gestures ----
    private enum class Mode { NONE, PAN, ITEM_MOVE, ITEM_RESIZE, ITEM_ROTATE, ITEM_DELETE, SCROLLBAR, DRAW, SEL_START, SEL_END }
    private var mode = Mode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    /** Small items (a ✓, a short date) still get a finger-sized area to grab: at least 48dp. */
    private val minTouch = 48 * density
    private val scroller = OverScroller(context)
    private var zoomAnimator: ValueAnimator? = null
    private var scrollbarVisibleUntil = 0L

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val sel = selected
            if ((mode == Mode.ITEM_MOVE || mode == Mode.ITEM_RESIZE) && sel != null) {
                scaleItem(sel, d.scaleFactor)
            } else {
                zoomAround(zoom * d.scaleFactor, d.focusX, d.focusY)
            }
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (mode != Mode.PAN || scaleDetector.isInProgress) return false
            scrollTo(scrollXf + dx, scrollYf + dy)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (mode != Mode.PAN) return false
            val fitsY = totalH * zoom < height
            if (fitsY && maxScrollX() <= 0f) return true
            scroller.fling(
                scrollXf.roundToInt(), scrollYf.roundToInt(), (-vx).roundToInt(), if (fitsY) 0 else (-vy).roundToInt(),
                0, maxScrollX().roundToInt(), scrollYf.roundToInt().coerceAtMost(0), maxScrollY().roundToInt()
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            // the tap that just deleted an item does nothing else
            if (android.os.SystemClock.uptimeMillis() < ignoreTapUntil) return true
            if (tool == Tool.None) handleTap(e.x, e.y)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (tool != Tool.None || mode != Mode.PAN) return
            // long-press on an item selects it; elsewhere it starts text selection
            if (items.asReversed().any { hits(it, e.x, e.y) }) return
            startTextSelection(e.x, e.y)
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (tool != Tool.None) return false
            animateZoom(if (zoom < 1.8f) 2.5f else 1f, e.x, e.y)
            return true
        }
    })

    // ======================= public API =======================

    /** Night reading: pages shown inverted (white text on dark). Saved PDFs are not affected. */
    var nightMode = false
        set(v) {
            field = v
            bmpPaint.colorFilter = if (v) android.graphics.ColorMatrixColorFilter(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            )) else null
            pageFill.color = if (v) Color.BLACK else Color.WHITE
            bgPaint.shader = null
            invalidate()
        }

    fun setDocument(geoms: List<PageGeom>, renderer: PageRenderer, widgets: List<FormWidget>, items: MutableList<EditItem>, samePages: Boolean = false) {
        pageWords.clear()
        selPage = -1; selA = -1; selB = -1; pendingSel = null
        this.geoms = geoms
        this.renderer = renderer
        this.widgetsByPage = widgets.groupBy { it.page }
        this.items = items
        stale.clear()
        if (samePages) stale.addAll(baseCache.snapshot().keys)   // shown until the new pictures are ready
        else { baseCache.evictAll(); blurCache.clear() }
        retries.clear()
        clearTiles()
        relayout()
        invalidate()
    }

    /** Pages whose picture is from before the document was read completely. */
    private val stale = HashSet<Int>()

    /** The real page sizes are known now: what's on screen stays where it is. */
    fun setSizes(geoms: List<PageGeom>) {
        if (geoms.size != this.geoms.size || pageTop.isEmpty()) { this.geoms = geoms; relayout(); invalidate(); return }
        val top = pageAtDocY(((scrollYf + insetTop) / zoom).toFloat())
        val into = ((scrollYf + insetTop) / zoom - pageTop[top]) / pageH[top]
        this.geoms = geoms
        clearTiles()
        relayout()
        scrollYf = (pageTop[top] + into * pageH[top]) * zoom - insetTop
        clampScroll()
        onViewportChanged()
    }

    val pageCount: Int get() = geoms.size

    /** The page being looked at is really on screen (not just its empty sheet). */
    val pictureShown: Boolean get() = baseCache.get(currentPage()) != null

    /** Same pages, now with exact page data and form fields (after a quick preview). */
    fun updateForm(geoms: List<PageGeom>, widgets: List<FormWidget>) {
        this.geoms = geoms
        this.widgetsByPage = widgets.groupBy { it.page }
        invalidate()
    }

    fun goToPage(index: Int) {
        if (geoms.isEmpty()) return
        val i = index.coerceIn(0, geoms.size - 1)
        scroller.forceFinished(true)
        scrollTo(scrollXf, (pageTop[i] - topPad).toDouble() * zoom - insetTop)
    }

    /**
     * Space covered by floating bars at the top and bottom (screen pixels). The first page starts
     * below the top bar and the last page can scroll above the bottom bar; what's on screen
     * doesn't jump when the bars show or hide.
     */
    fun setInsets(top: Float, bottom: Float) {
        if (top == insetTop && bottom == insetBottom) return
        val dTop = top - insetTop
        insetTop = top
        insetBottom = bottom
        relayout()
        scrollYf += dTop * zoom
        clampScroll()
        onViewportChanged()
        invalidate()
    }

    fun zoomIn() = animateZoom(min(maxZoom, zoom * 1.6f), width / 2f, height / 2f)
    fun zoomOut() = animateZoom(max(minZoom, zoom / 1.6f), width / 2f, height / 2f)

    /** Zooms out to [z] around [r] if it's further in (typing on the page needs a sensible text size). */
    fun limitZoom(z: Float, r: RectF?) {
        if (zoom <= z) return
        zoomAnimator?.cancel()
        zoomAround(z, r?.centerX()?.coerceIn(0f, width.toFloat()) ?: (width / 2f), r?.centerY()?.coerceIn(0f, height.toFloat()) ?: (height / 2f))
    }

    fun select(item: EditItem?) {
        selected = item
        listener?.onSelectionChanged(item)
        invalidate()
    }

    fun refresh() = invalidate()

    /** Page currently in the middle of the screen. */
    fun currentPage(): Int = max(0, currentPage)

    /** Centre of the visible part of [page], as fractions of that page. */
    fun visibleCenterOn(page: Int): PointF {
        val r = pageScreenRect(page)
        val cx = ((width / 2f).coerceIn(r.left, r.right) - r.left) / r.width()
        val visTop = max(r.top, 0f)
        val visBottom = min(r.bottom, height.toFloat())
        val cy = if (visBottom > visTop) (((visTop + visBottom) / 2f) - r.top) / r.height() else 0.5f
        return PointF(cx.coerceIn(0.1f, 0.9f), cy.coerceIn(0.1f, 0.9f))
    }

    /** Width of [page] on screen right now, in pixels. */
    fun pageScreenWidth(page: Int): Float = if (page in geoms.indices && pageTop.isNotEmpty()) pageScreenRect(page).width() else width.toFloat()

    fun pageSizePt(page: Int): PointF = geoms.getOrNull(page)?.let { PointF(it.dispW, it.dispH) } ?: PointF(595f, 842f)

    fun release() {
        handler.removeCallbacksAndMessages(null)
        baseCache.evictAll()
        blurCache.clear()
        clearTiles()
    }

    // ======================= layout =======================

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        bgPaint.shader = null
        if (w == oldw && oldw != 0) {
            // only the height changed (keyboard opened/closed): keep position, layout is width-based
            clampScroll()
            onViewportChanged()
            return
        }
        val keepPage = currentPage
        relayout()
        if (keepPage > 0) goToPage(keepPage)
        baseCache.evictAll()
        clearTiles()
    }

    /** Where a form field is on screen right now. */
    fun widgetScreenRect(w: FormWidget): RectF? {
        if (w.page !in geoms.indices || pageTop.isEmpty()) return null
        return widgetRect(w, pageScreenRect(w.page))
    }

    /** Scrolls so that [r] (screen coordinates) is fully visible with a margin. */
    fun ensureVisible(r: RectF) {
        val margin = 24 * density
        var dy = 0f
        if (r.bottom > height - insetBottom - margin) dy = r.bottom - (height - insetBottom - margin)
        if (r.top - dy < insetTop + margin) dy = r.top - insetTop - margin
        var dx = 0f
        if (r.right > width - margin) dx = r.right - (width - margin)
        if (r.left - dx < margin) dx = r.left - margin
        if (dx != 0f || dy != 0f) scrollTo(scrollXf + dx, scrollYf + dy)
    }

    private fun relayout() {
        if (width == 0 || geoms.isEmpty()) return
        contentW = width - 2 * hMargin
        pageTop = FloatArray(geoms.size)
        pageH = FloatArray(geoms.size)
        var y = topPad + insetTop
        for (i in geoms.indices) {
            val g = geoms[i]
            pageTop[i] = y
            pageH[i] = contentW * g.dispH / g.dispW
            y += pageH[i] + gap
        }
        totalH = y - gap + bottomPad + insetBottom
        clampScroll()
    }

    private fun maxScrollX() = max(0f, width * zoom - width)
    private fun maxScrollY(): Double = max(0.0, totalH.toDouble() * zoom - height)

    private fun clampScroll() {
        scrollXf = scrollXf.coerceIn(0f, maxScrollX())
        val content = totalH * zoom
        // everything fits (e.g. a single page): centre it vertically instead of sticking to the top
        scrollYf = if (content < height && geoms.isNotEmpty()) -(height - content) / 2.0
        else scrollYf.coerceIn(0.0, maxScrollY())
    }

    private fun scrollTo(x: Float, y: Double) {
        scrollXf = x
        scrollYf = y
        clampScroll()
        onViewportChanged()
    }

    private fun zoomAround(newZoom: Float, fx: Float, fy: Float) {
        val z = newZoom.coerceIn(minZoom, maxZoom)
        val docX = (fx + scrollXf) / zoom
        val docY = (fy + scrollYf) / zoom
        zoom = z
        scrollXf = docX * z - fx
        scrollYf = docY * z - fy
        clampScroll()
        onViewportChanged()
    }

    private fun animateZoom(target: Float, fx: Float, fy: Float) {
        zoomAnimator?.cancel()
        val start = zoom
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                zoomAround(start + (target - start) * t, fx, fy)
            }
            start()
        }
    }

    private fun onViewportChanged() {
        scrollbarVisibleUntil = System.currentTimeMillis() + 1500
        // while scrolling: ask for tiles straight away (cached ones are reused); while pinching: wait a moment
        handler.removeCallbacks(tileRunnable)
        if (scaleDetector.isInProgress || zoomAnimator?.isRunning == true) handler.postDelayed(tileRunnable, 120) else handler.post(tileRunnable)
        invalidate()
        listener?.onViewportChanged()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollXf = scroller.currX.toFloat()
            scrollYf = scroller.currY.toDouble()
            clampScroll()
            onViewportChanged()
            postInvalidateOnAnimation()
        }
    }

    private fun pageScreenRect(i: Int): RectF {
        val left = hMargin * zoom - scrollXf
        val top = (pageTop[i].toDouble() * zoom - scrollYf).toFloat()
        return RectF(left, top, left + contentW * zoom, top + pageH[i] * zoom)
    }

    private fun pxPerPt(i: Int): Float = contentW * zoom / geoms[i].dispW

    /** First page whose bottom is below doc-y. */
    private fun pageAtDocY(docY: Float): Int {
        var lo = 0
        var hi = geoms.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (pageTop[mid] + pageH[mid] < docY) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun visibleRange(): IntRange {
        if (geoms.isEmpty() || pageTop.isEmpty()) return IntRange.EMPTY
        val first = pageAtDocY((scrollYf / zoom).toFloat())
        var last = first
        val bottomDoc = (scrollYf + height) / zoom
        while (last + 1 < geoms.size && pageTop[last + 1] <= bottomDoc) last++
        return first..last
    }

    // ======================= drawing =======================

    /** True while the frosted bars take a blurred copy of this view (see [GlassBackdrop]). */
    var snapshotting = false
    /** Told each time this view draws, so the frosted bars can refresh what shows through them. */
    var onDrawn: (() -> Unit)? = null

    override fun onDraw(canvas: Canvas) {
        drawContent(canvas)
        // in the same frame, so the glass bars never lag behind the scroll
        if (!snapshotting) onDrawn?.invoke()
    }

    /** Each page blurred once (paired with the page image it came from), for the glass bars. */
    private val blurCache = HashMap<Int, Pair<Bitmap, Bitmap>>()

    private fun blurredPage(i: Int): Bitmap? {
        val base = baseCache.get(i) ?: return null
        blurCache[i]?.let { if (it.first === base && !it.second.isRecycled) return it.second }
        // shrink in halves (keeps it smooth, no flicker), then blur
        var b = base
        while (b.width > 280) {
            val n = Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true)
            if (b !== base) b.recycle()
            b = n
        }
        if (b === base || !b.isMutable || b.config != Bitmap.Config.ARGB_8888) {
            val c = b.copy(Bitmap.Config.ARGB_8888, true)
            if (b !== base) b.recycle()
            b = c ?: return null
        }
        FastBlur.blur(b, 3, passes = 2)
        blurCache[i] = base to b
        // keep only pages near this one
        if (blurCache.size > 10) {
            for (k in blurCache.keys.filter { kotlin.math.abs(it - i) > 4 }) blurCache.remove(k)
        }
        return b
    }

    /**
     * Paints a soft, blurred version of what's on screen, for the frosted bars. Each page is
     * blurred once and simply moved with the scroll, so the glass never lags or shimmers.
     * [canvas] must already be lined up with this view.
     */
    fun drawBlurred(canvas: Canvas) {
        if (bgPaint.shader != null) canvas.drawPaint(bgPaint) else canvas.drawColor(bgColor)
        if (geoms.isEmpty() || pageTop.isEmpty()) return
        val range = visibleRange()
        if (range.isEmpty()) return
        for (i in range) {
            val r = pageScreenRect(i)
            canvas.drawRect(r, pageFill)
            blurredPage(i)?.let { canvas.drawBitmap(it, null, r, bmpPaint) }
        }
    }

    /**
     * How light (0 = black … 1 = white, as the eye sees it) the glass is over an area of this view:
     * the blurred pages and the space around them, averaged. For choosing dark or light text on it.
     */
    fun lightnessBehind(area: RectF): Float {
        fun lum(c: Int): Float {
            fun ch(v: Int): Float { val s = v / 255f; return if (s <= 0.04045f) s / 12.92f else Math.pow(((s + 0.055) / 1.055), 2.4).toFloat() }
            // square root: close to how light it looks, so a few white letters don't outweigh a dark area
            return kotlin.math.sqrt(0.2126f * ch(Color.red(c)) + 0.7152f * ch(Color.green(c)) + 0.0722f * ch(Color.blue(c)))
        }
        val around = lum(if (area.centerY() < height / 2f) bgTop else bgBottom)
        if (geoms.isEmpty() || pageTop.isEmpty() || area.isEmpty) return around
        val pages = visibleRange().map { it to pageScreenRect(it) }
        val cols = 8; val rows = 3
        var sum = 0f
        for (iy in 0 until rows) for (ix in 0 until cols) {
            val x = area.left + area.width() * (ix + 0.5f) / cols
            val y = area.top + area.height() * (iy + 0.5f) / rows
            val hit = pages.firstOrNull { it.second.contains(x, y) }
            sum += if (hit == null) around else {
                val b = blurredPage(hit.first)
                var c = Color.WHITE
                if (b != null) c = b.getPixel(
                    ((x - hit.second.left) / hit.second.width() * b.width).toInt().coerceIn(0, b.width - 1),
                    ((y - hit.second.top) / hit.second.height() * b.height).toInt().coerceIn(0, b.height - 1))
                lum(if (nightMode) Color.rgb(255 - Color.red(c), 255 - Color.green(c), 255 - Color.blue(c)) else c)
            }
        }
        return sum / (cols * rows)
    }

    private fun drawContent(canvas: Canvas) {
        if (bgPaint.shader == null && height > 0) {
            bgPaint.shader = android.graphics.LinearGradient(0f, 0f, 0f, height.toFloat(), bgTop, bgBottom, android.graphics.Shader.TileMode.CLAMP)
        }
        if (bgPaint.shader != null) canvas.drawPaint(bgPaint) else canvas.drawColor(bgColor)
        if (geoms.isEmpty() || pageTop.isEmpty()) return
        val range = visibleRange()
        if (range.isEmpty()) return
        wantFirst = range.first - 1
        wantLast = range.last + 1

        for (i in range) {
            val r = pageScreenRect(i)
            if (softShadow) canvas.drawRect(r, pageGlow)
            else canvas.drawRect(r.left + 2 * density, r.top + 3 * density, r.right + 2 * density, r.bottom + 3 * density, pageShadow)
            canvas.drawRect(r, pageFill)
            val base = baseCache.get(i)
            if (base != null) {
                canvas.drawBitmap(base, null, r, bmpPaint)
                if (i in stale) requestBase(i)
            } else {
                canvas.drawText("Page ${i + 1}", r.centerX(), r.centerY(), placeholderText)
                requestBase(i)
            }
            if (zoom >= 1.15f) drawTiles(canvas, i, r)
            drawPickOutlines(canvas, i, r)
            drawWidgets(canvas, i, r)
            drawItems(canvas, i, r)
            drawSearchHits(canvas, i, r)
        }
        // prefetch neighbours
        if (range.last + 1 < geoms.size) requestBase(range.last + 1)
        if (range.first - 1 >= 0) requestBase(range.first - 1)

        drawSelection(canvas)
        drawTextSelection(canvas)
        drawScrollbar(canvas)

        if (snapshotting) return
        val center = pageAtDocY(((scrollYf + height / 2f) / zoom).toFloat())
        if (center != currentPage) {
            currentPage = center
            listener?.onPageChanged(center)
        }
    }

    private val retries = HashMap<Int, Int>()

    private fun requestBase(i: Int) {
        val r = renderer ?: return
        if ((baseCache.get(i) != null && i !in stale) || !pending.add(i)) return
        val w = contentW.roundToInt().coerceIn(200, 1600)
        r.renderPage(i, w, stillWanted = { i in wantFirst..wantLast }) { bmp ->
            pending.remove(i)
            if (renderer !== r) invalidate()   // from before the document changed: ask again
            else if (bmp != null) {
                stale.remove(i)
                baseCache.put(i, bmp)
                invalidate()
            } else if (i in visibleRange() && (retries[i] ?: 0) < 3) {
                // skipped because it was off screen for a moment: it's here again, so draw it
                retries[i] = (retries[i] ?: 0) + 1
                invalidate()
            }
        }
    }

    /** Tile index range of a page that covers [view] (screen px), at zoom step [lvl]. */
    private fun tileSpan(page: Int, lvl: Int, view: RectF): IntArray? {
        val pr = pageScreenRect(page)
        val vis = RectF(pr)
        if (!vis.intersect(view)) return null
        val px = levels[lvl] / zoom          // tile-bitmap px per screen px
        val maxTx = ((contentW * levels[lvl]) / tilePx).toInt()
        val maxTy = ((pageH[page] * levels[lvl]) / tilePx).toInt()
        return intArrayOf(
            ((vis.left - pr.left) * px / tilePx).toInt().coerceIn(0, maxTx),
            ((vis.top - pr.top) * px / tilePx).toInt().coerceIn(0, maxTy),
            ((vis.right - pr.left) * px / tilePx).toInt().coerceIn(0, maxTx),
            ((vis.bottom - pr.top) * px / tilePx).toInt().coerceIn(0, maxTy)
        )
    }

    /** Draws the sharp tiles of a page: this zoom step first, falling back to tiles of other steps. */
    private fun drawTiles(canvas: Canvas, page: Int, pr: RectF) {
        val view = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val want = levelFor(zoom)
        // nearby steps that may still be cached (e.g. just after zooming), drawn under the right one
        val order = (levels.indices).sortedBy { k -> if (k == want) 100 else -abs(k - want) }
        for (lvl in order) {
            // much finer steps would mean thousands of tiny tiles: not worth looking up
            if (levels[lvl] > zoom * 4f) continue
            val s = tileSpan(page, lvl, view) ?: return
            for (ty in s[1]..s[3]) for (tx in s[0]..s[2]) {
                val b = tileCache.get(tileKey(page, lvl, tx, ty)) ?: continue
                val d = tileRect(page, lvl, tx, ty)
                val dst = RectF(pr.left + d.left * zoom, pr.top + d.top * zoom, pr.left + d.right * zoom, pr.top + d.bottom * zoom)
                val src = Rect(0, 0, ((d.width()) * levels[lvl]).roundToInt().coerceIn(1, b.width), ((d.height()) * levels[lvl]).roundToInt().coerceIn(1, b.height))
                canvas.drawBitmap(b, src, dst, bmpPaint)
            }
        }
    }

    private fun requestTiles() {
        val r = renderer ?: return
        if (zoom < 1.15f || width == 0 || pageTop.isEmpty()) {
            tileWanted = emptySet()
            return
        }
        val lvl = levelFor(zoom)
        val scale0 = levels[lvl]
        // the screen plus a margin of about one tile all round, so scrolling finds tiles ready
        val m = tilePx * zoom / scale0
        val view = RectF(-m, -m, width + m, height + m)
        val cx = width / 2f; val cy = height / 2f
        val need = ArrayList<Triple<Long, Float, IntArray>>()
        for (i in visibleRangeFor(view)) {
            val s = tileSpan(i, lvl, view) ?: continue
            val pr = pageScreenRect(i)
            for (ty in s[1]..s[3]) for (tx in s[0]..s[2]) {
                val key = tileKey(i, lvl, tx, ty)
                val d = tileRect(i, lvl, tx, ty)
                val dx = pr.left + d.centerX() * zoom - cx
                val dy = pr.top + d.centerY() * zoom - cy
                need.add(Triple(key, dx * dx + dy * dy, intArrayOf(i, tx, ty)))
            }
        }
        tileWanted = need.mapTo(HashSet()) { it.first }
        tilePending.retainAll(tileWanted)
        val gen = tileGen
        // nearest to the middle of the screen first
        for ((key, _, p) in need.sortedBy { it.second }) {
            if (tileCache.get(key) != null || !tilePending.add(key)) continue
            val page = p[0]; val tx = p[1]; val ty = p[2]
            val scale = contentW * scale0 / geoms[page].dispW    // bitmap px per PDF point
            val d = tileRect(page, lvl, tx, ty)
            val w = (d.width() * scale0).roundToInt().coerceAtLeast(1)
            val h = (d.height() * scale0).roundToInt().coerceAtLeast(1)
            r.renderRegion(page, scale, tx * tilePx, ty * tilePx, w, h, stillWanted = { gen == tileGen && key in tileWanted }) { bmp ->
                tilePending.remove(key)
                if (bmp != null && gen == tileGen) {
                    tileCache.put(key, bmp)
                    invalidate()
                }
            }
        }
    }

    /** Pages touching [view] (screen px, may reach beyond the screen). */
    private fun visibleRangeFor(view: RectF): IntRange {
        if (geoms.isEmpty() || pageTop.isEmpty()) return IntRange.EMPTY
        val first = pageAtDocY(((scrollYf + view.top) / zoom).coerceAtLeast(0.0).toFloat())
        var last = first
        val bottomDoc = (scrollYf + view.bottom) / zoom
        while (last + 1 < geoms.size && pageTop[last + 1] <= bottomDoc) last++
        return first..last
    }

    private fun widgetRect(w: FormWidget, pr: RectF) = RectF(
        pr.left + w.rect.left * pr.width(), pr.top + w.rect.top * pr.height(),
        pr.left + w.rect.right * pr.width(), pr.top + w.rect.bottom * pr.height()
    )

    private fun drawWidgets(canvas: Canvas, page: Int, pr: RectF) {
        val list = widgetsByPage[page] ?: return
        for (w in list) {
            val f = w.field
            val r = widgetRect(w, pr)
            if (f === editingField) {
                canvas.drawRect(r, fieldCover)
            } else if (f.changed || (drawAllValues && f.value.isNotEmpty() && f.value != "Off")) {
                canvas.drawRect(r, fieldCover)
                when (f.type) {
                    FieldType.TEXT, FieldType.CHOICE -> {
                        val shown = if (f.type == FieldType.CHOICE) {
                            val idx = f.optionsExport.indexOf(f.value)
                            if (idx >= 0 && idx < f.optionsDisplay.size) f.optionsDisplay[idx] else f.value
                        } else f.value
                        fieldText.textSize = min(r.height() * 0.62f, 12f * pxPerPt(page))
                        canvas.save()
                        canvas.clipRect(r)
                        if (f.multiline) {
                            var y = r.top + fieldText.textSize
                            for (line in shown.split('\n')) {
                                canvas.drawText(line, r.left + 2 * density, y, fieldText)
                                y += fieldText.textSize * 1.15f
                            }
                        } else {
                            canvas.drawText(shown, r.left + 2 * density, r.centerY() + fieldText.textSize * 0.35f, fieldText)
                        }
                        canvas.restore()
                    }
                    FieldType.CHECKBOX -> if (f.value != "Off" && f.value.isNotEmpty()) drawCheck(canvas, r)
                    FieldType.RADIO -> if (f.value == w.onValue) {
                        canvas.drawCircle(r.centerX(), r.centerY(), min(r.width(), r.height()) * 0.28f, dotPaint)
                    }
                    FieldType.SIGNATURE -> {}
                }
            }
            if (showFields && !f.readOnly) {
                canvas.drawRect(r, fieldFill)
                canvas.drawRect(r, fieldStroke)
                if (f.type == FieldType.SIGNATURE) {
                    hintText.textSize = min(r.height() * 0.4f, 14 * density)
                    canvas.drawText("✎ Sign here", r.left + 4 * density, r.centerY() + hintText.textSize * 0.35f, hintText)
                }
            }
        }
    }

    private fun drawCheck(canvas: Canvas, r: RectF) {
        val s = min(r.width(), r.height())
        checkPaint.strokeWidth = max(1.5f, s * 0.12f)
        val cx = r.centerX()
        val cy = r.centerY()
        canvas.drawLine(cx - s * 0.3f, cy, cx - s * 0.08f, cy + s * 0.24f, checkPaint)
        canvas.drawLine(cx - s * 0.08f, cy + s * 0.24f, cx + s * 0.32f, cy - s * 0.26f, checkPaint)
    }

    private fun itemRect(item: EditItem): RectF? {
        if (item.page !in geoms.indices) return null
        val pr = pageScreenRect(item.page)
        val g = geoms[item.page]
        val f = ItemRender.bounds(item, g.dispW, g.dispH)
        return RectF(pr.left + f.left * pr.width(), pr.top + f.top * pr.height(),
            pr.left + f.right * pr.width(), pr.top + f.bottom * pr.height())
    }

    /** Replaced text being typed over on the page: only its cover is drawn (the typing box shows the words). */
    var typingItem: ReplacedText? = null
        set(v) { field = v; invalidate() }
    private val coverPaint = Paint()

    /** Added text, signatures and drawings; in night reading they're inverted together with the page. */
    private fun drawItems(canvas: Canvas, page: Int, pr: RectF) {
        if (!nightMode || items.none { it.page == page }) { drawItemsPlain(canvas, page, pr); return }
        val area = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val layer = canvas.saveLayer(area, bmpPaint)
        drawItemsPlain(canvas, page, pr)
        canvas.restoreToCount(layer)
        // words being typed right now show in their real colours, on their real background
        val typed = typingItem?.takeIf { it.page == page } ?: return
        coverPaint.color = typed.coverColor
        val c = typed.cover
        canvas.drawRect(pr.left + c.left * pr.width(), pr.top + c.top * pr.height(),
            pr.left + c.right * pr.width(), pr.top + c.bottom * pr.height(), coverPaint)
    }

    private fun drawItemsPlain(canvas: Canvas, page: Int, pr: RectF) {
        val s = pxPerPt(page)
        for (item in items) {
            if (item.page != page) continue
            if (item === typingItem) {
                val c = (item as ReplacedText).cover
                coverPaint.color = item.coverColor
                canvas.drawRect(pr.left + c.left * pr.width(), pr.top + c.top * pr.height(),
                    pr.left + c.right * pr.width(), pr.top + c.bottom * pr.height(), coverPaint)
                continue
            }
            ItemRender.draw(canvas, item, pr, s, { sigBitmap(it) }, item === selected)
        }
    }

    /** A page-fraction rectangle on screen right now. */
    fun fracToScreen(page: Int, r: RectF): RectF? {
        if (page !in geoms.indices || pageTop.isEmpty()) return null
        val pr = pageScreenRect(page)
        return RectF(pr.left + r.left * pr.width(), pr.top + r.top * pr.height(), pr.left + r.right * pr.width(), pr.top + r.bottom * pr.height())
    }

    /** Screen pixels per PDF point on [page] at the current zoom. */
    fun pxPerPtOn(page: Int): Float = if (page in geoms.indices && pageTop.isNotEmpty()) pxPerPt(page) else 1f

    /** Precise hit test: thin items (pen strokes, lines) only respond near the stroke. */
    private fun hits(item: EditItem, xIn: Float, yIn: Float, extra: Float = 0f): Boolean {
        val r = itemRect(item) ?: return false
        // undo the item's rotation so we can test against its unrotated box
        val local = rot(xIn, yIn, r.centerX(), r.centerY(), -item.rotationDeg)
        val x = local.x; val y = local.y
        val slop = 14 * density + extra
        val grow = atLeast(r, minTouch)
        grow.inset(-slop / 2, -slop / 2)
        if (!grow.contains(x, y)) return false
        val pr = pageScreenRect(item.page)
        fun sp(p: PointF) = PointF(pr.left + p.x * pr.width(), pr.top + p.y * pr.height())
        val touch = PointF(x, y)
        return when (item) {
            is InkItem -> {
                if (item.points.size < 2) true
                else (1 until item.points.size).any {
                    ItemRender.distToSegment(touch, sp(item.points[it - 1]), sp(item.points[it])) < slop
                }
            }
            is ShapeItem -> if (item.isLine) {
                ItemRender.distToSegment(touch, sp(PointF(item.fx, item.fy)), sp(PointF(item.fx + item.fw, item.fy + item.fh))) < slop
            } else true
            else -> true
        }
    }

    /** [r] grown around its centre to at least [min] wide and tall. */
    private fun atLeast(r: RectF, min: Float): RectF {
        val out = RectF(r)
        if (out.width() < min) { val c = out.centerX(); out.left = c - min / 2; out.right = c + min / 2 }
        if (out.height() < min) { val c = out.centerY(); out.top = c - min / 2; out.bottom = c + min / 2 }
        return out
    }

    /** Rotates screen point (x, y) around (cx, cy) by [deg] clockwise. */
    private fun rot(x: Float, y: Float, cx: Float, cy: Float, deg: Float): PointF {
        if (deg == 0f) return PointF(x, y)
        val a = Math.toRadians(deg.toDouble())
        val c = kotlin.math.cos(a).toFloat(); val sn = kotlin.math.sin(a).toFloat()
        val dx = x - cx; val dy = y - cy
        return PointF(cx + dx * c - dy * sn, cy + dx * sn + dy * c)
    }

    /** Positions of the selection handles (delete, resize, rotate) for the selected item. */
    private class Handles(val box: RectF, val deg: Float, val del: PointF, val resize: PointF, val rotate: PointF?, val stemFrom: PointF?)

    private fun handles(s: EditItem): Handles? {
        val r = atLeast(itemRect(s) ?: return null, minTouch)
        val pad = 3 * density
        val box = RectF(r.left - pad, r.top - pad, r.right + pad, r.bottom + pad)
        val deg = s.rotationDeg
        val cx = box.centerX(); val cy = box.centerY()
        val del = rot(box.right, box.top, cx, cy, deg)
        val res = rot(box.right, box.bottom, cx, cy, deg)
        val rotH = if (s.canRotate) rot(cx, box.top - 34 * density, cx, cy, deg) else null
        val stem = if (s.canRotate) rot(cx, box.top, cx, cy, deg) else null
        return Handles(box, deg, del, res, rotH, stem)
    }

    private fun drawSelection(canvas: Canvas) {
        val s = selected ?: return
        val h = handles(s) ?: return
        canvas.save()
        canvas.rotate(h.deg, h.box.centerX(), h.box.centerY())
        canvas.drawRect(h.box, selBorder)
        canvas.restore()
        val k = handleR * 0.38f
        // rotate handle with stem
        if (h.rotate != null && h.stemFrom != null) {
            canvas.drawLine(h.stemFrom.x, h.stemFrom.y, h.rotate.x, h.rotate.y, selBorder)
            canvas.drawCircle(h.rotate.x, h.rotate.y, handleR, resizePaint)
            canvas.drawCircle(h.rotate.x, h.rotate.y, handleR, handleRing)
            val arc = RectF(h.rotate.x - k * 1.3f, h.rotate.y - k * 1.3f, h.rotate.x + k * 1.3f, h.rotate.y + k * 1.3f)
            canvas.drawArc(arc, -60f, 270f, false, handleIcon)
        }
        // delete
        canvas.drawCircle(h.del.x, h.del.y, handleR, delPaint)
        canvas.drawCircle(h.del.x, h.del.y, handleR, handleRing)
        canvas.drawLine(h.del.x - k, h.del.y - k, h.del.x + k, h.del.y + k, handleIcon)
        canvas.drawLine(h.del.x - k, h.del.y + k, h.del.x + k, h.del.y - k, handleIcon)
        // resize
        canvas.drawCircle(h.resize.x, h.resize.y, handleR, resizePaint)
        canvas.drawCircle(h.resize.x, h.resize.y, handleR, handleRing)
        canvas.drawLine(h.resize.x - k, h.resize.y + k, h.resize.x + k, h.resize.y - k, handleIcon)
        if (mode == Mode.ITEM_ROTATE) {
            val label = "${s.rotationDeg.roundToInt()}°"
            canvas.drawText(label, h.box.centerX(), h.box.centerY() + bubbleText.textSize * 0.35f, bubbleText.apply { color = Color.rgb(36, 87, 245) })
            bubbleText.color = Color.WHITE
        }
    }

    private fun sigBitmap(item: SignatureItem): Bitmap? {
        val key = item.file.absolutePath
        sigCache[key]?.let { return it }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(key, o)
        var sample = 1
        while (max(o.outWidth, o.outHeight) / (sample * 2) >= 1200) sample *= 2
        val b = BitmapFactory.decodeFile(key, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        sigCache[key] = b
        return b
    }

    // ---- fast scroll handle ----
    private val thumbW = 6 * density
    private val thumbH = 52 * density
    private fun scrollbarEnabled() = maxScrollY() > height * 2.5f

    private fun thumbTop(): Float {
        val track = height - thumbH - 2 * topPad - insetTop - insetBottom
        val m = maxScrollY()
        return topPad + insetTop + if (m > 0) (scrollYf / m * track).toFloat() else 0f
    }

    private fun drawScrollbar(canvas: Canvas) {
        if (!scrollbarEnabled()) return
        val active = mode == Mode.SCROLLBAR
        if (!active && System.currentTimeMillis() > scrollbarVisibleUntil) {
            // keep a faint handle visible so people know it's there
            thumbPaint.alpha = 70
        } else {
            thumbPaint.alpha = 210
            postInvalidateDelayed(300)
        }
        val top = thumbTop()
        val right = width - 4 * density
        val w = if (active) thumbW * 4 else thumbW * 3
        canvas.drawRoundRect(RectF(right - w, top, right, top + thumbH), w / 2, w / 2, thumbPaint)
        val cx = right - w / 2
        for (k in -1..1) {
            val y = top + thumbH / 2 + k * 5 * density
            canvas.drawLine(cx - w * 0.22f, y, cx + w * 0.22f, y, thumbGrip)
        }
        if (active) {
            val label = "${currentPage() + 1} / ${geoms.size}"
            val bw = bubbleText.measureText(label) + 28 * density
            val bh = 38 * density
            val by = (top + thumbH / 2 - bh / 2).coerceIn(4 * density, max(4 * density, height - bh - 4 * density))
            val bx = right - w - 12 * density - bw
            canvas.drawRoundRect(RectF(bx, by, bx + bw, by + bh), bh / 2, bh / 2, bubblePaint)
            canvas.drawText(label, bx + bw / 2, by + bh / 2 + bubbleText.textSize * 0.35f, bubbleText)
        }
    }

    // ======================= touch =======================

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (geoms.isEmpty()) return false
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true)
            zoomAnimator?.cancel()
            lastX = e.x; lastY = e.y
            downX = e.x; downY = e.y
            itemTouched = false
            mode = pickMode(e.x, e.y)
            if (mode == Mode.PAN && tool != Tool.None && startDrawing(e.x, e.y)) mode = Mode.DRAW
            if (mode != Mode.PAN) parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && mode == Mode.DRAW) {
            // second finger: cancel the stroke and pan / zoom instead
            drawing?.let { items.remove(it) }
            drawing = null
            mode = Mode.PAN
            invalidate()
        }

        scaleDetector.onTouchEvent(e)
        gestureDetector.onTouchEvent(e)

        when (mode) {
            Mode.SCROLLBAR -> {
                if (e.actionMasked == MotionEvent.ACTION_MOVE) {
                    val track = height - thumbH - 2 * topPad - insetTop - insetBottom
                    val t = ((e.y - thumbH / 2 - topPad - insetTop) / track).coerceIn(0f, 1f)
                    scrollTo(scrollXf, t * maxScrollY())
                }
            }
            Mode.ITEM_MOVE, Mode.ITEM_RESIZE, Mode.ITEM_ROTATE -> {
                if (e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount == 1 && !scaleDetector.isInProgress) {
                    // a tap that wobbles a little is still a tap: it doesn't move the item
                    if (itemTouched || hypot(e.x - downX, e.y - downY) > touchSlop * 0.6f) dragSelected(e.x - lastX, e.y - lastY)
                } else if (e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount >= 2) {
                    twist(e)
                }
                if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) twistAngle = Float.NaN
            }
            // the delete handle only deletes on a clean tap; a finger that moves drags the item instead
            Mode.ITEM_DELETE -> if (e.actionMasked == MotionEvent.ACTION_MOVE && hypot(e.x - downX, e.y - downY) > touchSlop) {
                mode = Mode.ITEM_MOVE
                dragSelected(e.x - lastX, e.y - lastY)
            }
            Mode.SEL_START, Mode.SEL_END -> if (e.actionMasked == MotionEvent.ACTION_MOVE) dragSelectionHandle(e.x, e.y)
            Mode.DRAW -> if (e.actionMasked == MotionEvent.ACTION_MOVE) continueDrawing(e)
            Mode.PAN, Mode.NONE -> {}
        }
        lastX = e.x; lastY = e.y

        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (itemTouched && (mode == Mode.ITEM_MOVE || mode == Mode.ITEM_RESIZE || mode == Mode.ITEM_ROTATE)) listener?.onItemsChanged()
            if (mode == Mode.ITEM_DELETE && e.actionMasked == MotionEvent.ACTION_UP) deleteSelected()
            twistAngle = Float.NaN
            if (mode == Mode.SEL_START || mode == Mode.SEL_END) notifySelection()
            if (mode == Mode.DRAW) finishDrawing()
            if (mode == Mode.SCROLLBAR) scrollbarVisibleUntil = System.currentTimeMillis() + 1200
            mode = Mode.NONE
            invalidate()
        }
        return true
    }

    private fun pickMode(x: Float, y: Float): Mode {
        if (scrollbarEnabled() && x > width - 40 * density) {
            val t = thumbTop()
            if (y > t - 24 * density && y < t + thumbH + 24 * density) return Mode.SCROLLBAR
        }
        if (selPage >= 0) {
            val (ha, hb) = selectionHandles() ?: Pair(null, null)
            val hit = 26 * density
            if (ha != null && hypot(x - ha.x, y - ha.y) < hit) return Mode.SEL_START
            if (hb != null && hypot(x - hb.x, y - hb.y) < hit) return Mode.SEL_END
        }
        val s = selected
        if (s != null) {
            val h = handles(s)
            if (h != null) {
                // on the item itself a handle needs a touch on its dot; around it, the usual generous area
                val onItem = hits(s, x, y, extra = 10 * density)
                val hit = if (onItem) handleR * 1.1f else handleR * 1.9f
                if (hypot(x - h.del.x, y - h.del.y) < hit) return Mode.ITEM_DELETE
                if (h.rotate != null && hypot(x - h.rotate.x, y - h.rotate.y) < hit) return Mode.ITEM_ROTATE
                if (hypot(x - h.resize.x, y - h.resize.y) < hit) return Mode.ITEM_RESIZE
                if (onItem) return Mode.ITEM_MOVE
            }
        }
        return Mode.PAN
    }

    private var ignoreTapUntil = 0L
    /** The selected item really changed during this touch (so there is something to undo). */
    private var itemTouched = false

    private fun deleteSelected() {
        ignoreTapUntil = android.os.SystemClock.uptimeMillis() + 600
        val s = selected ?: return
        val index = items.indexOf(s)
        if (index < 0) return
        items.removeAt(index)
        select(null)
        listener?.onItemDeleted(s, index)
        invalidate()
    }

    private fun dragSelected(dx: Float, dy: Float) {
        val s = selected ?: return
        itemTouched = true
        val pr = pageScreenRect(s.page)
        when (mode) {
            Mode.ITEM_MOVE -> {
                val r = itemRect(s) ?: return
                // keep at least half of the item on the page
                val l = (r.left - pr.left) / pr.width(); val t = (r.top - pr.top) / pr.height()
                val fw = r.width() / pr.width(); val fh = r.height() / pr.height()
                val ddx = (dx / pr.width()).coerceIn(-fw * 0.5f - l, 1f - fw * 0.5f - l)
                val ddy = (dy / pr.height()).coerceIn(-fh * 0.5f - t, 1f - fh * 0.5f - t)
                ItemRender.moveBy(s, ddx, ddy)
            }
            Mode.ITEM_RESIZE -> {
                val r = itemRect(s) ?: return
                val cx = r.centerX(); val cy = r.centerY()
                val before = hypot(lastX - cx, lastY - cy)
                val after = hypot(lastX + dx - cx, lastY + dy - cy)
                if (before > 4 * density) scaleItem(s, (after / before).coerceIn(0.8f, 1.25f))
            }
            Mode.ITEM_ROTATE -> {
                val r = itemRect(s) ?: return
                val ang = Math.toDegrees(kotlin.math.atan2((lastY + dy - r.centerY()).toDouble(), (lastX + dx - r.centerX()).toDouble())).toFloat() + 90f
                s.rotationDeg = snap(ang)
            }
            else -> {}
        }
        invalidate()
    }

    private fun scaleItem(s: EditItem, factor: Float) {
        itemTouched = true
        // keep the centre in place so rotated items don't drift
        val before = itemRect(s)
        ItemRender.scaleBy(s, factor)
        val after = itemRect(s)
        if (before != null && after != null && (s is SignatureItem || s is TextItem)) {
            val pr = pageScreenRect(s.page)
            ItemRender.moveBy(s, (before.centerX() - after.centerX()) / pr.width(), (before.centerY() - after.centerY()) / pr.height())
        }
        invalidate()
    }

    /** Snaps to 0 / 90 / 180 / 270 when within 6 degrees. */
    private fun snap(deg: Float): Float {
        val n = ((deg % 360f) + 360f) % 360f
        for (t in floatArrayOf(0f, 90f, 180f, 270f, 360f)) if (kotlin.math.abs(n - t) < 6f) return t % 360f
        return n
    }

    // two-finger twist on a selected item
    private var twistAngle = Float.NaN

    private fun twist(e: MotionEvent) {
        val s = selected ?: return
        if (!s.canRotate || e.pointerCount < 2) { twistAngle = Float.NaN; return }
        val a = Math.toDegrees(kotlin.math.atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()
        if (!twistAngle.isNaN()) {
            var d = a - twistAngle
            if (d > 180) d -= 360
            if (d < -180) d += 360
            itemTouched = true
            s.rotationDeg = s.rotationDeg + d
            invalidate()
        }
        twistAngle = a
    }

    // ---- drawing tools ----

    private fun pageAt(x: Float, y: Float): Int? {
        for (i in visibleRange()) if (pageScreenRect(i).contains(x, y)) return i
        return null
    }

    private fun toFrac(page: Int, x: Float, y: Float): PointF {
        val pr = pageScreenRect(page)
        return PointF(((x - pr.left) / pr.width()).coerceIn(0f, 1f), ((y - pr.top) / pr.height()).coerceIn(0f, 1f))
    }

    private fun startDrawing(x: Float, y: Float): Boolean {
        val page = pageAt(x, y) ?: return false
        val p = toFrac(page, x, y)
        val item: EditItem = when (val t = tool) {
            is Tool.Pen -> InkItem(page, mutableListOf(p), t.color, t.widthPt, t.alpha)
            is Tool.Shape -> ShapeItem(page, t.kind, p.x, p.y, 0f, 0f, t.color, t.widthPt)
            Tool.None -> return false
        }
        drawing = item
        items.add(item)
        invalidate()
        return true
    }

    private fun continueDrawing(e: MotionEvent) {
        val d = drawing ?: return
        val p = toFrac(d.page, e.x, e.y)
        when (d) {
            is InkItem -> {
                val last = d.points.last()
                val pr = pageScreenRect(d.page)
                if (hypot((p.x - last.x) * pr.width(), (p.y - last.y) * pr.height()) > 1.5f * density) d.points.add(p)
            }
            is ShapeItem -> { d.fw = p.x - d.fx; d.fh = p.y - d.fy }
            else -> {}
        }
        invalidate()
    }

    private fun finishDrawing() {
        val d = drawing ?: return
        drawing = null
        if (d is ShapeItem && !d.isLine) {
            // normalise to a positive box
            if (d.fw < 0) { d.fx += d.fw; d.fw = -d.fw }
            if (d.fh < 0) { d.fy += d.fh; d.fh = -d.fh }
        }
        val pr = pageScreenRect(d.page)
        val tiny = when (d) {
            is ShapeItem -> hypot(d.fw * pr.width(), d.fh * pr.height()) < 8 * density
            else -> false
        }
        if (tiny) { items.remove(d); invalidate(); return }
        listener?.onItemAdded(d)
        invalidate()
    }

    /** Zooms in (if needed) so a field shown at [r] becomes at least [minHeightPx] tall. */
    fun zoomToFit(r: RectF, minHeightPx: Float) {
        if (r.height() >= minHeightPx) return
        val target = (zoom * minHeightPx / max(1f, r.height())).coerceAtMost(6f).coerceAtLeast(min(zoom, 6f))
        zoomAround(target, r.centerX(), r.centerY())
    }

    private fun handleTap(x: Float, y: Float) {
        if (listener?.consumeTap(x, y) == true) return
        listener?.onAnyTap()
        if (selPage >= 0 || pendingSel != null) { clearTextSelection(); return }
        // items first (topmost last in list)
        for (item in items.asReversed()) {
            if (hits(item, x, y)) {
                // in Edit PDF, text changed there opens for typing straight away
                if (item === selected || (pickMode && item is ReplacedText)) listener?.onItemTapped(item) else select(item)
                return
            }
        }
        if (selected != null) {
            select(null)
            return
        }
        if (pickMode) {
            for (i in visibleRange()) {
                val pr = pageScreenRect(i)
                if (pr.contains(x, y)) { listener?.onPagePick(i, (x - pr.left) / pr.width(), (y - pr.top) / pr.height()); return }
            }
            return
        }
        // form fields
        for (i in visibleRange()) {
            val pr = pageScreenRect(i)
            if (!pr.contains(x, y)) continue
            val list = widgetsByPage[i] ?: continue
            val hit = list.lastOrNull { w ->
                val r = widgetRect(w, pr)
                val slop = max(0f, 14 * density - min(r.width(), r.height())) / 2
                r.inset(-slop, -slop)
                r.contains(x, y) && !w.field.readOnly
            }
            if (hit != null) {
                listener?.onFieldTapped(hit)
                return
            }
        }
        linkAt(x, y)?.let { listener?.onLinkTapped(it); return }
        listener?.onEmptyTap()
    }

    /** The link under a finger at (x, y): the one touched exactly, else one within a few millimetres. */
    private fun linkAt(x: Float, y: Float): PdfLink? {
        for (i in visibleRange()) {
            val pr = pageScreenRect(i)
            if (!pr.contains(x, y)) continue
            val list = links[i] ?: continue
            var best: PdfLink? = null
            var bestD = 7 * density
            for (l in list) {
                val r = RectF(pr.left + l.rect.left * pr.width(), pr.top + l.rect.top * pr.height(),
                    pr.left + l.rect.right * pr.width(), pr.top + l.rect.bottom * pr.height())
                val d = hypot(max(0f, max(r.left - x, x - r.right)), max(0f, max(r.top - y, y - r.bottom)))
                if (d < bestD) { bestD = d; best = l }
            }
            return best
        }
        return null
    }
}
