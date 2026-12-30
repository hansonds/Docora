package com.hanson.scansign

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.format.DateFormat
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : BaseActivity() {

    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var count: TextView
    private lateinit var btnResume: MaterialButton
    /** One line in the recent list: a file, plus its "Recently opened" entry when on that tab. */
    private class Row(val file: File, val title: String, val time: Long, val entry: Recents.Entry?)
    private var rows: List<Row> = emptyList()
    private enum class Tab { OPENED, EDITED }
    private var tab = Tab.OPENED
    private val adapter = PdfAdapter()
    private val thumbCache = HashMap<String, Bitmap>()

    private val openPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) {
                // a read-only place (e.g. some cloud apps): keep at least reading
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
            openExternalPdf(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.menu.add(0, 2, 0, "Search").apply { setIcon(R.drawable.ic_search); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS) }
        toolbar.menu.add(0, 3, 1, "Settings").apply { setIcon(R.drawable.ic_settings); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS) }
        toolbar.menu.add(0, 1, 2, "About").apply { setIcon(R.drawable.ic_info); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS) }
        toolbar.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> startActivity(Intent(this, AboutActivity::class.java))
                2 -> toggleSearch()
                3 -> startActivity(Intent(this, SettingsActivity::class.java))
            }
            true
        }

        Ui.limitWidth(findViewById(R.id.content), 720)
        findViewById<View>(R.id.hero).background = Themes.heroBackground(this)
        findViewById<MaterialButton>(R.id.btnScan).apply {
            val c = ContextCompat.getColor(this@MainActivity, Themes.accent(this@MainActivity).hero1)
            setTextColor(c)
            iconTint = ColorStateList.valueOf(c)
        }
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        count = findViewById(R.id.count)
        btnResume = findViewById(R.id.btnResume)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<TextView>(R.id.shareLabel).setTextColor(
            ContextCompat.getColor(this, Themes.accent(this).hero1))
        findViewById<View>(R.id.btnShareHome).apply {
            setOnClickListener { ShareApp.share(this@MainActivity) }
            // a little bounce when the home screen opens
            postDelayed({
                animate().scaleX(1.08f).scaleY(1.08f).setDuration(160).withEndAction {
                    animate().scaleX(1f).scaleY(1f).setDuration(160).withEndAction {
                        animate().scaleX(1.06f).scaleY(1.06f).setDuration(140).withEndAction {
                            animate().scaleX(1f).scaleY(1f).setDuration(200).start()
                        }.start()
                    }.start()
                }.start()
            }, 900)
        }
        findViewById<MaterialButton>(R.id.btnScan).setOnClickListener {
            startActivity(ScanActivity.intent(this, ScanActivity.START_CAMERA))
        }
        tile(R.id.tileOpen, R.drawable.ic_folder, IconTiles.Hue.BLUE, "Open PDF", "View, edit, sign, fill") {
            pickPdf()
        }
        tile(R.id.tileImport, R.drawable.ic_photo, IconTiles.Hue.TEAL, "From photos", "Turn images into PDF") {
            startActivity(ScanActivity.intent(this, ScanActivity.START_GALLERY))
        }
        tile(R.id.tileForm, R.drawable.ic_tools, IconTiles.Hue.ORANGE, "PDF Tools", "Merge, split, compress, OCR…") {
            startActivity(Intent(this, ToolsActivity::class.java))
        }
        tile(R.id.tileSigs, R.drawable.ic_sign, IconTiles.Hue.VIOLET, "Signatures", "Create & manage") {
            startActivity(SignaturesActivity.intent(this, pick = false))
        }
        btnResume.setOnClickListener { startActivity(ScanActivity.intent(this, null)) }
        tab = runCatching { Tab.valueOf(getSharedPreferences("lib", MODE_PRIVATE).getString("tab", Tab.OPENED.name)!!) }.getOrDefault(Tab.OPENED)
        findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.recentTabs).apply {
            check(if (tab == Tab.OPENED) R.id.tabOpened else R.id.tabEdited)
            addOnButtonCheckedListener { _, id, checked ->
                if (!checked) return@addOnButtonCheckedListener
                tab = if (id == R.id.tabOpened) Tab.OPENED else Tab.EDITED
                getSharedPreferences("lib", MODE_PRIVATE).edit().putString("tab", tab.name).apply()
                reload()
            }
        }
        sortBtn = findViewById(R.id.btnSortList)
        sortBtn.setOnClickListener { chooseSort() }
        sort = runCatching { Sort.valueOf(getSharedPreferences("lib", MODE_PRIVATE).getString("sort", Sort.NEWEST.name)!!) }.getOrDefault(Sort.NEWEST)
        sortBtn.text = sort.label
        searchBox = findViewById(R.id.searchBox)
        findViewById<android.widget.EditText>(R.id.search).addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { query = s?.toString().orEmpty(); reload() }
        })

        if (!App.openCvReady) {
            Ui.note(this, "Edge detection engine failed to load — manual cropping still works", long = true)
        }
        if (savedInstanceState == null) handleIncoming(intent)
        if (savedInstanceState == null) CrashReport.offer(this)
    }

    private fun tile(id: Int, icon: Int, hue: IconTiles.Hue, title: String, sub: String, onClick: () -> Unit) {
        val t = findViewById<View>(id)
        IconTiles.feature(t.findViewById(R.id.iconBox), t.findViewById(R.id.icon), icon, hue)
        t.findViewById<TextView>(R.id.title).text = title
        t.findViewById<TextView>(R.id.subtitle).text = sub
        t.setOnClickListener { onClick() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    override fun onResume() {
        super.onResume()
        // an unfinished scan is offered again even after Docora was closed
        ScanSession.restore(this)
        reload()
    }

    /** PDFs opened or shared from other apps go straight to the editor. */
    private fun handleIncoming(i: Intent?) {
        i ?: return
        when (i.action) {
            "com.hanson.scansign.action.SCAN" -> { startActivity(ScanActivity.intent(this, ScanActivity.START_CAMERA)); return }
            "com.hanson.scansign.action.OPEN" -> { pickPdf(); return }
            "com.hanson.scansign.action.TOOLS" -> { startActivity(Intent(this, ToolsActivity::class.java)); return }
        }
        val uri: Uri? = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33)
                i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            else -> null
        }
        if (uri != null) openExternalPdf(uri)
    }

    private fun pickPdf() {
        try { openPdf.launch(arrayOf("application/pdf")) } catch (_: Throwable) { Ui.note(this, "No file picker available on this phone") }
    }

    private fun openExternalPdf(uri: Uri) {
        lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) { Storage.displayName(this@MainActivity, uri) } ?: "document.pdf"
            val f = withContext(Dispatchers.IO) { Storage.copyUriToWork(this@MainActivity, uri, "pdf") }
            if (f == null) {
                Ui.note(this@MainActivity, "Could not open that PDF", long = true)
                return@launch
            }
            startActivity(PdfEditorActivity.intent(this@MainActivity, f, name, uri))
        }
    }

    private enum class Sort(val label: String) { NEWEST("Newest"), OLDEST("Oldest"), NAME("Name"), SIZE("Largest") }
    private var sort = Sort.NEWEST
    private var query = ""
    private lateinit var sortBtn: MaterialButton
    private lateinit var searchBox: View

    private fun toggleSearch() {
        val show = searchBox.visibility != View.VISIBLE
        searchBox.visibility = if (show) View.VISIBLE else View.GONE
        val et = findViewById<android.widget.EditText>(R.id.search)
        if (show) {
            et.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(et, 0)
        } else {
            et.setText("")
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(et.windowToken, 0)
        }
    }

    private fun chooseSort() {
        val opts = Sort.values()
        MaterialAlertDialogBuilder(this)
            .setTitle("Sort by")
            .setSingleChoiceItems(opts.map { it.label as CharSequence }.toTypedArray(), sort.ordinal) { d, w ->
                sort = opts[w]
                getSharedPreferences("lib", MODE_PRIVATE).edit().putString("sort", sort.name).apply()
                sortBtn.text = sort.label
                reload()
                d.dismiss()
            }
            .show()
    }

    private fun reload() {
        val all = when (tab) {
            Tab.OPENED -> Recents.list(this).map { Row(it.file, it.name.removeSuffix(".pdf").removeSuffix(".PDF"), it.time, it) }
            Tab.EDITED -> Storage.listPdfs(this).map { Row(it, it.name.removeSuffix(".pdf"), it.lastModified(), null) }
        }
        val q = query.trim()
        val filtered = if (q.isEmpty()) all else all.filter { it.title.contains(q, ignoreCase = true) }
        rows = when (sort) {
            Sort.NEWEST -> filtered.sortedByDescending { it.time }
            Sort.OLDEST -> filtered.sortedBy { it.time }
            Sort.NAME -> filtered.sortedBy { it.title.lowercase() }
            Sort.SIZE -> filtered.sortedByDescending { it.file.length() }
        }
        adapter.notifyDataSetChanged()
        empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        empty.text = when {
            query.isNotBlank() -> "No files match \"$query\"."
            tab == Tab.OPENED -> "Nothing opened yet.\nPDFs you view — from here, WhatsApp, Gmail or Files — appear here."
            else -> "Nothing edited yet.\nPDFs you scan, sign, edit and save appear here."
        }
        count.text = if (rows.isEmpty()) "" else "${rows.size}"
        val n = ScanSession.pages.size
        btnResume.visibility = if (n > 0) View.VISIBLE else View.GONE
        btnResume.text = "Continue unfinished scan ($n page${if (n == 1) "" else "s"})"
    }

    /** Reopens a "Recently opened" PDF (with its original link when Docora still has access to it). */
    private fun openRecent(e: Recents.Entry) {
        val uri = e.uri?.let { Uri.parse(it) }?.takeIf { u ->
            contentResolver.persistedUriPermissions.any { it.uri == u && it.isReadPermission }
        }
        startActivity(PdfEditorActivity.intent(this, e.file, e.name, uri))
    }

    private fun recentOptions(anchor: View, e: Recents.Entry) {
        AppMenu.show(anchor, listOf(
            AppMenu.Item("Open", R.drawable.ic_folder) { openRecent(e) },
            AppMenu.Item("Share", R.drawable.ic_share) { ShareSheet.show(this, e.file, e.name) },
            AppMenu.Item("Print", R.drawable.ic_print) { Ui.print(this, e.file, e.name) },
            AppMenu.Item("Remove from this list", R.drawable.ic_close) { Recents.remove(this, e.key); reload() },
            AppMenu.Item("Clear all recently opened", R.drawable.ic_clear_all) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Clear recently opened?")
                    .setMessage("Only this list is cleared. Your saved and edited PDFs are not affected.")
                    .setPositiveButton("Clear") { _, _ -> Recents.clear(this); reload() }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        ))
    }

    private fun options(anchor: View, f: File) {
        AppMenu.show(anchor, listOf(
            AppMenu.Item("Open & edit", R.drawable.ic_edit_doc) { startActivity(PdfEditorActivity.intent(this, f)) },
            AppMenu.Item("Share", R.drawable.ic_share) { Ui.share(this, f) },
            AppMenu.Item("Print", R.drawable.ic_print) { Ui.print(this, f) },
            AppMenu.Item("Open in another app", R.drawable.ic_open_new) {
                try {
                    Storage.openPdfExternally(this, f)
                } catch (e: Exception) {
                    Ui.note(this, "No other PDF app installed")
                }
            },
            AppMenu.Item("Rename", R.drawable.ic_rename) { rename(f) },
            AppMenu.Item("Delete", R.drawable.ic_delete, danger = true) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Delete ${f.name}?")
                    .setMessage("The copy in Downloads (if any) is not affected.")
                    .setPositiveButton("Delete") { _, _ -> f.delete(); reload() }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        ))
    }

    private fun rename(f: File) {
        val input = EditText(this).apply {
            setText(f.name.removeSuffix(".pdf"))
            setSelectAllOnFocus(true)
        }
        val box = FrameLayout(this).apply {
            val pad = (22 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 3, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename")
            .setView(box)
            .setPositiveButton("Rename") { _, _ ->
                val target = File(f.parentFile, Storage.cleanName(input.text.toString()) + ".pdf")
                if (target.exists() && target != f) {
                    Ui.note(this, "A file with that name already exists")
                } else {
                    if (target == f) return@setPositiveButton
                    if (f.renameTo(target)) Recents.renamed(this, f, target)
                    else Ui.note(this, "Could not rename this file")
                    reload()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The first page's picture and the number of pages, kept on the phone so the list shows at once next time. */
    private fun pageCountAndThumb(f: File): Pair<Int, Bitmap?> {
        val kept = File(File(cacheDir, "thumbs").apply { mkdirs() }, java.util.UUID.nameUUIDFromBytes(cacheKey(f).toByteArray()).toString())
        try {
            if (kept.length() > 4) java.io.DataInputStream(kept.inputStream().buffered()).use { i ->
                val n = i.readInt()
                val b = android.graphics.BitmapFactory.decodeStream(i)
                if (b != null) { kept.setLastModified(System.currentTimeMillis()); return Pair(n, b) }
            }
        } catch (_: Throwable) {}
        val made = drawThumb(f)
        val b = made.second
        if (b != null) try {
            java.io.DataOutputStream(kept.outputStream().buffered()).use { o -> o.writeInt(made.first); b.compress(Bitmap.CompressFormat.JPEG, 85, o) }
        } catch (_: Throwable) { kept.delete() }
        return made
    }

    /** Two at a time: drawing every file's picture at once would hold up a PDF being opened meanwhile. */
    private val thumbTurn = kotlinx.coroutines.sync.Semaphore(2)

    private fun drawThumb(f: File): Pair<Int, Bitmap?> = try {
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            val r = PdfRenderer(fd)
            try {
                val n = r.pageCount
                if (n == 0) Pair(0, null) else {
                    val page = r.openPage(0)
                    try {
                        val w = 180
                        val h = (w.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
                        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        b.eraseColor(Color.WHITE)
                        page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        Pair(n, b)
                    } finally {
                        page.close()
                    }
                }
            } finally {
                r.close()
            }
        }
    } catch (e: Throwable) {
        Pair(0, null)
    }

    private val pageCounts = HashMap<String, Int>()

    /** Changes when the file is saved over, so an old picture or page count is never shown for it. */
    private fun cacheKey(f: File) = "${f.absolutePath}|${f.lastModified()}|${f.length()}"

    inner class PdfAdapter : RecyclerView.Adapter<PdfAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val name: TextView = v.findViewById(R.id.name)
            val meta: TextView = v.findViewById(R.id.meta)
            val more: View = v.findViewById(R.id.more)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_pdf, parent, false))

        override fun getItemCount() = rows.size

        private fun meta(row: Row): String {
            val f = row.file
            val pages = pageCounts[cacheKey(f)]
            val from = row.entry?.source?.let { "  ·  $it" } ?: ""
            return DateFormat.format("dd MMM yyyy, hh:mm a", row.time).toString() + from +
                "  ·  " + Formatter.formatShortFileSize(this@MainActivity, f.length()) +
                (if (pages != null && pages > 0) "  ·  $pages pg" else "")
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            val f = row.file
            val e = row.entry
            holder.name.text = row.title
            holder.meta.text = meta(row)
            holder.itemView.setOnClickListener {
                if (e != null) openRecent(e) else startActivity(PdfEditorActivity.intent(this@MainActivity, f))
            }
            holder.more.setOnClickListener { if (e != null) recentOptions(it, e) else options(it, f) }
            val key = cacheKey(f)
            holder.thumb.tag = key
            val cached = thumbCache[key]
            if (cached != null) {
                holder.thumb.setImageBitmap(cached)
            } else {
                holder.thumb.setImageDrawable(null)
                lifecycleScope.launch {
                    val (n, bmp) = thumbTurn.withPermit { withContext(Dispatchers.IO) { pageCountAndThumb(f) } }
                    pageCounts[key] = n
                    if (bmp != null) thumbCache[key] = bmp
                    if (holder.thumb.tag == key) {
                        holder.thumb.setImageBitmap(bmp)
                        holder.meta.text = meta(row)
                    }
                }
            }
        }
    }
}
