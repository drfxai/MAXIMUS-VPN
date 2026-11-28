package com.example.vpn.connections

/**
 * Build 183: Cloudflare's published IP ranges, pinned in the app (no network fetch at runtime). A Cloudflare Worker cannot
 * open a socket to these addresses, so sites hosted on Cloudflare cannot be reached through the user's Worker relay;
 * [CloudflareSplit] sends them through a second engine instead.
 *
 * Source, fetched 2026-11-28:
 *   https://www.cloudflare.com/ips-v4  sha256 f02c6d83bc01ab0ae8577160e036d700c7455359bce054df884e5d7d9e4e9e7b
 *   https://www.cloudflare.com/ips-v6  sha256 9e9d39e3e83bad00c4decafd53c63fa62029f3d95db68de937d2be28234ca0a9
 * The lists below are those files line by line, in the same order (the files have no final newline, so each hash is
 * of the list joined with "\n"; CloudflareRangesTest checks it). Update both lists and both hashes together.
 */
object CloudflareRanges {
    const val SOURCE_DATE = "2026-11-28"
    const val V4_SHA256 = "f02c6d83bc01ab0ae8577160e036d700c7455359bce054df884e5d7d9e4e9e7b"
    const val V6_SHA256 = "9e9d39e3e83bad00c4decafd53c63fa62029f3d95db68de937d2be28234ca0a9"

    val V4 = listOf(
        "173.245.48.0/20", "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22", "141.101.64.0/18",
        "108.162.192.0/18", "190.93.240.0/20", "188.114.96.0/20", "197.234.240.0/22", "198.41.128.0/17",
        "162.158.0.0/15", "104.16.0.0/13", "104.24.0.0/14", "172.64.0.0/13", "131.0.72.0/22"
    )

    val V6 = listOf(
        "2400:cb00::/32", "2606:4700::/32", "2803:f800::/32", "2405:b500::/32", "2405:8100::/32",
        "2a06:98c0::/29", "2c0f:f248::/32"
    )

    val ALL: List<String> = V4 + V6

    /** One parsed CIDR block: the address bytes masked to [bits] and the prefix length. */
    class Cidr private constructor(private val network: ByteArray, val bits: Int) {
        fun contains(address: ByteArray): Boolean {
            if (address.size != network.size) return false
            return mask(address, bits).contentEquals(network)
        }

        companion object {
            /** Parses "a.b.c.d/n" or "x::y/n" (literals only, never a name lookup); null when malformed. Pure. */
            fun parse(text: String): Cidr? {
                val slash = text.trim().split('/')
                if (slash.size != 2) return null
                val bytes = literal(slash[0]) ?: return null
                val bits = slash[1].toIntOrNull() ?: return null
                if (bits < 0 || bits > bytes.size * 8) return null
                return Cidr(mask(bytes, bits), bits)
            }

            private fun mask(address: ByteArray, bits: Int): ByteArray = ByteArray(address.size) { i ->
                val keep = (bits - i * 8).coerceIn(0, 8)
                (address[i].toInt() and (0xFF shl (8 - keep)) and 0xFF).toByte()
            }
        }
    }

    private val parsed: List<Cidr> by lazy { ALL.map { requireNotNull(Cidr.parse(it)) { "bad pinned range" } } }

    /**
     * The bytes of an IPv4 or IPv6 literal, or null for anything else (names are never resolved here). IPv4-mapped
     * IPv6 (::ffff:a.b.c.d) is returned as its IPv4 bytes. Pure.
     */
    fun literal(text: String?): ByteArray? {
        val t = text?.trim()?.removePrefix("[")?.removeSuffix("]")?.substringBefore('%') ?: return null
        if (t.isEmpty()) return null
        if (':' !in t) return v4(t)
        val v6 = v6(t) ?: return null
        val mapped = (0 until 10).all { v6[it] == 0.toByte() } && v6[10] == 0xFF.toByte() && v6[11] == 0xFF.toByte()
        return if (mapped) v6.copyOfRange(12, 16) else v6
    }

    private fun v4(t: String): ByteArray? {
        val parts = t.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val v = p.toInt()
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun v6(t: String): ByteArray? {
        if (t.count { it == ':' } < 2) return null
        var text = t
        // A trailing dotted IPv4 part (::ffff:1.2.3.4) becomes two groups.
        val lastColon = text.lastIndexOf(':')
        if ('.' in text.substring(lastColon + 1)) {
            val b = v4(text.substring(lastColon + 1)) ?: return null
            text = text.substring(0, lastColon + 1) + "%x:%x".format(((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF),
                ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF))
        }
        val halves = text.split("::")
        if (halves.size > 2) return null
        fun groups(s: String): List<String>? = if (s.isEmpty()) emptyList() else s.split(':').takeIf { g ->
            g.all { it.isNotEmpty() && it.length <= 4 && it.all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' } }
        }
        val head = groups(halves[0]) ?: return null
        val tail = if (halves.size == 2) groups(halves[1]) ?: return null else emptyList()
        val total = head.size + tail.size
        if (halves.size == 1 && total != 8) return null
        if (halves.size == 2 && total > 7) return null
        val all = head + List(8 - total) { "0" } + tail
        val out = ByteArray(16)
        all.forEachIndexed { i, g ->
            val v = g.toInt(16)
            out[i * 2] = (v shr 8).toByte(); out[i * 2 + 1] = v.toByte()
        }
        return out
    }

    /** Whether [address] (an IP literal) is in Cloudflare's pinned ranges; a name or garbage is false. Pure. */
    fun contains(address: String?): Boolean {
        val bytes = literal(address) ?: return false
        return parsed.any { it.contains(bytes) }
    }

}
