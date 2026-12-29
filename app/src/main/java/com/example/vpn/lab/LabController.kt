package com.example.vpn.lab

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import com.example.data.model.ConnectionStatus
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.RayVpnService
import com.example.vpn.connectivity.DerivedRecoveryCandidate
import com.example.vpn.connectivity.RecoveryLedger
import com.example.vpn.connectivity.RecoveryProfiles
import com.example.vpn.connectivity.RecoverySecurityGate
import com.example.vpn.connectivity.BpbRecoveryEngine
import com.example.vpn.connectivity.DnsEvidenceKind
import com.example.vpn.connectivity.DnsEvidenceStatus
import com.example.vpn.connectivity.MeasurementType
import com.example.vpn.connectivity.EndpointScoringEngine
import com.example.vpn.diagnostics.FailureStage
import com.example.vpn.smart.NetworkCapabilityDetector
import com.example.vpn.smart.NetworkCapabilityProfile
import com.example.vpn.smart.NetworkKey
import com.example.vpn.sidecar.MihomoSidecar
import com.example.vpn.sidecar.Sidecars
import com.example.vpn.sidecar.TorSidecar
import com.example.BuildConfig
import com.example.xray.RealDelayProbe
import com.example.xray.XrayLogManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock

/**
 * The phone side of the LAB: watches network sessions, runs bounded experiments with the bundled core's real
 * requests, and keeps the store. Nothing here changes a saved config, the kill switch, DNS or the running VPN.
 *
 * Experiments need the VPN off (the test core cannot run beside the VPN's). At AUTO_APPLY, a VERIFIED copy made
 * from a reviewed recovery profile is recorded in the recovery ledger, which the VPN already tries first on that
 * network with one real request and rolls back after repeated failures. Other copies are recommendations only.
 */
