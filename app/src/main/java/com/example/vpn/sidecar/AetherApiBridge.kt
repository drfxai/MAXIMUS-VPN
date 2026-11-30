package com.example.vpn.sidecar

import com.example.data.model.AppSettings
import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.verify.Dialer
import com.example.vpn.verify.TrafficCheck
import com.example.vpn.verify.Socks5
import com.example.xray.XrayLogManager
import java.io.File

/** Account HTTPS only: never puts the WARP transport itself inside Direct. */
object AetherApiBridge {
    internal const val INCOMPATIBLE_OOB = "Forced Direct OOB account access is incompatible with the selected exit or relay"

    /**
     * Fixed, non-sensitive reason: both WARP account hosts failed TLS through Direct OOB and this carrier has
     * no saved identity, so the native engine would only wait out its whole window on the same blocked
     * registration (seen on a filtered mobile network: TLS_HANDSHAKE_FAILED, then a 180 s "gateway scan" timeout). A carrier
     * with a saved identity still starts: Aether reuses it when the account refresh cannot be reached.
     */
    const val UNREACHABLE_WITHOUT_IDENTITY =
        "WARP API registration failed: account API unreachable (TLS) on this network and no saved identity for this carrier"

    /**
     * Whether to stop before the native engine starts: probe failed, nothing saved, automatic route only. Not when the
     * engine's own account API lanes are on ([com.example.vpn.connections.WarpApiLane]): its OOB ClientHello lane or
     * the user's relay can still register where Android TLS through Direct OOB could not.
     */
    fun failFastWithoutIdentity(apiRoute: String, apiReachable: Boolean, hasIdentity: Boolean, laneFallback: Boolean = false): Boolean =
        apiRoute == "auto" && !apiReachable && !hasIdentity && !laneFallback

    private class NoIdentity : IllegalStateException(UNREACHABLE_WITHOUT_IDENTITY)

    fun allowed(options: AetherSettings) = options.apiRoute != "native" &&
        !BuiltinExitNode.needed(options) && options.tor == "off" && options.psiphon == "off"

    fun keyKind(profile: VlessProfile) = AetherIdentityStore.kindForTransport(
        ProfileExtras.read(profile).optString("carrier"))
    fun hasStoredKeys(profile: VlessProfile): Boolean {
        val root = AetherSidecar.identityDirectory?.invoke() ?: return false
        return AetherIdentityStore.hasStored(root, keyKind(profile))
    }
    /** Distinguish shared API outages from a failure specific to MASQUE or WireGuard signup. */
    const val API_UNAVAILABLE = "api-unavailable"
    fun registrationFailed(cause: String) = cause.startsWith("WARP API registration failed")
    fun bootstrapBlocked(cause: String) = registrationFailed(cause) &&
        listOf("TLS", "certificate", "timed out", "network operation", "closed or refused",
            "rate limited", "API unreachable").any { cause.contains(it, ignoreCase = true) }
    fun skipAfterBootstrapFailure(profile: VlessProfile, failedKinds: Set<String>): Boolean =
        (API_UNAVAILABLE in failedKinds || keyKind(profile) in failedKinds) && !hasStoredKeys(profile)

    /** Check the actual WARP API TLS identity, not a generic website that may be reachable
     * through Direct OOB while both Cloudflare registration hosts are blocked.
     * An HTTP error status still proves TLS/HTTP reachability; it does not prove signup will work.
     */
    internal fun apiHostsForProbe(options: AetherSettings): List<String> {
        val selected = options.apiHost.ifBlank { options.apiSni }
        return if (selected.isNotBlank()) listOf(selected)
            else listOf("api.devices.cloudflare.com", "api.cloudflareclient.com")
    }

