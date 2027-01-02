package com.example.ui.tunnels

import android.content.Context
import com.example.RayApplication
import com.example.data.model.ConnectionState
import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ScriptProgress
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerStore
import com.example.panels.servers.SshShell
import com.example.panels.servers.ToolScript
import com.example.vpn.ServerTester
import com.example.vpn.StopOrigin
import com.example.vpn.VpnController
import com.example.vpn.autopilot.CarrierRanker
import com.example.vpn.autopilot.PathKind
import com.example.vpn.engine.XDriveImport
import com.example.vpn.sidecar.Sidecars
import com.example.vpn.sidecar.SoarSidecar
import com.example.vpn.subscription.ConfigChannelFetcher
import com.example.vpn.tunnels.CarrierType
import com.example.vpn.tunnels.TunnelPrefs
import com.example.vpn.tunnels.TunnelPrefsStore
import com.example.vpn.tunnels.TunnelTelemetry
import com.example.vpn.tunnels.XDriveDirect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** The app's [TunnelsBackend]: repositories, the VPN controller, the owner's pinned SSH servers and the ranker. */
class AppTunnelsBackend(context: Context) : TunnelsBackend {
    private val app = context.applicationContext
    private val rayApp = RayApplication.instance
    override val profiles: Flow<List<VlessProfile>> = rayApp.serverRepository.allProfiles
    override val connection: StateFlow<ConnectionState> = VpnController.connectionState
    override val prefs: TunnelPrefsStore = TunnelPrefs(app)
    @Volatile private var netCache: Pair<String, Long>? = null

    override fun ownerRelays(): List<ManagedServer> = runCatching {
        ServerStore(app).load().filter { it.location == ServerLocation.IRAN && it.canSignIn }
    }.getOrDefault(emptyList())

    override suspend fun runOnRelay(server: ManagedServer, script: ToolScript): Map<String, String> = withContext(Dispatchers.IO) {
        SshShell.open(server).use { shell ->
            val reader = ScriptProgress(onStep = {}, onLog = {})
            val r = shell.run(script.text, RELAY_TIMEOUT_MS) { reader.line(it) }
            if (r.exitCode != 0) {
                val tail = r.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("##") }.toList()
                    .takeLast(2).joinToString(" · ")
                throw IllegalStateException(tail.ifBlank { "The server reported an error (exit ${r.exitCode})" }.take(220))
            }
            reader.results
        }
    }

    override fun carrierOf(profile: VlessProfile): CarrierType {
        val engine = runCatching { Sidecars.isEngineProfile(profile) }.getOrDefault(false)
        val dns = runCatching { ServerTester.isDnsTunnel(profile) }.getOrDefault(false)
        val soar = runCatching { Sidecars.forProfile(profile)?.id == SoarSidecar.ID }.getOrDefault(false)
        return CarrierType.ofLocal(PathKind.of(profile, engine, dns), xdrive = XDriveImport.isXDrive(profile), soar = soar)
    }

    override fun connect(profile: VlessProfile) = VpnController.startVpn(app, profile, exact = true)
    override fun disconnect() { VpnController.stopVpn(app, StopOrigin.ENGINE_PAGE) }
    override fun reconnect() = VpnController.reconnectVpn(app)

    override suspend fun test(profiles: List<VlessProfile>): Map<String, ServerTestStatus> =
        ServerTester.testServers(profiles, realOnly = true).associate { it.serverId to it.status }

    override fun network(): String {
        val now = System.currentTimeMillis()
        netCache?.takeIf { now - it.second < TunnelTelemetry.NETWORK_TTL_MS }?.let { return it.first }
        val key = TunnelTelemetry.network() ?: com.example.vpn.netaware.NetworkAware.key(app)
        netCache = key to now
        return key
    }

    override fun samples(id: String): List<Long> = TunnelTelemetry.samples.of(id)
    override fun exportText(profile: VlessProfile): String = com.example.ui.share.shareText(profile)

    override fun recordTest(network: String, id: String, latencyMs: Long?, ok: Boolean) {
        if (ok) CarrierRanker.shared.success(network, id, latencyMs, null) else CarrierRanker.shared.failure(network, id)
    }

    override fun quarantineLeftMs(network: String, id: String): Long = CarrierRanker.shared.quarantineLeftMs(network, id)
    override fun releaseQuarantine(network: String, id: String) = CarrierRanker.shared.release(network, id)

    override fun channelSettings(): ConfigChannelFetcher.Settings = rayApp.configChannel.store.settings()
    override fun saveChannelSettings(s: ConfigChannelFetcher.Settings) = rayApp.configChannel.store.saveSettings(s)
    override fun channelStatus(): ConfigChannelFetcher.Status = rayApp.configChannel.store.status()
    override suspend fun refreshChannel(): Pair<Boolean, String> = rayApp.configChannel.refresh().let { it.ok to it.message }

    override suspend fun importXDrive(text: String): Result<String> = withContext(Dispatchers.IO) {
        val parsed = XDriveDirect.import(text)
        val p = parsed.getOrNull() ?: return@withContext Result.failure(parsed.exceptionOrNull() ?: IllegalArgumentException("Not an XDRIVE config"))
        runCatching {
            val (inserted, _) = rayApp.serverRepository.insertAllWithDeduplication(listOf(p))
            if (inserted.isEmpty()) "${p.name} (already saved)" else p.name
        }
    }

    companion object {
        const val RELAY_TIMEOUT_MS = 90_000L
    }
}
