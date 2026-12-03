package com.drfxai.maximus.core.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The Windows port of the Android Psiphon ladder (app/.../sidecar/PsiphonRegions.kt: PsiphonRegionPlan and
 * PsiphonRegionRun), same rules and numbers:
 *
 *  - a region the user fixed is kept for the whole budget, and the start stops at once when Psiphon reports it
 *    unavailable (it is never switched silently);
 *  - on automatic (empty), regions that worked fastest on this network go first, each with a bounded budget, then any
 *    region; an any-region start that lists its regions but dials nothing for [ANY_STALL_MS] is cut and Psiphon's
 *    CDN-fronted meek protocols follow (the CDN edge, not a Psiphon server address, is what the network sees), then
 *    available regions over TCP only;
 *  - where direct Psiphon failed on this network recently, the CDN-fronted step leads ([initial] frontedFirst).
 *
 * Real-PC tests (2026-12-03, two filtered networks): the Windows build made one 95 s start and its failure named 1-7
 * dialed servers, while Android's ladder dialed ~35 servers in about the same time. Every restart of a step draws a
 * fresh candidate set. Pure.
 */
object PsiphonRegionPlan {
    const val TOTAL_AUTO_MS = 95_000L
    const val REGION_STEP_MS = 25_000L
    const val ANY_MIN_MS = 45_000L
    const val ANY_STALL_MS = 40_000L
    const val MIN_STEP_MS = 12_000L
    const val MAX_REMEMBERED = 2
    const val MAX_ROTATION = 2
    const val FRONTED_FIRST_MS = 30_000L

    /** Order of concrete regions when nothing is remembered (European exits usually answered fastest on the filtered networks tested). */
    val PRIOR = listOf("DE", "NL", "FR", "GB", "FI", "SE", "AT", "CH", "CA", "US")

    data class Step(val region: String, val budgetMs: Long, val why: String, val tcpOnly: Boolean = false, val fronted: Boolean = false) {
        val any: Boolean get() = region.isEmpty()
        /** "any", "DE (TCP only)", "any (CDN-fronted meek)". */
        val label: String get() = region.ifEmpty { "any" } + (if (tcpOnly) " (TCP only)" else "") + (if (fronted) " (CDN-fronted meek)" else "")
    }

    fun initial(userRegion: String, remembered: List<String>, totalMs: Long = TOTAL_AUTO_MS, avoid: Set<String> = emptySet(),
                knownAvailable: List<String> = emptyList(), frontedFirst: Boolean = false): List<Step> {
        val fixed = userRegion.trim().uppercase()
        if (fixed.isNotEmpty()) return listOf(Step(fixed, totalMs, "region chosen in settings"))
        if (frontedFirst && totalMs >= FRONTED_FIRST_MS + ANY_MIN_MS) {
            val rest = initial(userRegion, remembered, totalMs - FRONTED_FIRST_MS, avoid, knownAvailable, frontedFirst = false)
            return listOf(Step("", FRONTED_FIRST_MS, "CDN-fronted meek first: direct Psiphon failed on this network recently", fronted = true)) + rest
        }
        val avoided = avoid.map { it.trim().uppercase() }.toSet()
        val room = maxOf(0L, totalMs - ANY_MIN_MS)
        val slots = minOf(MAX_REMEMBERED, (room / REGION_STEP_MS).toInt())
        val regions = remembered.map { it.trim().uppercase() }.filter { REGION.matches(it) && it !in avoided }.distinct().take(slots)
        var steps = regions.map { Step(it, REGION_STEP_MS, "fastest region measured on this network") }
        if (steps.isEmpty() && avoided.isNotEmpty() && slots > 0) {
            val listed = knownAvailable.map { it.trim().uppercase() }.filter { REGION.matches(it) }.toSet()
            (PRIOR + listed.sorted()).firstOrNull { it in listed && it !in avoided }?.let {
                steps = listOf(Step(it, REGION_STEP_MS, "another region: ${avoided.sorted().joinToString(",")} stopped carrying traffic"))
            }
        }
        return steps + Step("", totalMs - steps.sumOf { it.budgetMs }, "any region")
    }

