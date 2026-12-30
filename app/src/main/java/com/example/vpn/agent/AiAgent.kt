package com.example.vpn.agent

import android.content.Context
import android.net.Uri
import com.example.data.model.ConnectionStatus
import com.example.data.model.VlessProfile
import com.example.vpn.autopilot.NetworkConditions
import com.example.vpn.autopilot.PathKind
import com.example.vpn.netaware.NetworkProfileBook
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The on-device AI agent ("دستیار هوشمند" / "ИИ-агент") as the app runs it: one [AgentBrain] over the SQLite journal
 * ([SqliteJournalStore]) and the archive folder, fed by the network profile book's observer and the Autopilot's network
 * check, asked for advice while the Autopilot ranks paths, healing and tuning on a one-minute tick. Everything runs on one
 * background thread; nothing here talks to a server (no cloud model: when the VPN is down there is no internet).
 *
 * Files: the journal is `maximus_agent.db` in the app's databases folder; `noBackupFilesDir/agent/` holds `state.json`
 * (policy, healer, tuner, derived tables) and `archive/segment-*.jsonl.gz`. Nothing in them is ever deleted by the app; the user can
 * export them ([export]) and import a backup ([import]).
 */
object AiAgent {
    private const val TICK_MS = 60_000L
    private const val SAVE_EVERY_MS = 30_000L
    private const val MAINTAIN_EVERY_MS = 10L * 60 * 1000

    @Volatile private var brain: AgentBrain? = null
    @Volatile private var host: AgentActionHost? = null
    private var store: JournalStore? = null
    private var archiver: JournalArchiver? = null
    private var dir: File? = null
    private var executor: ScheduledExecutorService? = null
    @Volatile private var dirtyAt = 0L
    @Volatile private var lastSaveAt = 0L
    @Volatile private var lastMaintainAt = 0L
    @Volatile private var lastRx = -1L
    @Volatile private var lastTx = -1L
    @Volatile private var rxStillSince = 0L
    @Volatile private var connectingSince = 0L

    private val _status = MutableStateFlow<AgentBrain.Status?>(null)
    /** What the agent learned and did, for the Settings card. */
    val status: StateFlow<AgentBrain.Status?> = _status.asStateFlow()

    /** Optional opt-in sharing of anonymised learnings with the user's own server: designed, not built; always off. */
    const val SHARE_LEARNINGS_DEFAULT = false

