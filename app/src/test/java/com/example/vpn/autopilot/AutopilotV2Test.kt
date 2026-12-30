package com.example.vpn.autopilot

import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.autopilot.NetworkConditions.Tri
import com.example.vpn.netaware.NetworkAware
import com.example.vpn.netaware.NetworkProfileBook
import com.example.vpn.netaware.PathFamily
import com.example.vpn.netaware.PathScorer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Autopilot v2: path kinds, connect-time conditions, the per-network score, the ECH resolver swap and DoH wire format. */
@OptIn(ExperimentalCoroutinesApi::class)
class AutopilotV2Test {
    private val wifi = "wifi:aaaaaaaaaaaa"
    private val irancell = AutopilotFixtures.IRANCELL
    private val now = 10L * 24 * 60 * 60 * 1000

    @After fun reset() { EchDoh.clear() }

    private fun ech(id: String = "ech", transport: String = "xhttp", ech: String = "https://1.1.1.1/dns-query") = VlessProfile(
        id = id, name = "MAXIMUS CDN $id", address = "cdn.example.org", port = 443, uuid = "placeholder", transport = transport,
        security = "tls", sni = "cdn.example.org", host = "cdn.example.org", path = "/p", echConfigList = ech, createdAt = 0L)

    // ---- PathKind ---------------------------------------------------------------------------------------------------

    @Test fun kindsAreToldApartInTheRightOrder() {
        assertEquals(PathKind.ECH_CDN, PathKind.of(ech()))
        assertEquals(PathKind.ECH_CDN, PathKind.of(ech(transport = "ws")))
        assertEquals(PathKind.CDN_TLS, PathKind.of(ech(ech = "")))
        assertEquals(PathKind.TLS_DIRECT, PathKind.of(ech(transport = "tcp")))
        assertEquals(PathKind.REALITY, PathKind.of(AutopilotFixtures.reality("r")))
        assertEquals(PathKind.UDP, PathKind.of(AutopilotFixtures.hy2()))
        assertEquals(PathKind.PLAIN, PathKind.of(AutopilotFixtures.trojanPlain()))
        assertEquals(PathKind.RELAY_TUNNEL, PathKind.of(AutopilotFixtures.reality("t").copy(name = "Maximus Tunnel · Tehran → Miami")))
        assertEquals(PathKind.REVERSE_TUNNEL, PathKind.of(AutopilotFixtures.reality("t").copy(name = "Maximus Tunnel · Reverse · x")))
        assertEquals(PathKind.RELAY_TUNNEL, PathKind.of(AutopilotFixtures.reality("b").copy(name = "BackPack main · Tehran")))
        assertEquals(PathKind.ENGINE, PathKind.of(AutopilotFixtures.reality("e"), engineProfile = true))
        assertEquals(PathKind.DNS_TUNNEL, PathKind.of(AutopilotFixtures.reality("d"), dnsTunnel = true))
        assertEquals(PathKind.OTHER, PathKind.of(AutopilotFixtures.reality("j").copy(profileType = ProfileType.XRAY_JSON)))
        val split = ech(ech = "").copy(extraSettings = """{"xhttpExtra":{"downloadSettings":{"address":"d.example.org"}}}""")
        assertEquals(PathKind.XHTTP_SPLIT, PathKind.of(split))
        assertEquals(PathKind.UDP, PathKind.of(AutopilotFixtures.ws("k").copy(transport = "kcp")))
        assertEquals(PathKind.UDP, PathKind.of(AutopilotFixtures.ws("t").copy(protocolType = ProtocolType.TUIC)))
        assertEquals(PathKind.ECH_CDN, PathKind.byCode("ech-cdn"))
        assertNull(PathKind.byCode("nope"))
    }

    // ---- NetworkConditions ------------------------------------------------------------------------------------------

    private fun conditions(
        sni: Boolean? = null, udpBlocked: Boolean = false, udpOpen: Boolean = false, cf: Boolean? = null, dns: Boolean? = null,
        intlOk: Int? = 3, intlTried: Int? = 3, domestic: Boolean? = true, doh: Map<String, Long?> = emptyMap(),
        domMs: Long? = null, intlMs: Long? = null, mtu: Int? = null
    ) = NetworkConditions.from(
        NetworkConditions.Reading("cellular", udpBlocked, udpOpen, cf, sni, dns, intlOk, intlTried, domestic),
        NetworkConditions.LinkTiming(doh, domMs, intlMs, mtu), now)