class LabController(
    private val context: Context,
    val store: LabStore,
    private val ledger: RecoveryLedger,
    private val endpoints: EndpointScoringEngine,
    private val loadProfile: suspend (String) -> VlessProfile?,
    private val loadAllProfiles: suspend () -> List<VlessProfile> = { emptyList() },
    private val budget: LabBudget = LabBudget.DEFAULT,
    private val generator: CandidateGenerator = CandidateGenerator(),
    private val policy: CandidatePromotionPolicy = CandidatePromotionPolicy.DEFAULT
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tracker = NetworkSessionTracker()
    private val recentStarts = ArrayDeque<Long>()
    private val lastStartForConfig = mutableMapOf<String, Long>()
    private var job: Job? = null
    private var refreshJob: Job? = null
    private val steps = mutableListOf<LabStep>()
    private val log = ArrayDeque<String>()
    @Volatile private var analysisRunning = false
    @Volatile private var live: LiveAnalysis? = null

    /**
     * Optional AI checkpoint: given a sanitized brief and the family names on offer, returns family names in
     * the order it would try them. Set by the app when an AI provider is configured; null means no AI.
     */
    @Volatile var familyAdvisor: (suspend (brief: String, families: List<String>) -> List<String>)? = null
    /** Raw failure text of the last Full Analysis test per config, for the failure classifier. */
    private val analysisFailures = mutableMapOf<String, String>()

    private val stateTracker = NetworkStateTracker()
    private val _state = MutableStateFlow(LabSnapshot())
    val state: StateFlow<LabSnapshot> = _state.asStateFlow()

    fun start() {
        // Engine work folders hold generated configs and credentials; none may outlive a crash.
        scope.launch(Dispatchers.IO) { EngineProbe.cleanupAll(context) }
        publish()
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleRefresh()
                // Losing one network (mobile data dropping while Wi-Fi stays, for example) is not losing the
                // phone's network: the refresh measures what is left and starts a new session only when the
                // network really changed, or ends the session when nothing is left.
                override fun onLost(network: Network) = scheduleRefresh()
                // Capability updates arrive every few seconds on Wi-Fi (signal strength, bandwidth). They do
                // not change the network, so they no longer start a measurement each time.
            })
        }.onFailure { XrayLogManager.w("LAB", "Network watch unavailable: ${it.message}") }
        scheduleRefresh()
    }

    /** Network callbacks come in bursts; one measurement a few seconds after the last one. */
    private fun scheduleRefresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(3_000)
            refreshNetwork(userStarted = false)
        }
    }

    /** Measures the phone's own network and starts a new session when it changed. */
    suspend fun refreshNetwork(userStarted: Boolean = true) {
        val cap = runCatching { NetworkCapabilityDetector.detect(context) }.getOrNull()
        if (cap == null) {
            tracker.lost()
            publish(message = "No network outside the VPN right now.", networkState = null)
            return
        }
        // Identity V2: two Wi-Fi networks get different keys (salted fingerprint, no SSID), so one never
        // inherits the other's history.
        val key = com.example.vpn.smart.NetworkIdentity.current(context)
        val families = NetworkSessionTracker.families(cap.ipv4Available, cap.ipv6Available)
        val (ctx, isNew) = tracker.observe(key, families, labelOf(key))
        // Health counts only what was measured: an unmeasured check is neither a pass nor a fail.
        val core = listOf(cap.dnsWorking, cap.tcpAvailable, cap.tlsAvailable, cap.cloudflareReachable, cap.internationalReachable).filterNotNull()
        store.recordNetwork(ctx, if (core.isEmpty()) null else core.count { it } * 100 / core.size, cap.observations().filter { !it.endsWith("not measured") }.joinToString(" · "))
        val reading = stateTracker.update(ctx.sessionId, NetworkStateClassifier.classify(cap))
        XrayLogManager.i("LAB", "Network state: ${reading.summary()}.")
        observeIntoBrain(key, cap, reading)
        val plan = store.planFor(ctx.contextKey, policy)
        if (isNew) {
            com.example.vpn.diagnostics.ConnectionMetrics.labSessions.incrementAndGet()
            XrayLogManager.i("LAB", "Network session ${ctx.sessionId} on ${NetworkKey.describe(key)} ($families).")
            if (!plan.explore && store.automation().mayExperiment && job?.isActive != true && ExperimentPlanner.automaticRefusal(reading) == null) {
                job = scope.launch { runCatching { revalidate(ctx, plan.revalidate, userStarted = false) } }
            }
        }
        publish(network = ctx, capability = cap, plan = plan, networkState = reading)
    }

    fun setAutomation(level: AutomationLevel) {
        store.setAutomation(level)
        publish()
    }

    fun setDisabled(profileId: String, disabled: Boolean) { store.setDisabled(profileId, disabled); publish() }
    fun retire(profileId: String) { store.retire(profileId); publish() }

    fun cancel() {
        job?.cancel()
    }

    fun dismissMessage() = publish(message = null)

    fun showMessage(message: String) = publish(message = message)

    /** Runs one experiment for a saved config: a baseline real request, then safe copies if the baseline failed. */
    fun experiment(profileId: String, userStarted: Boolean = true) = launchJob { runExperiment(profileId, userStarted) }

    /** "Retest" on a Verified Profile: one recheck round of that profile on the current network. */
    fun retest(profileId: String) = launchJob {
        val v = store.verifiedProfiles().firstOrNull { it.profileId == profileId } ?: return@launchJob
        if (tracker.current == null) refreshNetwork()
        val ctx = tracker.current ?: return@launchJob publish(message = "No network to test on.")
        if (ctx.contextKey != v.contextKey) return@launchJob publish(message = "${v.profileId} belongs to ${v.networkLabel}; the phone is on ${ctx.label} now.")
        revalidate(ctx, listOf(v), userStarted = true)
    }

    /**
     * START FULL ANALYSIS: one user tap, twelve phases. Fresh measurements decide; network memory only
     * changes what is tried first. Every result is a real request outside the VPN, or NOT_TESTED with why.
     * Saved configs are never changed; derived copies go through the mutation policy and security gate.
     */
    fun fullAnalysis() = launchJob {
        analysisRunning = true
        try { testLock.withLock { runFullAnalysis() } } finally { analysisRunning = false; live = null; publish() }
    }

    private suspend fun runFullAnalysis() {
        val startedAt = System.currentTimeMillis()
        analysisFailures.clear()
        steps.clear()
        live = null
        ANALYSIS_STEPS.forEach { steps += LabStep(it, LabStep.State.PENDING) }

        // OBSERVE. Identify the network and measure it twice: the state machine needs two readings to move.
        step(STEP_A_IDENTIFY, LabStep.State.RUNNING)
        refreshNetwork(userStarted = true)
        val ctx = tracker.current ?: return fail(STEP_A_IDENTIFY, "No network outside the VPN.")
        step(STEP_A_IDENTIFY, LabStep.State.DONE, "${ctx.label} · ${ctx.families} · session ${ctx.sessionId}")
        step(STEP_A_MEASURE, LabStep.State.RUNNING, "second measurement and DNS resolvers")
        refreshNetwork(userStarted = true)
        if (!tracker.isCurrent(ctx.sessionId)) return fail(STEP_A_MEASURE, "The network changed during the analysis. Start it again.")
        val cap = NetworkCapabilityDetector.last
        val resolvers = measureResolvers(ctx)
        val burst = measureBurst(ctx, resolvers)
        currentCoroutineContext().ensureActive()
        if (!tracker.isCurrent(ctx.sessionId)) return fail(STEP_A_MEASURE, "The network changed during DNS analysis. Start it again.")
        val intl = cap?.let { c -> c.internationalTried?.let { "international ${c.internationalOk ?: 0}/$it" } } ?: "international not measured"
        step(STEP_A_MEASURE, LabStep.State.DONE, "$intl · ${resolvers.count { it.usable }}/${resolvers.size} resolvers answer honestly")

        // CLASSIFY and DIAGNOSE (observation and assessment kept apart).
        val reading = _state.value.networkState
        step(STEP_A_CLASSIFY, if (reading == null) LabStep.State.FAILED else LabStep.State.DONE,
            reading?.let { "${it.primary.title} · ${(it.confidence * 100).toInt()}%" } ?: "not measured")
        val domains = reading?.restrictions.orEmpty().map { it.title }
        step(STEP_A_DIAGNOSE, LabStep.State.DONE, domains.joinToString(", ").ifBlank { "no restriction measured" })

        // HYPOTHESES. Plan from the state and the device budget; fresh memory and an optional AI checkpoint only reorder.
        val device = deviceState(userStarted = true)
        val plan = ExperimentPlanner.plan(reading, cap, ExperimentPlanner.budget(
            ExperimentPlanner.Budget(true, device.batteryPercent, device.charging, device.metered)))
        val profiles = loadAllProfiles()
        val families = profiles.map { it to familyOf(it) }
        val available = families.filter { !it.first.allowInsecure }.map { it.second }.toSet()
        val now0 = System.currentTimeMillis()
        val memory = LabEvidence.priors(store.evidenceFor(ctx.contextKey), ctx.contextKey, now0, BuildConfig.VERSION_CODE)
        val lowBattery = device.charging != true && (device.batteryPercent ?: 100) < 20
        // Paths that failed a real request on this network moments ago are not retested (ConnectivityBrain).
        val book = com.example.vpn.connectivity.ConnectivityBrain.book
        val recentlyFailed = profiles.mapNotNull { p ->
            if (book.eligibility(com.example.vpn.connectivity.PathRef.of(p)) == com.example.vpn.connectivity.PathEligibility.RECENTLY_FAILED)
                p.id to "failed a real request on this network moments ago" else null
        }.toMap()
        val planner = AdaptivePlanner(plan, cap, AdaptivePlanner.Priors(memory = memory, recentlyFailed = recentlyFailed), AdaptivePlanner.Device(device.metered, lowBattery))
        val requestsAtStart = RealDelayProbe.requestsSent.get()
        val bytesAtStart = appBytes()
        var engineStarts = 0
        val aiFirst = aiCheckpoint("after classification", reading, plan, available, planner)
        step(STEP_A_PLAN, LabStep.State.DONE, "${plan.mode.title} · up to ${plan.budget} tests" +
            (if (memory.isNotEmpty()) " · fresh memory for ${memory.size} famil${if (memory.size == 1) "y" else "ies"}" else "") +
            (if (aiFirst.isNotEmpty()) " · AI checkpoint: ${aiFirst.joinToString { it.title }} first (reorder only)" else ""))

        val notTested = mutableMapOf<PathFamily, String>()
        val rejected = mutableListOf<RankedMethod>()
        val engineResults = mutableMapOf<String, EngineProbe.Result>()
        val vpnOn = device.vpnRunning
        val proven = store.verifiedProfiles().filter { it.contextKey == ctx.contextKey && it.state == PromotionState.VERIFIED }.map { it.parentFingerprint }.toSet()
        families.filter { it.first.allowInsecure }.forEach { (p, f) ->
            rejected += RankedMethod(p.id, p.name, f, PathStatus.SECURITY_REJECTED, ConnectionStage.NOT_TESTED, null, null,
                "certificate checks are off in this config; never recommended", 0, 0)
        }
        // The candidate pool: every family, one config each first, bounded; the planner picks the order live.
        val pool = FullAnalysis.select(families.filter { !it.first.allowInsecure }, plan.copy(budget = MAX_POOL), proven)
        val byId = pool.associateBy { it.profile.id }
        planner.add(pool.map { pk ->
            AdaptivePlanner.Candidate(pk.profile.id, pk.profile.name, pk.family,
                ipv6 = pk.profile.address.contains(':'), provenHere = pk.profile.effectiveFingerprint in proven)
        })
        val notConfigured = mutableSetOf<PathFamily>()
        if (plan.mode == ExperimentPlanner.Mode.EMERGENCY_RECOVERY) {
            ExperimentPlanner.emergencyOrder(cap).filter { f -> f !in available && f !in plan.skip }.forEach { f ->
                notConfigured += f
                notTested[f] = "no ${f.title} config is saved" + when (f) {
                    PathFamily.DNS_TUNNEL -> "; add a dnstt config for your own server"
                    PathFamily.PSIPHON -> "; Psiphon needs a config from Psiphon Inc."
                    in PathFamily.TOR_FAMILIES -> "; add a Tor config with ${f.title.removePrefix("Tor ")} bridges"
                    else -> ""
                }
            }
        }

        var current: String? = null
        val extraRows = mutableListOf<LivePath>()
        fun publishLive(finished: Boolean = false, notRequired: Set<PathFamily> = emptySet()) {
            val now = System.currentTimeMillis()
            val rows = FullAnalysis.networkPaths(cap, now).map { it.copy(sessionId = ctx.sessionId) } +
                listOfNotNull(FullAnalysis.resolverPath(resolvers), burst?.let { FullAnalysis.burstPath(it) }).map { it.copy(sessionId = ctx.sessionId) } +
                FullAnalysis.liveFamilyRows(planner.tracks(), current, plan, notTested, ctx.sessionId, now, finished, planner.stopReason, notRequired, notConfigured) + extraRows
            fun pick(t: AdaptivePlanner.Track?) = t?.let { LabPick(it.candidate.id, it.candidate.name, it.candidate.family, it.status, it.bestLatency) }
            live = LiveAnalysis(ctx.sessionId, ctx.label, reading?.primary?.title ?: "Unknown", planner.phase, planner.hypothesis(),
                current?.let { id -> byId[id]?.let { "${it.family.title} · ${it.profile.name}" } }, rows,
                pick(planner.firstWorking?.let { planner.track(it) }), pick(planner.best()), planner.spent, plan.budget, planner.events(), now)
            publish()
        }

        var aiAfterWave = false
        var announced = false
        var stoppedBy: String? = null
        if (vpnOn) {
            families.forEach { (_, f) -> notTested[f] = "the VPN is on; methods are tested outside the VPN only while it is off" }
            listOf(STEP_A_EXPERIMENT, STEP_A_VERIFY, STEP_A_CONFIG).forEach { step(it, LabStep.State.SKIPPED, "turn the VPN off to test methods") }
            stoppedBy = "the VPN is on"
        } else {
            step(STEP_A_EXPERIMENT, LabStep.State.RUNNING, "${pool.size} candidate configs in ${pool.map { it.family }.distinct().size} families")
            publishLive()
            // EXECUTE → RECORD → RECLASSIFY → REPLAN, one test at a time so every row updates live.
            loop@ while (true) {
                if (!tracker.isCurrent(ctx.sessionId)) { stoppedBy = "the network changed; results stay with the earlier network"; break }
                when (val d = planner.decide(System.currentTimeMillis())) {
                    is AdaptivePlanner.Decision.Stop -> { stoppedBy = d.why; break@loop }
                    is AdaptivePlanner.Decision.Wait -> { delay((d.untilMs - System.currentTimeMillis()).coerceIn(100, 5_000)); continue@loop }
                    is AdaptivePlanner.Decision.Test -> {
                        val pk = byId[d.candidate.id] ?: continue@loop
                        current = pk.profile.id
                        val phaseStep = if (planner.phase == AdaptivePlanner.Phase.FAST_RECOVERY) STEP_A_EXPERIMENT else STEP_A_VERIFY
                        step(phaseStep, LabStep.State.RUNNING, "${pk.family.title} · ${if (d.recheck) "recheck" else "test"} ${planner.spent + 1}/${plan.budget} · ${d.why}")
                        publishLive()
                        val engine = Sidecars.forProfile(pk.profile)
                        if (pk.family.engine || engine != null) {
                            val r = if (!Sidecars.isEngineProfile(pk.profile)) null else kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                                EngineProbe.testProfile(context, pk.profile, ENGINE_TIMEOUT_SEC, requests = 2)
                            }
                            when {
                                r == null -> planner.notTested(pk.profile.id, "no engine in this build carries it")
                                r.notTested -> planner.notTested(pk.profile.id, r.failure ?: "not measured")
                                else -> {
                                    engineStarts++
                                    engineResults[pk.profile.id] = r
                                    planner.record(pk.profile.id, r.outcomes, r.latencyMs, System.currentTimeMillis(), r.failure ?: r.stage.title, r.spanMs)
                                    book.recordPath(com.example.vpn.connectivity.EvidenceSource.LAB, com.example.vpn.connectivity.MeasurementType.ENGINE_REQUEST,
                                        com.example.vpn.connectivity.PathRef.of(pk.profile), pk.family.name, r.stage.carriesTraffic, r.latencyMs,
                                        if (r.stage.carriesTraffic) null else r.stage.name, detail = r.engineId)
                                }
                            }
                        } else {
                            when (val o = withContext(Dispatchers.IO) { RealDelayProbe.measure(listOf(pk.profile), budget.probeTimeoutSec).first() }) {
                                is RealDelayProbe.Outcome.Delay -> planner.record(pk.profile.id, listOf(true), o.latencyMs, System.currentTimeMillis())
                                is RealDelayProbe.Outcome.Failed -> {
                                    analysisFailures[pk.profile.id] = o.reason
                                    planner.record(pk.profile.id, listOf(false), null, System.currentTimeMillis(),
                                        FailureClassifier.assess(categoryOf(o.reason, pk.profile, cap)).text)
                                }
                                is RealDelayProbe.Outcome.NotRun -> planner.notTested(pk.profile.id, o.reason)
                            }
                        }
                        current = null
                        if (!announced && planner.firstWorking != null) {
                            announced = true
                            step(STEP_A_EXPERIMENT, LabStep.State.DONE, "first working path: ${pk.profile.name} (${pk.family.title})")
                            showMessage("First working path: ${pk.profile.name}. Still verifying and comparing; you can use it now.")
                        }
                        // AI checkpoint after the first wave, when nothing passed or the evidence conflicts.
                        val conflict = ExperimentPlanner.udpDead(cap) && planner.tracks().any { it.candidate.family.udp && it.passes > 0 }
                        if (!aiAfterWave && (planner.spent >= FIRST_WAVE && planner.firstWorking == null || conflict)) {
                            aiAfterWave = true
                            aiCheckpoint(if (conflict) "conflicting evidence" else "after the first wave", reading, plan, available, planner)
                        }
                        publishLive()
                    }
                }
            }
            if (planner.firstWorking == null) step(STEP_A_EXPERIMENT, LabStep.State.DONE, "no path passed in ${planner.spent} test(s)")
            step(STEP_A_VERIFY, LabStep.State.DONE, "${planner.verifiedFamilies().size} verified famil${if (planner.verifiedFamilies().size == 1) "y" else "ies"} · stopped: ${stoppedBy ?: "done"}")
        }

        // Deep optimization with evidence-driven experiments only: ECH where a TLS hypothesis exists, MTU where a
        // WireGuard path failed while UDP answers. Each is bounded and uses derived copies; saved configs never change.
        val deepResults = mutableListOf<RankedMethod>()
        if (!vpnOn && stoppedBy?.startsWith("the network changed") != true && tracker.isCurrent(ctx.sessionId)) {
            step(STEP_A_VERIFY, LabStep.State.RUNNING, "evidence-driven experiments: ECH and MTU")
            extraRows += echExperiment(pool, planner, reading, ctx, deepResults)
            publishLive()
            extraRows += mtuExperiment(pool, planner, cap, ctx, deepResults)
            publishLive()
            step(STEP_A_VERIFY, LabStep.State.DONE, "${planner.verifiedFamilies().size} verified famil${if (planner.verifiedFamilies().size == 1) "y" else "ies"} · stopped: ${stoppedBy ?: "done"}")
        }

        // Results from what this run measured, then safe copies when nothing ordinary passed on an ordinary network.
        val results = mutableListOf<RankedMethod>()
        results += deepResults
        results += rejected
        planner.tracks().forEach { t ->
            val pk = byId[t.candidate.id] ?: return@forEach
            results += methodOf(pk, t, engineResults[t.candidate.id])
        }
        if (!vpnOn) {
            val failedParent = results.firstOrNull { it.status == PathStatus.FAILED && !it.family.engine }
            if (plan.mode == ExperimentPlanner.Mode.ORDINARY && results.none { it.stage.carriesTraffic } && failedParent != null && !planner.ordinaryMutationsStopped) {
                step(STEP_A_CONFIG, LabStep.State.RUNNING, failedParent.name)
                deriveFor(failedParent, cap, ctx)?.let { results += it }
                steps.removeAll { it.title !in ANALYSIS_STEPS }
                step(STEP_A_CONFIG, LabStep.State.DONE, results.lastOrNull { it.profileId == failedParent.profileId && it.name != failedParent.name }?.why ?: "no safe copy passed")
            } else step(STEP_A_CONFIG, LabStep.State.SKIPPED, when {
                plan.mode == ExperimentPlanner.Mode.EMERGENCY_RECOVERY -> "emergency recovery makes no config copies"
                results.any { it.stage.carriesTraffic } -> "a saved config already works"
                else -> "no ordinary config to derive from"
            })
        }

        // RANK.
        val ranked = FullAnalysis.rank(results, plan.prefer)
        step(STEP_A_SCORE, LabStep.State.DONE, ranked.firstOrNull { it.stage.carriesTraffic }?.let { "best: ${it.name} (${it.status.title})" } ?: "no method passed")

        // Isolation is concluded only from strong negative evidence across every available family.
        val isolation = if (vpnOn) null else EmergencyRecovery.conclude(cap, planner.tracks(), available.filter { it !in plan.skip }.toSet())
        if (isolation != null) book.markRecoveryExhausted()
        val stateTitle = isolation?.title ?: reading?.primary?.title ?: "Unknown"
        val notRequired = if (stoppedBy?.startsWith("three independent") == true)
            planner.tracks().filter { it.outcomes.isEmpty() && it.notTested == null }.map { it.candidate.family }.toSet() - planner.tracks().filter { it.outcomes.isNotEmpty() }.map { it.candidate.family }.toSet()
        else emptySet()
        val now = System.currentTimeMillis()
        planner.tracks().filter { it.outcomes.isEmpty() && it.notTested == null && it.candidate.family !in notRequired }.forEach { t ->
            notTested.getOrPut(t.candidate.family) { "not reached: ${stoppedBy ?: "the run ended"}" }
        }
        val paths = (FullAnalysis.networkPaths(cap, now) + listOfNotNull(FullAnalysis.resolverPath(resolvers), burst?.let { FullAnalysis.burstPath(it) }) +
            FullAnalysis.familyPaths(families.map { it.second }.toSet() + notTested.keys, ranked, plan, notTested, now, notRequired, notConfigured) +
            extraRows).map { it.copy(sessionId = ctx.sessionId) }
        step(STEP_A_PATHS, LabStep.State.DONE, "${paths.count { it.status == PathStatus.VERIFIED || it.status == PathStatus.CANDIDATE || it.status == PathStatus.AVAILABLE }} open of ${paths.size}")

        // LEARN: one sanitized evidence record per tested config; history only reorders later runs.
        val plainDns = paths.firstOrNull { it.key == "dns-plain" }?.status?.name
        store.addEvidence(planner.tracks().filter { it.outcomes.isNotEmpty() }.mapNotNull { t ->
            val pk = byId[t.candidate.id] ?: return@mapNotNull null
            LabEvidence(ctx.contextKey, t.candidate.family, pk.profile.effectiveFingerprint, t.passes > 0,
                engineResults[t.candidate.id]?.stage ?: if (t.passes > 0) ConnectionStage.APPLICATION_REQUEST_PASSED else ConnectionStage.NOT_TESTED,
                t.bestLatency, t.passes, t.outcomes.size, plainDns, "passed", now, now + LabEvidence.TTL_MS, BuildConfig.VERSION_CODE)
        })
        val firstName = planner.firstWorking?.let { planner.track(it)?.candidate?.name }
        val best = ranked.firstOrNull { it.stage.carriesTraffic }
        val note = when {
            vpnOn -> "The VPN is on, so methods were not tested. Turn it off and run the analysis again."
            stoppedBy?.startsWith("the network changed") == true -> "The network changed during the analysis. Results stay with ${ctx.label}; run it again on the new network."
            best != null && best.status == PathStatus.VERIFIED -> "Use ${best.name}. It passed ${best.passes} real requests on ${ctx.label} and is verified."
            best != null -> "Use ${best.name} for now: it passed a real request on ${ctx.label} (${best.status.title.lowercase()})."
            isolation != null -> "No verified international egress after recovery on ${ctx.label}: every available, configured method was tested and none " +
                "carried a real request. This is about the methods Maximus has here; other methods or servers may still work."
            plan.mode == ExperimentPlanner.Mode.EMERGENCY_RECOVERY -> "No path got traffic through on ${ctx.label}. " +
                (EmergencyRecovery.whyNot(cap, planner.tracks(), available) ?: "Add recovery configs (DNS tunnel, Tor bridges, Psiphon) and try again.")
            else -> "No saved config got a real request through on ${ctx.label}."
        }
        val report = AnalysisReport(ctx.sessionId, ctx.contextKey, ctx.label, startedAt, now, stateTitle, reading?.confidence ?: 0.0,
            plan.mode.title, plan.reasons, domains, paths, ranked, FullAnalysis.untested(cap, reading, burst != null), note,
            firstWorking = firstName, events = planner.events() + resourceLine(planner.spent, RealDelayProbe.requestsSent.get() - requestsAtStart,
                engineStarts, bytesAtStart, now - startedAt), stopReason = stoppedBy)
        store.saveReport(report)
        step(STEP_A_MEMORY, LabStep.State.DONE, "saved for ${ctx.label}; old results only reorder what is tried")
        step(STEP_A_REPORT, LabStep.State.DONE, note)
        XrayLogManager.i("LAB", "Full analysis on ${ctx.label}: $stateTitle, ${ranked.count { it.stage.carriesTraffic }} method(s) passed, stopped: ${stoppedBy ?: "done"}.")
        live = null
        publish(running = null, message = note)
    }

    /** Bytes this app sent and received (Xray probes run in-process; engine programs share the app's uid). */
    private fun appBytes(): Long? = runCatching {
        val uid = android.os.Process.myUid()
        val rx = android.net.TrafficStats.getUidRxBytes(uid)
        val tx = android.net.TrafficStats.getUidTxBytes(uid)
        if (rx < 0 || tx < 0) null else rx + tx
    }.getOrNull()

    /** The run's resource use, each budget counted on its own. */
    private fun resourceLine(tests: Int, requests: Long, engineStarts: Int, bytesAtStart: Long?, elapsedMs: Long): String {
        val bytes = bytesAtStart?.let { start -> appBytes()?.let { (it - start).coerceAtLeast(0) } }
        return "Resources: $tests candidate test(s) · $requests real request(s) · $engineStarts engine start(s) · " +
            (bytes?.let { "${(it + 1023) / 1024} KB" } ?: "data not measured") + " · ${elapsedMs / 1000}s"
    }

    private val ECH_FAMILIES = setOf(PathFamily.VLESS_TLS, PathFamily.XHTTP, PathFamily.WEBSOCKET, PathFamily.GRPC, PathFamily.HTTP2, PathFamily.TROJAN, PathFamily.VMESS)

    /**
     * ECH, measured rather than assumed: only when a TLS hypothesis exists (TLS path failure, suspected SNI
     * interference) and a TLS config can carry ECH. At most two configs, each a derived copy whose ECHConfig comes
     * over DoH; a pass is rechecked after the stable window. Returns the "ECH" row.
     */
    private suspend fun echExperiment(pool: List<FullAnalysis.Pick>, planner: AdaptivePlanner, reading: NetworkStateReading?,
                                      ctx: NetworkContext, out: MutableList<RankedMethod>): List<LivePath> {
        val tls = pool.filter { it.family in ECH_FAMILIES }
        val capable = tls.filter { EchMeasurement.unsupportedReason(it.profile) == null }
        if (tls.isEmpty()) return listOf(LivePath("ech", "ECH", PathStatus.NOT_CONFIGURED, reason = "no TLS config is saved"))
        if (capable.isEmpty()) return listOf(LivePath("ech", "ECH", PathStatus.UNSUPPORTED,
            reason = EchMeasurement.unsupportedReason(tls.first().profile) ?: "no config can carry ECH"))
        val baselineReliable = capable.any { planner.track(it.profile.id)?.status == PathStatus.VERIFIED }
        val priority = EchMeasurement.priority(reading?.restrictions.orEmpty(), reading?.primary ?: NetworkState.UNKNOWN, baselineReliable, false)
        if (priority < 0.5) return listOf(LivePath("ech", "ECH", PathStatus.NOT_TESTED,
            reason = if (baselineReliable) "ordinary TLS already works here; ECH was not needed" else "no TLS or SNI hypothesis on this network"))
        // Configs whose ordinary TLS failed first: that is where ECH can change the outcome.
        val order = capable.sortedBy { planner.track(it.profile.id)?.passes ?: 0 }.take(2)
        var best: Pair<FullAnalysis.Pick, EchMeasurement.Result>? = null
        var attempts = 0
        for (pk in order) {
            val variant = EchMeasurement.variant(pk.profile) ?: continue
            val t = planner.track(pk.profile.id)
            val baseline = when {
                t == null || t.outcomes.isEmpty() -> null
                t.passes > 0 -> RealDelayProbe.Outcome.Delay(t.bestLatency ?: 0)
                else -> RealDelayProbe.Outcome.Failed(t.failure ?: "failed")
            }
            val first = withContext(Dispatchers.IO) { RealDelayProbe.measure(listOf(variant), budget.probeTimeoutSec).first() }
            attempts++
            val recheck = if (first is RealDelayProbe.Outcome.Delay) {
                delay(FullAnalysis.STABLE_WINDOW_MS); attempts++
                withContext(Dispatchers.IO) { RealDelayProbe.measure(listOf(variant), budget.probeTimeoutSec).first() }
            } else null
            val r = EchMeasurement.judge(baseline, first, recheck)
            com.example.vpn.connectivity.ConnectivityBrain.book.recordPath(com.example.vpn.connectivity.EvidenceSource.LAB,
                com.example.vpn.connectivity.MeasurementType.ECH, com.example.vpn.connectivity.PathRef.of(variant), "ECH",
                EchMeasurement.proven(r.state), r.latencyMs, if (EchMeasurement.proven(r.state)) null else r.state.name, detail = r.state.name)
            if (best == null || EchMeasurement.proven(r.state)) best = pk to r
            if (EchMeasurement.proven(r.state)) {
                out += RankedMethod(pk.profile.id, "${pk.profile.name} · ECH", pk.family,
                    if (r.state == EchMeasurement.State.ECH_VERIFIED) PathStatus.VERIFIED else PathStatus.CANDIDATE,
                    if (r.state == EchMeasurement.State.ECH_VERIFIED) ConnectionStage.STABILITY_VERIFIED else ConnectionStage.APPLICATION_REQUEST_PASSED,
                    r.latencyMs, null, "safe copy with ECH (config fetched over DoH): ${r.why}; the saved config is unchanged",
                    if (recheck != null) 2 else 1, if (r.state == EchMeasurement.State.ECH_VERIFIED) 2 else 1)
                break
            }
        }
        val (pk, r) = best ?: return listOf(LivePath("ech", "ECH", PathStatus.NOT_TESTED, reason = "no ECH copy could be built"))
        val status = when (r.state) {
            EchMeasurement.State.ECH_VERIFIED -> PathStatus.VERIFIED
            EchMeasurement.State.ECH_APPLICATION_TRAFFIC_VERIFIED -> PathStatus.CANDIDATE
            EchMeasurement.State.ECH_DEGRADED -> PathStatus.DEGRADED
            EchMeasurement.State.ECH_NOT_TESTED -> PathStatus.NOT_TESTED
            EchMeasurement.State.ECH_CONFIG_UNAVAILABLE -> PathStatus.UNSUPPORTED
            else -> PathStatus.FAILED
        }
        return listOf(LivePath("ech", "ECH", status, latencyMs = r.latencyMs, checkedAt = System.currentTimeMillis(),
            reason = "${pk.profile.name}: ${r.state.title}. ${r.why}", tried = order.size, attempts = attempts,
            passed = if (EchMeasurement.proven(r.state)) 1 else 0, sessionId = ctx.sessionId))
    }

    /**
     * MTU, only on evidence: a WireGuard config failed while UDP on this network answers. A bounded search over
     * derived copies (floor first, then upward); a value that passes twice is committed for this network, engine,
     * transport and address family only. Returns the "MTU (WireGuard)" row.
     */
    private suspend fun mtuExperiment(pool: List<FullAnalysis.Pick>, planner: AdaptivePlanner, cap: NetworkCapabilityProfile?,
                                      ctx: NetworkContext, out: MutableList<RankedMethod>): List<LivePath> {
        val wg = pool.filter { it.family == PathFamily.WIREGUARD }
        if (wg.isEmpty()) return listOf(LivePath("mtu", "MTU (WireGuard)", PathStatus.NOT_CONFIGURED, reason = "no WireGuard config is saved"))
        val failed = wg.firstOrNull { t -> planner.track(t.profile.id)?.let { it.outcomes.isNotEmpty() && it.passes == 0 } == true }
        val signals = MtuIntelligence.Signals(udpAliveButWireGuardStalls = failed != null && cap?.udpAvailable == true)
        if (failed == null || MtuIntelligence.suspicion(signals) == MtuIntelligence.Suspicion.NONE) return listOf(LivePath("mtu", "MTU (WireGuard)",
            PathStatus.NOT_TESTED, reason = if (failed == null) "no WireGuard failure to explain" else "UDP is not shown to work here, so MTU is not the first suspect"))
        val p = failed.profile
        val v6 = p.address.contains(':')
        val key = MtuIntelligence.Key(ctx.networkKey, "xray", "wireguard", if (v6) "ipv6" else "ipv4")
        val search = MtuIntelligence.Search(MtuIntelligence.wireGuardMtu(p), v6)
        var attempts = 0
        while (true) {
            if (!tracker.isCurrent(ctx.sessionId)) break
            val mtu = search.next() ?: break
            val tx = MtuIntelligence.cache.propose(key, mtu, System.currentTimeMillis()).stage()
            val copy = MtuIntelligence.withWireGuardMtu(p, mtu)
            val o = withContext(Dispatchers.IO) { RealDelayProbe.measure(listOf(copy), budget.probeTimeoutSec).first() }
            attempts++
            if (o is RealDelayProbe.Outcome.NotRun) break
            val ok = o is RealDelayProbe.Outcome.Delay
            search.record(mtu, ok)
            com.example.vpn.connectivity.ConnectivityBrain.book.recordPath(com.example.vpn.connectivity.EvidenceSource.LAB,
                com.example.vpn.connectivity.MeasurementType.MTU, com.example.vpn.connectivity.PathRef.of(copy), "MTU $mtu", ok,
                (o as? RealDelayProbe.Outcome.Delay)?.latencyMs, if (ok) null else "MTU_$mtu")
            MtuIntelligence.cache.store(if (ok) tx.verify() else tx.rollBack())
        }
        // The highest value that passed is confirmed once more after the stable window before it is committed.
        search.best()?.let { mtu ->
            if (!tracker.isCurrent(ctx.sessionId)) return@let
            val copy = MtuIntelligence.withWireGuardMtu(p, mtu)
            delay(FullAnalysis.STABLE_WINDOW_MS)
            val again = withContext(Dispatchers.IO) { RealDelayProbe.measure(listOf(copy), budget.probeTimeoutSec).first() }
            attempts++
            val tx = MtuIntelligence.cache.propose(key, mtu, System.currentTimeMillis()).stage().verify()
            if (again is RealDelayProbe.Outcome.Delay) {
                MtuIntelligence.cache.store(tx.commit())
                out += RankedMethod(p.id, "${p.name} · MTU $mtu", PathFamily.WIREGUARD, PathStatus.VERIFIED, ConnectionStage.STABILITY_VERIFIED,
                    again.latencyMs, null, "safe copy with WireGuard MTU $mtu passed twice where the saved MTU ${search.current} failed; the saved config is unchanged", 2, 2)
            } else MtuIntelligence.cache.store(tx.rollBack())
        }
        val best = search.best()
        val committed = MtuIntelligence.cache.working(key, System.currentTimeMillis())
        val suspicion = MtuIntelligence.suspicion(signals.copy(lowerMtuRestored = if (committed != null) 2 else if (best != null) 1 else 0,
            lowerMtuNoImprovement = if (search.ruledOut) 1 else 0))
        return listOf(LivePath("mtu", "MTU (WireGuard)",
            when { committed != null -> PathStatus.VERIFIED; best != null -> PathStatus.CANDIDATE; search.tested.isEmpty() -> PathStatus.NOT_TESTED; else -> PathStatus.FAILED },
            checkedAt = System.currentTimeMillis(), attempts = attempts, tried = search.tested.size, passed = search.tested.count { it.value },
            reason = "${p.name}: ${suspicion.title}; " + (search.tested.entries.joinToString { "${it.key} ${if (it.value) "passed" else "failed"}" }.ifBlank { "nothing measured" }) +
                (committed?.let { "; $it kept for this network only" } ?: ""), sessionId = ctx.sessionId))
    }

    /**
     * The LAB's measurements become shared evidence of the current network session (ConnectivityBrain), so
     * Smart Connect, recovery and failover reason from the same facts. DNS properties are kept apart.
     */
    private fun observeIntoBrain(key: String, cap: NetworkCapabilityProfile, reading: NetworkStateReading) {
        val book = com.example.vpn.connectivity.ConnectivityBrain.book
        book.observeNetwork(key)
        book.recordReading(reading)
        val src = com.example.vpn.connectivity.EvidenceSource.LAB
        cap.internationalReachable?.let { book.recordNetwork(src, MeasurementType.NETWORK_REACHABILITY, "international", it, reading.confidence) }
        cap.domesticReachable?.let { book.recordNetwork(src, MeasurementType.NETWORK_REACHABILITY, "domestic", it) }
        // Only the controlled comparison (same address, filtered vs neutral name) is SNI evidence.
        cap.sniFiltered?.let { book.recordNetwork(src, MeasurementType.SNI_COMPARISON, "sni", !it, detail = "${cap.sniCut ?: 0}/${cap.sniPairs ?: 0} cut") }
        cap.udpAvailable?.let { book.recordNetwork(src, MeasurementType.UDP, "udp", it) }
        cap.quicStatus?.takeIf { it != "QUIC_NOT_MEASURED" }?.let { book.recordNetwork(src, MeasurementType.QUIC, "quic", it == "QUIC_AVAILABLE", detail = it) }
        cap.dnsManipulated?.let { book.recordNetwork(src, MeasurementType.DNS, "dns-poisoned", !it) }
        when {
            cap.dnsManipulated == true -> book.recordDns(DnsEvidenceKind.SYSTEM_DNS, DnsEvidenceStatus.POISONED)
            cap.dnsWorking == true -> book.recordDns(DnsEvidenceKind.SYSTEM_DNS, DnsEvidenceStatus.WORKS)
            cap.dnsWorking == false -> book.recordDns(DnsEvidenceKind.SYSTEM_DNS, DnsEvidenceStatus.FAILED)
        }
        cap.udpAvailable?.let { book.recordDns(DnsEvidenceKind.DIRECT_FOREIGN_DNS, if (it) DnsEvidenceStatus.WORKS else DnsEvidenceStatus.FAILED) }
        // DoH and DoT answers come over an authenticated TLS session, so a pass is verified.
        cap.dohReachable?.let { book.recordDns(DnsEvidenceKind.PRECONNECT_DOH_RESOLUTION, if (it) DnsEvidenceStatus.VERIFIED else DnsEvidenceStatus.FAILED) }
        cap.dotReachable?.let { book.recordDns(DnsEvidenceKind.PRECONNECT_DOT, if (it) DnsEvidenceStatus.VERIFIED else DnsEvidenceStatus.FAILED) }
        // Recursive egress needs a controlled foreign authoritative zone; DoH or 1.1.1.1 never stand in for it.
        cap.recursiveDnsEgress?.let { book.recordDns(DnsEvidenceKind.RECURSIVE_FOREIGN_DNS_EGRESS, if (it) DnsEvidenceStatus.VERIFIED else DnsEvidenceStatus.FAILED) }
    }

    /** A path that carried real traffic in Connect mode's fast recovery. */
    data class FastRecoveryResult(
        val profile: VlessProfile,
        val family: PathFamily,
        val latencyMs: Long?,
        val status: PathStatus,
        /** Carried by its own engine program (Psiphon, Tor, DNS tunnel, Mihomo). */
        val engine: Boolean,
        val tested: Int
    )

    /** Outcome of a fast recovery: the path, or why none (with what was tested). */
    data class FastRecoveryOutcome(
        val result: FastRecoveryResult?, val tested: Int, val exhausted: Boolean, val why: String,
        /** The single capped Irancell WARP attempt ran in this search (see RecoveryEngineCaps.irancellWarpFirst). */
        val irancellWarpTried: Boolean = false
    )

    private val testLock = kotlinx.coroutines.sync.Mutex()

    /**
     * CONNECT mode's escalation, called by the VPN service when no saved path carried traffic: the adaptive planner
     * with the CONNECT goal over every saved family plus the built-in recovery engines this build supports
     * (Psiphon, Tor), skipping paths the connect just tested ([exclude]: profile ids or PathRefs) and paths that failed on this
     * network moments ago. Stops at the first verified path or [deadlineMs]. Engine tests run inside
     * [engineWindow], which lets the service open its blocking interface for the app's own engine sockets.
     * A LAB analysis holding the test core is stopped first (LabPreemption); recovery never waits behind it.
     */
    /** Saved configs the latest Full Analysis on [network] found working, best first (see FullAnalysis.provenOn). */
    fun provenOn(network: String, now: Long = System.currentTimeMillis()): List<String> = FullAnalysis.provenOn(store.reports(), network, now)

    suspend fun fastRecovery(
        exclude: Set<String>,
        deadlineMs: Long,
        engineWindow: suspend (() -> EngineProbe.Result) -> EngineProbe.Result,
        /** The connect's mode, so a passing engine runs as the connect would start it and can be handed over. */
        mode: com.example.data.model.OperationalMode = com.example.data.model.AppSettings().operationalMode,
        resolveForRecovery: (VlessProfile) -> VlessProfile = { it },
        rememberedOnly: Boolean = false,
        rememberedRadianceOnly: Boolean = false,
        /**
         * With [rememberedOnly]: when nothing is remembered for this network, still race Lantern (Radiance) itself
         * ([com.example.vpn.smart.IranFastPath.lanternFirst]: a link that looks like Iran's filter).
         */
        lanternFirst: Boolean = false,
        /**
         * The automatic Aether lead Smart Connect held back because Cloudflare is blocked here (cf=0). On Irancell its
         * single capped WARP attempt (IrancellWarp: MASQUE over HTTP/2, 20 s) runs before the other recovery engines.
         */
        heldBackAether: VlessProfile? = null,
        /** Build 184: Smart Connect's own search: direct Psiphon and Shir o Khorshid get the longer window (SmartLongSearch). */
        smartLongSearch: Boolean = false,
        /**
         * Issue #463: Smart Connect's rescue phase. Every engine is cut to the box's per-engine window and the whole run to
         * its deadline; DNS tunnels and no-config methods are raced before Psiphon / Tor / Lantern; the plain saved
         * configs (already raced in the saved phase) are not tested again; nothing waits for a download. Null: the
         * existing windows (LAB, manual flows).
         */
        timeBox: com.example.vpn.netaware.RescueBox? = null,
        /**
         * MAXIMUS Autopilot (P0 item 4): the caller still has deferred rungs to run after this (WARP / clean IP held back
         * for cf=0); inside [timeBox] their reserve is kept free, as each engine round keeps the next round's reserve.
         */
        rescueDeferred: Boolean = false,
        onProgress: (String) -> Unit = {}
    ): FastRecoveryOutcome {
        // Build 190 diagnostic: a LAB analysis must never block recovery. It is stopped and recovery takes the core.
        when (LabPreemption.acquire(testLock, stopHolder = { if (analysisRunning) job?.cancel() })) {
            LabPreemption.Result.FREE -> Unit
            LabPreemption.Result.PREEMPTED -> {
                XrayLogManager.i("SMART", "Recovery stopped the running LAB analysis to use the test core.")
                publish(message = LabPreemption.PREEMPTED_MESSAGE)
            }
            LabPreemption.Result.TIMED_OUT -> {
                XrayLogManager.w("SMART", "Recovery could not stop the LAB analysis in time.")
                return FastRecoveryOutcome(null, 0, false, LabPreemption.TIMED_OUT_WHY)
            }
        }
        val summary = com.example.vpn.smart.RecoveryEngineCaps.EscalationSummary()
        var summaryOutcome = "stopped"
        try {
            val book = com.example.vpn.connectivity.ConnectivityBrain.book
            com.example.vpn.connectivity.ConnectivityBrain.refreshSession()
            val currentIdentity = com.example.vpn.smart.NetworkIdentity.current(context)
            val cap = NetworkCapabilityDetector.last?.takeIf {
                System.currentTimeMillis() - it.measuredAt in 0 until 10 * 60_000L &&
                    (it.networkIdentity == null || it.networkIdentity == currentIdentity)
            }
            val reading = cap?.let { NetworkStateClassifier.classify(it) }
            val device = deviceState(userStarted = true)
            val plan = ExperimentPlanner.plan(reading, cap, ExperimentPlanner.budget(
                ExperimentPlanner.Budget(true, device.batteryPercent, device.charging, device.metered)))
            val saved = loadAllProfiles().filter {
                !it.allowInsecure && com.example.vpn.subscription.SubscriptionPreset.autoSelectable(it) &&
                    com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(it) == null
            }
            // Fake-SNI whitelist mode: decoy pool, per-network TTL ladder and MD5 decoy, ordered by this carrier's firewall.
            val firewall = com.example.vpn.connectivity.NetworkFirewalls.detect(currentIdentity)
            val fakeSni = if (rememberedOnly) emptyList() else withTimeoutOrNull(timeBox?.prepWindow(12_000L) ?: 12_000L) {
                kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                    com.example.vpn.smart.FakeSniRecovery.candidates(saved, resolveForRecovery, firewall,
                        com.example.vpn.smart.FakeSniMemory.state(currentIdentity),
                        com.example.vpn.sidecar.Md5SigSupport.supported())
                }
            }.orEmpty()
            if (fakeSni.isNotEmpty()) XrayLogManager.i("SMART", "Recovery fake-SNI: ${fakeSni.size} candidate(s) on ${firewall.title}; " +
                com.example.vpn.smart.FakeSniMemory.describe(currentIdentity) +
                (if (com.example.vpn.sidecar.Md5SigSupport.supported()) "; kernel has TCP_MD5SIG" else "; no TCP_MD5SIG"))
            val fakeBudget = com.example.vpn.smart.FakeSniRecovery.Budget()
            fun rememberFakeSni(profile: VlessProfile, passed: Boolean) {
                val v = com.example.vpn.smart.FakeSniRecovery.variantOf(profile) ?: return
                if (com.example.vpn.smart.NetworkIdentity.current(context) != currentIdentity) return
                com.example.vpn.smart.FakeSniMemory.record(currentIdentity, v, passed)
            }
            val cloudflareBlocked = ExperimentPlanner.cloudflareBlocked(cap)
            // Build 200 Iran rig: on a fresh install the recovery stage tried Psiphon, ByeDPI and Tor first and only failover,
            // minutes later, downloaded Lantern. Once this network's block signature says Iran, Lantern is fetched here
            // (bounded) and raced first in the parallel round.
            val iranianHere = !rememberedOnly && runCatching { com.example.vpn.smart.BlockAware.classify(context, cap,
                iranLike = firewall != com.example.vpn.connectivity.NetworkFirewalls.Firewall.OTHER || cloudflareBlocked).iranian }
                .getOrDefault(false)
            if (com.example.vpn.smart.IranFastPath.fetchLanternInRecovery(rememberedOnly = rememberedOnly,
                    lanternInstalled = com.example.vpn.sidecar.LanternRelayHop.available(),
                    lanternDownloadable = Sidecars.canDownload(com.example.vpn.sidecar.RadianceSidecar),
                    blockIranian = iranianHere)) {
                val binary = com.example.vpn.sidecar.RadianceSidecar.binary
                val waitMs = com.example.vpn.smart.IranFastPath.recoveryFetchWindow(deadlineMs - System.currentTimeMillis())
                if (timeBox != null) {
                    // The rescue box has no room for a download: it starts for the next connect, nothing waits for it.
                    runCatching { com.example.vpn.sidecar.EngineDownloads.download(context, binary) }
                    XrayLogManager.i("SMART", "Recovery: Lantern is not on this phone; its download started for the next connect " +
                        "(the rescue phase is time-boxed and does not wait for it).")
                } else if (waitMs > 0) {
                    onProgress("Downloading Lantern for this network")
                    XrayLogManager.i("SMART", "Recovery: this network blocks like Iran's filter and Lantern is not on this phone: " +
                        "downloading it first (up to ${waitMs / 1000}s), then it goes first.")
                    runCatching { com.example.vpn.sidecar.EngineDownloads.download(context, binary) }
                    val fetched = withTimeoutOrNull(waitMs) {
                        while (!com.example.vpn.sidecar.LanternRelayHop.available()) {
                            if (com.example.vpn.sidecar.EngineDownloads.progress.value[binary] is com.example.vpn.sidecar.EngineDownloads.Progress.Failed) break
                            delay(500)
                        }
                        com.example.vpn.sidecar.LanternRelayHop.available()
                    } ?: false
                    XrayLogManager.i("SMART", if (fetched) "Recovery: Lantern downloaded; it is raced first." else
                        "Recovery: Lantern did not download in time; the other recovery engines go on.")
                }
            }
            val lanternFirstHere = iranianHere && com.example.vpn.sidecar.LanternRelayHop.available()
            val caps = com.example.vpn.smart.RecoveryEngineCaps.Budget(
                com.example.vpn.smart.RecoveryEngineCaps.constrained(device.metered, cloudflareBlocked))
            val bridgeBook = com.example.vpn.smart.WebTunnelFailureBook.shared
            // WebTunnel bridges reset or misanswered repeatedly on this network in the last 6 h are left out.
            val seeds = bridgeBook.usable(currentIdentity, com.example.vpn.smart.RecoveryEngineCatalog.webTunnelSeeds())
            // Direct Psiphon failed to start here recently: Shir o Khorshid (Conduit, CDN fronting) goes before it.
            val psiphonDirectFailed = com.example.vpn.connections.PsiphonChainMemory.failedAt(currentIdentity) != null ||
                com.example.vpn.engine.registry.EngineLedger.shared.recentFailure(com.example.vpn.sidecar.PsiphonSidecar.ID, currentIdentity) != null
            // Build 179 device test: what carried verified traffic on this network in the last 24 h (per path, chains
            // included) goes first, and the explicit Shir o Khorshid over Lantern chain joins the pool only with that
            // evidence (VerifiedHereOrder).
            val pathOf: (VlessProfile) -> String = { com.example.vpn.diagnostics.EngineStages.engineOf(it) }
            val verifiedPaths = runCatching { com.example.vpn.smart.VerifiedHereOrder.verifiedPaths(
                com.example.vpn.engine.registry.EngineLedger.shared.pathResults(currentIdentity)) }.getOrDefault(emptySet())
            val evidencedChains = runCatching {
                com.example.vpn.smart.VerifiedHereOrder.evidenced(listOf(
                    com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod.SHIROKHORSHID_RADIANCE.profile()
                        .copy(id = "recovery-shirokhorshid-radiance")), verifiedPaths, pathOf)
                    .filter { com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(it) == null }
            }.getOrDefault(emptyList())
            if (verifiedPaths.isNotEmpty()) XrayLogManager.i("SMART", "Recovery: verified on this network in the last 24 h: " +
                verifiedPaths.joinToString(", ") { com.example.vpn.engine.registry.NetworkResults.title(it) } + "; these go first.")
            val builtIn = com.example.vpn.smart.RecoveryEngineCatalog.candidates(
                saved, seedBridges = seeds, tcpOnly = ExperimentPlanner.udpDead(cap), psiphonDirectFailed = psiphonDirectFailed
            ) + evidencedChains + fakeSni
            val poolProfiles = if (rememberedOnly) {
                val eligible = if (rememberedRadianceOnly) builtIn.filter { com.example.vpn.sidecar.RadianceSidecar.handles(it) } else builtIn
                com.example.vpn.smart.EngineRouteHints.preferred(context, currentIdentity, eligible).ifEmpty {
                    if (lanternFirst) builtIn.filter { com.example.vpn.sidecar.RadianceSidecar.handles(it) }.take(1) else emptyList()
                }
            } else if (timeBox != null) {
                // The plain saved configs were raced in the saved phase; the box is for the rescue tiers (saved DNS tunnels
                // and other engine configs stay).
                saved.filter { Sidecars.isEngineProfile(it) } + builtIn
            } else saved + builtIn
            val unordered = poolProfiles.distinctBy { com.example.vpn.connectivity.PathRef.of(it) }
                .filter { it.id !in exclude && com.example.vpn.connectivity.PathRef.of(it) !in exclude }
            // How this network blocks (BlockSignature: operator, cut style, UDP, silent/early-cut tunnels), in the app log,
            // and the engines ordered for it: ECH-dependent and (with UDP cut) UDP-heavy ones left out, fragment presets last.
            val blockClass = runCatching { com.example.vpn.smart.BlockAware.classify(context, cap,
                iranLike = firewall != com.example.vpn.connectivity.NetworkFirewalls.Firewall.OTHER || cloudflareBlocked) }.getOrNull()
            blockClass?.let { com.example.vpn.smart.BlockAware.log(it, "recovery") }
            val blockOrder = blockClass?.let { cls ->
                runCatching { com.example.vpn.smart.BlockAwareOrder.order(unordered, cls) { com.example.vpn.smart.BlockAware.traits(it) } }.getOrNull()
            }
            blockOrder?.let { r -> com.example.vpn.smart.BlockAware.describe(r) { it.name }?.let {
                XrayLogManager.i("SMART", com.example.core.SecretRedactor.redact(it)) } }
            val blockFactor: (VlessProfile) -> Double = { p ->
                blockClass?.let { runCatching { com.example.vpn.smart.BlockAwareOrder.decide(com.example.vpn.smart.BlockAware.traits(p), it).factor }
                    .getOrNull() } ?: 1.0
            }
            val all = blockOrder?.items ?: unordered
            if (all.isEmpty()) {
                summary.skip("no other saved config or recovery engine is available on this network")
                summaryOutcome = "no path (nothing available)"
                return FastRecoveryOutcome(null, 0, true, "no other saved config or recovery engine is available")
            }
            if (timeBox != null) com.example.vpn.autopilot.RescueLadder.SEAMS.forEach { (rung, why) -> summary.skip("${rung.title}: $why") }
            val families = all.map { it to familyOf(it) }
            // The engine ledger (LAB tests and real connects) adds what each engine did on this network:
            // one that just failed here is not restarted, one that just carried a request goes first.
            val ledger = com.example.vpn.engine.registry.EngineLedger.shared
            val ledgerNetwork = currentIdentity
            val engineIds = all.associate { it.id to Sidecars.forProfile(it)?.id }
            val recent = all.mapNotNull { p ->
                val ref = com.example.vpn.connectivity.PathRef.of(p)
                if (book.eligibility(ref) == com.example.vpn.connectivity.PathEligibility.RECENTLY_FAILED) p.id to "failed a real request on this network moments ago"
                else engineIds[p.id]?.takeUnless { it == "byedpi" || it == "tor" }?.let { ledger.recentFailure(it, ledgerNetwork) }?.let { p.id to it }
            }.toMap()
            val verifiedFingerprints = runCatching {
                com.example.vpn.smart.VerifiedHereOrder.evidenced(all.filter { Sidecars.isEngineProfile(it) }, verifiedPaths, pathOf).map { it.effectiveFingerprint }.toSet()
            }.getOrDefault(emptySet())
            val pool = FullAnalysis.select(families, plan.copy(budget = MAX_POOL), verifiedFingerprints)
            val byId = pool.associateBy { it.profile.id }
            val now0 = System.currentTimeMillis()
            val memory = tracker.current?.let { LabEvidence.priors(store.evidenceFor(it.contextKey), it.contextKey, now0, BuildConfig.VERSION_CODE) }.orEmpty()
            val lowBattery = device.charging != true && (device.batteryPercent ?: 100) < 20
            val planner = AdaptivePlanner(plan, cap, AdaptivePlanner.Priors(memory = memory, recentlyFailed = recent),
                AdaptivePlanner.Device(device.metered, lowBattery), AdaptivePlanner.Goal.CONNECT)
            val fakeFactor = com.example.vpn.smart.FakeSniRecovery.firewallFactor(firewall)
            val candidates = pool.associate { pk -> pk.profile.id to AdaptivePlanner.Candidate(
                pk.profile.id, pk.profile.name, pk.family, ipv6 = pk.profile.address.contains(':'),
                provenHere = engineIds[pk.profile.id]?.let { ledger.verifiedHere(it, ledgerNetwork) } == true,
                verifiedRecently = pk.profile.effectiveFingerprint in verifiedFingerprints,
                firewallFactor = (if (com.example.vpn.smart.FakeSniRecovery.isCandidate(pk.profile)) fakeFactor else 1.0) *
                    blockFactor(pk.profile)
            ) }
            planner.add(candidates.values.toList())
            // Stop the moment the attempt is cancelled (the user pressed Stop, or a newer Connect arrived),
            // not only when the time limit is reached: otherwise recovery runs on for up to its full window
            // and the connect lock it holds blocks the disconnect behind it.
            val attemptPolicy = com.example.vpn.smart.RecoveryAttemptPolicy()
            fun recordEngine(pk: FullAnalysis.Pick, r: EngineProbe.Result) {
                attemptPolicy.record(r.engineId, r.failure)
                XrayLogManager.i("SMART", "Recovery ${r.engineId}: ${r.failure ?: r.stage.title}")
                if (r.notTested) planner.notTested(pk.profile.id, r.failure ?: "not measured")
                else {
                    planner.record(pk.profile.id, r.outcomes, r.latencyMs, System.currentTimeMillis(), r.failure ?: r.stage.title, r.spanMs)
                    book.recordPath(com.example.vpn.connectivity.EvidenceSource.RECOVERY, com.example.vpn.connectivity.MeasurementType.ENGINE_REQUEST,
                        com.example.vpn.connectivity.PathRef.of(pk.profile), pk.family.name, r.stage.carriesTraffic, r.latencyMs,
                        if (r.stage.carriesTraffic) null else r.stage.name, detail = r.engineId)
                }
            }
            // Irancell, cf=0: the single capped WARP attempt (MASQUE over HTTP/2) before Tor and the other engines. cf=0 is a
            // plain-TLS probe to Cloudflare; Aether's MASQUE-H2 has its own name/edge fallbacks and ClientHello split.
            var irancellWarpTried = false
            val irancellWarp = heldBackAether?.takeIf {
                !rememberedOnly && com.example.vpn.sidecar.AetherSidecar.handles(it) &&
                    com.example.vpn.smart.VerifiedHereOrder.warpFirst(com.example.vpn.smart.RecoveryEngineCaps.irancellWarpFirst(
                        irancell = com.example.vpn.connections.ConnectionEngineRunner.irancell(com.example.vpn.connections.BuiltinMethodMemory.network()),
                        cloudflareBlocked = cloudflareBlocked, aetherHeldBack = true), verifiedPaths).also { first ->
                        if (!first && verifiedPaths.isNotEmpty() && cloudflareBlocked)
                            XrayLogManager.i("SMART", com.example.vpn.smart.VerifiedHereOrder.deferredWarpText(verifiedPaths))
                    }
            }
            if (irancellWarp != null && currentCoroutineContext().isActive) {
                irancellWarpTried = true
                onProgress("Irancell: one short WARP (MASQUE HTTP/2) attempt before Tor")
                XrayLogManager.i("SMART", "Recovery: Irancell with Cloudflare blocked (cf=0): one capped WARP attempt " +
                    "(MASQUE over HTTP/2, ${com.example.vpn.connections.IrancellWarp.BUDGET_MS / 1000}s) before Tor and the other engines.")
                val began = System.currentTimeMillis()
                // MAXIMUS Autopilot (P0 item 4): inside the rescue box the WARP attempt only takes what the engine rounds do not
                // need (their reserves stay free), at least the minimum an engine needs to start.
                val windowMs = if (timeBox != null) (com.example.vpn.autopilot.RescueLadder.window(
                    minOf(com.example.vpn.smart.RecoveryEngineCaps.IRANCELL_WARP_WINDOW_MS, timeBox.engineMs),
                    timeBox.remaining(System.currentTimeMillis()),
                    com.example.vpn.autopilot.RescueLadder.Pending(light = true, heavy = true, deferred = rescueDeferred))
                    ?: com.example.vpn.autopilot.RescueLadder.MIN_SLOT_MS)
                    else minOf(com.example.vpn.smart.RecoveryEngineCaps.IRANCELL_WARP_WINDOW_MS,
                    (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1L))
                summary.begin("irancell-warp")
                val r = withTimeoutOrNull(windowMs) {
                    engineWindow { EngineProbe.testProfile(context, irancellWarp, ENGINE_TIMEOUT_SEC, requests = 2, mode = mode, keep = true) }
                } ?: EngineProbe.Result(com.example.vpn.sidecar.AetherSidecar.ID, ConnectionStage.NOT_TESTED, null,
                    "WARP attempt stopped at its ${windowMs / 1000}s cap", false)
                attemptPolicy.record(r.engineId, r.failure)
                XrayLogManager.i("SMART", "Recovery irancell-warp: ${r.failure ?: r.stage.title}")
                summary.add("irancell-warp", System.currentTimeMillis() - began,
                    if (r.outcomes.lastOrNull() == true) "carried traffic" else "failed (${r.failure ?: r.stage.title})")
                if (com.example.vpn.smart.NetworkIdentity.current(context) != currentIdentity) {
                    com.example.vpn.sidecar.EngineHandoff.clear()
                    summaryOutcome = "network changed; results discarded"
                    return FastRecoveryOutcome(null, 0, false, "network changed during recovery; results discarded", true)
                }
                if (r.outcomes.lastOrNull() == true) {
                    summaryOutcome = "connected via irancell-warp"
                    return FastRecoveryOutcome(FastRecoveryResult(irancellWarp, familyOf(irancellWarp), r.latencyMs, PathStatus.VERIFIED,
                        true, 1), 1, false, "", irancellWarpTried = true)
                }
            }
            // Quick parallel round: the first candidate of each engine type at once (bounded, Tor excluded),
            // the first that carries a request wins and the rest are stopped. Unfinished checks stay fresh for
            // the serial search below; definitive failures are recorded so it does not repeat them.
            val parallel = com.example.vpn.smart.ParallelEngineRound.concurrency(device.metered, lowBattery)
            val roundOrder = pool.filter { Sidecars.isEngineProfile(it.profile) }
                .sortedWith(compareByDescending<FullAnalysis.Pick> {
                    it.family == PathFamily.RADIANCE && (candidates.getValue(it.profile.id).provenHere || lanternFirstHere)
                }.thenByDescending { planner.score(candidates.getValue(it.profile.id)) })
                .map { pk ->
                    val chain = com.example.vpn.sidecar.ChainRunner.readChain(pk.profile)
                    val engines = chain?.hops?.map { it.engineId }.orEmpty()
                        .ifEmpty { listOf(engineIds[pk.profile.id] ?: pk.profile.id) }
                    com.example.vpn.smart.ParallelEngineRound.Entry(
                        pk.profile.id, if (chain == null) engines.single() else engines.joinToString("+", prefix = "chain:"),
                        tor = pk.family in PathFamily.TOR_FAMILIES || TorSidecar.ID in engines,
                        engines = engines.toSet()
                    )
                }
            // Capped engines (ByeDPI on metered / cf=0 networks) run in the serial search, where their caps hold.
            val roundExclude = recent.keys + parallelExcluded(cap, pool) + (if (caps.constrained) pool.filter {
                caps.left(engineIds[it.profile.id]) != null }.map { it.profile.id } else emptyList())
            // Issue #463: in the rescue box the lighter tiers (DNS tunnels, no-config methods) get the first round and
            // Psiphon / Tor / Lantern the second, each round cut to the box's per-engine window.
            val roundGroups = if (rememberedOnly) emptyList()
                else if (timeBox != null) com.example.vpn.netaware.RescueBox.rounds(roundOrder) { it.engines }
                else listOf(roundOrder)
            var roundWon = false
            for ((roundIndex, group) in roundGroups.withIndex()) {
                if (roundWon || !currentCoroutineContext().isActive) break
                val round = com.example.vpn.smart.ParallelEngineRound.pick(group, exclude = roundExclude, limit = parallel)
                if (round.isEmpty()) continue
                // MAXIMUS Autopilot (P0 item 4): each round keeps the later rounds' reserve, so the heavy round (Psiphon, Tor,
                // chains) always gets its slot after the light one (DNS tunnels, MASQUE, clean IP).
                val laterHeavy = roundIndex < roundGroups.lastIndex
                val roundMs = if (timeBox != null) com.example.vpn.autopilot.RescueLadder.window(
                        minOf(com.example.vpn.smart.ParallelEngineRound.WINDOW_MS, timeBox.engineMs),
                        timeBox.remaining(System.currentTimeMillis()),
                        com.example.vpn.autopilot.RescueLadder.Pending(light = false, heavy = laterHeavy, deferred = rescueDeferred))
                    else com.example.vpn.smart.ParallelEngineRound.WINDOW_MS.takeIf { deadlineMs - System.currentTimeMillis() > it }
                if (roundMs == null) {
                    summary.skip("round ${roundIndex + 1} (${round.joinToString { it.engineKey }}): no time left in the rescue box")
                    if (laterHeavy) continue else break
                }
                if (timeBox != null) {
                    val tier = com.example.vpn.netaware.RescueBox.tierOf(round.flatMap { it.engines })
                    com.example.vpn.netaware.NetworkDecisionLog.record("rescue", "round ${roundIndex + 1} (${tier?.title ?: "engines"}, " +
                        "${roundMs / 1000} s): ${round.joinToString { it.engineKey }}")
                }
                onProgress("Checking ${round.size} recovery engines at once")
                XrayLogManager.i("SMART", "Recovery: parallel check of ${round.joinToString { it.engineKey }}")
                var outcome: com.example.vpn.smart.ParallelEngineRound.Outcome<EngineProbe.Result>? = null
                val parallelBegan = System.currentTimeMillis()
                summary.begin("parallel(${round.joinToString("+") { it.engineKey }})", parallelBegan)
                withTimeoutOrNull(if (timeBox != null) roundMs + ROUND_GRACE_MS else com.example.vpn.smart.ParallelEngineRound.WINDOW_MS + 15_000L) {
                    engineWindow {
                        outcome = com.example.vpn.smart.ParallelEngineRound.race<EngineProbe.Result>(round.map { e ->
                            val pk = byId.getValue(e.id)
                            e.id to { EngineProbe.testProfile(context, pk.profile, ENGINE_TIMEOUT_SEC, requests = 2, mode = mode, keep = true) }
                        }, passed = { it.outcomes.lastOrNull() == true }, timeoutMs = roundMs)
                        EngineProbe.Result("parallel", ConnectionStage.NOT_TESTED, null, null, true)
                    }
                }
                outcome?.finished?.forEach { (id, r) -> byId[id]?.let {
                    recordEngine(it, r)
                    if (!r.notTested) rememberFakeSni(it.profile, r.outcomes.lastOrNull() == true)
                } }
                summary.add("parallel(${round.joinToString("+") { it.engineKey }})", System.currentTimeMillis() - parallelBegan,
                    outcome?.winner?.let { "won by ${engineIds[it.first] ?: it.first}" } ?: "nothing carried traffic")
                outcome?.winner?.let { (id, _) ->
                    roundWon = true
                    XrayLogManager.i("SMART", "Recovery: ${byId[id]?.profile?.name?.let(com.example.core.SecretRedactor::redact)} won the parallel check")
                }
            }
            var lastFailure: String? = null
            loop@ while (currentCoroutineContext().isActive && System.currentTimeMillis() < deadlineMs) {
                when (val d = planner.decide(System.currentTimeMillis())) {
                    is AdaptivePlanner.Decision.Stop -> break@loop
                    is AdaptivePlanner.Decision.Wait -> { delay((d.untilMs - System.currentTimeMillis()).coerceIn(100, 3_000)); continue@loop }
                    is AdaptivePlanner.Decision.Test -> {
                        val pk = byId[d.candidate.id] ?: continue@loop
                        val checking = "${if (d.recheck) "Rechecking" else "Testing"} ${pk.family.title}"
                        onProgress(listOfNotNull(checking, lastFailure).joinToString(" · "))
                        lastFailure = null
                        val engine = Sidecars.forProfile(pk.profile)
                        val dependencies = com.example.vpn.sidecar.ChainRunner.readChain(pk.profile)?.hops?.map { it.engineId }
                            ?: listOfNotNull(engine?.id)
                        if (attemptPolicy.skip(dependencies)) {
                            planner.notTested(pk.profile.id, "registration already failed for this engine in this search")
                            continue@loop
                        }
                        if (Sidecars.isEngineProfile(pk.profile)) {
                            val remaining = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1)
                            // No engine can start and carry a request in a few seconds; starting one now
                            // only logs a "timed out after 0s" test at the very end of the search.
                            if (timeBox == null && remaining < MIN_ENGINE_WINDOW_MS) break@loop
                            // Cap startup and traffic validation at the remaining overall budget.
                            // Cancellation releases the child processes before the next route starts.
                            val usualMs = com.example.vpn.smart.RecoveryAttemptPolicy.window(engine?.id, remaining, smartLongSearch)
                            // Issue #463: in the rescue box every engine (Psiphon, Tor, Lantern too) gets the box's own window.
                            val normalMs = if (timeBox != null) timeBox.engineWindow(usualMs, System.currentTimeMillis()) ?: break@loop else usualMs
                            // Metered or cf=0: ByeDPI and Tor share hard per-search caps (RecoveryEngineCaps).
                            val fake = com.example.vpn.smart.FakeSniRecovery.isCandidate(pk.profile)
                            val capWindow = caps.window(engine?.id, normalMs)
                            val windowMs = if (fake && capWindow != null) fakeBudget.window(capWindow) else capWindow
                            if (windowMs == null && capWindow != null) {
                                planner.notTested(pk.profile.id, "fake-SNI time for this search is used up")
                                summary.add("byedpi", 0, "skipped (fake-SNI budget used up)")
                                continue@loop
                            }
                            if (windowMs == null) {
                                planner.notTested(pk.profile.id, "${engine?.id} time cap for this search is used up")
                                summary.add(engine?.id ?: "chain", 0, "skipped (cap used up)")
                                continue@loop
                            }
                            val torBridges = if (engine?.id == TorSidecar.ID) runCatching { TorSidecar.bridges(pk.profile) }.getOrDefault(emptyList()) else emptyList()
                            if (torBridges.isNotEmpty() && torBridges.all { it.startsWith("webtunnel ") } &&
                                bridgeBook.usable(currentIdentity, torBridges).isEmpty()) {
                                planner.notTested(pk.profile.id, "every WebTunnel bridge of it failed on this network in the last 6 h")
                                summary.add("tor", 0, "skipped (WebTunnel bridges dropped here)")
                                continue@loop
                            }
                            val began = System.currentTimeMillis()
                            summary.begin(engine?.id ?: "chain", began)
                            val watched = if (caps.constrained) watchFor(engine?.id, began, torBridges) else null
                            var aborted: String? = null
                            val r = try {
                                withTimeoutOrNull(windowMs) {
                                    abortable({ watched?.abortReason?.invoke(System.currentTimeMillis())?.also { aborted = it } }) {
                                        engineWindow { EngineProbe.testProfile(context, pk.profile, ENGINE_TIMEOUT_SEC, requests = 2, mode = mode, keep = true) }
                                    }
                                }
                            } finally { watched?.close() }
                            val spent = System.currentTimeMillis() - began
                            caps.charge(engine?.id, spent)
                            if (fake) fakeBudget.charge(spent)
                            watched?.dropped?.invoke().orEmpty().forEach { host ->
                                bridgeBook.drop(currentIdentity, host)
                                XrayLogManager.w("SMART", "Recovery tor: WebTunnel bridge ${com.example.core.SecretRedactor.redact(host)} dropped " +
                                    "for ${com.example.vpn.smart.RecoveryEngineCaps.BRIDGE_MEMORY_MS / 3_600_000} h on this network " +
                                    "(reset or unrecognized reply ${com.example.vpn.smart.RecoveryEngineCaps.BRIDGE_FAILURES_TO_DROP}+ times)")
                            }
                            val capped = windowMs < normalMs
                            val result = r ?: EngineProbe.Result(engine?.id ?: "chain", ConnectionStage.NOT_TESTED, null,
                                when {
                                    aborted != null -> "stopped early: $aborted"
                                    capped -> "stopped at its ${windowMs / 1000}s cap on this network"
                                    else -> "engine startup or traffic verification timed out after ${windowMs / 1000}s"
                                }, false)
                            summary.add(engine?.id ?: "chain", spent, when {
                                result.outcomes.lastOrNull() == true -> "carried traffic"
                                aborted != null -> "aborted ($aborted)"
                                r == null && capped -> "capped"
                                r == null -> "timed out"
                                else -> "failed (${result.failure ?: result.stage.title})"
                            })
                            recordEngine(pk, result)
                            // A plain timeout at the cap says nothing about this decoy or TTL; a result or a watch abort does.
                            if (fake && !result.notTested && (r != null || aborted != null))
                                rememberFakeSni(pk.profile, result.outcomes.lastOrNull() == true)
                            if (result.outcomes.lastOrNull() != true && result.failure != null) {
                                lastFailure = com.example.core.SecretRedactor.redact(result.failure).take(140)
                                onProgress("Trying another route · $lastFailure")
                            }
                        } else {
                            val began = System.currentTimeMillis()
                            when (val o = com.example.vpn.Abandonable.run { RealDelayProbe.measure(listOf(pk.profile), budget.probeTimeoutSec).first() }) {
                                is RealDelayProbe.Outcome.Delay -> planner.record(pk.profile.id, listOf(true), o.latencyMs, System.currentTimeMillis())
                                    .also { summary.add("saved config", System.currentTimeMillis() - began, "carried traffic") }
                                is RealDelayProbe.Outcome.Failed -> planner.record(pk.profile.id, listOf(false), null, System.currentTimeMillis(), o.reason)
                                    .also { summary.add("saved config", System.currentTimeMillis() - began, "failed") }
                                is RealDelayProbe.Outcome.NotRun -> planner.notTested(pk.profile.id, o.reason)
                            }
                        }
                    }
                }
            }
            if (com.example.vpn.smart.NetworkIdentity.current(context) != currentIdentity) {
                com.example.vpn.sidecar.EngineHandoff.clear()
                summaryOutcome = "network changed; results discarded"
                return FastRecoveryOutcome(null, 0, false, "network changed during recovery; results discarded", irancellWarpTried)
            }
            val tested = planner.tracks().count { it.outcomes.isNotEmpty() }
            val best = planner.verifiedFamilies().firstOrNull() ?: planner.best()
            if (best != null) {
                val pk = byId.getValue(best.candidate.id)
                XrayLogManager.i("LAB", "Connect recovery: ${pk.profile.name} (${pk.family.title}) carried real traffic after $tested test(s).")
                summaryOutcome = "connected via ${engineIds[pk.profile.id] ?: "saved config"}"
                return FastRecoveryOutcome(FastRecoveryResult(pk.profile, pk.family, best.bestLatency, best.status,
                    Sidecars.isEngineProfile(pk.profile), tested), tested, false, "", irancellWarpTried)
            }
            val available = families.map { it.second }.filter { it !in plan.skip }.toSet()
            val exhausted = EmergencyRecovery.conclude(cap, planner.tracks(), available) != null
            if (exhausted) book.markRecoveryExhausted()
            val why = when {
                System.currentTimeMillis() >= deadlineMs -> "the recovery time limit was reached after $tested test(s)"
                exhausted -> "every available family was tested and none carried traffic"
                else -> "no candidate carried traffic ($tested tested)"
            }
            summaryOutcome = "no path ($why)"
            return FastRecoveryOutcome(null, tested, exhausted, why, irancellWarpTried)
        } finally {
            // One line for the whole escalation: each engine, the time it took, and what came of it.
            if (!summary.isEmpty() || !rememberedOnly) XrayLogManager.i("SMART", summary.line(summaryOutcome))
            testLock.unlock()
        }
    }

    /** Live watch of one capped engine test, fed by [com.example.vpn.sidecar.EngineSignals]. */
    private class Watched(
        val abortReason: (Long) -> String?,
        val dropped: () -> Set<String>,
        private val subscription: AutoCloseable
    ) : AutoCloseable {
        override fun close() { runCatching { subscription.close() } }
    }

    /** ByeDPI: consecutive receive timeouts. Tor: bootstrap progress and WebTunnel bridge failures. Null otherwise. */
    private fun watchFor(engineId: String?, startedAt: Long, bridges: List<String>): Watched? = when (engineId) {
        com.example.vpn.sidecar.ByedpiSidecar.ID -> {
            val w = com.example.vpn.smart.RecoveryEngineCaps.ByedpiWatch()
            val sub = com.example.vpn.sidecar.EngineSignals.subscribe { source, line ->
                if (source == com.example.vpn.sidecar.ByedpiSidecar.ID) w.saw(line) else Unit
            }
            Watched({ w.abortReason() }, { emptySet() }, sub)
        }
        TorSidecar.ID -> {
            val w = com.example.vpn.smart.RecoveryEngineCaps.TorWatch(startedAt)
            bridges.forEach(w::bridge)
            val sub = com.example.vpn.sidecar.EngineSignals.subscribe { source, line ->
                when (source) {
                    "tor-bridge" -> w.bridge(line)
                    "tor", "lyrebird" -> w.saw(line, System.currentTimeMillis())
                    else -> Unit
                }
            }
            Watched({ now -> w.abortReason(now) }, { w.dropped() }, sub)
        }
        else -> null
    }

    /** Runs [block], cancelling it (and its engine, through runInterruptible) as soon as [abort] gives a reason. */
    private suspend fun <T> abortable(abort: () -> String?, block: suspend () -> T): T? = coroutineScope {
        val work = async { block() }
        while (!work.isCompleted) {
            if (abort() != null) { work.cancel(); return@coroutineScope null }
            delay(250)
        }
        work.await()
    }

    /**
     * Candidates kept out of the parallel round; they still run in the serial search. Cloudflare blocked here (cf=0):
     * WARP MASQUE, Matrix Transport and Aether wait for the end instead of taking a slot in the first round.
     */
    private fun parallelExcluded(cap: NetworkCapabilityProfile?, pool: List<FullAnalysis.Pick>): Set<String> =
        pool.filter { it.family == PathFamily.PSIPHON_RADIANCE ||
            ExperimentPlanner.cloudflareDeferred(cap, it.family, Sidecars.forProfile(it.profile)?.id) ||
            // 2026-12-03 roadmap: UDP measured dead here (network profile): a UDP family cannot win the quick round.
            (it.family.udp && ExperimentPlanner.udpDead(cap)) }
            .map { it.profile.id }.toSet()

    /** The family of a saved config from its fields: Tor by its bridge transport, Mihomo by its proxy type. */
    private fun familyOf(p: VlessProfile): PathFamily {
        val chain = com.example.vpn.sidecar.ChainRunner.readChain(p)
        val engine = if (chain != null) "chain" else Sidecars.forProfile(p)?.id
        val detail = when (engine) {
            "chain" -> chain!!.hops.joinToString(",") { it.engineId }
            "matrix-transport" -> com.example.vpn.sidecar.MatrixTransportSidecar.mode(p)
            "tor" -> runCatching { TorSidecar.bridges(p).firstOrNull()?.substringBefore(' ') }.getOrNull() ?: "invalid"
            "mihomo" -> MihomoSidecar.proxyOf(p)?.let { o ->
                val type = o.optString("type").lowercase()
                if (type == "wireguard" && o.has("amnezia-wg-option")) "wireguard+awg" else type
            }
            else -> null
        }
        return PathFamily.of(p, engine, detail)
    }

    /**
     * Optional AI checkpoint: the advisor sees the state, the restrictions and family titles with this run's
     * pass/fail counts only (no network key, address, config name or credential). Its answer passes a
     * schema check (family names), a capability check (families with a saved, untested-or-tested config
     * that the plan does not skip), and can only reorder; the experiments stay deterministic, and an AI
     * failure or timeout changes nothing.
     */
    private suspend fun aiCheckpoint(
        moment: String,
        reading: NetworkStateReading?,
        plan: ExperimentPlanner.Plan,
        available: Set<PathFamily>,
        planner: AdaptivePlanner
    ): List<PathFamily> {
        val advisor = familyAdvisor ?: return emptyList()
        val offered = available.filter { it !in plan.skip }
        if (offered.size < 2) return emptyList()
        val brief = buildString {
            appendLine("Checkpoint: $moment.")
            appendLine("Network state: ${reading?.primary?.title ?: "Unknown"}; restrictions: ${reading?.restrictions.orEmpty().joinToString { it.title }.ifBlank { "none measured" }}.")
            appendLine("Plan: ${plan.mode.title}.")
            offered.forEach { f ->
                val mine = planner.tracks().filter { it.candidate.family == f && it.outcomes.isNotEmpty() }
                appendLine("- ${f.name}: " + if (mine.isEmpty()) "not tested yet" else "${mine.count { it.passes > 0 }}/${mine.size} configs passed")
            }
        }
        val answer = withTimeoutOrNull(AI_TIMEOUT_MS) { runCatching { advisor(brief, offered.map { it.name }) }.getOrNull() } ?: return emptyList()
        val valid = AiCheckpoint.validate(answer, offered.toSet())
        if (valid.isNotEmpty()) {
            planner.hint(valid)
            XrayLogManager.i("LAB", "AI checkpoint ($moment): ${valid.joinToString { it.title }} first; order only.")
        }
        return valid
    }

    /** DNS request loss, timing and suspected rate limiting on the best usable resolver. */
    private suspend fun measureBurst(ctx: NetworkContext, resolvers: List<ResolverIntelligence.Result>): ResolverIntelligence.Burst? {
        if (!tracker.isCurrent(ctx.sessionId)) return null
        val best = resolvers.firstOrNull { it.usable && it.networkKey == ctx.networkKey } ?: return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = NetworkCapabilityDetector.physical(cm) ?: return null
        val result = kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
            runCatching { ResolverIntelligence.burst(network, best) }.getOrNull()
        }
        currentCoroutineContext().ensureActive()
        return result.takeIf { tracker.isCurrent(ctx.sessionId) && NetworkCapabilityDetector.physical(cm) == network }
    }

    /** Bounded resolver checks on the phone's own network, saved per network with an expiry. */
    private suspend fun measureResolvers(ctx: NetworkContext): List<ResolverIntelligence.Result> {
        currentCoroutineContext().ensureActive()
        if (!tracker.isCurrent(ctx.sessionId)) return emptyList()
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = NetworkCapabilityDetector.physical(cm) ?: return emptyList()
        val own = runCatching { cm.getLinkProperties(network)?.dnsServers.orEmpty() }.getOrDefault(emptyList())
        // Read only. Probing user-supplied resolvers must not overwrite strict/manual profile policy.
        val manual = runCatching {
            loadAllProfiles().take(48).flatMap { profile ->
                when {
                    com.example.vpn.sidecar.SoarSidecar().handles(profile) -> {
                        val o = com.example.vpn.sidecar.SoarSidecar.config(profile).getJSONArray("resolvers")
                        (0 until o.length()).map { o.getString(it) }
                    }
                    com.example.vpn.sidecar.CottenDnsSidecar().handles(profile) ->
                        com.example.vpn.sidecar.CottenDnsSidecar.settings(profile).resolvers
                    else -> emptyList()
                }
            }.distinct().take(48)
        }.getOrDefault(emptyList())
        val bundled = com.example.vpn.BundledResolvers.labSample(ctx.networkKey)
        val candidates = (ResolverIntelligence.candidates(own, manual, max = 16) +
            bundled.map { ResolverIntelligence.Candidate("Bundled DNS", it, "bundled") })
            .distinctBy { it.address to it.port }
        val cache = store.resolversFor(ctx.networkKey)
        val wanted = candidates.map { it.address to it.port }.toSet()
        if (ResolverIntelligence.reusable(cache) &&
            cache.map { it.address to it.port }.toSet() == wanted) {
            return ResolverIntelligence.rankForDnsTunnel(cache, ctx.networkKey)
        }
        // Keep a resolver pack from launching a burst of parallel sockets on a metered network.
        val results = coroutineScope {
            val dispatcher = Dispatchers.IO.limitedParallelism(4)
            candidates.map { candidate ->
                async(dispatcher) {
                    try {
                        ResolverIntelligence.evaluate(network, candidate, ctx.networkKey)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }
        // The captured Android Network owns these measurements. Do not publish them after handover.
        currentCoroutineContext().ensureActive()
        if (!tracker.isCurrent(ctx.sessionId) || NetworkCapabilityDetector.physical(cm) != network) return emptyList()
        store.saveResolvers(ctx.networkKey, results)
        return ResolverIntelligence.rankForDnsTunnel(results, ctx.networkKey)
    }

    /** One ranked row from what the planner recorded for a config (and the engine result, for engine configs). */
    private fun methodOf(pk: FullAnalysis.Pick, t: AdaptivePlanner.Track, r: EngineProbe.Result?): RankedMethod {
        val status = t.status
        val attempts = t.outcomes.size
        val stage = when {
            status == PathStatus.VERIFIED -> ConnectionStage.STABILITY_VERIFIED
            t.passes > 0 -> r?.stage?.takeIf { it.carriesTraffic }?.let { minOf(it, ConnectionStage.DNS_THROUGH_TUNNEL_PASSED) } ?: ConnectionStage.APPLICATION_REQUEST_PASSED
            else -> r?.stage ?: ConnectionStage.NOT_TESTED
        }
        val via = if (r != null) " through the ${r.engineId} engine" + if (pk.family == PathFamily.DNS_TUNNEL) " (${EngineProbe.dnsTunnelStage(r).name.lowercase().replace('_', ' ')})" else "" else ""
        val why = when (status) {
            PathStatus.VERIFIED -> "${t.passes} real requests passed$via, ${FullAnalysis.STABLE_WINDOW_MS / 1000}s+ apart"
            PathStatus.DEGRADED -> "passed$via, then failed its recheck"
            PathStatus.CANDIDATE -> "one real request passed$via; not rechecked yet"
            PathStatus.NOT_TESTED -> "not tested: ${t.notTested ?: "not reached"}"
            else -> t.failure ?: "no real request passed"
        }
        return RankedMethod(pk.profile.id, pk.profile.name, pk.family, status, stage, t.bestLatency,
            FullAnalysis.confidence(t.passes, attempts), why, attempts, t.passes)
    }

    /** Runs the ordinary experiment on one failed saved config and reports its best copy, if one passed. */
    private suspend fun deriveFor(failed: RankedMethod, cap: NetworkCapabilityProfile?, ctx: NetworkContext): RankedMethod? {
        val parent = loadProfile(failed.profileId) ?: return null
        val now = System.currentTimeMillis()
        val id = store.newExperimentId()
        val reason = categoryOf(analysisFailures[failed.profileId] ?: failed.why, parent, cap)
        val builds = generator.generate(id, parent, reason, cap, endpoints = endpoints.validated(ctx.vpnKey),
            retired = store.retiredMutations(ctx.contextKey, parent.effectiveFingerprint), max = budget.maxCandidates)
        val copies = builds.mapNotNull { b -> b.profile?.let { b.candidate.candidateId to it } }.toMap()
        if (copies.isEmpty()) return null
        val e = LabExperiment(id, ctx.sessionId, ctx.contextKey, ctx.label, parent.id, parent.effectiveFingerprint, reason, ExperimentState.CREATED, now,
            candidates = builds.map { it.candidate }, note = "Full analysis: safe copies of ${parent.name}.")
        store.saveExperiment(e)
        recentStarts.addLast(now)
        run(e, copies, budget, parent, ctx)
        val result = store.experiments().firstOrNull { it.experimentId == id } ?: return null
        val best = result.best ?: return null
        val verified = result.state == ExperimentState.VERIFIED
        return RankedMethod(parent.id, "${parent.name} · ${store.strategyLabel(best.mutationProfileId)}", failed.family,
            if (verified) PathStatus.VERIFIED else PathStatus.CANDIDATE,
            if (best.stats.successes >= 2) ConnectionStage.STABILITY_VERIFIED else ConnectionStage.APPLICATION_REQUEST_PASSED,
            best.stats.medianLatencyMs, FullAnalysis.confidence(best.stats.successes, best.stats.attempts),
            "safe copy (${result.experimentId}) passed ${best.stats.successes}/${best.stats.attempts} real requests; the saved config is unchanged", best.stats.attempts, best.stats.successes)
    }

    private fun launchJob(block: suspend () -> Unit) {
        if (job?.isActive == true) { publish(message = "An experiment is already running."); return }
        job = scope.launch {
            try {
                block()
            } catch (c: kotlinx.coroutines.CancellationException) {
                step(null, LabStep.State.SKIPPED)
                publish(running = null, message = "Experiment cancelled. Nothing was changed.")
                throw c
            } catch (e: Exception) {
                publish(running = null, message = "LAB stopped: ${e.message}")
            }
        }
    }

    /** An AI reading becomes an unverified discovery card; it never changes a measurement or a state. */
    fun recordAdvice(explanation: String, patterns: List<String>, confidence: Double, model: String) {
        if (explanation.isBlank()) return
        val ctx = tracker.current
        store.addDiscovery(LabDiscovery("advice-${ctx?.contextKey ?: "none"}", LabDiscovery.Kind.NETWORK_BEHAVIOR,
            "LAB Agent: " + (patterns.firstOrNull() ?: "reading of ${ctx?.label ?: "this network"}"),
            explanation + " (AI reading, not a measurement.)", "LAB Agent · $model", confidence.coerceIn(0.0, 1.0), false, System.currentTimeMillis()))
        publish()
    }

    /**
     * Tests one change the LAB Agent suggested, only if the user asks. The suggestion goes through the same
     * allowlist and security gate as every candidate; a refused one is reported and never tested.
     */
    fun testSuggestion(profileId: String, field: String, value: String) = launchJob {
        val parent = loadProfile(profileId) ?: return@launchJob publish(message = "That config no longer exists.")
        val (verdict, copy) = CandidateMutationPolicy.checkRequest(parent, mapOf(field to value))
        if (copy == null) return@launchJob publish(message = "LAB refused the suggestion: ${verdict.reason}")
        if (tracker.current == null) refreshNetwork()
        val ctx = tracker.current ?: return@launchJob publish(message = "No network to test on.")
        val now = System.currentTimeMillis()
        refusal(true, parent.effectiveFingerprint, now)?.let { return@launchJob publish(message = it) }
        recentStarts.addLast(now)
        val id = store.newExperimentId()
        val mutation = CandidateGenerator.suggestionId(field, value)
        val cand = LabCandidate(CandidateGenerator.idOf(id, mutation, null), id, parent.id, parent.effectiveFingerprint, mutation, null,
            BpbRecoveryEngine.diff(parent, copy) + if (field == "targetStrategy") listOf(com.example.vpn.connectivity.FieldChange(field, parent.targetStrategy, value)) else emptyList(),
            now, true, null, PromotionState.EXPERIMENTAL)
        steps.clear()
        steps += LabStep("LAB Agent suggestion checked by the security gate", LabStep.State.DONE, "$field passed")
        listOf(STEP_TESTING, STEP_STABILITY, STEP_DONE).forEach { steps += LabStep(it, LabStep.State.PENDING) }
        val e = LabExperiment(id, ctx.sessionId, ctx.contextKey, ctx.label, parent.id, parent.effectiveFingerprint, null, ExperimentState.CREATED, now,
            candidates = listOf(cand), aiRecommendationId = "lab-agent", note = "Testing a LAB Agent suggestion.")
        store.saveExperiment(e)
        run(e, mapOf(cand.candidateId to copy), budget, parent, ctx)
    }

    private suspend fun runExperiment(profileId: String, userStarted: Boolean) {
        if (!userStarted && !store.automation().mayExperiment) return
        val parent = loadProfile(profileId) ?: return publish(message = "That config no longer exists.")
        val now = System.currentTimeMillis()
        refusal(userStarted, parent.effectiveFingerprint, now)?.let { return publish(message = it) }
        recentStarts.addLast(now)
        lastStartForConfig[parent.effectiveFingerprint] = now
        steps.clear()
        LIVE_STEPS.forEach { steps += LabStep(it, LabStep.State.PENDING) }

        step(STEP_BASELINE, LabStep.State.RUNNING)
        refreshNetwork(userStarted)
        val ctx = tracker.current ?: return fail(STEP_BASELINE, "No network outside the VPN.")
        val cap = NetworkCapabilityDetector.last
        val reading = _state.value.networkState
        if (!userStarted) ExperimentPlanner.automaticRefusal(reading)?.let { return fail(STEP_BASELINE, it) }
        step(STEP_BASELINE, LabStep.State.DONE, "${ctx.label} · ${ctx.families}" + (reading?.let { " · ${it.primary.title}" } ?: ""))
        step(STEP_DNS, cap?.dnsWorking.asStep(), measuredWord(cap?.dnsWorking))
        step(STEP_IPV6, cap?.ipv6Available.asStep(), measuredWord(cap?.ipv6Available))
        step(STEP_TLS, cap?.tlsAvailable.asStep(), measuredWord(cap?.tlsAvailable))

        step(STEP_TRANSPORT, LabStep.State.RUNNING, parent.name)
        val baseline = withContext(Dispatchers.IO) { RealDelayProbe.measure(parent, budget.probeTimeoutSec) }
        val category = when (baseline) {
            is RealDelayProbe.Outcome.NotRun -> return fail(STEP_TRANSPORT, "Could not test (${baseline.reason}). Nothing was changed.")
            is RealDelayProbe.Outcome.Delay -> {
                step(STEP_TRANSPORT, LabStep.State.DONE, "Works as it is (${baseline.latencyMs} ms)")
                steps.replaceAll { if (it.state == LabStep.State.PENDING) it.copy(state = LabStep.State.SKIPPED) else it }
                return publish(message = "${parent.name} already works here (${baseline.latencyMs} ms); nothing to test.")
            }
            is RealDelayProbe.Outcome.Failed -> categoryOf(baseline.reason, parent, cap)
        }
        step(STEP_TRANSPORT, LabStep.State.FAILED, FailureClassifier.assess(category).text)

        step(STEP_CANDIDATES, LabStep.State.RUNNING)
        val id = store.newExperimentId()
        val builds = generator.generate(
            id, parent, category, cap,
            endpoints = endpoints.validated(ctx.vpnKey),
            retired = store.retiredMutations(ctx.contextKey, parent.effectiveFingerprint),
            max = budget.maxCandidates
        )
        if (builds.isEmpty()) return fail(STEP_CANDIDATES, "No safe change applies to this failure; the original config is left as it is.")
        step(STEP_CANDIDATES, LabStep.State.DONE, "${builds.size} copies")
        val passed = builds.count { it.profile != null }
        step(STEP_SECURITY, if (passed > 0) LabStep.State.DONE else LabStep.State.FAILED, "$passed of ${builds.size} passed")

        val created = LabExperiment(
            id, ctx.sessionId, ctx.contextKey, ctx.label, parent.id, parent.effectiveFingerprint, category,
            ExperimentState.CREATED, now, candidates = builds.map { it.candidate },
            note = FailureClassifier.assess(category).text
        )
        store.saveExperiment(created)
        val copies = builds.mapNotNull { b -> b.profile?.let { b.candidate.candidateId to it } }.toMap()
        run(created, copies, budget, parent, ctx)
    }

    /** Network Memory: a returning network rechecks what worked there once before anything broader runs. */
    private suspend fun revalidate(ctx: NetworkContext, profiles: List<VerifiedNetworkProfile>, userStarted: Boolean) {
        val now = System.currentTimeMillis()
        val first = profiles.firstOrNull() ?: return
        refusal(userStarted, first.parentFingerprint, now)?.let { if (userStarted) publish(message = it); return }
        // One original config per recheck, so results and any AUTO_APPLY stay with the right config.
        val parent = loadProfile(first.parentProfileId) ?: return
        recentStarts.addLast(now)
        val id = store.newExperimentId()
        val built = profiles.filter { it.parentFingerprint == first.parentFingerprint }.mapNotNull { v ->
            val copy = generator.rebuild(parent, v.mutationProfileId, v.endpoint) ?: return@mapNotNull null
            LabCandidate(
                CandidateGenerator.idOf(id, v.mutationProfileId, v.endpoint), id, parent.id, parent.effectiveFingerprint, v.mutationProfileId,
                v.endpoint, BpbRecoveryEngine.diff(parent, copy).map { if (it.field == "address") it.copy(from = "original") else it },
                now, true, null, PromotionState.EXPERIMENTAL
            ) to copy
        }
        if (built.isEmpty()) return
        steps.clear()
        steps += LabStep(STEP_RECHECK, LabStep.State.DONE, "${ctx.label}: ${built.size} profile(s) that worked here before")
        listOf(STEP_TESTING, STEP_STABILITY, STEP_DONE).forEach { steps += LabStep(it, LabStep.State.PENDING) }
        val e = LabExperiment(id, ctx.sessionId, ctx.contextKey, ctx.label, parent.id, parent.effectiveFingerprint, null,
            ExperimentState.CREATED, now, candidates = built.map { it.first }, note = "Recheck on a returning network.")
        run(e, built.associate { it.first.candidateId to it.second }, budget.copy(rounds = 1), parent, ctx)
    }

    private suspend fun run(e: LabExperiment, copies: Map<String, VlessProfile>, b: LabBudget, parent: VlessProfile, ctx: NetworkContext) {
        var round = 0
        val result = ExperimentEngine(b, policy).run(e, copies, ::test, { tracker.isCurrent(ctx.sessionId) }) { x ->
            store.saveExperiment(x)
            when (x.state) {
                ExperimentState.TESTING -> {
                    round = x.measurements.map { it.stage }.distinct().size + 1
                    step(STEP_TESTING, LabStep.State.RUNNING, "Round ${round.coerceAtMost(b.rounds)} of ${b.rounds} · ${x.candidates.count { it.securityPassed }} copies")
                }
                ExperimentState.VERIFYING -> {
                    step(STEP_TESTING, LabStep.State.DONE, "${x.measurements.size} real requests")
                    step(STEP_STABILITY, LabStep.State.RUNNING)
                }
                else -> Unit
            }
            publish(running = x.takeIf { !it.state.terminal })
        }
        val ok = result.state == ExperimentState.VERIFIED || result.state == ExperimentState.CANDIDATE
        if (result.state != ExperimentState.CANCELLED && result.state != ExperimentState.REJECTED) {
            step(STEP_STABILITY, if (ok) LabStep.State.DONE else LabStep.State.FAILED, result.best?.let { "${it.candidateId} · ${(it.stats.successRate * 100).toInt()}%" } ?: "")
        }
        step(STEP_DONE, if (ok) LabStep.State.DONE else LabStep.State.FAILED, result.state.name.lowercase().replaceFirstChar { it.uppercase() })
        steps.replaceAll { if (it.state == LabStep.State.PENDING || it.state == LabStep.State.RUNNING) it.copy(state = LabStep.State.SKIPPED) else it }
        finish(result, parent, ctx)
    }

    private fun Boolean?.asStep() = when (this) { true -> LabStep.State.DONE; false -> LabStep.State.FAILED; null -> LabStep.State.SKIPPED }
    private fun measuredWord(v: Boolean?) = when (v) { true -> "Works"; false -> "Blocked or unavailable"; null -> "Not measured" }

    private fun step(title: String?, state: LabStep.State, detail: String = "") {
        if (title == null) {
            steps.replaceAll { if (it.state == LabStep.State.RUNNING || it.state == LabStep.State.PENDING) it.copy(state = state) else it }
        } else {
            val i = steps.indexOfFirst { it.title == title }
            val s = LabStep(title, state, detail)
            if (i >= 0) steps[i] = s else steps += s
            if (state != LabStep.State.PENDING) log("$title: ${state.name.lowercase()}${if (detail.isNotBlank()) " · $detail" else ""}")
        }
        publish()
    }

    private fun fail(title: String, why: String) {
        step(title, LabStep.State.FAILED, why)
        steps.replaceAll { if (it.state == LabStep.State.PENDING) it.copy(state = LabStep.State.SKIPPED) else it }
        publish(running = null, message = why)
    }

    private fun log(line: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        log.addLast("$t $line")
        while (log.size > 80) log.removeFirst()
    }

    private suspend fun test(profiles: List<VlessProfile>): List<TestOutcome> = withContext(Dispatchers.IO) {
        RealDelayProbe.measure(profiles, budget.probeTimeoutSec).map { o ->
            when (o) {
                is RealDelayProbe.Outcome.Delay -> TestOutcome.passed(o.latencyMs)
                is RealDelayProbe.Outcome.Failed -> TestOutcome.failed(categoryOf(o.reason, null, NetworkCapabilityDetector.last))
                is RealDelayProbe.Outcome.NotRun -> TestOutcome.notRun()
            }
        }
    }

    private fun finish(result: LabExperiment, parent: VlessProfile, ctx: NetworkContext) {
        store.saveExperiment(result)
        val changed = store.absorb(result, policy)
        val now = System.currentTimeMillis()
        changed.filter { it.state == PromotionState.VERIFIED }.forEach { v ->
            store.addDiscovery(LabDiscovery("verified-${v.profileId}", LabDiscovery.Kind.PROFILE_VERIFIED,
                "${v.strategy} works on ${v.networkLabel}", "${parent.name}: ${v.stats.successes}/${v.stats.attempts} real requests passed" +
                    (v.stats.medianLatencyMs?.let { ", median $it ms" } ?: "") + ".", "Measured on this phone", v.confidence, true, now))
            if (store.automation() == AutomationLevel.AUTO_APPLY) apply(v, parent, ctx)
        }
        changed.filter { it.state == PromotionState.DEGRADED || it.state == PromotionState.RETIRED }.forEach { v ->
            store.addDiscovery(LabDiscovery("degraded-${v.profileId}", LabDiscovery.Kind.PROFILE_DEGRADED,
                "${v.strategy} stopped working on ${v.networkLabel}", "It is ${v.state.name.lowercase()} and is not used.", "Measured on this phone",
                v.confidence, true, now))
        }
        XrayLogManager.i("LAB", "${result.experimentId} ended ${result.state}: ${result.note}")
        publish(running = null, message = result.note)
    }

    /**
     * AUTO_APPLY: only reviewed recovery profiles, through the ledger the VPN already uses with its rollback.
     * Every attempt is a [ConfigTransaction]: refused ones are kept with their reason, staged ones are later
     * committed or rolled back from what the ledger saw in real use.
     */
    private fun apply(v: VerifiedNetworkProfile, parent: VlessProfile, ctx: NetworkContext) {
        if (!tracker.isCurrent(ctx.sessionId) || com.example.vpn.smart.NetworkIdentity.current(context) != ctx.networkKey) return
        val rp = RecoveryProfiles.BUILT_IN.firstOrNull { it.key == v.mutationProfileId } ?: return
        val now = System.currentTimeMillis()
        val copy = rp.derive(parent, v.endpoint)
        val fields = copy?.let { BpbRecoveryEngine.diff(parent, it).map { c -> c.field } } ?: emptyList()
        var tx = ConfigOptimizer.propose(store.newTransactionId(), parent.effectiveFingerprint, rp.key, ctx.vpnKey, v.endpoint, fields,
            "${v.strategy} verified on ${v.networkLabel}: ${v.stats.successes}/${v.stats.attempts} real requests passed", now)
        val gate = copy?.let { RecoverySecurityGate.check(parent, it) }
        val refusal = when {
            rp.isExpired(now) -> "The recovery profile has expired."
            copy == null -> "The recovery profile does not apply to this config."
            gate?.passed != true -> "Refused by the security gate."
            !CandidateMutationPolicy.check(parent, copy).allowed -> "Refused by the mutation policy."
            else -> null
        }
        tx = ConfigOptimizer.validate(tx, refusal, now)
        store.saveTransaction(tx)
        if (tx.state != ConfigTransaction.State.STAGED || copy == null || gate == null) {
            XrayLogManager.i("LAB", "${tx.id} refused for ${parent.name}: ${tx.note}")
            return
        }
        val candidate = DerivedRecoveryCandidate(
            BpbRecoveryEngine.idOf(parent.effectiveFingerprint, rp.key, v.endpoint), parent.effectiveFingerprint, parent.id, rp.key,
            now, minOf(now + APPLY_TTL_MS, rp.expiresAt), ctx.vpnKey, BpbRecoveryEngine.diff(parent, copy), copy, gate, v.endpoint,
            rollbackAfter = rp.rollbackPolicy
        )
        ledger.record(candidate, success = true, now = now)
        XrayLogManager.i("LAB", "${tx.id}: ${v.profileId} will be tried first for ${parent.name} on ${v.networkLabel}; it rolls back on failure.")
    }

    /** Commits, rolls back or expires staged transactions from what the recovery ledger saw in real use. */
    private fun reconcileTransactions() {
        val now = System.currentTimeMillis()
        val entries = ledger.entries()
        store.reconcileTransactions { tx -> ConfigOptimizer.reconcile(tx, entries.firstOrNull { ConfigOptimizer.matches(tx, it) }, now) }
            .forEach { XrayLogManager.i("LAB", "${it.id} ${it.state.name.lowercase().replace('_', ' ')}: ${it.note}") }
    }

    private fun refusal(userStarted: Boolean, fingerprint: String, now: Long): String? {
        while (recentStarts.isNotEmpty() && now - recentStarts.first() > 3_600_000L) recentStarts.removeFirst()
        return budget.refusal(deviceState(userStarted), recentStarts.toList(), lastStartForConfig[fingerprint], now)
    }

    private fun deviceState(userStarted: Boolean): LabBudget.DeviceState {
        val battery = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = battery?.let { b ->
            val l = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (l >= 0 && s > 0) l * 100 / s else null
        }
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it != 0 }
        val metered = runCatching { context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered }.getOrNull()
        return LabBudget.DeviceState(
            metered = metered, batteryPercent = level, charging = plugged,
            vpnRunning = RayVpnService.vpnState.value.status != ConnectionStatus.DISCONNECTED, userStarted = userStarted
        )
    }

    private fun categoryOf(reason: String, parent: VlessProfile?, cap: NetworkCapabilityProfile?): LabFailureCategory {
        val family = parent?.address?.let { a -> if (RecoverySecurityGate.isIpLiteral(a.removePrefix("[").removeSuffix("]"))) BpbRecoveryEngine.familyOf(a) else null }
        val transport = parent?.transport?.lowercase().orEmpty()
        return FailureClassifier.classify(
            FailureStage.fromText(reason), cap, endpointFamily = family,
            udpTransport = parent?.protocolType in setOf(ProtocolType.HYSTERIA2, ProtocolType.WIREGUARD),
            usesQuic = transport == "quic" || parent?.alpn?.contains("h3") == true
        )
    }

    private fun labelOf(key: String): String = when {
        key == "wifi" || key.startsWith("wifi:") -> com.example.vpn.smart.NetworkIdentity.label(key, "Wi-Fi")
        key == "ethernet" || key.startsWith("ethernet:") -> com.example.vpn.smart.NetworkIdentity.label(key, "Ethernet")
        key.startsWith("cell") -> NetworkKey.describe(key).substringBefore(" (").let { if (it.startsWith("cell")) "Mobile data" else it }
        else -> "Other network"
    }

    private fun publish(
        network: NetworkContext? = _state.value.network,
        capability: NetworkCapabilityProfile? = _state.value.capability,
        running: LabExperiment? = _state.value.running,
        plan: LabStore.ReturnPlan? = _state.value.plan,
        message: String? = _state.value.message,
        networkState: NetworkStateReading? = _state.value.networkState
    ) {
        reconcileTransactions()
        _state.value = LabSnapshot(
            network = network ?: tracker.current, capability = capability, automation = store.automation(), running = running, steps = steps.toList(),
            experiments = store.experiments().sortedByDescending { it.startTime }, verified = store.verifiedProfiles(),
            discoveries = store.discoveries(), networks = store.networks(), plan = plan, message = message, log = log.toList(),
            networkState = networkState, transactions = store.transactions(),
            analysis = (network ?: tracker.current)?.let { store.reportFor(it.contextKey) }, analysisRunning = analysisRunning, live = live
        )
    }

    companion object {
        const val APPLY_TTL_MS = 24L * 60 * 60 * 1000

        const val STEP_BASELINE = "Measuring network baseline"
        const val STEP_DNS = "Checking DNS"
        const val STEP_IPV6 = "Testing IPv6"
        const val STEP_TLS = "Testing TLS"
        const val STEP_TRANSPORT = "Evaluating the config as it is"
        const val STEP_CANDIDATES = "Creating safe candidates"
        const val STEP_SECURITY = "Security validation"
        const val STEP_TESTING = "Testing candidates"
        const val STEP_STABILITY = "Stability verification"
        const val STEP_DONE = "Experiment completed"
        const val STEP_RECHECK = "Known network: rechecking what worked"
        const val ENGINE_TIMEOUT_SEC = 20
        private const val MIN_ENGINE_WINDOW_MS = 20_000L
        /** A time-boxed parallel round's grace past its window, for stopping the engines it started. */
        private const val ROUND_GRACE_MS = 1_000L
        /** Configs in the candidate pool of one analysis; the planner tests only as many as the budget allows. */
        const val MAX_POOL = 24
        /** Tests after which, with nothing passed, the AI checkpoint is asked again. */
        const val FIRST_WAVE = 3
        const val AI_TIMEOUT_MS = 10_000L

        const val STEP_A_IDENTIFY = "1 · Identifying the network"
        const val STEP_A_MEASURE = "2 · Measuring the physical network"
        const val STEP_A_CLASSIFY = "3 · Classifying the network state"
        const val STEP_A_DIAGNOSE = "4 · Diagnosing failure domains"
        const val STEP_A_PLAN = "5 · Hypotheses and plan"
        const val STEP_A_EXPERIMENT = "6 · Fast recovery: first working path"
        const val STEP_A_VERIFY = "7 · Deep optimization: verify and compare"
        const val STEP_A_SCORE = "8 · Scoring"
        const val STEP_A_CONFIG = "9 · Trying safe config copies"
        const val STEP_A_PATHS = "10 · Building live connectivity paths"
        const val STEP_A_MEMORY = "11 · Updating network memory"
        const val STEP_A_REPORT = "12 · Final report"
        val ANALYSIS_STEPS = listOf(STEP_A_IDENTIFY, STEP_A_MEASURE, STEP_A_CLASSIFY, STEP_A_DIAGNOSE, STEP_A_PLAN, STEP_A_EXPERIMENT, STEP_A_VERIFY,
            STEP_A_SCORE, STEP_A_CONFIG, STEP_A_PATHS, STEP_A_MEMORY, STEP_A_REPORT)
        val LIVE_STEPS = listOf(STEP_BASELINE, STEP_DNS, STEP_IPV6, STEP_TLS, STEP_TRANSPORT, STEP_CANDIDATES, STEP_SECURITY, STEP_TESTING, STEP_STABILITY, STEP_DONE)
    }
}

