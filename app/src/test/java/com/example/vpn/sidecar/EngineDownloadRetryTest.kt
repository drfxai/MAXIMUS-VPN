package com.example.vpn.sidecar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 197 Iran test: a DNS gap right after the VPN permission must not fail Smart Connect's Lantern download. */
class EngineDownloadRetryTest {
    @Test fun connectPhaseNetworkGapsAreRetried() {
        assertTrue(EngineDownloads.isTransient(java.net.UnknownHostException("Unable to resolve host \"github.com\"")))
        assertTrue(EngineDownloads.isTransient(java.net.ConnectException("refused")))
        assertTrue(EngineDownloads.isTransient(java.net.SocketTimeoutException("connect timed out")))
        assertTrue(EngineDownloads.isTransient(java.net.NoRouteToHostException()))
        // Wrapped (OkHttp / coroutines wrap causes).
        assertTrue(EngineDownloads.isTransient(java.io.IOException("wrapped", java.net.UnknownHostException("x"))))
    }

    @Test fun checkFailuresAreNotRetried() {
        assertFalse(EngineDownloads.isTransient(IllegalStateException("HTTP 404")))
        assertFalse(EngineDownloads.isTransient(IllegalStateException("Download checksum mismatch")))
        assertFalse(EngineDownloads.isTransient(java.io.IOException("unexpected end of stream")))
    }

    @Test fun retriesFitInsideSmartConnectsDownloadBudgetAndAlternateRoutes() {
        val total = EngineDownloads.RETRY_DELAYS_MS.sum()
        assertTrue("retries span about 15-20 s", total in 15_000L..20_000L)
        assertTrue(total < com.example.vpn.smart.IranFastPath.LANTERN_FETCH_MS)
        assertEquals(4, EngineDownloads.RETRY_DELAYS_MS.size)
        assertFalse(EngineDownloads.usePhysical(0))
        assertTrue(EngineDownloads.usePhysical(1))
        assertFalse(EngineDownloads.usePhysical(2))
        assertTrue(EngineDownloads.usePhysical(3))
    }
}
