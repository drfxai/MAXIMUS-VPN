package com.example.vpn

import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.ui.home.HomeFailure
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import com.example.vpn.connections.CloudflareRelayRuntime
import com.example.vpn.connections.CloudflareSplit
import com.example.vpn.connections.CloudflareSplit.Mode
import com.example.vpn.connections.CloudflareSplit.Plan
import com.example.vpn.connections.CloudflareSplit.Second
import com.example.vpn.connections.ConnectionEngineRunner
import com.example.vpn.connections.PsiphonChainMemory
import com.example.vpn.sidecar.LanternRelayHop
import com.example.vpn.sidecar.ServerlessSidecar
import com.example.vpn.sidecar.SidecarProcess
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * V1.0.5: fixes from the V1.0.4 Build 184 on-device engine test (2026-11-29, Samsung Z Flip3, Irancell LTE).
 */
class V105EngineFixesTest {
    @After fun reset() {
        CloudflareSplit.stop()
        CloudflareRelayRuntime.resetSteps()
    }

    // ---- 1. Shir o Khorshid start-up panic ---------------------------------------------------------------------------

    /** What the Build 184 Shir o Khorshid program printed on every start (linked with Go 1.27.0), then exit 2. */
    private val goPanic = listOf(
        "panic: tls: ConnectionState is not equal to tls.ConnectionState: struct field count mismatch: 18 vs 17",
        "",
        "goroutine 1 [running]:",
        "github.com/Psiphon-Labs/psiphon-tls.init.0()",
        "\tgithub.com/Psiphon-Labs/psiphon-tls@v0.0.0-20260612202619-4944f00a8304/unsafe.go:44 +0xd4",
        "exit status 2"
    )

    @Test fun aGoPanicIsTheCrashLine() {
        assertEquals(goPanic[0], SidecarProcess.crashLine(goPanic[0]))
        assertEquals("fatal error: concurrent map writes", SidecarProcess.crashLine("  fatal error: concurrent map writes "))
        assertNotNull(SidecarProcess.crashLine("thread 'main' panicked at src/main.rs:10:5:"))
        // The dump that follows, and ordinary notices, are not.
        for (line in goPanic.drop(1)) assertNull(line, SidecarProcess.crashLine(line))
        assertNull(SidecarProcess.crashLine("{\"noticeType\":\"Info\",\"data\":{\"message\":\"panic: no\"}}"))
        assertNull(SidecarProcess.crashLine("connection failed: timeout"))
    }

    @Test fun theEngineSaidQuotesThePanicNotTheGoroutineDump() {
        val tail = goPanic.filter { it.isNotBlank() }.map { it.trim() }.takeLast(SidecarProcess.TAIL_LINES)
        assertEquals(goPanic[0], SidecarProcess.engineSaid(goPanic[0], tail))
        // Without a crash line (the panic scrolled out), the dump is skipped: nothing usable is left.
        assertNull(SidecarProcess.engineSaid(null, tail.drop(1)))
        // A quiet exit after a plain error line quotes that line.
        assertEquals("config: unknown field \"Foo\"", SidecarProcess.engineSaid(null, listOf("starting", "config: unknown field \"Foo\"")))
        // An engine that printed nothing says nothing.
        assertNull(SidecarProcess.engineSaid(null, emptyList()))
        assertNull(SidecarProcess.engineSaid("  ", listOf("exit status 2")))
        // Bounded.
        assertEquals(SidecarProcess.MAX_DETAIL, SidecarProcess.engineSaid("panic: " + "x".repeat(1_000), emptyList())!!.length)
    }

    @Test fun theExitReasonNamesTheCrashInsteadOfNoDiagnosticCategory() {
        val reason = SidecarProcess.exitedBeforeReady(2, SidecarProcess.CRASH_CATEGORY, stopping = false, engineSaid = goPanic[0])
        assertTrue(reason, reason.startsWith("Engine process exited before local readiness (exit 2, the engine crashed at start-up: runtime panic)"))
        assertTrue(reason, reason.contains("the engine said: \"panic: tls: ConnectionState is not equal"))
        assertFalse(reason, reason.contains("no diagnostic category"))
        // A quiet exit keeps the old wording.
        assertEquals("Engine process exited before local readiness (exit 2, no diagnostic category); inspect redacted engine logs.",
            SidecarProcess.exitedBeforeReady(2, null, stopping = false))
        // The app's own stop is still not a crash.
        assertEquals(SidecarProcess.STOPPED_BEFORE_READY, SidecarProcess.exitedBeforeReady(143, null, stopping = true, engineSaid = "x"))
    }

