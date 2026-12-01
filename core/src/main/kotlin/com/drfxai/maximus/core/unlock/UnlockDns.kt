package com.drfxai.maximus.core.unlock

import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Unlock mode for Windows (the Android app's Unlock mode, app/.../vpn/unlock): anti-sanction "smart DNS" resolvers that
 * answer sanctioned services (Gemini, AI Studio, OpenAI, ...) with their own relay addresses and everything else
 * normally. No tunnel and no config: only DNS changes. The helper runs a loopback forwarder (127.0.0.1:53) and points
 * the active adapters' DNS at it, and the forwarder asks the picked server (the same plain / TCP / shaped order as
 * Android's ShapedForwarder). The health check, ranking and pick are the Android UnlockDnsHealth logic.
 */
object UnlockDnsList {
    /** No list needs more; a longer one is rejected rather than cut. */
    const val MAX_SERVERS = 32
    const val MAX_BYTES = 4 * 1024
    /** Custom servers the user may add on top of the list. */
    const val MAX_CUSTOM = 8

    /** The bundled list (the Android asset unlock/dns.txt, copied into core resources at build time). */
    fun bundled(): List<String> = UnlockDnsList::class.java.getResourceAsStream("/unlock/dns.txt")
        ?.use { parse(String(it.readNBytes(MAX_BYTES), Charsets.UTF_8)) }?.takeIf { it.isNotEmpty() } ?: FALLBACK

    /** Lenient parse: comments and blanks skipped, anything not a public IPv4 dropped, duplicates removed. */
    fun parse(text: String): List<String> = text.lineSequence().map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() && publicIpv4(it) }.distinct().take(MAX_SERVERS).toList()

    /** Strict check for a list from a verified resolver pack: all public IPv4, 1..[MAX_SERVERS]. */
    fun validatePack(text: String): List<String>? {
        if (text.length > MAX_BYTES) return null
        val entries = text.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.toList()
        if (entries.isEmpty() || entries.size > MAX_SERVERS || !entries.all(::publicIpv4)) return null
        return entries.distinct()
    }

    sealed class CustomResult {
        data class Added(val ip: String) : CustomResult()
        object Invalid : CustomResult()
        object Duplicate : CustomResult()
        object Full : CustomResult()
    }

    /** A public IPv4 literal, not already listed, within [MAX_CUSTOM] (the Android rule). */
    fun validateCustom(input: String, listed: List<String>, custom: List<String>): CustomResult {
        val ip = input.trim().removeSuffix(":53")
        if (!publicIpv4(ip)) return CustomResult.Invalid
        val canonical = ip.split('.').joinToString(".") { it.toInt().toString() }
        if (canonical in listed || canonical in custom) return CustomResult.Duplicate
        if (custom.size >= MAX_CUSTOM) return CustomResult.Full
        return CustomResult.Added(canonical)
    }

    private val V4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    /** A dotted IPv4 that is not private, loopback, link-local, CGNAT, multicast, reserved or documentation. */
    fun publicIpv4(text: String): Boolean {
        val m = V4.matchEntire(text.trim()) ?: return false
        val o = m.groupValues.drop(1).map { it.toInt() }
        if (o.any { it > 255 }) return false
        val (a, b, c) = o
        return !(a == 0 || a == 10 || a == 127 || a >= 224 || (a == 169 && b == 254) || (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) || (a == 100 && b in 64..127) || (a == 192 && b == 0 && c == 2) ||
            (a == 198 && b in 18..19) || (a == 198 && b == 51 && c == 100) || (a == 203 && b == 0 && c == 113))
    }

    /** Mirrors the Android asset; used only when the resource cannot be read. */
    val FALLBACK = listOf("143.20.64.55", "193.233.112.67", "45.13.237.213", "5.175.161.3")
}

/** How an Unlock DNS server did in its last check, as the sheet shows it. */
@Serializable enum class ServerHealth { UNKNOWN, HEALTHY, SLOW, BLOCKED }

@Serializable enum class BlockReason { NO_ANSWER, HIJACKED, INTERCEPTED, NO_UNLOCK_ANSWER, UNLOCK_UNREACHABLE }

/** Anti-censorship query shapes (CircumVolve, ACM CCS 2026, Table 2), off by default, as on Android. */
@Serializable enum class QueryShape(val key: String) {
    TC_Z("tc_z"), Z("z"), TC("tc"), COUNT_CLAIM("count"), POINTER_CHAIN("chain");
    companion object { fun of(key: String?): QueryShape? = entries.firstOrNull { it.key == key } }
}

