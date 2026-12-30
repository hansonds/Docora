package com.hanson.scansign

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationPopup
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDCheckBox
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDChoice
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDComboBox
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDRadioButton
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDSignatureField
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDTextField
import java.io.File
import kotlin.math.max
import kotlin.math.min

/** Page box + rotation; converts between displayed coordinates (top-left origin) and PDF user space. */
data class PageGeom(val llx: Float, val lly: Float, val w: Float, val h: Float, val rot: Int) {
    val dispW: Float get() = if (rot == 90 || rot == 270) h else w
    val dispH: Float get() = if (rot == 90 || rot == 270) w else h

    /** Displayed (u, v; v downward, in points) -> PDF user space (x, y; y upward). */
    fun toUser(u: Float, v: Float): PointF = when (rot) {
        90 -> PointF(llx + v, lly + u)
        180 -> PointF(llx + w - u, lly + v)
        270 -> PointF(llx + w - v, lly + h - u)
        else -> PointF(llx + u, lly + h - v)
    }

    /** PDF user space -> displayed coordinates. */
    fun toDisp(x: Float, y: Float): PointF = when (rot) {
        90 -> PointF(y - lly, x - llx)
        180 -> PointF(llx + w - x, y - lly)
        270 -> PointF(lly + h - y, llx + w - x)
        else -> PointF(x - llx, lly + h - y)
    }

    /** A user-space rectangle as fractions (0..1) of the displayed page. */
    fun userRectToFrac(x1: Float, y1: Float, x2: Float, y2: Float): RectF {
        val a = toDisp(x1, y1)
        val b = toDisp(x2, y2)
        return RectF(
            min(a.x, b.x) / dispW, min(a.y, b.y) / dispH,
            max(a.x, b.x) / dispW, max(a.y, b.y) / dispH
        )
    }
}

enum class TextFont(val label: String) { SANS("Sans"), SERIF("Serif"), MONO("Mono") }

/** Style bits for part of a text. */
object Style { const val BOLD = 1; const val ITALIC = 2; const val UNDERLINE = 4 }

/** Style of part of replaced text: characters [start, end) of its text get exactly [flags]. */
class StyleMark(val start: Int, val end: Int, val flags: Int)

/** How lines sit in their box. JUSTIFY stretches every line but the last; JUSTIFY_ALL stretches all. */
enum class TextAlign(val label: String) { LEFT("Left"), CENTER("Centre"), RIGHT("Right"), JUSTIFY("Justify"), JUSTIFY_ALL("Justify") }

/** Something the user added on top of a page. Positions are fractions of the displayed page (top-left origin). */
sealed class EditItem {
    abstract val page: Int
    abstract var fx: Float
    abstract var fy: Float
    abstract fun copy(): EditItem
}

/** Rotation of an item (only signatures / images and text / stamps can rotate). */
var EditItem.rotationDeg: Float
    get() = when (this) { is SignatureItem -> rotation; is TextItem -> rotation; else -> 0f }
    set(v) {
        val n = ((v % 360f) + 360f) % 360f
        when (this) { is SignatureItem -> rotation = n; is TextItem -> rotation = n; else -> {} }
    }

val EditItem.canRotate: Boolean get() = this is SignatureItem || this is TextItem

/** A picture on the page: a signature (transparent PNG) or any photo / image. */
class SignatureItem(
    override val page: Int,
    val file: File,
    override var fx: Float,
    override var fy: Float,
    var fw: Float,
    var fh: Float,
    /** Clockwise rotation in degrees, around the item's centre. */
    var rotation: Float = 0f,
    /** The signature as saved (before any colour change). */
    val original: File = file,
    /** Ink colour chosen for this signature on the page. */
    val ink: InkColor = InkColor.ORIGINAL
) : EditItem() {
    override fun copy() = SignatureItem(page, file, fx, fy, fw, fh, rotation, original, ink)
}

