package com.example.vpn.autopilot

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Build 229: the in-app Autopilot's precision ranker, the phone-side twin of the relay's maximus-autopilot ladder.
 * Per network (the [NetworkAware][com.example.vpn.netaware.NetworkAware] key) and per path it keeps:
 *
 * - **latency**, **throughput** and **loss** as EWMAs ([ALPHA]); loss is the share of failed probes;
 * - a **score**: log-throughput (what the user feels) minus a latency term and a squared loss term, so a path that
 *   answers fast but drops every third request ranks below a slower clean one;
 * - **quarantine with backoff**: [FAILS_TO_QUARANTINE] failures in a row rest the path for the next step of [STEPS_MS]
 *   (3 → 6 → 15 → 30 min cap, as on the relay); the ladder resets after [HEALTHY_RESET_MS] healthy;
 * - **hysteresis** ([shouldSwitch]): a running path is left only for one at least [HYSTERESIS] times better after
 *   [MIN_HOLD_MS] on it, or at once when it is quarantined or dead.
 *
 * Memory is per network: what a path did on Irancell says nothing about it on home Wi-Fi. Thread-safe; [clock] is
 * virtual time in tests. [toJson]/[load] keep it across restarts.
 */
class CarrierRanker(private val clock: () -> Long = System::currentTimeMillis) {

    data class Stats(
        val latencyMs: Double = 0.0,
        val throughputBps: Double = 0.0,
        val loss: Double = 0.0,
        val samples: Int = 0,
        val failsInRow: Int = 0,
        val quarantineUntil: Long = 0L,
        val quarantineStep: Int = 0,
        val healthySince: Long = 0L,
        val lastAt: Long = 0L
    ) {
        fun quarantined(now: Long): Boolean = now < quarantineUntil
        fun quarantineLeftMs(now: Long): Long = (quarantineUntil - now).coerceAtLeast(0L)

        /** Higher is better; 0 while quarantined or with no successful sample. */
        fun score(now: Long): Double {
            if (quarantined(now) || samples == 0 || throughputBps <= 0.0 && latencyMs <= 0.0) return 0.0
            val tp = if (throughputBps > 0) ln(1.0 + throughputBps / 1000.0) * 10.0 else 10.0 // kbit/s on a log scale
            val lat = if (latencyMs > 0) min(40.0, latencyMs / 50.0) else 0.0 // 1 point per 50 ms, capped
            val lossPenalty = 60.0 * loss * loss
            return max(0.01, tp + 20.0 - lat - lossPenalty)
        }
    }

    private val book = HashMap<String, HashMap<String, Stats>>()

    /** A probe that carried traffic: [latencyMs] (null: not measured) and [throughputBps] (null: not measured). */
    @Synchronized
    fun success(network: String, path: String, latencyMs: Long?, throughputBps: Long?) {
        val now = clock()
        val s = get(network, path)
        val lat = latencyMs?.takeIf { it > 0 }?.toDouble()
        val tp = throughputBps?.takeIf { it > 0 }?.toDouble()
        val healthySince = if (s.healthySince == 0L) now else s.healthySince
        var next = s.copy(
            latencyMs = lat?.let { if (s.latencyMs <= 0) it else ewma(s.latencyMs, it) } ?: s.latencyMs,
            throughputBps = tp?.let { if (s.throughputBps <= 0) it else ewma(s.throughputBps, it) } ?: s.throughputBps,
            loss = ewma(s.loss, 0.0, if (s.samples == 0) 1.0 else ALPHA),
            samples = s.samples + 1, failsInRow = 0, healthySince = healthySince, lastAt = now
        )
        if (next.quarantineStep > 0 && !next.quarantined(now) && now - healthySince >= HEALTHY_RESET_MS) next = next.copy(quarantineStep = 0)
        put(network, path, next)
    }

    /** A probe or session on [path] failed; returns the quarantine it got in ms (0 when none). */
    @Synchronized
    fun failure(network: String, path: String): Long {
        val now = clock()
        val s = get(network, path)
        var next = s.copy(loss = ewma(s.loss, 1.0, if (s.samples == 0) 1.0 else ALPHA), samples = s.samples + 1,
            failsInRow = s.failsInRow + 1, healthySince = 0L, lastAt = now)
        var rest = 0L
        if (next.failsInRow >= FAILS_TO_QUARANTINE && !next.quarantined(now)) {
            val step = min(next.quarantineStep + 1, STEPS_MS.size)
            rest = STEPS_MS[step - 1]
            next = next.copy(quarantineStep = step, quarantineUntil = now + rest, failsInRow = 0)
        }
        put(network, path, next)
        return rest
    }

    @Synchronized
    fun stats(network: String, path: String): Stats? = book[network]?.get(path)

    @Synchronized
    fun score(network: String, path: String): Double = book[network]?.get(path)?.score(clock()) ?: 0.0

    @Synchronized
    fun quarantined(network: String, path: String): Boolean = book[network]?.get(path)?.quarantined(clock()) == true

    @Synchronized
    fun quarantineLeftMs(network: String, path: String): Long = book[network]?.get(path)?.quarantineLeftMs(clock()) ?: 0L

    /** Lift [path]'s quarantine on [network] (the user asked to try it now); the backoff step is kept. */
    @Synchronized
    fun release(network: String, path: String) {
        val s = book[network]?.get(path) ?: return
        put(network, path, s.copy(quarantineUntil = 0L, failsInRow = 0))
    }

