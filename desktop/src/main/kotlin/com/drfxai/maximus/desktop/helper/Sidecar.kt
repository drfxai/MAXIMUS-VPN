package com.drfxai.maximus.desktop.helper

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Bounded, redacted log shared by the helper and its sidecars. */
class LogBook(private val max: Int = 2000, private val fileSink: File? = null,
              private val identity: com.drfxai.maximus.core.log.LogPrivacy.Identity = defaultIdentity) {
    companion object {
        /** Secrets AND the Windows user folder, account and PC name are removed before a line is kept or written. */
        val defaultIdentity: com.drfxai.maximus.core.log.LogPrivacy.Identity by lazy { com.drfxai.maximus.core.log.LogPrivacy.Identity.current() }
    }
    private val lines = ArrayDeque<String>()
    @Synchronized fun add(source: String, line: String) {
        val text = "${java.time.LocalTime.now().withNano(0)} [$source] ${com.drfxai.maximus.core.log.LogPrivacy.redact(line, identity).take(800)}"
        fileSink?.let { HelperLog.append(text, it) }
        lines.addLast(text)
        while (lines.size > max) lines.removeFirst()
    }
    @Synchronized fun snapshot(): List<String> = lines.toList()
    @Synchronized fun tail(n: Int): List<String> = lines.toList().takeLast(n)
}

/**
 * One engine program (radiance.exe, psiphon.exe, sing-box.exe). Its output is read line by line into [log] and a
 * short tail kept for the failure reason; [ready] trips the first time a line matches [readyWhen].
 */
class Sidecar(
    val name: String,
    private val command: List<String>,
    private val env: Map<String, String>,
    private val workDir: File,
    private val log: LogBook,
    private val readyWhen: Regex,
    /** Sees every output line before it is redacted for the log (notice parsing; never stored by the caller). */
    private val onLine: ((String) -> Unit)? = null,
) {
    private var process: Process? = null
    private val readyLatch = CountDownLatch(1)
    private val tail = ArrayDeque<String>()
    @Volatile var exitCode: Int? = null
        private set

    fun start(): Sidecar {
        workDir.mkdirs()
        val pb = ProcessBuilder(command).directory(workDir).redirectErrorStream(true)
        // Never inherit proxy settings or the user's secrets into engines; pass only what they need.
        pb.environment().keys.removeIf { it.startsWith("MAXIMUS_") || it.lowercase().endsWith("_proxy") }
        pb.environment().putAll(env)
        val p = pb.start()
        process = p
        log.add(name, "started")
        Thread({
            p.inputStream.bufferedReader(Charsets.UTF_8).useLines { seq ->
                seq.forEach { line ->
                    log.add(name, line)
                    onLine?.let { f -> runCatching { f(line) } }
                    synchronized(tail) { tail.addLast(com.drfxai.maximus.core.log.LogPrivacy.redact(line, LogBook.defaultIdentity).take(400)); while (tail.size > 30) tail.removeFirst() }
                    if (readyLatch.count > 0 && readyWhen.containsMatchIn(line)) readyLatch.countDown()
                }
            }
            exitCode = runCatching { p.waitFor() }.getOrNull()
            log.add(name, "exited with code $exitCode")
            readyLatch.countDown()
        }, "sidecar-$name").apply { isDaemon = true }.start()
        return this
    }

    /** True when ready within [seconds]; false on timeout or when the program exited first. */
    fun awaitReady(seconds: Long, cancelled: () -> Boolean): Boolean = awaitReadyMs(seconds * 1000, cancelled)

    /** As [awaitReady] in milliseconds; [cancelled] is also how a caller gives up early (a stalled Psiphon step). */
    fun awaitReadyMs(millis: Long, cancelled: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (System.nanoTime() < deadline) {
            if (cancelled()) return false
            if (readyLatch.await(250, TimeUnit.MILLISECONDS)) return alive()
        }
        return false
    }

    fun alive(): Boolean = process?.isAlive == true
    /** The running program (tests: its children after [stop]). */
    internal val handle: ProcessHandle? get() = process?.toHandle()
    fun lastLines(): List<String> = synchronized(tail) { tail.toList() }

    fun stop() {
        val p = process ?: return
        // The child processes are listed before anything is stopped: once the program is gone Windows no longer links its
        // children to it (Aether's psiphon.exe for the HTTP/3 handshake through Psiphon would be left running).
        val children = runCatching { p.descendants().toList() }.getOrDefault(emptyList())
        if (p.isAlive) {
            // Child processes first (sing-box has none; Radiance, Psiphon and Aether may), then the program itself.
            children.forEach { runCatching { it.destroy() } }
            p.destroy()
            if (!p.waitFor(3, TimeUnit.SECONDS)) { (children + p.descendants().toList()).forEach { runCatching { it.destroyForcibly() } }; p.destroyForcibly(); p.waitFor(2, TimeUnit.SECONDS) }
        }
        children.filter { it.isAlive }.forEach { runCatching { it.destroyForcibly() } }
    }
}

object Ports {
    /** A free loopback port (there is a short race until the engine binds it; the engine then reports PORT_IN_USE). */
    fun free(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
}
