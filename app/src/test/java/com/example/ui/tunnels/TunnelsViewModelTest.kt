package com.example.ui.tunnels

import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ToolScript
import com.example.vpn.subscription.ConfigChannelFetcher
import com.example.vpn.tunnels.CarrierType
import com.example.vpn.tunnels.RelayAutopilotBuild229Test
import com.example.vpn.tunnels.TunnelHealth
import com.example.vpn.tunnels.TunnelItem
import com.example.vpn.tunnels.TunnelPrefsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

/** Build 229: the Tunnels tab's ViewModel against a fake backend (no Android, no SSH). */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelsViewModelTest {

    private class Fake(relays: List<ManagedServer>) : TunnelsBackend {
        val profileFlow = MutableStateFlow<List<VlessProfile>>(emptyList())
        val conn = MutableStateFlow(ConnectionState())
        override val profiles = profileFlow
        override val connection: StateFlow<ConnectionState> = conn
        override val prefs = TunnelPrefsStore.InMemory()
        val servers = relays
        val scripts = mutableListOf<String>()
        var state = RelayAutopilotBuild229Test.STATE
        var relayError: String? = null
        val connected = mutableListOf<String>()
        var stops = 0
        var restarts = 0
        val recorded = mutableListOf<Pair<String, Boolean>>()
        var channel = ConfigChannelFetcher.Settings()
        val carriers = mutableMapOf<String, CarrierType>()
        var testResults: Map<String, ServerTestStatus> = emptyMap()

        override fun ownerRelays() = servers
        override suspend fun runOnRelay(server: ManagedServer, script: ToolScript): Map<String, String> {
            scripts += script.text
            relayError?.let { throw IllegalStateException(it) }
            fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
            return if (script.text.contains("AP_STATE")) mapOf("AP" to "active", "AP_STATE" to b64(state), "AP_PARK" to b64("m-bal\n"),
                "AP_LOG" to b64("line one\nline two\n"))
            else if (script.text.contains("AP_UNIT_LOG")) mapOf("AP_UNIT_LOG" to b64("unit line\n"))
            else emptyMap()
        }
        override fun carrierOf(profile: VlessProfile) = carriers[profile.id] ?: CarrierType.REALITY
        override fun connect(profile: VlessProfile) { connected += profile.id }
        override fun disconnect() { stops++ }
        override fun reconnect() { restarts++ }
        override suspend fun test(profiles: List<VlessProfile>) = testResults.filterKeys { id -> profiles.any { it.id == id } }
        override fun network() = "net"
        override fun samples(id: String) = listOf(1L, 2L, 3L)
        override fun exportText(profile: VlessProfile) = "link:${profile.id}"
        override fun recordTest(network: String, id: String, latencyMs: Long?, ok: Boolean) { recorded += id to ok }
        override fun quarantineLeftMs(network: String, id: String) = if (id == "q") 90_000L else 0L
        override fun releaseQuarantine(network: String, id: String) {}
        override fun channelSettings() = channel
        override fun saveChannelSettings(s: ConfigChannelFetcher.Settings) { channel = s }
        override fun channelStatus() = ConfigChannelFetcher.Status()
        override suspend fun refreshChannel() = true to "2 configs verified from dns"
        override suspend fun importXDrive(text: String): Result<String> =
            if (text.startsWith("maximus-xdrive:")) Result.success("XDRIVE direct") else Result.failure(IllegalArgumentException("Not an XDRIVE config"))
        override fun now() = 1_610_000L
    }

    private fun p(id: String) = VlessProfile(id = id, name = "Node $id", address = "203.0.113.1", port = 443, uuid = "u")
    private val relay = ManagedServer(id = "ir1", name = "Iran relay", host = "198.51.100.1", location = ServerLocation.IRAN,
        hostKeySha256 = "SHA256:x", password = "pw")

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private fun fakeWithProfiles(relays: List<ManagedServer> = listOf(relay)): Fake = Fake(relays).apply {
        carriers["rv"] = CarrierType.REVERSE; carriers["xd"] = CarrierType.XDRIVE; carriers["dns"] = CarrierType.DNS
        carriers["q"] = CarrierType.RELAY
        profileFlow.value = listOf(p("rv"), p("xd"), p("dns"), p("plain"), p("q"))
    }

    @Test fun phoneListsTunnelCarriersAndTheRunningSession() = runTest {
        val f = fakeWithProfiles()
        val vm = TunnelsViewModel(f)
        assertEquals(setOf("rv", "xd", "dns", "q"), vm.state.value.phone.map { it.profileId }.toSet())
        assertEquals(TunnelItem.Status.QUARANTINED, vm.state.value.phone.first { it.profileId == "q" }.status)
        assertEquals(90L, vm.state.value.phone.first { it.profileId == "q" }.quarantineLeftS)
        // a plain config that carries the session is listed too, first, as running
        f.conn.value = ConnectionState(status = ConnectionStatus.CONNECTED, activeProfile = p("plain"), pingMs = 80,
            downloadSpeedBps = 1000, connectedDurationSeconds = 65)
        val first = vm.state.value.phone.first()
        assertEquals("plain", first.profileId)
        assertEquals(TunnelItem.Status.RUNNING, first.status)
        assertEquals(8000L, first.throughputBps)
        assertTrue(vm.state.value.path.live)
    }

    @Test fun startStopRestartPinParkAndCopy() = runTest {
        val f = fakeWithProfiles()
        val vm = TunnelsViewModel(f)
        vm.start("phone:rv")
        assertEquals(listOf("rv"), f.connected)
        vm.stop(); vm.restart()
        assertEquals(1, f.stops); assertEquals(1, f.restarts)
        vm.togglePin("phone:xd")
        assertTrue(vm.state.value.phone.first { it.profileId == "xd" }.pinned)
        vm.togglePark("phone:xd")
        val xd = vm.state.value.phone.first { it.profileId == "xd" }
        assertEquals(TunnelItem.Status.PARKED, xd.status)
        assertFalse("parking drops the pin", xd.pinned)
        vm.togglePark("phone:xd")
        assertFalse(vm.state.value.phone.first { it.profileId == "xd" }.parked)
        assertEquals("link:dns", vm.configText("phone:dns"))
        assertNull(vm.configText("phone:missing"))
    }

    @Test fun testAllSkipsParkedAndRecordsResults() = runTest {
        val f = fakeWithProfiles()
        f.testResults = mapOf("rv" to ServerTestStatus.Available(120), "xd" to ServerTestStatus.Unavailable("timeout"),
            "dns" to ServerTestStatus.Idle, "q" to ServerTestStatus.Slow(900))
        val vm = TunnelsViewModel(f)
        vm.togglePark("phone:q")
        vm.testAll()
        assertFalse(vm.state.value.testing)
        assertEquals(setOf("rv" to true, "xd" to false), f.recorded.toSet())
        assertEquals(120L, vm.state.value.phone.first { it.profileId == "rv" }.latencyMs)
        assertEquals(TunnelItem.Status.DOWN, vm.state.value.phone.first { it.profileId == "xd" }.status)
        assertEquals(TunnelItem.Status.STANDBY, vm.state.value.phone.first { it.profileId == "rv" }.status)
    }

    @Test fun relayIsReadAndItsPathsShownForTheOwner() = runTest {
        val f = fakeWithProfiles()
        val vm = TunnelsViewModel(f)
        assertTrue(vm.state.value.relay.ownerConfigured)
        vm.refreshRelay()
        val s = vm.state.value
        assertEquals("active", s.relay.service)
        assertEquals(5, s.relayItems.size)
        assertEquals(setOf("m-bal"), s.relay.autopilot!!.ownerParked)
        assertEquals(listOf("line one", "line two"), s.relay.log)
        assertEquals(TunnelItem.Status.RUNNING, s.relayItems.first { it.name == "m-rv" }.status)
        assertTrue(s.health.level != TunnelHealth.Level.NONE)
        assertEquals(CarrierType.REVERSE, s.path.carrier)
        assertTrue(s.path.viaRelay)
        assertFalse(s.relay.stale)
    }

    @Test fun relayActionsSendOnlyValidatedScripts() = runTest {
        val f = fakeWithProfiles()
        val vm = TunnelsViewModel(f)
        vm.refreshRelay()
        f.scripts.clear()
        vm.relayPin("relay:m-xdrive")
        assertTrue(f.scripts.first().contains("'m-xdrive'") && f.scripts.first().contains("/run/maximus-autopilot/pin"))
        f.scripts.clear()
        vm.relayPin("relay:m-rv") // already pinned: unpin
        assertTrue(f.scripts.first().contains("rm -f /run/maximus-autopilot/pin"))
        f.scripts.clear()
        vm.relayPark("relay:m-bal") // owner-parked: release
        assertTrue(f.scripts.first().contains("grep -vx 'm-bal'"))
        f.scripts.clear()
        vm.relayUnit("relay:m-hytun", "restart")
        assertTrue(f.scripts.first().contains("systemctl restart 'maximus-tunnel-hy'"))
        f.scripts.clear()
        vm.relayUnit("relay:m-xdrive", "restart") // no unit in the state: nothing is sent
        assertTrue(f.scripts.isEmpty())
        vm.relayUnit("relay:m-rv; reboot", "restart")
        assertTrue(f.scripts.isEmpty())
        vm.relayBulk(null)
        assertTrue(f.scripts.first().contains("for t in m-rv m-xdrive;"))
    }

    @Test fun relayLogsOfAUnitAndOfTheAutopilot() = runTest {
        val f = fakeWithProfiles()
        val vm = TunnelsViewModel(f)
        vm.refreshRelay()
        vm.relayLogs("relay:m-dns")
        assertEquals("maximus-hd-dnstt-client", vm.state.value.logs!!.title)
        assertEquals(listOf("unit line"), vm.state.value.logs!!.lines)
        vm.closeLogs()
        vm.relayLogs(null)
        assertEquals(listOf("line one", "line two"), vm.state.value.logs!!.lines)
    }

    @Test fun relayErrorsAreShownNotThrown() = runTest {
        val f = fakeWithProfiles().apply { relayError = "SSH login failed" }
        val vm = TunnelsViewModel(f)
        vm.refreshRelay()
        assertEquals("SSH login failed", vm.state.value.relay.error)
        assertFalse(vm.state.value.relay.loading)
    }

    @Test fun withoutAnOwnerRelayNothingIsSentToAServer() = runTest {
        val f = fakeWithProfiles(relays = emptyList())
        val vm = TunnelsViewModel(f)
        assertFalse(vm.state.value.relay.ownerConfigured)
        vm.startAutoRefresh()
        vm.refreshRelay()
        vm.relayPin("relay:m-rv")
        vm.relayBulk(null)
        assertTrue(f.scripts.isEmpty())
        assertTrue(vm.state.value.relayItems.isEmpty())
    }

    @Test fun channelSettingsAreValidatedAndXdriveSwitchPersists() = runTest {
        val f = fakeWithProfiles()
        val vm = TunnelsViewModel(f)
        vm.saveChannel("bad name", "")
        assertEquals("Invalid DNS name", vm.state.value.message)
        vm.saveChannel("_mxc.example.com", "https://drive.google.com/file/d/1AbCdEfGhIjKlMnOp/view")
        assertEquals(ConfigChannelFetcher.Settings("_mxc.example.com", "1AbCdEfGhIjKlMnOp"), f.channel)
        vm.refreshChannel()
        assertEquals("2 configs verified from dns", vm.state.value.message)
        vm.setXdriveDirect(true)
        assertTrue(f.prefs.xdriveDirect() && vm.state.value.xdriveDirect)
        vm.importXDrive("maximus-xdrive:abc")
        assertEquals("Imported XDRIVE direct", vm.state.value.message)
        vm.importXDrive("nope")
        assertEquals("Not an XDRIVE config", vm.state.value.message)
    }
}
