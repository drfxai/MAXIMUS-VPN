package com.example.vpn.share

import com.example.data.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class LocalProxyPortTest {
    private val settings = AppSettings()

    @Test fun blankIsAutomaticAndOnlyDigitsParse() {
        assertEquals(LocalProxyPort.AUTO, LocalProxyPort.parse(""))
        assertEquals(LocalProxyPort.AUTO, LocalProxyPort.parse("  "))
        assertEquals(10808, LocalProxyPort.parse(" 10808 "))
        assertNull(LocalProxyPort.parse("10808a"))
        assertNull(LocalProxyPort.parse("-1"))
        assertNull(LocalProxyPort.parse("123456"))
    }

    @Test fun rangeAndReservedPortsAreRejected() {
        assertNull(LocalProxyPort.problem(LocalProxyPort.AUTO, settings))
        assertNull(LocalProxyPort.problem(10808, settings))
        assertNull(LocalProxyPort.problem(65535, settings))
        assertEquals(LocalProxyPort.Problem.OUT_OF_RANGE, LocalProxyPort.problem(1023, settings))
        assertEquals(LocalProxyPort.Problem.OUT_OF_RANGE, LocalProxyPort.problem(65536, settings))
        assertEquals(LocalProxyPort.Problem.RESERVED, LocalProxyPort.problem(settings.hotspotSharePort, settings))
        assertEquals(LocalProxyPort.Problem.RESERVED, LocalProxyPort.problem(settings.hotspotSharePort + 1, settings))
        assertEquals(LocalProxyPort.Problem.RESERVED, LocalProxyPort.problem(49227, settings))
    }

    @Test fun entranceListensOnTheChosenLoopbackPortAndRefusesATakenOne() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        LoopbackSocksProxy("u", "p", port) { _, _ -> error("no dial") }.use { proxy ->
            assertEquals(port, proxy.port)
            val taken = runCatching { LoopbackSocksProxy("u", "p", port) { _, _ -> error("no dial") }.close() }
            assertTrue("a second entrance on the same port must fail", taken.isFailure)
        }
    }
}
