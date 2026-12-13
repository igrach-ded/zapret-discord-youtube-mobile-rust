package ru.flowseal.zapret_mobile

import hev.htproxy.TProxyService

/**
 * Thin wrapper around hev-socks5-tunnel (built in CI from source).
 *
 * hev consumes the VpnService TUN file descriptor and forwards all IP
 * traffic to the local Rust SOCKS5 engine (127.0.0.1:1080).
 *
 * The SOCKS5 block keeps `udp: udp` with an IP-literal address. Do not
 * change this: in UDP relay mode hev sends UDP datagrams directly to the
 * SOCKS5 server, and the engine only serves SOCKS5 over TCP. IP literals
 * only — do not replace 127.0.0.1 with a hostname or udp mode with "tcp".
 */
object HevTunnel {

    private const val CONFIG_NAME = "hev-socks5-tunnel.yaml"
    private const val TUN_MTU = 1500
    private const val PROXY_HOST = "127.0.0.1"
    private const val PROXY_PORT = 1080
    private const val TAG = "HevTunnel"

    /** Start the hev thread. Returns true only when the thread was spawned. */
    fun start(configDir: java.io.File, tunFd: Int): Boolean {
        val conf = java.io.File(configDir, CONFIG_NAME)
        try {
            conf.writeText(buildConfig())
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

    private fun buildConfig(): String = buildString {
        appendLine("tunnel:")
        // hev requires a non-empty name even though the interface is provided by VpnService.
        appendLine("  name: tun0")
        appendLine("  mtu: $TUN_MTU")
        // hev rewrites the address/routes itself from the TUN fd; the original
        // SOCKS5 client code does not rely on these.
        appendLine("  ipv4: 198.18.0.1")
        appendLine("socks5:")
        appendLine("  address: $PROXY_HOST")
        appendLine("  port: $PROXY_PORT")
        // UDP IP-literal constraint: keep this and the address as-is.
        appendLine("  udp: udp")
        appendLine("misc:")
        appendLine("  log-level: warn")
    }
}