    /** Starts the agent (once per process). Never throws: a failure leaves the app exactly as it was without the agent. */
    @Synchronized
    fun start(context: Context, book: NetworkProfileBook, actionHost: AgentActionHost?) {
        if (brain != null) return
        runCatching {
            val app = context.applicationContext
            val base = File(app.noBackupFilesDir, "agent").apply { mkdirs() }
            dir = base
            val s: JournalStore = runCatching { SqliteJournalStore(app).also { it.count() } }.getOrElse { InMemoryJournalStore() }
            val a = JournalArchiver(File(base, "archive"))
            val b = AgentBrain(s, a)
            runCatching { File(base, "state.json").takeIf { it.isFile }?.readText()?.let { b.loadState(org.json.JSONObject(it)) } }
            store = s; archiver = a; host = actionHost; brain = b
            val ex = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "maximus-agent").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
            executor = ex
            book.observer = { o -> post { onObservation(o) } }
            ex.scheduleWithFixedDelay({ runCatching { tick(app) } }, 20_000L, TICK_MS, TimeUnit.MILLISECONDS)
            post { publish() }
        }
    }

    private fun post(block: () -> Unit) { executor?.execute { runCatching(block) } }

    private fun onObservation(o: NetworkProfileBook.Observation) {
        val b = brain ?: return
        when (o.type) {
            "success" -> b.onOutcome(o.network, o.fingerprint, o.kind, AgentBrain.Outcome.SUCCESS, o.timeToTrafficMs, o.latencyMs)
            "failure" -> b.onOutcome(o.network, o.fingerprint, o.kind, AgentBrain.Outcome.FAILURE)
            "death" -> b.onOutcome(o.network, o.fingerprint, o.kind, AgentBrain.Outcome.DEATH, sessionMs = o.sessionMs, bytes = o.bytes)
            "throughput" -> o.kbps?.let { b.onThroughput(o.network, o.fingerprint, it) }
            "upload" -> o.ok?.let { b.onUpload(o.network, o.fingerprint, it) }
        }
        dirty()
    }

    /** The Autopilot's connect-time network check of [network]. */
    fun onConditions(network: String, conditions: NetworkConditions) = post { brain?.onConditions(network, conditions); dirty() }

    /** A make-before-break switch / hot swap ran. */
    fun onSwitch(network: String, from: String?, to: String, result: String, why: String) =
        post { brain?.onSwitch(network, from, to, result, why); dirty() }

    /** A clean IP / front / DoH / fragment / SNI setting was tried or kept. */
    fun onSetting(network: String, what: String, value: String, ok: Boolean?, config: String? = null) =
        post { brain?.onSetting(network, what, value, ok, config); dirty() }

    fun onSubscription(ok: Boolean, found: Int?, why: String?) = post { brain?.onSubscription(ok, found, why); dirty() }

    /**
     * The agent's points for [profile] (kind [kind]) on [network], called while the Autopilot ranks (cheap: in memory,
     * no I/O). 0 before the agent started. [conditionsPreference] is the Autopilot's own conditions term.
     */
    fun advice(network: String, profile: VlessProfile, kind: PathKind, conditionsPreference: Double): Double =
        runCatching { brain?.advice(network, profile.effectiveFingerprint, AgentArm.of(profile, kind), conditionsPreference) ?: 0.0 }
            .getOrDefault(0.0)

    /** The tuned race width for [network] (inside the connect budget's own bounds). */
    fun raceWidth(network: String): Int = runCatching { brain?.tunables(network)?.raceWidth }.getOrNull()
        ?: com.example.vpn.netaware.ConnectBudget.RACE_WIDTH

    /** The tuned warm-standby re-proof interval for [network]. */
    fun standbyRefreshMs(network: String): Long = runCatching { brain?.tunables(network)?.standbyRefreshMs }.getOrNull()
        ?: AgentTunables.DEFAULT_STANDBY_MS

    private fun dirty() { dirtyAt = System.currentTimeMillis() }

    private fun tick(context: Context) {
        val b = brain ?: return
        val now = System.currentTimeMillis()
        val network = runCatching { com.example.vpn.netaware.NetworkAware.key(context) }.getOrDefault("")
        val h = host
        val base = (h as? AppAgentHost)?.snapshot(now, network, stalledFor(now), connectingFor(now)) ?: HealthSnapshot(now, network)
        val pinned = (h as? AppAgentHost)?.pinnedFingerprints().orEmpty()
        val heals = b.heal(b.withJournalHealth(base, pinned), h)
        if (heals.isNotEmpty()) dirty()
        if (now - lastMaintainAt >= MAINTAIN_EVERY_MS) { lastMaintainAt = now; b.maintain(network); dirty() }
        if (dirtyAt > lastSaveAt && now - lastSaveAt >= SAVE_EVERY_MS) save()
        publish()
    }

    /** Download stalled while upload kept moving (the stuck-core signature, not an idle phone). */
    private fun stalledFor(now: Long): Long? {
        val st = com.example.vpn.VpnController.connectionState.value
        if (st.status != ConnectionStatus.CONNECTED) { lastRx = -1; rxStillSince = 0; return null }
        val rx = st.downloadBytes; val tx = st.uploadBytes
        val stalled = lastRx >= 0 && rx == lastRx && tx > lastTx
        if (!stalled) rxStillSince = 0 else if (rxStillSince == 0L) rxStillSince = now
        lastRx = rx; lastTx = tx
        return if (rxStillSince == 0L) 0L else now - rxStillSince
    }

    private fun connectingFor(now: Long): Long? {
        val st = com.example.vpn.VpnController.connectionState.value
        // Only the "tunnel up, nothing passes" state: a long connect is the service's own deadline and rescue ladder's job.
        if (st.status != ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED) { connectingSince = 0; return null }
        if (connectingSince == 0L) connectingSince = now
        return now - connectingSince
    }

    private fun publish() { brain?.let { _status.value = it.status() } }

    @Synchronized
    private fun save() {
        val b = brain ?: return
        val d = dir ?: return
        runCatching {
            val tmp = File(d, "state.json.part")
            tmp.writeText(b.stateJson().toString())
            val target = File(d, "state.json")
            if (!tmp.renameTo(target)) { tmp.copyTo(target, overwrite = true); tmp.delete() }
            lastSaveAt = System.currentTimeMillis()
        }
    }

    /** Writes a backup of the whole memory to [uri] (the system file picker's answer). Returns "<events> events" or null. */
    fun export(context: Context, uri: Uri): String? {
        val b = brain ?: return null
        val s = store ?: return null
        return runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                val sum = AgentBackup.export(out, s, archiver, b.stateJson(), System.currentTimeMillis(),
                    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty())
                "${sum.events} + ${sum.segments} archive segment(s)"
            }
        }.getOrNull()
    }

    /** Merges a backup from [uri]: only unknown events are added, nothing is removed. Returns how many were new, or null. */
    fun import(context: Context, uri: Uri): Int? {
        val b = brain ?: return null
        return runCatching {
            val events = context.contentResolver.openInputStream(uri)?.use { AgentBackup.read(it) } ?: return null
            val added = b.import(events.asSequence())
            b.rebuildAggregates()
            save(); publish()
            added
        }.getOrNull()
    }
}
