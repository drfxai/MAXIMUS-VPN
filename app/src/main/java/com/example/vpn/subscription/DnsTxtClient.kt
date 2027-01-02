package com.example.vpn.subscription

import com.example.vpn.dnsfirst.DnsWire
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * Plain DNS TXT lookups for the signed config channel ([SignedConfigChannel]): UDP with EDNS(0) 1232, then TCP when the
 * answer is truncated. Resolvers are tried in order: domestic recursive resolvers first (they keep answering when the
 * international link is cut and recurse to the channel's name servers), then public ones. A reply from another address
 * than the one asked is ignored (interception). The socket factory is injectable so tests run without a network.
 */
class DnsTxtClient(
    private val resolvers: List<String> = DEFAULT_RESOLVERS,
    private val timeoutMs: Int = 2500,
    private val transport: Transport = Transport.Real
) {
    interface Transport {
        fun udp(server: String, query: ByteArray, timeoutMs: Int): ByteArray?
        fun tcp(server: String, query: ByteArray, timeoutMs: Int): ByteArray?

        object Real : Transport {
            override fun udp(server: String, query: ByteArray, timeoutMs: Int): ByteArray? {
                val target = InetSocketAddress(InetAddress.getByName(server), 53)
                DatagramSocket().use { s ->
                    s.soTimeout = timeoutMs
                    s.send(DatagramPacket(query, query.size, target))
                    val buf = ByteArray(4096)
                    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                    while (true) {
                        val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                        if (left <= 0) return null
                        s.soTimeout = left
                        val p = DatagramPacket(buf, buf.size)
                        try { s.receive(p) } catch (_: SocketTimeoutException) { return null }
                        if (p.address == target.address && DnsWire.parse(query, buf, p.length) != null) return buf.copyOf(p.length)
                    }
                }
            }

            override fun tcp(server: String, query: ByteArray, timeoutMs: Int): ByteArray? =
                Socket().use { s ->
                    s.soTimeout = timeoutMs
                    s.connect(InetSocketAddress(InetAddress.getByName(server), 53), timeoutMs)
                    val out = DataOutputStream(s.getOutputStream())
                    out.writeShort(query.size); out.write(query); out.flush()
                    val input = DataInputStream(s.getInputStream())
                    val n = input.readUnsignedShort()
                    ByteArray(n).also { input.readFully(it) }
                }
        }
    }

    /** The TXT strings of [name] from the first resolver that answers with any; empty when none does. */
    fun lookup(name: String): List<String> {
        for (server in resolvers) {
            val got = runCatching { ask(server, name) }.getOrNull()
            if (!got.isNullOrEmpty()) return got
        }
        return emptyList()
    }

    private fun ask(server: String, name: String): List<String>? {
        val q = DnsWire.query(random.nextInt(0x10000), name, DnsWire.TYPE_TXT, DnsWire.Edns())
        val udp = transport.udp(server, q, timeoutMs) ?: return null
        val reply = DnsWire.parse(q, udp) ?: return null
        val raw = if (reply.truncated) transport.tcp(server, q, timeoutMs) ?: return null else udp
        return parseTxt(q, raw)
    }

    companion object {
        private val random = SecureRandom()

        /** Domestic recursive resolvers (Shecan, TCI, Electro), then public ones. */
        val DEFAULT_RESOLVERS = listOf("178.22.122.100", "185.51.200.2", "217.218.155.155", "217.218.127.127",
            "78.157.42.100", "8.8.8.8", "1.1.1.1", "9.9.9.9")

        /**
         * Every TXT answer's character-strings of [response] to [query], each record's strings joined (RFC 7208 style).
         * Null when the response is not a reply to [query] or is not NOERROR.
         */
        fun parseTxt(query: ByteArray, response: ByteArray, length: Int = response.size): List<String>? {
            val reply = DnsWire.parse(query, response, length) ?: return null
            if (reply.rcode != DnsWire.RCODE_NOERROR) return null
            fun u8(i: Int) = response[i].toInt() and 0xff
            fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
            val an = u16(6)
            var p = DnsWire.questionEnd(query)
            val out = mutableListOf<String>()
            fun skipName(): Boolean {
                var guard = 0
                while (p < length && guard++ < 128) {
                    val l = u8(p)
                    when {
                        l == 0 -> { p += 1; return true }
                        l and 0xc0 == 0xc0 -> { p += 2; return p <= length }
                        else -> p += 1 + l
                    }
                }
                return false
            }
            for (i in 0 until an) {
                if (!skipName() || p + 10 > length) break
                val type = u16(p); val rd = u16(p + 8)
                p += 10
                if (p + rd > length) break
                if (type == DnsWire.TYPE_TXT) {
                    val sb = StringBuilder()
                    var q = p
                    while (q < p + rd) {
                        val l = u8(q)
                        if (q + 1 + l > p + rd) break
                        sb.append(String(response, q + 1, l, Charsets.UTF_8))
                        q += 1 + l
                    }
                    out += sb.toString()
                }
                p += rd
            }
            return out
        }
    }
}
