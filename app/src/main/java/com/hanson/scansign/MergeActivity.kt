package com.hanson.scansign

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Lists the PDFs to merge; drag to reorder, add or remove, then merge. */
class MergeActivity : BaseActivity() {

    companion object {
        private const val EXTRA_FILES = "files"
        private const val EXTRA_NAMES = "names"

        fun intent(ctx: Context, files: List<File>, names: List<String>) =
            Intent(ctx, MergeActivity::class.java)
                .putExtra(EXTRA_FILES, files.map { it.absolutePath }.toTypedArray())
                .putExtra(EXTRA_NAMES, names.toTypedArray())
    }

    private class Entry(val file: File, val name: String) {
        var pages = -1
        var thumb: Bitmap? = null
        var error = false
    }

    private val entries = ArrayList<Entry>()
    private val adapter = Adapter()
    private lateinit var touch: ItemTouchHelper
    private lateinit var summary: TextView
    private lateinit var mergeBtn: MaterialButton

    /** The file picker is open: a second tap on "Add" doesn't open another one. */
    private var picking = false
    private val addMore = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> picking = false; add(uris) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_merge)
        val tb = findViewById<MaterialToolbar>(R.id.toolbar)
        tb.setNavigationOnClickListener { finish() }
        tb.menu.add(0, 1, 0, "More options").setIcon(R.drawable.ic_more).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        tb.setOnMenuItemClickListener { item: MenuItem ->
            AppMenu.show(tb.findViewById(item.itemId) ?: tb, listOf(
                AppMenu.Item("Reverse order", R.drawable.ic_swap_vert) { entries.reverse(); adapter.notifyDataSetChanged() },
                AppMenu.Item("Sort by name", R.drawable.ic_sort) { entries.sortBy { it.name.lowercase() }; adapter.notifyDataSetChanged() }
            ))
            true
        }
        summary = findViewById(R.id.summary)
        mergeBtn = findViewById(R.id.btnMerge)

        val list = findViewById<RecyclerView>(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        Ui.limitWidth(list, 720)
        touch = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun onMove(rv: RecyclerView, a: RecyclerView.ViewHolder, b: RecyclerView.ViewHolder): Boolean {
                val from = a.bindingAdapterPosition; val to = b.bindingAdapterPosition
                if (from < 0 || to < 0) return false
                entries.add(to, entries.removeAt(from))
                adapter.notifyItemMoved(from, to)
                return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                adapter.notifyDataSetChanged()
            }
        })
        touch.attachToRecyclerView(list)

        for (id in intArrayOf(R.id.btnAdd, R.id.btnAddBig)) findViewById<MaterialButton>(id).setOnClickListener {
            if (picking) return@setOnClickListener
            picking = true
            try { addMore.launch(arrayOf("application/pdf")) } catch (_: Throwable) { picking = false }
        }
        IconTiles.feature(findViewById(R.id.emptyIconBox), findViewById(R.id.emptyIcon), R.drawable.ic_merge, IconTiles.Hue.TEAL)
        findViewById<View>(R.id.emptyIconBox).background = IconTiles.gradient(this, IconTiles.Hue.TEAL.top, IconTiles.Hue.TEAL.bottom, 28f)
        mergeBtn.setOnClickListener { askName() }

        // files added or moved here are kept if Android rebuilds this screen
        val files = savedInstanceState?.getStringArray(EXTRA_FILES) ?: intent.getStringArrayExtra(EXTRA_FILES) ?: emptyArray()
        val names = savedInstanceState?.getStringArray(EXTRA_NAMES) ?: intent.getStringArrayExtra(EXTRA_NAMES) ?: emptyArray()
        files.forEachIndexed { i, p -> entries.add(Entry(File(p), names.getOrElse(i) { File(p).name })) }
        adapter.notifyDataSetChanged()
        loadDetails()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(EXTRA_FILES, entries.map { it.file.absolutePath }.toTypedArray())
        outState.putStringArray(EXTRA_NAMES, entries.map { it.name }.toTypedArray())
    }

    private fun add(uris: List<Uri>) {
        if (uris.isEmpty()) return
        lifecycleScope.launch(Ui.guard(this)) {
            val added = withContext(Dispatchers.IO) {
                uris.mapNotNull { u ->
                    val f = Storage.copyUriToWork(this@MergeActivity, u, "pdf") ?: return@mapNotNull null
                    Entry(f, Storage.displayName(this@MergeActivity, u) ?: "document.pdf")
                }
            }
            entries.addAll(added)
            if (added.size < uris.size) Ui.toast(this@MergeActivity, "${uris.size - added.size} file(s) couldn't be opened")
            adapter.notifyDataSetChanged()
            loadDetails()
        }
    }

    private fun loadDetails() {
        updateSummary()
        lifecycleScope.launch {
            for (e in entries.filter { it.pages < 0 && !it.error }) {
                withContext(Dispatchers.IO) {
                    try {
                        ParcelFileDescriptor.open(e.file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                            PdfRenderer(fd).use { r ->
                                e.pages = r.pageCount
                                if (r.pageCount > 0) {
                                    val p = r.openPage(0)
                                    val w = 120
                                    val h = (w.toFloat() * p.height / p.width).toInt().coerceAtLeast(1)
                                    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                    b.eraseColor(Color.WHITE)
                                    p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    p.close()
                                    e.thumb = b
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        // password-protected or damaged: PDFBox may still be able to merge it
                        e.error = true
                        e.pages = try { PdfTools.pageCount(e.file) } catch (x: Throwable) { -1 }
                    }
                }
                adapter.notifyDataSetChanged()
                updateSummary()
            }
        }
    }

    private fun updateSummary() {
        val pages = entries.sumOf { maxOf(0, it.pages) }
        val size = entries.sumOf { it.file.length() }
        summary.text = "${entries.size} files · $pages pages · ${Formatter.formatShortFileSize(this, size)}"
        mergeBtn.text = "Merge ${entries.size} files"
        mergeBtn.isEnabled = entries.size >= 2
        // nothing chosen yet: a friendly start instead of an empty list
        val none = entries.isEmpty()
        findViewById<View>(R.id.emptyBox).visibility = if (none) View.VISIBLE else View.GONE
        for (id in intArrayOf(R.id.summary, R.id.orderHint, R.id.list, R.id.bottomBar))
            findViewById<View>(id).visibility = if (none) View.GONE else View.VISIBLE
        findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(1)?.isVisible = entries.size > 1
    }

    private fun askName() {
        if (entries.size < 2) { Ui.toast(this, "Add at least two PDFs"); return }
        val et = EditText(this).apply {
            setText(entries.first().name.removeSuffix(".pdf").removeSuffix(".PDF") + "_merged")
            setSelectAllOnFocus(true)
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "File name"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Name the merged PDF")
            .setView(Ui.padded(this, et))
            .setPositiveButton("Merge") { _, _ -> merge(Storage.cleanName(et.text.toString())) }
            .setNegativeButton("Cancel", null)
            .show()
        et.requestFocus()
    }

    private fun merge(name: String) {
        val files = entries.map { it.file }
        Ui.runJob(this, "Merging", {
            val out = Storage.uniquePdf(this, name)
            Storage.writing(out) { PdfTools.merge(files, it) }
            Pair(out, Storage.exportToDownloads(this, out))
        }) { (out, exported) -> Ui.showSaved(this, out, exported) }
    }

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val handle: View = v.findViewById(R.id.handle)
            val num: TextView = v.findViewById(R.id.num)
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val name: TextView = v.findViewById(R.id.name)
            val meta: TextView = v.findViewById(R.id.meta)
            val remove: View = v.findViewById(R.id.remove)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_merge, parent, false))

        override fun getItemCount() = entries.size

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(h: VH, position: Int) {
            val e = entries[position]
            h.num.text = "${position + 1}"
            h.name.text = e.name
            val size = Formatter.formatShortFileSize(this@MergeActivity, e.file.length())
            h.meta.text = when {
                e.pages > 0 -> "${e.pages} page${if (e.pages == 1) "" else "s"} · $size"
                e.error -> "Protected or damaged · $size"
                else -> size
            }
            h.thumb.setImageBitmap(e.thumb)
            h.handle.setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) touch.startDrag(h)
                false
            }
            h.remove.setOnClickListener {
                val i = h.bindingAdapterPosition
                if (i in entries.indices) {
                    entries.removeAt(i)
                    notifyDataSetChanged()
                    updateSummary()
                }
            }
        }
    }
}
