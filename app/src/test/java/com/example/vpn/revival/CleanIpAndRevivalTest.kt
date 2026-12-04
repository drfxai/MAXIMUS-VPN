package com.example.vpn.revival

import com.example.data.model.VlessProfile
import com.example.vpn.cleanip.CleanScanBudget
import com.example.vpn.lab.ConfigRevival
import com.example.vpn.lab.StealthRevival
import com.example.vpn.stealth.StealthVariants
import com.example.xray.RealDelayProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Background clean-IP scan sizing and verification, and stealth revival of dead non-CDN configs. */
class CleanIpAndRevivalTest {
    @Test fun scanBudgetFollowsThePhonesState() {
        assertEquals(CleanScanBudget.FULL, CleanScanBudget.of(manual = true, besideTunnel = true, metered = true, batteryPercent = 5, charging = false))
        assertNull("low battery, not charging: no automatic scan", CleanScanBudget.of(false, false, false, 10, false))
        assertEquals(CleanScanBudget.FULL, CleanScanBudget.of(false, false, false, 10, true))
        assertEquals(CleanScanBudget.BESIDE_TUNNEL, CleanScanBudget.of(false, besideTunnel = true, metered = false, batteryPercent = 80, charging = false))
        assertEquals(CleanScanBudget.METERED, CleanScanBudget.of(false, false, metered = true, batteryPercent = 80, charging = null))
        assertEquals(CleanScanBudget.FULL, CleanScanBudget.of(false, false, false, null, null))
        // Beside the tunnel the scan never downloads or sends real requests.
        assertEquals(0, CleanScanBudget.BESIDE_TUNNEL.speedTop)
        assertEquals(0, CleanScanBudget.BESIDE_TUNNEL.verifyTop)
        assertTrue(!CleanScanBudget.METERED.smartScan && CleanScanBudget.METERED.speedTop == 0)
    }

    @Test fun edgesThatCarriedARealRequestLeadTheCache() {
        val ips = listOf("104.16.0.1", "104.17.0.2", "104.18.0.3", "104.19.0.4", "104.20.0.5")
        val verified = mapOf("104.16.0.1" to null, "104.17.0.2" to 300L, "104.18.0.3" to 120L)
        assertEquals(listOf("104.18.0.3", "104.17.0.2", "104.19.0.4", "104.20.0.5"), CleanScanBudget.verifiedFirst(ips, verified))
    }

    private val reality = VlessProfile(
        id = "r1", name = "REALITY one", address = "203.0.113.20", port = 443,
        uuid = "11111111-2222-3333-4444-555555555555", transport = "tcp", security = "reality",
        sni = "www.example.com", publicKey = "pbk", shortId = "ab", flow = "xtls-rprx-vision", fingerprint = "chrome"
    )

    private fun shape(p: VlessProfile) = p.copy(id = "", name = "", address = "")

    @Test fun aDeadConfigIsRevivedWithAnAlternateAndItIsRemembered() {
        val target = shape(StealthVariants.of(reality).first { it.key == StealthVariants.FRAGMENT }.profile)
        val alive = reality.copy(id = "r2", address = "203.0.113.21")
        val probe: (List<VlessProfile>, Int) -> List<RealDelayProbe.Outcome> = { list, _ ->
            list.map { p -> if (p.id == "r2" && shape(p) == shape(alive) || shape(p) == target && p.id == "r1") RealDelayProbe.Outcome.Delay(140)
                else RealDelayProbe.Outcome.Failed("reset") }
        }
        val memory = HashMap<String, String>()
        val revival = StealthRevival(probe)
        val pool = revival.eligible(listOf(reality, alive)) { false }
        assertEquals(2, pool.size)
        val results = revival.run(pool, memory).associateBy { it.profileId }
        assertEquals(ConfigRevival.Outcome.REVIVED, results.getValue("r1").outcome)
        assertEquals(StealthVariants.FRAGMENT, memory["r1"])
        assertEquals(ConfigRevival.Outcome.ALREADY_WORKING, results.getValue("r2").outcome)
        assertNull("a working config is left alone", memory["r2"])
    }

    @Test fun nothingWorksNothingIsRememberedAndCdnConfigsAreLeftToConfigRevival() {
        val memory = HashMap<String, String>()
        memory["r1"] = StealthVariants.FRAGMENT
        val revival = StealthRevival({ list, _ -> list.map { RealDelayProbe.Outcome.Failed("reset") } })
        val r = revival.run(listOf(reality), memory).single()
        assertEquals(ConfigRevival.Outcome.NOT_REVIVED, r.outcome)
        assertNull("an alternate that no longer helps is forgotten", memory["r1"])
        assertTrue(revival.eligible(listOf(reality)) { true }.isEmpty())
    }

    @Test fun aProbeThatCannotRunTestsNothing() {
        val revival = StealthRevival({ list, _ -> list.map { RealDelayProbe.Outcome.NotRun("busy") } })
        assertEquals(ConfigRevival.Outcome.NOT_TESTED, revival.run(listOf(reality), HashMap()).single().outcome)
    }
}