    private fun repoFile(path: String): File = listOf(File("../$path"), File(path)).first { it.isFile }

    @Test fun theBuildScriptPinsTheForksOwnGoToolchain() {
        val script = repoFile("scripts/engines/shirokhorshid.sh").readText()
        // The toolchain comes from the fork's go.mod and overrides setup-go's GOTOOLCHAIN=local, before the build.
        val read = script.indexOf("SOK_TOOLCHAIN=\"\$(sed -n 's/^toolchain")
        val export = script.indexOf("export GOTOOLCHAIN=\"\$SOK_TOOLCHAIN\"")
        val build = script.indexOf("go build -trimpath")
        assertTrue(read in 0 until export)
        assertTrue(export in 0 until build)
        assertTrue(script.contains("\"\$source_dir/go.mod\""))
        // The program is checked to be linked with exactly that toolchain.
        val check = script.indexOf("go version \"\$out\"")
        assertTrue(check > build)
        assertTrue(script.contains("\"\$built_with\" != \"\$SOK_TOOLCHAIN\""))
        // The sed expression in the script picks the toolchain line of a go.mod like the fork's.
        val goMod = "module github.com/Psiphon-Labs/psiphon-tunnel-core\n\ngo 1.26.0\n\ntoolchain go1.26.8\n"
        val toolchain = Regex("^toolchain (go1\\.[0-9][0-9]*\\.[0-9][0-9]*)[ \\t]*$", RegexOption.MULTILINE).find(goMod)?.groupValues?.get(1)
        assertEquals("go1.26.8", toolchain)
    }

    @Test fun theEngineWorkflowRunsTheHostProgramBuiltWithThePinnedToolchain() {
        val workflow = repoFile(".github/workflows/shirokhorshid-engine.yml").readText()
        assertTrue(workflow.contains("GOTOOLCHAIN=\"\$toolchain\" go build"))
        assertTrue(workflow.contains("\"\$RUNNER_TEMP/sok-host\" -version"))
        assertTrue(workflow.contains("go version \"\$RUNNER_TEMP/sok-native/libshirokhorshid.so\""))
        // The release builds the engines from source in every run (no cached engine artifact).
        val release = repoFile(".github/workflows/release.yml").readText()
        assertTrue(release.contains("bash scripts/build-engines.sh \"\${{ matrix.abi }}\""))
        assertFalse(release.contains("actions/cache"))
    }

    // ---- 2. Psiphon over Lantern offer after a failed direct Psiphon pick --------------------------------------------

    @Test fun theOneTapOfferShowsUnderTheHeaderOfAFailedPick() {
        val failed = ConnectionState(status = ConnectionStatus.FAILED, errorMessage = "The psiphon engine did not start: x",
            suggestedProfileId = ConfigFreeMethod.PSIPHON_RADIANCE.id, suggestedProfileName = "Psiphon over Lantern")
        assertEquals(ConfigFreeMethod.PSIPHON_RADIANCE.id to "Psiphon over Lantern", HomeFailure.offer(failed))
        assertNull(HomeFailure.offer(failed.copy(status = ConnectionStatus.CONNECTING)))
        assertNull(HomeFailure.offer(failed.copy(suggestedProfileName = null)))
        assertNull(HomeFailure.offer(failed.copy(suggestedProfileId = " ")))
        // The offer itself is only for the user's own direct pick, once.
        assertTrue(PsiphonChainMemory.suggestChain(direct = true, exact = true, chainAvailable = true, chainAlreadyTried = false))
        assertFalse(PsiphonChainMemory.suggestChain(direct = true, exact = false, chainAvailable = true, chainAlreadyTried = false))
        assertEquals(ConfigFreeMethod.PSIPHON_RADIANCE.id, PsiphonChainMemory.chainProfile().id)
    }

    // ---- 3. Serverless + Lantern: the verified carrier first, and time for the traffic check -------------------------

    @Test fun serverlessPlusLanternReadsTheCarrierVerifiedForServerlessDirect() {
        val direct = ServerlessSidecar.profile()
        val lantern = direct.copy(id = ConfigFreeMethod.SERVERLESS_LANTERN.id, extraSettings = JSONObject(direct.extraSettings)
            .put(ServerlessSidecar.KEY_LANTERN_FALLBACK, true).toString())
        val stripped = ConnectionEngineRunner.serverlessDirectScopeProfile(lantern)!!
        val dns = "1.1.1.1"
        assertEquals(ConnectionEngineRunner.methodScope("wifi:net", ServerlessSidecar.ID, direct, dns),
            ConnectionEngineRunner.methodScope("wifi:net", ServerlessSidecar.ID, stripped, dns))
        // Its own scope stays separate (what it verifies is recorded under its own options).
        assertFalse(ConnectionEngineRunner.methodScope("wifi:net", ServerlessSidecar.ID, direct, dns) ==
            ConnectionEngineRunner.methodScope("wifi:net", ServerlessSidecar.ID, lantern, dns))
        assertNull(ConnectionEngineRunner.serverlessDirectScopeProfile(direct))
        assertNull(ConnectionEngineRunner.serverlessDirectScopeProfile(PsiphonChainMemory.chainProfile()))
    }

