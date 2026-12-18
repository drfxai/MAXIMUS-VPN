package com.example

import com.example.data.model.AppSettings
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.ConnectDeadline
import com.example.vpn.antisanction.AiServices
import com.example.vpn.antisanction.AiTrace
import com.example.vpn.antisanction.AntiSanctionChain
import com.example.vpn.antisanction.AntiSanctionRace
import com.example.vpn.antisanction.AntiSanctionSession
import com.example.vpn.antisanction.AntiSanctionStore
import com.example.vpn.antisanction.AntiSanctionXray
import com.example.vpn.antisanction.FreeSocksNodes
import com.example.vpn.connections.FirstVerifiedRace
import com.example.xray.XrayConfigBuilder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** "رفع تحریم سریع" (AntiSanctionChain): trace verdict, FreeSocks nodes, the Xray overlay and the race. */
class AntiSanctionChainTest {

    // ---- AI check (trace verdict) ------------------------------------------------------------------------------

    private fun trace(loc: String?, ip: String = "198.51.100.7", warp: String = "off") =
        AiTrace.parse(listOfNotNull("fl=123f", "h=chatgpt.com", "ip=$ip", "ts=1765200000.1", loc?.let { "loc=$it" }, "warp=$warp").joinToString("\n"))

    @Test fun traceParsesLocIpAndWarp() {
        val t = trace("DE", ip = "163.123.193.6")
        assertEquals("DE", t.loc)
        assertEquals("163.123.193.6", t.ip)
        assertEquals("off", t.warp)
        assertEquals(AiTrace.Verdict.OK, AiTrace.verdict(t))
    }

    @Test fun iranianExitIsRejected() {
        assertEquals(AiTrace.Verdict.IRAN, AiTrace.verdict(trace("IR", ip = "37.202.246.137")))
    }

    @Test fun warpExitIsRejectedEvenWhenGeolocatedToIran() {
        // Build 196: MASQUE HTTP/2 straight to WARP, trace ip=104.28.214.161 loc=IR.
        assertEquals(AiTrace.Verdict.WARP, AiTrace.verdict(trace("IR", ip = "104.28.214.161")))
        assertEquals(AiTrace.Verdict.WARP, AiTrace.verdict(trace("DE", ip = "104.28.197.9", warp = "on")))
        assertEquals(AiTrace.Verdict.WARP, AiTrace.verdict(trace("NL", warp = "plus")))
        assertTrue(AiTrace.isWarpEgress("2a09:bac1:1e40::4"))
        assertFalse(AiTrace.isWarpEgress("2a09:bad0::1"))
        assertFalse(AiTrace.isWarpEgress("162.159.198.1"))
    }

    @Test fun refusedCountriesAndMissingAnswersFail() {
        assertEquals(AiTrace.Verdict.UNSUPPORTED, AiTrace.verdict(trace("RU")))
        assertEquals(AiTrace.Verdict.UNSUPPORTED, AiTrace.verdict(trace("HK")))
        assertEquals(AiTrace.Verdict.UNSUPPORTED, AiTrace.verdict(trace("T1")))
        assertEquals(AiTrace.Verdict.NO_ANSWER, AiTrace.verdict(trace(null)))
        assertEquals(AiTrace.Verdict.NO_ANSWER, AiTrace.verdict(null))
        assertEquals(AiTrace.Verdict.NO_ANSWER, AiTrace.verdict(AiTrace.parse("<html>blocked</html>")))
    }

    @Test fun checkPassesOnlyWithoutIranWarpOrRefusal() {
        assertTrue(AiTrace.check(trace("DE"), trace("DE")).passed)
        // One service silent, the other clean: accepted.
        assertTrue(AiTrace.check(trace("NL"), null).passed)
        val mixed = AiTrace.check(trace("DE"), trace("IR"))
        assertFalse(mixed.passed)
        assertEquals(AiTrace.Verdict.IRAN, mixed.reason)
        assertFalse(AiTrace.check(null, null).passed)
        assertEquals(AiTrace.Verdict.NO_ANSWER, AiTrace.check(null, null).reason)
        assertEquals("DE", AiTrace.check(null, trace("DE")).country)
    }

