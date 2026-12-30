package com.hanson.scansign

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale

/**
 * On-device translation (Google ML Kit). Each language is a separate download of about 30 MB;
 * after that, translating works offline and the text never leaves the phone.
 * Every function that waits is blocking: call it from a background thread.
 */
object Translator {

    class Lang(val code: String, val name: String)

    /** Rough download size of one language (shown to the user). */
    const val MODEL_MB = 30

    /** All languages that can be translated, sorted by name. */
    val all: List<Lang> by lazy {
        TranslateLanguage.getAllLanguages().map { Lang(it, name(it)) }.sortedBy { it.name }
    }

    /** Language name in the phone's language, e.g. "Hindi", "German". */
    fun name(code: String): String {
        val n = Locale(code).getDisplayLanguage(Locale.getDefault())
        return if (n.isBlank() || n == code) code.uppercase() else n.replaceFirstChar { it.titlecase(Locale.getDefault()) }
    }

    /** English is built into every translation, so it never needs downloading. */
    fun builtIn(code: String) = code == TranslateLanguage.ENGLISH

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("translate", Context.MODE_PRIVATE)

    /** Download only on Wi-Fi (user setting). */
    fun wifiOnly(ctx: Context) = prefs(ctx).getBoolean("wifi_only", false)
    fun setWifiOnly(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("wifi_only", on).apply()

    /** The language people usually translate into (remembered), else the phone's language, else English. */
    fun defaultTarget(ctx: Context): String {
        prefs(ctx).getString("to", null)?.let { return it }
        val phone = TranslateLanguage.fromLanguageTag(Locale.getDefault().language)
        return phone ?: TranslateLanguage.ENGLISH
    }
    fun rememberTarget(ctx: Context, code: String) = prefs(ctx).edit().putString("to", code).apply()

    private fun conditions(ctx: Context) = DownloadConditions.Builder().apply { if (wifiOnly(ctx)) requireWifi() }.build()

    /** Languages already on the phone (English always counts). */
    fun downloaded(): Set<String> {
        val models = Tasks.await(RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java))
        return models.map { it.language }.toSet() + TranslateLanguage.ENGLISH
    }

    /** How to clear the phone's Download Manager — the fix that most often helps when downloads stay waiting. */
    const val CLEAR_DM = "Settings › Apps › ⋮ (or filter) › Show system apps › Download Manager › Storage › Clear data (Clear storage), then restart the phone"

    /** Everything worth trying when a language won't download, most helpful first. */
    val REMEDIES = listOf(
        "Clear the Download Manager: $CLEAR_DM. This removes stuck downloads; your files stay.",
        "Use normal Wi-Fi from a router instead of mobile data or another phone's hotspot. Or open the Wi-Fi's settings and set \"Metered network\" to \"Treat as unmetered\".",
        "Restart the phone, open Docora straight away and try again.",
        "Make sure Download Manager is switched on (same place in Settings › Apps).",
        "Docora's battery use: Settings › Apps › Docora › Battery › Unrestricted. Also check Settings › Battery › Background usage limits: Docora must not be a sleeping app.",
        "Turn off Data saver and Battery saver for a moment (or allow Docora in them).",
        "Turn off VPN, ad-blocker apps and Private DNS for a moment — some block Google downloads.",
        "Free up storage: each language needs about 100 MB free while it installs.",
        "Set the date and time to automatic — a wrong clock makes secure downloads fail.",
        "Try another network (other Wi-Fi or mobile data) — some office, school and hotel networks block downloads."
    )

    /** A download that can't go on, with the reason in plain words (shown to the user). */
    class DownloadProblem(message: String, val fix: android.content.Intent? = null, val fixLabel: String = "Open settings") : Exception(message)

    /** Downloads running right now (so leftovers from earlier tries can be cleared safely when it's 0). */
    private val active = java.util.concurrent.atomic.AtomicInteger(0)