    @Test fun notMeasuredAddsNothing() {
        val c = NetworkConditions.from(null, null, now)
        assertEquals(NetworkConditions.Severity.UNKNOWN, c.severity)
        PathKind.values().forEach { assertEquals(0.0, c.preference(it), 0.0) }
        assertEquals("network not measured", c.line())
    }

    @Test fun severityFromTheSignals() {
        assertEquals(NetworkConditions.Severity.OPEN, conditions(sni = false, cf = true, udpOpen = true).severity)
        assertEquals(NetworkConditions.Severity.FILTERED, conditions(sni = true).severity)
        assertEquals(NetworkConditions.Severity.HEAVY, conditions(sni = true, udpBlocked = true, dns = true).severity)
        assertEquals(NetworkConditions.Severity.HEAVY, conditions(sni = true, intlOk = 2).severity)
        val wl = conditions(intlOk = 0, intlTried = 3, domestic = true)
        assertTrue(wl.whitelist)
        assertEquals(NetworkConditions.Severity.WHITELIST, wl.severity)
        assertFalse("no domestic answer is not a whitelist", conditions(intlOk = 0, domestic = false).whitelist)
    }

    @Test fun throttlingNeedsBothSlowAndManyTimesTheDomesticRoundTrip() {
        assertEquals(true, conditions(domMs = 40, intlMs = 900).throttled)
        assertEquals(false, conditions(domMs = 40, intlMs = 200).throttled)
        assertEquals(false, conditions(domMs = 300, intlMs = 900).throttled)
        assertNull(conditions(domMs = null, intlMs = 900).throttled)
        // The fastest DoH answer stands in for the international round trip when the TCP references were not timed.
        assertEquals(800L, conditions(doh = mapOf("1.1.1.1" to 800L, "8.8.8.8" to null)).internationalRttMs)
    }

    @Test fun dohReachableIsFastestFirst() {
        val c = conditions(doh = mapOf("1.1.1.1" to null, "8.8.8.8" to 300L, "9.9.9.9" to 120L))
        assertEquals(listOf("9.9.9.9", "8.8.8.8"), c.dohReachable)
        assertEquals("9.9.9.9", c.preferredDoh)
        assertTrue(c.dohMeasured)
    }

    @Test fun preferenceFollowsTheMeasurement() {
        val sniCut = conditions(sni = true, cf = true, doh = mapOf("1.1.1.1" to 50L))
        assertTrue(sniCut.preference(PathKind.ECH_CDN) > sniCut.preference(PathKind.CDN_TLS))
        assertTrue(sniCut.preference(PathKind.ECH_CDN) > sniCut.preference(PathKind.TLS_DIRECT))
        assertTrue(sniCut.preference(PathKind.REALITY) > 0)
        val cfDown = conditions(cf = false)
        assertTrue(cfDown.preference(PathKind.ECH_CDN) < -20)
        assertTrue(cfDown.preference(PathKind.CDN_TLS) < -20)
        assertEquals(0.0, cfDown.preference(PathKind.REALITY), 0.0)
        assertTrue(conditions(udpBlocked = true).preference(PathKind.UDP) <= -40)
        val noDoh = conditions(cf = true, doh = mapOf("1.1.1.1" to null, "8.8.8.8" to null))
        assertTrue("ECH cannot fetch its key without DoH", noDoh.preference(PathKind.ECH_CDN) < conditions(cf = true).preference(PathKind.ECH_CDN))
        val wl = conditions(intlOk = 0)
        assertTrue(wl.preference(PathKind.RELAY_TUNNEL) > 20)
        assertTrue(wl.preference(PathKind.REALITY) <= -20)
        assertTrue(wl.preference(PathKind.ECH_CDN) <= -20)
    }

    @Test fun tunMtuHintOnlyForASmallLink() {
        assertNull(conditions(mtu = 1500).tunMtuHint)
        assertNull(conditions(mtu = null).tunMtuHint)
        assertEquals(1340, conditions(mtu = 1420).tunMtuHint)
        assertEquals(1280, conditions(mtu = 1300).tunMtuHint)
        assertTrue(conditions(mtu = 1420).line().contains("TUN 1340"))
    }

    // ---- AutopilotScore ---------------------------------------------------------------------------------------------

