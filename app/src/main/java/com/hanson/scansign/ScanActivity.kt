package com.hanson.scansign

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.LinearLayout
import android.graphics.Color
import androidx.core.content.ContextCompat
import kotlin.coroutines.resume
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * One scanned page: the original photo (for re-cropping), the processed page image, the crop
 * corners as fractions of the original (x0,y0..x3,y3; null = not known yet) and the page's look.
 * Remembering the corners means changing a look later never loses a hand-adjusted crop.
 */
class ScanPage(var original: File, var page: File, var quad: FloatArray? = null, var look: ScanFilter? = null)

/** Crop corners kept as fractions of the photo's size, so they fit any loaded resolution. */
object CropCorners {
    fun full() = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
    fun toNorm(q: List<android.graphics.PointF>, w: Int, h: Int) =
        FloatArray(8) { i -> val p = q[i / 2]; if (i % 2 == 0) p.x / w else p.y / h }
    fun fromNorm(n: FloatArray, w: Int, h: Int) =
        List(4) { android.graphics.PointF(n[it * 2] * w, n[it * 2 + 1] * h) }
    /** The same corners after the photo is turned 90° clockwise. */
    fun rotate90(n: FloatArray) = FloatArray(8) { i -> val k = i / 2; if (i % 2 == 0) 1f - n[k * 2 + 1] else n[k * 2] }
    fun encode(n: FloatArray?) = n?.joinToString(",") ?: ""
    fun decode(s: String?): FloatArray? =
        s?.split(",")?.mapNotNull { it.trim().toFloatOrNull() }?.takeIf { it.size == 8 }?.toFloatArray()
}

/**
 * Pages of the document being scanned. Kept on disk too, so "Keep for later" still works after
 * the phone closes Docora in the background.
 */
object ScanSession {
    val pages = ArrayList<ScanPage>()
    /** The look chosen on the first page; every page of this document uses it (null = not chosen yet). */
    var filter: ScanFilter? = null
    private var restored = false

    private fun prefs(c: Context) = c.getSharedPreferences("scan_session", Context.MODE_PRIVATE)

    /** Starts a new document. */
    fun reset(c: Context? = null) { pages.clear(); filter = null; c?.let { save(it) } }

    /** Remembers the pages (paths only) and the chosen look. */
    fun save(c: Context) {
        val arr = org.json.JSONArray()
        for (p in pages) arr.put(
            org.json.JSONArray().put(p.original.absolutePath).put(p.page.absolutePath)
                .put(CropCorners.encode(p.quad)).put(p.look?.name ?: "")
        )
        prefs(c).edit().putString("pages", arr.toString()).putString("filter", filter?.name).apply()
    }

    /** Kept pages whose pictures had gone when they were brought back (told to the user once). */
    var missing = 0

    /** Brings back kept pages after Docora was closed (does nothing when they're already here). */
    fun restore(c: Context) {
        if (restored || pages.isNotEmpty()) { restored = true; return }
        restored = true
        try {
            val arr = org.json.JSONArray(prefs(c).getString("pages", "[]"))
            for (i in 0 until arr.length()) {
                val e = arr.getJSONArray(i)
                val o = File(e.getString(0)); val p = File(e.getString(1))
                if (!p.exists()) { missing++; continue }
                val look = e.optString(3).let { n -> ScanFilter.values().firstOrNull { it.name == n } }
                // a missing original means the page itself is all that's left: treat it as already cropped
                if (o.exists()) pages.add(ScanPage(o, p, CropCorners.decode(e.optString(2)), look))
                else pages.add(ScanPage(p, p, CropCorners.full(), look))
            }
            filter = prefs(c).getString("filter", null)?.let { n -> ScanFilter.values().firstOrNull { it.name == n } }
        } catch (_: Throwable) {}
    }

    /** Every file the kept pages use (so cleaning temporary files never removes them). */
    fun files(c: Context): Set<String> {
        val out = HashSet<String>()
        for (p in pages) { out.add(p.original.absolutePath); out.add(p.page.absolutePath) }
        try {
            val arr = org.json.JSONArray(prefs(c).getString("pages", "[]"))
            for (i in 0 until arr.length()) { val e = arr.getJSONArray(i); out.add(e.getString(0)); out.add(e.getString(1)) }
        } catch (_: Throwable) {}
        return out
    }
}

