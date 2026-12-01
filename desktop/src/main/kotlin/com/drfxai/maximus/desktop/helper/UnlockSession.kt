package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.core.ipc.UnlockRequest
import com.drfxai.maximus.core.unlock.UnlockDnsHealth
import com.drfxai.maximus.core.unlock.UnlockDnsWire
import com.drfxai.maximus.desktop.AppPaths
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unlock mode on Windows (the Android UnlockDnsSession): no tunnel, only DNS. A loopback forwarder (127.0.0.1:53 and
 * [::1]:53, UDP and TCP) answers every question from the picked Unlock server (TCP when its UDP is rewritten on the
 * path, with the shape that passed its check, and query shaping when on), failing over to the next server when one
 * goes silent; the active adapters' DNS points at it while the session lasts. Their earlier DNS settings are saved to
 * a run file first and put back on disconnect, on helper exit, and on the next helper start after a crash.
 * When port 53 on loopback is taken (Mobile hotspot's DNS proxy), the adapters point at the servers themselves.
 */
class UnlockSession(private val req: UnlockRequest, private val runDir: File, private val log: LogBook,
                    private val shell: (List<String>) -> String = ::powershell) {
    private val running = AtomicBoolean(true)
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "unlock-dns").apply { isDaemon = true } }
    private val sockets = ArrayList<AutoCloseable>()
    @Volatile var index = 0; private set
    @Volatile var lastMs: Long? = null; private set
    val active: String? get() = req.servers.getOrNull(index)?.ip
    @Volatile var forwarding = false; private set

    /** Starts the forwarder and switches the adapters; false (and nothing left changed) when no adapter could be set. */
    fun start(): Boolean {
        if (req.servers.isEmpty()) return false
        forwarding = runCatching { bind() }.onFailure { log.add("unlock", "loopback DNS forwarder unavailable (${it.javaClass.simpleName}); pointing adapters at the servers") }.isSuccess
        val target = if (forwarding) listOf("127.0.0.1") else req.servers.take(2).map { it.ip }
        val ok = runCatching { DnsAdapters.apply(runDir, target, forwarding, shell) }.onFailure { log.add("unlock", "could not set adapter DNS: ${it.message?.take(160)}") }.getOrDefault(false)
        if (!ok) { stop(); return false }
        WindowsDns.flush()
        log.add("unlock", "Unlock DNS on, ${req.servers.size} servers, first ${active}${if (req.shaping) ", query shaping on" else ""}")
        return true
    }

    private fun bind() {
        val loop4 = InetAddress.getByName("127.0.0.1")
        val udp = DatagramSocket(null).apply { reuseAddress = false; bind(InetSocketAddress(loop4, 53)) }
        sockets += udp
        val tcp = ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(loop4, 53), 32) }
        sockets += tcp
        runCatching {
            val loop6 = InetAddress.getByName("::1")
            DatagramSocket(null).apply { bind(InetSocketAddress(loop6, 53)) }.also { sockets += it; serveUdp(it) }
            ServerSocket().apply { bind(InetSocketAddress(loop6, 53), 32) }.also { sockets += it; serveTcp(it) }
        }
        serveUdp(udp); serveTcp(tcp)
    }

    private fun serveUdp(s: DatagramSocket) = Thread({
        val buf = ByteArray(UnlockDnsWire.MAX_MESSAGE)
        while (running.get()) {
            val p = DatagramPacket(buf, buf.size)
            try { s.receive(p) } catch (_: SocketException) { break }
            if (!p.address.isLoopbackAddress) continue
            val q = buf.copyOf(p.length); val from = p.socketAddress
            pool.execute { answer(q)?.let { r -> runCatching { s.send(DatagramPacket(r, r.size, from)) } } }
        }
    }, "unlock-udp").apply { isDaemon = true }.start()

    private fun serveTcp(server: ServerSocket) = Thread({
        while (running.get()) {
            val c = try { server.accept() } catch (_: SocketException) { break }
            pool.execute {
                c.use { sock ->
                    if (!sock.inetAddress.isLoopbackAddress) return@use
                    sock.soTimeout = 8_000
                    runCatching {
                        val input = DataInputStream(sock.getInputStream()); val out = DataOutputStream(sock.getOutputStream())
                        while (running.get()) {
                            val len = input.readUnsignedShort()
                            if (len !in 12..UnlockDnsWire.MAX_MESSAGE) break
                            val q = ByteArray(len).also { input.readFully(it) }
                            val r = answer(q) ?: break
                            out.writeShort(r.size); out.write(r); out.flush()
                        }
                    }
                }
            }
        }
    }, "unlock-tcp").apply { isDaemon = true }.start()

    /** One question: the active server, then the next ones in order when it is silent (it becomes the active one). */
    private fun answer(q: ByteArray): ByteArray? {
        if (q.size < 12) return null
        val start = index
        for (step in req.servers.indices) {
            val i = (start + step) % req.servers.size
            val s = req.servers[i]
            val t0 = System.nanoTime()
            val r = runCatching { UnlockDnsWire.forward(s.ip, q, s.tcp, req.shaping, s.shape) }.getOrNull()
            if (r != null) {
                if (i != index) { index = i; log.add("unlock", "switched to the next Unlock server") }
                lastMs = (System.nanoTime() - t0) / 1_000_000
                return r
            }
        }
        // SERVFAIL so the app retries instead of waiting.
        return q.copyOf().also { it[2] = (it[2].toInt() or 0x80).toByte(); it[3] = ((it[3].toInt() and 0xF0) or 2).toByte() }
    }

    /** Home badges: which services resolve through the active server and open on 443. */
    fun verifyServices(onEach: (UnlockDnsHealth.Service, Boolean) -> Unit) {
        val server = active ?: return
        val probe = UnlockDnsWire.Probe(req.servers.getOrNull(index)?.shape)
        UnlockDnsHealth.Service.entries.forEach { s -> if (running.get()) onEach(s, runCatching { UnlockDnsHealth.verify(server, s, probe) }.getOrDefault(false)) }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        sockets.forEach { runCatching { it.close() } }
        pool.shutdownNow(); pool.awaitTermination(2, TimeUnit.SECONDS)
        runCatching { DnsAdapters.restore(runDir, shell) }.onFailure { log.add("unlock", "could not restore adapter DNS: ${it.message?.take(160)}") }
        WindowsDns.flush()
        log.add("unlock", "Unlock DNS off, adapter DNS restored")
    }

    companion object {
        fun powershell(args: List<String>): String {
            if (!AppPaths.isWindows) throw IllegalStateException("not Windows")
            val p = ProcessBuilder(listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command") + args)
                .redirectErrorStream(true).start()
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
            if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); throw IllegalStateException("powershell timed out") }
            if (p.exitValue() != 0) throw IllegalStateException("powershell exit ${p.exitValue()}: ${out.take(200)}")
            return out
        }
    }
}

