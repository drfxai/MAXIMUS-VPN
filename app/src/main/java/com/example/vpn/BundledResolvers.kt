package com.example.vpn

import com.example.vpn.sidecar.Sidecars
import java.net.InetAddress

/** Raw asset entries are candidates. Only known provider addresses are used for live DNS. */
object BundledResolvers {
    private val ipv4 = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
    /** Application-private, hash-checked resolver data can replace the bundled lists. */
    @Volatile var updatedAsset: ((Int) -> java.io.InputStream?)? = null
    @Volatile private var loaded: List<List<String>>? = null

    fun invalidate() { synchronized(this) { loaded = null } }

    private val parts: List<List<String>>
        get() = synchronized(this) {
            loaded ?: (1..6).map { part ->
                try {
                    val source = updatedAsset?.invoke(part)
                        ?: Sidecars.openAsset?.invoke("resolvers/part_$part.txt")
                    source?.bufferedReader()?.useLines { lines ->
                        lines.map(String::trim).filter(::publicIpv4).distinct().toList()
                    }.orEmpty()
                } catch (_: java.io.IOException) {
                    emptyList()
                }
            }.also { loaded = it }
        }

    internal fun publicIpv4(ip: String): Boolean {
        if (!ipv4.matches(ip)) return false
        val bytes = ip.split('.').map { it.toInt() }
        if (bytes.any { it !in 0..255 } || bytes.first() == 0) return false
        val (a, b, c) = bytes
        if ((a == 192 && b == 0 && c in listOf(0, 2)) ||
            (a == 198 && b == 51 && c == 100) || (a == 203 && b == 0 && c == 113)) return false
        val address = InetAddress.getByAddress(bytes.map(Int::toByte).toByteArray())
        return !EndpointResolver.isBlockedAnswer(address)
    }

    @Volatile private var tags: Map<String, String>? = null

    /**
     * The transport each bundled resolver answered on in the 2027-01-01 Iran relay scan (`resolvers/transport.txt`:
     * `IP both|tcp|udp`), or null for an address the scan did not tag (a newer resolver pack, a user's own). The parts
     * are ranked TCP-first in the same order: both, then TCP-only, then UDP-only.
     */
    fun transport(ip: String): String? = transportTags()[ip]

    /** Orders [ips] TCP-capable first (both, tcp, untagged, udp), keeping the given order inside each group. Pure. */
    fun tcpFirst(ips: List<String>, tag: (String) -> String? = ::transport): List<String> =
        ips.sortedBy { when (tag(it)) { "both" -> 0; "tcp" -> 1; null -> 2; else -> 3 } }

    internal fun parseTags(lines: Sequence<String>): Map<String, String> = lines
        .map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
        .mapNotNull { line ->
            val f = line.split(Regex("\\s+"))
            if (f.size == 2 && f[1] in setOf("both", "tcp", "udp") && publicIpv4(f[0])) f[0] to f[1] else null
        }.toMap()

    private fun transportTags(): Map<String, String> = synchronized(this) {
        tags ?: try {
            Sidecars.openAsset?.invoke("resolvers/transport.txt")?.bufferedReader()?.useLines(::parseTags).orEmpty()
        } catch (_: java.io.IOException) {
            emptyMap()
        }.also { tags = it }
    }

    /** Return matching provider addresses without changing the provider's preference order. */
    fun known(vararg addresses: String): List<String> {
        val selected = addresses.filter { ip -> parts.any { ip in it } }
        return selected.ifEmpty { addresses.toList() }
    }

    @Volatile private var discovery: List<String>? = null

    /**
     * Unbar's Iranian resolver list (`resolvers/unbar-ir.txt`, build 228): addresses not in the scanned parts and not
     * tagged by a relay scan, so they are only discovery candidates. Empty when the asset is missing.
     */
    fun discoveryList(): List<String> = synchronized(this) {
        discovery ?: try {
            Sidecars.openAsset?.invoke("resolvers/unbar-ir.txt")?.bufferedReader()?.useLines { lines ->
                parseDiscovery(lines)
            }.orEmpty()
        } catch (_: java.io.IOException) {
            emptyList()
        }.also { discovery = it }
    }

    internal fun parseDiscovery(lines: Sequence<String>): List<String> = lines
        .map { it.trim().substringBefore('#').trim().removeSuffix(":53") }
        .filter { it.isNotEmpty() && publicIpv4(it) }.distinct().toList()

    /**
     * [count] consecutive entries of [list] starting at a place that moves each day and differs per network, so
     * successive scans walk the whole list a few addresses at a time instead of hammering the same ones. Pure.
     */
    fun discoverySample(networkKey: String, now: Long = System.currentTimeMillis(), count: Int = 4,
                        list: List<String> = discoveryList()): List<String> {
        if (list.isEmpty() || count <= 0) return emptyList()
        val day = now / 86_400_000L
        val start = Math.floorMod(networkKey.hashCode().toLong() * 31 + day * count, list.size.toLong()).toInt()
        return (0 until minOf(count, list.size)).map { list[(start + it) % list.size] }
    }

    /** One candidate per part per day, only for the explicit LAB measurement. */
    fun labSample(networkKey: String, now: Long = System.currentTimeMillis()): List<String> {
        val day = now / 86_400_000L
        return parts.mapNotNull { part ->
            if (part.isEmpty()) null
            else part[Math.floorMod(networkKey.hashCode().toLong() + day, part.size.toLong()).toInt()]
        }
    }
}
