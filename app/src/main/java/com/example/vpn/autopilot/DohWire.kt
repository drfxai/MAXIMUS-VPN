package com.example.vpn.autopilot

/** RFC 8484 pieces of [LinkTimingProbe], kept apart so they are tested without Android. Pure. */
object DohWire {
    /** DoH resolvers ECH may use, IP literals whose certificates carry their IP (so no DNS is needed to reach them). */
    val RESOLVERS = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "1.0.0.1")

    /** The DoH URL Xray's `echConfigList` takes for [ip]. Pure. */
    fun dohUrl(ip: String): String = "https://$ip/dns-query"

    /** An RFC 8484 GET parameter: a DNS question for [name] type A, base64url without padding. Pure. */
    fun wireQuery(name: String): String {
        val out = java.io.ByteArrayOutputStream()
        // ID 0 (RFC 8484 §4.1 recommends 0 for caching), RD set, one question.
        out.write(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        name.trimEnd('.').split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.size in 1..63) { "bad DNS label" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(byteArrayOf(0, 0, 1, 0, 1))
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
    }

    /** True when [body] is a DNS response (QR bit set) with RCODE 0 or 3 (an answer, even "no such name"). Pure. */
    fun isDnsAnswer(body: ByteArray): Boolean {
        if (body.size < 12) return false
        val qr = (body[2].toInt() and 0x80) != 0
        val rcode = body[3].toInt() and 0x0F
        return qr && (rcode == 0 || rcode == 3)
    }
}