    @Test fun aManualPickKeepsTheTrafficCheckAfterItsCarrierTest() {
        val since = 1_000_000L
        // Build 184: carrier test done at 45.6 s; the 45 s deadline no longer fires before the traffic check.
        val readyAt = since + 45_600L
        val budget = ConnectDeadline.effectiveBudget(ConnectDeadline.SERVERLESS_MS, since,
            ConnectDeadline.readyAfterCarrierTest(readyAt), manual = true)
        assertEquals(45_600L + ConnectDeadline.VERIFY_MARGIN_MS, budget)
        assertFalse(ConnectDeadline.expired(ConnectionStatus.VERIFYING, true, since, readyAt + 1_000L, budget))
        // A fast carrier test keeps the plain 45 s; Smart Connect keeps its own limit.
        assertEquals(ConnectDeadline.SERVERLESS_MS, ConnectDeadline.effectiveBudget(ConnectDeadline.SERVERLESS_MS, since,
            ConnectDeadline.readyAfterCarrierTest(since + 5_000L), manual = true))
        assertEquals(ConnectDeadline.SERVERLESS_MS, ConnectDeadline.effectiveBudget(ConnectDeadline.SERVERLESS_MS, since, readyAt, manual = false))
        // The later announcement of the same attempt wins.
        assertEquals(20L, ConnectDeadline.latestReadyBy(10L, 20L))
        assertEquals(20L, ConnectDeadline.latestReadyBy(20L, 10L))
        assertEquals(10L, ConnectDeadline.latestReadyBy(null, 10L))
        assertEquals(10L, ConnectDeadline.latestReadyBy(10L, null))
        assertNull(ConnectDeadline.latestReadyBy(null, null))
    }

    // ---- 4. Cloudflare relay + Lantern without direct Cloudflare TLS ------------------------------------------------

    private val splitPick = ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN.id
    private val relayPick = ConfigFreeMethod.CLOUDFLARE_RELAY.id

    @Test fun theSplitPickReachesTheRelayThroughLanternWhereCloudflareIsFiltered() {
        assertEquals(Plan(Mode.SPLIT, Second.LANTERN, relayOverLantern = true),
            CloudflareSplit.decide(splitPick, smart = false, lanternAvailable = true, ownServerVerified = false, cloudflareFiltered = true))
        // Not filtered: as before.
        assertEquals(Plan(Mode.SPLIT, Second.LANTERN),
            CloudflareSplit.decide(splitPick, smart = false, lanternAvailable = true, ownServerVerified = false, cloudflareFiltered = false))
        // Smart Connect and the plain relay pick never chain the relay itself.
        assertFalse(CloudflareSplit.decide(splitPick, smart = true, lanternAvailable = true, ownServerVerified = false,
            cloudflareFiltered = true).relayOverLantern)
        assertEquals(Plan(Mode.BLOCK), CloudflareSplit.decide(relayPick, smart = false, lanternAvailable = true,
            ownServerVerified = false, cloudflareFiltered = true))
        // No Lantern: unchanged.
        assertEquals(Plan(Mode.SPLIT, Second.OWN_SERVER), CloudflareSplit.decide(splitPick, smart = false,
            lanternAvailable = false, ownServerVerified = true, cloudflareFiltered = true))
        assertTrue(CloudflareSplit.routeLabel(Plan(Mode.SPLIT, Second.LANTERN, relayOverLantern = true))!!.contains("your relay"))
    }

