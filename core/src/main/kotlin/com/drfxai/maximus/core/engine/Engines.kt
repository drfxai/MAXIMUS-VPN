package com.drfxai.maximus.core.engine

import com.example.vpn.ManualEnginePick
import com.example.vpn.connections.PsiphonFallbackLadder
import kotlinx.serialization.Serializable

/**
 * The connections of the Windows x64 app. The built-ins are the ones verified best on a filtered mobile network in the V1.0.4/V1.0.5
 * device tests (Lantern/Radiance, Psiphon over Lantern); direct Psiphon is kept as the last built-in.
 */
@Serializable
enum class EngineId(val key: String) {
    LANTERN("lantern"),
    PSIPHON_OVER_LANTERN("psiphon-lantern"),
    PSIPHON("psiphon"),
    /** A personal config (node), carried by sing-box itself. */
    NODE("node");

    /** The sidecar programs this connection starts, in start order (sing-box always runs as the tunnel). */
    val sidecars: List<String> get() = when (this) {
        LANTERN -> listOf(RADIANCE)
        PSIPHON_OVER_LANTERN -> listOf(RADIANCE, PSIPHON_EXE)
        PSIPHON -> listOf(PSIPHON_EXE)
        NODE -> emptyList()
    }

    companion object {
        const val RADIANCE = "radiance.exe"
        const val PSIPHON_EXE = "psiphon.exe"
        const val SINGBOX = "sing-box.exe"
        fun fromKey(key: String): EngineId? = entries.firstOrNull { it.key == key }
    }
}

/** One attempt Smart Connect (or a manual pick) will make. */
@Serializable
data class Candidate(val engine: EngineId, val nodeId: String? = null) {
    init { require((engine == EngineId.NODE) == (nodeId != null)) { "a node candidate needs a node id, and only it" } }
    val key: String get() = if (nodeId != null) "node:$nodeId" else engine.key
}

/** What the planner knows about a personal config. */
data class NodeSummary(
    val id: String,
    val lastTestOk: Boolean?,
    val lastLatencyMs: Long?,
    /** Its path needs Cloudflare directly: a CDN transport (ws/grpc/httpupgrade over TLS) or a Cloudflare IP. */
    val needsCloudflare: Boolean,
)

/** Reachability of Cloudflare from the local network, measured before connecting. cf=0 means none reached it. */
@Serializable
data class CloudflareState(val reached: Int, val probed: Int) {
    val cfZero: Boolean get() = probed > 0 && reached == 0
    val label: String get() = if (probed == 0) "cf=?" else "cf=$reached/$probed"
}

/** How long each attempt may take before the next one starts (engine start + verified traffic). */
object EngineBudgets {
    const val LANTERN_SECONDS = 60
    /** Lantern first, then Psiphon through it. */
    const val PSIPHON_OVER_LANTERN_SECONDS = 90
    /** Direct Psiphon on a filtered network (V1.0.5 used 95 s). */
    const val PSIPHON_SECONDS = 95
    const val NODE_SECONDS = 25

    fun seconds(engine: EngineId): Int = when (engine) {
        EngineId.LANTERN -> LANTERN_SECONDS
        EngineId.PSIPHON_OVER_LANTERN -> PSIPHON_OVER_LANTERN_SECONDS
        EngineId.PSIPHON -> PSIPHON_SECONDS
        EngineId.NODE -> NODE_SECONDS
    }
}

/**
 * Smart Connect order for the desktop, mirroring the Android rules in [ManualEnginePick] and [PsiphonFallbackLadder]:
 *
 *  - A manual pick is exact: exactly that connection, never another one ([ManualEnginePick.mayLeaveEngine]).
 *  - Smart Connect tries what carried verified traffic on this network last, then nodes that passed their last test
 *    (fastest first, when the user lets Smart Connect use nodes), then the built-ins Lantern → Psiphon over Lantern →
 *    Psiphon, then the untested nodes.
 *  - Under cf=0 (Cloudflare unreachable directly, as on some filtered networks), nodes that need Cloudflare directly go last.
 *  - After direct Psiphon fails, Psiphon over Lantern follows once ([PsiphonFallbackLadder]); Shir o Khorshid is not
 *    in the Windows x64 app.
 */
object SmartConnectPlanner {
    val BUILT_IN_ORDER = listOf(EngineId.LANTERN, EngineId.PSIPHON_OVER_LANTERN, EngineId.PSIPHON)

    fun plan(
        smart: Boolean,
        pick: Candidate?,
        available: Set<EngineId>,
        nodes: List<NodeSummary>,
        includeNodes: Boolean,
        verifiedHere: String?,
        cloudflare: CloudflareState,
    ): List<Candidate> {
        val manual = ManualEnginePick.manual(smart = smart, exact = pick != null)
        if (manual) {
            val p = pick!!
            val ok = if (p.engine == EngineId.NODE) nodes.any { it.id == p.nodeId } else p.engine in available
            return if (ok) listOf(p) else emptyList()
        }
        val builtIns = BUILT_IN_ORDER.filter { it in available }.map { Candidate(it) }
        val usable = if (includeNodes && EngineId.NODE in available) nodes else emptyList()
        fun penalized(n: NodeSummary) = cloudflare.cfZero && n.needsCloudflare
        val healthy = usable.filter { it.lastTestOk == true && !penalized(it) }
            .sortedBy { it.lastLatencyMs ?: Long.MAX_VALUE }.map { Candidate(EngineId.NODE, it.id) }
        val untested = usable.filter { it.lastTestOk == null && !penalized(it) }.map { Candidate(EngineId.NODE, it.id) }
        val failed = usable.filter { it.lastTestOk == false && !penalized(it) }.map { Candidate(EngineId.NODE, it.id) }
        val needCf = usable.filter { penalized(it) }.map { Candidate(EngineId.NODE, it.id) }
        val ordered = healthy + builtIns + untested + failed + needCf
        val first = verifiedHere?.let { key -> ordered.firstOrNull { it.key == key } }
        return (listOfNotNull(first) + ordered).distinct()
    }

    /**
     * The next attempt after [failed] failed, or null to go on with the plan. Only Smart Connect may leave the engine.
     */
    fun fallbackAfter(failed: Candidate, smart: Boolean, tried: Set<String>, available: Set<EngineId>, chainVerifiedHere: Boolean): Candidate? {
        val step = PsiphonFallbackLadder.next(
            failedDirect = failed.engine == EngineId.PSIPHON,
            failedShirokhorshidFallback = false,
            allowed = ManualEnginePick.mayLeaveEngine(manual = !smart),
            shirokhorshidAvailable = false,
            shirokhorshidTried = false,
            chainAvailable = EngineId.PSIPHON_OVER_LANTERN in available,
            chainTried = EngineId.PSIPHON_OVER_LANTERN.key in tried,
            chainVerifiedHere = chainVerifiedHere,
        )
        return if (step == PsiphonFallbackLadder.Step.CHAIN) Candidate(EngineId.PSIPHON_OVER_LANTERN) else null
    }
}
