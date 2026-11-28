package com.example.vpn.connections

import com.example.data.model.AppSettings
import com.example.data.model.VlessProfile
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import com.example.vpn.connections.CloudflareSplit.Mode
import com.example.vpn.connections.CloudflareSplit.Plan
import com.example.vpn.connections.CloudflareSplit.Second
import com.example.vpn.sidecar.BuiltinExitNode
import com.example.vpn.sidecar.LanternRelayHop
import com.example.vpn.sidecar.RunningEngine
import com.example.xray.XrayConfigBuilder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Build 183: Cloudflare-hosted sites through the relay go through a second verified engine (CloudflareSplit). */
class CloudflareSplitTest {
    private val relay = ConfigFreeMethod.CLOUDFLARE_RELAY.id
    private val relayLantern = ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN.id

    @After fun tearDown() = CloudflareSplit.stop()

    // ---- routing decision -------------------------------------------------------------------------------------------

    @Test fun smartSplitsTheRelayByItselfLanternFirst() {
        assertEquals(Plan(Mode.SPLIT, Second.LANTERN), CloudflareSplit.decide(relay, smart = true, lanternAvailable = true, ownServerVerified = true))
        assertEquals(Plan(Mode.SPLIT, Second.OWN_SERVER), CloudflareSplit.decide(relay, smart = true, lanternAvailable = false, ownServerVerified = true))
        assertEquals(Plan(Mode.SPLIT, Second.NONE), CloudflareSplit.decide(relay, smart = true, lanternAvailable = false, ownServerVerified = false))
    }

    @Test fun thePlainManualRelayPickNeverAddsASecondEngine() {
        for (lantern in listOf(true, false)) for (own in listOf(true, false)) {
            assertEquals(Plan(Mode.BLOCK), CloudflareSplit.decide(relay, smart = false, lanternAvailable = lantern, ownServerVerified = own))
        }
    }

    @Test fun theLabelledPickSplitsWhetherManualOrSmart() {
        for (smart in listOf(true, false)) {
            assertEquals(Plan(Mode.SPLIT, Second.LANTERN), CloudflareSplit.decide(relayLantern, smart, true, false))
            assertEquals(Plan(Mode.SPLIT, Second.OWN_SERVER), CloudflareSplit.decide(relayLantern, smart, false, true))
            assertEquals(Plan(Mode.SPLIT, Second.NONE), CloudflareSplit.decide(relayLantern, smart, false, false))
        }
    }

    @Test fun otherConnectionsAreNeverSplit() {
        for (id in listOf(ConfigFreeMethod.RADIANCE.id, ConfigFreeMethod.SERVERLESS_LANTERN.id, "saved-1", null)) {
            assertEquals(Plan(Mode.OFF), CloudflareSplit.decide(id, smart = true, lanternAvailable = true, ownServerVerified = true))
        }
    }

    @Test fun theNewPickSitsNextToTheRelayAndIsARelay() {
        val methods = ConfigFreeMethod.entries
        assertEquals(methods.indexOf(ConfigFreeMethod.CLOUDFLARE_RELAY) + 1, methods.indexOf(ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN))
        assertEquals("Cloudflare relay + Lantern (for Cloudflare sites)", ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN.title)
        assertNull(ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN.aetherTransport)
        assertTrue(CloudflareRelayRuntime.handles(ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN.profile()))
        assertTrue(CloudflareRelayRuntime.handles(ConfigFreeMethod.CLOUDFLARE_RELAY.profile()))
    }

    @Test fun diagnosticsNameTheSplitRoute() {
        assertEquals("Cloudflare sites via Lantern", CloudflareSplit.routeLabel(Plan(Mode.SPLIT, Second.LANTERN)))
        assertEquals("Cloudflare sites via your own server", CloudflareSplit.routeLabel(Plan(Mode.SPLIT, Second.OWN_SERVER)))
        assertTrue(CloudflareSplit.routeLabel(Plan(Mode.BLOCK))!!.contains("Cloudflare relay + Lantern"))
        assertNull(CloudflareSplit.routeLabel(Plan(Mode.OFF)))
    }

    // ---- the Xray config --------------------------------------------------------------------------------------------

