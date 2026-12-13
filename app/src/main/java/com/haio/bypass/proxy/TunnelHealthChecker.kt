package com.haio.bypass.proxy

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * End-to-end verification of a *running* tunnel through the local SOCKS
 * inbound: SOCKS CONNECT -> Xray/sing-box trojan outbound -> cloud router ->
 * whitelisted destination.
 *
 * History matters here. Up to 4.0.5 this object performed a **direct,
 * untunnelled** TCP + TLS handshake to `server:port` and `ProxyManager` turned
 * a false result into `ProxyStartException("health check failed")`, i.e. the
 * app tore down a tunnel that Xray and tun2socks had already established. That
 * naked handshake is exactly what carrier DPI and some Android 9 TLS stacks
 * reject, so users on those networks saw «قطع شده» about a second after
 * tapping connect even though the same account worked on a laptop and on
 * another phone (ticket 00722866).
 *
 * The probe is therefore a diagnostic, never a gate: it runs after the app is
 * CONNECTED, on the same path real traffic takes, and a failure only changes
 * the status hint.
 */
object TunnelHealthChecker {

    private const val TAG = "TunnelHealth"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 5_000
    private const val TOTAL_TIMEOUT_MS = 25_000L
    private const val MAX_CANDIDATES = 3

    /** Port probed on the whitelisted hosts; also the port the SNI is built for. */
    const val PROBE_PORT = 443

    data class Result(val ok: Boolean, val detail: String)

    /**
     * Probes [hosts] (whitelisted domains, i.e. the ones routing sends to the
     * trojan outbound) through the SOCKS inbound on [socksPort] and returns as
     * soon as one of them completes a TLS handshake.
     */
    suspend fun checkThroughTunnel(socksPort: Int, hosts: List<String>): Result =
        withContext(Dispatchers.IO) {
            val candidates = hosts
                .map { it.trim() }
                .filter { isProbeHost(it) }
                .distinct()
                .take(MAX_CANDIDATES)

            if (candidates.isEmpty()) {
                return@withContext Result(false, "no tunnelled host to probe")
            }

            withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
                var lastFailure = "no candidate answered"
                for (host in candidates) {
                    val failure = probeHost(socksPort, host)
                    if (failure == null) {
                        return@withTimeoutOrNull Result(true, "$host:$PROBE_PORT")
                    }
                    lastFailure = failure
                    Log.w(TAG, "Tunnel probe via $host failed: $failure")
                }
                Result(false, lastFailure)
            } ?: Result(false, "tunnel probe timed out")
        }

    /** @return null on success, or a human readable reason for the failure. */
    private fun probeHost(socksPort: Int, host: String): String? {
        val probe = SocksProbe.connect(
            socksPort = socksPort,
            host = host,
            port = PROBE_PORT,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS
        )
        val socket = probe.socket ?: return probe.error

        return try {
            socket.use { tunnelled ->
                val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(tunnelled, host, PROBE_PORT, true) as SSLSocket
                tls.use { secure ->
                    secure.soTimeout = READ_TIMEOUT_MS
                    val params = secure.sslParameters
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    secure.sslParameters = params
                    secure.startHandshake()
                }
            }
            null
        } catch (e: Exception) {
            "tls to $host failed: ${e.message ?: e::class.java.simpleName}"
        }
    }

    /**
     * The downloaded bypass list also carries wildcard / `domain:` style
     * entries; only real hostnames can be used as a probe target.
     */
    internal fun isProbeHost(entry: String): Boolean = HOST_PATTERN.matches(entry)

    private val HOST_PATTERN = Regex(
        "^[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?)+$"
    )
}
