package com.example.vpn.agent

import java.util.zip.CRC32

/**
 * Where the agent's journal rows live. Append-only by contract:
 *
 * - [append] adds a row (idempotent by [AgentEvent.uid], so importing a backup twice adds nothing);
 * - nothing updates a row;
 * - nothing deletes a row. The single way a row leaves the hot store is [moveToArchive], and it refuses unless the
 *   caller hands an [ArchiveReceipt] whose checksum matches, byte for byte, the rows being moved (the receipt is only
 *   produced by [JournalArchiver] after it wrote the rows into a compressed segment file and read them back). So every
 *   event ever appended stays readable, either here or in an archive segment.
 *
 * Implementations: [InMemoryJournalStore] (tests) and `SqliteJournalStore` (the app, SQLite with WAL).
 */
interface JournalStore {
    /** Stores [event] and returns its row number; a uid already stored returns the existing row's number. */
    fun append(event: AgentEvent): Long

    fun contains(uid: String): Boolean

    /** Rows in the hot store. */
    fun count(): Long

    /** Bytes the hot store takes on disk (an estimate is fine). */
    fun sizeBytes(): Long

    /** Up to [limit] rows with seq > [afterSeq], oldest first. */
    fun scan(afterSeq: Long, limit: Int): List<AgentEvent>

    /** The newest [limit] rows, newest first. */
    fun recent(limit: Int): List<AgentEvent>

    /**
     * Removes the rows with seq in [receipt].firstSeq..[receipt].lastSeq from the hot store, only if they are exactly the
     * rows the receipt describes (count and CRC32 of their canonical lines). Returns how many rows moved (0 when refused).
     */
    fun moveToArchive(receipt: ArchiveReceipt): Int
}

/**
 * Proof that rows [firstSeq]..[lastSeq] were written to archive segment [segment] and read back intact: [count] rows whose
 * canonical lines ([canonicalLine]) have CRC32 [crc].
 */
data class ArchiveReceipt(val segment: String, val firstSeq: Long, val lastSeq: Long, val count: Int, val crc: Long)

/** The one serialisation archive segments, receipts and backups share: the event's JSON on one line. */
fun canonicalLine(e: AgentEvent): String = e.toJson().toString() + "\n"

fun crcOf(rows: List<AgentEvent>): Long = CRC32().apply { rows.forEach { update(canonicalLine(it).toByteArray(Charsets.UTF_8)) } }.value

/** In-memory store for tests and as a fallback when the database cannot open. Thread-safe. */
class InMemoryJournalStore : JournalStore {
    private val rows = java.util.TreeMap<Long, AgentEvent>()
    private val byUid = HashMap<String, Long>()
    private var next = 1L

    @Synchronized
    override fun append(event: AgentEvent): Long {
        byUid[event.uid]?.let { return it }
        val seq = next++
        rows[seq] = event.copy(seq = seq)
        byUid[event.uid] = seq
        return seq
    }

    @Synchronized override fun contains(uid: String): Boolean = uid in byUid
    @Synchronized override fun count(): Long = rows.size.toLong()
    @Synchronized override fun sizeBytes(): Long = rows.values.sumOf { canonicalLine(it).length.toLong() }

    @Synchronized
    override fun scan(afterSeq: Long, limit: Int): List<AgentEvent> = rows.tailMap(afterSeq, false).values.take(limit)

    @Synchronized
    override fun recent(limit: Int): List<AgentEvent> = rows.descendingMap().values.take(limit)

    @Synchronized
    override fun moveToArchive(receipt: ArchiveReceipt): Int {
        val range = rows.subMap(receipt.firstSeq, true, receipt.lastSeq, true).values.toList()
        if (range.size != receipt.count || range.isEmpty() || crcOf(range) != receipt.crc) return 0
        // uid stays indexed: an archived event is still "known", so a re-import does not bring it back as a new row.
        range.forEach { rows.remove(it.seq) }
        return range.size
    }
}
