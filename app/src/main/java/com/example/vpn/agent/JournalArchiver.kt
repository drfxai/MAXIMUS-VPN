package com.example.vpn.agent

import java.io.File
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Keeps the hot journal bounded without deleting anything (the owner's rule: the agent's memory is never deleted).
 *
 * When the hot store passes [capBytes] (200 MB by default), the oldest rows are written, in their canonical one-line JSON
 * form, into a gzip segment file `segment-<firstSeq>-<lastSeq>.jsonl.gz` under [dir]. The file is flushed to disk, read
 * back and checked (row count and CRC32 of the decompressed lines); only then does the store move those rows out
 * ([JournalStore.moveToArchive] verifies the same checksum against its own rows before it removes anything). Segment files
 * are never deleted or rewritten by the app; they are part of the backup ([AgentBackup]) and readable with [readSegments].
 *
 * Runs until the store is under [targetBytes] or [maxSegmentsPerRun] segments were written; a refusal or an I/O error
 * stops the run (nothing is lost: the rows simply stay in the hot store). Pure JVM (no Android).
 */
class JournalArchiver(
    private val dir: File,
    val capBytes: Long = DEFAULT_CAP_BYTES,
    val targetBytes: Long = (capBytes * 3) / 4,
    private val rowsPerSegment: Int = DEFAULT_ROWS_PER_SEGMENT,
    private val maxSegmentsPerRun: Int = 8
) {
    data class Result(val segmentsWritten: Int, val rowsMoved: Int, val error: String? = null)

    fun archiveIfNeeded(store: JournalStore): Result {
        if (store.sizeBytes() <= capBytes) return Result(0, 0)
        var segments = 0
        var moved = 0
        while (store.sizeBytes() > targetBytes && segments < maxSegmentsPerRun) {
            val rows = store.scan(0L, rowsPerSegment)
            if (rows.isEmpty()) break
            val receipt = try { writeSegment(rows) } catch (t: Throwable) {
                return Result(segments, moved, "archive write failed: ${t.javaClass.simpleName}")
            }
            val n = store.moveToArchive(receipt)
            if (n == 0) return Result(segments, moved, "store refused segment ${receipt.segment}")
            segments++
            moved += n
        }
        return Result(segments, moved)
    }

    /** Writes [rows] (consecutive, oldest first) to a new segment, verifies it, returns the receipt. */
    fun writeSegment(rows: List<AgentEvent>): ArchiveReceipt {
        require(rows.isNotEmpty())
        dir.mkdirs()
        val first = rows.first().seq
        val last = rows.last().seq
        val crc = crcOf(rows)
        val base = "segment-$first-$last"
        var target = File(dir, "$base.jsonl.gz")
        // A segment of this range from an earlier run that stopped before the move: keep it if it is identical,
        // otherwise never overwrite it; write beside it.
        if (target.exists()) {
            val existing = runCatching { verify(target) }.getOrNull()
            if (existing != null && existing.first == rows.size && existing.second == crc)
                return ArchiveReceipt(target.name, first, last, rows.size, crc)
            var i = 1
            while (target.exists()) target = File(dir, "$base.$i.jsonl.gz").also { i++ }
        }
        val tmp = File(dir, target.name + ".part")
        java.io.FileOutputStream(tmp).use { fos ->
            GZIPOutputStream(fos).use { gz ->
                rows.forEach { gz.write(canonicalLine(it).toByteArray(Charsets.UTF_8)) }
                gz.finish()
                fos.fd.sync()
            }
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = false)
        }
        val (count, readCrc) = verify(target)
        check(count == rows.size && readCrc == crc) { "segment ${target.name} did not read back intact" }
        return ArchiveReceipt(target.name, first, last, rows.size, crc)
    }

    /** Lines and CRC32 of a segment's decompressed content. */
    fun verify(file: File): Pair<Int, Long> {
        val crc = CRC32()
        var lines = 0
        GZIPInputStream(file.inputStream()).bufferedReader(Charsets.UTF_8).useLines { seq ->
            seq.forEach { line -> crc.update((line + "\n").toByteArray(Charsets.UTF_8)); lines++ }
        }
        return lines to crc.value
    }

    /** Every segment file, oldest range first. */
    fun segments(): List<File> = (dir.listFiles { f -> f.name.startsWith("segment-") && f.name.endsWith(".jsonl.gz") }
        ?: emptyArray()).sortedBy { it.name.removePrefix("segment-").substringBefore('-').toLongOrNull() ?: Long.MAX_VALUE }

    /** Reads every archived event (for export, re-aggregation and tests). */
    fun readSegments(each: (AgentEvent) -> Unit) {
        segments().forEach { f ->
            GZIPInputStream(f.inputStream()).bufferedReader(Charsets.UTF_8).useLines { seq ->
                seq.filter { it.isNotBlank() }.forEach { line ->
                    runCatching { AgentEvent.fromJson(org.json.JSONObject(line)) }.getOrNull()?.let(each)
                }
            }
        }
    }

    fun archivedBytes(): Long = segments().sumOf { it.length() }

    companion object {
        const val DEFAULT_CAP_BYTES = 200L * 1024 * 1024
        const val DEFAULT_ROWS_PER_SEGMENT = 50_000
    }
}
