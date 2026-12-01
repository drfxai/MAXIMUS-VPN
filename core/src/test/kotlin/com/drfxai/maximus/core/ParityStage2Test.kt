package com.drfxai.maximus.core

import com.drfxai.maximus.core.bench.Benchmark
import com.drfxai.maximus.core.failure.Failure
import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.ipc.Attempt
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.IpcCodec
import com.drfxai.maximus.core.ipc.PlanStep
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.quality.QualitySample
import com.drfxai.maximus.core.smart.SmartSearch
import com.drfxai.maximus.core.update.UpdateCheck
import com.example.update.UpdateProgressModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Android parity stage 2: the Smart Connect sheet rows, Benchmark / Top 10, the update pop-up rule and the shared update model. */
class ParityStage2Test {
    private val plan = listOf(PlanStep("lantern", "Lantern / Radiance"), PlanStep("psiphon-lantern", "Psiphon over Lantern"), PlanStep("psiphon", "Psiphon"))

    @Test fun searchingShowsTriesThenTheRunningStageThenWaitingOnes() {
        val s = HelperStatus(TunnelState.CONNECTING, current = "psiphon-lantern", currentLabel = "Psiphon over Lantern", smart = true, plan = plan,
            attempts = listOf(Attempt("lantern", "Lantern / Radiance", false, 58, Failure(FailureCode.LANTERN_NO_ROUTE))))
        assertEquals(SmartSearch.Mode.SEARCHING, SmartSearch.mode(s))
        val rows = SmartSearch.rows(s)
        assertEquals(listOf("1", "2", "3"), rows.map { it.label })
        assertEquals(listOf(SmartSearch.Badge.FAILED, SmartSearch.Badge.TESTING, SmartSearch.Badge.WAITING), rows.map { it.badge })
        assertEquals("LANTERN_NO_ROUTE", rows[0].failureCode); assertEquals(58L, rows[0].seconds)
        assertTrue(rows[1].current); assertEquals(90, rows[1].budgetSeconds)
        assertEquals(SmartSearch.Totals(tested = 2, verified = 0, failed = 1), SmartSearch.totals(s))
        assertEquals(1.5f / 3, SmartSearch.position(s))
    }

    @Test fun connectedMarksTheFoundStageAndTheRestNotReached() {
        val s = HelperStatus(TunnelState.CONNECTED, current = "psiphon-lantern", smart = true, plan = plan, message = "verified", attempts = listOf(
            Attempt("lantern", "Lantern / Radiance", false, 58), Attempt("psiphon-lantern", "Psiphon over Lantern", true, 21)))
        assertEquals(SmartSearch.Mode.CONNECTED, SmartSearch.mode(s))
        assertEquals(listOf(SmartSearch.Badge.FAILED, SmartSearch.Badge.VERIFIED, SmartSearch.Badge.NOT_REACHED), SmartSearch.rows(s).map { it.badge })
        assertEquals("psiphon-lantern", SmartSearch.found(s)?.candidate)
    }

    @Test fun aFallbackTheHelperAddedShowsWhereItRan() {
        // Psiphon failed, then the helper ran Psiphon over Lantern (not in the plan's place).
        val s = HelperStatus(TunnelState.CONNECTING, current = "psiphon-lantern", smart = true, plan = listOf(PlanStep("psiphon", "Psiphon"), PlanStep("node:n1", "Example")),
            attempts = listOf(Attempt("psiphon", "Psiphon", false, 95)))
        assertEquals(listOf("psiphon", "psiphon-lantern", "node:n1"), SmartSearch.rows(s).map { it.candidate })
        assertEquals(25, SmartSearch.rows(s)[2].budgetSeconds)
    }

    @Test fun manualPicksAndIdleHaveNoSheet() {
        assertNull(SmartSearch.mode(HelperStatus(TunnelState.CONNECTING, current = "psiphon", plan = plan, smart = false)))
        assertNull(SmartSearch.mode(HelperStatus(TunnelState.IDLE, smart = true, plan = plan)))
        assertNull(SmartSearch.mode(null))
    }

    @Test fun olderHelperStatusWithoutPlanStillDecodes() {
        val old = """{"state":"CONNECTING","current":"lantern","attempts":[]}"""
        val s = IpcCodec.json.decodeFromString(HelperStatus.serializer(), old)
        assertFalse(s.smart); assertTrue(s.plan.isEmpty())
        val round = IpcCodec.json.decodeFromString(HelperStatus.serializer(), IpcCodec.json.encodeToString(HelperStatus.serializer(), HelperStatus(smart = true, plan = plan)))
        assertEquals(plan, round.plan)
    }

    private fun sample(lat: Long, load: Long = 700, bps: Long? = 1_500_000, ok: Boolean = true) = QualitySample(ok, load, bps, lat)

