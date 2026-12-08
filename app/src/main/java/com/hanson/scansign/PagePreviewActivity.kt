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
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Full-screen preview of the pages scanned so far, all in one window: swipe left/right between
 * pages, tap a look thumbnail below to change that page's look, or tap "Crop this page" to
 * adjust its corners — crop and look both happen right here, without leaving this screen.
 * Tapping a page in the "New scan" grid (long-press for rotate/move/delete) opens here.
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
    private lateinit var cropTools: View
    private lateinit var btnLeft: MaterialButton
    private lateinit var btnRight: MaterialButton
    private lateinit var pagerAdapter: PreviewAdapter

    private val thumbCards = LinkedHashMap<ScanFilter, MaterialCardView>()
    private var highlighted: ScanFilter? = null
    private var thumbJob: Job? = null
    private var applyJob: Job? = null
    /** The current page, cropped fresh from its original photo but with no look applied yet. */
    private var baseForPos: Int = -1
    private var baseWarped: Bitmap? = null

    // ---- crop mode (embedded in this same window) ----
    private var inCrop = false
    private var cropBusy = false
    private var cropSource: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_page_preview)
        toolbar = findViewById(R.id.toolbar)
        pager = findViewById(R.id.pager)
        cropView = findViewById(R.id.cropView)
        progress = findViewById(R.id.progress)
        hint = findViewById(R.id.hint)
        filterScroll = findViewById(R.id.filterScroll)
        filterGroup = findViewById(R.id.filterGroup)
        cropTools = findViewById(R.id.cropTools)
        btnLeft = findViewById(R.id.btnLeft)
        btnRight = findViewById(R.id.btnRight)

        toolbar.setNavigationOnClickListener { goBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        btnLeft.setOnClickListener { if (inCrop) exitCrop() else enterCrop() }
        btnRight.setOnClickListener { if (inCrop) saveCrop() else finish() }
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
        updateTitle(start)
        loadLookStripFor(start)
    }

    private fun goBack() {
        if (inCrop) exitCrop() else finish()
    }

    private fun updateTitle(pos: Int) {
        if (!inCrop) toolbar.title = "Page ${pos + 1} of ${ScanSession.pages.size}"
    }

    /** (Re)builds the look strip for the page at [pos], cropping fresh from its original photo. */
    private fun loadLookStripFor(pos: Int) {
        updateTitle(pos)
        if (pos !in ScanSession.pages.indices) return
        thumbJob?.cancel()
        baseForPos = -1
        baseWarped = null
        highlighted = null
        filterGroup.removeAllViews()
        thumbCards.clear()
        progress.visibility = View.VISIBLE
        val original = ScanSession.pages[pos].original
        thumbJob = lifecycleScope.launch {
            val warped = withContext(Dispatchers.Default) {
                val bmp = ImageUtils.load(original, 1600) ?: return@withContext null
                val quad = Scanner.detect(bmp) ?: Scanner.defaultQuad(bmp.width, bmp.height)
                Scanner.warp(bmp, quad)
            }
            if (pos != pager.currentItem || warped == null) { progress.visibility = View.GONE; return@launch }
            baseForPos = pos
            baseWarped = warped
            val thumbSrc = run {
                val s = 220f / max(warped.width, warped.height)
                if (s < 1f) Bitmap.createScaledBitmap(warped, (warped.width * s).roundToInt(), (warped.height * s).roundToInt(), true) else warped
            }
            val thumbs = withContext(Dispatchers.Default) {
                ScanFilter.values().associateWith { f -> try { Scanner.applyFilter(thumbSrc, f) } catch (_: Throwable) { thumbSrc } }
            }
            progress.visibility = View.GONE
            if (pos != pager.currentItem) return@launch
            buildStrip(thumbs)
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
        highlight(null)
    }

    private fun highlight(f: ScanFilter?) {
        highlighted = f
        val accent = ContextCompat.getColor(this, Themes.accent(this).primary)
        val outline = ContextCompat.getColor(this, R.color.md_outline)
        val faded = ContextCompat.getColor(this, R.color.md_on_surface_variant)
        for ((ff, card) in thumbCards) {
            val on = ff == f
            card.strokeWidth = (if (on) 2.5f else 1f).let { (it * resources.displayMetrics.density).toInt() }
            card.strokeColor = if (on) accent else outline
            val label = (card.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? TextView
            label?.setTextColor(if (on) accent else faded)
            label?.setTypeface(label.typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    /** Applies [f] to the page currently shown, re-cropped fresh (never filter-on-filter), and saves it. */
    private fun applyLook(f: ScanFilter) {
        val pos = pager.currentItem
        if (pos != baseForPos) return // still cropping the base image — ignore taps until ready
        val base = baseWarped ?: return
        if (pos !in ScanSession.pages.indices) return
        highlight(f)
        applyJob?.cancel()
        progress.visibility = View.VISIBLE
        applyJob = lifecycleScope.launch {
            val out = withContext(Dispatchers.Default) {
                val filtered = Scanner.applyFilter(base, f)
                val file = Storage.newWorkFile(this@PagePreviewActivity, "jpg")
                ImageUtils.saveJpeg(filtered, file, 92)
                filtered.recycle()
                file
            }
            progress.visibility = View.GONE
            if (pos in ScanSession.pages.indices) {
                ScanSession.pages[pos].page = out
                pagerAdapter.notifyItemChanged(pos)
            }
        }
    }

    // ---- crop mode: adjust this page's corners without leaving the window ----

    private fun enterCrop() {
        val pos = pager.currentItem
        if (pos !in ScanSession.pages.indices || cropBusy) return
        inCrop = true
        pager.isUserInputEnabled = false
        pager.visibility = View.GONE
        filterScroll.visibility = View.GONE
        cropTools.visibility = View.VISIBLE
        cropView.visibility = View.VISIBLE
        btnLeft.text = "Cancel"
        btnRight.text = "Save crop"
        toolbar.title = "Adjust corners"
        hint.text = "Drag the corners or edges to fit the page. A magnifier helps with precision."
        cropBusy = true
        progress.visibility = View.VISIBLE
        val original = ScanSession.pages[pos].original
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { ImageUtils.load(original) }
            progress.visibility = View.GONE
            cropBusy = false
            if (bmp == null) { Ui.note(this@PagePreviewActivity, "Could not open this page's photo", long = true); exitCrop(); return@launch }
            cropSource = bmp
            val quad = withContext(Dispatchers.Default) { Scanner.detect(bmp) } ?: Scanner.defaultQuad(bmp.width, bmp.height)
            cropView.setImage(bmp, quad)
        }
    }

    private fun exitCrop() {
        inCrop = false
        pager.isUserInputEnabled = true
        pager.visibility = View.VISIBLE
        filterScroll.visibility = View.VISIBLE
        cropTools.visibility = View.GONE
        cropView.visibility = View.GONE
        cropSource = null
        btnLeft.text = "Crop this page"
        btnRight.text = "Done"
        hint.text = "Swipe left or right for other pages · tap a look below to change this page"
        updateTitle(pager.currentItem)
    }

    private fun cropAutoDetect() {
        val bmp = cropSource ?: return
        if (cropBusy) return
        cropBusy = true
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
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
        lifecycleScope.launch {
            val rotated = withContext(Dispatchers.Default) { ImageUtils.rotate(bmp, 90f, recycleSrc = false) }
            val quad = withContext(Dispatchers.Default) { Scanner.detect(rotated) }
            cropSource = rotated
            cropView.setImage(rotated, quad ?: Scanner.defaultQuad(rotated.width, rotated.height))
            progress.visibility = View.GONE
            cropBusy = false
        }
    }

    private fun saveCrop() {
        val pos = pager.currentItem
        val src = cropSource ?: return
        if (cropBusy || pos !in ScanSession.pages.indices) return
        val quad = cropView.getQuad()
        val filter = highlighted ?: ScanSession.filter ?: Settings.defaultFilter(this)
        cropBusy = true
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val out = withContext(Dispatchers.Default) {
                val warped = Scanner.warp(src, quad)
                val filtered = Scanner.applyFilter(warped, filter)
                val file = Storage.newWorkFile(this@PagePreviewActivity, "jpg")
                ImageUtils.saveJpeg(filtered, file, 92)
                filtered.recycle()
                Pair(warped, file)
            }
            progress.visibility = View.GONE
            cropBusy = false
            if (pos in ScanSession.pages.indices) {
                ScanSession.pages[pos].page = out.second
                pagerAdapter.notifyItemChanged(pos)
            }
            exitCrop()
            // the page is cropped differently now, so the look strip needs to match the new shape
            loadLookStripFor(pos)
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
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) { ImageUtils.load(page.page, 1600) }
                if (holder.image.tag == key) holder.image.setImageBitmap(bmp)
            }
        }
    }
}