open class TextItem(
    override val page: Int,
    var text: String,
    var color: Int,
    var sizePt: Float,
    var bold: Boolean,
    var font: TextFont,
    override var fx: Float,
    override var fy: Float,
    /** Draw a rounded frame around the text (stamps). */
    var boxed: Boolean = false,
    /** Clockwise rotation in degrees, around the item's centre. */
    var rotation: Float = 0f,
    /** Distance between lines, as a multiple of the font size. */
    var lineGap: Float = TextRender.LINE,
    /** Letter width (1 = normal); lets a stand-in font match the original's spacing. */
    var scaleX: Float = 1f,
    var italic: Boolean = false,
    var align: TextAlign = TextAlign.LEFT
) : EditItem() {
    override fun copy(): EditItem = TextItem(page, text, color, sizePt, bold, font, fx, fy, boxed, rotation, lineGap, scaleX, italic, align)
}

/**
 * Edit PDF (beta): text that replaces original words. [cover] (page fractions) hides the old text
 * with [coverColor]; the new text is drawn on top and can be moved / restyled like any text.
 */
class ReplacedText(
    page: Int, text: String, color: Int, sizePt: Float, bold: Boolean, font: TextFont,
    fx: Float, fy: Float, lineGap: Float,
    val cover: RectF,
    val coverColor: Int,
    scaleX: Float = 1f,
    /** Width (points) the text wraps at, so it stays inside the original column. */
    var wrapPt: Float = 0f,
    /** The words as typed (before wrapping into lines). */
    var plain: String = text,
    /** The PDF's own font: used when saving if it has every letter typed. */
    var origFont: String? = null
) : TextItem(page, text, color, sizePt, bold, font, fx, fy, false, 0f, lineGap, scaleX) {
    /** Size factor so a stand-in font's capitals are as tall as the original's (1 = same). */
    var glyphScale = 1f
    /** Width (points) lines break at, so untouched lines break where they did (0 = [wrapPt]). */
    var breakPt = 0f
    /** First-line indent of a paragraph, in points. */
    var indentPt = 0f
    /** Words or parts styled differently from the rest (bold / italic / underline). */
    var marks: List<StyleMark> = emptyList()

    override fun copy(): EditItem = ReplacedText(page, text, color, sizePt, bold, font, fx, fy, lineGap, RectF(cover), coverColor, scaleX, wrapPt, plain, origFont).also {
        it.glyphScale = glyphScale
        it.breakPt = breakPt
        it.indentPt = indentPt
        it.marks = marks
        it.rotation = rotation
        it.italic = italic
        it.align = align
    }
}

/** One freehand pen / highlighter stroke. Points are page fractions. */
class InkItem(
    override val page: Int,
    val points: MutableList<PointF>,
    var color: Int,
    var widthPt: Float,
    /** 1 = pen, < 1 = highlighter. */
    var alpha: Float
) : EditItem() {
    override var fx: Float
        get() = points.minOfOrNull { it.x } ?: 0f
        set(v) { val d = v - fx; points.forEach { it.x += d } }
    override var fy: Float
        get() = points.minOfOrNull { it.y } ?: 0f
        set(v) { val d = v - fy; points.forEach { it.y += d } }
    override fun copy() = InkItem(page, points.map { PointF(it.x, it.y) }.toMutableList(), color, widthPt, alpha)
}

enum class ShapeKind(val label: String) {
    RECT("Box"), ELLIPSE("Circle"), LINE("Line"), ARROW("Arrow"), WHITEOUT("Whiteout"), HIGHLIGHT("Highlight box"),
    /** Solid box in [ShapeItem.color]: hides deleted text / pictures. */
    FILL("Cover"),
    /** Black out (redaction): on save the page is flattened so what's underneath is really removed. */
    REDACT("Black out")
}

/**
 * A shape. For RECT / ELLIPSE / WHITEOUT / HIGHLIGHT the box is (fx, fy, fw, fh).
 * For LINE / ARROW it runs from (fx, fy) to (fx + fw, fy + fh) (fw / fh may be negative).
 */
class ShapeItem(
    override val page: Int,
    val kind: ShapeKind,
    override var fx: Float,
    override var fy: Float,
    var fw: Float,
    var fh: Float,
    var color: Int,
    var widthPt: Float
) : EditItem() {
    override fun copy() = ShapeItem(page, kind, fx, fy, fw, fh, color, widthPt)
    val isLine: Boolean get() = kind == ShapeKind.LINE || kind == ShapeKind.ARROW
}

enum class FieldType { TEXT, CHECKBOX, RADIO, CHOICE, SIGNATURE }