@Serializable
data class ServerCheck(
    val ip: String,
    val health: ServerHealth,
    val latencyMs: Long? = null,
    val reason: BlockReason? = null,
    val checkedAt: Long = 0L,
    val shape: QueryShape? = null,
    /** Its UDP answers are rewritten on the path but its TCP/53 answers are its own: it is asked over TCP. */
    val tcp: Boolean = false,
) {
    val usable: Boolean get() = health == ServerHealth.HEALTHY || health == ServerHealth.SLOW
}

/** One DNS answer as the probe saw it. */
data class Lookup(val ips: List<String>, val ms: Long, val intercepted: Boolean = false)

/** The network side of a health check; [UnlockDnsWire.Probe] on the wire, a fake in tests. */
interface UnlockProbe {
    fun lookup(server: String, name: String, timeoutMs: Int): Lookup?
    fun reach(ip: String, port: Int, timeoutMs: Int): Long?
    fun lookupTcp(server: String, name: String, timeoutMs: Int): Lookup? = null
}

/** The Android UnlockDnsHealth checks, ranking and pick, unchanged in behaviour. */
object UnlockDnsHealth {
    const val CONTROL_NAME = "one.one.one.one"
    val CONTROL_ANSWERS = setOf("1.1.1.1", "1.0.0.1")
    const val UNLOCK_PROBE = "gemini.google.com"
    const val ROOT_CONTROL_NAME = "a.root-servers.net"
    val ROOT_CONTROL_ANSWERS = setOf("198.41.0.4")
    const val SLOW_MS = 400L
    const val LOOKUP_TIMEOUT_MS = 1_800
    const val REACH_TIMEOUT_MS = 2_500
    const val REACH_TRIES = 2
    const val PARALLELISM = 4
    const val DEADLINE_MS = 12_000L
    const val SHAPE_BUDGET_MS = 5_000L

    /** Iran's filter answers 10.10.34.x; any private or bogon address for a public name is forged. */
    fun poisoned(ip: String): Boolean = ip.startsWith("10.10.34.") || !UnlockDnsList.publicIpv4(ip)

    fun hijacked(ips: List<String>): Boolean = ips.isEmpty() || ips.any(::poisoned) || ips.any { it !in CONTROL_ANSWERS }
    fun filtered(ips: List<String>): Boolean = ips.isNotEmpty() && ips.all(::poisoned)

    enum class ControlVerdict { OK, OK_OVER_TCP, OK_BY_ROOT, HIJACKED }

    fun controlVerdict(udp: List<String>, tcp: List<String>?, root: () -> List<String>?): ControlVerdict = when {
        !hijacked(udp) -> ControlVerdict.OK
        tcp != null && !hijacked(tcp) -> ControlVerdict.OK_OVER_TCP
        filtered(udp) && (tcp == null || tcp.isEmpty() || filtered(tcp)) &&
            root()?.let { it.isNotEmpty() && it.all { a -> a in ROOT_CONTROL_ANSWERS } } == true -> ControlVerdict.OK_BY_ROOT
        else -> ControlVerdict.HIJACKED
    }