    @Test fun benchmarkAggregatesRealSamplesOnly() {
        val r = Benchmark.Result("n1", Benchmark.Mode.DEEP, 10, listOf(sample(100), sample(140), sample(120)))
        assertEquals(120L, r.latencyMs); assertEquals(30L, r.jitterMs) // |100-140| = 40, |140-120| = 20 -> 30
        assertEquals(3, r.passed); assertTrue(r.ok); assertEquals(1.0, r.successRate)
        assertEquals(87, r.stability) // 100 * (1 - 0.5 * 30/120)
        val quick = Benchmark.Result("n2", Benchmark.Mode.QUICK, 10, listOf(sample(90, bps = null)))
        assertNull(quick.bytesPerSecond); assertNull(quick.jitterMs); assertNull(quick.stability)
        val failed = Benchmark.Result("n3", Benchmark.Mode.BALANCED, 10, listOf(QualitySample(false, failedProbe = "www.youtube.com")))
        assertFalse(failed.ok); assertEquals(0, failed.score); assertNull(failed.latencyMs)
    }

    @Test fun top10RanksEachCategoryAndSkipsFailedAndUnmeasured() {
        val fast = Benchmark.Result("fast", Benchmark.Mode.BALANCED, 1, listOf(sample(300, bps = 3_000_000)))
        val lowPing = Benchmark.Result("ping", Benchmark.Mode.QUICK, 1, listOf(sample(40, bps = null)))
        val stable = Benchmark.Result("stable", Benchmark.Mode.DEEP, 1, listOf(sample(100), sample(102), sample(101)))
        val failed = Benchmark.Result("bad", Benchmark.Mode.BALANCED, 1, listOf(QualitySample(false)))
        val all = listOf(fast, lowPing, stable, failed)
        assertEquals(listOf("fast", "stable"), Benchmark.top(all, Benchmark.Category.FASTEST).map { it.nodeId })
        assertEquals("ping", Benchmark.top(all, Benchmark.Category.LOWEST_PING).first().nodeId)
        assertEquals(listOf("stable"), Benchmark.top(all, Benchmark.Category.MOST_STABLE).map { it.nodeId })
        assertFalse(Benchmark.top(all, Benchmark.Category.OVERALL).any { it.nodeId == "bad" })
        // The newest result per config counts.
        val newer = fast.copy(testedAtMs = 5, samples = listOf(QualitySample(false)))
        assertFalse(Benchmark.top(all + newer, Benchmark.Category.OVERALL).any { it.nodeId == "fast" })
    }

    @Test fun benchmarkStorageRoundTripsAndPrunes() {
        val a = Benchmark.Result("a", Benchmark.Mode.QUICK, 1, listOf(sample(50)))
        val b = Benchmark.Result("b", Benchmark.Mode.DEEP, 2, listOf(sample(60), sample(70)))
        assertEquals(listOf(a, b), Benchmark.decode(Benchmark.encode(listOf(a, b))))
        assertEquals(emptyList(), Benchmark.decode("not json"))
        assertEquals(setOf("a"), Benchmark.prune(listOf(a, b), setOf("a")).keys)
        assertEquals("12 MB", Benchmark.data(12_000_000)); assertEquals("1.5 MB/s", Benchmark.speed(1_500_000)); assertEquals("640 KB/s", Benchmark.speed(640_000))
        assertEquals(3 * 2_060_000L, Benchmark.Mode.DEEP.bytesPerConfig)
    }

    @Test fun laterHidesThatVersionForADay() {
        val now = 1_000_000L
        assertTrue(UpdateCheck.shouldPopup("1.0.2", "", 0, now))
        assertFalse(UpdateCheck.shouldPopup("1.0.2", "1.0.2", now + 10, now))
        assertTrue(UpdateCheck.shouldPopup("1.0.2", "1.0.2", now - 1, now))
        // A newer version than the snoozed one is offered at once.
        assertTrue(UpdateCheck.shouldPopup("1.0.3", "1.0.2", now + 10, now))
        assertEquals(24L * 3600 * 1000, UpdateCheck.SNOOZE_MS)
    }

    @Test fun sharedUpdateModelReadsTheDesktopDownloadStatus() {
        val size = 120_000_000L
        assertEquals(UpdateProgressModel.Phase.IDLE, UpdateProgressModel.state(false, false, null, null, 0, size).phase)
        assertEquals(UpdateProgressModel.Phase.CONNECTING, UpdateProgressModel.state(true, false, null, null, 0, size).phase)
        val mid = UpdateProgressModel.state(true, false, null, "Received 58593 / 117187 KiB", 50, size)
        assertEquals(UpdateProgressModel.Phase.DOWNLOADING, mid.phase); assertEquals(58593L * 1024, mid.receivedBytes)
        assertEquals(UpdateProgressModel.Step.VERIFY, UpdateProgressModel.state(true, false, null, "Checking SHA-256", 100, size).activeStep)
        val ready = UpdateProgressModel.state(false, true, null, null, 100, size)
        assertEquals(UpdateProgressModel.Phase.READY, ready.phase); assertTrue(ready.isDone(UpdateProgressModel.Step.VERIFY))
        assertEquals(UpdateProgressModel.Phase.FAILED, UpdateProgressModel.state(false, false, "update rejected", null, 40, size).phase)
    }
}
