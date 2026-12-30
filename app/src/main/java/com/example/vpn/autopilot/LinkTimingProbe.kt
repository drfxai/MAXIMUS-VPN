package com.example.vpn.autopilot

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL

/**
 * Autopilot v2, the part of the connect-time network check the capability detector does not cover. On the phone's own
 * link (never through the VPN), all at once, each step with its own short limit and the whole bounded by [BUDGET_MS]:
 *
 * - one RFC 8484 DNS-over-HTTPS question to each resolver in [DOH_RESOLVERS] (IP literal, the same `/dns-query` URL
 *   Xray's ECH lookup uses), with its round trip: which resolver ECH can use on this network;
 * - a TCP connect to two international references (1.1.1.1, 8.8.8.8 port 443) and to the domestic references of the
 *   detector: the round-trip pair the throttling hint compares;
 * - the link MTU Android reports.
 *
 * About eight small connections per Connect; nothing is sent that names the user. A step that cannot run leaves its
 * value null. Never throws.
 */
object LinkTimingProbe {
    /** The whole probe never holds a Connect longer than this (it runs beside the classifier's own wait). */
    const val BUDGET_MS = 3_500L
    private const val STEP_MS = 2_500

    /** DoH resolvers ECH may use ([DohWire.RESOLVERS]). */
    val DOH_RESOLVERS: List<String> get() = DohWire.RESOLVERS

    private val INTERNATIONAL = listOf(byteArrayOf(1, 1, 1, 1), byteArrayOf(8, 8, 8, 8))

    suspend fun measure(context: Context): NetworkConditions.LinkTiming? = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@withContext null
        val network = com.example.vpn.smart.NetworkCapabilityDetector.physical(cm) ?: return@withContext null
        val mtu = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) cm.getLinkProperties(network)?.mtu?.takeIf { it > 0 } else null
        }.getOrNull()
        withTimeoutOrNull(BUDGET_MS) {
            coroutineScope {
                val doh = DOH_RESOLVERS.map { ip -> async { ip to timed { dohOnce(network, ip) } } }
                val intl = INTERNATIONAL.map { ip -> async { timed { tcp(network, InetAddress.getByAddress(ip)) } } }
                val dom = com.example.vpn.smart.NetworkCapabilityDetector.DOMESTIC.take(2).map { host ->
                    async {
                        val address = runCatching { network.getAllByName(host)
                            .firstOrNull { !com.example.vpn.EndpointResolver.isBlockedAnswer(it) } }.getOrNull()
                        address?.let { a -> timed { tcp(network, a) } }
                    }
                }
                NetworkConditions.LinkTiming(
                    doh = doh.awaitAll().toMap(),
                    internationalMs = intl.awaitAll().filterNotNull().minOrNull(),
                    domesticMs = dom.awaitAll().filterNotNull().minOrNull(),
                    linkMtu = mtu
                )
            }
        } ?: NetworkConditions.LinkTiming(linkMtu = mtu)
    }

    /** Milliseconds [block] took when it returned true; null when it failed or threw. */
    private inline fun timed(block: () -> Boolean): Long? {
        val started = System.nanoTime()
        val ok = try { block() } catch (_: Exception) { false }
        return if (ok) ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1) else null
    }

    private fun tcp(network: Network, address: InetAddress): Boolean =
        network.socketFactory.createSocket().use { s ->
            s.connect(InetSocketAddress(address, 443), STEP_MS)
            s.isConnected
        }

    /** True when [ip]'s `/dns-query` answered a real RFC 8484 question with a DNS message. */
    private fun dohOnce(network: Network, ip: String): Boolean {
        val url = URL(DohWire.dohUrl(ip) + "?dns=" + DohWire.wireQuery("example.com"))
        val c = network.openConnection(url) as HttpURLConnection
        try {
            c.connectTimeout = STEP_MS
            c.readTimeout = STEP_MS
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/dns-message")
            if (c.responseCode != 200) return false
            val body = c.inputStream.use { it.readNBytesCompat(512) }
            return DohWire.isDnsAnswer(body)
        } finally {
            c.disconnect()
        }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (out.size() < max) {
            val n = read(buf, 0, minOf(buf.size, max - out.size()))
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
