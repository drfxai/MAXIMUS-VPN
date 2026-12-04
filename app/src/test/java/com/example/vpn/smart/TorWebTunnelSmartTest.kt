package com.example.vpn.smart

import com.example.vpn.ConnectDeadline
import com.example.vpn.ManualEnginePick
import com.example.vpn.connections.BuiltinConnections
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import com.example.vpn.sidecar.Sidecars
import com.example.vpn.sidecar.TorSidecar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Phase 3: Tor / WebTunnel is its own pick, and Smart Connect tries it right after Snowflake on a heavily filtered network. */
class TorWebTunnelSmartTest {
    private val normal = ConnectDeadline.CANDIDATES
    private val heavy = SmartTiers.Signals(cloudflareFiltered = true, udpFiltered = true)

    private fun <T> withSeeds(block: () -> T): T {
        val asset = listOf(File("src/main/assets/tor/webtunnel-seeds.txt"), File("app/src/main/assets/tor/webtunnel-seeds.txt"))
            .first { it.isFile }
        val before = Sidecars.openAsset
        Sidecars.openAsset = { name -> if (name == "tor/webtunnel-seeds.txt") asset.inputStream() else error(name) }
        return try { block() } finally { Sidecars.openAsset = before }
    }

    @Test fun heavyTriesWebTunnelRightAfterSnowflake() {
        val c = SmartTiers.candidates(heavy, normal)
        assertEquals(c.indexOf(ConfigFreeMethod.TOR_SNOWFLAKE.id) + 1, c.indexOf(ConfigFreeMethod.TOR_WEBTUNNEL.id))
    }

    @Test fun whitelistAndNormalNetworksLeaveItOut() {
        val whitelist = SmartTiers.Signals(internationalReachable = false, domesticReachable = true)
        assertFalse(ConfigFreeMethod.TOR_WEBTUNNEL.id in SmartTiers.candidates(whitelist, normal))
        assertFalse(ConfigFreeMethod.TOR_WEBTUNNEL.id in SmartTiers.candidates(SmartTiers.Signals(), normal))
    }

    @Test fun thePickRunsOnlyTheBundledWebTunnelBridges() = withSeeds {
        assertNull(ConfigFreeMethod.TOR_WEBTUNNEL.missingDependency())
        val p = ConfigFreeMethod.TOR_WEBTUNNEL.profile()
        assertEquals(ConfigFreeMethod.TOR_WEBTUNNEL.id, p.id)
        assertEquals("Tor / WebTunnel", p.name)
        val lines = TorSidecar.bridges(p)
        assertTrue(lines.isNotEmpty() && lines.size <= BuiltinConnections.MAX_WEBTUNNEL_BRIDGES)
        assertTrue(lines.all { it.startsWith("webtunnel ") })
        assertTrue(BuiltinConnections.isBuiltin(p.id))
    }

    @Test fun withoutBundledBridgesThePickRefusesInsteadOfRunningSnowflake() {
        val before = Sidecars.openAsset
        Sidecars.openAsset = null
        try {
            assertNotNull(ConfigFreeMethod.TOR_WEBTUNNEL.missingDependency())
            assertNotNull(BuiltinConnections.unavailablePick(ConfigFreeMethod.TOR_WEBTUNNEL.id, resolved = true))
        } finally { Sidecars.openAsset = before }
    }

    @Test fun aManualWebTunnelPickNeverFallsBack() {
        assertTrue(ManualEnginePick.manual(smart = false, exact = true))
        val decision = ConnectDeadline.decide(false, false, 0, setOf(ConfigFreeMethod.TOR_WEBTUNNEL.id), null, { true }, manualPick = true)
        assertEquals(ConnectDeadline.Decision.GiveUp(ConnectDeadline.GiveUpReason.MANUAL_PICK), decision)
    }
}