/** One fillable field of the PDF form. */
class FormField(
    val name: String,
    val type: FieldType,
    val label: String,
    val multiline: Boolean,
    val readOnly: Boolean,
    val optionsDisplay: List<String>,
    val optionsExport: List<String>,
    val editableChoice: Boolean,
    val original: String,
    var value: String
) {
    val changed: Boolean get() = value != original
}

/** Where a field appears on a page. [onValue] is the "checked" state name for checkboxes / radio buttons. */
class FormWidget(val field: FormField, val page: Int, val rect: RectF, val onValue: String?)

/** A clickable area on a page (page fractions): a web / mail / phone address, or a page of this document. */
class PdfLink(val rect: RectF, val uri: String?, val page: Int)

class OpenedPdf(
    /** File that PDFBox edits and saves from (decrypted / repaired copy if needed). */
    val file: File,
    /** File shown on screen: same as [file], or a copy with form values and annotations drawn into the pages. */
    val displayFile: File,
    /** True when existing form values are already visible in [displayFile]. */
    val valuesBaked: Boolean,
    val geoms: List<PageGeom>,
    val fields: List<FormField>,
    val widgets: List<FormWidget>,
    val editable: Boolean,
    /** Shown straight away while the full version (forms, editing) is prepared in the background. */
    val preliminary: Boolean = false,
    /** Links of each page. */
    val links: Map<Int, List<PdfLink>> = emptyMap()
) {
    fun withGeoms(g: List<PageGeom>) = OpenedPdf(file, displayFile, valuesBaked, g, fields, widgets, editable, preliminary, links)
}

sealed class OpenResult {
    class Ok(val pdf: OpenedPdf) : OpenResult()
    object NeedPassword : OpenResult()
    object WrongPassword : OpenResult()
    class Error(val message: String) : OpenResult()
}

object PdfOpener {

    fun memory(): MemoryUsageSetting = MemoryUsageSetting.setupMixed(48L * 1024 * 1024)

    /** Above this many pages the reader opens instantly and prepares editing in the background. */
    const val QUICK_PAGES = 150
    private const val QUICK_BYTES = 3L * 1024 * 1024
    /** Links of a long document are only looked up in files up to this size (it means reading the whole file). */
    const val LINKS_BYTES = 60L * 1024 * 1024

    /**
     * Instant view of a long document with the phone's own PDF renderer (no parsing): every page is
     * assumed to be the size of page 1 until the full open has measured them. Null when not worth it.
     */
    fun quickOpen(src: File): OpenedPdf? = try {
        // smaller documents too when the file is large (scans, photos): reading all of it first takes seconds
        ParcelFileDescriptor.open(src, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { r ->
                val n = r.pageCount
                if (n < QUICK_PAGES && (n < 2 || src.length() < QUICK_BYTES)) return null
                val p = r.openPage(0)
                val g = try { PageGeom(0f, 0f, p.width.toFloat().coerceAtLeast(1f), p.height.toFloat().coerceAtLeast(1f), 0) } finally { p.close() }
                OpenedPdf(src, src, false, List(n) { g }, emptyList(), emptyList(), editable = false, preliminary = true)
            }
        }
    } catch (e: Throwable) {
        null   // password-protected or unusual: use the normal open
    }