    private fun appSettings(ctx: Context) = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        android.net.Uri.parse("package:${ctx.packageName}"))

    /**
     * Finds out why the phone isn't letting a download run, checking the usual causes one by
     * one, and gives the setting that fixes it. [dl] = what the Download Manager said.
     */
    /**
     * Tries a tiny download through the phone's Download Manager (a few hundred bytes from Google)
     * to see whether it runs downloads for Docora at all.
     */
    private fun downloadManagerTest(ctx: Context): String {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? android.app.DownloadManager ?: return "no Download Manager"
        var id = -1L
        try {
            val req = android.app.DownloadManager.Request(android.net.Uri.parse("https://dl.google.com/robots.txt"))
                .setTitle("Docora connection test")
                .setDestinationInExternalFilesDir(ctx, null, "dm-test.txt")
            id = dm.enqueue(req)
            val until = System.currentTimeMillis() + 20_000
            var st = android.app.DownloadManager.STATUS_PENDING
            while (System.currentTimeMillis() < until) {
                Thread.sleep(800)
                dm.query(android.app.DownloadManager.Query().setFilterById(id))?.use { c ->
                    if (c.moveToFirst()) st = c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS))
                }
                if (st == android.app.DownloadManager.STATUS_SUCCESSFUL || st == android.app.DownloadManager.STATUS_FAILED) break
            }
            return when (st) {
                android.app.DownloadManager.STATUS_SUCCESSFUL -> "test ok"
                android.app.DownloadManager.STATUS_FAILED -> "test failed"
                android.app.DownloadManager.STATUS_RUNNING -> "test slow"
                android.app.DownloadManager.STATUS_PAUSED -> "test paused"
                else -> "test pending"
            }
        } catch (e: Throwable) {
            return "test error"
        } finally {
            if (id >= 0) try { dm.remove(id) } catch (_: Throwable) {}
        }
    }

    private fun diagnose(ctx: Context, dl: String): DownloadProblem {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val net = try { cm?.activeNetwork } catch (_: Throwable) { null }
        val caps = try { net?.let { cm?.getNetworkCapabilities(it) } } catch (_: Throwable) { null }
        val link = try { net?.let { cm?.getLinkProperties(it) } } catch (_: Throwable) { null }
        val kind = when {
            caps == null -> "offline"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            else -> "other network"
        } + (if (caps != null && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) " (metered)" else "") +
            (if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true) " + VPN" else "") +
            ((if (android.os.Build.VERSION.SDK_INT >= 28) link?.privateDnsServerName else null)?.let { " · DNS $it" } ?: "")
        val maxMobile = try { android.app.DownloadManager.getMaxBytesOverMobile(ctx) } catch (_: Throwable) { null }
        val recMobile = try { android.app.DownloadManager.getRecommendedMaxBytesOverMobile(ctx) } catch (_: Throwable) { null }
        val limits = listOfNotNull(maxMobile?.let { "max ${mb(it)} MB" }, recMobile?.let { "rec ${mb(it)} MB" }).joinToString(" ")
            .let { if (it.isEmpty()) "" else " · mobile limit $it" }
        var details = "\n\nDetails: $dl · $kind$limits · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
        // 1. no internet at all
        if (caps == null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET))
            return DownloadProblem("Your phone isn't connected to the internet right now. Connect to Wi-Fi or mobile data and try again.$details",
                android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS), "Open network settings")
        // 2. Google's download server can't be reached (VPN, ad-blocker, Private DNS, office/school Wi-Fi)
        val reach = try {
            val c = java.net.URL("https://dl.google.com/").openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 8000; c.requestMethod = "HEAD"
            try { c.responseCode in 100..599 } finally { c.disconnect() }
        } catch (_: Throwable) { false }
        if (!reach) {
            val dns = if (android.os.Build.VERSION.SDK_INT >= 28) link?.privateDnsServerName else null
            val vpn = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
            val who = listOfNotNull(
                dns?.let { "Private DNS (\"$it\")" },
                if (vpn) "a VPN or ad-blocker app" else null
            ).joinToString(" or ").ifEmpty { "this network (some office, school or hotel Wi-Fi block it), a VPN, an ad-blocker or Private DNS" }
            return DownloadProblem("Your phone can't reach Google's download server (dl.google.com). It's being blocked by $who. " +
                "Turn that off for a moment (or try other Wi-Fi / mobile data), then try again.$details",
                android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS), "Open network settings")
        }
        // 3. battery "Restricted" for Docora: Android delays its downloads
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val restricted = (android.os.Build.VERSION.SDK_INT >= 28 && am?.isBackgroundRestricted == true) ||
            (android.os.Build.VERSION.SDK_INT >= 30 && try {
                (ctx.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager).appStandbyBucket >=
                    android.app.usage.UsageStatsManager.STANDBY_BUCKET_RESTRICTED
            } catch (_: Throwable) { false })
        if (restricted)
            return DownloadProblem("Docora's battery use is set to \"Restricted\" (or Docora is a sleeping app), so Android holds back its downloads. " +
                "Open Docora's settings › Battery › choose \"Unrestricted\" or \"Optimized\", then try again.$details",
                appSettings(ctx), "Open Docora settings")
        // 4. Data saver on a metered network (mobile data or a phone hotspot)
        val metered = !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        if (metered && cm?.restrictBackgroundStatus == android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)
            return DownloadProblem("Data saver is on and this connection counts as mobile data (a hotspot does too), so downloads are held back. " +
                "Allow Docora to use data while Data saver is on (or connect to normal Wi-Fi), then try again.$details",
                android.content.Intent(android.provider.Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS,
                    android.net.Uri.parse("package:${ctx.packageName}")), "Allow Docora")
        // 5. battery saver
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (pm?.isPowerSaveMode == true)
            return DownloadProblem("Battery saver is on, which can pause downloads. Turn it off for a moment, then try again.$details",
                android.content.Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS), "Battery saver settings")
        // the phone's Download Manager: does it run any download for Docora?
        val test = downloadManagerTest(ctx)
        val clear = "$CLEAR_DM"
        details = details.replace("\n\nDetails: ", "\n\nDetails: $test · ")
        if (test == "test pending" || test == "test error")
            return DownloadProblem("The phone's Download Manager isn't running any downloads for Docora right now (even a tiny test file stayed waiting). " +
                "This usually happens when old downloads are stuck in its list. Fix: $clear, then try again. " +
                "(This only clears the download list — your files stay.)$details",
                android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$DM_PACKAGE")),
                "Open Download Manager")
        // 6. a metered connection (mobile data, or Wi-Fi from a phone hotspot): some phones keep big downloads queued
        if (metered)
            return DownloadProblem("This connection counts as metered (mobile data, or Wi-Fi from a phone's hotspot), and this phone keeps " +
                "large downloads waiting on metered connections. Connect to a normal Wi-Fi router, or open this Wi-Fi's settings and set " +
                "\"Metered network\" to \"Treat as unmetered\", then try again.$details",
                android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS), "Open Wi-Fi settings")
        // 7. small downloads work, the large language file doesn't start
        return DownloadProblem("Small downloads work, but the phone's Download Manager is holding back the large language file (about 30 MB). " +
            "Fix: $clear, then try again. (This only clears the download list — your files stay.)$details",
            android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$DM_PACKAGE")),
            "Open Download Manager")
    }

    private const val DM_PACKAGE = "com.android.providers.downloads"

    /** True when the phone's Download Manager (which fetches the language files) is switched off. */
    fun downloadManagerOff(ctx: Context): Boolean = try {
        when (ctx.packageManager.getApplicationEnabledSetting(DM_PACKAGE)) {
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> true
            else -> false
        }
    } catch (_: Throwable) { false }

    /** Where the language files' downloads are: bytes so far / total, and why they wait (if they do). */
    private class Dl(val done: Long, val total: Long, val status: Int, val reason: Int)

    /** The language downloads of this app that haven't finished (Docora itself never uses the Download Manager). */
    private fun pending(ctx: Context): List<Pair<Long, Dl>> {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? android.app.DownloadManager ?: return emptyList()
        val out = ArrayList<Pair<Long, Dl>>()
        try {
            dm.query(android.app.DownloadManager.Query().setFilterByStatus(
                android.app.DownloadManager.STATUS_PENDING or android.app.DownloadManager.STATUS_RUNNING or android.app.DownloadManager.STATUS_PAUSED
            ))?.use { c ->
                val id = c.getColumnIndex(android.app.DownloadManager.COLUMN_ID)
                val so = c.getColumnIndex(android.app.DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val tot = c.getColumnIndex(android.app.DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val st = c.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS)
                val rs = c.getColumnIndex(android.app.DownloadManager.COLUMN_REASON)
                while (c.moveToNext()) out.add(c.getLong(id) to Dl(c.getLong(so), c.getLong(tot), c.getInt(st), c.getInt(rs)))
            }
        } catch (_: Throwable) {}
        return out
    }

    /** Cancels language downloads that are stuck waiting, so a new try starts fresh. */
    fun cancelStuck(ctx: Context) {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? android.app.DownloadManager ?: return
        val ids = pending(ctx).map { it.first }
        if (ids.isNotEmpty()) try { dm.remove(*ids.toLongArray()) } catch (_: Throwable) {}
    }

    private fun mb(b: Long) = if (b <= 0) "0" else String.format(Locale.US, "%.1f", b / 1048576.0)

    /**
     * Downloads a language and reports what is happening ([status], e.g. "12.3 of 30.1 MB" or
     * "Waiting for Wi-Fi…"). Gives up with a [DownloadProblem] explaining why when the download
     * can't start or stops moving, instead of waiting forever.
     */
    fun download(ctx: Context, code: String, status: ((String) -> Unit)? = null, keepGoing: () -> Boolean = { true }) {
        if (builtIn(code)) return
        if (downloadManagerOff(ctx)) throw DownloadProblem(
            "Your phone's Download Manager is turned off, and the language files are downloaded through it. " +
                "Turn it on (Settings › Apps › Download Manager › Enable), then try again.",
            android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$DM_PACKAGE")),
            "Open Download Manager")
        // the zip and its unpacked files need room (about 30 + 40 MB, plus a margin)
        val free = try { ctx.noBackupFilesDir.usableSpace } catch (_: Throwable) { Long.MAX_VALUE }
        if (free < 100L * 1024 * 1024) throw DownloadProblem(
            "Not enough free storage: a language needs about 100 MB while it installs, and only ${mb(free)} MB is free. " +
                "Delete some photos, videos or apps, then try again.",
            android.content.Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS), "Open storage")
        // leftovers from earlier tries (also older app versions) can block new downloads: clear them first
        if (active.get() == 0) cancelStuck(ctx)
        active.incrementAndGet()
        try { downloadNow(ctx, code, status, keepGoing) } finally { active.decrementAndGet() }
    }

    private fun downloadNow(ctx: Context, code: String, status: ((String) -> Unit)?, keepGoing: () -> Boolean) {
        val task = RemoteModelManager.getInstance().download(TranslateRemoteModel.Builder(code).build(), conditions(ctx))
        val start = System.currentTimeMillis()
        var lastBytes = -1L
        var lastMove = start
        var wifiSince = 0L
        var lastState = "no download queued"
        while (!task.isComplete) {
            Thread.sleep(700)
            if (!keepGoing()) throw DownloadProblem("Cancelled.")
            val now = System.currentTimeMillis()
            val dls = pending(ctx).map { it.second }
            val bytes = dls.sumOf { it.done.coerceAtLeast(0) }
            val total = dls.sumOf { it.total.coerceAtLeast(0) }
            if (bytes != lastBytes) { lastBytes = bytes; lastMove = now }
            val paused = dls.firstOrNull { it.status == android.app.DownloadManager.STATUS_PAUSED }
            lastState = if (dls.isEmpty()) "no download queued" else dls.joinToString { d ->
                val st = when (d.status) {
                    android.app.DownloadManager.STATUS_PENDING -> "pending"; android.app.DownloadManager.STATUS_RUNNING -> "running"
                    android.app.DownloadManager.STATUS_PAUSED -> "paused(${d.reason})"; else -> "status ${d.status}"
                }
                "$st, ${mb(d.done)} MB"
            }
            val msg = when {
                paused?.reason == android.app.DownloadManager.PAUSED_QUEUED_FOR_WIFI -> {
                    if (wifiSince == 0L) wifiSince = now
                    "Waiting for Wi-Fi…"
                }
                paused?.reason == android.app.DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "Waiting for the internet…"
                paused?.reason == android.app.DownloadManager.PAUSED_WAITING_TO_RETRY -> "Connection problem — trying again…"
                dls.any { it.status == android.app.DownloadManager.STATUS_RUNNING } && total > 0 -> "${mb(bytes)} of ${mb(total)} MB"
                dls.isNotEmpty() -> "Starting the download…"
                else -> "Preparing…"
            }
            if (paused?.reason != android.app.DownloadManager.PAUSED_QUEUED_FOR_WIFI) wifiSince = 0L
            status?.invoke(msg)
            // the phone keeps large downloads for Wi-Fi: say so instead of waiting silently
            if (wifiSince != 0L && now - wifiSince > 15_000) throw DownloadProblem(
                "This phone only allows large downloads on Wi-Fi, so the language is waiting for Wi-Fi. " +
                    "Connect to Wi-Fi and try again (or it will finish by itself once Wi-Fi is on).")
            // nothing has moved for a while: find out why
            if (now - lastMove > 60_000) {
                status?.invoke("Checking why it doesn't start…")
                cancelStuck(ctx)
                throw diagnose(ctx, lastState)
            }
        }
        if (!task.isSuccessful) {
            val e = task.exception
            if (wifiOnly(ctx)) throw DownloadProblem("Couldn't download — connect to Wi-Fi, or turn off \"Download only on Wi-Fi\" in Manage languages.")
            throw diagnose(ctx, "failed: ${e?.message ?: "unknown error"}")
        }
    }

    fun delete(code: String) {
        if (builtIn(code)) return
        Tasks.await(RemoteModelManager.getInstance().deleteDownloadedModel(TranslateRemoteModel.Builder(code).build()))
    }

    /** A detected language ([code] = null when unsure) and how sure the detector is (0..1). */
    class Guess(val code: String?, val confidence: Float)

    /** Which supported language [text] is written in, or null if unsure / not translatable. */
    fun detect(text: String): String? = detectPage(text.split('\n')).code

    /** Language of each text (null = unsure). */
    fun detectAll(texts: List<String?>): List<String?> = guessAll(texts).map { it.code }

    /**
     * Language of each text, from the detector's candidates checked against the writing system
     * actually used (so Devanagari is never taken for English, Cyrillic for Spanish, …).
     */
    fun guessAll(texts: List<String?>): List<Guess> {
        // if the detector can't start, the writing system alone decides
        val client = try {
            LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.05f).build())
        } catch (_: Throwable) { null }
        try {
            return texts.map { t ->
                if (t.isNullOrBlank() || t.count { it.isLetter() } < 2) return@map Guess(null, 0f)
                val script = Scripts.of(t)
                val cands = if (client == null) emptyList() else try {
                    Tasks.await(client.identifyPossibleLanguages(t.take(2000)))
                        .mapNotNull { c ->
                            val tag = c.languageTag
                            if (tag == "und" || tag.endsWith("-Latn")) null   // romanised Hindi etc. can't be translated
                            else TranslateLanguage.fromLanguageTag(tag)?.let { Guess(it, c.confidence) }
                        }
                } catch (_: Throwable) { emptyList() }
                val fits = cands.filter { Scripts.fits(it.code!!, script) }
                fits.maxByOrNull { it.confidence }
                    ?: Scripts.defaultFor(script)?.let { Guess(it, 0.6f) }
                    ?: Guess(null, 0f)
            }
        } finally {
            try { client?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Language of a whole page or selection: every paragraph votes, weighted by its length and how
     * sure the detector is (better than detecting one long mixed text).
     */
    fun detectPage(texts: List<String?>): Guess {
        val guesses = guessAll(texts)
        val votes = HashMap<String, Float>()
        var total = 0f
        texts.forEachIndexed { i, t ->
            val g = guesses[i]
            val w = (t?.count { it.isLetter() } ?: 0).toFloat()
            total += w
            if (g.code != null) votes[g.code] = (votes[g.code] ?: 0f) + w * g.confidence
        }
        val best = votes.maxByOrNull { it.value } ?: return Guess(null, 0f)
        return Guess(best.key, if (total > 0) (best.value / total).coerceIn(0f, 1f) else 0f)
    }

    /** Name of the language of [text] when its writing system can't be translated on the phone (e.g. Malayalam), else null. */
    fun unsupportedScript(text: String): String? = Scripts.unsupportedName(Scripts.of(text))

    /** Writing systems: which languages can be written in each. */
    private object Scripts {
        private val sets: Map<Character.UnicodeScript, List<String>> = mapOf(
            Character.UnicodeScript.DEVANAGARI to listOf("hi", "mr"),
            Character.UnicodeScript.BENGALI to listOf("bn"),
            Character.UnicodeScript.GUJARATI to listOf("gu"),
            Character.UnicodeScript.TAMIL to listOf("ta"),
            Character.UnicodeScript.TELUGU to listOf("te"),
            Character.UnicodeScript.KANNADA to listOf("kn"),
            Character.UnicodeScript.ARABIC to listOf("ar", "fa", "ur"),
            Character.UnicodeScript.HEBREW to listOf("he"),
            Character.UnicodeScript.CYRILLIC to listOf("ru", "uk", "be", "bg", "mk"),
            Character.UnicodeScript.GREEK to listOf("el"),
            Character.UnicodeScript.THAI to listOf("th"),
            Character.UnicodeScript.HANGUL to listOf("ko"),
            Character.UnicodeScript.HIRAGANA to listOf("ja"),
            Character.UnicodeScript.KATAKANA to listOf("ja"),
            Character.UnicodeScript.HAN to listOf("zh", "ja"),
            Character.UnicodeScript.GEORGIAN to listOf("ka")
        )
        private val unsupported = mapOf(
            Character.UnicodeScript.MALAYALAM to "Malayalam",
            Character.UnicodeScript.GURMUKHI to "Punjabi",
            Character.UnicodeScript.ORIYA to "Odia",
            Character.UnicodeScript.SINHALA to "Sinhala",
            Character.UnicodeScript.MYANMAR to "Burmese",
            Character.UnicodeScript.KHMER to "Khmer",
            Character.UnicodeScript.ETHIOPIC to "Amharic",
            Character.UnicodeScript.LAO to "Lao",
            Character.UnicodeScript.ARMENIAN to "Armenian",
            Character.UnicodeScript.TIBETAN to "Tibetan"
        )
        private val nonLatin: Set<String> = sets.values.flatten().toSet()

        /** The main writing system of the text's letters. Kana anywhere means Japanese. */
        fun of(t: String): Character.UnicodeScript {
            val count = HashMap<Character.UnicodeScript, Int>()
            var i = 0
            while (i < t.length) {
                val cp = t.codePointAt(i)
                if (Character.isLetter(cp)) {
                    val sc = try { Character.UnicodeScript.of(cp) } catch (_: Throwable) { Character.UnicodeScript.UNKNOWN }
                    count[sc] = (count[sc] ?: 0) + 1
                }
                i += Character.charCount(cp)
            }
            val kana = (count[Character.UnicodeScript.HIRAGANA] ?: 0) + (count[Character.UnicodeScript.KATAKANA] ?: 0)
            if (kana > 0 && kana * 10 >= count.values.sum()) return Character.UnicodeScript.HIRAGANA
            return count.maxByOrNull { it.value }?.key ?: Character.UnicodeScript.UNKNOWN
        }

        fun fits(code: String, sc: Character.UnicodeScript): Boolean = when (sc) {
            Character.UnicodeScript.LATIN -> code !in nonLatin
            Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> code == "ja"
            in sets -> code in sets.getValue(sc)
            else -> true
        }

        fun defaultFor(sc: Character.UnicodeScript): String? = when (sc) {
            Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> "ja"
            else -> sets[sc]?.firstOrNull()
        }?.let { TranslateLanguage.fromLanguageTag(it) }

        fun unsupportedName(sc: Character.UnicodeScript): String? = unsupported[sc]
    }

    /**
     * Translates [text] from [from] to [to], sentence by sentence (short pieces are translated
     * more completely). The languages must already be downloaded.
     */
    fun translate(text: String, from: String, to: String, progress: ((Int, Int) -> Unit)? = null): String =
        Session().use { it.translate(text, from, to) }

    /** Translates many texts (null entries stay null). */
    fun translateAll(texts: List<String?>, from: String, to: String): List<String?> =
        Session().use { s -> texts.map { t -> if (t.isNullOrBlank()) null else s.translate(t, from, to) } }

    /**
     * Keeps translators open between calls and remembers what was already translated, so paging
     * through a document is fast. Close it when done.
     */
    class Session : java.io.Closeable {
        private val clients = HashMap<String, com.google.mlkit.nl.translate.Translator>()
        private val memo = HashMap<String, String>()

        @Synchronized
        private fun client(from: String, to: String) = clients.getOrPut("$from>$to") {
            Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
        }

        fun translate(text: String, from: String, to: String): String {
            if (from == to || text.isBlank()) return text
            val key = "$from>$to>$text"
            synchronized(memo) { memo[key] }?.let { return it }
            val c = client(from, to)
            val prep = Case.prepare(text)
            fun run(src: String) = pieces(src).joinToString("") { p ->
                if (p.isBlank() || p.none { it.isLetter() }) p
                else {
                    val lead = p.takeWhile { it.isWhitespace() }
                    val trail = p.takeLastWhile { it.isWhitespace() }
                    // keep bullets and list numbers ("•", "1.", "(a)") exactly as they are
                    val body = p.trim()
                    val mark = BULLET.find(body)?.value.orEmpty()
                    val rest = body.substring(mark.length)
                    lead + mark + (if (rest.none { it.isLetter() }) rest else Tasks.await(c.translate(rest))) + trail
                }
            }
            var out = run(prep.text)
            // came back unchanged (often names-like words): try again in lower case
            if (out.trim().equals(prep.text.trim(), ignoreCase = true) && prep.text.any { it.isUpperCase() }) {
                val again = run(prep.text.lowercase())
                if (!again.trim().equals(prep.text.trim(), ignoreCase = true)) out = again
            }
            out = prep.restore(out)
            synchronized(memo) { if (memo.size > 4000) memo.clear(); memo[key] = out }
            return out
        }

        @Synchronized
        override fun close() {
            for (c in clients.values) try { c.close() } catch (_: Throwable) {}
            clients.clear()
        }
    }

    /**
     * The translator leaves ALL-CAPS and Title-Case words alone (it takes them for names), so
     * such text is translated in sentence case and turned back into capitals afterwards.
     */
    private object Case {
        class Prepared(val text: String, private val upper: Boolean) {
            fun restore(s: String) = if (upper) s.uppercase() else s
        }

        fun prepare(t: String): Prepared {
            val cased = t.filter { it.isUpperCase() || it.isLowerCase() }
            if (cased.length < 4) return Prepared(t, false)
            val ups = cased.count { it.isUpperCase() }
            if (ups >= cased.length * 0.8f) return Prepared(sentence(t.lowercase()), true)
            val words = t.split(Regex("\\s+")).filter { it.length >= 3 && it[0].isLetter() }
            if (words.size >= 3 && words.count { it[0].isUpperCase() } >= words.size * 0.75f && ups < cased.length * 0.5f)
                return Prepared(sentence(t.lowercase()), false)
            return Prepared(t, false)
        }

        private fun sentence(s: String): String {
            val sb = StringBuilder(s)
            var cap = true
            for (i in sb.indices) {
                val ch = sb[i]
                if (cap && ch.isLetter()) { sb.setCharAt(i, ch.uppercaseChar()); cap = false }
                else if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') cap = true
            }
            return sb.toString()
        }
    }

    private val BULLET = Regex("^(?:[•●○◦▪▫■□‣⁃∙·*\\-–—]|\\(?\\d{1,3}[.)]|\\(?[a-zA-Z][.)]|[ivxIVX]{1,4}[.)])\\s+")

    /**
     * Joins the line breaks that only come from the page's width (copied or extracted PDF text)
     * back into whole sentences, which translate much better. Paragraphs, list items and short
     * lines (headings, addresses) keep their own lines.
     */
    fun reflow(text: String): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        if (lines.size < 2) return text
        val width = lines.map { it.trim().length }.sorted().let { it[(it.size * 3) / 4] }
        val sb = StringBuilder()
        var prev = ""
        for (raw in lines) {
            val line = raw.trim()
            when {
                sb.isEmpty() -> sb.append(line)
                line.isEmpty() || prev.isEmpty() -> sb.append('\n').append(line)
                BULLET.containsMatchIn(line) -> sb.append('\n').append(line)
                prev.endsWith("-") && line[0].isLowerCase() -> { sb.setLength(sb.length - 1); sb.append(line) }
                prev.length < width * 0.6f || prev.last() in ".!?:;।。" -> sb.append('\n').append(line)
                else -> sb.append(' ').append(line)
            }
            prev = line
        }
        return sb.toString()
    }

    /** Splits text into sentences (at most ~400 characters each), keeping all spaces and line breaks. */
    private fun pieces(text: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            sb.append(ch)
            val end = (ch == '.' || ch == '!' || ch == '?' || ch == '\u0964' || ch == '\u3002' || ch == ';') &&
                (i + 1 >= text.length || text[i + 1].isWhitespace())
            if (ch == '\n' || (end && sb.length >= 25) || (sb.length >= 400 && ch.isWhitespace())) {
                out.add(sb.toString()); sb.setLength(0)
            }
            i++
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }
}