    private fun relayConfig(): JSONObject = JSONObject().put("outbounds", JSONArray()
        .put(JSONObject().put("tag", "proxy").put("protocol", "vless").put("streamSettings", JSONObject()
            .put("security", "tls").put("finalmask", JSONObject().put("tcp", JSONArray()))))
        .put(JSONObject().put("tag", "direct").put("protocol", "freedom")))
        .put("routing", JSONObject().put("rules", JSONArray()
            .put(JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", "proxy"))))

    @Test fun theRelayOutboundDialsThroughTheLanternHop() {
        val root = CloudflareSplit.apply(relayConfig(), Plan(Mode.SPLIT, Second.LANTERN, relayOverLantern = true),
            CloudflareSplit.socksOutbound(40001, "u", "p"))
        val outbounds = root.getJSONArray("outbounds")
        val proxy = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }.first { it.getString("tag") == "proxy" }
        val stream = proxy.getJSONObject("streamSettings")
        assertEquals(CloudflareSplit.TAG, stream.getJSONObject("sockopt").getString("dialerProxy"))
        assertFalse(stream.has("finalmask"))
        assertEquals("tls", stream.getString("security"))
        // Without relayOverLantern the relay outbound is untouched.
        val plain = CloudflareSplit.apply(relayConfig(), Plan(Mode.SPLIT, Second.LANTERN), CloudflareSplit.socksOutbound(40001, "u", "p"))
        val plainStream = plain.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        assertFalse(plainStream.has("sockopt"))
        assertTrue(plainStream.has("finalmask"))
        // No usable hop: nothing is pointed at a blackhole.
        val none = CloudflareSplit.apply(relayConfig(), Plan(Mode.SPLIT, Second.LANTERN, relayOverLantern = true), null)
        assertFalse(none.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings").has("sockopt"))
    }

    @Test fun theConnectWaitsForTheHopAndReportsItsRealFailure() {
        CloudflareSplit.stop()
        CloudflareSplit.markForTest(null, LanternRelayHop.NOT_READY)
        assertEquals(CloudflareSplit.Wait.Failed(LanternRelayHop.NOT_READY),
            CloudflareSplit.awaitLantern(1_000L, cancelled = { false }, sleep = {}))
        // A failure of an earlier attempt's hop is not this one's.
        CloudflareSplit.stop()
        var now = 0L
        assertEquals(CloudflareSplit.Wait.TimedOut,
            CloudflareSplit.awaitLantern(1_000L, cancelled = { false }, sleep = { now += it }, clock = { now }))
        assertEquals(CloudflareSplit.Wait.Cancelled, CloudflareSplit.awaitLantern(1_000L, cancelled = { true }, sleep = {}))
        val message = CloudflareSplit.RelayHopUnavailable(LanternRelayHop.NOT_READY).message!!
        assertTrue(message, message.contains(LanternRelayHop.NOT_READY))
        assertTrue(message, HomeFailure.short(message)!!.contains("Lantern"))
        // A hop stopped with its connection does not claim Cloudflare was unreachable.
        assertFalse(CloudflareSplit.STOPPED_TEXT.contains(LanternRelayHop.CLOUDFLARE_UNREACHABLE))
        assertTrue(CloudflareSplit.lanternFailureText(LanternRelayHop.NOT_READY, relayOverLantern = true).contains("relay"))
    }

    @Test fun aPlainRelayTlsFailureSuggestsTheLanternPick() {
        val m = CloudflareRelayRuntime.failureMessage("TLS_HANDSHAKE_FAILED", 18)
        val first = HomeFailure.short(m)!!
        assertTrue(first, first.contains("Cloudflare relay + Lantern"))
        assertTrue(first, first.contains("Smart Connect"))
        assertTrue(first, first.contains("filtered"))
        assertFalse(first, first.endsWith("…"))
        // The Lantern pick itself, and other stages, keep the general text.
        assertFalse(CloudflareRelayRuntime.failureMessage("TLS_HANDSHAKE_FAILED", 18, lanternPick = true).contains("pick \"Cloudflare relay + Lantern\""))
        assertTrue(CloudflareRelayRuntime.failureMessage("TIMEOUT", 18).startsWith("Cloudflare relay carried no traffic here"))
        // A relay attempt that already failed on a network counts as Cloudflare TLS filtered there.
        CloudflareRelayRuntime.resetSteps()
        assertFalse(CloudflareRelayRuntime.failedHere("wifi:net"))
        CloudflareRelayRuntime.advance("wifi:net")
        assertTrue(CloudflareRelayRuntime.failedHere("wifi:net"))
        assertFalse(CloudflareRelayRuntime.failedHere(null))
    }

    // ---- 5. Direct-Cloudflare Aether picks under cf=0 ----------------------------------------------------------------

    @Test fun theCloudflareFilteredHintNamesAetherOverLantern() {
        assertTrue(ConnectionEngineRunner.CLOUDFLARE_FILTERED_HINT.contains("Aether over Lantern"))
        assertTrue(ConnectionEngineRunner.CLOUDFLARE_FILTERED_HINT.contains("Lantern or Serverless"))
    }
}