    /** Any region stayed silent: the CDN-fronted step, then available regions over TCP only, inside [leftMs]. */
    fun rotation(available: List<String>, tried: Set<String>, remembered: List<String>, leftMs: Long, frontedTried: Boolean = false): List<Step> {
        if (leftMs < MIN_STEP_MS) return emptyList()
        val listed = available.map { it.trim().uppercase() }.filter { REGION.matches(it) }.toSet()
        val order = (remembered.map { it.uppercase() } + PRIOR + listed.sorted()).filter { it in listed && it !in tried }.distinct()
        val count = if (frontedTried) minOf(MAX_ROTATION, order.size, (leftMs / MIN_STEP_MS).toInt())
            else minOf(MAX_ROTATION, order.size + 1, (leftMs / MIN_STEP_MS).toInt())
        if (count <= 0) return emptyList()
        val each = minOf(REGION_STEP_MS, leftMs / count)
        if (frontedTried) return order.take(count).mapIndexed { i, r ->
            if (i == 0) Step(r, each, "available region; any region stayed silent")
            else Step(r, each, "available region over TCP only; any region stayed silent", tcpOnly = true)
        }
        return listOf(Step("", each, "CDN-fronted meek protocols on any region; any region stayed silent", fronted = true)) +
            order.take(count - 1).map { r -> Step(r, each, "available region over TCP only; any region stayed silent", tcpOnly = true) }
    }

    fun unavailable(region: String, available: List<String>?): Boolean =
        region.isNotEmpty() && !available.isNullOrEmpty() && available.none { it.equals(region, ignoreCase = true) }

    /** Any region listed a non-empty region list but dialed no server for [ANY_STALL_MS]. */
    fun anyStalled(elapsedMs: Long, stage: Int, availableSeen: Boolean): Boolean = availableSeen && stage < 2 && elapsedMs >= ANY_STALL_MS

    fun unavailableMessage(region: String, available: List<String>): String =
        "Psiphon has no usable servers for region $region on this network right now (available: " +
            available.sorted().take(24).joinToString(", ") + "). Pick one of those, or Automatic, in Settings."

    private val REGION = Regex("^[A-Z]{2}$")
}

/**
 * Runs [PsiphonRegionPlan]: one Psiphon start per step, cut when Psiphon reports the step's region unavailable or (any
 * region) stays silent after listing its regions, then the rotation, until a tunnel is up or the budget is used.
 */
class PsiphonRegionRun(private val clock: () -> Long = System::currentTimeMillis) {
    interface Start {
        /** True when the tunnel came up within [timeoutMs]; false on timeout, exit, or when [giveUp] said so. */
        fun await(timeoutMs: Long, giveUp: () -> Boolean): Boolean
        fun available(): List<String>?
        fun stage(): Int
        fun connectedRegion(): String?
        fun stop()
    }

    data class Attempt(val step: PsiphonRegionPlan.Step, val ready: Boolean, val elapsedMs: Long, val available: List<String>?,
                       val stage: Int, val connectedRegion: String?) {
        val region: String get() = connectedRegion ?: step.region
    }

    data class Outcome<S : Start>(val ready: S?, val last: S?, val attempts: List<Attempt>, val failure: String?, val cancelled: Boolean = false) {
        val winner: Attempt? get() = attempts.lastOrNull()?.takeIf { it.ready }
    }

