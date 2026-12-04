package com.example.vpn.smartfix

import com.example.data.model.VlessProfile
import com.example.mihomo.MihomoParser
import com.example.vpn.lab.LabPreemption
import com.example.vpn.sidecar.MihomoYaml
import com.example.vpn.smart.FailoverManager
import com.example.vpn.smart.QualityMonitor
import com.example.vpn.stealth.ConnectionKind
import com.example.vpn.stealth.StealthPathFinder
import com.example.vpn.stealth.StealthVariants
import com.example.xray.RealDelayProbe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** Fixes from the Build 190 diagnostic log: LAB vs recovery, per-network winners, Mihomo YAML, watchdog label, quality hysteresis. */
class SmartManagerBuild190FixesTest {

    // --- 1. A LAB analysis never blocks recovery ---

    @Test fun freeCoreIsTakenAtOnce() = runTest {
        val lock = Mutex()
        var stopped = false
        assertEquals(LabPreemption.Result.FREE, LabPreemption.acquire(lock, { stopped = true }))
        assertTrue(lock.isLocked)
        assertFalse("nothing to stop", stopped)
    }

    @Test fun aRunningAnalysisIsStoppedAndRecoveryGetsTheCore() = runTest {
        val lock = Mutex()
        val analysisHolds = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val analysis = launch { lock.lock(); analysisHolds.complete(Unit); try { release.await() } finally { lock.unlock() } }
        analysisHolds.await()
        val result = LabPreemption.acquire(lock, { release.complete(Unit) }, timeoutMs = 5_000)
        assertEquals(LabPreemption.Result.PREEMPTED, result)
        assertTrue(lock.isLocked)
        lock.unlock()
        analysis.join()
    }

    @Test fun anAnalysisThatDoesNotStopTimesOutWithAReason() = runTest {
        val lock = Mutex()
        lock.lock()
        assertEquals(LabPreemption.Result.TIMED_OUT, LabPreemption.acquire(lock, { }, timeoutMs = 100))
        assertFalse(LabPreemption.TIMED_OUT_WHY.contains("is running an analysis"))
    }

    // --- 2. The winning variant is remembered per network for the kind of connection ---

    private val reality = VlessProfile(
        id = "r1", name = "REALITY one", address = "203.0.113.20", port = 443,
        uuid = "11111111-2222-3333-4444-555555555555", transport = "tcp", security = "reality",
        sni = "www.example.com", publicKey = "pbk", shortId = "ab", flow = "xtls-rprx-vision", fingerprint = "chrome"
    )

    @Test fun anotherProfileOfTheSameKindStartsWithTheNetworksWinner() {
        val variants = StealthVariants.of(reality)
        val frag = variants.first { it.key == StealthVariants.FRAGMENT }
        val memory = HashMap<String, String>()
        StealthPathFinder.rememberKind(memory, reality, frag.key)
        assertEquals(frag.key, memory[StealthPathFinder.kindKey(ConnectionKind.of(reality))])

        val other = reality.copy(id = "r2", address = "203.0.113.21")
        val first = StealthPathFinder({ l, _ -> l.map { RealDelayProbe.Outcome.Failed("x") } }, log = {}, memory = memory).firstPath(other, other)
        assertEquals(frag.key, first.variantKey)

        // Its own memory wins over the kind's.
        val own = variants.first { it.key == StealthVariants.DOUBLE_FRAGMENT }
        memory[other.id] = own.key
        assertEquals(own.key, StealthPathFinder(memory = memory, log = {}).firstPath(other, other).variantKey)

        // Another kind of connection does not inherit it.
        val tls = reality.copy(id = "t1", security = "tls", flow = "", publicKey = "", shortId = "")
        assertEquals("as saved", StealthPathFinder(memory = memory, log = {}).firstPath(tls, tls).label)
    }

    private fun shape(p: VlessProfile) = p.copy(id = "", name = "", address = "")