    private fun config(): JSONObject = JSONObject().put("outbounds", JSONArray()
            .put(JSONObject().put("tag", "proxy").put("protocol", "vless")).put(JSONObject().put("tag", "direct").put("protocol", "freedom")))
        .put("routing", JSONObject().put("domainStrategy", "AsIs").put("rules", JSONArray()
            .put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("private-dns-query")).put("outboundTag", "proxy"))
            .put(JSONObject().put("type", "field").put("port", "53").put("outboundTag", "private-dns-out"))
            .put(JSONObject().put("type", "field").put("ip", JSONArray().put("::/0")).put("outboundTag", "private-ipv6-block"))
            .put(JSONObject().put("type", "field").put("network", "udp").put("port", "443").put("outboundTag", "block"))
            .put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("hotspot-socks")).put("outboundTag", "proxy"))
            .put(JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", "proxy"))))

    private fun rules(root: JSONObject) = root.getJSONObject("routing").getJSONArray("rules").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    private fun outbound(root: JSONObject, tag: String) = root.getJSONArray("outbounds").let { a ->
        (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optString("tag") == tag } }

    @Test fun splitSendsCloudflareTcpToTheSecondEngineBeforeTheCatchAll() {
        val root = CloudflareSplit.apply(config(), Plan(Mode.SPLIT, Second.LANTERN), CloudflareSplit.socksOutbound(40001, "u", "p"))
        val out = outbound(root, CloudflareSplit.TAG)!!
        assertEquals("socks", out.getString("protocol"))
        val server = out.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("127.0.0.1", server.getString("address"))
        assertEquals(40001, server.getInt("port"))
        val r = rules(root)
        // After private DNS, the IPv6 and QUIC blocks and the hotspot rule; before the catch-all.
        assertEquals(CloudflareSplit.TAG, r[5].getString("outboundTag"))
        assertEquals("tcp", r[5].getString("network"))
        assertEquals(CloudflareRanges.ALL.size, r[5].getJSONArray("ip").length())
        assertEquals("proxy", r[6].getString("outboundTag"))
        assertEquals("hotspot-socks", r[4].getJSONArray("inboundTag").getString(0))
        assertEquals(7, r.size)
        assertEquals("IPOnDemand", root.getJSONObject("routing").getString("domainStrategy"))
        // Xray's own lookups go through the second engine (fail fast while it is not ready).
        assertEquals(CloudflareSplit.TAG, r[0].getString("outboundTag"))
        // Everything else stays on the relay: the proxy outbound is untouched and first.
        assertEquals("proxy", root.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
    }

    @Test fun thePlainPickFailsCloudflareAddressesAtOnceWithoutChangingTheRest() {
        val root = CloudflareSplit.apply(config(), Plan(Mode.BLOCK), CloudflareSplit.socksOutbound(1, "u", "p"))
        assertEquals("blackhole", outbound(root, CloudflareSplit.TAG)!!.getString("protocol"))
        val r = rules(root)
        assertEquals(CloudflareSplit.TAG, r[5].getString("outboundTag"))
        assertFalse(r[5].has("network"))
        assertEquals("AsIs", root.getJSONObject("routing").getString("domainStrategy"))
        assertEquals("proxy", r[0].getString("outboundTag"))
    }

    @Test fun noSecondEngineFailsFastInsteadOfHanging() {
        for (second in listOf(null, CloudflareSplit.socksOutbound(1, "u", "p"))) {
            val root = CloudflareSplit.apply(config(), Plan(Mode.SPLIT, Second.NONE), second)
            assertEquals("blackhole", outbound(root, CloudflareSplit.TAG)!!.getString("protocol"))
            assertEquals("AsIs", root.getJSONObject("routing").getString("domainStrategy"))
        }
        val root = CloudflareSplit.apply(config(), Plan(Mode.SPLIT, Second.LANTERN), null)
        assertEquals("blackhole", outbound(root, CloudflareSplit.TAG)!!.getString("protocol"))
    }

    @Test fun offLeavesTheConfigAsItWasAndTheSplitIsAddedOnce() {
        val before = config().toString()
        assertEquals(before, CloudflareSplit.apply(config(), Plan(Mode.OFF), null).toString())
        val once = CloudflareSplit.apply(config(), Plan(Mode.BLOCK), null)
        assertTrue(runCatching { CloudflareSplit.apply(once, Plan(Mode.BLOCK), null) }.isFailure)
        // A config with no rules gets the rule alone.
        val bare = CloudflareSplit.apply(JSONObject(), Plan(Mode.BLOCK), null)
        assertEquals(1, rules(bare).size)
    }

    @Test fun theSplitFitsTheRealRelayConfig() {
        val profile = VlessProfile(name = "Cloudflare relay", address = "relay.example.workers.dev", port = 443,
            uuid = "00000000-0000-0000-0000-000000000001", transport = "ws", security = "tls", sni = "relay.example.workers.dev")
            .copy(id = ConfigFreeMethod.CLOUDFLARE_RELAY.id)
        val root = CloudflareSplit.apply(JSONObject(XrayConfigBuilder.buildJson(profile, AppSettings())),
            Plan(Mode.SPLIT, Second.LANTERN), CloudflareSplit.socksOutbound(40002, "u", "p"))
        val r = rules(root)
        val at = r.indexOfFirst { it.optString("outboundTag") == CloudflareSplit.TAG && it.has("ip") }
        assertTrue(at >= 0)
        // Nothing before it is a catch-all that would take Cloudflare sites to the relay first.
        r.take(at).forEach { assertTrue(it.toString(), it.has("inboundTag") || it.has("port") || it.has("ip")) }
        assertTrue(r.any { it.optJSONArray("inboundTag")?.optString(0) == "private-dns-query" && it.optString("outboundTag") == CloudflareSplit.TAG })
        assertEquals("IPOnDemand", root.getJSONObject("routing").getString("domainStrategy"))
    }

    // ---- the session ------------------------------------------------------------------------------------------------

    private class FakeEngine : RunningEngine {
        @Volatile var stopped = false
        override val isAlive get() = !stopped
        override fun awaitReady(timeoutMs: Long) = true
        override fun stop() { stopped = true }
    }

    @Test fun lanternNotReadyFailsFastAndTheLogSaysWhyWithoutAddresses() {
        val logs = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val done = CountDownLatch(1)
        CloudflareSplit.begin(Plan(Mode.SPLIT, Second.LANTERN), ownServer = { null }, freePort = { 40003 }, token = { "t$it" },
            startLantern = { _, _, _ -> throw BuiltinExitNode.ExitNodeFailure(LanternRelayHop.NOT_READY) },
            log = { m, e -> logs += m to e; if (e) done.countDown() })
        assertTrue(done.await(5, TimeUnit.SECONDS))
        // The session still points at the loopback port, which nothing answers: Cloudflare sites fail at once.
        val second = CloudflareSplit.session!!.second!!
        assertEquals(40003, second.getJSONObject("settings").getJSONArray("servers").getJSONObject(0).getInt("port"))
        val error = logs.first { it.second }.first
        assertTrue(error, error.contains(LanternRelayHop.NOT_READY))
        val ip = Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b|[0-9a-f]{1,4}:[0-9a-f]{0,4}:")
        logs.forEach { assertFalse(it.first, ip.containsMatchIn(it.first)) }
    }

    @Test fun lanternThatBecomesReadyIsKeptAndStoppedWithTheSession() {
        val engine = FakeEngine()
        val ready = CountDownLatch(1)
        CloudflareSplit.begin(Plan(Mode.SPLIT, Second.LANTERN), { null }, { 40004 }, { "t$it" },
            startLantern = { port, user, pass -> BuiltinExitNode.Started(engine, LanternRelayHop.upstream(user, pass, port)) },
            log = { m, _ -> if (m.contains("ready and verified")) ready.countDown() })
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        assertFalse(engine.stopped)
        CloudflareSplit.stop()
        assertTrue(engine.stopped)
        assertNull(CloudflareSplit.session)
    }

    @Test fun aLanternThatStartsAfterTheSessionEndedIsStopped() {
        val engine = FakeEngine()
        val gate = CountDownLatch(1)
        val finished = CountDownLatch(1)
        CloudflareSplit.begin(Plan(Mode.SPLIT, Second.LANTERN), { null }, { 40005 }, { "t$it" },
            startLantern = { port, user, pass -> gate.await(5, TimeUnit.SECONDS); BuiltinExitNode.Started(engine, LanternRelayHop.upstream(user, pass, port)).also { finished.countDown() } },
            log = { _, _ -> })
        CloudflareSplit.stop()
        gate.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        val until = System.currentTimeMillis() + 5_000
        while (!engine.stopped && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue(engine.stopped)
    }

    @Test fun noSecondEngineAndThePlainPickLeaveABlackholeSession() {
        val logs = mutableListOf<Pair<String, Boolean>>()
        CloudflareSplit.begin(Plan(Mode.SPLIT, Second.NONE), { null }, { error("no port") }, { "t" }, { _, _, _ -> error("no lantern") },
            { m, e -> logs += m to e })
        assertNull(CloudflareSplit.session!!.second)
        assertTrue(logs.single().second)
        logs.clear()
        CloudflareSplit.begin(Plan(Mode.BLOCK), { null }, { error("no port") }, { "t" }, { _, _, _ -> error("no lantern") }, { m, e -> logs += m to e })
        assertEquals(Mode.BLOCK, CloudflareSplit.session!!.plan.mode)
        assertTrue(logs.single().first.contains("Smart Connect"))
        val root = CloudflareSplit.applyActive(config())
        assertEquals("blackhole", outbound(root, CloudflareSplit.TAG)!!.getString("protocol"))
        CloudflareSplit.begin(Plan(Mode.OFF), { null }, { 1 }, { "t" }, { _, _, _ -> error("x") }, { _, _ -> })
        assertNull(CloudflareSplit.session)
        assertEquals(config().toString(), CloudflareSplit.applyActive(config()).toString())
    }

    @Test fun ownServerIsUsedWhenItsOutboundIsReadyElseFailFast() {
        CloudflareSplit.begin(Plan(Mode.SPLIT, Second.OWN_SERVER), { JSONObject().put("tag", "proxy").put("protocol", "vless") },
            { 1 }, { "t" }, { _, _, _ -> error("x") }, { _, _ -> })
        val root = CloudflareSplit.applyActive(config())
        assertEquals("vless", outbound(root, CloudflareSplit.TAG)!!.getString("protocol"))
        assertNotNull(outbound(root, "proxy"))
        CloudflareSplit.begin(Plan(Mode.SPLIT, Second.OWN_SERVER), { null }, { 1 }, { "t" }, { _, _, _ -> error("x") }, { _, _ -> })
        assertEquals(Second.NONE, CloudflareSplit.session!!.plan.second)
    }
}