    fun <S : Start> run(userRegion: String, remembered: List<String>, totalMs: Long, launch: (PsiphonRegionPlan.Step) -> S?,
                        cancelled: () -> Boolean = { false }, avoid: Set<String> = emptySet(),
                        knownAvailable: List<String> = emptyList(), frontedFirst: Boolean = false): Outcome<S> {
        val fixed = userRegion.trim().uppercase()
        val steps = ArrayDeque(PsiphonRegionPlan.initial(fixed, remembered, totalMs, avoid, knownAvailable, frontedFirst))
        val startedAt = clock()
        val tried = avoid.map { it.trim().uppercase() }.toMutableSet()
        val attempts = mutableListOf<Attempt>()
        var rotated = false
        var last: S? = null
        while (steps.isNotEmpty()) {
            if (cancelled()) return Outcome(null, last, attempts, null, cancelled = true)
            val step = steps.removeFirst()
            val left = totalMs - (clock() - startedAt)
            if (attempts.isNotEmpty() && left < PsiphonRegionPlan.MIN_STEP_MS) break
            val budget = if (attempts.isEmpty()) minOf(step.budgetMs, totalMs) else minOf(step.budgetMs, left)
            val start = launch(step) ?: return Outcome(null, last, attempts, null, cancelled = true)
            last = start
            val stepStart = clock()
            val ready = start.await(budget) {
                PsiphonRegionPlan.unavailable(step.region, start.available()) ||
                    (step.any && !step.fronted && fixed.isEmpty() && !rotated &&
                        PsiphonRegionPlan.anyStalled(clock() - stepStart, start.stage(), !start.available().isNullOrEmpty()))
            }
            val attempt = Attempt(step, ready, clock() - stepStart, start.available(), start.stage(), start.connectedRegion())
            attempts += attempt
            if (ready) return Outcome(start, start, attempts, null)
            start.stop()
            if (cancelled()) return Outcome(null, start, attempts, null, cancelled = true)
            tried += step.region
            if (fixed.isNotEmpty() && PsiphonRegionPlan.unavailable(fixed, attempt.available))
                return Outcome(null, start, attempts, PsiphonRegionPlan.unavailableMessage(fixed, attempt.available.orEmpty()))
            if (step.any && !step.fronted && fixed.isEmpty() && !rotated && !attempt.available.isNullOrEmpty()) {
                rotated = true
                steps.addAll(PsiphonRegionPlan.rotation(attempt.available, tried, remembered, totalMs - (clock() - startedAt),
                    frontedTried = attempts.any { it.step.fronted }))
            }
        }
        return Outcome(null, last, attempts, null)
    }
}

/**
 * Reads a Psiphon-family engine's JSON notices as they arrive: the stage it reached (0 nothing, 1 region list in, 2 a
 * server dialed, 3 a server connected), the regions it lists, the region it connected to, and how many servers it dialed
 * by protocol over the WHOLE start (the failure summary used to count only the last 30 lines, so a start that dialed
 * dozens of servers read "dialed 1 server"). Only notice names, protocol names, counts and region codes are kept.
 */
class PsiphonNotices {
    @Volatile var stage: Int = 0; private set
    @Volatile var available: List<String>? = null; private set
    @Volatile var connectedRegion: String? = null; private set
    @Volatile var lastNotice: String? = null; private set
    @Volatile var connectedServers: Int = 0; private set
    private val dialed = java.util.concurrent.ConcurrentHashMap<String, Int>()

    val dials: Int get() = dialed.values.sum()
    fun dialsByProtocol(): Map<String, Int> = dialed.toMap()