    /** The real size of every page (the quick view assumes they're all like page 1). Null if it can't be read. */
    suspend fun measure(src: File): List<PageGeom>? = try {
        ParcelFileDescriptor.open(src, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { r ->
                val out = ArrayList<PageGeom>(r.pageCount)
                for (i in 0 until r.pageCount) {
                    // give way now and then: only one thread at a time can use Android's PDF engine
                    if (i % 8 == 7) kotlinx.coroutines.delay(4)
                    val p = r.openPage(i)
                    try { out.add(PageGeom(0f, 0f, p.width.toFloat().coerceAtLeast(1f), p.height.toFloat().coerceAtLeast(1f), 0)) } finally { p.close() }
                }
                out
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }

    /** All links of the document. [geoms] = the page sizes of the same document. */
    fun readLinks(doc: PDDocument, geoms: List<PageGeom> = readGeoms(doc)): Map<Int, List<PdfLink>> {
        val out = HashMap<Int, List<PdfLink>>()
        var pageIndex: java.util.IdentityHashMap<COSDictionary, Int>? = null
        fun indexOf(p: com.tom_roush.pdfbox.pdmodel.PDPage): Int {
            val m = pageIndex ?: java.util.IdentityHashMap<COSDictionary, Int>().also { map ->
                var i = 0
                for (pg in doc.pages) map[pg.cosObject] = i++
                pageIndex = map
            }
            return m[p.cosObject] ?: -1
        }
        fun pageOf(d: com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDDestination?): Int {
            val pd = when (d) {
                is com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination -> d
                is com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDNamedDestination -> doc.documentCatalog.findNamedDestinationPage(d)
                else -> null
            } ?: return -1
            return pd.page?.let { indexOf(it) } ?: pd.pageNumber
        }
        var i = -1
        for (page in doc.pages) {
            i++
            val g = geoms.getOrNull(i) ?: break
            val annots = try { page.annotations } catch (_: Throwable) { continue }
            val list = ArrayList<PdfLink>()
            for (a in annots) {
                if (a !is PDAnnotationLink || a.isHidden) continue
                try {
                    val r = a.rectangle ?: continue
                    val frac = g.userRectToFrac(r.lowerLeftX, r.lowerLeftY, r.upperRightX, r.upperRightY)
                    val act = a.action
                    val uri = (act as? com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI)?.uri?.trim()?.takeIf { it.isNotEmpty() }
                    val target = if (uri != null) -1 else pageOf(
                        (act as? com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo)?.destination ?: if (act == null) a.destination else null)
                    if (uri != null || target in geoms.indices) list.add(PdfLink(frac, uri, target))
                } catch (_: Throwable) {}
            }
            if (list.isNotEmpty()) out[i] = list
        }
        return out
    }

    /** Opens any PDF: handles passwords, encryption and damaged files. Call off the main thread. */
    fun open(ctx: Context, src: File, password: String?): OpenResult {
        var renderFile = src
        var geoms: List<PageGeom>? = null
        var fields: List<FormField> = emptyList()
        var widgets: List<FormWidget> = emptyList()
        var links: Map<Int, List<PdfLink>> = emptyMap()
        var editable = true
        var displayFile: File? = null
        var valuesBaked = false

        try {
            PDDocument.load(src, password ?: "", memory()).use { doc ->
                if (doc.isEncrypted) {
                    // remove the security so it can be displayed and edited
                    doc.setAllSecurityToBeRemoved(true)
                    val dec = Storage.newWorkFile(ctx, "pdf")
                    doc.save(dec)
                    renderFile = dec
                }
                val pageGeoms = readGeoms(doc)
                geoms = pageGeoms
                val (f, w) = readForm(doc, pageGeoms)
                fields = f
                widgets = w
                links = try { readLinks(doc, pageGeoms) } catch (_: Throwable) { emptyMap() }
                // Android's renderer doesn't draw form values or annotations: bake them into a display copy.
                // (Not for very long books without forms: rewriting thousands of pages takes too long.)
                if (fields.isNotEmpty() || (doc.numberOfPages <= 500 && hasVisibleAnnotations(doc))) {
                    try {
                        valuesBaked = bake(doc)
                        val disp = Storage.newWorkFile(ctx, "pdf")
                        doc.save(disp)
                        displayFile = disp
                    } catch (e: Throwable) {
                        displayFile = null
                        valuesBaked = false
                    }
                }
            }
        } catch (e: InvalidPasswordException) {
            return if (password == null) OpenResult.NeedPassword else OpenResult.WrongPassword
        } catch (e: Throwable) {
            // PDFBox could not parse it; maybe the viewer still can
            editable = false
        }

        // make sure the system renderer can display it; if not, let PDFBox rewrite (repair) it
        if (!canRender(renderFile)) {
            if (!editable) return OpenResult.Error("This file is damaged or is not a PDF.")
            try {
                val repaired = Storage.newWorkFile(ctx, "pdf")
                PDDocument.load(renderFile, password ?: "", memory()).use { doc ->
                    doc.setAllSecurityToBeRemoved(true)
                    doc.save(repaired)
                }
                if (!canRender(repaired)) return OpenResult.Error("This PDF can't be displayed.")
                renderFile = repaired
            } catch (e: Throwable) {
                return OpenResult.Error("This PDF can't be displayed.")
            }
        }

        val g = geoms ?: rendererGeoms(renderFile) ?: return OpenResult.Error("This PDF has no pages.")
        if (g.isEmpty()) return OpenResult.Error("This PDF has no pages.")
        var disp = displayFile ?: renderFile
        if (disp != renderFile && !canRender(disp)) { disp = renderFile; valuesBaked = false }
        return OpenResult.Ok(OpenedPdf(renderFile, disp, valuesBaked, g, fields, widgets, editable, links = links))
    }

    private fun skipAnnot(a: PDAnnotation): Boolean =
        a is PDAnnotationWidget || a is PDAnnotationLink || a is PDAnnotationPopup || a.isHidden || a.isNoView

    private fun hasVisibleAnnotations(doc: PDDocument): Boolean {
        for (page in doc.pages) {
            val annots = try { page.annotations } catch (e: Throwable) { continue }
            if (annots.any { !skipAnnot(it) && it.normalAppearanceStream != null }) return true
        }
        return false
    }

    /**
     * Draws form fields (with their current values) and other annotations into the page content.
     * Only used for the on-screen copy. Returns true if form values were baked in.
     */
    private fun bake(doc: PDDocument): Boolean {
        var formOk = false
        val form = doc.documentCatalog.acroForm
        if (form != null) {
            try { form.refreshAppearances() } catch (_: Throwable) {}
            formOk = try {
                form.flatten(form.fieldTree.toList(), true)
                true
            } catch (e: Throwable) {
                false
            }
        }
        for (page in doc.pages) bakeAnnotations(doc, page, widgetsToo = false)
        return formOk
    }

    /** Draws a page's comments, stamps and markings (and form boxes, if [widgetsToo]) into its content. */
    fun bakeAnnotations(doc: PDDocument, page: com.tom_roush.pdfbox.pdmodel.PDPage, widgetsToo: Boolean) {
        val annots = try { page.annotations } catch (e: Throwable) { return }
        val draw = annots.filter {
            (!skipAnnot(it) || (widgetsToo && it is PDAnnotationWidget && !it.isHidden && !it.isNoView)) && it.normalAppearanceStream != null
        }
        if (draw.isEmpty()) return
        try {
            PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                for (a in draw) drawAppearance(cs, a)
            }
        } catch (_: Throwable) {}
    }

    /** Places an annotation's appearance stream into its rectangle (same maths viewers use). */
    private fun drawAppearance(cs: PDPageContentStream, a: PDAnnotation) {
        val ap = a.normalAppearanceStream ?: return
        val rect = a.rectangle ?: return
        val bbox = ap.bBox ?: return
        val m = ap.matrix
        val xs = FloatArray(4)
        val ys = FloatArray(4)
        val corners = arrayOf(
            floatArrayOf(bbox.lowerLeftX, bbox.lowerLeftY), floatArrayOf(bbox.upperRightX, bbox.lowerLeftY),
            floatArrayOf(bbox.upperRightX, bbox.upperRightY), floatArrayOf(bbox.lowerLeftX, bbox.upperRightY)
        )
        for (i in 0..3) {
            val p = m.transformPoint(corners[i][0], corners[i][1])
            xs[i] = p.x; ys[i] = p.y
        }
        val bx = xs.min(); val by = ys.min()
        val bw = xs.max() - bx; val bh = ys.max() - by
        if (bw <= 0f || bh <= 0f) return
        val sx = rect.width / bw
        val sy = rect.height / bh
        cs.saveGraphicsState()
        cs.transform(com.tom_roush.pdfbox.util.Matrix(sx, 0f, 0f, sy, rect.lowerLeftX - bx * sx, rect.lowerLeftY - by * sy))
        cs.drawForm(ap)
        cs.restoreGraphicsState()
    }

    private fun canRender(f: File): Boolean = try {
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { it.pageCount > 0 }
        }
    } catch (e: Throwable) {
        false
    }

