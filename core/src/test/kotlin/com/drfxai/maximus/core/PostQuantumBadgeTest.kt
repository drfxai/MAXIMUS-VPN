package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.IpcCodec
import com.drfxai.maximus.core.ipc.PostQuantum
import com.drfxai.maximus.core.ipc.TunnelState
import com.example.vpn.sidecar.TlsKeyExchange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-07: the Windows post-quantum badge follows the key exchange usque's MASQUE handshake negotiated. */
class PostQuantumBadgeTest {
    private val masque = HelperStatus(state = TunnelState.CONNECTED, current = EngineId.MASQUE.key)

    @Test fun badgeOnlyForAConnectedMasqueTunnelThatNegotiatedHybrid() {
        assertTrue(PostQuantum.badgeVisible(masque.copy(keyExchangeGroup = TlsKeyExchange.X25519_MLKEM768)))
        // X25519 fallback, not reported (0), or no handshake yet: hidden.
        assertFalse(PostQuantum.badgeVisible(masque.copy(keyExchangeGroup = TlsKeyExchange.X25519)))
        assertFalse(PostQuantum.badgeVisible(masque.copy(keyExchangeGroup = 0)))
        assertFalse(PostQuantum.badgeVisible(masque))
        // Not connected, or another engine: hidden.
        assertFalse(PostQuantum.badgeVisible(masque.copy(state = TunnelState.CONNECTING, keyExchangeGroup = 0x11EC)))
        assertFalse(PostQuantum.badgeVisible(masque.copy(state = TunnelState.IDLE, keyExchangeGroup = 0x11EC)))
        assertFalse(PostQuantum.badgeVisible(masque.copy(current = EngineId.PSIPHON.key, keyExchangeGroup = 0x11EC)))
        assertFalse(PostQuantum.badgeVisible(null))
    }

    @Test fun aggregateIsHybridOnlyWhenEveryRunningHandshakeIs() {
        assertNull(PostQuantum.aggregate(emptyList()))
        assertEquals(0x11EC, PostQuantum.aggregate(listOf(0x11EC)))
        assertEquals(0x11EC, PostQuantum.aggregate(listOf(0x11EC, 0x11EC)))
        assertEquals(0x001D, PostQuantum.aggregate(listOf(0x11EC, 0x001D)))
        assertEquals(0, PostQuantum.aggregate(listOf(0)))
    }

    @Test fun usqueLineToBadge() {
        val r = TlsKeyExchange.parseUsque("MAXIMUS_USQUE_TLS_GROUP:h2:4588")!!
        assertTrue(PostQuantum.badgeVisible(masque.copy(keyExchangeGroup = PostQuantum.aggregate(listOf(r.group)))))
        val fallback = TlsKeyExchange.parseUsque("MAXIMUS_USQUE_TLS_GROUP:h3:29")!!
        assertFalse(PostQuantum.badgeVisible(masque.copy(keyExchangeGroup = PostQuantum.aggregate(listOf(fallback.group)))))
    }

    @Test fun statusCarriesTheGroupOverIpcAndAnOlderHelperMeansNoBadge() {
        val json = IpcCodec.json.encodeToString(HelperStatus.serializer(), masque.copy(keyExchangeGroup = 0x11EC))
        assertEquals(0x11EC, IpcCodec.json.decodeFromString(HelperStatus.serializer(), json).keyExchangeGroup)
        val old = IpcCodec.json.decodeFromString(HelperStatus.serializer(), """{"state":"CONNECTED","current":"masque"}""")
        assertNull(old.keyExchangeGroup)
        assertFalse(PostQuantum.badgeVisible(old))
    }
}