    private fun book(): Pair<NetworkProfileBook, AutopilotFixtures.MemoryStore> {
        val store = AutopilotFixtures.MemoryStore()
        return NetworkProfileBook(store.load, store.save) { now } to store
    }

    @Test fun kindPriorRewardsWhatWorkedAndPunishesDeathsTwice() {
        assertEquals(0.0, AutopilotScore.kindPrior(null, now), 0.0)
        val good = AutopilotScore.kindPrior(NetworkProfileBook.KindStats(successes = 6, lastAt = now), now)
        val bad = AutopilotScore.kindPrior(NetworkProfileBook.KindStats(failures = 3, lastAt = now), now)
        val dying = AutopilotScore.kindPrior(NetworkProfileBook.KindStats(deaths = 3, lastAt = now), now)
        assertTrue(good > 8)
        assertTrue(bad < 0)
        assertTrue(dying < bad)
        val old = AutopilotScore.kindPrior(NetworkProfileBook.KindStats(successes = 6, lastAt = now - AutopilotScore.KIND_HALF_LIFE_MS), now)
        assertEquals(good / 2, old, 0.01)
    }

    @Test fun failedUploadsSinkAConfig() {
        val failing = NetworkProfileBook.ConfigStats(successes = 3, uploadOk = 0, uploadFailed = 2, lastUploadAt = now)
        val passing = NetworkProfileBook.ConfigStats(successes = 3, uploadOk = 2, lastUploadAt = now)
        assertEquals(-AutopilotScore.UPLOAD_FAIL_PENALTY, AutopilotScore.uploadTerm(failing, now), 0.001)
        assertEquals(AutopilotScore.UPLOAD_OK_CREDIT, AutopilotScore.uploadTerm(passing, now), 0.001)
        assertEquals(0.0, AutopilotScore.uploadTerm(NetworkProfileBook.ConfigStats(), now), 0.0)
    }

    @Test fun explorationOnlyForAnUntriedKindThatTheConditionsDoNotRuleOut() {
        assertEquals(0.0, AutopilotScore.explore(kindTries = 0, allTries = 0), 0.0)
        assertEquals(0.0, AutopilotScore.explore(kindTries = 2, allTries = 10), 0.0)
        assertTrue(AutopilotScore.explore(kindTries = 0, allTries = 10) in 0.1..AutopilotScore.MAX_EXPLORE)
        val (b, _) = book()
        repeat(4) { b.recordConnectFailure(irancell, "r$it", PathFamily.Family.TCP, kind = PathKind.REALITY.code) }
        val p = b.profile(irancell)
        val open = AutopilotScore.parts(PathKind.ECH_CDN, null, p, conditions(cf = true), now)
        assertTrue(open.explore > 0)
        val cfDown = AutopilotScore.parts(PathKind.ECH_CDN, null, p, conditions(cf = false), now)
        assertEquals("never explore a kind the measurement speaks against", 0.0, cfDown.explore, 0.0)
    }

    @Test fun bonusIsClamped() {
        val (b, _) = book()
        repeat(10) { b.recordMidSessionDeath(irancell, "u$it", PathFamily.Family.UDP, 90_000L, kind = PathKind.UDP.code) }
        val total = AutopilotScore.bonus(PathKind.UDP, null, b.profile(irancell), conditions(udpBlocked = true, intlOk = 0), now)
        assertEquals(AutopilotScore.MIN_BONUS, total, 0.0)
    }

