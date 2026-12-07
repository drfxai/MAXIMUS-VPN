package com.example.vpn.verify

import com.example.vpn.smart.BulkGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-07: Shir o Khorshid over Lantern was CONNECTED on one small request, then carried nothing. */
class ChainBulkCheckTest {
    @Test fun aChainMustCarryADownloadThroughItsPort() {
        assertTrue(ChainBulkCheck.carried(listOf(BulkGate.Read.Done(BulkGate.DOWNLOAD_BYTES, 900))))
        assertTrue(ChainBulkCheck.carried(listOf(BulkGate.Read.NotTested("httpbingo.org: refused"),
            BulkGate.Read.Done(BulkGate.DOWNLOAD_BYTES, 1200))))
        // Cut short, refused everywhere, or nothing measured: not carried.
        assertFalse(ChainBulkCheck.carried(listOf(BulkGate.Read.Cut(0, 9_000, true, 9_000))))
        assertFalse(ChainBulkCheck.carried(listOf(BulkGate.Read.NotTested("a"), BulkGate.Read.NotTested("b"))))
        assertFalse(ChainBulkCheck.carried(listOf(BulkGate.Read.Done(1_000, 100))))
    }

    @Test fun onlyChainsCheckedThroughTheirPortAndNotYetProved() {
        assertTrue(ChainBulkCheck.applies(chain = true, enginePort = true, passed = true, provedByDeviceTraffic = false))
        assertFalse(ChainBulkCheck.applies(chain = false, enginePort = true, passed = true, provedByDeviceTraffic = false))
        assertFalse(ChainBulkCheck.applies(chain = true, enginePort = true, passed = false, provedByDeviceTraffic = false))
        assertFalse(ChainBulkCheck.applies(chain = true, enginePort = true, passed = true, provedByDeviceTraffic = true))
    }
}
