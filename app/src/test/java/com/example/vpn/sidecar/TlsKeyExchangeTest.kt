package com.example.vpn.sidecar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-07: usque's negotiated key-exchange line (shared with the Windows app through core/). */
class TlsKeyExchangeTest {
    @Test fun parsesOnlyUsquesFixedLine() {
        assertEquals(TlsKeyExchange.Report("h3", 0x11EC), TlsKeyExchange.parseUsque("MAXIMUS_USQUE_TLS_GROUP:h3:4588"))
        assertEquals(TlsKeyExchange.Report("h2", 29), TlsKeyExchange.parseUsque("  MAXIMUS_USQUE_TLS_GROUP:h2:29\r"))
        assertEquals(TlsKeyExchange.Report("h3", 0), TlsKeyExchange.parseUsque("MAXIMUS_USQUE_TLS_GROUP:h3:0"))
        assertNull(TlsKeyExchange.parseUsque("MAXIMUS_USQUE_TLS_GROUP:wg:4588"))
        assertNull(TlsKeyExchange.parseUsque("MAXIMUS_USQUE_TLS_GROUP:h3:99999999"))
        assertNull(TlsKeyExchange.parseUsque("MAXIMUS_USQUE_TLS_GROUP:h3:70000"))
        assertNull(TlsKeyExchange.parseUsque("MAXIMUS_USQUE_TLS_GROUP:h3:4588 extra"))
        assertNull(TlsKeyExchange.parseUsque("2026/12/07 10:00:00 MAXIMUS_USQUE_TLS_GROUP:h3:4588"))
        // Aether's line is not usque's.
        assertNull(TlsKeyExchange.parseUsque("MAXIMUS_AETHER_TLS_GROUP:h3:4588"))
    }

    @Test fun onlyHybridGroupsCount() {
        assertTrue(TlsKeyExchange.isHybrid(TlsKeyExchange.X25519_MLKEM768))
        assertTrue(TlsKeyExchange.isHybrid(TlsKeyExchange.SECP256R1_MLKEM768))
        assertTrue(TlsKeyExchange.isHybrid(TlsKeyExchange.SECP384R1_MLKEM1024))
        assertFalse(TlsKeyExchange.isHybrid(TlsKeyExchange.X25519))
        assertFalse(TlsKeyExchange.isHybrid(0x0017))
        assertFalse(TlsKeyExchange.isHybrid(0))
        assertFalse(TlsKeyExchange.isHybrid(null))
        assertTrue(TlsKeyExchange.allHybrid(listOf(0x11EC, 0x11EC)))
        assertFalse(TlsKeyExchange.allHybrid(listOf(0x11EC, 0x001D)))
        assertFalse(TlsKeyExchange.allHybrid(emptyList()))
    }

    @Test fun namesAndLogLine() {
        assertEquals("X25519MLKEM768", TlsKeyExchange.name(0x11EC))
        assertEquals("X25519", TlsKeyExchange.name(0x001D))
        assertEquals("not reported", TlsKeyExchange.name(0))
        assertEquals("h3 · key exchange X25519MLKEM768 (post-quantum hybrid)", TlsKeyExchange.describe(TlsKeyExchange.Report("h3", 0x11EC)))
        assertEquals("h2 · key exchange X25519", TlsKeyExchange.describe(TlsKeyExchange.Report("h2", 29)))
    }
}