    private fun rendererGeoms(f: File): List<PageGeom>? = try {
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { r ->
                (0 until r.pageCount).map { i ->
                    val p = r.openPage(i)
                    try { PageGeom(0f, 0f, p.width.toFloat(), p.height.toFloat(), 0) } finally { p.close() }
                }
            }
        }
    } catch (e: Throwable) {
        null
    }

    private fun readGeoms(doc: PDDocument): List<PageGeom> {
        val out = ArrayList<PageGeom>(doc.numberOfPages)
        for (page in doc.pages) {
            val box = page.cropBox
            val rot = ((page.rotation % 360) + 360) % 360
            out.add(PageGeom(box.lowerLeftX, box.lowerLeftY, box.width.coerceAtLeast(1f), box.height.coerceAtLeast(1f), rot))
        }
        return out
    }

    private fun readForm(doc: PDDocument, geoms: List<PageGeom>): Pair<List<FormField>, List<FormWidget>> {
        val form = doc.documentCatalog.acroForm ?: return Pair(emptyList(), emptyList())
        val fields = ArrayList<FormField>()
        val widgets = ArrayList<FormWidget>()
        var annotPageIndex: HashMap<COSDictionary, Int>? = null
        var pageTable: java.util.IdentityHashMap<COSDictionary, Int>? = null

        fun pageOf(w: PDAnnotationWidget): Int {
            val p = w.page
            if (p != null) {
                // looked up in a table: searching the whole document for each field made big forms slow to open
                val t = pageTable ?: java.util.IdentityHashMap<COSDictionary, Int>().also { map ->
                    var i = 0
                    for (pg in doc.pages) map[pg.cosObject] = i++
                    pageTable = map
                }
                t[p.cosObject]?.let { return it }
            }
            // widget without /P: build an index once
            val idx = annotPageIndex ?: HashMap<COSDictionary, Int>().also { map ->
                var i = 0
                for (pg in doc.pages) {
                    try { pg.annotations.forEach { a -> map[a.cosObject] = i } } catch (_: Exception) {}
                    i++
                }
                annotPageIndex = map
            }
            return idx[w.cosObject] ?: -1
        }

        for (f in form.fieldTree) {
            try {
                val type = when (f) {
                    is PDTextField -> FieldType.TEXT
                    is PDCheckBox -> FieldType.CHECKBOX
                    is PDRadioButton -> FieldType.RADIO
                    is PDChoice -> FieldType.CHOICE
                    is PDSignatureField -> FieldType.SIGNATURE
                    else -> null
                } ?: continue
                val ws = f.widgets ?: continue
                if (ws.isEmpty()) continue
                val value = when (f) {
                    is PDCheckBox -> f.value ?: "Off"
                    is PDRadioButton -> f.value ?: "Off"
                    is PDChoice -> f.value?.firstOrNull() ?: ""
                    is PDSignatureField -> ""
                    else -> f.valueAsString ?: ""
                }
                val display = if (f is PDChoice) safe { f.optionsDisplayValues } ?: emptyList() else emptyList()
                val export = if (f is PDChoice) safe { f.optionsExportValues } ?: emptyList() else emptyList()
                val field = FormField(
                    name = f.fullyQualifiedName,
                    type = type,
                    label = (f.alternateFieldName ?: f.partialName ?: f.fullyQualifiedName).trim(),
                    multiline = f is PDTextField && f.isMultiline,
                    readOnly = f.isReadOnly,
                    optionsDisplay = display,
                    optionsExport = export,
                    editableChoice = f is PDComboBox && f.isEdit,
                    original = value,
                    value = value
                )
                var added = false
                for (w in ws) {
                    val pi = pageOf(w)
                    if (pi !in geoms.indices) continue
                    val r = w.rectangle ?: continue
                    val frac = geoms[pi].userRectToFrac(r.lowerLeftX, r.lowerLeftY, r.upperRightX, r.upperRightY)
                    if (frac.width() <= 0f || frac.height() <= 0f) continue
                    val on = if (type == FieldType.CHECKBOX || type == FieldType.RADIO) onStateOf(w) else null
                    widgets.add(FormWidget(field, pi, frac, on))
                    added = true
                }
                if (added) fields.add(field)
            } catch (_: Throwable) {
                // skip fields we can't understand
            }
        }
        return Pair(fields, widgets)
    }

    /** The appearance state name that means "on" for a checkbox / radio widget. */
    private fun onStateOf(w: PDAnnotationWidget): String? = try {
        val n = w.appearance?.normalAppearance
        if (n != null && n.isSubDictionary) {
            n.subDictionary.keys.map { it.name }.firstOrNull { it != "Off" }
        } else null
    } catch (e: Throwable) {
        null
    } ?: "Yes"

    private inline fun <T> safe(block: () -> T): T? = try { block() } catch (e: Throwable) { null }
}
