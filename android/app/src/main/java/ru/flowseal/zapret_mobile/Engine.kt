package ru.flowseal.zapret_mobile

/**
 * Thin JNI wrapper around the Rust SOCKS5 anti-DPI engine.
 *
 * The library is libzapret_core (built from rust/ in this repository by the
 * android.yml CI workflow).
 */
object Engine {
    init {
        System.loadLibrary("zapret_core")
    }

    const val STRATEGY_GENERAL = 0
    const val STRATEGY_ALT = 1
    const val STRATEGY_FAKE = 2

    /** Start the SOCKS5 engine on 127.0.0.1:[port]. Returns 0 on success. */
    @JvmStatic
    external fun start(port: Int, strategy: Int): Int

    /** Stop the engine. Returns 0 on success. */
    @JvmStatic
    external fun stop(): Int

    /** True while the engine is running. */
    @JvmStatic
    external fun running(): Boolean

    /** One human-readable stats line (Russian). */
    @JvmStatic
    external fun stats(): String
}
