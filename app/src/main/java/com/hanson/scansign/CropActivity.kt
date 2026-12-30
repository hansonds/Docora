package com.hanson.scansign

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Documents: adjust the 4 corners (auto-detected), then pick a filter and save the page.
 * Signatures: fixed 4:3 rectangle crop.
 * Returns the output image path in [EXTRA_OUT].
 */
class CropActivity : BaseActivity() {

    override val darkSystemBars = true

    companion object {
        const val EXTRA_SRC = "src"
        const val EXTRA_MODE = "mode"
        const val EXTRA_OUT = "out"
        const val EXTRA_HINT = "hint"
        const val EXTRA_PICK = "pick_filter"
        /** Result extras: crop corners as fractions of the photo, the look used, and the turned photo (if turned). */
        const val EXTRA_QUAD = "quad"
        const val EXTRA_LOOK = "look"
        const val EXTRA_ORIGINAL = "original"
        const val MODE_DOC = "doc"
        const val MODE_SIG = "sig"

        /**
         * [hint] = live-camera corners as fractions (x0,y0,...,x3,y3), used if detection on the photo fails.
         * [pick] = show the "pick a look" step after cropping. Best scanner apps don't ask this on every
         * new page — they just apply the best look automatically — so this defaults to false and is only
         * turned on when the user explicitly asks to change a page's look afterwards.
         */
        fun intent(ctx: Context, src: File, mode: String, hint: FloatArray? = null, pick: Boolean = false) =
            Intent(ctx, CropActivity::class.java)
                .putExtra(EXTRA_SRC, src.absolutePath)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_HINT, hint)
                .putExtra(EXTRA_PICK, pick)
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var cropView: QuadCropView
    private lateinit var ratioView: RatioCropView
    private lateinit var preview: ImageView
    private lateinit var progress: ProgressBar
    private lateinit var hint: TextView
    private lateinit var filterScroll: View
    private lateinit var filterGroup: LinearLayout
    private lateinit var cropTools: View
    private lateinit var btnBack: MaterialButton
    private lateinit var btnNext: MaterialButton

