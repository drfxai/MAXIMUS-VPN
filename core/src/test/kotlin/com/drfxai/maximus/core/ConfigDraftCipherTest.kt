package com.drfxai.maximus.core

import com.drfxai.maximus.core.link.ConfigDraft
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Windows node editor carries cipherSuites and the "unsafe" fingerprint through the share link (PattN's `cs`). */
class ConfigDraftCipherTest {
    private val suites = "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256:TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"

    @Test fun cipherSuitesAndUnsafeRoundTrip() {
        assertTrue("unsafe" in ConfigDraft.FINGERPRINTS)
        val link = "vless://11111111-2222-3333-4444-555555555555@edge.example.com:443?type=ws&security=tls&host=cdn.example.com" +
            "&path=%2Fws&sni=cdn.example.com&fp=unsafe&cs=$suites#C"
        val d = assertNotNull(ConfigDraft.fromLink(link))
        assertEquals("unsafe", d.fingerprint)
        assertEquals(suites, d.cipherSuites)
        assertFalse("cs" in d.extras)
        val again = assertNotNull(ConfigDraft.fromLink(d.toLink()))
        assertEquals(suites, again.cipherSuites)
        assertEquals("unsafe", again.fingerprint)
        assertEquals(null, d.check().first)
    }

    @Test fun longKeyIsReadAndRealityDropsTheSuites() {
        val d = assertNotNull(ConfigDraft.fromLink("trojan://pw@edge.example.com:443?security=tls&sni=edge.example.com&cipherSuites=$suites#T"))
        assertEquals(suites, d.cipherSuites)
        val reality = d.copy(protocol = "vless", secret = "11111111-2222-3333-4444-555555555555", security = "reality", publicKey = "k")
        assertFalse(reality.toLink().contains("cs="))
    }
}
