package com.example.vpn.connections

import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 187 emulator test: an unconfigured built-in pick ran the first saved config instead of failing. */
class UnavailableBuiltinPickTest {
    private val reasons: (ConfigFreeMethod) -> String? = { m ->
        when (m) {
            ConfigFreeMethod.PERSONAL_ECH -> "Turn on ECH for your server in Panels → My Servers first."
            ConfigFreeMethod.CLOUDFLARE_RELAY, ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN -> "Connect your Cloudflare account in Panels → Cloudflare first."
            else -> null
        }
    }

    @Test fun unresolvedBuiltinIsRefusedWithItsReason() {
        assertEquals("Cloudflare relay cannot start: Connect your Cloudflare account in Panels → Cloudflare first. No other connection was started.",
            BuiltinConnections.unavailablePick(ConfigFreeMethod.CLOUDFLARE_RELAY.id, resolved = false, reasonOf = reasons))
        assertEquals("Personal server (ECH) cannot start: Turn on ECH for your server in Panels → My Servers first. No other connection was started.",
            BuiltinConnections.unavailablePick(ConfigFreeMethod.PERSONAL_ECH.id, resolved = false, reasonOf = reasons))
        assertEquals("Psiphon cannot start: it is not available in this build. No other connection was started.",
            BuiltinConnections.unavailablePick(ConfigFreeMethod.PSIPHON.id, resolved = false, reasonOf = reasons))
    }

    @Test fun resolvedBuiltinsSavedConfigsAndNoPickPass() {
        assertNull(BuiltinConnections.unavailablePick(ConfigFreeMethod.CLOUDFLARE_RELAY.id, resolved = true, reasonOf = { null }))
        assertNull(BuiltinConnections.unavailablePick(ConfigFreeMethod.PSIPHON.id, resolved = true, reasonOf = reasons))
        assertNull(BuiltinConnections.unavailablePick("8d1c2b7e-saved-config", resolved = false, reasonOf = reasons))
        assertNull(BuiltinConnections.unavailablePick(null, resolved = false, reasonOf = reasons))
        assertNull(BuiltinConnections.unavailablePick("", resolved = false, reasonOf = reasons))
    }

    /** 2026-12-03: a Connect intent for an unset Personal ECH / relay pick ran the 127.0.0.1 placeholder. */
    @Test fun resolvedBuiltinWithAMissingDependencyIsRefused() {
        assertEquals("Cloudflare relay + Lantern (for Cloudflare sites) cannot start: Connect your Cloudflare account in Panels → Cloudflare first. No other connection was started.",
            BuiltinConnections.unavailablePick(ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN.id, resolved = true, reasonOf = reasons))
        assertEquals("Personal server (ECH) cannot start: Turn on ECH for your server in Panels → My Servers first. No other connection was started.",
            BuiltinConnections.unavailablePick(ConfigFreeMethod.PERSONAL_ECH.id, resolved = true, reasonOf = reasons))
    }

    @Test fun thePlaceholderNeverRuns() {
        val placeholder = ConfigFreeMethod.CLOUDFLARE_RELAY.profile()
        assertTrue(BuiltinConnections.isPlaceholder(placeholder))
        assertTrue(BuiltinConnections.isPlaceholder(ConfigFreeMethod.PERSONAL_ECH.profile()))
        assertNotNull(BuiltinConnections.unavailablePick(ConfigFreeMethod.CLOUDFLARE_RELAY.id, resolved = true,
            reasonOf = { null }, resolvedProfile = placeholder))
        assertFalse(BuiltinConnections.isPlaceholder(placeholder.copy(address = "203.0.113.7", sni = "relay.example.com")))
        assertFalse(BuiltinConnections.isPlaceholder(null))
    }
}