    @Test fun aiDomainsMatchSubdomainsOnly() {
        assertTrue(AiServices.matches("chatgpt.com"))
        assertTrue(AiServices.matches("ab.chatgpt.com."))
        assertTrue(AiServices.matches("gemini.google.com"))
        assertFalse(AiServices.matches("www.google.com"))
        assertFalse(AiServices.matches("notchatgpt.com"))
        assertTrue(AiServices.xrayDomains().toString().contains("domain:claude.ai"))
    }

    // ---- FreeSocks subscription and nodes ----------------------------------------------------------------------------

    private fun node(name: String, transport: String, security: String, id: String = name,
                     protocol: ProtocolType = ProtocolType.VLESS) = VlessProfile(
        id = id, name = name, address = "$id.example.net", port = 443, uuid = "00000000-0000-4000-8000-000000000000",
        transport = transport, security = security, sni = "$id.example.net", publicKey = if (security == "reality") "pbk" else "",
        protocolType = protocol)

    @Test fun accountNumberIsNotASubscription() {
        assertEquals(FreeSocksNodes.Input.AccountNumber, FreeSocksNodes.classify("1234 5678 9012 3456 7890 1234 5678 9012"))
        assertEquals(FreeSocksNodes.Input.AccountNumber, FreeSocksNodes.classify("12345678901234567890123456789012"))
        val sub = FreeSocksNodes.classify("https://freesocks.example/api/v1/sub/AbC123")
        assertTrue(sub is FreeSocksNodes.Input.Subscription)
        assertEquals(FreeSocksNodes.Input.Invalid, FreeSocksNodes.classify("http://insecure.example/sub"))
        assertEquals(FreeSocksNodes.Input.Invalid, FreeSocksNodes.classify("vless://abc@host:443"))
    }

    @Test fun nodesOrderWebSocketThenRealityAndLastGoodFirst() {
        val reality = node("🇳🇱 NL reality", "tcp", "reality")
        val ws = node("🇩🇪 DE freedom-ws", "ws", "tls")
        val plain = node("🇩🇪 plain", "tcp", "none")
        val russia = node("🇷🇺 RU ws", "ws", "tls")
        val grpcTls = node("🇫🇮 FI grpc", "grpc", "tls")
        val shadowsocks = node("SS", "tcp", "none", protocol = ProtocolType.SHADOWSOCKS)
        val all = listOf(reality, plain, russia, grpcTls, ws, shadowsocks)
        assertEquals(listOf(ws, reality, grpcTls).map { it.id }, FreeSocksNodes.order(all, lastGoodId = null).map { it.id })
        assertEquals(listOf(grpcTls, ws, reality).map { it.id }, FreeSocksNodes.order(all, lastGoodId = grpcTls.id).map { it.id })
        // A remembered node that is no longer usable is not forced in.
        assertEquals(ws.id, FreeSocksNodes.order(all, lastGoodId = russia.id).first().id)
        assertEquals("DE", FreeSocksNodes.countryHint("🇩🇪 Frankfurt"))
        assertNull(FreeSocksNodes.countryHint("Frankfurt"))
        assertEquals(2, FreeSocksNodes.order(all, null, limit = 2).size)
    }

    @Test fun lastGoodRoundTripsAndExpires() {
        val now = 1_765_200_000_000L
        val good = AntiSanctionStore.LastGood("node-1", AntiSanctionRace.Path.CHAIN, now)
        assertEquals(good, AntiSanctionStore.LastGood.decode(good.encode(), now + 1000))
        assertNull(AntiSanctionStore.LastGood.decode(good.encode(), now + AntiSanctionStore.TTL_MS + 1))
        assertNull(AntiSanctionStore.LastGood.decode("garbage", now))
        assertNull(AntiSanctionStore.LastGood.decode("node|NOPE|1", now))
    }

    // ---- Xray overlay: dialerProxy, AI routing, kill switch -----------------------------------------------------------

    private fun baseConfig(): JSONObject = JSONObject().put("inbounds", JSONArray())
        .put("outbounds", JSONArray()
            .put(JSONObject().put("tag", "proxy").put("protocol", "vless").put("streamSettings", JSONObject().put("network", "ws")))
            .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
            .put(JSONObject().put("tag", "block").put("protocol", "blackhole")))
        .put("routing", JSONObject().put("rules", JSONArray()
            .put(JSONObject().put("type", "field").put("network", "udp").put("port", "443").put("outboundTag", "block"))
            .put(JSONObject().put("type", "field").put("outboundTag", "direct").put("ip", JSONArray().put("10.0.0.0/8")))
            .put(JSONObject().put("type", "field").put("outboundTag", "proxy").put("network", "tcp,udp"))))

