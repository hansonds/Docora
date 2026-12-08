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
 * Full-screen preview of the pages scanned so far: swipe left/right between pages, tap a
 * thumbnail below to change that page's look (re-cropped fresh from the original photo, so
 * switching looks never stacks one filter on top of another). Tapping a page in the "New scan"
 * grid opens here directly, at that page; "Done" (or back) returns to the grid to continue
 * scanning or save as PDF.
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
    private lateinit var progress: ProgressBar
    private lateinit var filterGroup: LinearLayout
    private lateinit var pagerAdapter: PreviewAdapter

    private val thumbCards = LinkedHashMap<ScanFilter, MaterialCardView>()
    private var highlighted: ScanFilter? = null
    private var thumbJob: Job? = null
    private var applyJob: Job? = null
    /** The current page, cropped fresh from its original photo but with no look applied yet. */
    private var baseForPos: Int = -1
    private var baseWarped: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_page_preview)
        toolbar = findViewById(R.id.toolbar)
        pager = findViewById(R.id.pager)
        progress = findViewById(R.id.progress)
        filterGroup = findViewById(R.id.filterGroup)

        toolbar.setNavigationOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.btnDone).setOnClickListener { finish() }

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

    private fun updateTitle(pos: Int) {
        toolbar.title = "Page ${pos + 1} of ${ScanSession.pages.size}"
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