    fun check(ip: String, probe: UnlockProbe, now: Long = System.currentTimeMillis()): ServerCheck {
        fun blocked(reason: BlockReason, ms: Long? = null) = ServerCheck(ip, ServerHealth.BLOCKED, ms, reason, now)
        val control = probe.lookup(ip, CONTROL_NAME, LOOKUP_TIMEOUT_MS) ?: return blocked(BlockReason.NO_ANSWER)
        if (control.intercepted) return blocked(BlockReason.INTERCEPTED, control.ms)
        var overTcp = false
        var controlMs = control.ms
        if (hijacked(control.ips)) {
            val tcp = probe.lookupTcp(ip, CONTROL_NAME, LOOKUP_TIMEOUT_MS)
            when (controlVerdict(control.ips, tcp?.ips) { probe.lookup(ip, ROOT_CONTROL_NAME, LOOKUP_TIMEOUT_MS)?.takeIf { !it.intercepted }?.ips }) {
                ControlVerdict.HIJACKED -> return blocked(BlockReason.HIJACKED, control.ms)
                ControlVerdict.OK_OVER_TCP -> { overTcp = true; controlMs = tcp?.ms ?: control.ms }
                else -> Unit
            }
        }
        val unlock = if (overTcp) probe.lookupTcp(ip, UNLOCK_PROBE, LOOKUP_TIMEOUT_MS) else probe.lookup(ip, UNLOCK_PROBE, LOOKUP_TIMEOUT_MS)
        if (unlock == null || unlock.intercepted || unlock.ips.isEmpty() || unlock.ips.any(::poisoned)) {
            return blocked(if (unlock?.intercepted == true) BlockReason.INTERCEPTED else BlockReason.NO_UNLOCK_ANSWER, controlMs)
        }
        val reachable = unlock.ips.distinct().take(REACH_TRIES).any { probe.reach(it, 443, REACH_TIMEOUT_MS) != null }
        val latency = minOf(controlMs, unlock.ms)
        if (!reachable) return blocked(BlockReason.UNLOCK_UNREACHABLE, latency)
        return ServerCheck(ip, if (latency > SLOW_MS) ServerHealth.SLOW else ServerHealth.HEALTHY, latency, null, now, tcp = overTcp)
    }

    val SHAPEABLE = setOf(BlockReason.HIJACKED, BlockReason.INTERCEPTED, BlockReason.NO_UNLOCK_ANSWER)

    /** [check], then each [QueryShape] within [SHAPE_BUDGET_MS] when plain failed for a shapeable reason. */
    fun checkShaped(ip: String, plain: UnlockProbe, shaped: (QueryShape) -> UnlockProbe, now: Long = System.currentTimeMillis(),
                    clock: () -> Long = System::currentTimeMillis): ServerCheck {
        val first = check(ip, plain, now)
        if (first.usable || first.reason !in SHAPEABLE) return first
        val started = clock()
        for (shape in QueryShape.entries) {
            if (clock() - started >= SHAPE_BUDGET_MS) break
            val r = check(ip, shaped(shape), now)
            if (r.usable) return r.copy(shape = shape)
        }
        return first
    }

    fun networkRewritesDns(checks: List<ServerCheck>): Boolean =
        checks.isNotEmpty() && checks.none { it.usable } && checks.all { it.reason == BlockReason.HIJACKED || it.reason == BlockReason.INTERCEPTED }

    /** Healthy first, then Slow, then not yet checked, then Blocked; fastest first within each. */
    fun rank(checks: List<ServerCheck>): List<ServerCheck> = checks.sortedWith(
        compareBy<ServerCheck> { order(it.health) }.thenBy { it.latencyMs ?: Long.MAX_VALUE }.thenBy { it.ip })

    private fun order(h: ServerHealth) = when (h) { ServerHealth.HEALTHY -> 0; ServerHealth.SLOW -> 1; ServerHealth.UNKNOWN -> 2; ServerHealth.BLOCKED -> 3 }

    /** Auto: the fastest usable server. Manual: the user's choice while it is still listed, else auto. */
    fun pick(checks: List<ServerCheck>, autoPick: Boolean, manual: String?): String? {
        if (!autoPick && manual != null && checks.any { it.ip == manual }) return manual
        return rank(checks).firstOrNull { it.usable }?.ip
    }

    fun next(checks: List<ServerCheck>, current: String): String? = rank(checks).firstOrNull { it.usable && it.ip != current }?.ip

    fun checkAll(servers: List<String>, parallelism: Int = PARALLELISM, deadlineMs: Long = DEADLINE_MS, now: Long = System.currentTimeMillis(),
                 checker: (String) -> ServerCheck): List<ServerCheck> {
        if (servers.isEmpty()) return emptyList()
        val list = servers.distinct()
        val pool = Executors.newFixedThreadPool(parallelism.coerceIn(1, list.size))
        return try {
            val futures = pool.invokeAll(list.map { ip -> Callable { runCatching { checker(ip) }.getOrNull() } }, deadlineMs, TimeUnit.MILLISECONDS)
            rank(list.mapIndexed { i, ip ->
                val f = futures[i]
                (if (f.isCancelled) null else runCatching { f.get() }.getOrNull()) ?: ServerCheck(ip, ServerHealth.BLOCKED, null, BlockReason.NO_ANSWER, now)
            })
        } finally { pool.shutdownNow() }
    }

