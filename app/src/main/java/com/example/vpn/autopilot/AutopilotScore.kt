package com.example.vpn.autopilot

import com.example.vpn.netaware.NetworkProfileBook
import com.example.vpn.netaware.PathScorer
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Autopilot v2 path scoring: what the Autopilot adds to [PathScorer]'s per-config score on one network. Pure.
 *
 * [PathScorer] already weighs a config's own history here (successes, connect failures, mid-session deaths, time to
 * traffic, latency, throughput, all fading with age). On top of it:
 *
 * 1. **Conditions** ([NetworkConditions.preference]): what the connect-time check measured now (SNI filter, UDP, Cloudflare,
 *    DoH, whitelist) against the config's [PathKind]: an ECH-over-CDN path rises where SNI is filtered and Cloudflare
 *    answers, a UDP path sinks where UDP is blocked, under a whitelist only the user's Iran relay keeps its place.
 * 2. **Kind prior**: what every config of the same kind did on this network ([NetworkProfileBook.KindStats], Beta(1, 1)
 *    smoothed, a mid-session death counting twice, fading with [KIND_HALF_LIFE_MS]). A config never tried here inherits
 *    it in full; one with its own history gets half (its own evidence speaks louder).
 * 3. **Upload**: the transfer check's 64 KB upload through this config here. Build 222 Wi-Fi: downloads passed while every
 *    upload timed out; a config whose uploads fail here sinks ([UPLOAD_FAIL_PENALTY], fading with [UPLOAD_HALF_LIFE_MS]).
 * 4. **Exploration** (the multi-armed bandit idea Lantern uses, as a deterministic UCB term): a kind never tried on this
 *    network while others were gets a small bonus, so a new kind (say, the ECH front) is raced once instead of never,
 *    but only where the conditions do not already speak against it ([MAX_EXPLORE]).
 *
 * The total is held within [MIN_BONUS]..[MAX_BONUS] so the Autopilot steers the order without overruling a path that
 * carried traffic here minutes ago (the last good path keeps [PathScorer.LAST_GOOD_BONUS]).
 */
object AutopilotScore {
    const val KIND_WEIGHT = 30.0
    const val KIND_HALF_LIFE_MS = 3L * 24 * 60 * 60 * 1000
    const val UPLOAD_FAIL_PENALTY = 12.0
    const val UPLOAD_OK_CREDIT = 4.0
    const val UPLOAD_HALF_LIFE_MS = 6L * 60 * 60 * 1000
    const val MAX_EXPLORE = 6.0
    const val MIN_BONUS = -60.0
    const val MAX_BONUS = 40.0

    data class Parts(val conditions: Double, val kind: Double, val upload: Double, val explore: Double,
                     /** The on-device agent's learned advice ([com.example.vpn.agent.AgentBrain.advice]); 0 when it has none. */
                     val agent: Double = 0.0) {
        val total: Double get() = (conditions + kind + upload + explore + agent).coerceIn(MIN_BONUS, MAX_BONUS)
        fun describe(): String = "conditions ${f(conditions)}, kind ${f(kind)}, upload ${f(upload)}, explore ${f(explore)}, agent ${f(agent)}"
        private fun f(v: Double) = "%+.1f".format(java.util.Locale.US, v)
    }

    /** The kind's smoothed success rate here mapped to points: +15 for always, -15 for never, 0 with no evidence. */
    fun kindPrior(stats: NetworkProfileBook.KindStats?, now: Long): Double {
        if (stats == null || stats.attempts == 0) return 0.0
        val weighted = stats.successes + stats.failures + 2.0 * stats.deaths
        val mean = (stats.successes + 1.0) / (weighted + 2.0)
        val confidence = min(1.0, weighted / 4.0)
        return (mean - 0.5) * KIND_WEIGHT * confidence * PathScorer.decay(now - stats.lastAt, KIND_HALF_LIFE_MS)
    }

    fun uploadTerm(stats: NetworkProfileBook.ConfigStats?, now: Long): Double {
        if (stats == null) return 0.0
        val n = stats.uploadOk + stats.uploadFailed
        if (n == 0) return 0.0
        val fade = PathScorer.decay(now - stats.lastUploadAt, UPLOAD_HALF_LIFE_MS)
        return if (stats.uploadFailed > 0) -UPLOAD_FAIL_PENALTY * stats.uploadFailed / n * fade
            else UPLOAD_OK_CREDIT * fade
    }

    /** UCB-style exploration for a kind tried [kindTries] times out of [allTries] kind attempts on this network. */
    fun explore(kindTries: Int, allTries: Int): Double {
        if (allTries <= 0 || kindTries > 0) return 0.0
        return min(MAX_EXPLORE, 3.0 * sqrt(ln(allTries + 1.0)))
    }

    /** Every part for a config of [kind] with [stats] on [profile] under [conditions] (null: not measured). */
    fun parts(kind: PathKind, stats: NetworkProfileBook.ConfigStats?, profile: NetworkProfileBook.Profile,
              conditions: NetworkConditions?, now: Long): Parts {
        val cond = conditions?.preference(kind) ?: 0.0
        val ownHistory = stats != null && (stats.successes + stats.connectFailures + stats.midSessionDeaths) > 0
        val kindStats = profile.kinds[kind.code]
        val prior = kindPrior(kindStats, now) * if (ownHistory) 0.5 else 1.0
        val all = profile.kinds.values.sumOf { it.attempts }
        val explore = if (cond < 0.0 || ownHistory) 0.0 else explore(kindStats?.attempts ?: 0, all)
        return Parts(cond, prior, uploadTerm(stats, now), explore)
    }

    /** The Autopilot's bonus for one config, in [PathScorer] points (see the type comment). */
    fun bonus(kind: PathKind, stats: NetworkProfileBook.ConfigStats?, profile: NetworkProfileBook.Profile,
              conditions: NetworkConditions?, now: Long): Double = parts(kind, stats, profile, conditions, now).total

    /**
     * [items] in a stable order where only a strong Autopilot signal moves a config: bonuses are bucketed by
     * [bucket] points, so the caller's own order (speeds, LAB results, intel) decides within a bucket. Pure.
     */
    fun <T> reorder(items: List<T>, bonus: (T) -> Double, bucket: Double = 10.0): List<T> =
        items.withIndex().sortedWith(compareByDescending<IndexedValue<T>> { Math.floor(bonus(it.value) / bucket) }
            .thenBy { it.index }).map { it.value }
}