    fun observe(line: String) {
        if (line.length > 32_768) return
        val start = line.indexOf('{')
        if (start < 0) return
        val notice = runCatching { json.parseToJsonElement(line.substring(start)) as? JsonObject }.getOrNull() ?: return
        val kind = (notice["noticeType"] as? JsonPrimitive)?.contentOrNull ?: return
        if (!NAME.matches(kind)) return
        val data = notice["data"] as? JsonObject ?: notice
        if (kind !in NOISE) lastNotice = kind
        when (kind) {
            "ConnectingServer" -> {
                val p = (data["protocol"] as? JsonPrimitive)?.contentOrNull?.takeIf { PROTOCOL.matches(it) } ?: "unknown"
                dialed.merge(p, 1) { a, b -> a + b }
                stage = maxOf(stage, 2)
            }
            "ConnectedServer" -> { connectedServers++; stage = maxOf(stage, 3) }
            "AvailableEgressRegions" -> {
                val list = (data["regions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase() }
                    ?.filter { REGION.matches(it) }?.distinct()
                if (list != null) { available = list; if (list.isNotEmpty()) stage = maxOf(stage, 1) }
            }
            "ConnectedServerRegion" -> (data["serverRegion"] as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
                ?.takeIf { REGION.matches(it) }?.let { connectedRegion = it }
        }
    }

    /** "dialed 35 server(s) (OSSH×20, FRONTED-MEEK-OSSH×15), none answered in time; last notice: ConnectingServer". */
    fun summary(): String = summarize(dialsByProtocol(), lastNotice)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val NAME = Regex("^[A-Za-z]{1,48}$")
        private val PROTOCOL = Regex("^[A-Z0-9-]{1,40}$")
        private val REGION = Regex("^[A-Z]{2}$")
        private val NOISE = setOf("NetworkID")

        fun summarize(byProtocol: Map<String, Int>, last: String?): String {
            val total = byProtocol.values.sum()
            if (total == 0 && last == null) return ""
            val sorted = byProtocol.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            return buildString {
                if (total > 0) {
                    append("dialed $total server(s)")
                    if (sorted.isNotEmpty()) append(sorted.take(6).joinToString(", ", " (", ")") { "${it.key}×${it.value}" })
                    append(", none answered in time")
                    if (last != null) append("; ")
                }
                if (last != null) append("last notice: $last")
            }.take(240)
        }
    }
}

/**
 * How each Psiphon egress region did on each network (hashed network key): how fast its tunnel came up and when it
 * last failed, plus when direct Psiphon last failed there (which makes the CDN-fronted step lead). Only two-letter
 * codes and times are kept; [ranked] orders the regions for [PsiphonRegionPlan.initial]. Same limits as Android's
 * PsiphonRegionBook.
 */
@Serializable
data class PsiphonRegionBook(
    val networks: Map<String, NetworkRegions> = emptyMap(),
) {
    @Serializable
    data class Sample(val readyMs: Long? = null, val at: Long = 0, val failedAt: Long? = null)

    @Serializable
    data class NetworkRegions(val regions: Map<String, Sample> = emptyMap(), val directFailedAt: Long? = null)

    fun ranked(network: String, now: Long): List<String> = networks[network]?.regions.orEmpty().filter { (_, s) ->
        s.readyMs != null && now - s.at in 0 until TTL_MS && (s.failedAt == null || s.failedAt < s.at || now - s.failedAt !in 0 until FAILURE_HOLD_MS)
    }.entries.sortedWith(compareBy<Map.Entry<String, Sample>> { it.value.readyMs ?: Long.MAX_VALUE }.thenByDescending { it.value.at }).map { it.key }

    /** Direct Psiphon failed on [network] within [FRONTED_FIRST_TTL_MS]. */
    fun directFailedRecently(network: String, now: Long): Boolean =
        networks[network]?.directFailedAt?.let { now - it in 0 until FRONTED_FIRST_TTL_MS } == true

    fun recordReady(network: String, region: String, readyMs: Long, now: Long): PsiphonRegionBook =
        update(network, now) { n -> region.code()?.let { c -> n.copy(regions = n.regions + (c to Sample(readyMs, now, null)), directFailedAt = null) } ?: n.copy(directFailedAt = null) }

    fun recordRegionFailure(network: String, region: String, now: Long): PsiphonRegionBook =
        update(network, now) { n -> region.code()?.let { c -> n.copy(regions = n.regions + (c to (n.regions[c] ?: Sample(at = now)).copy(failedAt = now))) } ?: n }

    fun recordDirectFailure(network: String, now: Long): PsiphonRegionBook = update(network, now) { it.copy(directFailedAt = now) }

    private fun String.code(): String? = trim().uppercase().takeIf { Regex("^[A-Z]{2}$").matches(it) }

    private fun update(network: String, now: Long, change: (NetworkRegions) -> NetworkRegions): PsiphonRegionBook {
        if (network.isBlank()) return this
        val changed = change(networks[network] ?: NetworkRegions())
        val trimmed = changed.copy(regions = changed.regions.filter { now - maxOf(it.value.at, it.value.failedAt ?: 0) in 0 until TTL_MS }
            .entries.sortedByDescending { it.value.at }.take(MAX_PER_NETWORK).associate { it.key to it.value })
        val all = (networks + (network to trimmed)).filter { (_, n) -> n.regions.isNotEmpty() || n.directFailedAt != null }
        val newest = all.entries.sortedByDescending { e -> maxOf(e.value.directFailedAt ?: 0, e.value.regions.values.maxOfOrNull { it.at } ?: 0) }
            .take(MAX_NETWORKS).associate { it.key to it.value }
        return PsiphonRegionBook(newest)
    }

    companion object {
        const val TTL_MS = 3 * 24 * 60 * 60_000L
        const val FAILURE_HOLD_MS = 60 * 60_000L
        /** Android PsiphonChainMemory keeps "direct failed here" for a day. */
        const val FRONTED_FIRST_TTL_MS = 24 * 60 * 60_000L
        const val MAX_PER_NETWORK = 12
        const val MAX_NETWORKS = 8
    }
}