    @Test fun aWinningAlternateIsRememberedAndTriedFirstNextTime() {
        val memory = HashMap<String, String>()
        // Simulated network: only the split handshake gets through.
        val target = shape(StealthVariants.of(reality).first { it.key == StealthVariants.FRAGMENT }.profile)
        val probe: (List<VlessProfile>, Int) -> List<RealDelayProbe.Outcome> = { list, _ ->
            list.map { p -> if (shape(p) == target) RealDelayProbe.Outcome.Delay(120) else RealDelayProbe.Outcome.Failed("reset") }
        }
        val win = StealthPathFinder(probe, log = {}, memory = memory).choose(reality, { it }, emptyList())
        assertEquals(StealthVariants.FRAGMENT, win.variantKey)
        assertEquals(StealthVariants.FRAGMENT, memory[StealthPathFinder.kindKey("REALITY")])
        var calls = 0
        val other = reality.copy(id = "r3", address = "203.0.113.22")
        val again = StealthPathFinder({ l, t -> calls++; probe(l, t) }, log = {}, memory = memory).choose(other, { it }, emptyList())
        assertEquals(StealthVariants.FRAGMENT, again.variantKey)
        assertEquals("one request on the next connect", 1, calls)
    }

    @Test fun theKindWinnerIsForgottenWhenTheSavedFormWorksAgain() {
        val memory = HashMap<String, String>()
        memory[StealthPathFinder.kindKey("REALITY")] = StealthVariants.FRAGMENT
        // Now only the profile as saved works.
        val probe: (List<VlessProfile>, Int) -> List<RealDelayProbe.Outcome> = { list, _ ->
            list.map { p -> if (shape(p) == shape(reality)) RealDelayProbe.Outcome.Delay(90)
                else RealDelayProbe.Outcome.Failed("reset") }
        }
        val win = StealthPathFinder(probe, log = {}, memory = memory).choose(reality, { it }, emptyList())
        assertNull(win.variantKey)
        assertNull(memory[StealthPathFinder.kindKey("REALITY")])
    }

    // --- 3. Mihomo configuration is YAML Mihomo accepts ---

    private fun yaml() = Yaml(SafeConstructor(LoaderOptions()))

    @Test fun mihomoYamlUsesOnlyPortableEscapesAndRoundTrips() {
        val names = listOf("🇩🇪 Germany ⚡ Fast", "back\\slash \"quoted\"", "path/with/slashes", "tab\there", "line\nbreak",
            "regex ^(?i)(hk|sg)\\d+$", "ctrl\u0001char", "bom\uFEFF", "lone\uD800surrogate")
        for (name in names) {
            val proxy = JSONObject().put("name", name).put("type", "vless").put("server", "203.0.113.9").put("port", 443)
                .put("ws-opts", JSONObject().put("path", "/ws?ed=2048").put("headers", JSONObject().put("Host", "cdn.example.com")))
                .put("alpn", JSONArray().put("h2").put("http/1.1"))
                .put("skip-cert-verify", false)
            val root = JSONObject().put("proxies", JSONArray().put(proxy)).put("rules", JSONArray().put("MATCH,node"))
                .put("dns", JSONObject().put("nameserver", JSONArray().put("https://1.1.1.1/dns-query")))
            val text = MihomoYaml.encode(root)
            assertFalse("no JSON-only \\/ escape: $text", text.contains("\\/"))
            Regex("\\\\(.)").findAll(text).forEach { m ->
                assertTrue("escape \\${m.groupValues[1]} must be portable in $text", m.groupValues[1] in setOf("\\", "\"", "n", "r", "t", "u"))
            }
            @Suppress("UNCHECKED_CAST")
            val parsed = yaml().load<Any>(text) as Map<String, Any?>
            val p = (parsed["proxies"] as List<Map<String, Any?>>)[0]
            val expected = name.replace('\uD800', '\uFFFD')
            assertEquals(expected, p["name"])
            assertEquals(443, p["port"])
            assertEquals(false, p["skip-cert-verify"])
            assertEquals("/ws?ed=2048", (p["ws-opts"] as Map<*, *>)["path"])
            assertEquals(listOf("h2", "http/1.1"), p["alpn"])
            assertEquals(listOf("https://1.1.1.1/dns-query"), (parsed["dns"] as Map<*, *>)["nameserver"])
        }
    }