    @Test fun learnedRankingIsPerNetworkAndSurvivesARestart() {
        val (b, store) = book()
        // On Irancell every REALITY config died early and ECH over CDN held; on Wi-Fi the reverse.
        repeat(3) {
            b.recordMidSessionDeath(irancell, "r$it", PathFamily.Family.TCP, 60_000L, kind = PathKind.REALITY.code)
            b.recordSuccess(irancell, "e$it", PathFamily.Family.TCP, 2_000L, 200L, kind = PathKind.ECH_CDN.code)
            b.recordSuccess(wifi, "r$it", PathFamily.Family.TCP, 1_000L, 100L, kind = PathKind.REALITY.code)
            b.recordConnectFailure(wifi, "e$it", PathFamily.Family.TCP, kind = PathKind.ECH_CDN.code)
        }
        b.recordUpload(irancell, "e0", ok = true)
        // A fresh book reading the same store: what was learned is still there.
        val reloaded = NetworkProfileBook(store.load, store.save) { now }
        val ir = reloaded.profile(irancell)
        val wf = reloaded.profile(wifi)
        assertEquals(3, ir.kinds[PathKind.REALITY.code]?.deaths)
        assertEquals(3, ir.kinds[PathKind.ECH_CDN.code]?.successes)
        assertEquals(1, ir.configs["e0"]?.uploadOk)
        // New configs never seen anywhere: each inherits its kind's record on each network.
        val newReality = AutopilotFixtures.reality("new-r")
        val newEch = ech("new-e")
        val pool = listOf(newReality, newEch)
        fun order(p: NetworkProfileBook.Profile) = NetworkAware.firstWave(pool, p, now, family = { PathFamily.Family.TCP }, label = { it.id },
            bonus = { AutopilotScore.bonus(PathKind.of(it), p.configs[it.effectiveFingerprint], p, null, now) }).racers.map { it.id }
        assertEquals(listOf("new-e", "new-r"), order(ir))
        assertEquals(listOf("new-r", "new-e"), order(wf))
        // Without the Autopilot (bonus 0) the caller's order holds.
        assertEquals(listOf("new-r", "new-e"), NetworkAware.firstWave(pool, ir, now, family = { PathFamily.Family.TCP }, label = { it.id })
            .racers.map { it.id })
    }

    @Test fun lastGoodStillLeadsWhateverTheBonus() {
        val (b, _) = book()
        b.recordSuccess(irancell, "last", PathFamily.Family.TCP, 1_000L, 100L)
        val last = PathScorer.Candidate("last", "last", PathFamily.Family.TCP, "last")
        val other = PathScorer.Candidate("other", "other", PathFamily.Family.TCP, "other")
        val r = PathScorer.rank(listOf(other, last), b.profile(irancell), now) { if (it.item == "other") AutopilotScore.MAX_BONUS else AutopilotScore.MIN_BONUS }
        assertEquals("last", r.eligible.first().candidate.item)
    }

    @Test fun reorderMovesOnlyOnAStrongSignalAndIsStable() {
        val items = listOf("a", "b", "c", "d")
        val bonus = mapOf("a" to 0.0, "b" to 3.0, "c" to 25.0, "d" to -15.0)
        assertEquals(listOf("c", "a", "b", "d"), AutopilotScore.reorder(items, { bonus.getValue(it) }))
        assertEquals(items, AutopilotScore.reorder(items, { 0.0 }))
    }

    @Test fun oldBookWithoutKindsStillLoads() {
        val store = AutopilotFixtures.MemoryStore()
        store.text = """{"v":1,"n":{"cell:43235":{"u":"UNKNOWN","ua":0,"d":"UNKNOWN","da":0,"h":false,"ha":0,"g":"x","ga":5,"l":-1,
            "f":[],"t":5,"dl":[],"c":{"x":{"s":2,"cf":0,"md":0,"ls":5,"lf":0,"ld":0,"ttt":-1,"lat":-1,"kb":-1,"sd":-1,"fa":"TCP"}}}}}"""
        val p = NetworkProfileBook(store.load, store.save) { now }.profile(irancell)
        assertEquals(2, p.configs["x"]?.successes)
        assertEquals(0, p.configs["x"]?.uploadFailed)
        assertTrue(p.kinds.isEmpty())
    }

    // ---- EchDoh -----------------------------------------------------------------------------------------------------

    @Test fun echResolverIsSwappedOnlyWhenItDidNotAnswer() {
        val tried = DohWire.RESOLVERS.toSet()
        val ok = listOf("8.8.8.8", "9.9.9.9")
        assertEquals("https://8.8.8.8/dns-query", EchDoh.rewrite("https://1.1.1.1/dns-query", ok, tried))
        assertEquals("cloudflare-ech.com+https://8.8.8.8/dns-query", EchDoh.rewrite("cloudflare-ech.com+https://1.1.1.1/dns-query", ok, tried))
        assertEquals("https://8.8.8.8:443/dns-query", EchDoh.rewrite("https://1.1.1.1:443/dns-query", ok, tried))
        // Answered, not measured, by name, base64, UDP, or nothing answered: as written.
        assertEquals("https://8.8.8.8/dns-query", EchDoh.rewrite("https://8.8.8.8/dns-query", ok, tried))
        assertEquals("https://94.140.14.14/dns-query", EchDoh.rewrite("https://94.140.14.14/dns-query", ok, tried))
        assertEquals("https://dns.google/dns-query", EchDoh.rewrite("https://dns.google/dns-query", ok, tried))
        assertEquals("AEX+/gBBAAAgACB", EchDoh.rewrite("AEX+/gBBAAAgACB", ok, tried))
        assertEquals("udp://1.1.1.1", EchDoh.rewrite("udp://1.1.1.1", ok, tried))
        assertEquals("https://1.1.1.1/dns-query", EchDoh.rewrite("https://1.1.1.1/dns-query", emptyList(), tried))
    }

