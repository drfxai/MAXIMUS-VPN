package com.example.vpn.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** The journal's no-delete guarantee, archiving, and backup round trips. */
class AgentJournalTest {
    @get:Rule val tmp = TemporaryFolder()

    private var uidN = 0
    private fun ev(i: Int, network: String = "cell:43235", type: AgentEvent.Type = AgentEvent.Type.CONNECT_RESULT) =
        AgentEvent(uid = "u${uidN++}-$i", at = 1_000L + i, type = type, network = network, arm = "reality/tcp",
            config = "fp$i", ok = i % 3 != 0, kbps = (i * 10).toLong(), latencyMs = 100L + i, reason = "r$i",
            detail = "{\"i\":$i,\"pad\":\"${"x".repeat(200)}\"}")

    @Test
    fun appendIsIdempotentByUidAndNeverRewrites() {
        val s = InMemoryJournalStore()
        val e = ev(1)
        val a = s.append(e)
        val b = s.append(e.copy(reason = "changed"))
        assertEquals(a, b)
        assertEquals(1L, s.count())
        assertEquals("r1", s.scan(0, 10).single().reason)
    }

    @Test
    fun eventRoundTripsThroughJson() {
        val e = ev(7).copy(seq = 0)
        assertEquals(e, AgentEvent.fromJson(e.toJson()))
        val bare = AgentEvent("x", 5, AgentEvent.Type.NOTE)
        assertEquals(bare, AgentEvent.fromJson(bare.toJson()))
    }

    @Test
    fun archivingKeepsEveryEventReadableByteForByte() {
        val store = InMemoryJournalStore()
        val all = (1..2_000).map { ev(it) }
        all.forEach { store.append(it) }
        val canon = store.scan(0, 10_000).map(::canonicalLine)
        val dir = tmp.newFolder("archive")
        val cap = store.sizeBytes() / 4
        val archiver = JournalArchiver(dir, capBytes = cap, rowsPerSegment = 300, maxSegmentsPerRun = 100)
        val r = archiver.archiveIfNeeded(store)
        assertTrue("segments written", r.segmentsWritten > 0)
        assertEquals(null, r.error)
        assertTrue(store.sizeBytes() <= archiver.targetBytes)
        // Union of archive + hot store == everything ever appended, in order, identical lines.
        val seen = mutableListOf<String>()
        archiver.readSegments { seen += canonicalLine(it) }
        store.scan(0, 10_000).forEach { seen += canonicalLine(it) }
        assertEquals(canon, seen)
        // Archived uids stay known: a re-import cannot bring them back as new rows.
        assertTrue(all.all { store.contains(it.uid) })
    }

    @Test
    fun segmentsAreNeverDeletedAcrossRuns() {
        val store = InMemoryJournalStore()
        val dir = tmp.newFolder("archive")
        val archiver = JournalArchiver(dir, capBytes = 50_000, targetBytes = 30_000, rowsPerSegment = 100, maxSegmentsPerRun = 50)
        (1..500).forEach { store.append(ev(it)) }
        archiver.archiveIfNeeded(store)
        val first = archiver.segments().map { it.name to it.length() }
        assertTrue(first.isNotEmpty())
        (501..1_500).forEach { store.append(ev(it)) }
        archiver.archiveIfNeeded(store)
        val second = archiver.segments().associate { it.name to it.length() }
        first.forEach { (name, len) -> assertEquals("segment $name untouched", len, second[name]) }
        assertTrue(second.size > first.size)
    }

    @Test
    fun storeRefusesToMoveRowsWithoutAMatchingReceipt() {
        val store = InMemoryJournalStore()
        (1..50).forEach { store.append(ev(it)) }
        val rows = store.scan(0, 10)
        val good = ArchiveReceipt("s", rows.first().seq, rows.last().seq, rows.size, crcOf(rows))
        assertEquals(0, store.moveToArchive(good.copy(crc = good.crc xor 1)))
        assertEquals(0, store.moveToArchive(good.copy(count = 9)))
        assertEquals(0, store.moveToArchive(good.copy(lastSeq = good.lastSeq + 5)))
        assertEquals(50L, store.count())
        assertEquals(10, store.moveToArchive(good))
        assertEquals(40L, store.count())
    }

