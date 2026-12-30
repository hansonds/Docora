package com.hanson.scansign

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/** Makes a scanned page's image from its original photo, its remembered corners and a look. */
object PageRender {
    /**
     * The page cut out of its photo (no look applied yet). Uses the page's remembered corners;
     * if it has none yet they're found once here and remembered from then on.
     */
    fun base(p: ScanPage, maxSide: Int = 3200): Bitmap? {
        val bmp = ImageUtils.load(p.original, maxSide) ?: return null
        val n = p.quad ?: run {
            val found = if (p.original.absolutePath == p.page.absolutePath) null else Scanner.detect(bmp)
            val q = when {
                found != null -> CropCorners.toNorm(found, bmp.width, bmp.height)
                p.original.absolutePath == p.page.absolutePath -> CropCorners.full()
                else -> CropCorners.toNorm(Scanner.defaultQuad(bmp.width, bmp.height), bmp.width, bmp.height)
            }
            p.quad = q
            q
        }
        val out = Scanner.warp(bmp, CropCorners.fromNorm(n, bmp.width, bmp.height))
        if (out != bmp) bmp.recycle()
        return out
    }

    /**
     * Turns a page 90° clockwise — its photo too, so its remembered crop stays right.
     * Returns (original, page, corners) to put on the page, or null if it couldn't be turned.
     */
    fun rotate(ctx: Context, p: ScanPage): Triple<File, File, FloatArray?>? {
        fun turn(src: File): File? {
            val b = ImageUtils.load(src) ?: return null
            val r = ImageUtils.rotate(b, 90f)
            val f = Storage.newWorkFile(ctx, "jpg")
            ImageUtils.saveJpeg(r, f, 92)
            r.recycle()
            return f
        }
        val pg = turn(p.page) ?: return null
        val turnedQuad = p.quad?.let { CropCorners.rotate90(it) }
        if (p.original.absolutePath == p.page.absolutePath) return Triple(pg, pg, turnedQuad)
        val o = turn(p.original) ?: return Triple(p.original, pg, null)
        return Triple(o, pg, turnedQuad)
    }

    /** Applies [look] to [base] and saves it as a new page image. */
    fun save(ctx: Context, base: Bitmap, look: ScanFilter): File {
        val filtered = Scanner.applyFilter(base, look)
        val file = Storage.newWorkFile(ctx, "jpg")
        ImageUtils.saveJpeg(filtered, file, 92)
        if (filtered != base) filtered.recycle()
        return file
    }
}

/**
 * Full-screen preview of the pages scanned so far, all in one window: swipe left/right between
 * pages, tap a look below to change this page (then keep it on this page or apply it to every
 * page), or tap "Crop this page" to adjust its corners — without leaving this screen.
 */
class PagePreviewActivity : BaseActivity() {

    override val darkSystemBars = true

