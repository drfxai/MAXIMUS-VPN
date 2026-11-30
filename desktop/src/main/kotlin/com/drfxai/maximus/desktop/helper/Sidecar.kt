package com.drfxai.maximus.desktop.helper

import com.example.core.SecretRedactor
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Bounded, redacted log shared by the helper and its sidecars. */
class LogBook(private val max: Int = 2000, private val fileSink: File? = null) {
    private val lines = ArrayDeque<String>()
    @Synchronized fun add(source: String, line: String) {
        val text = "${java.time.LocalTime.now().withNano(0)} [$source] ${SecretRedactor.redact(line).take(800)}"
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
                    synchronized(tail) { tail.addLast(SecretRedactor.redact(line).take(400)); while (tail.size > 30) tail.removeFirst() }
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
    fun awaitReady(seconds: Long, cancelled: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < deadline) {
            if (cancelled()) return false
            if (readyLatch.await(250, TimeUnit.MILLISECONDS)) return alive()
        }
        return false
    }

    fun alive(): Boolean = process?.isAlive == true
    fun lastLines(): List<String> = synchronized(tail) { tail.toList() }

    fun stop() {
        val p = process ?: return
        if (p.isAlive) {
            // Child processes first (sing-box has none; Radiance and Psiphon may), then the program itself.
            p.descendants().forEach { runCatching { it.destroy() } }
            p.destroy()
            if (!p.waitFor(3, TimeUnit.SECONDS)) { p.descendants().forEach { runCatching { it.destroyForcibly() } }; p.destroyForcibly() }
        }
    }
}

object Ports {
    /** A free loopback port (there is a short race until the engine binds it; the engine then reports PORT_IN_USE). */
    fun free(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
}