    private fun apiTlsReachable(options: AetherSettings, endpoint: Socks5.Endpoint): Boolean {
        val pinnedAddress = options.apiAddress.trim()
        val dialer = Dialer { host, port, timeout ->
            Socks5.connect(endpoint, pinnedAddress.ifBlank { host }, port, timeout)
        }
        val probe = TrafficCheck(dialer, stepTimeoutMs = 6_000)
        for (host in apiHostsForProbe(options)) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            try {
                val response = probe.exchange(TrafficCheck.Target(host, 443, "/"), "HEAD", null, keepBody = false)
                if (response.status in 200..599) return true
            } catch (e: Exception) {
                if (e is InterruptedException || e is java.util.concurrent.CancellationException) throw e
                // The other authenticated hostname may still work.
            }
        }
        return false
    }

    fun start(profile: VlessProfile, settings: AppSettings, parent: SidecarContext): BuiltinExitNode.Started? {
        val extras = ProfileExtras.read(profile)
        val options = AetherSettings.read(extras)
        if (!allowed(options)) {
            check(options.apiRoute != "oob") { INCOMPATIBLE_OOB }
            return null
        }
        // A saved identity still calls refresh_profile before scanning. Keep those
        // authenticated account requests on the same reachable route as registration;
        // otherwise H3/reconnect silently falls back to blocked native API TLS.
        val executable = Sidecars.executable(ServerlessSidecar)
        if (executable == null) {
            check(options.apiRoute == "auto") { "Direct API runtime is missing" }
            return null
        }
        val context = parent.copy(workDir = File(parent.workDir, "api-oob").apply { mkdirs() },
            executable = executable, socksPort = Sidecars.freeLoopbackPort(),
            socksUser = Sidecars.randomToken(9), socksPass = Sidecars.randomToken())
        val direct = ServerlessSidecar.profile("oob", extras.optString("family", "auto"))
        var started: RunningEngine? = null
        try {
            val launch = ServerlessSidecar.prepare(direct, settings, context)
            val process = SidecarProcess.start("aether-api-oob", launch, context.workDir, context.socksPort)
            started = process
            check(process.awaitReady(launch.readyTimeoutMs)) { "Direct API bridge did not start" }
            val endpoint = Socks5.Endpoint("127.0.0.1", context.socksPort, context.socksUser, context.socksPass)
            if (!apiTlsReachable(options, endpoint) || !process.isAlive) {
                val lanes = com.example.vpn.connections.WarpApiLane.enabled(extras) ||
                    com.example.vpn.connections.WarpApiLane.environment(extras, options).isNotEmpty()
                if (failFastWithoutIdentity(options.apiRoute, apiReachable = false, hasIdentity = hasStoredKeys(profile), laneFallback = lanes)) {
                    XrayLogManager.i("BUILTIN", "aether/api · WARP API TLS unreachable via Direct OOB and no saved identity for ${keyKind(profile)}; not starting a registration that cannot finish")
                    throw NoIdentity()
                }
                if (options.apiRoute == "auto") {
                    XrayLogManager.i("BUILTIN", if (lanes && !hasStoredKeys(profile))
                        "aether/api · WARP API TLS unreachable via Direct OOB; registering through Aether's own account lanes (OOB ClientHello / relay)"
                        else "aether/api · WARP API TLS unreachable via Direct OOB; saved identity is reused, trying native API route for its refresh")
                    process.stop()
                    return null
                }
                error("WARP API TLS unreachable via forced Direct OOB route")
            }
            val account = AetherPlatformApi(endpoint, options.apiAddress.trim())
            val owner = object : RunningEngine {
                override val isAlive get() = process.isAlive
                override val startupFailure get() = process.startupFailure
                override fun awaitReady(timeoutMs: Long) = process.awaitReady(timeoutMs)
                override fun stop() { try { account.close() } finally { process.stop() } }
            }
            XrayLogManager.i("BUILTIN", "aether/api · account HTTPS reachable; account calls use Android TLS through Direct OOB" +
                if (hasStoredKeys(profile)) " (saved identity)" else " (new identity will be registered)")
            return BuiltinExitNode.Started(owner,
                "socks5://${context.socksUser}:${context.socksPass}@127.0.0.1:${context.socksPort}", account.address, account.token)
        } catch (e: Throwable) {
            started?.stop()
            if (e is NoIdentity) throw IllegalStateException(UNREACHABLE_WITHOUT_IDENTITY)
            if (options.apiRoute == "auto" && e is Exception && e !is InterruptedException &&
                e !is java.util.concurrent.CancellationException) {
                XrayLogManager.i("BUILTIN", "aether/api · Direct OOB bootstrap unavailable; using native API route")
                return null
            }
            throw e
        }
    }
}
