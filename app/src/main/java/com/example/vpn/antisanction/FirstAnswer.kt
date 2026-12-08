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
 */
object FirstAnswer {
    /** What each check reported, in arrival order, for the log. */
    data class Outcome<T>(val winner: T?, val reports: List<String>)

    fun <T> run(
        items: List<T>,
        aborted: () -> Boolean = { false },
        pollMs: Long = 250L,
        check: (T) -> Pair<Boolean, String>
    ): Outcome<T> {
        if (items.isEmpty()) return Outcome(null, emptyList())
        val answers = LinkedBlockingQueue<Triple<Int, Boolean, String>>()
        items.forEachIndexed { i, item ->
            Thread({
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
            reports += answer.third
            if (answer.second) return Outcome(items[answer.first], reports)
        }
        return Outcome(null, reports)
    }
}
