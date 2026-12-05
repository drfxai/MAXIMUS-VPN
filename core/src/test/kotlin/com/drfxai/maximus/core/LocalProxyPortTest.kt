package com.drfxai.maximus.core

import com.drfxai.maximus.core.net.LocalProxyPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class LocalProxyPortTest {
    @Test fun blankIsAutomaticAndOnlyDigitsParse() {
        assertEquals(LocalProxyPort.AUTO, LocalProxyPort.parse(""))
        assertEquals(LocalProxyPort.AUTO, LocalProxyPort.parse("   "))
        assertEquals(10808, LocalProxyPort.parse(" 10808 "))
        assertNull(LocalProxyPort.parse("10808a"))
        assertNull(LocalProxyPort.parse("-1"))
        assertNull(LocalProxyPort.parse("123456"))
    }

    @Test fun rangeAndGatewayPortAreRejected() {
        assertNull(LocalProxyPort.problem(LocalProxyPort.AUTO, 10808))
        assertNull(LocalProxyPort.problem(10808, null))
        assertNull(LocalProxyPort.problem(10809, 10808))
        assertEquals(LocalProxyPort.Problem.OUT_OF_RANGE, LocalProxyPort.problem(1023, null))
        assertEquals(LocalProxyPort.Problem.OUT_OF_RANGE, LocalProxyPort.problem(65536, null))
        assertEquals(LocalProxyPort.Problem.GATEWAY, LocalProxyPort.problem(10808, 10808))
    }

    @Test fun aTakenLoopbackPortIsNotBindable() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { taken ->
            assertFalse(LocalProxyPort.bindable(taken.localPort))
        }
        val free = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertTrue(LocalProxyPort.bindable(free))
        assertFalse(LocalProxyPort.bindable(0))
    }
}
