package com.example.vpn.sidecar

import com.example.data.model.OperationalMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class EngineHandoffTest {
    private class FakeEngine : RunningEngine {
        var stopped = 0
        override val isAlive: Boolean get() = stopped == 0
        override fun awaitReady(timeoutMs: Long) = isAlive
        override fun stop() { stopped++ }
    }

    private fun parked(engine: RunningEngine, dir: File, at: Long, mode: OperationalMode = OperationalMode.GOD_MODE) = EngineHandoff.Parked(
        "p1", "tor", mode, engine, SidecarContext(dir, File("tor"), 18901, "u", "p", mode), SidecarLaunch(listOf("tor")), at
    )

    @After fun tearDown() = EngineHandoff.clear()

    @Test fun theConnectTakesOverTheTestedEngineAndItsFolderGoesWhenItStops() {
        val dir = Files.createTempDirectory("handoff").toFile()
        val engine = FakeEngine()
        EngineHandoff.park(parked(engine, dir, at = 1_000))
        assertTrue(EngineHandoff.holds(dir))
        val kept = EngineHandoff.take("p1", "tor", OperationalMode.GOD_MODE, now = 5_000)
        assertNotNull(kept)
        assertEquals(0, engine.stopped)
        assertTrue(dir.exists())
        kept!!.engine.stop()
        assertEquals(1, engine.stopped)
        assertFalse(dir.exists())
        assertNull(EngineHandoff.take("p1", "tor", OperationalMode.GOD_MODE, now = 5_000))
    }

    @Test fun anotherConfigModeOrAnOldEngineIsStoppedNotReused() {
        for ((id, mode, now) in listOf(Triple("p2", OperationalMode.GOD_MODE, 2_000L), Triple("p1", OperationalMode.DAILY, 2_000L),
                Triple("p1", OperationalMode.GOD_MODE, 1_000L + EngineHandoff.MAX_AGE_MS + 1))) {
            val dir = Files.createTempDirectory("handoff").toFile()
            val engine = FakeEngine()
            EngineHandoff.park(parked(engine, dir, at = 1_000))
            assertNull(EngineHandoff.take(id, "tor", mode, now = now))
            assertEquals(1, engine.stopped)
            assertFalse(dir.exists())
        }
    }

    @Test fun parkingASecondEngineStopsTheFirst() {
        val first = FakeEngine()
        EngineHandoff.park(parked(first, Files.createTempDirectory("a").toFile(), at = 1_000))
        EngineHandoff.park(parked(FakeEngine(), Files.createTempDirectory("b").toFile(), at = 2_000))
        assertEquals(1, first.stopped)
    }

    // 2026-12-08 Iran rig: a Lantern test that passed after Stop parked libradiance.so once Stop had cleared the handoff.
    @Test fun aTestThatFinishesAfterStopCannotParkItsEngine() {
        val started = EngineHandoff.epoch()
        EngineHandoff.clear() // Stop
        val dir = Files.createTempDirectory("late").toFile()
        val engine = FakeEngine()
        assertFalse(EngineHandoff.park(parked(engine, dir, at = 1_000), startedAt = started))
        assertEquals(1, engine.stopped)
        assertFalse(dir.exists())
        assertFalse(EngineHandoff.holding)
    }

    @Test fun anInterruptedTestCannotParkItsEngine() {
        val engine = FakeEngine()
        val started = EngineHandoff.epoch()
        Thread.currentThread().interrupt()
        try {
            assertFalse(EngineHandoff.park(parked(engine, Files.createTempDirectory("int").toFile(), at = 1_000), startedAt = started))
        } finally {
            Thread.interrupted()
        }
        assertEquals(1, engine.stopped)
    }

    @Test fun aCurrentTestParksAndClearStopsIt() {
        val engine = FakeEngine()
        assertTrue(EngineHandoff.park(parked(engine, Files.createTempDirectory("ok").toFile(), at = 1_000), startedAt = EngineHandoff.epoch()))
        assertTrue(EngineHandoff.holding)
        EngineHandoff.clear()
        assertEquals(1, engine.stopped)
        assertFalse(EngineHandoff.holding)
    }
}

class EngineReaperStrayTest {
    @Test fun onlyWorkFoldersInsideTheLabRootAreStrays() {
        val roots = listOf("/data/user/0/app/no_backup/lab-engines")
        assertTrue(EngineReaper.strayIn("/data/user/0/app/no_backup/lab-engines/radiance-abc123", roots))
        assertTrue(EngineReaper.strayIn("/data/user/0/app/no_backup/lab-engines", roots))
        assertFalse(EngineReaper.strayIn("/data/user/0/app/no_backup/lab-engines-old/x", roots))
        assertFalse(EngineReaper.strayIn("/data/user/0/app/no_backup/sidecar/radiance", roots))
    }

    @Test fun theParentPidIsReadAfterTheProcessName() {
        assertEquals(4321, EngineReaper.parseParent("1234 (libradiance.so) S 4321 1234 0 0 -1"))
        // A name with spaces and parentheses.
        assertEquals(77, EngineReaper.parseParent("99 (a (b) c) R 77 99 0"))
        assertNull(EngineReaper.parseParent("garbage"))
    }

    @Test fun reapStraysKillsOnlyOwnChildrenInsideTheRoots() {
        val proc = Files.createTempDirectory("proc").toFile()
        val lab = Files.createTempDirectory("lab").toFile()
        val inside = File(lab, "radiance-x").apply { mkdirs() }
        val outside = Files.createTempDirectory("other").toFile()
        fun fakePid(pid: Int, ppid: Int, cwd: File) {
            val d = File(proc, pid.toString()).apply { mkdirs() }
            File(d, "stat").writeText("$pid (libradiance.so) S $ppid $pid 0")
            Files.createSymbolicLink(File(d, "cwd").toPath(), cwd.toPath())
        }
        fakePid(200, 100, inside)   // our child in the LAB folder: killed
        fakePid(201, 100, outside)  // our child elsewhere: kept
        fakePid(202, 999, inside)   // someone else's process: kept
        File(proc, "self").mkdirs()
        val killed = mutableListOf<Int>()
        assertEquals(1, EngineReaper.reapStrays(listOf(lab), proc = proc, self = 100, kill = { killed += it }))
        assertEquals(listOf(200), killed)
    }
}

