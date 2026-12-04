package com.example.vpn.verify

/**
 * Reads the destination of one SOCKS5 CONNECT from the first bytes the TUN side sends on a [TunForwardMeter] flow
 * (greeting, optional username/password sub-negotiation, then the request). Only the port and a short, non-reversible
 * key of the destination are kept, so the meter can tell HTTPS and DNS flows apart and count distinct destinations; no
 * address or name is stored or logged.
 *
 * Feed it the upstream bytes in order ([feed]) until [result] is not null. Bounded: after [MAX_BYTES] it gives up.
 */
class SocksRequestSniffer {
    data class Destination(val port: Int, val key: Int, val requestEnd: Int)

    private val buffer = java.io.ByteArrayOutputStream()
    @Volatile var result: Destination? = null
        private set
    @Volatile var gaveUp: Boolean = false
        private set

    val done: Boolean get() = result != null || gaveUp

    fun feed(bytes: ByteArray, offset: Int, length: Int) {
        if (done || length <= 0) return
        val room = MAX_BYTES - buffer.size()
        buffer.write(bytes, offset, minOf(length, room))
        when (val p = parse(buffer.toByteArray())) {
            is Parse.Done -> result = p.destination
            Parse.Invalid -> gaveUp = true
            Parse.NeedMore -> if (buffer.size() >= MAX_BYTES) gaveUp = true
        }
    }

    sealed class Parse {
        object NeedMore : Parse()
        object Invalid : Parse()
        data class Done(val destination: Destination) : Parse()
    }

    companion object {
        const val MAX_BYTES = 1024

        /** Pure: the CONNECT destination in [b] (client bytes from the start of the flow). */
        fun parse(b: ByteArray): Parse {
            fun u(i: Int) = b[i].toInt() and 0xff
            var i = 0
            if (b.size < 2) return Parse.NeedMore
            if (u(0) != 5) return Parse.Invalid
            val methods = u(1)
            i = 2 + methods
            if (b.size < i + 1) return Parse.NeedMore
            // Username/password sub-negotiation (RFC 1929): 0x01, ulen, user, plen, pass.
            if (u(i) == 1) {
                if (b.size < i + 2) return Parse.NeedMore
                val ulen = u(i + 1)
                if (b.size < i + 2 + ulen + 1) return Parse.NeedMore
                val plen = u(i + 2 + ulen)
                i += 3 + ulen + plen
                if (b.size < i + 1) return Parse.NeedMore
            }
            if (b.size < i + 4) return Parse.NeedMore
            if (u(i) != 5 || u(i + 1) != 1) return Parse.Invalid
            val atyp = u(i + 3)
            val addrStart = i + 4
            val addrLen = when (atyp) {
                1 -> 4
                4 -> 16
                3 -> { if (b.size < addrStart + 1) return Parse.NeedMore; 1 + u(addrStart) }
                else -> return Parse.Invalid
            }
            val portAt = addrStart + addrLen
            if (b.size < portAt + 2) return Parse.NeedMore
            val port = (u(portAt) shl 8) or u(portAt + 1)
            val key = b.copyOfRange(addrStart, portAt).contentHashCode()
            return Parse.Done(Destination(port, key, portAt + 2))
        }
    }
}
