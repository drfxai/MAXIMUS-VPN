package com.example.vpn.netaware

import com.example.vpn.netaware.NetAwareFixtures.IRANCELL
import com.example.vpn.netaware.NetAwareFixtures.HOME_WIFI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #463, section 3.1: the per-network profile persists, keys configs stably, and decays. */
class NetworkProfileBookTest {
    private var now = 1_800_000_000_000L
    private val store = NetAwareFixtures.MemoryStore()
    private fun book() = NetworkProfileBook(store.load, store.save, clock = { now })

    @Test fun profileSurvivesAppRestart() {
        val xhttp = NetAwareFixtures.xhttp()
        book().apply {
            recordUdp(IRANCELL, filtered = true)
            recordHeavy(IRANCELL, true)
            recordSuccess(IRANCELL, xhttp.effectiveFingerprint, PathFamily.Family.TCP, timeToTrafficMs = 4_200, latencyMs = 1_244)
        }
        val reloaded = book().profile(IRANCELL)
        assertTrue(reloaded.udpFiltered(now))
        assertTrue(reloaded.heavyNow(now))
        assertEquals(xhttp.effectiveFingerprint, reloaded.lastGood)
        assertEquals(1, reloaded.configs.getValue(xhttp.effectiveFingerprint).successes)
        assertEquals(1_244L, reloaded.configs.getValue(xhttp.effectiveFingerprint).latencyMs)
        assertTrue(reloaded.learned)
    }

    @Test fun configIdentitySurvivesSubscriptionRefresh() {
        val xhttp = NetAwareFixtures.xhttp()
        val after = NetAwareFixtures.refreshed(xhttp)
        assertFalse(xhttp.id == after.id)
        assertEquals("the fingerprint is content based, not the list id or position", xhttp.effectiveFingerprint, after.effectiveFingerprint)
        book().recordSuccess(IRANCELL, xhttp.effectiveFingerprint, PathFamily.Family.TCP, 3_000, 900)
        assertEquals(after.effectiveFingerprint, book().profile(IRANCELL).lastGood)
    }

    @Test fun midSessionDeathOfUdpMarksUdpFilteredAndDropsLastGood() {
        val hy2 = NetAwareFixtures.hy2()
        val b = book()
        b.recordSuccess(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP, 2_000, 300)
        now += 150_000
        b.recordMidSessionDeath(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP, sessionMs = 150_000)
        val p = b.profile(IRANCELL)
        assertTrue(p.udpFiltered(now))
        assertNull(p.lastGood)
        assertEquals(150_000L, p.configs.getValue(hy2.effectiveFingerprint).sessionMsBeforeDeath)
    }

    @Test fun aUdpSuccessRightAfterTheVerdictDoesNotLiftIt() {
        val hy2 = NetAwareFixtures.hy2()
        val b = book()
        b.recordUdp(IRANCELL, filtered = true)
        now += 60_000
        // Irancell: Hysteria2 verifies at connect and dies minutes later; one verified connect is not proof.
        b.recordSuccess(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP, 2_000, 300)
        assertTrue(b.profile(IRANCELL).udpFiltered(now))
        now += NetworkProfileBook.UDP_RETEST_AFTER_MS
        b.recordSuccess(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP, 2_000, 300)
        assertFalse("a re-test after the hold lifts the verdict", b.profile(IRANCELL).udpFiltered(now))
    }

    @Test fun udpVerdictAndHeavyDecay() {
        val b = book()
        b.recordUdp(IRANCELL, filtered = true)
        b.recordHeavy(IRANCELL, true)
        now += NetworkProfileBook.UDP_VERDICT_TTL_MS
        assertFalse("a network that improves is tested again", b.profile(IRANCELL).udpFiltered(now))
        assertFalse(b.profile(IRANCELL).heavyNow(now))
    }

    @Test fun twoUdpConnectFailuresWithNoUdpSuccessMarkUdpFiltered() {
        val hy2 = NetAwareFixtures.hy2()
        val b = book()
        b.recordConnectFailure(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP)
        assertFalse(b.profile(IRANCELL).udpFiltered(now))
        b.recordConnectFailure(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP)
        assertTrue(b.profile(IRANCELL).udpFiltered(now))
    }

    @Test fun verdictsArePerNetwork() {
        val b = book()
        b.recordUdp(IRANCELL, filtered = true)
        assertFalse(b.profile(HOME_WIFI).udpFiltered(now))
    }

    @Test fun storageHoldsNoAddressOrCredential() {
        val xhttp = NetAwareFixtures.xhttp()
        book().recordSuccess(IRANCELL, xhttp.effectiveFingerprint, PathFamily.Family.TCP, 3_000, 900)
        val stored = store.text.orEmpty()
        assertFalse(stored.contains(xhttp.address))
        assertFalse(stored.contains(xhttp.uuid))
    }

    @Test fun networksAndConfigsAreBounded() {
        val b = book()
        repeat(NetworkProfileBook.MAX_NETWORKS + 3) { b.recordHeavy("cell:$it", true) }
        assertEquals(NetworkProfileBook.MAX_NETWORKS, b.networks().size)
        repeat(NetworkProfileBook.MAX_CONFIGS + 5) { i ->
            now += 1
            b.recordConnectFailure(IRANCELL, "fp$i", PathFamily.Family.TCP)
        }
        assertEquals(NetworkProfileBook.MAX_CONFIGS, b.profile(IRANCELL).configs.size)
        assertEquals(NetworkProfileBook.MAX_FAILURES, b.profile(IRANCELL).failures.size)
    }

    @Test fun clearForgetsEverything() {
        val b = book()
        b.recordUdp(IRANCELL, filtered = true)
        b.clear()
        assertFalse(book().profile(IRANCELL).udpFiltered(now))
    }
}
