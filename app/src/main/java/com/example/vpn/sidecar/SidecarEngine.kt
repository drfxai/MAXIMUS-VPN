package com.example.vpn.sidecar

import com.example.data.model.AppSettings
import com.example.data.model.OperationalMode
import com.example.data.model.VlessProfile
import java.io.File

/**
 * An engine that runs as its own program next to the app (Mihomo, Psiphon, Tor's transports, a DNS
 * tunnel). It is shipped in the APK as `lib<binary>.so` so Android installs it executable, and it
 * offers a SOCKS5 port on 127.0.0.1. Xray still owns the TUN, the DNS handling and the kill switch;
 * its only proxy becomes that port, so everything the app enforces still applies.
 *
 * Separate executables retain their licenses and corresponding-source offers; socket separation
 * does not by itself settle the distribution obligations.
 */
interface SidecarEngine {
    /** Matches the EngineRegistry id. */
    val id: String
    /** Executable name without the lib prefix and .so suffix. */
    val binary: String

    fun handles(profile: VlessProfile): Boolean

    /** Why this profile cannot run even though [handles] is true (missing settings), or null. */
    fun problem(profile: VlessProfile): String? = null

    /** Writes whatever the engine needs into [SidecarContext.workDir] and says how to start it. */
    fun prepare(profile: VlessProfile, settings: AppSettings, context: SidecarContext): SidecarLaunch

    /**
     * Engines that run inside the app instead of as a program (Tor, from its library) start here and
     * return the running engine; program engines return null and are started from [prepare]'s command.
     */
    fun startInApp(launch: SidecarLaunch, context: SidecarContext): RunningEngine? = null

    fun startPrepared(profile: VlessProfile, settings: AppSettings, launch: SidecarLaunch, context: SidecarContext): RunningEngine? =
        startInApp(launch, context)
}

/** A started engine, program or in-app. */
interface RunningEngine {
    val isAlive: Boolean
    val startupFailure: String? get() = null
    val transportGeneration: Long get() = 0
    /** Waits until the engine can carry traffic on its SOCKS port, it stops, or [timeoutMs] passes. */
    fun awaitReady(timeoutMs: Long): Boolean
    /**
     * Like [awaitReady], but gives up early once [giveUp] returns true (polled while waiting), e.g. when the engine
     * already reported a failure it will not recover from inside the window. Engines that cannot poll wait normally.
     */
    fun awaitReadyUnless(timeoutMs: Long, giveUp: () -> Boolean): Boolean = awaitReady(timeoutMs)
    /** Aether: the native startup stage last reported (account, identity, scan, transport); null if none yet. */
    val startupStage: String? get() = null
    /** Aether: when (wall clock, ms) the "transport" stage was first reported without readiness; null if not yet. */
    val transportStageSinceMs: Long? get() = null
    /** Aether: the MASQUE edge stopped answering after a validated tunnel ([AetherEdgeStall]); false for other engines. */
    val edgeStalled: Boolean get() = false
    fun stop()
}

data class SidecarContext(
    val workDir: File,
    val executable: File,
    /** Loopback port the engine must offer SOCKS5 on. */
    val socksPort: Int,
    /** Random per-connection login for that port, so other apps on the phone cannot use it. */
    val socksUser: String,
    val socksPass: String,
    val mode: OperationalMode,
    /**
     * When this engine is a non-final hop of an [EngineChain], the loopback SOCKS5 port of the next
     * hop toward the exit. The engine dials the internet through it instead of directly. Null for a
     * lone engine or the exit hop.
     */
    val upstreamSocks: Int? = null,
    /** Credentials of an authenticated next hop, kept only in the private work directory. */
    val upstreamUser: String? = null,
    val upstreamPass: String? = null
)

data class SidecarLaunch(
    val command: List<String>,
    val environment: Map<String, String> = emptyMap(),
    /** Some engines (Psiphon, Tor) need their own network setup before the port answers. */
    val readyTimeoutMs: Long = 15_000,
    /** False when the engine cannot check a SOCKS login (Psiphon, Tor); Xray then sends none. */
    val socksAuth: Boolean = true,
    /**
     * A profile-owned SOCKS login (DNSTT: the login of the SOCKS server at the tunnel's far end).
     * Both or neither; when set they replace the random per-connection login in [SidecarContext].
     */
    val socksUserOverride: String? = null,
    val socksPassOverride: String? = null,
    /**
     * For engines whose port opens before they can carry anything (Psiphon opens it before it has a
     * tunnel): a line of their output that means they now can. Ready then needs both.
     */
    val readyLine: Regex? = null,
    /** Suppress credential-bearing upstream logs; retain fixed failure categories only. */
    val logOutput: Boolean = true
) {
    init {
        require(socksUserOverride.isNullOrEmpty() == socksPassOverride.isNullOrEmpty()) {
            "SOCKS username and password overrides must be provided together"
        }
        require(socksUserOverride.isNullOrEmpty() || socksAuth) {
            "A SOCKS login override needs socksAuth"
        }
    }

    /** The SOCKS username Xray must send: the profile override, else the random login when [socksAuth]. */
    fun resolvedSocksUser(contextUser: String): String? =
        if (!socksAuth) null else socksUserOverride ?: contextUser

    /** The SOCKS password Xray must send: the profile override, else the random login when [socksAuth]. */
    fun resolvedSocksPass(contextPass: String): String? =
        if (!socksAuth) null else socksPassOverride ?: contextPass

    /** Never print a profile SOCKS password. */
    override fun toString(): String =
        "SidecarLaunch(command=$command, socksAuth=$socksAuth, hasSocksOverride=${socksUserOverride != null})"
}