    @Test fun echResolverMeasurementExpires() {
        val c = conditions(doh = mapOf("1.1.1.1" to null, "8.8.8.8" to 90L))
        EchDoh.record(irancell, c)
        assertEquals("https://8.8.8.8/dns-query", EchDoh.effective("https://1.1.1.1/dns-query", now + 1_000))
        assertEquals("https://1.1.1.1/dns-query", EchDoh.effective("https://1.1.1.1/dns-query", now + EchDoh.FRESH_MS))
        EchDoh.record(irancell, conditions())   // DoH not measured: the previous measurement is dropped
        assertNull(EchDoh.current)
    }

    // ---- DohWire ----------------------------------------------------------------------------------------------------

    @Test fun rfc8484Question() {
        val q = java.util.Base64.getUrlDecoder().decode(DohWire.wireQuery("example.com"))
        val expected = byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 7) + "example".toByteArray() + byteArrayOf(3) +
            "com".toByteArray() + byteArrayOf(0, 0, 1, 0, 1)
        assertTrue(q.contentEquals(expected))
        assertFalse(DohWire.wireQuery("example.com").contains('='))
        assertEquals("https://9.9.9.9/dns-query", DohWire.dohUrl("9.9.9.9"))
    }

    @Test fun dnsAnswerCheck() {
        val header = { flags2: Int, flags3: Int -> byteArrayOf(0, 0, flags2.toByte(), flags3.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) }
        assertTrue(DohWire.isDnsAnswer(header(0x81, 0x80)))
        assertTrue("NXDOMAIN is still an answer", DohWire.isDnsAnswer(header(0x81, 0x83)))
        assertFalse("a query echoed back", DohWire.isDnsAnswer(header(0x01, 0x00)))
        assertFalse("SERVFAIL", DohWire.isDnsAnswer(header(0x81, 0x82)))
        assertFalse(DohWire.isDnsAnswer(ByteArray(5)))
    }

    // ---- AutopilotLoop: warm standby on every network ----------------------------------------------------------------

    private fun standbyChecks(keepWarm: Boolean): Pair<Int, WarmStandby<VlessProfile>> = run {
        var checks = 0
        var standby: WarmStandby<VlessProfile>? = null
        runTest {
            val clock = { testScheduler.currentTime }
            val s = WarmStandby<VlessProfile>(clock)
            standby = s
            val running = AutopilotFixtures.reality("r1")
            val loop = AutopilotLoop<VlessProfile>(wifi, hard = false, clock = clock, burned = BurnedRoutes(clock), standby = s,
                routeId = { it.id }, signature = DiversityGuard::signatureOf, label = { it.id },
                planFor = { RotationPolicy.Plan(null, null, RotationPolicy.Basis.OFF) }, keepWarm = keepWarm)
            loop.run(AutopilotLoop.Hooks(
                running = { running }, rxBytes = { 0L }, totalBytes = { 0L },
                candidates = { AutopilotFixtures.pool }, resolve = { it },
                verify = { paths -> checks++; paths.map { 120L } },
                switchTo = { _, _, _, _ -> AutopilotLoop.SwitchResult.FAILED },
                stop = { testScheduler.currentTime > 3 * 60_000L }))
        }
        checks to standby!!
    }

    @Test fun standbyKeptWarmOnAnOrdinaryNetworkOnlyWithAutopilot() {
        val (off, _) = standbyChecks(keepWarm = false)
        assertEquals("before v2: no standby upkeep on a network that is not hard", 0, off)
        val (on, standby) = standbyChecks(keepWarm = true)
        assertTrue("one light check about every minute: $on", on in 3..4)
        assertTrue(standby.peek() != null)
    }
}
