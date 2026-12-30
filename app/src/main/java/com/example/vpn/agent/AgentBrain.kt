package com.example.vpn.agent

import com.example.vpn.autopilot.NetworkConditions
import org.json.JSONArray
import org.json.JSONObject

/**
 * The on-device agent ("دستیار هوشمند"): the pure core that ties the experience journal, the bandit policy, the
 * self-healer, the parameter tuner and the self-upgrade together. No Android, no network, no cloud model: everything runs
 * on the phone, because when the VPN is down there is no internet to ask anything.
 *
 * Flow:
 * - the app reports what happens ([onConditions], [onOutcome], [onThroughput], [onUpload], [onSwitch], [onSetting],
 *   [onSubscription]); every report is appended to the journal (never deleted) and, for outcomes, teaches the policy;
 * - the Autopilot asks [advice] for each config while it ranks (points within ±[PolicyParams.maxPoints]);
 * - [heal] looks at a [HealthSnapshot], decides repairs and runs them through the app's [AgentActionHost];
 * - [maintain] tunes parameters, tries a policy upgrade, archives old rows when the store is past its cap.
 *
 * Thread-safe (synchronized); the app calls it from one background executor.
 */
class AgentBrain(
    private val store: JournalStore,
    private val archiver: JournalArchiver? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    rnd: java.util.Random = java.util.Random(),
    private val newUid: () -> String = { AgentEvent.newUid() }
) {
    val policy = AgentPolicy(rnd = rnd)
    private val healer = SelfHealer()
    private val upgrader = PolicyUpgrader()

    /** Derived per network × arm statistics (rebuildable from the journal at any time: [rebuildAggregates]). */
    data class ArmStat(val attempts: Int = 0, val successes: Int = 0, val deaths: Int = 0, val kbpsSum: Long = 0, val kbpsN: Int = 0, val lastAt: Long = 0) {
        val avgKbps: Long? get() = if (kbpsN == 0) null else kbpsSum / kbpsN
    }

    data class HealRecord(val at: Long, val action: HealAction, val result: String, val done: Boolean)

    private val aggregates = LinkedHashMap<String, ArmStat>()        // "network|arm"
    private val armOf = LinkedHashMap<String, String>()              // config fingerprint -> arm key (LRU)
    private val quarantine = LinkedHashMap<String, Long>()           // fingerprint -> until
    private val conditions = LinkedHashMap<String, NetworkConditions>()
    private val tunables = LinkedHashMap<String, AgentTunables>()
    private val heals = ArrayDeque<HealRecord>()
    private val policyHistory = ArrayDeque<JSONObject>()
    private var resilientUntil = HashMap<String, Long>()
    private var appended = 0L
    private var outcomesSinceUpgrade = 0
    private var lastUpgradeAt = 0L
    private var lastArchive: JournalArchiver.Result? = null
    var lastError: String? = null; private set

    // ---------------------------------------------------------------- reports from the app

    @Synchronized
    fun onConditions(network: String, c: NetworkConditions) {
        if (network.isBlank()) return
        conditions.remove(network); conditions[network] = c
        while (conditions.size > 64) conditions.remove(conditions.keys.first())
        val ctx = AgentContext.of(network, c, clock())
        append(AgentEvent.Type.PROBE, network, reason = c.severity.word, detail = JSONObject()
            .put("udp", c.udp.name).put("cf", c.cloudflare.name).put("sni", c.sniFiltered.name).put("dns", c.dnsPoisoned.name)
            .put("intlOk", c.internationalOk ?: -1).put("intlTried", c.internationalTried ?: -1).put("dom", c.domesticReachable.name)
            .put("doh", JSONArray(c.dohReachable)).put("dohMeasured", c.dohMeasured)
            .put("rttDom", c.domesticRttMs ?: -1).put("rttIntl", c.internationalRttMs ?: -1).put("mtu", c.linkMtu ?: -1))
        append(AgentEvent.Type.FINGERPRINT, network, reason = c.transport,
            detail = JSONObject().put("hour", ctx.hourBucket).put("x", JSONArray(ctx.features.toList())))
    }

    /** The Autopilot ranked [fingerprint] as [arm]: later outcomes of that config are learned under that arm. */
    @Synchronized
    fun registerArm(fingerprint: String, arm: AgentArm) {
        if (fingerprint.isBlank()) return
        armOf.remove(fingerprint); armOf[fingerprint] = arm.key
        while (armOf.size > MAX_ARMS_OF) armOf.remove(armOf.keys.first())
    }

    enum class Outcome { SUCCESS, FAILURE, DEATH }

    /**
     * One connection outcome ([NetworkProfileBook][com.example.vpn.netaware.NetworkProfileBook] records it at the same
     * time): journalled with the context of the network at that moment, and learned.
     */
    @Synchronized
    fun onOutcome(network: String, fingerprint: String, kindCode: String?, outcome: Outcome, timeToTrafficMs: Long? = null,
                  latencyMs: Long? = null, sessionMs: Long? = null, bytes: Long? = null) {
        if (network.isBlank()) return
        val now = clock()
        val arm = armFor(fingerprint, kindCode)
        val reward = when (outcome) { Outcome.SUCCESS -> AgentReward.of(true, null, timeToTrafficMs); else -> 0.0 }
        val ctx = context(network, now)
        val type = if (outcome == Outcome.DEATH) AgentEvent.Type.DEATH else AgentEvent.Type.CONNECT_RESULT
        val detail = JSONObject().put("rw", reward).put("x", JSONArray(ctx.features.toList()))
        timeToTrafficMs?.let { detail.put("ttf", it) }
        sessionMs?.let { detail.put("session", it) }
        bytes?.let { detail.put("bytes", it) }
        append(type, network, arm.key, fingerprint, ok = outcome == Outcome.SUCCESS, latencyMs = latencyMs, detail = detail)
        if (outcome == Outcome.SUCCESS) quarantine.remove(fingerprint)
        learn(ctx, arm, reward, now, death = outcome == Outcome.DEATH, weight = 1.0)
        bump(network, arm.key, now) { s ->
            s.copy(attempts = s.attempts + 1, successes = s.successes + if (outcome == Outcome.SUCCESS) 1 else 0,
                deaths = s.deaths + if (outcome == Outcome.DEATH) 1 else 0)
        }
    }

    @Synchronized
    fun onThroughput(network: String, fingerprint: String, kbps: Long) {
        if (network.isBlank()) return
        val now = clock()
        val arm = armFor(fingerprint, null)
        val reward = AgentReward.of(true, kbps)
        val ctx = context(network, now)
        append(AgentEvent.Type.THROUGHPUT, network, arm.key, fingerprint, ok = kbps >= AgentReward.FLOOR_KBPS, kbps = kbps,
            detail = JSONObject().put("rw", reward).put("w", 0.5).put("x", JSONArray(ctx.features.toList())))
        learn(ctx, arm, reward, now, death = false, weight = 0.5)
        bump(network, arm.key, now) { it.copy(kbpsSum = it.kbpsSum + kbps, kbpsN = it.kbpsN + 1) }
    }

    @Synchronized
    fun onUpload(network: String, fingerprint: String, ok: Boolean) {
        if (network.isBlank()) return
        val now = clock()
        val arm = armFor(fingerprint, null)
        val reward = if (ok) 0.7 else 0.0
        val ctx = context(network, now)
        append(AgentEvent.Type.UPLOAD, network, arm.key, fingerprint, ok = ok,
            detail = JSONObject().put("rw", reward).put("w", 0.5).put("x", JSONArray(ctx.features.toList())))
        learn(ctx, arm, reward, now, death = false, weight = 0.5)
    }

    @Synchronized
    fun onSwitch(network: String, from: String?, to: String, result: String, why: String) =
        append(AgentEvent.Type.SWITCH, network, armOf[to], to, ok = result == "swapped", reason = why,
            detail = JSONObject().put("from", from ?: "").put("result", result))

    /** A clean IP, Cloudflare front, DoH resolver, fragment / SNI / MTU / mux setting was tried ([ok]) or kept. */
    @Synchronized
    fun onSetting(network: String, what: String, value: String, ok: Boolean?, config: String? = null) =
        append(AgentEvent.Type.SETTING, network, config?.let { armOf[it] }, config, ok = ok, reason = what, detail = JSONObject().put("value", value))

    @Synchronized
    fun onSubscription(ok: Boolean, found: Int?, why: String?) =
        append(AgentEvent.Type.SUBSCRIPTION, "", ok = ok, reason = why, detail = JSONObject().put("found", found ?: -1))

    @Synchronized
    fun note(text: String) = append(AgentEvent.Type.NOTE, "", reason = text)

    // ---------------------------------------------------------------- advice

    /** Score points for [fingerprint] (arm [arm]) on [network]; registers the arm. [conditionsPreference]: the Autopilot's own. */
    @Synchronized
    fun advice(network: String, fingerprint: String, arm: AgentArm, conditionsPreference: Double = 0.0): Double {
        registerArm(fingerprint, arm)
        val now = clock()
        val q = (quarantine[fingerprint] ?: 0L) > now
        var pts = policy.advice(context(network, now), arm, now, conditionsPreference, q)
        if ((resilientUntil[network] ?: 0L) > now && arm.kind in RESILIENT_KINDS) pts = maxOf(pts, policy.params.maxPoints / 2)
        return pts
    }

    @Synchronized
    fun quarantined(fingerprint: String): Boolean = (quarantine[fingerprint] ?: 0L) > clock()

    @Synchronized
    fun tunables(network: String): AgentTunables = tunables[network] ?: AgentTunables()

    // ---------------------------------------------------------------- healing

    /** Plans repairs for [snapshot] and runs them through [host]; returns what happened. */
    fun heal(snapshot: HealthSnapshot, host: AgentActionHost?): List<HealRecord> {
        val actions = synchronized(this) { healer.plan(snapshot) }
        val done = mutableListOf<HealRecord>()
        actions.forEach { a ->
            // Internal repairs first; the rest go to the app (outside the lock: they may take a moment).
            val result: String? = when (a.kind) {
                HealAction.Kind.QUARANTINE_CONFIG -> synchronized(this) {
                    a.target?.let { quarantine[it] = snapshot.now + SelfHealer.QUARANTINE_MS }; "quarantined for 24 h (config kept)"
                }
                HealAction.Kind.PREFER_RESILIENT -> synchronized(this) {
                    resilientUntil[snapshot.network] = snapshot.now + 10 * 60 * 1000L; "relay / engines / DNS tunnel preferred for 10 min"
                }
                HealAction.Kind.REBUILD_AGGREGATES -> "rebuilt from ${rebuildAggregates()} events"
                else -> if (host != null && (a.capability == null || host.available(a.capability)))
                    runCatching { host.run(a) }.getOrElse { "failed: ${it.javaClass.simpleName}" } else null
            }
            val rec = HealRecord(snapshot.now, a, result ?: "advised (capability not available here)", result != null)
            synchronized(this) {
                healer.commit(a, snapshot.now)
                heals.addLast(rec); while (heals.size > MAX_HEALS) heals.removeFirst()
                append(AgentEvent.Type.HEAL, snapshot.network, config = a.target?.takeIf { a.kind == HealAction.Kind.QUARANTINE_CONFIG },
                    ok = rec.done, reason = "${a.kind.name}: ${a.why}", detail = JSONObject().put("result", rec.result).put("target", a.target ?: ""))
                if (a.capability != null) append(AgentEvent.Type.ACTION, snapshot.network, ok = rec.done, reason = a.capability.code)
            }
            done += rec
        }
        return done
    }

    /**
     * [base] completed with what the journal knows: per-config failure streaks (for the dead-config rule; [pinned]
     * fingerprints are marked so they are never quarantined), CDN failures this hour and the kinds that failed here in
     * the last 10 minutes.
     */
    @Synchronized
    fun withJournalHealth(base: HealthSnapshot, pinned: Set<String> = emptySet()): HealthSnapshot {
        val now = base.now
        val rows = store.recent(HEALTH_WINDOW).filter { it.type == AgentEvent.Type.CONNECT_RESULT || it.type == AgentEvent.Type.DEATH }
        val configs = rows.filter { it.config != null }.groupBy { it.config!! }.map { (fp, list) ->
            val streak = list.takeWhile { it.ok != true }        // newest first
            ConfigHealth(fp, streak.size, streak.map { it.network }.distinct().size,
                list.firstOrNull { it.ok == true }?.at ?: 0L, pinned = fp in pinned)
        }.filter { it.consecutiveFailures > 0 }
        val here = rows.filter { it.network == base.network }
        val hour = here.filter { now - it.at in 0 until SelfHealer.HOUR_MS }
        val cdn = hour.count { it.ok != true && (it.arm?.startsWith("cdn-tls") == true || it.arm?.startsWith("ech-cdn") == true) }
        val tenMin = here.filter { now - it.at in 0 until 10 * 60 * 1000L }
        val failedKinds = tenMin.filter { it.ok != true }.mapNotNull { it.arm?.substringBefore('/')?.substringBefore('+') }.distinct().size
        return base.copy(configs = base.configs + configs, cdnFailuresLastHour = maxOf(base.cdnFailuresLastHour, cdn),
            kindsFailedRecently = maxOf(base.kindsFailedRecently, failedKinds),
            anySuccessRecently = base.anySuccessRecently && (tenMin.isEmpty() || tenMin.any { it.ok == true }))
    }

    // ---------------------------------------------------------------- maintenance

    /** Tunes [network]'s parameters, tries a policy upgrade when due, archives when the store is past its cap. */
    @Synchronized
    fun maintain(network: String?) {
        val now = clock()
        if (!network.isNullOrBlank()) tune(network, now)
        if (outcomesSinceUpgrade >= UPGRADE_EVERY_OUTCOMES || (now - lastUpgradeAt >= UPGRADE_EVERY_MS && outcomesSinceUpgrade > 0)) upgrade(now)
        archiver?.let { a ->
            val r = runCatching { a.archiveIfNeeded(store) }.getOrElse { JournalArchiver.Result(0, 0, it.javaClass.simpleName) }
            if (r.segmentsWritten > 0 || r.error != null) {
                lastArchive = r
                append(AgentEvent.Type.NOTE, "", reason = "archive: ${r.segmentsWritten} segment(s), ${r.rowsMoved} rows" +
                    (r.error?.let { " ($it)" } ?: ""))
            }
        }
    }

    private fun tune(network: String, now: Long) {
        val rows = store.recent(TUNE_WINDOW).filter { it.network == network && now - it.at <= DAY_MS }
        val results = rows.filter { it.type == AgentEvent.Type.CONNECT_RESULT }
        val deaths = rows.count { it.type == AgentEvent.Type.DEATH }
        val first = rows.minOfOrNull { it.at } ?: now
        val observed = ParameterTuner.Observed(results.size, results.count { it.ok == false }, deaths,
            ((now - first) / 3_600_000.0).coerceAtLeast(1.0), results.count { it.ok == true })
        val cur = tunables(network)
        val next = ParameterTuner.tune(cur, observed)
        if (next != cur) {
            tunables.remove(network); tunables[network] = next
            while (tunables.size > 64) tunables.remove(tunables.keys.first())
            append(AgentEvent.Type.TUNE, network, reason = "race width ${cur.raceWidth}→${next.raceWidth}, standby ${cur.standbyRefreshMs / 1000}→${next.standbyRefreshMs / 1000} s",
                detail = next.toJson())
        }
    }

    private fun upgrade(now: Long) {
        lastUpgradeAt = now
        outcomesSinceUpgrade = 0
        val samples = replaySamples(UPGRADE_SAMPLES)
        val d = upgrader.propose(policy.params, samples) ?: return
        adopt(d.params, d.reason, d.brier)
    }

    private fun adopt(params: PolicyParams, reason: String, brier: Double?) {
        val old = policy.params
        policy.params = params.clamp()
        val rec = JSONObject().put("at", clock()).put("from", old.toJson()).put("to", policy.params.toJson()).put("why", reason)
        brier?.let { rec.put("brier", it) }
        policyHistory.addLast(rec); while (policyHistory.size > 20) policyHistory.removeFirst()
        append(AgentEvent.Type.POLICY, "", reason = "v${old.version}→v${policy.params.version}: $reason", detail = rec)
    }

    /** Recent outcome rows as replay samples, oldest first. */
    fun replaySamples(limit: Int): List<PolicyUpgrader.Sample> = store.recent(limit * 2)
        .filter { it.type in OUTCOME_TYPES && it.arm != null && it.detail != null }
        .take(limit).reversed()
        .mapNotNull { e ->
            runCatching {
                val d = JSONObject(e.detail!!)
                val x = d.getJSONArray("x")
                if (x.length() != AgentContext.DIM) return@runCatching null
                PolicyUpgrader.Sample(e.network, AgentArm.parse(e.arm!!), DoubleArray(AgentContext.DIM) { x.getDouble(it) },
                    d.optDouble("rw", 0.0), e.at, e.type == AgentEvent.Type.DEATH)
            }.getOrNull()
        }

    /**
     * Recomputes the per network × arm statistics and the policy's posteriors from every raw event (hot store and archive
     * segments). Nothing is deleted; this is how the derived tables are compacted and healed. Returns events read.
     */
    @Synchronized
    fun rebuildAggregates(): Long {
        aggregates.clear()
        policy.reset()
        var n = 0L
        val each: (AgentEvent) -> Unit = { e -> n++; replayInto(e) }
        archiver?.readSegments(each)
        var after = 0L
        while (true) {
            val batch = store.scan(after, 2_000)
            if (batch.isEmpty()) break
            batch.forEach(each)
            after = batch.last().seq
        }
        return n
    }

    private fun replayInto(e: AgentEvent) {
        val armKey = e.arm ?: return
        if (e.type !in OUTCOME_TYPES) return
        val d = runCatching { JSONObject(e.detail ?: "{}") }.getOrNull() ?: JSONObject()
        val x = d.optJSONArray("x")
        val features = if (x != null && x.length() == AgentContext.DIM) DoubleArray(AgentContext.DIM) { x.getDouble(it) }
            else AgentContext.of(e.network, null, e.at).features
        val arm = AgentArm.parse(armKey)
        policy.learn(AgentContext(e.network, features, 0), arm, d.optDouble("rw", 0.0), e.at, e.type == AgentEvent.Type.DEATH, d.optDouble("w", 1.0))
        when (e.type) {
            AgentEvent.Type.CONNECT_RESULT, AgentEvent.Type.DEATH -> bump(e.network, armKey, e.at) { s ->
                s.copy(attempts = s.attempts + 1, successes = s.successes + if (e.ok == true) 1 else 0,
                    deaths = s.deaths + if (e.type == AgentEvent.Type.DEATH) 1 else 0)
            }
            AgentEvent.Type.THROUGHPUT -> e.kbps?.let { k -> bump(e.network, armKey, e.at) { it.copy(kbpsSum = it.kbpsSum + k, kbpsN = it.kbpsN + 1) } }
            else -> Unit
        }
    }

    // ---------------------------------------------------------------- status, state

    data class NetworkLine(val network: String, val bestArm: String?, val bestRate: Double?, val attempts: Int, val avgKbps: Long?)

    data class Status(
        val eventsHot: Long, val eventsAppended: Long, val hotBytes: Long, val archivedBytes: Long, val archivedSegments: Int,
        val networks: List<NetworkLine>, val heals: List<HealRecord>, val policyVersion: Int, val exploration: Double,
        val quarantined: Int, val lastError: String?
    )

    @Synchronized
    fun status(): Status {
        val now = clock()
        val nets = (aggregates.keys.map { it.substringBefore('|') } + policy.thompson.networks()).distinct()
        val lines = nets.map { n ->
            val best = policy.best(n, now)
            val stats = aggregates.filterKeys { it.startsWith("$n|") }.values
            val kb = stats.filter { it.kbpsN > 0 }
            NetworkLine(n, best?.first, best?.second, stats.sumOf { it.attempts },
                if (kb.isEmpty()) null else kb.sumOf { it.kbpsSum } / kb.sumOf { it.kbpsN })
        }.sortedByDescending { it.attempts }
        return Status(runCatching { store.count() }.getOrDefault(-1), appended, runCatching { store.sizeBytes() }.getOrDefault(-1),
            archiver?.archivedBytes() ?: 0, archiver?.segments()?.size ?: 0, lines, heals.toList().asReversed(),
            policy.params.version, policy.params.exploration, quarantine.count { it.value > now }, lastError)
    }

    @Synchronized
    fun aggregate(network: String, arm: String): ArmStat? = aggregates["$network|$arm"]

    @Synchronized
    fun stateJson(): JSONObject = JSONObject()
        .put("schema", 1)
        .put("policy", policy.toJson())
        .put("healer", healer.toJson())
        .put("armOf", JSONObject(armOf as Map<*, *>))
        .put("quarantine", JSONObject(quarantine as Map<*, *>))
        .put("tunables", JSONObject().also { o -> tunables.forEach { (k, v) -> o.put(k, v.toJson()) } })
        .put("agg", JSONObject().also { o -> aggregates.forEach { (k, s) ->
            o.put(k, JSONArray().put(s.attempts).put(s.successes).put(s.deaths).put(s.kbpsSum).put(s.kbpsN).put(s.lastAt)) } })
        .put("history", JSONArray(policyHistory.toList()))
        .put("appended", appended)
        .put("sinceUpgrade", outcomesSinceUpgrade).put("lastUpgradeAt", lastUpgradeAt)

    @Synchronized
    fun loadState(o: JSONObject?) {
        o ?: return
        runCatching {
            policy.load(o.optJSONObject("policy"))
            healer.load(o.optJSONObject("healer"))
            o.optJSONObject("armOf")?.let { j -> j.keys().forEach { armOf[it] = j.getString(it) } }
            o.optJSONObject("quarantine")?.let { j -> j.keys().forEach { quarantine[it] = j.getLong(it) } }
            o.optJSONObject("tunables")?.let { j -> j.keys().forEach { tunables[it] = AgentTunables.fromJson(j.getJSONObject(it)) } }
            o.optJSONObject("agg")?.let { j -> j.keys().forEach { k -> val a = j.getJSONArray(k)
                aggregates[k] = ArmStat(a.getInt(0), a.getInt(1), a.getInt(2), a.getLong(3), a.getInt(4), a.getLong(5)) } }
            o.optJSONArray("history")?.let { h -> for (i in 0 until h.length()) policyHistory.addLast(h.getJSONObject(i)) }
            appended = o.optLong("appended")
            outcomesSinceUpgrade = o.optInt("sinceUpgrade")
            lastUpgradeAt = o.optLong("lastUpgradeAt")
        }.onFailure { lastError = "state unreadable: ${it.javaClass.simpleName}" }
    }

    /**
     * Merges events from a backup: each event not already known (by uid) is appended; nothing is replaced or removed.
     * Returns how many were new. Call [rebuildAggregates] afterwards to learn from them.
     */
    @Synchronized
    fun import(events: Sequence<AgentEvent>): Int {
        var added = 0
        events.forEach { e -> if (!store.contains(e.uid)) { store.append(e.copy(seq = 0)); added++; appended++ } }
        append(AgentEvent.Type.NOTE, "", reason = "imported $added event(s) from a backup")
        return added
    }

    // ---------------------------------------------------------------- internals

    private fun armFor(fingerprint: String, kindCode: String?): AgentArm =
        armOf[fingerprint]?.let { AgentArm.parse(it) }?.takeIf { kindCode == null || it.kind == kindCode }
            ?: AgentArm(kindCode ?: armOf[fingerprint]?.let { AgentArm.parse(it).kind } ?: "other")

    private fun context(network: String, now: Long): AgentContext {
        val c = conditions[network]?.takeIf { now - it.measuredAt in 0 until CONDITIONS_FRESH_MS }
        return AgentContext.of(network, c, now)
    }

    private fun learn(ctx: AgentContext, arm: AgentArm, reward: Double, now: Long, death: Boolean, weight: Double) {
        val before = policy.estimate(ctx, arm, now, sample = false).mean
        policy.learn(ctx, arm, reward, now, death, weight)
        outcomesSinceUpgrade++
        upgrader.observe(before, reward, policy.params)?.let { back -> adopt(back, "rollback: live predictions worse than the replay promised", null) }
    }

    private fun bump(network: String, arm: String, at: Long, change: (ArmStat) -> ArmStat) {
        val k = "$network|$arm"
        val cur = aggregates.remove(k) ?: ArmStat()
        aggregates[k] = change(cur).copy(lastAt = maxOf(cur.lastAt, at))
        while (aggregates.size > MAX_AGGREGATES) aggregates.remove(aggregates.keys.first())
    }

    private fun append(type: AgentEvent.Type, network: String, arm: String? = null, config: String? = null, ok: Boolean? = null,
                       kbps: Long? = null, latencyMs: Long? = null, reason: String? = null, detail: JSONObject? = null) {
        runCatching {
            store.append(AgentEvent(newUid(), clock(), type, network, arm, config, ok, kbps, latencyMs, reason, detail?.toString()))
            appended++
        }.onFailure { lastError = "journal write failed: ${it.javaClass.simpleName}" }
    }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val CONDITIONS_FRESH_MS = 30L * 60 * 1000
        const val MAX_ARMS_OF = 4_096
        const val MAX_HEALS = 50
        /** Derived cells only (the journal keeps everything); rebuildable. */
        const val MAX_AGGREGATES = 20_000
        const val TUNE_WINDOW = 1_000
        const val HEALTH_WINDOW = 3_000
        const val UPGRADE_EVERY_OUTCOMES = 100
        const val UPGRADE_EVERY_MS = 6L * 60 * 60 * 1000
        const val UPGRADE_SAMPLES = 1_500
        val OUTCOME_TYPES = setOf(AgentEvent.Type.CONNECT_RESULT, AgentEvent.Type.DEATH, AgentEvent.Type.THROUGHPUT, AgentEvent.Type.UPLOAD)
        val RESILIENT_KINDS = setOf("relay", "reverse", "engine", "dns")
    }
}
