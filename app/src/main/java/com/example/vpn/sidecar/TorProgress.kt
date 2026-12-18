package com.example.vpn.sidecar

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads the notice log Tor writes in its own process and reports how far it got, so the app's log shows
 * where a start stalls (reaching the Snowflake broker, finding a volunteer, building a circuit) instead
 * of only "did not start" after two minutes.
 */
class TorProgress(private val file: File) {
    private var offset = 0L
    private var partial = ""

    /** The lines worth showing that Tor wrote since the last call. */
    fun newLines(): List<String> {
        if (!file.exists()) return emptyList()
        val text = runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < offset) offset = 0
                raf.seek(offset)
                val bytes = ByteArray((raf.length() - offset).coerceIn(0, MAX_READ.toLong()).toInt())
                raf.readFully(bytes)
                offset += bytes.size
                String(bytes, Charsets.UTF_8)
            }
        }.getOrDefault("")
        val lines = (partial + text).split('\n')
        partial = lines.last()
        return lines.dropLast(1).mapNotNull(::summary)
    }

    companion object {
        private const val MAX_READ = 64 * 1024

        /**
         * Tor's bootstrap percentage while a start is under way, for Home (null when no Tor start is running). Build 200
         * Iran rig: Snowflake took ~320 s to bootstrap and Home said only "Finding a path…" the whole time.
         */
        val bootstrap: kotlinx.coroutines.flow.MutableStateFlow<Int?> = kotlinx.coroutines.flow.MutableStateFlow(null)

        /** The percentage in a [summary] line ("Tor 30%: Loading relay descriptors"), or null. Pure. */
        fun percentOf(summaryLine: String): Int? =
            Regex("^Tor (\\d{1,3})%").find(summaryLine)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..100 }

        /** The value Home shows after [line]: the highest percentage so far (Tor never goes back). Pure. */
        fun next(current: Int?, line: String): Int? = percentOf(line)?.let { p -> maxOf(p, current ?: 0) } ?: current

        /** "Bootstrapped 10% (conn_done): Connected to a relay" and warnings; other notices are noise. */
        internal fun summary(line: String): String? {
            val body = line.substringAfter("] ", line).trim()
            return when {
                "Bootstrapped " in body -> body.substringAfter("Bootstrapped ")
                    .let { "Tor ${it.substringBefore(' ')}: ${it.substringAfter(": ", "").ifEmpty { it }}" }
                line.contains("[warn]") || line.contains("[err]") -> "Tor warning: ${body.take(200)}"
                else -> null
            }
        }
    }
}

/**
 * How long a Tor start may take. Over Snowflake on a filtered network Tor can still be loading relay
 * descriptors when the first [baseMs] run out, so each higher bootstrap percentage buys [stallMs] more
 * from that moment, never past [capMs] from the start. A start that stops advancing ends as before.
 */
class TorStartDeadline(
    private val startedAt: Long,
    baseMs: Long,
    private val stallMs: Long = STALL_MS,
    private val capMs: Long = CAP_MS
) {
    private var deadline = startedAt + baseMs
    private var best = -1

    /** Reads one line from [TorProgress.newLines]; a higher "Tor N%" moves the deadline out. True when it moved. */
    fun saw(line: String, now: Long): Boolean {
        val percent = percentOf(line) ?: return false
        if (percent <= best) return false
        best = percent
        val before = deadline
        deadline = maxOf(deadline, minOf(now + stallMs, startedAt + capMs))
        return deadline > before
    }

    /** When this start gives up unless Tor's bootstrap advances again (wall clock). */
    val readyBy: Long get() = deadline

    /** The highest bootstrap percentage seen, or -1. */
    val percent: Int get() = best

    fun expired(now: Long): Boolean = now >= deadline

    companion object {
        const val STALL_MS = 150_000L
        const val CAP_MS = 360_000L

        internal fun percentOf(line: String): Int? =
            Regex("^Tor (\\d{1,3})%:").find(line)?.groupValues?.get(1)?.toIntOrNull()
    }
}
