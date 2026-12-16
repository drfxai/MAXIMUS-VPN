package com.example.vpn.sidecar

import com.example.data.model.OperationalMode

/**
 * An engine that just carried real requests in a recovery test, kept running for the connect that
 * follows. Starting it again costs another bootstrap (Tor over a filtered network can take minutes and
 * fail where the test passed), so the connect takes this one over instead.
 *
 * One engine at most, for [MAX_AGE_MS]; anything not taken by then is stopped and its work folder
 * deleted. A take only matches the same saved config, engine and mode the test ran with.
 */
object EngineHandoff {
    data class Parked(
        val profileId: String,
        val engineId: String,
        val mode: OperationalMode,
        val engine: RunningEngine,
        val context: SidecarContext,
        val launch: SidecarLaunch,
        val parkedAt: Long
    )

    private var parked: Parked? = null

    /**
     * Bumped by every [clear] (Stop, a new Connect, a network change). A test reads it when it starts and parks only
     * while it is unchanged: 2026-12-08 Iran rig, a Lantern test that passed its last request after Stop parked
     * `libradiance.so` once Stop had already cleared the handoff, and nothing stopped it for ~10 minutes.
     */
    @Volatile private var epoch = 0L

    /** The current epoch, read by a test when it starts (see [park]). */
    fun epoch(): Long = epoch

    /**
     * Keeps [p] for the next connect; a previously parked one is stopped. Refused (false, and [p] is stopped) when the
     * test that found it belongs to an attempt that has ended since [startedAt]: Stop or a newer Connect cleared the
     * handoff ([epoch] moved), or the test's own thread was interrupted or left behind by a cancelled caller.
     */
    @Synchronized
    fun park(p: Parked, startedAt: Long = epoch): Boolean {
        if (startedAt != epoch || Thread.currentThread().isInterrupted || com.example.vpn.Abandonable.abandoned()) {
            discard(p)
            return false
        }
        parked?.let { discard(it) }
        parked = p
        scheduleExpiry(p)
        return true
    }

    /** Whether an engine is parked right now. */
    val holding: Boolean @Synchronized get() = parked != null

    /** A parked engine nobody takes is stopped after [MAX_AGE_MS] even when no later take, park or clear comes. */
    private fun scheduleExpiry(p: Parked) {
        EXPIRY.schedule({
            synchronized(this) {
                if (parked === p) {
                    parked = null
                    discard(p)
                }
            }
        }, MAX_AGE_MS + EXPIRY_GRACE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private val EXPIRY: java.util.concurrent.ScheduledExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "engine-handoff-expiry").apply { isDaemon = true } }
    }

    /**
     * The parked engine when it matches and is still alive; the caller then owns it, and stopping it
     * also deletes its work folder. Anything else parked is stopped.
     */
    @Synchronized
    fun take(profileId: String, engineId: String, mode: OperationalMode, now: Long = System.currentTimeMillis()): Parked? {
        val p = parked ?: return null
        parked = null
        val fits = p.profileId == profileId && p.engineId == engineId && p.mode == mode &&
            now - p.parkedAt in 0..MAX_AGE_MS && p.engine.isAlive
        if (!fits) {
            discard(p)
            return null
        }
        val inner = p.engine
        return p.copy(engine = object : RunningEngine {
            override val isAlive: Boolean get() = inner.isAlive
            override fun awaitReady(timeoutMs: Long): Boolean = inner.awaitReady(timeoutMs)
            override fun stop() {
                try { inner.stop() } finally { runCatching { p.context.workDir.deleteRecursively() } }
            }
        })
    }

    /** Whether [workDir] belongs to the parked engine (its folder must not be deleted yet). */
    @Synchronized
    fun holds(workDir: java.io.File): Boolean = parked?.context?.workDir == workDir

    /** Stops whatever is parked; a test still running from before cannot park afterwards ([epoch]). */
    @Synchronized
    fun clear() {
        epoch++
        parked?.let { discard(it) }
        parked = null
    }

    private fun discard(p: Parked) {
        try { runCatching { p.engine.stop() } } finally { runCatching { p.context.workDir.deleteRecursively() } }
    }

    const val MAX_AGE_MS = 60_000L
    const val EXPIRY_GRACE_MS = 5_000L
}
