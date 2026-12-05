package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.IpcCodec
import com.drfxai.maximus.desktop.helper.ConnectedViaText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Phase A UX on Windows: "Connected via" and the claimed exit country (exit truth). */
class PhaseAUxDesktopTest {
    @Test fun psiphonRungAndChains() {
        assertEquals("Psiphon region any (CDN-fronted meek), connected in DE", ConnectedViaText.psiphonRung("any (CDN-fronted meek)", "DE"))
        assertEquals("Psiphon region NL (TCP only)", ConnectedViaText.psiphonRung("NL (TCP only)", null))
        assertEquals("Chain: Lantern › Psiphon · Psiphon region any", ConnectedViaText.psiphon("Psiphon region any", overLantern = true))
        assertEquals("Psiphon region any", ConnectedViaText.psiphon("Psiphon region any", overLantern = false))
        assertEquals("Chain: Lantern › personal config", ConnectedViaText.chain(listOf("Lantern", "personal config")))
    }

    @Test fun claimedCountryFollowsTheExitHop() {
        assertEquals("DE", ConnectedViaText.claimedCountry(EngineId.NODE, "\uD83C\uDDE9\uD83C\uDDEA Frankfurt", ""))
        assertEquals("DE", ConnectedViaText.claimedCountry(EngineId.CHAIN_LANTERN_NODE, "[DE] Germany 2", "US"))
        // A country word alone is not a claim (no false mismatches from guessed names).
        assertNull(ConnectedViaText.claimedCountry(EngineId.NODE, "Germany 2", ""))
        // The node first, Psiphon exits: the Psiphon region is the claim.
        assertEquals("US", ConnectedViaText.claimedCountry(EngineId.CHAIN_NODE_PSIPHON, "Germany 2", "US"))
        assertNull(ConnectedViaText.claimedCountry(EngineId.PSIPHON, null, ""))
        assertEquals("GB", ConnectedViaText.claimedCountry(EngineId.PSIPHON_OVER_LANTERN, null, "gb"))
        assertNull(ConnectedViaText.claimedCountry(EngineId.LANTERN, "Germany", "DE"))
    }

    @Test fun statusCarriesViaAndClaimOverIpc() {
        val s = HelperStatus(via = "Psiphon region any", claimedCountry = "DE")
        val back = IpcCodec.json.decodeFromString(HelperStatus.serializer(), IpcCodec.json.encodeToString(HelperStatus.serializer(), s))
        assertEquals("Psiphon region any", back.via)
        assertEquals("DE", back.claimedCountry)
        // An older helper's status (no fields) still decodes.
        val old = IpcCodec.json.decodeFromString(HelperStatus.serializer(), """{"state":"CONNECTED"}""")
        assertNull(old.via)
    }
}
