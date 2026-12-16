package com.example.vpn.sidecar

import java.util.concurrent.ConcurrentHashMap

/**
 * Every engine program the app starts (Tor, Psiphon, the DNS tunnel, ...), for a connection or for a
 * test, is tracked here until it stops. Stop and Disconnect end them all at once, so an engine that is
 * still starting (Tor over Snowflake can take a minute) does not hold the disconnect behind it.
 */
object EngineReaper {
    private val live: MutableSet<RunningEngine> = ConcurrentHashMap.newKeySet()

    /** Wraps [engine] so it is tracked until it is stopped. */
    fun track(engine: RunningEngine): RunningEngine = Tracked(engine).also { live.add(it) }

    /**
     * The engine [track] wrapped, so callers can still read what only that kind of engine reports (Psiphon's notices
     * and dials on [SidecarProcess]). Build 171: `tracked as? SidecarProcess` was always null, so Psiphon's startup
     * notices never reached the report and the TCP-retry skip (#272) could never apply.
     */
    fun underlying(engine: RunningEngine): RunningEngine = (engine as? Tracked)?.engine ?: engine

    private class Tracked(val engine: RunningEngine) : RunningEngine {
        override val isAlive: Boolean get() = engine.isAlive
        override val startupFailure: String? get() = engine.startupFailure
        override val transportGeneration get() = engine.transportGeneration
        override val startupStage: String? get() = engine.startupStage
        override val transportStageSinceMs: Long? get() = engine.transportStageSinceMs
        override val edgeStalled: Boolean get() = engine.edgeStalled
        override fun awaitReady(timeoutMs: Long): Boolean = engine.awaitReady(timeoutMs)
        override fun awaitReadyUnless(timeoutMs: Long, giveUp: () -> Boolean): Boolean = engine.awaitReadyUnless(timeoutMs, giveUp)
        override fun stop() {
            live.remove(this)
            engine.stop()
        }
    }

    val count: Int get() = live.size

    /** Bumped by [stopAll] (Stop, every Connect, a deadline fallback): a sweep scheduled before it is void. */
    private val generation = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Stops every tracked engine, each on its own thread, and returns at once (safe on the main thread);
     * each engine's wait-for-ready then returns.
     */
    fun stopAll() {
        generation.incrementAndGet()
        stopTracked()
    }

    private fun stopTracked(): Int {
        val all = live.toList()
        all.forEach { e ->
            live.remove(e)
            Thread({ runCatching { e.stop() } }, "maximus-engine-stop").apply { isDaemon = true }.start()
        }
        return all.size
    }

    /**
     * After Stop: every engine is stopped at once ([stopAll]), but a test of the cancelled attempt can still be inside a
     * blocking step (a native request, a process start) and start or keep an engine after that moment. 2026-12-08 Iran
     * rig: Smart Connect's Lantern race ("lab-engines/radiance-*") left `libradiance.so` running ~10 minutes after Stop.
     * This sweep runs on its own daemon thread (the service may already be destroyed) after each of [delaysMs]: while
     * no Connect started since ([generation] unchanged) and [stillStopped] holds, it stops whatever is tracked or parked
     * then, and kills any child process of this app still working in one of [roots] (the LAB engine folders), which
     * nothing tracks any more. [log] gets one line per action. Returns at once.
     */
    fun sweepAfterStop(roots: List<java.io.File>, stillStopped: () -> Boolean, log: (String) -> Unit,
                       delaysMs: LongArray = SWEEP_DELAYS_MS) {
        val gen = generation.get()
        Thread({
            for (d in delaysMs) {
                try { Thread.sleep(d) } catch (_: InterruptedException) { return@Thread }
                if (generation.get() != gen || !runCatching(stillStopped).getOrDefault(false)) return@Thread
                val tracked = stopTracked()
                val parked = EngineHandoff.holding
                if (parked) EngineHandoff.clear()
                if (tracked > 0 || parked) log("Stop: ${tracked + (if (parked) 1 else 0)} engine program(s) of the stopped attempt were still " +
                    "running ${d / 1000}s later; stopped now.")
                val killed = runCatching { reapStrays(roots) }.getOrDefault(0)
                if (killed > 0) log("Stop: killed $killed untracked engine process(es) left in the LAB engine folders.")
            }
        }, "maximus-stop-sweep").apply { isDaemon = true }.start()
    }

    /**
     * Kills (SIGKILL) every child process of this app whose working directory is inside one of [roots]. Engines start
     * with their work folder as working directory (SidecarProcess.start), so this finds an engine whose Process object
     * was lost. Only children of this process, read from /proc; nothing else is touched. Returns how many were killed.
     */
    fun reapStrays(roots: List<java.io.File>, proc: java.io.File = java.io.File("/proc"),
                   self: Int = android.os.Process.myPid(), kill: (Int) -> Unit = { android.os.Process.killProcess(it) }): Int {
        val canonical = roots.mapNotNull { runCatching { it.canonicalPath }.getOrNull() }
        if (canonical.isEmpty()) return 0
        var killed = 0
        proc.listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid == self) return@forEach
            if (parentOf(java.io.File(dir, "stat")) != self) return@forEach
            val cwd = runCatching { java.io.File(dir, "cwd").canonicalPath }.getOrNull()
                ?: return@forEach
            if (strayIn(cwd, canonical)) {
                runCatching { kill(pid) }
                killed++
            }
        }
        return killed
    }

    /** Whether a working directory [cwd] lies inside one of [roots] (canonical paths). Pure. */
    internal fun strayIn(cwd: String, roots: List<String>): Boolean =
        roots.any { root -> cwd == root || cwd.startsWith(root.trimEnd('/') + "/") }

    /** The parent pid from a /proc/<pid>/stat file (field 4, after the parenthesised name), or null. */
    internal fun parentOf(stat: java.io.File): Int? = runCatching { parseParent(stat.readText()) }.getOrNull()

    internal fun parseParent(stat: String): Int? {
        val end = stat.lastIndexOf(')')
        if (end < 0) return null
        return stat.substring(end + 1).trim().split(' ').getOrNull(1)?.toIntOrNull()
    }

    val SWEEP_DELAYS_MS = longArrayOf(2_000L, 8_000L, 30_000L)
}