    /** Services the Home badges verify through the active server. */
    @Serializable enum class Service(val host: String) {
        GEMINI("gemini.google.com"), CHATGPT("chatgpt.com"), AI_STUDIO("aistudio.google.com"), ANDROID_DEV("developer.android.com")
    }

    /** [service] resolves through [server] to public addresses that accept TCP/443 (the relay is reachable). */
    fun verify(server: String, service: Service, probe: UnlockProbe): Boolean {
        val answer = probe.lookup(server, service.host, LOOKUP_TIMEOUT_MS) ?: return false
        if (answer.intercepted || answer.ips.isEmpty() || answer.ips.any(::poisoned)) return false
        return answer.ips.distinct().take(REACH_TRIES).any { probe.reach(it, 443, REACH_TIMEOUT_MS) != null }
    }
}

/** DNS on the wire: A questions, answers, UDP/TCP exchange, query shapes (Android UnlockDnsWire + UnlockDnsShaping). */
object UnlockDnsWire {
    const val MAX_MESSAGE = 4096
    private val random = SecureRandom()

    fun query(name: String, type: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        val id = random.nextInt(0x10000)
        out.write(id shr 8); out.write(id); out.write(0x01); out.write(0x00)
        out.write(0); out.write(1); repeat(6) { out.write(0) }
        name.trimEnd('.').split('.').forEach { label ->
            val b = label.toByteArray(Charsets.US_ASCII)
            require(b.size in 1..63) { "bad label" }
            out.write(b.size); out.write(b)
        }
        out.write(0); out.write(type shr 8); out.write(type); out.write(0); out.write(1)
        return out.toByteArray()
    }