    @Test fun mihomoYamlWritesNumbersBooleansAndNullsAsScalars() {
        val text = MihomoYaml.encode(JSONObject().put("a", 1).put("b", 2.5).put("c", true).put("d", JSONObject.NULL).put("e", 3.0))
        @Suppress("UNCHECKED_CAST")
        val m = yaml().load<Any>(text) as Map<String, Any?>
        assertEquals(1, m["a"]); assertEquals(2.5, m["b"]); assertEquals(true, m["c"]); assertNull(m["d"]); assertEquals(3, m["e"])
    }

    @Test fun exportedMihomoYamlQuotesSpecialNames() {
        val p = VlessProfile(id = "m1", name = "🔥 a\\b \"c\"\tTab", address = "203.0.113.5", port = 443,
            uuid = "11111111-2222-3333-4444-555555555555", transport = "ws", security = "tls", sni = "cdn.example.com")
        val text = MihomoParser.buildMihomoYaml(p)
        @Suppress("UNCHECKED_CAST")
        val parsed = yaml().load<Any>(text) as Map<String, Any?>
        val proxies = parsed["proxies"] as List<Map<String, Any?>>
        assertEquals(p.name, proxies[0]["name"])
    }

    // --- 4. The watchdog names the session's config ---

    @Test fun watchdogLabelNamesTheConfigInUse() {
        val owner = reality.copy(name = "Home pick")
        assertEquals("Home pick", FailoverManager.watchdogLabel(owner, owner))
        assertEquals("Home pick (running Sibling)", FailoverManager.watchdogLabel(owner, owner.copy(id = "s", name = "Sibling")))
        assertEquals("Sibling", FailoverManager.watchdogLabel(null, owner.copy(name = "Sibling")))
    }

    // --- 5. Quality floor switching does not flap ---

    private val floor = QualityMonitor.MIN_BYTES_PER_SECOND
    private fun q(readings: List<Long?>, actions: Int = 0, since: Long? = null) =
        QualityMonitor.Input(smart = true, exitLocked = false, lantern = false, readings = readings, lanternRotated = false,
            actionsSoFar = actions, msSinceLastAction = since)

    @Test fun firstQualityMoveIsUnchanged() {
        assertEquals(QualityMonitor.Action.NEXT_CANDIDATE, QualityMonitor.decide(q(listOf(floor / 2, floor / 2))))
    }

    @Test fun aSecondMoveWaitsAndNeedsToBeClearlyBelowTheFloor() {
        val soon = QualityMonitor.MIN_MS_BETWEEN_ACTIONS / 2
        val later = QualityMonitor.MIN_MS_BETWEEN_ACTIONS + 1
        // Too soon: one more reading, never a move.
        assertEquals(QualityMonitor.Action.RECHECK, QualityMonitor.decide(q(listOf(floor / 4, floor / 4), 1, soon)))
        assertEquals(QualityMonitor.Action.STAY, QualityMonitor.decide(q(listOf(floor / 4, floor / 4, floor / 4), 1, soon)))
        // Just under the floor: stays (dead band).
        val nearFloor = (floor * 0.9).toLong()
        assertEquals(QualityMonitor.Action.STAY, QualityMonitor.decide(q(listOf(nearFloor, nearFloor), 1, later)))
        // Clearly below: moves.
        assertEquals(QualityMonitor.Action.NEXT_CANDIDATE, QualityMonitor.decide(q(listOf(floor / 4, floor / 4), 1, later)))
        // Never past the cap.
        assertEquals(QualityMonitor.Action.STAY, QualityMonitor.decide(q(listOf(1, 1), QualityMonitor.MAX_ACTIONS, later)))
    }

    @Test fun manualPicksStillNeverMove() {
        val manual = q(listOf(1L, 1L)).copy(smart = false)
        assertEquals(QualityMonitor.Action.STAY, QualityMonitor.decide(manual))
    }
}
