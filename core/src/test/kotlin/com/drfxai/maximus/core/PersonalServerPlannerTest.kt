package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.NodeSummary
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import com.drfxai.maximus.core.link.ParseResult
import com.drfxai.maximus.core.link.ShareLinkParser
import com.example.vpn.personal.PersonalServerProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Phase 3: a configured personal server is a Smart Connect candidate; a manual pick stays exact. */
class PersonalServerPlannerTest {
    private val all = EngineId.entries.toSet()
    private val cfOk = CloudflareState(3, 3)
    private val cfZero = CloudflareState(0, 3)

    @Test fun personalServerIsASmartCandidateEvenWithNodesOff() {
        val nodes = listOf(NodeSummary("mine", true, 120, needsCloudflare = false, personal = true), NodeSummary("sub", true, 50, false))
        val plan = SmartConnectPlanner.plan(true, null, all, nodes, includeNodes = false, verifiedHere = null, cloudflare = cfOk)
        assertTrue(Candidate(EngineId.NODE, "mine") in plan)
        assertFalse(plan.any { it.nodeId == "sub" })
        // Healthy personal server goes before the built-ins.
        assertEquals(Candidate(EngineId.NODE, "mine"), plan.first())
    }

    @Test fun untestedPersonalServerComesAfterBuiltIns() {
        val nodes = listOf(NodeSummary("mine", null, null, needsCloudflare = false, personal = true))
        val plan = SmartConnectPlanner.plan(true, null, all, nodes, includeNodes = false, verifiedHere = null, cloudflare = cfOk)
        assertEquals(EngineId.LANTERN, plan.first().engine)
        assertTrue(plan.indexOf(Candidate(EngineId.NODE, "mine")) > plan.indexOf(Candidate(EngineId.PSIPHON)))
    }

    @Test fun cloudflareHostedPersonalServerGoesLastUnderCfZero() {
        val nodes = listOf(NodeSummary("cf", true, 10, needsCloudflare = true, personal = true), NodeSummary("other", true, 300, needsCloudflare = false, personal = true))
        val plan = SmartConnectPlanner.plan(true, null, all, nodes, includeNodes = false, verifiedHere = null, cloudflare = cfZero)
        assertEquals(Candidate(EngineId.NODE, "other"), plan.first())
        assertEquals(Candidate(EngineId.NODE, "cf"), plan.last())
    }

    @Test fun manualPickOfAPersonalServerIsExact() {
        val nodes = listOf(NodeSummary("mine", false, null, needsCloudflare = false, personal = true))
        val plan = SmartConnectPlanner.plan(false, Candidate(EngineId.NODE, "mine"), all, nodes, includeNodes = true, verifiedHere = "lantern", cloudflare = cfZero)
        assertEquals(listOf(Candidate(EngineId.NODE, "mine")), plan)
    }

    @Test fun acceptedProfilesParseIntoSingBoxOutbounds() {
        val uuid = "3f1a2b4c-5d6e-4f70-8a9b-0c1d2e3f4a5b"
        val links = listOf(
            "vless://$uuid@203.0.113.10:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.example.com&fp=chrome&pbk=jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0&sid=6ba85179&type=tcp#r",
            "vless://$uuid@cdn.example.net:443?security=tls&sni=a.example&type=ws&host=a.example&path=%2Fws#w",
            "trojan://secret@cdn.example.net:443?security=tls&type=grpc&serviceName=g&sni=a.example#g",
        )
        links.forEach { l ->
            assertTrue(PersonalServerProfile.classify(l) is PersonalServerProfile.Verdict.Ok, l)
            val r = ShareLinkParser.parse(l)
            assertTrue(r is ParseResult.Ok, "$l -> $r")
        }
    }
}
