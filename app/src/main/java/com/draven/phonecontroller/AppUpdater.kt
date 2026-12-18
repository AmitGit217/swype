package com.draven.phonecontroller

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 1-tap in-app updater over GitHub Releases. Pure [HttpURLConnection], no paid services.
 * Checks at most every [CHECK_EVERY_MS], downloads the APK into the app cache, and opens the system
 * install sheet through [UpdateFileProvider]. Silent when up to date or offline.
 */
object AppUpdater {
    private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L
    private const val PREFS = "updater"
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<() -> Unit>()

    @Volatile var ui = UpdateChecker.Ui()
        private set
    @Volatile private var checking = false
    private var apkFile: File? = null

    fun addListener(l: () -> Unit) { if (l !in listeners) listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun set(next: UpdateChecker.Ui) { if (next != ui) { ui = next; main.post { listeners.toList().forEach { it() } } } }
    private fun send(e: UpdateChecker.Event) = main.post { set(UpdateChecker.reduce(ui, e)) }

    fun currentVersion(c: Context): UpdateChecker.Version? = try {
        UpdateChecker.parseVersion(c.packageManager.getPackageInfo(c.packageName, 0).versionName)
    } catch (_: Exception) { null }

    /** Quiet background check. Failures (offline, rate limit) leave the pill hidden. */
    fun check(c: Context, force: Boolean = false) {
        val app = c.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong("last_check", 0L) < CHECK_EVERY_MS && ui.phase != UpdateChecker.Phase.HIDDEN) return
        if (checking) return
        checking = true
        Thread {
            try {
                val current = currentVersion(app)
                val release = fetchNewest()
                prefs.edit().putLong("last_check", now).apply()
                val newer = release?.takeIf { UpdateChecker.isNewer(it.version, current) }
                pendingRelease = newer
                // A finished download of this same version is still installable.
                val cached = newer?.let { cachedApk(app, it) }
                main.post {
                    if (cached != null && ui.phase == UpdateChecker.Phase.HIDDEN) {
                        apkFile = cached
                        ui = UpdateChecker.Ui(UpdateChecker.Phase.READY, newer.version, 100)
                        listeners.toList().forEach { it() }
                    } else set(UpdateChecker.reduce(ui, UpdateChecker.Event.Checked(newer?.version)))
                }
            } catch (_: Exception) {
                // offline: stay as we are
            } finally { checking = false }
        }.start()
    }

    @Volatile private var pendingRelease: UpdateChecker.Release? = null

    private fun fetchNewest(): UpdateChecker.Release? {
        val latest = UpdateChecker.parseRelease(get(UpdateChecker.LATEST_URL))
        if (latest != null) return latest
        return UpdateChecker.newestInList(get(UpdateChecker.RELEASES_URL))
    }

