package ru.flowseal.zapret_mobile

import android.util.Log

/**
 * Thin JNI wrapper around the Rust SOCKS5 anti-DPI engine.
 *
 * The library is libzapret_core (built from rust/ in this repository by the
 * android.yml CI workflow).
 *
 * If the library cannot be loaded the failure is exposed via [loadError]
 * instead of crashing the app in the static initializer with an unhandled
 * UnsatisfiedLinkError. Callers must check [isReady] before touching the
 * native functions.
 */
object Engine {

    private const val TAG = "Engine"

    /** Human-readable load error, or null when the library loaded. */
    val loadError: String? = loadLibrary()

    private fun loadLibrary(): String? = try {
        System.loadLibrary("zapret_core")
        null
    } catch (t: Throwable) {
        Log.e(TAG, "failed to load libzapret_core", t)
        t.message ?: t.toString()
    }

    const val STRATEGY_GENERAL = 0
    const val STRATEGY_ALT = 1
    const val STRATEGY_FAKE = 2

    /** True when the native library is available. */
    val isReady: Boolean get() = loadError == null

    /**
     * Start the SOCKS5 engine on 127.0.0.1:[port]. Returns 0 on success.
     * [logPath] is an absolute path to an append-only log file; an empty
     * string disables logging (CLI / tests).
     */
    @JvmStatic
    external fun start(port: Int, strategy: Int, logPath: String): Int

    /** Stop the engine. Returns 0 on success. */
    @JvmStatic
    external fun stop(): Int

    /** True while the engine is running. */
    @JvmStatic
    external fun running(): Boolean

    /**
     * One human-readable stats line (Russian). Nullable when the JNI
     * call itself fails (e.g. the JVM side of the call errors out) —
     * Kotlin must null-check instead of assuming a non-null String.
     */
    @JvmStatic
    external fun stats(): String?
}