    private fun rules(root: JSONObject) = root.getJSONObject("routing").getJSONArray("rules").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    private fun outbound(root: JSONObject, tag: String) = root.getJSONArray("outbounds").let { a ->
        (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optString("tag") == tag } }

    private val carrier = AntiSanctionXray.Socks(40001, "u", "p")
    private val verify = AntiSanctionXray.Socks(40002, "vu", "vp")

    @Test fun carrierUsesDialerProxyAndProbeConfigsGetNoRules() {
        val root = baseConfig()
        AntiSanctionXray.apply(root, AntiSanctionXray.Overlay(carrier = carrier))
        val proxy = outbound(root, "proxy")!!
        assertEquals(AntiSanctionXray.CARRIER_TAG, proxy.getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        assertEquals("ws", proxy.getJSONObject("streamSettings").getString("network"))
        val c = outbound(root, AntiSanctionXray.CARRIER_TAG)!!
        assertEquals("socks", c.getString("protocol"))
        val server = c.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("127.0.0.1", server.getString("address"))
        assertEquals(40001, server.getInt("port"))
        assertEquals("u", server.getJSONArray("users").getJSONObject(0).getString("user"))
        // A probe config (no session): routing and inbounds untouched.
        assertEquals(3, rules(root).size)
        assertEquals(0, root.getJSONArray("inbounds").length())
    }

    @Test fun sessionRoutesAiToExitAndEverythingElseDirect() {
        val root = baseConfig()
        AntiSanctionXray.apply(root, AntiSanctionXray.Overlay(carrier = carrier, verify = verify, session = true, restDirect = true))
        val r = rules(root)
        assertEquals(JSONArray().put(AntiSanctionXray.VERIFY_TAG).toString(), r[0].getJSONArray("inboundTag").toString())
        assertEquals("proxy", r[0].getString("outboundTag"))
        assertEquals("block", r[1].getString("outboundTag")) // AI QUIC → TCP fallback
        assertEquals("udp", r[1].getString("network"))
        assertEquals(AntiSanctionXray.AI_RULE_TAG, r[2].getString("ruleTag"))
        assertEquals("proxy", r[2].getString("outboundTag"))
        assertTrue(r[2].getJSONArray("domain").toString().contains("domain:chatgpt.com"))
        // The old catch-all to the exit now goes direct; no rule but the AI ones and the verify port reaches the exit.
        val catchAll = r.filter { AntiSanctionXray.isCatchAll(it) }
        assertEquals(1, catchAll.size)
        assertEquals("direct", catchAll.single().getString("outboundTag"))
        assertTrue(r.drop(3).none { it.optString("outboundTag") == "proxy" })
        val inbound = root.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(40002, inbound.getInt("port"))
        assertEquals("password", inbound.getJSONObject("settings").getString("auth"))
    }

    @Test fun restKeepsItsRoutingWhenNotDirect() {
        val root = baseConfig()
        AntiSanctionXray.apply(root, AntiSanctionXray.Overlay(verify = verify, session = true, restDirect = false))
        assertEquals("proxy", rules(root).last().getString("outboundTag"))
        assertNull(outbound(root, AntiSanctionXray.CARRIER_TAG))
    }

    @Test fun killSwitchSendsAiToBlackholeNeverDirect() {
        val root = baseConfig()
        AntiSanctionXray.apply(root, AntiSanctionXray.Overlay(verify = verify, session = true, restDirect = true, aiBlocked = true))
        val ai = rules(root).first { it.optString("ruleTag") == AntiSanctionXray.AI_RULE_TAG }
        assertEquals("block", ai.getString("outboundTag"))
        assertEquals("block", rules(root).first().getString("outboundTag"))
        // The AI rule comes before any direct rule.
        val aiIndex = rules(root).indexOf(ai)
        assertTrue(rules(root).withIndex().filter { it.value.optString("outboundTag") == "direct" }.all { it.index > aiIndex })
    }

    @Test fun overlayRoundTripsThroughProfileExtras() {
        val o = AntiSanctionXray.Overlay(carrier = AntiSanctionXray.Socks(1080), verify = verify, session = true, restDirect = false)
        val p = AntiSanctionXray.with(node("n", "ws", "tls"), o)
        assertEquals(o, AntiSanctionXray.overlayOf(p))
        assertNull(AntiSanctionXray.overlayOf(node("m", "ws", "tls")))
    }

    @Test fun builtSessionConfigKeepsPrivateDnsFirstAndChainsTheExit() {
        val p = AntiSanctionXray.with(node("de", "ws", "tls").copy(address = "203.0.113.10", path = "/ws"),
            AntiSanctionXray.Overlay(carrier = carrier, verify = verify, session = true, restDirect = true))
        val root = JSONObject(XrayConfigBuilder.buildJson(p, AppSettings()))
        val proxy = outbound(root, "proxy")!!
        assertEquals("vless", proxy.getString("protocol"))
        assertEquals(AntiSanctionXray.CARRIER_TAG, proxy.getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        val r = rules(root)
        val dns = r.indexOfFirst { it.optString("outboundTag") == "private-dns-out" }
        val ai = r.indexOfFirst { it.optString("ruleTag") == AntiSanctionXray.AI_RULE_TAG }
        assertTrue(dns in 0 until ai)
        assertEquals("direct", r.last { AntiSanctionXray.isCatchAll(it) }.getString("outboundTag"))
        assertTrue(root.has("fakedns"))
        assertTrue((0 until root.getJSONArray("inbounds").length()).any {
            root.getJSONArray("inbounds").getJSONObject(it).optString("tag") == AntiSanctionXray.VERIFY_TAG })
    }

    @Test fun launcherProfileIsAnEngineProfileWithItsOwnBudget() {
        val p = AntiSanctionChain.profile()
        assertTrue(AntiSanctionChain.handles(p))
        assertFalse(AntiSanctionChain.handles(node("x", "ws", "tls")))
        assertEquals(listOf(AntiSanctionChain.ENGINE), ConnectDeadline.engines(p))
        assertEquals(AntiSanctionChain.BUDGET_MS, ConnectDeadline.budgetMs(listOf(AntiSanctionChain.ENGINE)))
        assertTrue(AntiSanctionChain.BUDGET_MS > AntiSanctionRace.Plan().totalMs)
    }

    /** Iran rig, PR #385: the service's profile check rejected the launcher ("Mixed is not supported") on every connect. */
    @Test fun launcherProfilePassesTheServiceProfileChecks() {
        val p = AntiSanctionChain.profile()
        assertNull(com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(p))
        com.example.vless.VlessValidator.validate(p)
        assertTrue(com.example.vpn.sidecar.Sidecars.isEngineProfile(p))
    }

    @Test fun masqueTriesIpv6FirstOrTheRememberedFamily() {
        assertEquals(listOf("ipv6", "auto"), AntiSanctionSession.MasquePlan.families(null, linkIpv6 = true))
        assertEquals(listOf("auto"), AntiSanctionSession.MasquePlan.families(null, linkIpv6 = false))
        assertEquals(listOf("ipv4", "auto"), AntiSanctionSession.MasquePlan.families("ipv4", linkIpv6 = true))
        assertEquals(40_000L, AntiSanctionSession.MasquePlan.window(0, 2, 90_000L))
        assertEquals(90_000L, AntiSanctionSession.MasquePlan.window(1, 2, 90_000L))
        assertEquals(20_000L, AntiSanctionSession.MasquePlan.window(0, 2, 40_000L))
    }

    // ---- The race ------------------------------------------------------------------------------------------------------

    private class FakeCarrier(val name: String, val stopped: MutableList<String>) : AntiSanctionRace.Carrier {
        override val socks = AntiSanctionXray.Socks(1080)
        override fun stop() { stopped += name }
    }

    /** Lanes whose entries become ready after [readyMs] (null: never) and whose probes pass for [passes]. */
    private class FakeLanes(
        val readyMs: Map<AntiSanctionRace.Path, Long?>,
        val passes: Set<String>,
        val directDelayMs: Long = 0,
        val stopped: MutableList<String> = CopyOnWriteArrayList()
    ) : AntiSanctionRace.Lanes {
        val started = AtomicInteger()
        override fun startCarrier(path: AntiSanctionRace.Path, lane: FirstVerifiedRace.Lane, budgetMs: Long): AntiSanctionRace.Carrier? {
            val ms = readyMs[path] ?: return null
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) { if (lane.aborted) return null; Thread.sleep(5) }
            started.incrementAndGet()
            return FakeCarrier(path.name, stopped)
        }
        override fun probe(nodes: List<VlessProfile>, carrier: AntiSanctionRace.Carrier?, lane: FirstVerifiedRace.Lane): VlessProfile? {
            val key = (carrier as? FakeCarrier)?.name ?: "DIRECT"
            if (carrier == null && directDelayMs > 0) Thread.sleep(directDelayMs)
            return nodes.firstOrNull().takeIf { key in passes }
        }
    }

    private val nodes = listOf(node("🇩🇪 ws", "ws", "tls"))
    private val fast = AntiSanctionRace.Plan(chainMs = 2_000, psiphonDelayMs = 300, totalMs = 3_000)

    @Test fun directWinsAndTheMasqueEntryIsStopped() {
        val lanes = FakeLanes(mapOf(AntiSanctionRace.Path.CHAIN to 200L, AntiSanctionRace.Path.PSIPHON to 50L), setOf("DIRECT"), directDelayMs = 50)
        val out = AntiSanctionRace.run(nodes, fast, lanes)
        assertEquals(AntiSanctionRace.Path.DIRECT, out.winner?.path)
        assertNull(out.winner?.carrier)
        Thread.sleep(600) // the aborted lanes finish and give back anything they started
        assertEquals(lanes.started.get(), lanes.stopped.size)
    }

    @Test fun chainWinsWhenDirectIsFilteredAndPsiphonNeverStarts() {
        val lanes = FakeLanes(mapOf(AntiSanctionRace.Path.CHAIN to 100L, AntiSanctionRace.Path.PSIPHON to 50L), setOf("CHAIN"))
        val out = AntiSanctionRace.run(nodes, fast.copy(psiphonDelayMs = 1_500), lanes)
        assertEquals(AntiSanctionRace.Path.CHAIN, out.winner?.path)
        assertNotNull(out.winner?.carrier)
        assertFalse("CHAIN" in lanes.stopped)
        assertEquals(1, lanes.started.get())
    }

    @Test fun psiphonCarriesFreeSocksWhenTheOthersFail() {
        val lanes = FakeLanes(mapOf(AntiSanctionRace.Path.CHAIN to null, AntiSanctionRace.Path.PSIPHON to 50L), setOf("PSIPHON"))
        val out = AntiSanctionRace.run(nodes, fast, lanes)
        assertEquals(AntiSanctionRace.Path.PSIPHON, out.winner?.path)
        assertNotNull(out.winner?.node)
    }

    @Test fun psiphonExitIsOnlyTheLastResort() {
        // No node answers anywhere, Psiphon itself runs: its own exit, after the MASQUE lane finished, MASQUE stopped.
        val lanes = FakeLanes(mapOf(AntiSanctionRace.Path.CHAIN to 400L, AntiSanctionRace.Path.PSIPHON to 10L), emptySet())
        val out = AntiSanctionRace.run(nodes, fast, lanes)
        assertEquals(AntiSanctionRace.Path.PSIPHON_EXIT, out.winner?.path)
        assertNull(out.winner?.node)
        assertTrue("CHAIN" in lanes.stopped)
        assertFalse("PSIPHON" in lanes.stopped)
    }

    @Test fun nothingWorksMeansNoWinnerAndEverythingStopped() {
        val lanes = FakeLanes(mapOf(AntiSanctionRace.Path.CHAIN to 50L, AntiSanctionRace.Path.PSIPHON to null), emptySet())
        val out = AntiSanctionRace.run(nodes, fast, lanes)
        assertNull(out.winner)
        assertTrue("CHAIN" in lanes.stopped)
        assertTrue(out.tried.isNotEmpty())
    }

    @Test fun noNodesStillFailsCleanly() {
        val lanes = FakeLanes(mapOf(AntiSanctionRace.Path.CHAIN to null, AntiSanctionRace.Path.PSIPHON to null), setOf("DIRECT"))
        assertNull(AntiSanctionRace.run(emptyList(), fast.copy(psiphon = false), lanes).winner)
    }

    // ---- Iran rig fixes (PR #385) -------------------------------------------------------------------------------

    @Test fun firstAnswerDoesNotWaitForADeadNode() {
        val started = System.currentTimeMillis()
        val outcome = com.example.vpn.antisanction.FirstAnswer.run(listOf("dead", "live")) { item ->
            if (item == "dead") { Thread.sleep(3_000); false to "failed" } else { Thread.sleep(100); true to "100 ms" }
        }
        assertEquals("live", outcome.winner)
        assertEquals(listOf("100 ms"), outcome.reports)
        assertTrue(System.currentTimeMillis() - started < 2_000)
    }

    @Test fun firstAnswerReportsEveryFailureAndStopsOnAbort() {
        val none = com.example.vpn.antisanction.FirstAnswer.run(listOf(1, 2, 3)) { false to "failed $it" }
        assertNull(none.winner)
        assertEquals(3, none.reports.size)
        val started = System.currentTimeMillis()
        val aborted = com.example.vpn.antisanction.FirstAnswer.run(listOf(1), aborted = { System.currentTimeMillis() - started > 300 }) {
            Thread.sleep(3_000); true to "late"
        }
        assertNull(aborted.winner)
        assertTrue(System.currentTimeMillis() - started < 2_000)
        assertNull(com.example.vpn.antisanction.FirstAnswer.run(emptyList<Int>()) { true to "" }.winner)
    }

    @Test fun firstAnswerAsksInListOrderWhenTheLibraryRunsOneAtATime() {
        // libXray on the Iran rig: one pingBatch at a time. The last-good node is first in the list and must be asked first.
        val library = Any()
        val asked = CopyOnWriteArrayList<String>()
        val started = System.currentTimeMillis()
        val outcome = com.example.vpn.antisanction.FirstAnswer.run(listOf("last-good", "dead"), staggerMs = 100) { item ->
            synchronized(library) {
                asked += item
                if (item == "dead") { Thread.sleep(2_000); false to "failed" } else { Thread.sleep(100); true to "100 ms" }
            }
        }
        assertEquals("last-good", outcome.winner)
        assertEquals("last-good", asked.first())
        assertTrue(System.currentTimeMillis() - started < 1_500)
    }

    @Test fun staggeredProbesThatAreAbortedReportStopped() {
        val started = System.currentTimeMillis()
        val outcome = com.example.vpn.antisanction.FirstAnswer.run(listOf(1, 2), aborted = { System.currentTimeMillis() - started > 100 },
            staggerMs = 500) { Thread.sleep(1_000); true to "late" }
        assertNull(outcome.winner)
        assertTrue(System.currentTimeMillis() - started < 1_000)
    }

    @Test fun queuedProbeIsSkippedOnceTheBatchHasAWinner() {
        val lock = java.util.concurrent.locks.ReentrantLock(true)
        var decided = false
        assertEquals(true to "ok", AntiSanctionSession.ProbeQueue.run(lock, { decided }) { true to "ok" })
        decided = true
        var ran = false
        assertEquals(false to AntiSanctionSession.ProbeQueue.SKIPPED, AntiSanctionSession.ProbeQueue.run(lock, { decided }) { ran = true; true to "late" })
        assertFalse(ran)
        assertFalse(lock.isLocked)
    }

    @Test fun aPassDecidesTheBatchBeforeTheNextQueuedProbeGetsTheLock() {
        val lock = java.util.concurrent.locks.ReentrantLock(true)
        val decided = java.util.concurrent.atomic.AtomicBoolean(false)
        val ran = AtomicInteger()
        val queued = Thread {
            AntiSanctionSession.ProbeQueue.run(lock, { decided.get() }, { decided.set(true) }) { ran.incrementAndGet(); false to "dead" }
        }
        AntiSanctionSession.ProbeQueue.run(lock, { decided.get() }, { decided.set(true) }) {
            queued.start()
            Thread.sleep(200) // the queued probe now waits on the lock
            true to "2 s"
        }
        queued.join(2_000)
        assertTrue(decided.get())
        assertEquals(0, ran.get())
    }

    @Test fun lastGoodFallsBackToTheNewestRecordOfAnyNetwork() {
        val now = 10_000_000L
        val old = AntiSanctionStore.LastGood("a", AntiSanctionRace.Path.CHAIN, now - 5_000).encode()
        val new = AntiSanctionStore.LastGood("b", AntiSanctionRace.Path.DIRECT, now - 1_000).encode()
        assertEquals("b", AntiSanctionStore.LastGood.newest(listOf(old, null, "junk", new), now)?.nodeId)
        assertNull(AntiSanctionStore.LastGood.newest(emptyList(), now))
    }

    @Test fun stopLabelNamesTheModeAndTheLanesUnderWay() {
        val connecting = AntiSanctionChain.Status(AntiSanctionChain.Phase.CONNECTING)
        assertEquals("antisanction (Fast anti-sanction, finding a path: FreeSocks direct, MASQUE → FreeSocks under way)",
            AntiSanctionChain.stopLabel(connecting, setOf(AntiSanctionRace.Path.CHAIN, AntiSanctionRace.Path.DIRECT)))
        assertEquals("antisanction (Fast anti-sanction, finding a path)", AntiSanctionChain.stopLabel(connecting, emptySet()))
        assertEquals("antisanction (Fast anti-sanction, connected via Psiphon over Lantern → FreeSocks)", AntiSanctionChain.stopLabel(
            AntiSanctionChain.Status(AntiSanctionChain.Phase.CONNECTED, path = AntiSanctionRace.Path.PSIPHON), emptySet()))
    }

    @Test fun lanesReportWhenTheyWorkAndStopCauseIsNamed() {
        val states = CopyOnWriteArrayList<String>()
        val lanes = object : AntiSanctionRace.Lanes {
            override fun startCarrier(path: AntiSanctionRace.Path, lane: FirstVerifiedRace.Lane, budgetMs: Long): AntiSanctionRace.Carrier? = null
            override fun probe(nodes: List<VlessProfile>, carrier: AntiSanctionRace.Carrier?, lane: FirstVerifiedRace.Lane): VlessProfile? = nodes.first()
            override fun laneState(path: AntiSanctionRace.Path, running: Boolean) { states += "${path.name}:$running" }
        }
        val outcome = AntiSanctionRace.run(nodes, fast.copy(psiphon = false), lanes)
        assertEquals(AntiSanctionRace.Path.DIRECT, outcome.winner?.path)
        assertTrue(states.containsAll(listOf("DIRECT:true", "DIRECT:false")))
        AntiSanctionChain.beginSession()
        assertEquals("another path won", AntiSanctionChain.abortCause())
        AntiSanctionChain.stopRequested = true
        assertEquals("Stop", AntiSanctionChain.abortCause())
        AntiSanctionChain.beginSession()
    }

    @Test fun aiCheckAsksBothAtOnceAndRetriesANoAnswer() {
        val calls = CopyOnWriteArrayList<String>()
        val started = System.currentTimeMillis()
        val check = AiTrace.checkConcurrently { host, retry ->
            calls += "$host:${retry ?: "first"}"
            Thread.sleep(600)
            if (host == "chatgpt.com" && retry == null) null else trace("US", ip = "23.191.200.205")
        }
        assertTrue(check.passed)
        assertEquals(AiTrace.Verdict.OK, check.chatgpt)
        assertEquals(AiTrace.Verdict.OK, check.claude)
        assertTrue(calls.containsAll(listOf("chatgpt.com:first", "chatgpt.com:${AiTrace.RETRY_TIMEOUT_MS}", "claude.ai:first")))
        assertEquals(3, calls.size)
        // Concurrent: two 600 ms rounds for ChatGPT, Claude alongside (sequential would be 1.8 s or more).
        assertTrue(System.currentTimeMillis() - started < 1_700)
    }

    @Test fun aiCheckStillRejectsIranAfterTheRetry() {
        val check = AiTrace.checkConcurrently { _, _ -> trace("IR", ip = "37.202.246.137") }
        assertFalse(check.passed)
        assertEquals(AiTrace.Verdict.IRAN, check.reason)
    }
}
