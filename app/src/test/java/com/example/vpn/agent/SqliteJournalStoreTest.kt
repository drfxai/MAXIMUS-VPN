package com.example.vpn.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The on-disk journal: append-only, idempotent by uid, rows leave only into a verified archive segment. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SqliteJournalStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "agent-test-${System.nanoTime()}.db"
    private val store = SqliteJournalStore(context, name)

    @After fun close() { store.close() }

    private fun ev(i: Int) = AgentEvent("uid-$i", 1_000L + i, AgentEvent.Type.CONNECT_RESULT, "cell:43235", "ech-cdn/xhttp",
        "fp$i", ok = i % 2 == 0, kbps = i.toLong(), latencyMs = 50L, reason = null, detail = "{\"rw\":0.5,\"pad\":\"${"y".repeat(300)}\"}")

    @Test
    fun appendScanRecentAndIdempotency() {
        (1..100).forEach { store.append(ev(it)) }
        assertEquals(100L, store.count())
        assertEquals(store.append(ev(5)), store.scan(4, 1).single().seq)
        assertEquals(100L, store.count())
        val first = store.scan(0, 3)
        assertEquals(listOf("uid-1", "uid-2", "uid-3"), first.map { it.uid })
        assertEquals(ev(1), first[0].copy(seq = 0))
        assertEquals("uid-100", store.recent(1).single().uid)
        assertTrue(store.sizeBytes() > 0)
    }

    @Test
    fun archivedRowsStayKnownAndReadable() {
        (1..400).forEach { store.append(ev(it)) }
        val all = store.scan(0, 1_000).map(::canonicalLine)
        val dir = File(context.cacheDir, "archive-${System.nanoTime()}")
        val archiver = JournalArchiver(dir, capBytes = 1, targetBytes = 0, rowsPerSegment = 150, maxSegmentsPerRun = 2)
        val r = archiver.archiveIfNeeded(store)
        assertEquals(2, r.segmentsWritten)
        assertEquals(300, r.rowsMoved)
        assertEquals(100L, store.count())
        val seen = mutableListOf<String>()
        archiver.readSegments { seen += canonicalLine(it) }
        store.scan(0, 1_000).forEach { seen += canonicalLine(it) }
        assertEquals(all, seen)
        assertTrue(store.contains("uid-1"))
        store.append(ev(1))           // an archived uid is not added again
        assertEquals(100L, store.count())
    }

    @Test
    fun wrongReceiptMovesNothing() {
        (1..20).forEach { store.append(ev(it)) }
        val rows = store.scan(0, 10)
        val ok = ArchiveReceipt("s", rows.first().seq, rows.last().seq, rows.size, crcOf(rows))
        assertEquals(0, store.moveToArchive(ok.copy(crc = 1)))
        assertEquals(0, store.moveToArchive(ok.copy(count = 11)))
        assertEquals(20L, store.count())
        assertEquals(10, store.moveToArchive(ok))
        assertEquals(10L, store.count())
    }
}