    private fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff)

    /** Skips a (possibly compressed) name starting at [start]; the offset after it, or -1. */
    private fun skipName(b: ByteArray, start: Int): Int {
        var p = start
        var guard = 0
        while (p < b.size && guard++ < 128) {
            val l = b[p].toInt() and 0xff
            if (l == 0) return p + 1
            if (l and 0xC0 == 0xC0) return if (p + 1 < b.size) p + 2 else -1
            if (l > 63) return -1
            p += 1 + l
        }
        return -1
    }

    /** True when [response] answers [query]: same ID, QR set, one question equal to it (letter case aside). */
    fun isResponseTo(query: ByteArray, response: ByteArray): Boolean {
        if (response.size < 12 || query.size < 12) return false
        if (response[0] != query[0] || response[1] != query[1]) return false
        if (response[2].toInt() and 0x80 == 0) return false
        if (u16(response, 4) != 1) return false
        val qEnd = skipName(query, 12).takeIf { it > 0 } ?: return false
        val rEnd = skipName(response, 12).takeIf { it > 0 } ?: return false
        if (qEnd != rEnd || rEnd + 4 > response.size || qEnd + 4 > query.size) return false
        for (i in 12 until qEnd) if (lower(query[i]) != lower(response[i])) return false
        return u16(query, qEnd) == u16(response, rEnd) && u16(query, qEnd + 2) == u16(response, rEnd + 2)
    }

    /** The A record addresses in [response] (empty when none or unreadable). */
    fun addresses(response: ByteArray): List<String> = runCatching {
        if (response.size < 12) return emptyList()
        val qd = u16(response, 4); val an = u16(response, 6)
        var p = 12
        repeat(qd) { p = skipName(response, p); if (p < 0) return emptyList(); p += 4 }
        val out = mutableListOf<String>()
        repeat(an) {
            p = skipName(response, p); if (p < 0 || p + 10 > response.size) return out
            val type = u16(response, p); val len = u16(response, p + 8); p += 10
            if (p + len > response.size) return out
            if (type == 1 && len == 4) out += (0 until 4).joinToString(".") { (response[p + it].toInt() and 0xff).toString() }
            p += len
        }
        out
    }.getOrDefault(emptyList())

    fun rcode(response: ByteArray): Int = if (response.size >= 4) response[3].toInt() and 0x0f else -1
    fun truncated(response: ByteArray): Boolean = response.size >= 3 && response[2].toInt() and 0x02 != 0

    private fun lower(b: Byte): Int = (b.toInt() and 0xff).let { if (it in 65..90) it + 32 else it }

    /** One exchange: the response, its round trip, and whether an address other than [server] answered. */
    data class Exchange(val response: ByteArray, val ms: Long, val intercepted: Boolean = false)

    /** UDP/53 to [server]; falls back to TCP when the answer is truncated. Null on silence. */
    fun exchange(server: String, query: ByteArray, timeoutMs: Int): Exchange? {
        val target = InetAddress.getByName(server)
        val started = System.nanoTime()
        DatagramSocket().use { s ->
            s.soTimeout = timeoutMs
            s.send(DatagramPacket(query, query.size, InetSocketAddress(target, 53)))
            val buf = ByteArray(MAX_MESSAGE)
            val deadline = started + timeoutMs * 1_000_000L
            while (System.nanoTime() < deadline) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { return null }
                val r = buf.copyOf(p.length)
                if (!isResponseTo(query, r) && !(r.size >= 2 && r[0] == query[0] && r[1] == query[1])) continue
                val ms = (System.nanoTime() - started) / 1_000_000
                val intercepted = p.address != target
                if (!intercepted && truncated(r)) return exchangeTcp(server, query, timeoutMs)
                return Exchange(r, ms, intercepted)
            }
        }
        return null
    }

    /** TCP/53 to [server] (two-byte length prefix). Null on failure. */
    fun exchangeTcp(server: String, query: ByteArray, timeoutMs: Int): Exchange? = runCatching {
        val started = System.nanoTime()
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getByName(server), 53), timeoutMs)
            s.soTimeout = timeoutMs
            DataOutputStream(s.getOutputStream()).apply { writeShort(query.size); write(query); flush() }
            val input = DataInputStream(s.getInputStream())
            val len = input.readUnsignedShort()
            if (len !in 12..MAX_MESSAGE) return null
            val r = ByteArray(len).also { input.readFully(it) }
            if (r[0] != query[0] || r[1] != query[1]) return null
            Exchange(r, (System.nanoTime() - started) / 1_000_000)
        }
    }.getOrNull()

    /** [query] rewritten with [shape] (same ID, RD/AD/CD bits and single question; EDNS dropped). Null when not plain. */
    fun shape(query: ByteArray, shape: QueryShape): ByteArray? {
        val end = skipName(query, 12)
        if (end < 0 || end + 4 > query.size || u16(query, 4) != 1 || query[2].toInt() and 0xF8 != 0) return null
        val name = query.copyOfRange(12, end)
        if (name.any { (it.toInt() and 0xC0) == 0xC0 }) return null
        val header = ByteArray(12)
        header[0] = query[0]; header[1] = query[1]
        header[2] = (query[2].toInt() and 0x01).toByte(); header[3] = (query[3].toInt() and 0x30).toByte(); header[5] = 1
        val tail = query.copyOfRange(end, end + 4)
        when (shape) {
            QueryShape.TC_Z -> { header[2] = (header[2].toInt() or 0x02).toByte(); header[3] = (header[3].toInt() or 0x40).toByte() }
            QueryShape.Z -> header[3] = (header[3].toInt() or 0x40).toByte()
            QueryShape.TC -> header[2] = (header[2].toInt() or 0x02).toByte()
            QueryShape.COUNT_CLAIM -> header[7] = 1
            QueryShape.POINTER_CHAIN -> {
                val out = ByteArrayOutputStream()
                out.write(header); out.write(pointer(CHAIN_START)); out.write(tail)
                for (i in 1..CHAIN_LINKS) out.write(pointer(CHAIN_START + 2 * i))
                out.write(name)
                return out.toByteArray()
            }
        }
        return header + name + tail
    }

    private const val CHAIN_LINKS = 20
    private const val CHAIN_START = 18
    private fun pointer(offset: Int) = byteArrayOf((0xC0 or (offset shr 8)).toByte(), offset.toByte())

    /**
     * The resolver's answer to a shaped question turned back into an answer to [original]: its question bytes and letter
     * case, Z bit cleared. Null when the resolver refused the shape (FORMERR/NOTIMP) or echoed another question.
     */
    fun restore(original: ByteArray, response: ByteArray): ByteArray? {
        val end = skipName(original, 12)
        if (end < 0 || response.size < end + 4 || response.size > MAX_MESSAGE) return null
        if (response[0] != original[0] || response[1] != original[1]) return null
        if (response[2].toInt() and 0x80 == 0 || response[2].toInt() and 0x78 != 0 || u16(response, 4) != 1) return null
        val rc = rcode(response)
        if (rc == 1 || rc == 4) return null
        for (i in 12 until end) if (lower(response[i]) != lower(original[i])) return null
        if (u16(response, end) != u16(original, end) || u16(response, end + 2) != u16(original, end + 2)) return null
        val out = response.copyOf()
        System.arraycopy(original, 12, out, 12, end - 12)
        out[3] = (out[3].toInt() and 0x40.inv()).toByte()
        return out.takeIf { isResponseTo(original, it) }
    }

    /** A shaped question over UDP, restored to an answer to [query]. */
    fun exchangeShaped(server: String, query: ByteArray, shape: QueryShape, timeoutMs: Int): Exchange? {
        val shaped = shape(query, shape) ?: return null
        val target = InetAddress.getByName(server)
        val started = System.nanoTime()
        return runCatching {
            DatagramSocket().use { s ->
                s.soTimeout = timeoutMs
                s.send(DatagramPacket(shaped, shaped.size, InetSocketAddress(target, 53)))
                val buf = ByteArray(MAX_MESSAGE)
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                val restored = restore(query, buf.copyOf(p.length)) ?: return null
                Exchange(restored, (System.nanoTime() - started) / 1_000_000, p.address != target)
            }
        }.getOrNull()
    }

    /** True when an answer carries a filter or bogon address. */
    fun poisoned(response: ByteArray): Boolean = addresses(response).any(UnlockDnsHealth::poisoned)

    /** The health-check probe on the real wire (optionally with one [shape]). */
    class Probe(private val shape: QueryShape? = null) : UnlockProbe {
        private fun ask(server: String, name: String, timeoutMs: Int, tcp: Boolean): Lookup? = runCatching {
            val q = query(name)
            val e = when {
                tcp -> exchangeTcp(server, q, timeoutMs)
                shape != null -> exchangeShaped(server, q, shape, timeoutMs)
                else -> exchange(server, q, timeoutMs)
            } ?: return null
            Lookup(addresses(e.response), e.ms, e.intercepted)
        }.getOrNull()
        override fun lookup(server: String, name: String, timeoutMs: Int) = ask(server, name, timeoutMs, tcp = false)
        override fun lookupTcp(server: String, name: String, timeoutMs: Int) = ask(server, name, timeoutMs, tcp = true)
        override fun reach(ip: String, port: Int, timeoutMs: Int): Long? = runCatching {
            val started = System.nanoTime()
            Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(ip), port), timeoutMs) }
            (System.nanoTime() - started) / 1_000_000
        }.getOrNull()
    }

    /**
     * Answers one app question from [server] (the Android ShapedForwarder order): TCP when the server is TCP-only, else
     * plain UDP; with [shaping] on and a filtered plain answer, each shape in turn within 2.5 s. Null on silence.
     */
    fun forward(server: String, query: ByteArray, tcpOnly: Boolean, shaping: Boolean, preferred: QueryShape?, timeoutMs: Int = 2_500): ByteArray? {
        if (tcpOnly) return exchangeTcp(server, query, timeoutMs)?.response
        if (preferred != null) runCatching { exchangeShaped(server, query, preferred, 1_000) }.getOrNull()
            ?.takeIf { !it.intercepted && !poisoned(it.response) }?.let { return it.response }
        val plain = runCatching { exchange(server, query, timeoutMs) }.getOrNull()
        if (plain != null && !plain.intercepted && (!shaping || !poisoned(plain.response))) return plain.response
        if (!shaping) return null
        val started = System.currentTimeMillis()
        for (shape in QueryShape.entries) {
            if (System.currentTimeMillis() - started >= 2_500) break
            val a = runCatching { exchangeShaped(server, query, shape, 1_000) }.getOrNull() ?: continue
            if (!a.intercepted && !poisoned(a.response)) return a.response
        }
        return plain?.takeIf { !it.intercepted }?.response
    }

}

/** What Unlock mode keeps between runs: the custom servers, auto-pick or the manual pick, shaping, last checks. */
@Serializable
data class UnlockSettings(
    val autoPick: Boolean = true,
    val manual: String? = null,
    val custom: List<String> = emptyList(),
    val shaping: Boolean = false,
    val checks: List<ServerCheck> = emptyList(),
) {
    /** The official list followed by the custom servers; each with its last check. */
    fun rows(official: List<String>): List<Pair<String, Boolean>> = official.map { it to false } + custom.filter { it !in official }.map { it to true }
}