    /**
     * Hysteresis: leave [current] for [candidate] only when the current path is quarantined (or has no score while the
     * candidate has one), or the candidate is [HYSTERESIS] times better and [current] has been in use [MIN_HOLD_MS].
     */
    @Synchronized
    fun shouldSwitch(network: String, current: String, candidate: String, currentSinceMs: Long): Boolean {
        if (current == candidate) return false
        val now = clock()
        val cur = book[network]?.get(current)
        val cand = book[network]?.get(candidate)?.score(now) ?: 0.0
        if (cand <= 0.0) return false
        if (cur == null) return false
        if (cur.quarantined(now)) return true
        val cs = cur.score(now)
        if (cs <= 0.0) return true
        return now - currentSinceMs >= MIN_HOLD_MS && cand >= HYSTERESIS * cs
    }

    /**
     * [items] with paths quarantined on [network] moved to the end (in order of the quarantine that ends first), and
     * within the rest a path with evidence ordered by its score bucket ([bucket] points) so the caller's order decides
     * between close scores. Never drops anything. Pure apart from the book.
     */
    fun <T> order(network: String, items: List<T>, key: (T) -> String, bucket: Double = 15.0, scoreOrder: Boolean = true): List<T> {
        val now = clock()
        val snapshot = synchronized(this) { HashMap(book[network] ?: emptyMap<String, Stats>()) }
        val (resting, free) = items.partition { snapshot[key(it)]?.quarantined(now) == true }
        val ranked = free.withIndex().sortedWith(compareByDescending<IndexedValue<T>> {
            val s = snapshot[key(it.value)]
            when {
                // Without score order (the Smart race, whose own ranking spreads kinds): only a lossy path moves back.
                !scoreOrder -> if (s != null && s.samples >= 2 && s.loss > LOSSY) -1.0 else 0.0
                // No evidence: treated as an average path (bucket 2), so a proven fast path goes ahead and a lossy one behind.
                s == null || s.samples == 0 -> 2.0
                else -> Math.floor(s.score(now) / bucket)
            }
        }.thenBy { it.index }).map { it.value }
        return ranked + resting.sortedBy { snapshot[key(it)]?.quarantineUntil ?: 0L }
    }

    @Synchronized
    fun clear() = book.clear()

    @Synchronized
    fun toJson(): JSONObject {
        val root = JSONObject()
        book.forEach { (net, paths) ->
            val arr = JSONArray()
            paths.entries.sortedByDescending { it.value.lastAt }.take(MAX_PATHS_PER_NETWORK).forEach { (p, s) ->
                arr.put(JSONObject().put("p", p).put("l", s.latencyMs).put("t", s.throughputBps).put("x", s.loss)
                    .put("n", s.samples).put("f", s.failsInRow).put("q", s.quarantineUntil).put("k", s.quarantineStep)
                    .put("h", s.healthySince).put("a", s.lastAt))
            }
            root.put(net, arr)
        }
        return root
    }

    @Synchronized
    fun load(json: JSONObject) {
        book.clear()
        json.keys().forEach { net ->
            val arr = json.optJSONArray(net) ?: return@forEach
            val m = HashMap<String, Stats>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val p = o.optString("p").takeIf { it.isNotBlank() } ?: continue
                m[p] = Stats(o.optDouble("l", 0.0), o.optDouble("t", 0.0), o.optDouble("x", 0.0).coerceIn(0.0, 1.0),
                    o.optInt("n"), o.optInt("f"), o.optLong("q"), o.optInt("k").coerceIn(0, STEPS_MS.size), o.optLong("h"), o.optLong("a"))
            }
            if (m.isNotEmpty()) book[net] = m
        }
    }

    private fun get(network: String, path: String): Stats = book[network]?.get(path) ?: Stats()

    private fun put(network: String, path: String, s: Stats) {
        val m = book.getOrPut(network) { HashMap() }
        m[path] = s
        if (m.size > MAX_PATHS_PER_NETWORK) {
            m.entries.minByOrNull { it.value.lastAt }?.key?.let { m.remove(it) }
        }
        if (book.size > MAX_NETWORKS) {
            book.entries.minByOrNull { e -> e.value.values.maxOfOrNull { it.lastAt } ?: 0L }?.key?.let { book.remove(it) }
        }
    }

    private fun ewma(old: Double, new: Double, alpha: Double = ALPHA) = old + alpha * (new - old)

    companion object {
        const val ALPHA = 0.35
        const val FAILS_TO_QUARANTINE = 2
        /** The relay's ladder (QUARANTINE_STEPS 180 360 900 1800 s). */
        val STEPS_MS = longArrayOf(3 * 60_000L, 6 * 60_000L, 15 * 60_000L, 30 * 60_000L)
        const val HEALTHY_RESET_MS = 10 * 60_000L
        const val HYSTERESIS = 1.5
        const val MIN_HOLD_MS = 10 * 60_000L
        /** Loss above this (EWMA) moves a path behind clean ones in the Smart race. */
        const val LOSSY = 0.5
        const val MAX_PATHS_PER_NETWORK = 120
        const val MAX_NETWORKS = 24

        /** One ranker for the app process (the Tunnels tab, the connection telemetry and the Smart race share it). */
        val shared = CarrierRanker()
    }
}
