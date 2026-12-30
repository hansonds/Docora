package com.hanson.scansign

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/** One recognised line of text and where it is in the image (pixels). */
class OcrLine(val text: String, val box: Rect)

/** One recognised word; [lineEnd] = last word of its line. */
class OcrWord(val text: String, val box: Rect, val lineEnd: Boolean)

/** On-device text recognition (Google ML Kit, works offline). Call from a background thread. */
object Ocr {

    enum class Script(val label: String) {
        LATIN("English, German, French, Spanish, Italian & other Latin-script languages"),
        DEVANAGARI("Hindi, Marathi, Nepali (Devanagari)")
    }

    fun script(ctx: Context): Script =
        runCatching { Script.valueOf(Settings.prefs(ctx).getString(Settings.OCR_SCRIPT, Script.LATIN.name)!!) }
            .getOrDefault(Script.LATIN)

    private fun create(s: Script): TextRecognizer = when (s) {
        Script.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        Script.DEVANAGARI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    // the recogniser is kept between pages (starting it takes time) and closed when unused for a while
    private var live: TextRecognizer? = null
    private var liveScript: Script? = null
    private var users = 0
    private val idle = android.os.Handler(android.os.Looper.getMainLooper())
    private val closeIdle = Runnable { synchronized(this) { if (users == 0) { try { live?.close() } catch (_: Throwable) {}; live = null } } }

    private fun <T> using(ctx: Context, block: (TextRecognizer) -> T): T {
        val s = script(ctx)
        val c = synchronized(this) {
            idle.removeCallbacks(closeIdle)
            if (live == null || (liveScript != s && users == 0)) {
                try { live?.close() } catch (_: Throwable) {}
                live = null
                live = create(s); liveScript = s
            }
            users++
            live!!
        }
        try { return block(c) } finally {
            synchronized(this) { users--; if (users == 0) idle.postDelayed(closeIdle, 20_000) }
        }
    }

    /** Recognises text; returns the full text and the individual lines with positions. */
    fun recognize(ctx: Context, bmp: Bitmap): Pair<String, List<OcrLine>> {
        return using(ctx) { c ->
            val result = Tasks.await(c.process(InputImage.fromBitmap(bmp, 0)))
            val lines = ArrayList<OcrLine>()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    if (line.text.isNotBlank()) lines.add(OcrLine(line.text, box))
                }
            }
            Pair(result.text, lines)
        }
    }

    /** Words with positions, in reading order (for selecting text on a page). */
    fun words(ctx: Context, bmp: Bitmap): List<OcrWord> {
        return using(ctx) { c ->
            val result = Tasks.await(c.process(InputImage.fromBitmap(bmp, 0)))
            val out = ArrayList<OcrWord>()
            for (block in result.textBlocks) for (line in block.lines) {
                val els = line.elements
                els.forEachIndexed { i, e ->
                    val box = e.boundingBox ?: return@forEachIndexed
                    out.add(OcrWord(e.text, box, i == els.size - 1))
                }
            }
            out
        }
    }
}