    private var source: Bitmap? = null
    private var warped: Bitmap? = null
    /** Corners used for [warped], as fractions of [source]. */
    private var warpedQuad: FloatArray? = null
    /** Quarter turns applied to the photo here. */
    private var turns = 0
    private var warpedSmall: Bitmap? = null
    private var filter = ScanFilter.AUTO
    private var mode = MODE_DOC
    private var pickFilter = false
    private var inFilterStep = false
    private var busy = false
    private val thumbCards = LinkedHashMap<ScanFilter, MaterialCardView>()
    private var thumbsForWarp: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_crop)
        toolbar = findViewById(R.id.toolbar)
        cropView = findViewById(R.id.cropView)
        ratioView = findViewById(R.id.ratioView)
        preview = findViewById(R.id.preview)
        progress = findViewById(R.id.progress)
        hint = findViewById(R.id.hint)
        filterScroll = findViewById(R.id.filterScroll)
        filterGroup = findViewById(R.id.filterGroup)
        cropTools = findViewById(R.id.cropTools)
        btnBack = findViewById(R.id.btnBack)
        btnNext = findViewById(R.id.btnNext)

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_DOC
        pickFilter = intent.getBooleanExtra(EXTRA_PICK, false)
        // a document keeps the look chosen on its first page
        filter = if (mode == MODE_SIG) Settings.defaultFilter(this) else ScanSession.filter ?: Settings.defaultFilter(this)

        toolbar.setNavigationOnClickListener { goBack() }
        val isSig = mode == MODE_SIG
        cropView.visibility = if (isSig) View.GONE else View.VISIBLE
        ratioView.visibility = if (isSig) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnAuto).visibility = if (isSig) View.GONE else View.VISIBLE
        findViewById<TileButton>(R.id.btnFull).text = if (isSig) "Reset" else "Full image"
        showFilterStep(false)

        findViewById<View>(R.id.btnAuto).setOnClickListener { autoDetect() }
        findViewById<View>(R.id.btnFull).setOnClickListener {
            val b = source ?: return@setOnClickListener
            if (isSig) ratioView.resetCrop() else cropView.setQuad(Scanner.fullQuad(b.width, b.height))
        }
        findViewById<View>(R.id.btnRotate).setOnClickListener { rotate() }
        btnBack.setOnClickListener { goBack() }
        btnNext.setOnClickListener { next() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        val path = intent.getStringExtra(EXTRA_SRC)
        if (path == null) { finish(); return }
        val hintQuad = intent.getFloatArrayExtra(EXTRA_HINT)
        setBusy(true)
        lifecycleScope.launch(Ui.guard(this) { setBusy(false) }) {
            val bmp = withContext(Dispatchers.IO) { ImageUtils.load(File(path)) }
            if (bmp == null) {
                Ui.note(this@CropActivity, "Could not open this image", long = true)
                finish()
                return@launch
            }
            source = bmp
            if (isSig) {
                ratioView.setImage(bmp)
            } else {
                val quad = withContext(Dispatchers.Default) { Scanner.detect(bmp) }
                    ?: hintQuad?.let { h -> List(4) { PointF(h[it * 2] * bmp.width, h[it * 2 + 1] * bmp.height) } }
                cropView.setImage(bmp, quad ?: Scanner.defaultQuad(bmp.width, bmp.height))
                if (quad == null) {
                    hint.text = if (App.openCvReady) "Page edges not found — drag the corners to fit the page"
                    else "Edge detection engine not available — drag the corners to fit the page"
                }
            }
            setBusy(false)
        }
    }

    /**
     * Builds the filter strip as small thumbnails showing each look actually applied to this
     * page (like the look-picker shown when starting a new document), instead of plain text
     * chips — so you can compare the real result at a glance rather than guess from a word.
     */
    private fun buildFilterThumbnails(base: Bitmap) {
        if (thumbsForWarp === base) return
        thumbsForWarp = base
        filterGroup.removeAllViews()
        thumbCards.clear()
        val thumbSrc = run {
            val s = 220f / max(base.width, base.height)
            if (s < 1f) Bitmap.createScaledBitmap(base, (base.width * s).roundToInt(), (base.height * s).roundToInt(), true) else base
        }
        lifecycleScope.launch(Ui.guard(this) { setBusy(false) }) {
            val thumbs = withContext(Dispatchers.Default) {
                ScanFilter.values().associateWith { f -> try { Scanner.applyFilter(thumbSrc, f) } catch (_: Throwable) { thumbSrc } }
            }
            if (thumbsForWarp != base) return@launch // crop changed again while we were working
            val d = resources.displayMetrics.density
            val thumbW = (64 * d).toInt()
            val thumbH = (86 * d).toInt()
            for (f in ScanFilter.values()) {
                val card = MaterialCardView(this@CropActivity).apply {
                    radius = 10 * d
                    cardElevation = 0f
                    isClickable = true
                    setOnClickListener { selectFilter(f) }
                }
                val col = LinearLayout(this@CropActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding((4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (6 * d).toInt())
                }
                col.addView(ImageView(this@CropActivity).apply {
                    setImageBitmap(thumbs[f])
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(Ui.surfaceVariant(this@CropActivity))
                    contentDescription = f.label
                }, LinearLayout.LayoutParams(thumbW, thumbH))
                col.addView(TextView(this@CropActivity).apply {
                    text = f.label
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                    setPadding(0, (4 * d).toInt(), 0, 0)
                })
                card.addView(col)
                filterGroup.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = (10 * d).toInt() })
                thumbCards[f] = card
            }
            highlightSelectedThumb()
        }
    }

    private fun selectFilter(f: ScanFilter) {
        if (filter == f) return
        filter = f
        highlightSelectedThumb()
        refreshPreview()
    }

    private fun highlightSelectedThumb() {
        val accent = ContextCompat.getColor(this, Themes.accent(this).primary)
        val outline = ContextCompat.getColor(this, R.color.md_outline)
        val faded = ContextCompat.getColor(this, R.color.md_on_surface_variant)
        for ((f, card) in thumbCards) {
            val on = f == filter
            card.strokeWidth = (if (on) 2.5f else 1f).let { (it * resources.displayMetrics.density).toInt() }
            card.strokeColor = if (on) accent else outline
            val label = (card.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? TextView
            label?.setTextColor(if (on) accent else faded)
            label?.setTypeface(label.typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun autoDetect() {
        if (busy) return
        val bmp = source ?: return
        setBusy(true)
        lifecycleScope.launch(Ui.guard(this) { setBusy(false) }) {
            val quad = withContext(Dispatchers.Default) { Scanner.detect(bmp) }
            if (quad != null) cropView.setQuad(quad)
            else Ui.note(this@CropActivity, "No clear page edges found — adjust by hand")
            setBusy(false)
        }
    }

    private fun rotate() {
        if (busy) return
        val bmp = source ?: return
        setBusy(true)
        lifecycleScope.launch(Ui.guard(this) { setBusy(false) }) {
            val rotated = withContext(Dispatchers.Default) { ImageUtils.rotate(bmp, 90f, recycleSrc = false) }
            source = rotated
            turns = (turns + 1) % 4
            if (mode == MODE_SIG) {
                ratioView.setImage(rotated)
            } else {
                val quad = withContext(Dispatchers.Default) { Scanner.detect(rotated) }
                cropView.setImage(rotated, quad ?: Scanner.defaultQuad(rotated.width, rotated.height))
            }
            setBusy(false)
        }
    }

    private fun next() {
        if (busy) return
        val bmp = source ?: return
        if (inFilterStep) { savePage(); return }
        setBusy(true)
        if (mode == MODE_SIG) {
            val r = ratioView.getCrop()
            lifecycleScope.launch(Ui.guard(this) { setBusy(false) }) {
                val out = Storage.newWorkFile(this@CropActivity, "png")
                withContext(Dispatchers.IO) {
                    val l = r.left.roundToInt().coerceIn(0, bmp.width - 1)
                    val t = r.top.roundToInt().coerceIn(0, bmp.height - 1)
                    val w = r.width().roundToInt().coerceIn(1, bmp.width - l)
                    val h = r.height().roundToInt().coerceIn(1, bmp.height - t)
                    val c = Bitmap.createBitmap(bmp, l, t, w, h)
                    ImageUtils.savePng(c, out)
                }
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_OUT, out.absolutePath))
                finish()
            }
            return
        }
        val quad = cropView.getQuad()
        warpedQuad = CropCorners.toNorm(quad, bmp.width, bmp.height)
        lifecycleScope.launch(Ui.guard(this) { setBusy(false) }) {
            val w = withContext(Dispatchers.Default) { Scanner.warp(bmp, quad) }
            warped = w
            warpedSmall = withContext(Dispatchers.Default) {
                val s = 1400f / max(w.width, w.height)
                if (s < 1f) Bitmap.createScaledBitmap(w, (w.width * s).toInt(), (w.height * s).toInt(), true) else w
            }
            if (pickFilter) {
                // explicitly asked to change this page's look: show the look step, as before.
                showFilterStep(true)
                setBusy(false)
                refreshPreview()
                warpedSmall?.let { buildFilterThumbnails(it) }
            } else {
                // best scanner apps don't stop to ask after every page — they apply the best
                // look right away. This document's look was already chosen (or defaults to the
                // smart "Auto" look); use it directly and save the page in one step.
                filter = ScanSession.filter ?: Settings.defaultFilter(this@CropActivity)
                savePage()
            }
        }
    }

    private fun refreshPreview() {
        val small = warpedSmall ?: return
        val f = filter
        lifecycleScope.launch(Ui.guard(this) { setBusy(false) }) {
            val shown = withContext(Dispatchers.Default) { Scanner.applyFilter(small, f) }
            preview.setImageBitmap(shown)
        }
    }

    private fun savePage() {
        val w = warped ?: return
        val f = filter
        if (mode != MODE_SIG && ScanSession.filter == null) ScanSession.filter = f
        setBusy(true)
        lifecycleScope.launch(Ui.guard(this) { setBusy(false) }) {
            val out = Storage.newWorkFile(this@CropActivity, "jpg")
            val turnedPhoto = withContext(Dispatchers.Default) {
                val filtered = Scanner.applyFilter(w, f)
                ImageUtils.saveJpeg(filtered, out, 92)
                filtered.recycle()
                // turned here: keep the turned photo, so the remembered corners match it
                val src = source
                if (turns != 0 && src != null) Storage.newWorkFile(this@CropActivity, "jpg").also { ImageUtils.saveJpeg(src, it, 92) } else null
            }
            val data = Intent().putExtra(EXTRA_OUT, out.absolutePath).putExtra(EXTRA_LOOK, f.name)
            warpedQuad?.let { data.putExtra(EXTRA_QUAD, it) }
            turnedPhoto?.let { data.putExtra(EXTRA_ORIGINAL, it.absolutePath) }
            setResult(Activity.RESULT_OK, data)
            finish()
        }
    }

    private fun showFilterStep(show: Boolean) {
        inFilterStep = show
        val isSig = mode == MODE_SIG
        if (!isSig) cropView.visibility = if (show) View.GONE else View.VISIBLE
        preview.visibility = if (show) View.VISIBLE else View.GONE
        cropTools.visibility = if (show) View.GONE else View.VISIBLE
        filterScroll.visibility = if (show) View.VISIBLE else View.GONE
        btnBack.text = if (show) "Re-crop" else "Cancel"
        btnNext.text = when {
            show -> "Save page"
            isSig -> "Next"
            else -> "Crop"
        }
        toolbar.title = when {
            isSig -> "Crop signature"
            show && ScanSession.filter == null -> "Choose a look for this document"
            show -> "Page look"
            else -> "Adjust corners"
        }
        hint.text = when {
            isSig -> "Fit the signature inside the 4:3 box. Drag to move, drag a corner to resize."
            show && ScanSession.filter == null -> "Pick the look for this page — every page you add to this document will use it"
            show -> "Using this document's look (${ScanSession.filter?.label}) · tap another to change just this page"
            else -> "Drag the corners or edges to fit the page. A magnifier helps with precision."
        }
    }

    private fun goBack() {
        if (inFilterStep) showFilterStep(false)
        else { setResult(Activity.RESULT_CANCELED); finish() }
    }

    private fun setBusy(b: Boolean) {
        busy = b
        progress.visibility = if (b) View.VISIBLE else View.GONE
        btnNext.isEnabled = !b
    }
}