    @Test
    fun interruptedArchiveRunReusesTheIdenticalSegmentAndNeverOverwritesADifferentOne() {
        val store = InMemoryJournalStore()
        (1..20).forEach { store.append(ev(it)) }
        val dir = tmp.newFolder("archive")
        val archiver = JournalArchiver(dir, capBytes = 1, targetBytes = 0, rowsPerSegment = 10)
        val rows = store.scan(0, 10)
        val r1 = archiver.writeSegment(rows)
        val r2 = archiver.writeSegment(rows)       // same range again (crash before the move): reused
        assertEquals(r1, r2)
        assertEquals(1, archiver.segments().size)
        val other = rows.map { it.copy(reason = "other") }
        archiver.writeSegment(other)                // same range, different content: written beside it
        assertEquals(2, archiver.segments().size)
    }

    @Test
    fun backupExportImportMergesWithoutDuplicatesOrLoss() {
        val src = InMemoryJournalStore()
        val dir = tmp.newFolder("archive")
        val archiver = JournalArchiver(dir, capBytes = 20_000, targetBytes = 10_000, rowsPerSegment = 50, maxSegmentsPerRun = 100)
        val brain = AgentBrain(src, archiver, clock = { 10_000L })
        (1..300).forEach { src.append(ev(it)) }
        archiver.archiveIfNeeded(src)
        val out = ByteArrayOutputStream()
        val summary = AgentBackup.export(out, src, archiver, brain.stateJson(), 10_000L)
        assertTrue(summary.segments > 0)
        val events = AgentBackup.read(ByteArrayInputStream(out.toByteArray()))
        assertEquals(300, events.map { it.uid }.distinct().size)

        val dst = InMemoryJournalStore()
        val other = AgentBrain(dst, null, clock = { 20_000L })
        other.import(events.asSequence())
        val countAfterFirst = dst.count()
        other.import(events.asSequence())          // twice: nothing new except the import notes
        assertEquals(countAfterFirst + 1, dst.count())
        assertTrue(events.all { dst.contains(it.uid) })
    }

    @Test(expected = IllegalArgumentException::class)
    fun importRejectsAForeignZip() {
        val out = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { it.putNextEntry(java.util.zip.ZipEntry("journal.jsonl")); it.write("{}".toByteArray()) }
        AgentBackup.read(ByteArrayInputStream(out.toByteArray()))
    }

    /**
     * Source guard: the journal code has no UPDATE of an event row, no DROP, no destructive migration, and the only row
     * removal sits in moveToArchive behind the receipt check.
     */
    @Test
    fun journalSourceHasNoDeletePath() {
        val dir = listOf(File("src/main/java/com/example/vpn/agent"), File("app/src/main/java/com/example/vpn/agent")).first { it.isDirectory }
        val files = dir.listFiles { f -> f.name.endsWith(".kt") }!!.toList()
        files.forEach { f ->
            val t = f.readText()
            assertFalse("${f.name}: DROP", Regex("DROP\\s+TABLE", RegexOption.IGNORE_CASE).containsMatchIn(t))
            assertFalse("${f.name}: UPDATE events", Regex("UPDATE\\s+events", RegexOption.IGNORE_CASE).containsMatchIn(t))
            assertFalse("${f.name}: destructive migration", t.contains("fallbackToDestructiveMigration"))
            assertFalse("${f.name}: segment deletion", Regex("segments\\(\\)[^\\n]*\\.delete\\(").containsMatchIn(t))
        }
        val sqlite = files.single { it.name == "SqliteJournalStore.kt" }.readText()
        val deletes = Regex("\\.delete\\(\"events\"").findAll(sqlite).toList()
        assertEquals(1, deletes.size)
        val moveFn = sqlite.substring(sqlite.indexOf("override fun moveToArchive"))
        assertTrue(moveFn.indexOf("crcOf(rows) != receipt.crc") in 0 until moveFn.indexOf(".delete(\"events\""))
        assertFalse(Regex("DELETE\\s+FROM", RegexOption.IGNORE_CASE).containsMatchIn(sqlite))
    }
}
