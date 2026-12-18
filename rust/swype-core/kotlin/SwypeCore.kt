package com.draven.phonecontroller

/**
 * Optional bridge to the Rust core (rust/swype-core -> libswype_core.so, arm64-v8a).
 * NOT wired into the app yet: this file lives outside app/src so Gradle does not compile it.
 *
 * Safety rule for integration: every call falls back to the existing Kotlin code when the native
 * library is missing or throws, so a failed load can never crash Swype on launch.
 * All functions exchange JSON strings; see rust/swype-core/README.md for the shapes.
 */
object SwypeCore {
    @Volatile private var loaded: Boolean? = null

    val available: Boolean
        get() {
            loaded?.let { return it }
            val ok = try { System.loadLibrary("swype_core"); true } catch (_: Throwable) { false }
            loaded = ok
            return ok
        }

    @JvmStatic external fun nativeVersion(): String
    @JvmStatic external fun nativeParseAction(input: String): String
    @JvmStatic external fun nativeValidatePlan(input: String, screenLen: Int): String
    @JvmStatic external fun nativePruneScreen(input: String): String
    @JvmStatic external fun nativeParseVersion(input: String): String
    @JvmStatic external fun nativeNewestRelease(listJson: String, current: String): String
    @JvmStatic external fun nativeSha256Hex(input: String): String

    /** Runs [native] if the library is available, otherwise (or on any error) [fallback]. */
    inline fun <T> call(fallback: () -> T, native: () -> T): T =
        if (!available) fallback() else try { native() } catch (_: Throwable) { fallback() }
}
