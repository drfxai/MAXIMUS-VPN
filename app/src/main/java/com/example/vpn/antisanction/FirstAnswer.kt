package com.example.vpn.antisanction

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Runs one blocking check per item at the same time and returns the first item whose check passed, without waiting for
 * the slow or failing ones (their threads finish on their own and their answers are ignored).
 *
 * Iran rig, PR #385: the FreeSocks nodes were tested as one libXray batch, which answers only when every node has
 * answered or timed out, so one dead node held a node that answered in 2-3 s for the whole 8 s timeout on every
 * connect. Pure (threads only), so it is unit-tested.
 *
 * Iran rig, second pass: libXray runs one pingBatch at a time (the second node's Xray started exactly when the first
 * node's 8 s timeout ended), so the checks still queue behind each other inside the library. [staggerMs] starts them
 * in list order a little apart, so the first item (the node that worked here last time) is the first one asked
 * instead of whichever thread reaches the library first.
 */
object FirstAnswer {
    /** What each check reported, in arrival order, for the log. */
    data class Outcome<T>(val winner: T?, val reports: List<String>)

    fun <T> run(
        items: List<T>,
        aborted: () -> Boolean = { false },
        pollMs: Long = 250L,
        /** Item i starts i × this many ms after the first (0: all at once). */
        staggerMs: Long = 0L,
        /** Names each report in the log ("node: 7263 ms"); null keeps the bare report. */
        label: ((T) -> String)? = null,
        check: (T) -> Pair<Boolean, String>
    ): Outcome<T> {
        if (items.isEmpty()) return Outcome(null, emptyList())
        val answers = LinkedBlockingQueue<Triple<Int, Boolean, String>>()
        items.forEachIndexed { i, item ->
            Thread({
                if (i > 0 && staggerMs > 0) runCatching { Thread.sleep(i * staggerMs) }
                if (aborted()) { answers.put(Triple(i, false, "stopped")); return@Thread }
                val (ok, report) = runCatching { check(item) }.getOrElse { false to (it.javaClass.simpleName) }
                answers.put(Triple(i, ok, report))
            }, "asc-probe-$i").apply { isDaemon = true }.start()
        }
        val reports = ArrayList<String>()
        var left = items.size
        while (left > 0) {
            if (aborted()) return Outcome(null, reports)
            val answer = answers.poll(pollMs, TimeUnit.MILLISECONDS) ?: continue
            left--
            reports += label?.let { "${it(items[answer.first])}: ${answer.third}" } ?: answer.third
            if (answer.second) return Outcome(items[answer.first], reports)
        }
        return Outcome(null, reports)
    }
}
