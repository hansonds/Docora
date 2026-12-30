package com.hanson.scansign

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Copying and sharing text of any length. Android passes at most about 1 MB between apps (shared by
 * everything the app is sending) and closes the app when a text is bigger, so long text goes as a file.
 */
object ShareText {

    /** Longer than this (characters) is shared as a .txt file. Far below the limit, as the text can be sent twice. */
    private const val MAX_INLINE = 50_000

    fun copy(a: AppCompatActivity, label: String, text: String): Boolean {
        val ok = try {
            (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
            true
        } catch (_: Throwable) { false }
        if (!ok) Ui.note(a, "This text is too long to copy. Use Share instead: it's sent as a file.", long = true)
        return ok
    }

    fun share(a: AppCompatActivity, name: String, text: String, title: String) {
        if (text.length <= MAX_INLINE) {
            try {
                a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
                }, title))
                return
            } catch (_: Throwable) {}   // send it as a file instead
        }
        a.lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) {
                    val dir = File(a.cacheDir, "share/${System.nanoTime()}").apply { mkdirs() }
                    File(dir, Storage.cleanName(name) + ".txt").apply { writeText(text) }
                }
                a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, Storage.uriFor(a, f))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, title))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                Ui.note(a, "Could not share the text", long = true)
            }
        }
    }
}