class ScanActivity : BaseActivity() {

    companion object {
        const val EXTRA_START = "start"
        const val START_CAMERA = "camera"
        const val START_GALLERY = "gallery"
        private const val STATE_EDIT_INDEX = "editIndex"
        private const val STATE_ORIGINAL = "original"
        private const val STATE_CAMERA = "fromCamera"
        private const val STATE_QUEUE = "queue"

        fun intent(ctx: Context, start: String?) =
            Intent(ctx, ScanActivity::class.java).putExtra(EXTRA_START, start)
    }

    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var progress: ProgressBar
    private lateinit var reorderHint: TextView

    /** Hold a page and drag it to a new place; page numbers follow as it moves. */
    private val dragHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
    ) {
        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
            val from = vh.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            val pages = ScanSession.pages
            if (from !in pages.indices || to !in pages.indices) return false
            pages.add(to, pages.removeAt(from))
            adapter.notifyItemMoved(from, to)
            relabel()
            return true
        }

        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}

        override fun onSelectedChanged(vh: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(vh, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && vh != null) {
                vh.itemView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                vh.itemView.animate().scaleX(1.06f).scaleY(1.06f).alpha(0.92f).setDuration(140).start()
            }
        }

        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh)
            vh.itemView.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(140).start()
            relabel()
            ScanSession.save(this@ScanActivity)
        }
    })

    /** Updates the "Page N" labels on screen to the current order (no reloading of pictures). */
    private fun relabel() {
        for (i in 0 until list.childCount) {
            val h = list.getChildViewHolder(list.getChildAt(i)) as? PageAdapter.VH ?: continue
            val pos = h.bindingAdapterPosition
            if (pos >= 0) h.label.text = "Page ${pos + 1}"
        }
    }
    private val adapter = PageAdapter()

    /** True while the current crop came from the in-app camera (so we return to it for the next page). */
    private var fromCamera = false
    /** Originals waiting to be cropped (multi-select import). */
    private val queue = ArrayDeque<File>()
    private var currentOriginal: File? = null
    /** Index of a page being re-cropped, or -1 for a new page. */
    private var editIndex = -1

    private val cameraLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        when (res.resultCode) {
            Activity.RESULT_OK -> {
                val path = res.data?.getStringExtra(CameraActivity.EXTRA_FILE) ?: return@registerForActivityResult
                editIndex = -1
                fromCamera = true
                currentOriginal = File(path)
                cropLauncher.launch(
                    CropActivity.intent(this, File(path), CropActivity.MODE_DOC, res.data?.getFloatArrayExtra(CameraActivity.EXTRA_HINT))
                )
            }
            CameraActivity.RESULT_GALLERY -> openGallery()
        }
    }

    private val pickImages = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(50)
    ) { uris -> importUris(uris) }

    private val previewLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // a page's look or crop may have changed while previewing: refresh the thumbnails
        adapter.notifyDataSetChanged()
        refreshEmpty()
    }

    private fun openPreview(index: Int) {
        if (index !in ScanSession.pages.indices) return
        previewLauncher.launch(PagePreviewActivity.intent(this, index))
    }

    private val cropLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val out = res.data?.getStringExtra(CropActivity.EXTRA_OUT)
        val original = currentOriginal
        if (res.resultCode == Activity.RESULT_OK && out != null && original != null) {
            val quad = res.data?.getFloatArrayExtra(CropActivity.EXTRA_QUAD)
            val look = res.data?.getStringExtra(CropActivity.EXTRA_LOOK)?.let { n -> ScanFilter.values().firstOrNull { it.name == n } }
            // turned while cropping: the turned photo becomes the page's original
            val orig = res.data?.getStringExtra(CropActivity.EXTRA_ORIGINAL)?.let { File(it) } ?: original
            if (editIndex in ScanSession.pages.indices) {
                ScanSession.pages[editIndex].apply { page = File(out); this.original = orig; this.quad = quad; this.look = look }
                adapter.notifyItemChanged(editIndex)
            } else {
                ScanSession.pages.add(ScanPage(orig, File(out), quad, look))
                adapter.notifyItemInserted(ScanSession.pages.size - 1)
                list.scrollToPosition(ScanSession.pages.size - 1)
            }
        }
        val wasEdit = editIndex >= 0
        editIndex = -1
        refreshEmpty()
        if (fromCamera && !wasEdit) {
            // straight back to the camera for the next page; "Done" there returns here
            fromCamera = false
            openCamera()
            return@registerForActivityResult
        }
        fromCamera = false
        nextInQueue()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = "New scan"

        list = findViewById(R.id.pages)
        empty = findViewById(R.id.empty)
        progress = findViewById(R.id.progress)
        list.layoutManager = GridLayoutManager(this, Ui.columns(this, 170, 2))
        list.adapter = adapter
        reorderHint = findViewById(R.id.reorderHint)
        dragHelper.attachToRecyclerView(list)

        findViewById<View>(R.id.btnCamera).setOnClickListener { openCamera() }
        findViewById<View>(R.id.btnPhotos).setOnClickListener { openGallery() }
        findViewById<MaterialButton>(R.id.btnSave).setOnClickListener { askSave() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmLeave()
        })

        ScanSession.restore(this)
        val missing = ScanSession.missing
        ScanSession.missing = 0
        if (missing > 0) Ui.note(this, "$missing kept page(s) were removed by the phone's storage cleanup", long = true)
        if (savedInstanceState != null) {
            // the phone closed Docora while a page was being cropped: carry on where it was
            editIndex = savedInstanceState.getInt(STATE_EDIT_INDEX, -1)
            currentOriginal = savedInstanceState.getString(STATE_ORIGINAL)?.let { File(it) }
            fromCamera = savedInstanceState.getBoolean(STATE_CAMERA, false)
            savedInstanceState.getStringArray(STATE_QUEUE)?.forEach { queue.add(File(it)) }
        } else {
            when (intent.getStringExtra(EXTRA_START)) {
                START_CAMERA -> openCamera()
                START_GALLERY -> openGallery()
            }
        }
        refreshEmpty()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_EDIT_INDEX, editIndex)
        outState.putString(STATE_ORIGINAL, currentOriginal?.absolutePath)
        outState.putBoolean(STATE_CAMERA, fromCamera)
        outState.putStringArray(STATE_QUEUE, queue.map { it.absolutePath }.toTypedArray())
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        menu.add(0, 7, 0, "Get text").setIcon(R.drawable.ic_ocr).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == 7) {
            if (ScanSession.pages.isEmpty()) Ui.note(this, "Scan some pages first")
            else startActivity(TextResultActivity.forImages(this, ScanSession.pages.map { it.page }, "Scan"))
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    override fun onSupportNavigateUp(): Boolean {
        confirmLeave()
        return true
    }

    private fun confirmLeave() {
        if (ScanSession.pages.isEmpty()) { finish(); return }
        MaterialAlertDialogBuilder(this)
            .setTitle("Leave this scan?")
            .setMessage("Your pages stay here until you save or discard them.")
            .setPositiveButton("Keep for later") { _, _ -> finish() }
            .setNegativeButton("Discard pages") { _, _ ->
                ScanSession.reset(this)
                finish()
            }
            .setNeutralButton("Stay", null)
            .show()
    }

    private fun openCamera() {
        if (Settings.useAiScanner(this)) openAiScanner()
        else cameraLauncher.launch(CameraActivity.intent(this, CameraActivity.MODE_DOC, ScanSession.pages.size))
    }

    // ---- Google ML Kit document scanner (on-device AI) ----

    private val aiLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val result = GmsDocumentScanningResult.fromActivityResultIntent(res.data) ?: return@registerForActivityResult
        val uris = result.pages?.map { it.imageUri } ?: emptyList()
        if (uris.isEmpty()) return@registerForActivityResult
        val n = uris.size
        showBusy("Getting your pages…", if (n == 1) "1 page" else "$n pages")
        lifecycleScope.launch(Ui.guard(this) { hideBusy() }) {
            val origs = withContext(Dispatchers.IO) { uris.mapNotNull { u -> Storage.copyUriToWork(this@ScanActivity, u, "jpg") } }
            if (origs.isEmpty()) { hideBusy(); return@launch }
            // Best scanner apps don't stop to ask which look to use — they just apply a sensible
            // one automatically (you can still change it afterwards from a page's menu). The AI
            // scanner has already cleaned the pages, so "As scanned" is used here without asking.
            val filter = (ScanSession.filter ?: ScanFilter.ORIGINAL).also { ScanSession.filter = it }
            val lookName = if (filter == ScanFilter.ORIGINAL) "As scanned" else filter.label
            showBusy("Processing…", "Applying $lookName" + if (origs.size > 1) " · page 1 of ${origs.size}" else "")
            var done = 0
            val pages = withContext(Dispatchers.IO) {
                origs.mapNotNull { orig ->
                    done++
                    if (origs.size > 1) runOnUiThread { busyText?.text = "Applying $lookName · page $done of ${origs.size}" }
                    // the AI scanner already cropped these pages: the whole photo is the page
                    if (filter == ScanFilter.ORIGINAL) return@mapNotNull ScanPage(orig, orig, CropCorners.full(), filter)
                    val bmp = ImageUtils.load(orig) ?: return@mapNotNull ScanPage(orig, orig, CropCorners.full(), ScanFilter.ORIGINAL)
                    val out = Storage.newWorkFile(this@ScanActivity, "jpg")
                    val f = Scanner.applyFilter(bmp, filter)
                    ImageUtils.saveJpeg(f, out, 92)
                    f.recycle(); bmp.recycle()
                    ScanPage(orig, out, CropCorners.full(), filter)
                }
            }
            ScanSession.pages.addAll(pages)
            adapter.notifyDataSetChanged()
            list.scrollToPosition(ScanSession.pages.size - 1)
            hideBusy()
        }
    }

    private fun openAiScanner() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(100)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        // the answer can come after this screen was closed: then there is nothing left to open
        fun open(go: () -> Unit) { if (!isFinishing && !isDestroyed) try { go() } catch (_: Throwable) {} }
        fun builtIn() = open {
            // no Google Play services / unsupported device: use the built-in camera
            Ui.note(this, "AI scanner not available on this phone — using the built-in camera", long = true)
            cameraLauncher.launch(CameraActivity.intent(this, CameraActivity.MODE_DOC, ScanSession.pages.size))
        }
        try {
            GmsDocumentScanning.getClient(options).getStartScanIntent(this)
                .addOnSuccessListener { sender -> open { aiLauncher.launch(IntentSenderRequest.Builder(sender).build()) } }
                .addOnFailureListener { builtIn() }
        } catch (_: Throwable) { builtIn() }
    }

    private fun openGallery() {
        pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        showBusy("Importing photos…", if (uris.size == 1) "1 photo" else "${uris.size} photos")
        lifecycleScope.launch(Ui.guard(this) { hideBusy() }) {
            val files = withContext(Dispatchers.IO) {
                uris.mapNotNull { Storage.copyUriToWork(this@ScanActivity, it, "jpg") }
            }
            hideBusy()
            queue.addAll(files)
            if (files.size > 1) {
                Ui.note(this@ScanActivity, "${files.size} photos — adjust each one")
            }
            editIndex = -1
            nextInQueue()
        }
    }

    private fun nextInQueue() {
        val f = queue.removeFirstOrNull() ?: return
        editIndex = -1
        fromCamera = false
        startCrop(f)
    }

    private fun startCrop(original: File) {
        currentOriginal = original
        cropLauncher.launch(CropActivity.intent(this, original, CropActivity.MODE_DOC))
    }

    // ---- "Processing" card: shown while pages are being prepared, so the screen never looks empty
    private var busyCard: View? = null
    private var busyTitle: TextView? = null
    private var busyText: TextView? = null
    private val busy get() = busyCard?.visibility == View.VISIBLE

    private fun showBusy(title: String, text: String = "") {
        if (busyCard == null) {
            val d = resources.displayMetrics.density
            fun dp(v: Float) = (v * d).toInt()
            val card = com.google.android.material.card.MaterialCardView(this).apply {
                radius = 26 * d; cardElevation = 6 * d
                setCardBackgroundColor(Ui.surfaceVariant(this@ScanActivity))
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(dp(32f), dp(28f), dp(32f), dp(26f))
            }
            box.addView(com.google.android.material.progressindicator.CircularProgressIndicator(this).apply {
                isIndeterminate = true
                indicatorSize = dp(56f); trackThickness = dp(5f)
                setIndicatorColor(ContextCompat.getColor(this@ScanActivity, Themes.accent(this@ScanActivity).primary))
                trackCornerRadius = dp(3f)
            })
            busyTitle = TextView(this).apply {
                textSize = 18f; setTypeface(typeface, android.graphics.Typeface.BOLD); gravity = android.view.Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@ScanActivity, R.color.md_on_surface))
                setPadding(0, dp(18f), 0, dp(4f))
            }
            busyText = TextView(this).apply {
                textSize = 13.5f; gravity = android.view.Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@ScanActivity, R.color.md_on_surface_variant))
            }
            box.addView(busyTitle)
            box.addView(busyText)
            card.addView(box)
            (progress.parent as android.view.ViewGroup).addView(card,
                android.widget.FrameLayout.LayoutParams(dp(290f), -2, android.view.Gravity.CENTER))
            busyCard = card
        }
        busyTitle?.text = title
        busyText?.text = text
        busyText?.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        progress.visibility = View.GONE
        empty.visibility = View.GONE
        busyCard?.let { c ->
            if (c.visibility != View.VISIBLE) { c.alpha = 0f; c.visibility = View.VISIBLE; c.animate().alpha(1f).setDuration(180).start() }
        }
    }

    private fun hideBusy() {
        busyCard?.visibility = View.GONE
        progress.visibility = View.GONE
        refreshEmpty()
    }

    private fun refreshEmpty() {
        empty.visibility = if (ScanSession.pages.isEmpty() && !busy) View.VISIBLE else View.GONE
        reorderHint.visibility = if (ScanSession.pages.isEmpty()) View.GONE else View.VISIBLE
        reorderHint.text = if (ScanSession.pages.size > 1) "Tap a page to edit · hold and drag to reorder" else "Tap the page to crop, rotate or change its look"
        val n = ScanSession.pages.size
        title = when (n) { 0 -> "New scan"; 1 -> "New scan · 1 page"; else -> "New scan · $n pages" }
        ScanSession.save(this)
    }

    private fun askSave() {
        if (ScanSession.pages.isEmpty()) {
            Ui.note(this, "Add at least one page first")
            return
        }
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_save_pdf, null)
        val name = view.findViewById<EditText>(R.id.name)
        val sizeGroup = view.findViewById<RadioGroup>(R.id.size)
        val qualityGroup = view.findViewById<RadioGroup>(R.id.quality)
        val margin = view.findViewById<CheckBox>(R.id.margin)
        val layoutGroup = view.findViewById<RadioGroup>(R.id.layout)
        val searchable = view.findViewById<CheckBox>(R.id.searchable)
        searchable.isChecked = Settings.searchableDefault(this)
        for (l in Layout.values()) {
            val rb = RadioButton(this).apply { id = View.generateViewId(); text = l.label; tag = l }
            layoutGroup.addView(rb)
            if (l == Layout.NORMAL) rb.isChecked = true
        }
        name.setText(Storage.defaultName())

        val prefs = getSharedPreferences("scan", MODE_PRIVATE)
        val lastSize = prefs.getString("size", PageSize.A4.name)
        val lastQuality = prefs.getString("quality", Quality.MEDIUM.name)
        margin.isChecked = prefs.getBoolean("margin", false)

        for (s in PageSize.values()) {
            val rb = RadioButton(this).apply { id = View.generateViewId(); text = s.label; tag = s }
            sizeGroup.addView(rb)
            if (s.name == lastSize) rb.isChecked = true
        }
        for (q in Quality.values()) {
            val rb = RadioButton(this).apply { id = View.generateViewId(); text = q.label; tag = q }
            qualityGroup.addView(rb)
            if (q.name == lastQuality) rb.isChecked = true
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Save as PDF")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val size = sizeGroup.findViewById<RadioButton>(sizeGroup.checkedRadioButtonId)?.tag as? PageSize ?: PageSize.A4
                val quality = qualityGroup.findViewById<RadioButton>(qualityGroup.checkedRadioButtonId)?.tag as? Quality ?: Quality.MEDIUM
                prefs.edit()
                    .putString("size", size.name)
                    .putString("quality", quality.name)
                    .putBoolean("margin", margin.isChecked)
                    .apply()
                val layout = layoutGroup.findViewById<RadioButton>(layoutGroup.checkedRadioButtonId)?.tag as? Layout ?: Layout.NORMAL
                savePdf(name.text.toString(), size, quality, margin.isChecked, layout, searchable.isChecked)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private var saving = false

    private fun savePdf(name: String, size: PageSize, quality: Quality, margin: Boolean, layout: Layout, searchable: Boolean) {
        if (saving) return
        saving = true
        val saveBtn = findViewById<View>(R.id.btnSave)
        saveBtn.isEnabled = false
        val images = ScanSession.pages.map { it.page }
        val what = if (searchable) "Creating PDF and reading the text…" else "Creating PDF…"
        showBusy(what, if (images.size == 1) "1 page" else "page 1 of ${images.size}")
        lifecycleScope.launch {
            var problem: String? = null
            val result = withContext(Dispatchers.IO) {
                try {
                    val out = Storage.uniquePdf(this@ScanActivity, name)
                    Storage.writing(out) {
                        PdfTools.imagesToPdf(this@ScanActivity, images, out, size, quality, margin, layout, searchable) { done, total ->
                            if (total > 1) runOnUiThread { busyText?.text = "page ${minOf(done + 1, total)} of $total" }
                        }
                    }
                    val exported = Storage.exportToDownloads(this@ScanActivity, out)
                    Pair(out, exported)
                } catch (e: Throwable) {
                    problem = (e as? PdfTools.UnreadablePage)?.message
                    null
                }
            }
            saving = false
            saveBtn.isEnabled = true
            hideBusy()
            if (result == null) {
                Ui.note(this@ScanActivity, problem ?: "Could not create the PDF", long = true)
                return@launch
            }
            val (file, exported) = result
            ScanSession.reset(this@ScanActivity)
            adapter.notifyDataSetChanged()
            refreshEmpty()
            MaterialAlertDialogBuilder(this@ScanActivity)
                .setTitle("PDF saved")
                .setMessage(
                    file.name + if (exported) "\n\nA copy is in Downloads › Docora." else ""
                )
                .setPositiveButton("Open & sign") { _, _ ->
                    startActivity(PdfEditorActivity.intent(this@ScanActivity, file))
                    finish()
                }
                .setNeutralButton("Share") { _, _ ->
                    Ui.share(this@ScanActivity, file)
                }
                .setNegativeButton("Done") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    inner class PageAdapter : RecyclerView.Adapter<PageAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val label: TextView = v.findViewById(R.id.label)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_page, parent, false))

        override fun getItemCount() = ScanSession.pages.size

        private val thumbs = object : android.util.LruCache<String, android.graphics.Bitmap>(24 * 1024 * 1024) {
            override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.byteCount
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val page = ScanSession.pages[position]
            holder.label.text = "Page ${position + 1}"
            val key = page.page.absolutePath
            holder.thumb.tag = key
            val cached = thumbs.get(key)
            if (cached != null) holder.thumb.setImageBitmap(cached)
            else {
                holder.thumb.setImageDrawable(null)
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) { ImageUtils.thumb(page.page) }
                    if (bmp != null) thumbs.put(key, bmp)
                    if (holder.thumb.tag == key) holder.thumb.setImageBitmap(bmp)
                }
            }
            // tap: open the page (crop, rotate, look, delete are all in there); hold + drag: reorder
            holder.itemView.setOnClickListener { openPreview(holder.bindingAdapterPosition) }
        }
    }
}
