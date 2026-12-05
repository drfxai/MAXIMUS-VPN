package com.example.vpn.diagnostics.report

import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.data.model.VlessProfile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase A UX: the report carries "Connected via" and the exit truth (country codes only, never the config's name). */
class PhaseAUxReportTest {
    private val env = ReportEnvironment("1.0.5", 190, "abc", "now", "14", 34, "test device", "Xray")

    private fun inputs(c: ConnectionState) = DiagnosticReportBuilder.Inputs(
        generatedAt = 1_760_000_000_000, env = env, connection = c, networkProfile = null, events = emptyList(),
        eventLogTruncated = false, tests = emptyList(), runtime = JSONObject(), profileRef = "p:1")

    private val profile = VlessProfile(name = "\uD83C\uDDE9\uD83C\uDDEA Berlin private", address = "203.0.113.9", port = 443,
        uuid = "123e4567-e89b-12d3-a456-426614174000")

    @Test fun `mismatch and the winning variant are in the json and the summary`() {
        val c = ConnectionState(status = ConnectionStatus.CONNECTED, activeProfile = profile, exitCountryCode = "US",
            connectedVia = "TLS handshake split into small pieces", connectedViaKind = "fragment", attemptId = "a1")
        val json = DiagnosticReportBuilder.json(inputs(c))
        assertEquals("fragment", json.getJSONObject("connectedVia").getString("kind"))
        val truth = json.getJSONObject("exitTruth")
        assertEquals("DE", truth.getString("claimed"))
        assertEquals("US", truth.getString("measured"))
        assertEquals("MISMATCH", truth.getString("verdict"))
        assertTrue(!json.toString().contains("Berlin"))
        val summary = DiagnosticReportBuilder.summary(inputs(c))
        assertTrue(summary, summary.contains("Connected via: TLS handshake split into small pieces (fragment)"))
        assertTrue(summary, summary.contains("Exit truth: exit US differs from the claimed DE"))
    }

    @Test fun `nothing measured while disconnected`() {
        val c = ConnectionState(status = ConnectionStatus.DISCONNECTED, activeProfile = profile, exitCountryCode = "US")
        assertEquals("NOT_MEASURED", DiagnosticReportBuilder.json(inputs(c)).getJSONObject("exitTruth").getString("verdict"))
        assertTrue(DiagnosticReportBuilder.json(inputs(c)).isNull("connectedVia"))
    }
}