    private fun open(url: String): HttpURLConnection {
        var u = url
        repeat(6) {
            val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000; readTimeout = 20_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Swype-Updater")
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: throw IOException("redirect without location")
                conn.disconnect()
                u = URL(URL(u), loc).toString()
                if (!u.startsWith("https://")) throw IOException("insecure redirect")
            } else {
                if (code != 200) { conn.disconnect(); throw IOException("HTTP $code") }
                return conn
            }
        }
        throw IOException("too many redirects")
    }

    private fun get(url: String): String = open(url).let { c ->
        try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
    }

    private fun dir(c: Context) = File(c.cacheDir, "updates").apply { mkdirs() }
    private fun apkName(v: UpdateChecker.Version) = "Swype-$v.apk"
    private fun cachedApk(c: Context, r: UpdateChecker.Release): File? =
        File(dir(c), apkName(r.version)).takeIf { it.isFile && it.length() > 0 && (r.size <= 0 || it.length() == r.size) }

    /** One tap on the pill. */
    fun tap(c: Context) {
        when (ui.phase) {
            UpdateChecker.Phase.AVAILABLE, UpdateChecker.Phase.ERROR -> download(c)
            UpdateChecker.Phase.READY, UpdateChecker.Phase.NEEDS_PERMISSION -> install(c)
            else -> {}
        }
    }

    private fun download(c: Context) {
        val app = c.applicationContext
        val release = pendingRelease ?: return
        set(UpdateChecker.reduce(ui, UpdateChecker.Event.Tap))
        Thread {
            try {
                cachedApk(app, release)?.let { apkFile = it; send(UpdateChecker.Event.Downloaded); main.post { install(app) }; return@Thread }
                val out = File(dir(app), apkName(release.version))
                val part = File(dir(app), apkName(release.version) + ".part")
                // Drop stale downloads of other versions.
                dir(app).listFiles()?.forEach { if (it.name != out.name && it.name != part.name) it.delete() }
                val conn = open(release.apkUrl)
                try {
                    val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.size
                    var done = 0L
                    var lastPct = -2
                    conn.inputStream.use { input ->
                        part.outputStream().use { o ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                o.write(buf, 0, n); done += n
                                val pct = if (total > 0) ((done * 100) / total).toInt() else -1
                                if (pct != lastPct) { lastPct = pct; send(UpdateChecker.Event.Progress(pct)) }
                            }
                        }
                    }
                    if (release.size > 0 && part.length() != release.size) throw IOException("size mismatch")
                } finally { conn.disconnect() }
                if (!looksLikeApk(part)) throw IOException("not an APK")
                out.delete()
                if (!part.renameTo(out)) throw IOException("rename failed")
                apkFile = out
                send(UpdateChecker.Event.Downloaded)
                main.post { install(app) }
            } catch (_: Exception) {
                send(UpdateChecker.Event.Failed)
            }
        }.start()
    }

    private fun looksLikeApk(f: File): Boolean = try {
        f.inputStream().use { val b = ByteArray(2); it.read(b) == 2 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte() }
    } catch (_: Exception) { false }

    fun canInstall(c: Context) = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    /** Opens Android's install sheet. If "install unknown apps" is off for Swype, asks for that first. */
    fun install(c: Context) {
        val f = apkFile ?: return
        if (!canInstall(c)) {
            set(UpdateChecker.reduce(ui, UpdateChecker.Event.NeedsPermission))
            try {
                c.startActivity(
                    Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) { }
            return
        }
        try {
            val uri = Uri.parse("content://" + c.packageName + ".updates/" + f.name)
            c.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            set(ui.copy(phase = UpdateChecker.Phase.ERROR))
        }
    }

    /** Back from the "install unknown apps" screen or the install sheet. */
    fun onResume(c: Context) {
        if (ui.phase == UpdateChecker.Phase.NEEDS_PERMISSION && canInstall(c)) {
            set(UpdateChecker.reduce(ui, UpdateChecker.Event.PermissionGranted))
            install(c)
        }
        val cur = currentVersion(c)
        val v = ui.version
        if (v != null && cur != null && cur >= v) {
            set(UpdateChecker.reduce(ui, UpdateChecker.Event.Installed))
            dir(c).listFiles()?.forEach { it.delete() }
        }
    }
}

/** Minimal read-only provider that hands a downloaded update APK to the system installer (no AndroidX needed). */
class UpdateFileProvider : ContentProvider() {
    private fun fileFor(uri: Uri): File {
        val name = uri.lastPathSegment ?: throw FileNotFoundException("no name")
        if (!name.matches(Regex("""Swype-[0-9.]+\.apk"""))) throw FileNotFoundException("bad name")
        val ctx = context ?: throw FileNotFoundException("no context")
        return File(File(ctx.cacheDir, "updates"), name).takeIf { it.isFile } ?: throw FileNotFoundException(name)
    }

    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only")
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri) = "application/vnd.android.package-archive"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val f = fileFor(uri)
        val cols = projection ?: arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)
        val m = android.database.MatrixCursor(cols)
        m.addRow(cols.map { when (it) { android.provider.OpenableColumns.DISPLAY_NAME -> f.name; android.provider.OpenableColumns.SIZE -> f.length(); else -> null } })
        return m
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
