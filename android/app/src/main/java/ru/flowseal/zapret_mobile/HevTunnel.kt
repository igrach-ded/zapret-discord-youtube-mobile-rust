package ru.flowseal.zapret_mobile

import hev.htproxy.TProxyService

/**
 * Thin wrapper around hev-socks5-tunnel (built in CI from source).
 *
 * hev consumes the VpnService TUN file descriptor and forwards all IP
 * traffic to the local Rust SOCKS5 engine (127.0.0.1:1080).
 *
 * hev also serves the tun's DNS resolver itself (mapdns): apps are told
 * to use [DNS_ADDRESS] as their resolver, queries land on the tun, hev
 * answers them locally (synthetic IPs in the 100.64.0.0/10 range) and
 * the original domain is carried through to the SOCKS5 engine. This
 * keeps DNS off SOCKS5 UDP ASSOCIATE, which the engine does not relay.
 */
object HevTunnel {

    private const val CONFIG_NAME = "hev-socks5-tunnel.yaml"
    private const val TUN_MTU = 1500
    private const val PROXY_HOST = "127.0.0.1"
    private const val PROXY_PORT = 1080
    private const val TAG = "HevTunnel"
    private const val LOG_FILE_NAME = "hev.log"

    /** Path of the hev log file inside cacheDir (for adb/shell diagnostics). */
    fun logFilePath(configDir: java.io.File): String = java.io.File(configDir, LOG_FILE_NAME).absolutePath

    /** Local DNS resolver address served by hev (mapdns). Announced to apps via addDnsServer. */
    const val DNS_ADDRESS = "198.18.0.2"

    fun start(configDir: java.io.File, tunFd: Int): Boolean {
        val conf = java.io.File(configDir, CONFIG_NAME)
        try {
            conf.writeText(buildConfig(configDir))
        } catch (e: java.io.IOException) {
            android.util.Log.e(TAG, "failed to write config", e)
            return false
        }
        return try {
            TProxyService.TProxyStartService(conf.absolutePath, tunFd)
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "TProxyStartService failed", t)
            false
        }
    }

    /**
     * hev packet/byte counters from the native side: [tx_packets, tx_bytes,
     * rx_packets, rx_bytes], or null when the call fails (e.g. hev is dead).
     */
    fun stats(): LongArray? = try {
        TProxyService.TProxyGetStats()
    } catch (t: Throwable) {
        null
    }

    fun stop() {
        try {
            TProxyService.TProxyStopService()
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "TProxyStopService failed", t)
        }
    }

    fun isRunning(): Boolean = try {
        TProxyService.TProxyIsRunning()
    } catch (t: Throwable) {
        false
    }

    private fun buildConfig(configDir: java.io.File): String = buildString {
        // hev logs to this file instead of stdout so it can be read with
        // `adb shell cat <cacheDir>/hev.log` when chasing a dead tunnel.
        val logFile = java.io.File(configDir, LOG_FILE_NAME).absolutePath

        appendLine("tunnel:")
        // hev requires a non-empty name even though the interface is provided by VpnService.
        appendLine("  name: tun0")
        appendLine("  mtu: $TUN_MTU")
        // hev rewrites the address/routes itself from the TUN fd; the original
        // SOCKS5 client code does not rely on these.
        appendLine("  ipv4: 198.18.0.1")
        appendLine("mapdns:")
        // hev answers the tun's DNS resolver itself instead of forwarding
        // queries through SOCKS5 UDP ASSOCIATE (which the engine does not
        // relay). Apps are told to use this address via addDnsServer.
        appendLine("  address: $DNS_ADDRESS")
        appendLine("  port: 53")
        appendLine("  network: 100.64.0.0")
        appendLine("  netmask: 255.192.0.0")
        appendLine("  cache-size: 10000")
        appendLine("socks5:")
        appendLine("  address: $PROXY_HOST")
        appendLine("  port: $PROXY_PORT")
        appendLine("  udp: udp")
        appendLine("misc:")
        appendLine("  task-stack-size: 81920")
        appendLine("  log-file: $logFile")
        appendLine("  log-level: info")
    }
}
