package com.example.vpn.sidecar

import com.example.vpn.verify.Socks5
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * One real HTTPS request through an engine program's local SOCKS port, used as the readiness check of the Psiphon
 * family ([SidecarProcess]): a `Tunnels` notice alone did not mean the tunnel carried anything on the Build 200 Iran rig.
 * The name is resolved on the engine's side; the certificate is verified by the platform's default trust store.
 */
object TunnelCheck {
    const val HOST = "www.gstatic.com"
    const val PATH = "/generate_204"
    /** One check's limit (connect, SOCKS, TLS and the answer). */
    const val TIMEOUT_MS = 8_000
    /** Gap between two checks while the engine keeps retrying. */
    const val INTERVAL_MS = 3_000L

    /** True when an HTTPS answer came back through the SOCKS port [port] (no credential: Psiphon checks none). */
    fun through(port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { raw ->
            raw.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            raw.soTimeout = timeoutMs
            Socks5.handshake(raw, Socks5.Endpoint("127.0.0.1", port, null, null), HOST, 443)
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, HOST, 443, false) as SSLSocket
            tls.use {
                it.soTimeout = timeoutMs
                it.startHandshake()
                it.outputStream.write(request().toByteArray(Charsets.US_ASCII))
                it.outputStream.flush()
                answered(it.inputStream.bufferedReader(Charsets.ISO_8859_1).readLine())
            }
        }
    } catch (_: Exception) {
        false
    }

    internal fun request(): String = "GET $PATH HTTP/1.1\r\nHost: $HOST\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n"

    /** Any HTTP status line counts: the request crossed the tunnel and a server answered. Pure. */
    fun answered(statusLine: String?): Boolean =
        statusLine != null && Regex("^HTTP/1\\.[01] [1-5][0-9][0-9]( .*)?$").matches(statusLine.trim())

    /** The startup failure when the tunnel line came but no request ever passed. Pure. */
    fun cutAfterReady(label: String, timeoutMs: Long, failedChecks: Int): String =
        "$label reported a tunnel, but no request passed through it in $failedChecks check(s) within ${timeoutMs / 1000}s: " +
            "the tunnel was cut right after it came up (filtered here); traffic is unverified."
}