    companion object {
        const val EXTRA_INDEX = "index"
        fun intent(ctx: Context, index: Int) =
            Intent(ctx, PagePreviewActivity::class.java).putExtra(EXTRA_INDEX, index)
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var pager: ViewPager2
    private lateinit var cropView: QuadCropView
    private lateinit var progress: ProgressBar
    private lateinit var hint: TextView
    private lateinit var filterScroll: View
    private lateinit var filterGroup: LinearLayout
    private lateinit var applyRow: View
    private lateinit var actionRow: View
    private lateinit var btnApplyAll: MaterialButton
    private lateinit var cropTools: View
    private lateinit var btnLeft: MaterialButton
    private lateinit var btnRight: MaterialButton
    private lateinit var pagerAdapter: PreviewAdapter

    private val thumbCards = LinkedHashMap<ScanFilter, MaterialCardView>()
    private var highlighted: ScanFilter? = null
    private var thumbJob: Job? = null
    private var applyJob: Job? = null
    /** True while a look is being applied to every page. */
    private var applyingAll = false
    /** True while this page is being turned. */
    private var pageBusy = false

    /** Full-size cut-out (no look) of one page, kept so trying several looks stays quick. */
    private var cachedBase: Bitmap? = null
    private var cachedKey: String? = null

    // ---- crop mode (in this same window) ----
    private var inCrop = false
    private var cropBusy = false
    private var cropSource: Bitmap? = null
    private var cropTurns = 0

    /** Opened with no pages left to show (nothing to save either). */
    private var gone = false

    private val viewHint = "Swipe for other pages · tap a look to change this page"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android may have closed Docora in the background: bring the pages back first
        ScanSession.restore(this)
        if (ScanSession.pages.isEmpty()) { gone = true; finish(); return }
        setContentView(R.layout.activity_page_preview)
        toolbar = findViewById(R.id.toolbar)
        pager = findViewById(R.id.pager)
        cropView = findViewById(R.id.cropView)
        progress = findViewById(R.id.progress)
        hint = findViewById(R.id.hint)
        filterScroll = findViewById(R.id.filterScroll)
        filterGroup = findViewById(R.id.filterGroup)
        applyRow = findViewById(R.id.applyRow)
        actionRow = findViewById(R.id.actionRow)
        btnApplyAll = findViewById(R.id.btnApplyAll)
        cropTools = findViewById(R.id.cropTools)
        btnLeft = findViewById(R.id.btnLeft)
        btnRight = findViewById(R.id.btnRight)
        hint.text = viewHint

        toolbar.setNavigationOnClickListener { goBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        btnLeft.setOnClickListener { if (inCrop) exitCrop() }
        btnRight.setOnClickListener { if (inCrop) saveCrop() else if (!applyingAll && !pageBusy) finish() }
        findViewById<View>(R.id.btnCropPage).setOnClickListener { enterCrop() }
        findViewById<View>(R.id.btnRotatePage).setOnClickListener { rotatePage() }
        findViewById<View>(R.id.btnDeletePage).setOnClickListener { deletePage() }
        findViewById<View>(R.id.btnApplyThis).setOnClickListener {
            applyRow.visibility = View.GONE
            highlighted?.let { Ui.note(this, "${lookName(it)} kept on this page") }
        }
        btnApplyAll.setOnClickListener { highlighted?.let { applyToAll(it) } }
        findViewById<View>(R.id.btnAuto).setOnClickListener { cropAutoDetect() }
        findViewById<View>(R.id.btnFull).setOnClickListener {
            val b = cropSource ?: return@setOnClickListener
            cropView.setQuad(Scanner.fullQuad(b.width, b.height))
        }
        findViewById<View>(R.id.btnRotate).setOnClickListener { cropRotate() }

        pagerAdapter = PreviewAdapter()
        pager.adapter = pagerAdapter
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) = loadLookStripFor(position)
        })

        val start = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, max(0, ScanSession.pages.size - 1))
        pager.setCurrentItem(start, false)
        loadLookStripFor(start)
    }

    override fun onPause() {
        super.onPause()
        if (!gone) ScanSession.save(this)
    }

    private fun goBack() {
        when {
            inCrop -> exitCrop()
            applyingAll -> Ui.note(this, "Please wait — applying to all pages")
            pageBusy -> Ui.note(this, "Please wait a moment")
            else -> finish()
        }
    }

    /** Too little memory for a page: say so and let the user go on. */
    private val safe by lazy {
        Ui.guard(this) {
            progress.visibility = View.GONE
            pageBusy = false; cropBusy = false
            if (applyingAll) {
                applyingAll = false
                filterScroll.alpha = 1f; actionRow.alpha = 1f
                btnLeft.isEnabled = true; btnRight.isEnabled = true
                pager.isUserInputEnabled = true
                hint.text = viewHint
            }
        }
    }

    private fun lookName(f: ScanFilter) = if (f == ScanFilter.ORIGINAL) "As scanned" else f.label

    private fun updateTitle(pos: Int) {
        if (!inCrop) toolbar.title = "Page ${pos + 1} of ${ScanSession.pages.size}"
    }

    private fun keyFor(p: ScanPage) = p.original.absolutePath + "|" + CropCorners.encode(p.quad)

    /** Full-size cut-out of [p], from the cache when it's the same page and crop. */
    private suspend fun fullBase(p: ScanPage): Bitmap? = withContext(Dispatchers.Default) {
        val c = cachedBase
        if (c != null && !c.isRecycled && p.quad != null && cachedKey == keyFor(p)) return@withContext c
        val b = PageRender.base(p) ?: return@withContext null
        cachedBase = b
        cachedKey = keyFor(p)
        b
    }

    /** (Re)builds the look strip for the page at [pos]. */
    private fun loadLookStripFor(pos: Int) {
        updateTitle(pos)
        applyRow.visibility = View.GONE
        if (pos !in ScanSession.pages.indices) return
        thumbJob?.cancel()
        highlighted = null
        filterGroup.removeAllViews()
        thumbCards.clear()
        val page = ScanSession.pages[pos]
        thumbJob = lifecycleScope.launch(safe) {
            val thumbs = withContext(Dispatchers.Default) {
                // a small cut-out is plenty for the thumbnails
                val small = PageRender.base(page, 900) ?: return@withContext null
                val s = 220f / max(small.width, small.height)
                val src = if (s < 1f) Bitmap.createScaledBitmap(small, (small.width * s).roundToInt(), (small.height * s).roundToInt(), true) else small
                ScanFilter.values().associateWith { f -> try { Scanner.applyFilter(src, f) } catch (_: Throwable) { src } }
            }
            if (pos != pager.currentItem || thumbs == null) return@launch
            buildStrip(thumbs)
            highlight(page.look)
        }
    }

    private fun buildStrip(thumbs: Map<ScanFilter, Bitmap>) {
        val d = resources.displayMetrics.density
        val thumbW = (64 * d).toInt()
        val thumbH = (86 * d).toInt()
        for (f in ScanFilter.values()) {
            val card = MaterialCardView(this).apply {
                radius = 10 * d
                cardElevation = 0f
                setCardBackgroundColor(android.graphics.Color.rgb(28, 32, 42))
                isClickable = true
                setOnClickListener { applyLook(f) }
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding((4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (6 * d).toInt())
            }
            col.addView(ImageView(this).apply {
                setImageBitmap(thumbs[f])
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Ui.surfaceVariant(this@PagePreviewActivity))
                contentDescription = f.label
            }, LinearLayout.LayoutParams(thumbW, thumbH))
            col.addView(TextView(this).apply {
                text = f.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(0, (4 * d).toInt(), 0, 0)
            })
            card.addView(col)
            filterGroup.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = (10 * d).toInt() })
            thumbCards[f] = card
        }
    }

    private fun highlight(f: ScanFilter?) {
        highlighted = f
        val accent = IconTiles.lighten(ContextCompat.getColor(this, Themes.accent(this).primary), 0.35f)
        val outline = ContextCompat.getColor(this, R.color.md_outline)
        // this screen is dark in light mode too
        val faded = android.graphics.Color.rgb(205, 210, 220)
        for ((ff, card) in thumbCards) {
            val on = ff == f
            card.strokeWidth = (if (on) 2.5f else 1f).let { (it * resources.displayMetrics.density).toInt() }
            card.strokeColor = if (on) accent else outline
            val label = (card.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? TextView
            label?.setTextColor(if (on) accent else faded)
            label?.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    /** Puts [f] on the page shown (cut fresh from its photo, never look-on-look), then offers "all pages". */
    private fun applyLook(f: ScanFilter) {
        if (applyingAll || inCrop || pageBusy) return
        val pos = pager.currentItem
        if (pos !in ScanSession.pages.indices) return
        val page = ScanSession.pages[pos]
        highlight(f)
        applyJob?.cancel()
        progress.visibility = View.VISIBLE
        applyJob = lifecycleScope.launch(safe) {
            val out = withContext(Dispatchers.Default) {
                val base = fullBase(page) ?: return@withContext null
                PageRender.save(this@PagePreviewActivity, base, f)
            }
            progress.visibility = View.GONE
            if (out == null) { Ui.note(this@PagePreviewActivity, "Could not open this page's photo"); return@launch }
            page.page = out
            page.look = f
            val i = ScanSession.pages.indexOf(page)
            if (i >= 0) pagerAdapter.notifyItemChanged(i)
            if (ScanSession.pages.size > 1 && i == pager.currentItem) {
                btnApplyAll.text = "Apply to all (${ScanSession.pages.size})"
                applyRow.visibility = View.VISIBLE
            }
        }
    }

    /** Uses [f] on every page, each cut fresh from its own photo with its own crop. */
    private fun applyToAll(f: ScanFilter) {
        if (applyingAll) return
        applyingAll = true
        applyRow.visibility = View.GONE
        filterScroll.alpha = 0.4f
        actionRow.alpha = 0.4f
        btnLeft.isEnabled = false
        btnRight.isEnabled = false
        pager.isUserInputEnabled = false
        progress.visibility = View.VISIBLE
        val pages = ScanSession.pages.toList()
        lifecycleScope.launch(safe) {
            var done = 0
            for (p in pages) {
                done++
                hint.text = "Applying ${lookName(f)} · page $done of ${pages.size}…"
                if (p.look == f) continue
                val out = withContext(Dispatchers.Default) {
                    val base = PageRender.base(p) ?: return@withContext null
                    val file = PageRender.save(this@PagePreviewActivity, base, f)
                    base.recycle()
                    file
                } ?: continue
                p.page = out
                p.look = f
                val i = ScanSession.pages.indexOf(p)
                if (i >= 0) pagerAdapter.notifyItemChanged(i)
            }
            // new pages scanned into this document get the same look
            ScanSession.filter = f
            ScanSession.save(this@PagePreviewActivity)
            applyingAll = false
            filterScroll.alpha = 1f
            actionRow.alpha = 1f
            btnLeft.isEnabled = true
            btnRight.isEnabled = true
            pager.isUserInputEnabled = true
            progress.visibility = View.GONE
            hint.text = viewHint
            Ui.note(this@PagePreviewActivity, "${lookName(f)} applied to all ${pages.size} pages")
        }
    }

    // ---- this page only: turn / remove ----

    private fun rotatePage() {
        val pos = pager.currentItem
        if (pos !in ScanSession.pages.indices || pageBusy || applyingAll || inCrop) return
        val page = ScanSession.pages[pos]
        pageBusy = true
        applyRow.visibility = View.GONE
        progress.visibility = View.VISIBLE
        lifecycleScope.launch(safe) {
            val r = withContext(Dispatchers.Default) { PageRender.rotate(this@PagePreviewActivity, page) }
            progress.visibility = View.GONE
            pageBusy = false
            if (r == null) { Ui.note(this@PagePreviewActivity, "Could not turn this page"); return@launch }
            page.original = r.first
            page.page = r.second
            page.quad = r.third
            cachedKey = null
            val i = ScanSession.pages.indexOf(page)
            if (i >= 0) pagerAdapter.notifyItemChanged(i)
            ScanSession.save(this@PagePreviewActivity)
            if (i == pager.currentItem) loadLookStripFor(i)
        }
    }

    private fun deletePage() {
        val pos = pager.currentItem
        if (pos !in ScanSession.pages.indices || pageBusy || applyingAll || inCrop) return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Delete page ${pos + 1}?")
            .setMessage("This page will be removed from the scan.")
            .setPositiveButton("Delete") { _, _ ->
                if (pos !in ScanSession.pages.indices) return@setPositiveButton
                ScanSession.pages.removeAt(pos)
                cachedKey = null
                ScanSession.save(this)
                if (ScanSession.pages.isEmpty()) { finish(); return@setPositiveButton }
                pagerAdapter.notifyItemRemoved(pos)
                // show whichever page slid into place
                pager.post { loadLookStripFor(pager.currentItem) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- crop mode: adjust this page's corners without leaving the window ----

    private fun enterCrop() {
        val pos = pager.currentItem
        if (pos !in ScanSession.pages.indices || cropBusy || applyingAll || pageBusy) return
        val page = ScanSession.pages[pos]
        inCrop = true
        cropTurns = 0
        applyRow.visibility = View.GONE
        pager.isUserInputEnabled = false
        pager.visibility = View.GONE
        filterScroll.visibility = View.GONE
        actionRow.visibility = View.GONE
        cropTools.visibility = View.VISIBLE
        cropView.visibility = View.VISIBLE
        btnLeft.visibility = View.VISIBLE
        btnRight.text = "Save crop"
        toolbar.title = "Adjust corners"
        hint.text = "Drag the corners or edges to fit the page"
        cropBusy = true
        progress.visibility = View.VISIBLE
        lifecycleScope.launch(safe) {
            val loaded = withContext(Dispatchers.Default) {
                val bmp = ImageUtils.load(page.original) ?: return@withContext null
                val quad = page.quad?.let { CropCorners.fromNorm(it, bmp.width, bmp.height) }
                    ?: Scanner.detect(bmp) ?: Scanner.defaultQuad(bmp.width, bmp.height)
                Pair(bmp, quad)
            }
            progress.visibility = View.GONE
            cropBusy = false
            if (!inCrop) return@launch
            if (loaded == null) { Ui.note(this@PagePreviewActivity, "Could not open this page's photo", long = true); exitCrop(); return@launch }
            cropSource = loaded.first
            cropView.setImage(loaded.first, loaded.second)
        }
    }

    private fun exitCrop() {
        inCrop = false
        pager.isUserInputEnabled = true
        pager.visibility = View.VISIBLE
        filterScroll.visibility = View.VISIBLE
        actionRow.visibility = View.VISIBLE
        cropTools.visibility = View.GONE
        cropView.visibility = View.GONE
        cropSource = null
        btnLeft.visibility = View.GONE
        btnRight.text = "Done"
        hint.text = viewHint
        updateTitle(pager.currentItem)
    }

    private fun cropAutoDetect() {
        val bmp = cropSource ?: return
        if (cropBusy) return
        cropBusy = true
        progress.visibility = View.VISIBLE
        lifecycleScope.launch(safe) {
            val quad = withContext(Dispatchers.Default) { Scanner.detect(bmp) }
            progress.visibility = View.GONE
            cropBusy = false
            if (quad != null) cropView.setQuad(quad)
            else Ui.note(this@PagePreviewActivity, "No clear page edges found — adjust by hand")
        }
    }

    private fun cropRotate() {
        val bmp = cropSource ?: return
        if (cropBusy) return
        cropBusy = true
        progress.visibility = View.VISIBLE
        lifecycleScope.launch(safe) {
            val rotated = withContext(Dispatchers.Default) { ImageUtils.rotate(bmp, 90f, recycleSrc = false) }
            val quad = withContext(Dispatchers.Default) { Scanner.detect(rotated) }
            cropSource = rotated
            cropTurns = (cropTurns + 1) % 4
            cropView.setImage(rotated, quad ?: Scanner.defaultQuad(rotated.width, rotated.height))
            progress.visibility = View.GONE
            cropBusy = false
        }
    }

    private fun saveCrop() {
        val pos = pager.currentItem
        val src = cropSource ?: return
        if (cropBusy || pos !in ScanSession.pages.indices) return
        val page = ScanSession.pages[pos]
        val quad = cropView.getQuad()
        val norm = CropCorners.toNorm(quad, src.width, src.height)
        val look = page.look ?: ScanSession.filter ?: Settings.defaultFilter(this)
        val turned = cropTurns != 0
        cropBusy = true
        progress.visibility = View.VISIBLE
        lifecycleScope.launch(safe) {
            val result = withContext(Dispatchers.Default) {
                val warped = Scanner.warp(src, quad)
                val file = PageRender.save(this@PagePreviewActivity, warped, look)
                warped.recycle()
                // turned here: keep the turned photo, so the remembered corners match it
                val newOriginal = if (turned) Storage.newWorkFile(this@PagePreviewActivity, "jpg").also { ImageUtils.saveJpeg(src, it, 92) } else null
                Pair(file, newOriginal)
            }
            progress.visibility = View.GONE
            cropBusy = false
            result.second?.let { page.original = it }
            page.quad = norm
            page.page = result.first
            page.look = look
            cachedKey = null
            val i = ScanSession.pages.indexOf(page)
            if (i >= 0) pagerAdapter.notifyItemChanged(i)
            ScanSession.save(this@PagePreviewActivity)
            exitCrop()
            // the page's shape changed, so the look thumbnails are rebuilt to match
            loadLookStripFor(pager.currentItem)
        }
    }

    inner class PreviewAdapter : RecyclerView.Adapter<PreviewAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val image: ImageView = v.findViewById(R.id.image)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(android.view.LayoutInflater.from(parent.context).inflate(R.layout.item_page_preview, parent, false))

        override fun getItemCount() = ScanSession.pages.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val page = ScanSession.pages[position]
            val key = page.page.absolutePath
            holder.image.tag = key
            holder.image.setImageDrawable(null)
            lifecycleScope.launch(safe) {
                val bmp = withContext(Dispatchers.IO) { ImageUtils.load(page.page, 1600) }
                if (holder.image.tag == key) holder.image.setImageBitmap(bmp)
            }
        }
    }
}
