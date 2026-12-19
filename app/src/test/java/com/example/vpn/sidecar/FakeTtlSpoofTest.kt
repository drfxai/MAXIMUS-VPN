package com.example.vpn.sidecar

import com.example.data.model.AppSettings
import com.example.data.model.EngineType
import com.example.data.model.VlessProfile
import com.example.vpn.smart.FakeSniMemory
import com.example.vpn.smart.RouteRecipe
import com.example.xray.XrayConfigBuilder
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class FakeTtlSpoofTest {
    private val original = VlessProfile(name = "tls", address = "104.16.1.1", port = 443, uuid = "test-id",
        security = "tls", sni = "real.example", host = "real.example", transport = "ws", path = "/ws")
    private val context = SidecarContext(File("."), File("/unused/libbyedpi.so"), 19080,
        "test-user", "test-password-123456789", AppSettings().operationalMode)
    private var savedIdentity: (() -> String?)? = null

    @Before fun noNetwork() { savedIdentity = FakeTtlSpoof.networkIdentity; FakeTtlSpoof.networkIdentity = null }
    @After fun restore() { FakeTtlSpoof.networkIdentity = savedIdentity }

    @Test fun offByDefaultAndPlainConfigUnchanged() {
        assertFalse(FakeTtlSpoof.isEnabled(original))
        assertFalse(FakeTtlSpoof.isEnabled(VlessProfile(name = "n", address = "1.1.1.1", port = 443, uuid = "u")))
        assertNull(Sidecars.forProfile(original))
        val config = XrayConfigBuilder.buildJson(original, AppSettings())
        assertFalse(config.contains("fake-sni-dialer"))
        assertFalse(config.contains("fakeSni"))
    }

    @Test fun autoTtlStartsByedpiWithDefaultTtlAndDecoy() {
        val on = FakeTtlSpoof.enable(original, "ChatGPT.com ", FakeTtlSpoof.AUTO)
        assertTrue(FakeTtlSpoof.isEnabled(on))
        assertEquals(original.id, on.id)
        assertEquals("chatgpt.com", FakeTtlSpoof.sni(on))
        assertEquals(FakeTtlSpoof.AUTO, FakeTtlSpoof.ttl(on))
        assertEquals(ByedpiSidecar.ID, Sidecars.forProfile(on)?.id)
        assertNull(ByedpiSidecar.problem(on))
        val command = ByedpiSidecar.prepare(on, AppSettings(), context).command
        assertTrue(command.containsAll(listOf("--fake", "-1", "--ttl", "8", "--fake-sni", "chatgpt.com", "--no-udp", "--no-domain")))
        assertEquals("8", command[command.indexOf("--ttl") + 1])
        assertFalse(command.contains("--md5sig"))
    }

    @Test fun fixedTtlIsUsedAsIs() {
        val on = FakeTtlSpoof.enable(original, "auth.vercel.com", 5)
        val command = ByedpiSidecar.prepare(on, AppSettings(), context).command
        assertEquals("5", command[command.indexOf("--ttl") + 1])
        assertEquals("auth.vercel.com", command[command.indexOf("--fake-sni") + 1])
    }

    @Test fun autoTtlTakesTheNetworksRememberedWinner() {
        val now = System.currentTimeMillis()
        val memory = FakeSniMemory.State(ttlWinner = FakeSniMemory.TtlWinner("www.microsoft.com", 4, now))
        assertEquals(4, FakeTtlSpoof.resolveTtl(FakeTtlSpoof.AUTO, memory))
        assertEquals(12, FakeTtlSpoof.resolveTtl(12, memory))
        assertEquals(FakeTtlSpoof.DEFAULT_TTL, FakeTtlSpoof.resolveTtl(FakeTtlSpoof.AUTO, FakeSniMemory.State()))
        // An expired winner is dropped by the memory itself.
        val old = FakeSniMemory.State(ttlWinner = FakeSniMemory.TtlWinner("x.example", 3, now - FakeSniMemory.MEMORY_MS - 1)).live(now)
        assertEquals(FakeTtlSpoof.DEFAULT_TTL, FakeTtlSpoof.resolveTtl(FakeTtlSpoof.AUTO, old))
    }

    @Test fun xrayKeepsRealTlsAndOnlyDialsThroughByedpi() {
        val on = FakeTtlSpoof.enable(original, "chatgpt.com", FakeTtlSpoof.AUTO)
        val wrapped = ByedpiSidecar.wrap(on, context)
        val outbounds = JSONObject(wrapped.rawConfig).getJSONArray("outbounds")
        assertEquals(2, outbounds.length())
        val real = outbounds.getJSONObject(0)
        val stream = real.getJSONObject("streamSettings")
        assertEquals("real.example", stream.getJSONObject("tlsSettings").getString("serverName"))
        assertFalse(stream.getJSONObject("tlsSettings").optBoolean("allowInsecure"))
        assertEquals("fake-sni-dialer", stream.getJSONObject("sockopt").getString("dialerProxy"))
        val dialer = outbounds.getJSONObject(1)
        assertEquals("socks", dialer.getString("protocol"))
        assertEquals(19080, dialer.getJSONObject("settings").getJSONArray("servers").getJSONObject(0).getInt("port"))
        // The decoy never appears in the Xray config: only ByeDPI sends it.
        assertFalse(wrapped.rawConfig.contains("chatgpt.com"))
    }

    @Test fun disableRestoresTheProfile() {
        val on = FakeTtlSpoof.enable(original, "chatgpt.com", 6)
        val off = FakeTtlSpoof.disable(on)
        assertFalse(FakeTtlSpoof.isEnabled(off))
        assertEquals(JSONObject(original.extraSettings.ifBlank { "{}" }).toString(), JSONObject(off.extraSettings).toString())
        assertEquals(XrayConfigBuilder.buildJson(original, AppSettings()), XrayConfigBuilder.buildJson(off, AppSettings()))
        // Changing the values in place keeps one spoof, not two.
        val changed = FakeTtlSpoof.enable(on, "www.chess.com", FakeTtlSpoof.AUTO)
        assertEquals("www.chess.com", FakeTtlSpoof.sni(changed))
        assertEquals(FakeTtlSpoof.AUTO, FakeTtlSpoof.ttl(changed))
    }

    @Test fun ineligibleProfilesAreRefusedWithAReason() {
        assertNull(FakeTtlSpoof.ineligibleReason(original))
        listOf(
            original.copy(security = "reality", publicKey = "k"),
            original.copy(security = "none"),
            original.copy(allowInsecure = true),
            original.copy(address = "localhost"),
            original.copy(address = "printer.local"),
            original.copy(address = "2606:4700::1"),
            original.copy(address = "10.0.0.1"),
            original.copy(finalMask = "{\"tcp\":[]}"),
            original.copy(engineType = EngineType.SING_BOX),
            original.copy(sni = "")
        ).forEach { p ->
            assertNotNull("expected a reason for $p", FakeTtlSpoof.ineligibleReason(p))
            assertTrue(runCatching { FakeTtlSpoof.enable(p, "chatgpt.com", FakeTtlSpoof.AUTO) }.isFailure)
        }
    }

    @Test fun invalidValuesAreRejected() {
        assertTrue(runCatching { FakeTtlSpoof.enable(original, "not a domain", FakeTtlSpoof.AUTO) }.isFailure)
        assertTrue(runCatching { FakeTtlSpoof.enable(original, "chatgpt.com --md5sig", FakeTtlSpoof.AUTO) }.isFailure)
        assertTrue(runCatching { FakeTtlSpoof.enable(original, "chatgpt.com", 33) }.isFailure)
        assertTrue(runCatching { FakeTtlSpoof.enable(original, "chatgpt.com", -1) }.isFailure)
        val on = FakeTtlSpoof.enable(original, "chatgpt.com", 8)
        val bad = on.copy(extraSettings = JSONObject(on.extraSettings).put(FakeTtlSpoof.KEY_TTL, 40).toString())
        assertNotNull(ByedpiSidecar.problem(bad))
        val missing = on.copy(extraSettings = JSONObject(on.extraSettings).apply { remove(FakeTtlSpoof.KEY_TTL) }.toString())
        assertNotNull(ByedpiSidecar.problem(missing))
    }

    @Test fun labProfilesStillUseTheirFixedTtl() {
        val lab = ByedpiSidecar.enable(original, "auth.vercel.com", 3)
        assertTrue(FakeTtlSpoof.isEnabled(lab))
        val command = ByedpiSidecar.prepare(lab, AppSettings(), context).command
        assertEquals("3", command[command.indexOf("--ttl") + 1])
    }

    private val named = original.copy(address = "vpn.example.com", sni = "real.example", host = "real.example")
    /** What RayVpnService.resolveEndpoint returns: the IP to dial, the name kept for TLS and Host. */
    private fun resolvesTo(ip: String, calls: IntArray = IntArray(1)): (VlessProfile) -> VlessProfile =
        { p -> calls[0]++; RouteRecipe.pinEndpoint(p, ip) }

    @Test fun serverNameProfilesQualify() {
        assertNull(FakeTtlSpoof.ineligibleReason(named))
        val on = FakeTtlSpoof.enable(named, "chatgpt.com", FakeTtlSpoof.AUTO)
        assertTrue(FakeTtlSpoof.isOptIn(on))
        assertNull(ByedpiSidecar.problem(on))
        // ByeDPI is only ever started on the resolved address.
        assertTrue(runCatching { ByedpiSidecar.prepare(on, AppSettings(), context) }.isFailure)
        // Lab and Smart Connect recovery profiles keep the literal-address rule.
        assertTrue(runCatching { ByedpiSidecar.enable(named, "auth.vercel.com", 3) }.isFailure)
    }

    @Test fun resolvedNameLocksByedpiToThePublicIpv4AndKeepsRealTls() {
        val on = FakeTtlSpoof.enable(named, "chatgpt.com", 6)
        val logs = mutableListOf<String>()
        val dialled = FakeTtlSpoof.forConnect(on, resolvesTo("104.16.2.2")) { logs += it }
        assertTrue(FakeTtlSpoof.isOptIn(dialled))
        assertEquals("104.16.2.2", dialled.address)
        assertEquals("real.example", dialled.sni)
        assertEquals("real.example", dialled.host)
        assertEquals(on.id, dialled.id)
        val launch = ByedpiSidecar.prepare(dialled, AppSettings(), context)
        assertEquals("104.16.2.2", launch.environment["MAXIMUS_PEER_IP"])
        assertEquals("443", launch.environment["MAXIMUS_PEER_PORT"])
        assertEquals("6", launch.command[launch.command.indexOf("--ttl") + 1])
        val stream = JSONObject(ByedpiSidecar.wrap(dialled, context).rawConfig).getJSONArray("outbounds")
            .getJSONObject(0).getJSONObject("streamSettings")
        assertEquals("real.example", stream.getJSONObject("tlsSettings").getString("serverName"))
        assertFalse(stream.getJSONObject("tlsSettings").optBoolean("allowInsecure"))
        assertTrue(logs.none { it.contains("104.16.2.2") })
    }

    @Test fun eachConnectResolvesAgain() {
        val on = FakeTtlSpoof.enable(named, "chatgpt.com", FakeTtlSpoof.AUTO)
        val calls = IntArray(1)
        assertEquals("104.16.2.2", FakeTtlSpoof.forConnect(on, resolvesTo("104.16.2.2", calls)).address)
        assertEquals("104.16.3.3", FakeTtlSpoof.forConnect(on, resolvesTo("104.16.3.3", calls)).address)
        assertEquals(2, calls[0])
        // The saved profile keeps its name; only the connect's copy carries the IP.
        assertEquals("vpn.example.com", on.address)
    }

    @Test fun unresolvableNameConnectsPlainlyWithoutSpoof() {
        val on = FakeTtlSpoof.enable(named, "chatgpt.com", FakeTtlSpoof.AUTO)
        val logs = mutableListOf<String>()
        val plain = FakeTtlSpoof.forConnect(on, { throw IllegalStateException("cannot resolve the server address") }) { logs += it }
        assertFalse(FakeTtlSpoof.isEnabled(plain))
        assertNull(Sidecars.forProfile(plain))
        assertEquals("vpn.example.com", plain.address)
        assertFalse(XrayConfigBuilder.buildJson(plain, AppSettings()).contains("fake-sni-dialer"))
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("without"))
    }

    @Test fun unusableAnswerConnectsPlainlyOnTheResolvedAddress() {
        val on = FakeTtlSpoof.enable(named, "chatgpt.com", FakeTtlSpoof.AUTO)
        listOf("2606:4700::1", "10.0.0.7").forEach { ip ->
            val plain = FakeTtlSpoof.forConnect(on, resolvesTo(ip))
            assertFalse(FakeTtlSpoof.isEnabled(plain))
            assertEquals(ip, plain.address)
            assertEquals("real.example", plain.sni)
        }
    }

    @Test fun startFailureFallbackIsThePlainProfile() {
        // RayVpnService drops the spoof when ByeDPI does not start: the same server, verified TLS, no dialer.
        val dialled = FakeTtlSpoof.forConnect(FakeTtlSpoof.enable(named, "chatgpt.com", FakeTtlSpoof.AUTO), resolvesTo("104.16.2.2"))
        val plain = FakeTtlSpoof.disable(dialled)
        assertNull(Sidecars.forProfile(plain))
        val config = XrayConfigBuilder.buildJson(plain, AppSettings())
        assertFalse(config.contains("fake-sni-dialer"))
        assertTrue(config.contains("104.16.2.2"))
        assertTrue(config.contains("real.example"))
    }

    @Test fun otherProfilesPassThroughUntouched() {
        val never: (VlessProfile) -> VlessProfile = { error("must not resolve") }
        assertEquals(original, FakeTtlSpoof.forConnect(original, never))
        val lab = ByedpiSidecar.enable(original, "auth.vercel.com", 3)
        assertEquals(lab, FakeTtlSpoof.forConnect(lab, never))
        val literal = FakeTtlSpoof.enable(original, "chatgpt.com", FakeTtlSpoof.AUTO)
        assertEquals(literal, FakeTtlSpoof.forConnect(literal, never))
    }

    @Test fun cancellationIsNotTreatedAsAFailedLookup() {
        val on = FakeTtlSpoof.enable(named, "chatgpt.com", FakeTtlSpoof.AUTO)
        assertTrue(runCatching { FakeTtlSpoof.forConnect(on, { throw kotlinx.coroutines.CancellationException("stop") }) }
            .exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }
}