/** Saving, switching and restoring the DNS servers of the adapters that are up. */
object DnsAdapters {
    const val RESTORE_FILE = "unlock-dns-restore.json"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable data class Saved(val index: Int, val v4: List<String>, val v6: List<String>)

    /** Lists "index|v4,v4|v6,v6" per adapter that is up (empty lists = DHCP). */
    const val LIST_SCRIPT = "Get-NetAdapter | Where-Object Status -eq 'Up' | ForEach-Object { " +
        "\$i=\$_.ifIndex; \$a=(Get-DnsClientServerAddress -InterfaceIndex \$i -AddressFamily IPv4 -ErrorAction SilentlyContinue).ServerAddresses -join ','; " +
        "\$b=(Get-DnsClientServerAddress -InterfaceIndex \$i -AddressFamily IPv6 -ErrorAction SilentlyContinue).ServerAddresses -join ','; \"\$i|\$a|\$b\" }"

    fun parse(out: String): List<Saved> = out.lineSequence().map { it.trim() }.filter { it.count { c -> c == '|' } == 2 }.mapNotNull { l ->
        val (i, a, b) = l.split('|')
        val idx = i.toIntOrNull() ?: return@mapNotNull null
        Saved(idx, a.split(',').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("127.") }, b.split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "::1" })
    }.toList()

    private val SAFE = Regex("^[0-9a-fA-F:.]+$")
    private fun list(v: List<String>) = v.filter { SAFE.matches(it) }.joinToString(",") { "'$it'" }

    fun applyScript(saved: List<Saved>, v4: List<String>, v6: List<String>): String = saved.joinToString("; ") { s ->
        "Set-DnsClientServerAddress -InterfaceIndex ${s.index} -ServerAddresses @(${list(v4 + v6)})"
    }

    fun restoreScript(saved: List<Saved>): String = saved.joinToString("; ") { s ->
        if (s.v4.isEmpty() && s.v6.isEmpty()) "Set-DnsClientServerAddress -InterfaceIndex ${s.index} -ResetServerAddresses -ErrorAction SilentlyContinue"
        else "Set-DnsClientServerAddress -InterfaceIndex ${s.index} -ServerAddresses @(${list(s.v4 + s.v6)}) -ErrorAction SilentlyContinue"
    }

    fun apply(runDir: File, v4: List<String>, loopback6: Boolean, shell: (List<String>) -> String): Boolean {
        val file = File(runDir, RESTORE_FILE)
        // A file left by a session that did not end cleanly holds the real originals: keep it.
        val saved = if (file.isFile) runCatching { json.decodeFromString<List<Saved>>(file.readText()) }.getOrDefault(emptyList()) else parse(shell(listOf(LIST_SCRIPT)))
        if (saved.isEmpty()) return false
        file.writeText(json.encodeToString(saved))
        shell(listOf(applyScript(saved, v4, if (loopback6) listOf("::1") else emptyList())))
        return true
    }

    /** Puts the saved settings back and deletes the run file; a no-op when nothing was saved. */
    fun restore(runDir: File, shell: (List<String>) -> String) {
        val file = File(runDir, RESTORE_FILE)
        if (!file.isFile) return
        val saved = runCatching { json.decodeFromString<List<Saved>>(file.readText()) }.getOrDefault(emptyList())
        if (saved.isNotEmpty()) shell(listOf(restoreScript(saved)))
        file.delete()
    }
}
