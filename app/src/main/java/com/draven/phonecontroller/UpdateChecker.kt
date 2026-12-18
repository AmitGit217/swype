package com.draven.phonecontroller

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure logic for the 1-tap in-app updater (no Android types): semantic versions, GitHub release JSON,
 * picking the APK asset, and the pill's state machine. Network + install live in [AppUpdater].
 */
object UpdateChecker {
    const val LATEST_URL = "https://api.github.com/repos/AmitGit217/swype/releases/latest"
    const val RELEASES_URL = "https://api.github.com/repos/AmitGit217/swype/releases?per_page=30"

    data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
        override fun compareTo(other: Version) =
            compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
        override fun toString() = "$major.$minor.$patch"
    }

    data class Release(val version: Version, val apkUrl: String, val apkName: String, val size: Long)

    /**
     * "v0.3.14", "0.3.14", "Swype 0.3.14", "0.3" -> Version. Pre-release / build suffixes ("0.3.14-rc1")
     * are dropped. Tags that are not versions (e.g. the "models-v1" asset release) give null.
     */
    fun parseVersion(raw: String?): Version? = SwypeCore.parseVersion(raw)

    internal fun parseVersionKotlin(raw: String?): Version? {
        val t = raw?.trim() ?: return null
        // Optional "Swype" prefix, optional "v", 1-3 numeric parts, optional -suffix. Anything else (models-v1) is not a version.
        val m = Regex("""(?:swype\s+)?v?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:[-+].*)?""", RegexOption.IGNORE_CASE).matchEntire(t)
            ?: return null
        val (a, b, c) = m.destructured
        return Version(a.toInt(), b.ifEmpty { "0" }.toInt(), c.ifEmpty { "0" }.toInt())
    }

    fun isNewer(remote: Version?, current: Version?): Boolean = remote != null && current != null && remote > current

    /** One GitHub release object -> the installable APK release, or null (drafts, pre-releases, no APK). */
    fun parseRelease(o: JSONObject): Release? {
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val v = parseVersion(o.optString("tag_name")) ?: parseVersion(o.optString("name")) ?: return null
        val assets = o.optJSONArray("assets") ?: return null
        var best: JSONObject? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (a.optString("state", "uploaded") != "uploaded") continue
            // Prefer the asset named after Swype if a release ever carries several APKs.
            if (best == null || (name.startsWith("Swype", true) && !best.optString("name").startsWith("Swype", true))) best = a
        }
        val apk = best ?: return null
        val url = apk.optString("browser_download_url")
        if (!url.startsWith("https://")) return null
        return Release(v, url, apk.optString("name"), apk.optLong("size", -1L))
    }

    fun parseRelease(json: String): Release? = try { parseRelease(JSONObject(json)) } catch (_: Exception) { null }

    /** A release list -> the highest-versioned APK release (robust if /releases/latest is the models release). */
    fun newestInList(json: String): Release? = SwypeCore.newestRelease(json)

    internal fun newestInListKotlin(json: String): Release? = try {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseRelease) }.maxByOrNull { it.version }
    } catch (_: Exception) { null }

    // ---------- pill state machine ----------

    enum class Phase { HIDDEN, AVAILABLE, DOWNLOADING, READY, NEEDS_PERMISSION, ERROR }

    data class Ui(val phase: Phase = Phase.HIDDEN, val version: Version? = null, val progress: Int = -1)

    sealed class Event {
        /** Result of a check; null means up to date, offline, or unreadable. */
        class Checked(val newer: Version?) : Event()
        object Tap : Event()
        class Progress(val percent: Int) : Event()
        object Downloaded : Event()
        object Failed : Event()
        object NeedsPermission : Event()
        object PermissionGranted : Event()
        object Installed : Event()
    }

    fun reduce(ui: Ui, e: Event): Ui = when (e) {
        is Event.Checked -> when {
            // A check never interrupts a download or a finished download waiting to be installed.
            ui.phase == Phase.DOWNLOADING || ui.phase == Phase.READY || ui.phase == Phase.NEEDS_PERMISSION -> ui
            e.newer == null -> Ui()
            else -> Ui(Phase.AVAILABLE, e.newer)
        }
        Event.Tap -> when (ui.phase) {
            Phase.AVAILABLE, Phase.ERROR -> ui.copy(phase = Phase.DOWNLOADING, progress = -1)
            else -> ui
        }
        is Event.Progress -> if (ui.phase == Phase.DOWNLOADING) ui.copy(progress = e.percent.coerceIn(-1, 100)) else ui
        Event.Downloaded -> if (ui.phase == Phase.DOWNLOADING) ui.copy(phase = Phase.READY, progress = 100) else ui
        Event.Failed -> if (ui.phase == Phase.DOWNLOADING) ui.copy(phase = Phase.ERROR, progress = -1) else ui
        Event.NeedsPermission -> if (ui.phase == Phase.READY) ui.copy(phase = Phase.NEEDS_PERMISSION) else ui
        Event.PermissionGranted -> if (ui.phase == Phase.NEEDS_PERMISSION) ui.copy(phase = Phase.READY) else ui
        Event.Installed -> Ui()
    }

    /** Short label inside the pill. */
    fun label(ui: Ui): String = when (ui.phase) {
        Phase.DOWNLOADING -> if (ui.progress in 0..100) "${ui.progress}%" else ui.version?.toString() ?: ""
        Phase.ERROR -> "Retry"
        Phase.NEEDS_PERMISSION -> "Allow"
        else -> ui.version?.toString() ?: ""
    }
}
