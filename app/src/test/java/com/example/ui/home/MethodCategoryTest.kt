package com.example.ui.home

import com.example.R
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase A UX: every built-in connection has a plain label; the row title is the label plus the engine's name. */
class MethodCategoryTest {
    @Test fun `each method maps to the plain label it is chosen by`() {
        assertEquals(MethodCategory.FAST, MethodCategory.of(ConfigFreeMethod.AETHER_WARP))
        assertEquals(MethodCategory.FAST, MethodCategory.of(ConfigFreeMethod.AETHER_H3))
        assertEquals(MethodCategory.HARD_TO_BLOCK, MethodCategory.of(ConfigFreeMethod.PSIPHON))
        assertEquals(MethodCategory.HARD_TO_BLOCK, MethodCategory.of(ConfigFreeMethod.SHIROKHORSHID))
        assertEquals(MethodCategory.HARD_TO_BLOCK, MethodCategory.of(ConfigFreeMethod.RADIANCE))
        assertEquals(MethodCategory.HARD_TO_BLOCK, MethodCategory.of(ConfigFreeMethod.PSIPHON_RADIANCE))
        assertEquals(MethodCategory.ANONYMOUS, MethodCategory.of(ConfigFreeMethod.TOR_SNOWFLAKE))
        assertEquals(MethodCategory.ANONYMOUS, MethodCategory.of(ConfigFreeMethod.TOR_WEBTUNNEL))
        assertEquals(MethodCategory.ANONYMOUS, MethodCategory.of(ConfigFreeMethod.AETHER_TOR))
        assertEquals(MethodCategory.OWN_SERVER, MethodCategory.of(ConfigFreeMethod.PERSONAL_ECH))
        assertEquals(MethodCategory.OWN_SERVER, MethodCategory.of(ConfigFreeMethod.CLOUDFLARE_RELAY))
        assertEquals(MethodCategory.DIRECT, MethodCategory.of(ConfigFreeMethod.SERVERLESS))
        assertEquals(MethodCategory.DIRECT, MethodCategory.of(ConfigFreeMethod.SERVERLESS_LANTERN))
    }

    @Test fun `every catalogue entry has a label resource`() {
        val labels = setOf(R.string.method_fast, R.string.method_hard_to_block, R.string.method_anonymous,
            R.string.method_own_server, R.string.method_direct)
        ConfigFreeMethod.entries.forEach { assertEquals(true, MethodCategory.of(it).label in labels) }
    }

    @Test fun `row title pairs the plain label with the engine name`() {
        assertEquals("Fast \u00B7 WARP H2", MethodCategory.title("Fast", "WARP H2"))
        assertEquals("Hard to block \u00B7 Psiphon over Lantern", MethodCategory.title("Hard to block", "Psiphon over Lantern"))
        assertEquals("Direct", MethodCategory.title("Direct", ""))
        assertEquals("Direct", MethodCategory.title("Direct", "Direct"))
    }
}
