package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.browser.GodBrowser
import com.drfxai.maximus.core.chat.EphemeralTimer
import com.drfxai.maximus.core.chat.SecretChatStore
import com.drfxai.maximus.core.hub.FreeConfigList
import com.drfxai.maximus.core.hub.VipSubscription
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.ipc.UnlockRequest
import com.drfxai.maximus.core.ipc.UnlockServer
import com.drfxai.maximus.core.lab.ConfigRevival
import com.drfxai.maximus.core.lab.DiscoveryKind
import com.drfxai.maximus.core.lab.ExperimentKind
import com.drfxai.maximus.core.lab.ExperimentState
import com.drfxai.maximus.core.lab.LabBook
import com.drfxai.maximus.core.lab.LabBooks
import com.drfxai.maximus.core.lab.LabDiscovery
import com.drfxai.maximus.core.lab.LabExperiment
import com.drfxai.maximus.core.lab.LabPriority
import com.drfxai.maximus.core.lab.LabResearch
import com.drfxai.maximus.core.lab.LabResult
import com.drfxai.maximus.core.lab.ProtocolLab
import com.drfxai.maximus.core.lab.ServiceReport
import com.drfxai.maximus.core.lab.ShadowLink
import com.drfxai.maximus.core.link.ConfigDraft
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeSource
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.modes.ConnectionAnalytics
import com.drfxai.maximus.core.store.NodeStore
import com.drfxai.maximus.core.unlock.ServerCheck
import com.drfxai.maximus.core.unlock.UnlockDnsHealth
import com.drfxai.maximus.core.unlock.UnlockDnsList
import com.drfxai.maximus.core.unlock.UnlockDnsWire
import com.drfxai.maximus.desktop.win.DpapiProtector
import com.example.vpn.lab.ServiceCheck
import com.example.vpn.shadowlink.CaptivePortalProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * State and actions for the Android-parity stage 3 screens: Unlock mode, Free configs, VIP, Protocols, LAB, connection
 * analytics, Secret chat, GOD browser, share/scan and the config editor. Every result comes from a real request.
 */
class Stage3(private val c: AppController, private val scope: CoroutineScope, private val store: NodeStore, private val tester: NodeTester) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lang get() = c.lang.value
    private fun fa() = lang == "fa"

    // ---------------- Unlock mode ----------------
    data class UnlockUi(val checking: Boolean = false, val listBusy: Boolean = false, val listResult: String? = null)
    val unlockUi = MutableStateFlow(UnlockUi())

    fun officialList(): List<String> = c.settings.value.unlockList?.takeIf { it.isNotEmpty() } ?: UnlockDnsList.bundled()

    /** The rows the sheet shows: official + custom servers, ranked once checked. */
    fun unlockRows(): List<Pair<String, Boolean>> {
        val u = c.settings.value.unlock
        val rows = u.rows(officialList())
        if (u.checks.isEmpty()) return rows
        val ranked = UnlockDnsHealth.rank(rows.map { (ip, _) -> u.checks.firstOrNull { it.ip == ip } ?: ServerCheck(ip, com.drfxai.maximus.core.unlock.ServerHealth.UNKNOWN) })
        return ranked.map { ch -> ch.ip to rows.first { it.first == ch.ip }.second }
    }

    fun recheckUnlock() = scope.launch {
        if (unlockUi.value.checking) return@launch
        unlockUi.value = unlockUi.value.copy(checking = true)
        try {
            val u = c.settings.value.unlock
            val servers = u.rows(officialList()).map { it.first }
            val plain = UnlockDnsWire.Probe()
            val checks = UnlockDnsHealth.checkAll(servers, deadlineMs = if (u.shaping) UnlockDnsHealth.DEADLINE_MS + UnlockDnsHealth.SHAPE_BUDGET_MS else UnlockDnsHealth.DEADLINE_MS) { ip ->
                if (u.shaping) UnlockDnsHealth.checkShaped(ip, plain, { UnlockDnsWire.Probe(it) }) else UnlockDnsHealth.check(ip, plain)
            }
            c.updateSettings { it.copy(unlock = it.unlock.copy(checks = checks)) }
        } finally { unlockUi.value = unlockUi.value.copy(checking = false) }
    }

    fun setAutoPick(on: Boolean) = c.updateSettings { it.copy(unlock = it.unlock.copy(autoPick = on, manual = if (on) it.unlock.manual else it.unlock.manual ?: pickUnlock())) }
    fun selectUnlock(ip: String) = c.updateSettings { it.copy(unlock = it.unlock.copy(manual = ip)) }
    fun setShaping(on: Boolean) { c.updateSettings { it.copy(unlock = it.unlock.copy(shaping = on)) }; recheckUnlock() }
    fun addCustom(input: String): UnlockDnsList.CustomResult {
        val u = c.settings.value.unlock
        val r = UnlockDnsList.validateCustom(input, officialList(), u.custom)
        if (r is UnlockDnsList.CustomResult.Added) { c.updateSettings { it.copy(unlock = it.unlock.copy(custom = it.unlock.custom + r.ip)) }; recheckUnlock() }
        return r
    }
    fun removeCustom(ip: String) = c.updateSettings { s -> s.copy(unlock = s.unlock.copy(custom = s.unlock.custom - ip, checks = s.unlock.checks.filter { it.ip != ip },
        manual = s.unlock.manual.takeIf { it != ip })) }

    fun pickUnlock(): String? {
        val u = c.settings.value.unlock
        val rows = u.rows(officialList()).map { it.first }
        val checks = rows.map { ip -> u.checks.firstOrNull { it.ip == ip } ?: ServerCheck(ip, com.drfxai.maximus.core.unlock.ServerHealth.UNKNOWN) }
        return UnlockDnsHealth.pick(checks, u.autoPick, u.manual) ?: if (!u.autoPick) u.manual else null
    }

    /** The helper's server order: the pick first, then the other usable (or unchecked) servers fastest first. */
    fun unlockRequest(): UnlockRequest {
        val u = c.settings.value.unlock
        val rows = u.rows(officialList()).map { it.first }
        val checks = rows.map { ip -> u.checks.firstOrNull { it.ip == ip } ?: ServerCheck(ip, com.drfxai.maximus.core.unlock.ServerHealth.UNKNOWN) }
        val ranked = UnlockDnsHealth.rank(checks).filter { it.health != com.drfxai.maximus.core.unlock.ServerHealth.BLOCKED }
        val first = pickUnlock()
        val order = (listOfNotNull(checks.firstOrNull { it.ip == first }) + ranked.filter { it.ip != first }).distinctBy { it.ip }
        return UnlockRequest(order.map { UnlockServer(it.ip, it.tcp, it.shape) }, u.shaping)
    }

    /**
     * The Unlock list from the latest official release's resolver pack (Android ResolverPackUpdater): the pack's SHA-256
     * must match the release's SHA256SUMS, and its unlock_dns.txt must pass the strict check, or nothing changes.
     */
    fun refreshUnlockList() = scope.launch {
        unlockUi.value = unlockUi.value.copy(listBusy = true, listResult = null)
        val result = runCatching {
            val releases = Json.parseToJsonElement(http(com.drfxai.maximus.core.update.UpdateCheck.API, accept = "application/vnd.github+json")) as kotlinx.serialization.json.JsonArray
            val rel = releases.map { it as JsonObject }.firstOrNull { r -> (r["draft"]?.toString() != "true") && (r["prerelease"]?.toString() != "true") &&
                (r["assets"] as kotlinx.serialization.json.JsonArray).any { a -> (a as JsonObject)["name"].toString().contains("MaximusResolverPack") } } ?: return@runCatching "NOT_PUBLISHED"
            val assets = (rel["assets"] as kotlinx.serialization.json.JsonArray).map { it as JsonObject }
            fun url(a: JsonObject) = a["browser_download_url"].toString().trim('"')
            fun name(a: JsonObject) = a["name"].toString().trim('"')
            val pack = assets.first { name(it).startsWith("MaximusResolverPack") && name(it).endsWith(".zip") }
            val sums = assets.firstOrNull { name(it) == "SHA256SUMS" } ?: return@runCatching "FAILED"
            val expected = http(url(sums)).lines().firstOrNull { it.trim().endsWith(name(pack)) }?.trim()?.substringBefore(' ')?.lowercase() ?: return@runCatching "FAILED"
            val bytes = httpBytes(url(pack), 1_000_000)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (digest != expected) return@runCatching "FAILED"
            var text: String? = null
            ZipInputStream(bytes.inputStream()).use { z -> while (true) { val e = z.nextEntry ?: break; if (e.name.substringAfterLast('/') == "unlock_dns.txt") { text = String(z.readNBytes(UnlockDnsList.MAX_BYTES + 1), Charsets.UTF_8); break } } }
            val list = text?.let { UnlockDnsList.validatePack(it) } ?: return@runCatching "NOT_PUBLISHED"
            c.updateSettings { it.copy(unlockList = list, unlockListAt = System.currentTimeMillis()) }
            "UPDATED"
        }.getOrDefault("FAILED")
        unlockUi.value = unlockUi.value.copy(listBusy = false, listResult = result)
        if (result == "UPDATED") recheckUnlock()
    }

    // ---------------- Free configs and VIP ----------------
    val freeSyncing = MutableStateFlow(false)
    val freeError = MutableStateFlow<String?>(null)
    val vipSyncing = MutableStateFlow(false)
    val vipError = MutableStateFlow<String?>(null)
    val listTesting = MutableStateFlow<String?>(null)
    val listProgress = MutableStateFlow(0 to 0)
    private val listStop = AtomicBoolean(false)

    fun freeAvailable() = FreeConfigList.available(BuildInfo.HUB_PUBLIC_KEY)
    fun freeSubscription(): Subscription? = c.book.value.subscriptions.firstOrNull { FreeConfigList.isList(it.url) }
    fun vipSubscription(): Subscription? = c.book.value.subscriptions.firstOrNull { it.url == VipSubscription.URL }
    fun nodesOf(sub: Subscription?): List<Node> = sub?.let { s -> c.book.value.nodes.filter { it.subscriptionId == s.id } }.orEmpty()

    /** Fetches the signed free list (refused unless its signature and hash check out) into the "MAXIMUS Free" subscription. */
    fun refreshFree() = scope.launch {
        if (!freeAvailable() || freeSyncing.value) return@launch
        freeSyncing.value = true; freeError.value = null
        try {
            val sub = freeSubscription() ?: Subscription(UUID.randomUUID().toString(), FreeConfigList.NAME, FreeConfigList.URL)
            val body = FreeConfigList.download({ http(it) }, BuildInfo.HUB_PUBLIC_KEY)
            val lines = body.lines().filter { it.contains("://") }.take(FreeConfigList.MAX_CONFIGS).joinToString("\n")
            store.applySubscription(sub, lines, System.currentTimeMillis())
            c.book.value = store.load()
        } catch (e: Exception) {
            freeError.value = e.message ?: e.javaClass.simpleName
            freeSubscription()?.let { s -> store.update { b -> b.copy(subscriptions = b.subscriptions.map { if (it.id == s.id) it.copy(lastError = e.message) else it }) }; c.book.value = store.load() }
        } finally { freeSyncing.value = false }
    }

    fun refreshVip() = scope.launch {
        if (vipSyncing.value) return@launch
        vipSyncing.value = true; vipError.value = null
        try {
            val sub = vipSubscription() ?: Subscription(UUID.randomUUID().toString(), VipSubscription.NAME, VipSubscription.URL)
            // get.drfxai.top, go.drfxai.top, then workers.dev: the first that answers with servers.
            var lastError: Exception? = null
            val body = VipSubscription.URLS.firstNotNullOfOrNull { url ->
                runCatching { SubscriptionFetcher.fetch(url, timeoutMs = 6_000) }
                    .onFailure { lastError = it as? Exception ?: Exception(it) }.getOrNull()
                    ?.takeIf { text -> text.lines().any { it.contains("://") } || runCatching {
                        String(java.util.Base64.getMimeDecoder().decode(text.trim())).contains("://") }.getOrDefault(false) }
            } ?: throw (lastError ?: java.io.IOException("no VIP address answered"))
            store.applySubscription(sub, body, System.currentTimeMillis())
            c.book.value = store.load()
        } catch (e: Exception) {
            vipError.value = if (fa()) "فهرست VIP به‌روز نشد. فهرست قبلی همچنان استفاده می‌شود." else "Could not update the VIP list. The last one stays in use."
        } finally { vipSyncing.value = false }
    }

    /** Tests [nodes] one at a time with a real request (each row updates as it finishes). [tag] names the screen. */
    fun testList(tag: String, nodes: List<Node>) = scope.launch {
        if (listTesting.value != null) return@launch
        if (tunnelActive()) {
            c.message.value = if (fa()) "برای آزمایش سرورها روی شبکهٔ خودتان، ابتدا قطع کنید." else "Disconnect first to test servers on your own network."
            return@launch
        }
        listTesting.value = tag; listStop.set(false); listProgress.value = 0 to nodes.size
        try {
            nodes.forEachIndexed { i, n -> if (listStop.get()) return@forEachIndexed; testOne(n); listProgress.value = (i + 1) to nodes.size }
        } finally { listTesting.value = null }
    }
    fun stopListTest() = listStop.set(true)

    private fun testOne(node: Node): Boolean {
        c.testing.value = c.testing.value + node.id
        try {
            val r = tester.test(node, 8)
            val now = System.currentTimeMillis()
            val ok = r.isSuccess
            val ms = r.getOrNull()?.latencyMs
            val err = r.exceptionOrNull()?.let { (it.message ?: "failed").take(160) }
            // Only the test fields change: a rename or edit made while the test ran is not overwritten by the old copy,
            // and a config deleted meanwhile is not brought back.
            runCatching { store.update { b -> b.copy(nodes = b.nodes.map { if (it.id == node.id) it.copy(lastTestAt = now, lastTestOk = ok, lastLatencyMs = ms, lastError = err) else it }) } }
            c.book.value = store.load()
            val updated = c.book.value.nodes.firstOrNull { it.id == node.id } ?: node
            lab { b -> LabBooks.verify(b, updated, network().first, ok, ms, now) }
            return ok
        } finally { c.testing.value = c.testing.value - node.id }
    }

    /** Adds a public source from the Free config hub as a subscription. */
    fun addSource(name: String, url: String) { if (FreeConfigList.isList(url)) refreshFree() else c.addSubscription(name, url) }

    fun savePreset(subId: String, excluded: Set<String>) = scope.launch {
        store.update { b -> b.copy(subscriptions = b.subscriptions.map { if (it.id == subId) it.copy(excludedCountries = excluded.sorted()) else it }) }
        c.book.value = store.load()
    }

    // ---------------- Protocols ----------------
    data class ProtocolsUi(val running: Boolean = false, val done: Int = 0, val total: Int = 0, val results: List<LabResult> = emptyList(),
                           val priority: LabPriority = LabPriority.BALANCED, val selected: com.drfxai.maximus.core.lab.LabFamily? = null,
                           val testedAt: Long = 0L, val error: String = "")
    val protocols = MutableStateFlow(ProtocolsUi())
    private var protocolsJob: Job? = null
    @Volatile private var protocolsStop: AtomicBoolean? = null
    /** Bumped by every start and cancel: a run that was cancelled never writes its state or results afterwards. */
    private val protocolsRun = java.util.concurrent.atomic.AtomicInteger(0)

    @Synchronized fun runProtocols() {
        val s = protocols.value
        if (s.running) return
        if (tunnelActive()) {
            protocols.value = s.copy(error = if (fa()) "ابتدا VPN را قطع کنید. آزمایش به اتصال مستقیم شما نیاز دارد تا ببیند شبکه چه چیزی را مسدود می‌کند." else
                "Disconnect the VPN first. The test needs your direct connection to see what your network blocks.")
            return
        }
        if (labRunning.value != null) { protocols.value = s.copy(error = busyText()); return }
        if (!tester.ready()) { protocols.value = s.copy(error = engineMissingText()); return }
        val saved = c.book.value.nodes
        if (saved.isEmpty()) { protocols.value = s.copy(error = if (fa()) "ابتدا چند کانفیگ اضافه کنید، سپس آزمایش را اجرا کنید." else "Add some configs first, then run the test."); return }
        val run = protocolsRun.incrementAndGet()
        val stop = AtomicBoolean(false)
        protocolsStop = stop
        protocols.value = s.copy(running = true, results = emptyList(), error = "", selected = null, done = 0, total = ProtocolLab.DEFAULT_ROUNDS)
        fun current() = protocolsRun.get() == run && !stop.get()
        protocolsJob = scope.launch {
            try {
                val lab = ProtocolLab { list ->
                    // A config the round did not reach (Cancel pressed) stays NOT_RUN instead of reading as "no answer".
                    val out = Array<Long?>(list.size) { ProtocolLab.NOT_RUN }
                    parallel(list.indices.toList(), 4, stop, { i, ms: Long? -> out[i] = ms }) { i -> tester.test(list[i], 8).getOrNull()?.latencyMs }
                    out.toList()
                }
                val results = lab.runOnSaved(saved, priority = s.priority, cancelled = { !current() || !isActive }) { p -> if (current()) protocols.value = protocols.value.copy(done = p.done, total = p.total) }
                if (!current() || !isActive) return@launch
                protocols.value = protocols.value.copy(running = false, results = results, testedAt = System.currentTimeMillis())
                experiment(ExperimentKind.PROTOCOLS, if (fa()) "آزمایش پروتکل‌ها" else "Protocol test", results.any { it.works },
                    results.filter { it.works }.joinToString { it.family.displayName }.ifEmpty { "none worked" })
                val key = network().first
                // Only what was measured is a finding: a family whose rounds did not run is not "blocked" here.
                results.filter { it.wasMeasured }.forEach { r -> lab { b -> LabBooks.discover(b, LabDiscovery(if (r.works) DiscoveryKind.TRANSPORT_WORKS else DiscoveryKind.TRANSPORT_BLOCKED, key, r.family.displayName,
                    r.medianMs?.let { "median $it ms, ${r.successes}/${r.measuredRounds} rounds" } ?: "0/${r.measuredRounds} rounds", System.currentTimeMillis())) } }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (protocolsRun.get() == run) protocols.value = protocols.value.copy(running = false, error = failedText(e))
            } finally {
                stop.set(true)
                if (protocolsRun.get() == run) protocols.value = protocols.value.copy(running = false)
            }
        }
    }
    /** Stops the run now: tests in flight are abandoned (their sing-box is stopped as each returns) and nothing is recorded. */
    @Synchronized fun cancelProtocols() {
        protocolsRun.incrementAndGet()
        protocolsStop?.set(true)
        protocolsJob?.cancel()
        if (protocols.value.running) protocols.value = protocols.value.copy(running = false, results = emptyList(), testedAt = 0L, done = 0)
    }
    fun setPriority(p: LabPriority) { protocols.value = protocols.value.let { it.copy(priority = p, results = ProtocolLab.rescore(it.results, p), selected = null) } }
    fun selectFamily(f: com.drfxai.maximus.core.lab.LabFamily) { protocols.value = protocols.value.copy(selected = f) }
    fun useProtocolChoice() {
        val s = protocols.value
        val savedIds = c.book.value.nodes.map { it.id }.toSet()
        // A config deleted since the test is not selected (Connect would fall back to something the user did not pick).
        val chosen = s.results.filter { it.works && it.node?.id in savedIds }.let { w -> w.firstOrNull { it.family == s.selected } ?: w.firstOrNull() } ?: return
        chosen.node?.let { c.updateSettings { st -> st.copy(selection = "node:${it.id}") } }
    }

    // ---------------- LAB ----------------
    private val labFile get() = File(AppPaths.userDir, "lab.json")
    val labBook = MutableStateFlow(loadLabBook())
    val labRunning = MutableStateFlow<ExperimentKind?>(null)
    val labStep = MutableStateFlow<String?>(null)
    data class LiveRow(val node: Node, val steps: List<Pair<String, Boolean?>>, val ms: Long?)
    val liveRows = MutableStateFlow<List<LiveRow>>(emptyList())
    data class ReviveRow(val node: Node, val tried: List<Pair<String, Boolean?>>, val savedAs: String?)
    val reviveRows = MutableStateFlow<List<ReviveRow>>(emptyList())
    val research = MutableStateFlow<List<LabResearch.Item>>(emptyList())
    val researchBusy = MutableStateFlow(false)
    private val labStop = AtomicBoolean(false)
    /** The physical network last measured with no tunnel up (key, label) for the UI; null until the first read. */
    val currentNetwork = MutableStateFlow<Pair<String, String>?>(null)
    @Volatile private var physical: Pair<String, String>? = null

    /** A damaged lab.json is kept aside as lab.json.bad (not silently overwritten by the next write) and LAB starts empty. */
    private fun loadLabBook(): LabBook {
        val f = labFile
        if (!f.isFile) return LabBook()
        return runCatching { json.decodeFromString(LabBook.serializer(), f.readText()) }.getOrElse {
            runCatching { f.copyTo(File(f.parentFile, f.name + ".bad"), overwrite = true) }
            LabBook()
        }
    }

    @Synchronized private fun lab(change: (LabBook) -> LabBook) {
        val next = change(labBook.value); labBook.value = next
        runCatching { writeAtomic(labFile, json.encodeToString(LabBook.serializer(), next)) }
    }

    /** Claims the LAB for [kind]: false (with a message) when another LAB run or the Protocols test is going. */
    @Synchronized private fun claim(kind: ExperimentKind): Boolean {
        if (labRunning.value != null || protocols.value.running) { c.message.value = busyText(); return false }
        labRunning.value = kind; labStop.set(false); return true
    }

    /**
     * True while a tunnel owns (or is taking, or blocking) the route: connected, connecting, disconnecting or the kill
     * switch. LAB measures the physical network, so it must not run then; the kill switch alone would make every test
     * fail and be recorded as "blocked here".
     */
    internal fun tunnelActive(): Boolean = c.status.value?.state.let {
        it == TunnelState.CONNECTED || it == TunnelState.CONNECTING || it == TunnelState.DISCONNECTING || it == TunnelState.KILL_SWITCH }

    /** A TUN tunnel moves the default route onto its own adapter, so the physical network can't be read while it is up. */
    private fun routeIsTunnel(): Boolean = tunnelActive() && c.settings.value.mode != com.drfxai.maximus.core.ipc.ConnectionMode.SYSTEM_PROXY

    /** The physical network, or null when a TUN tunnel hides it and it was never read before the tunnel came up. */
    private fun physicalNetwork(): Pair<String, String>? {
        if (routeIsTunnel()) return physical
        return measureNetwork().also { physical = it; currentNetwork.value = it }
    }

    /**
     * This network, anonymous: a salted hash of the default adapter and its /24, and a coarse label. While a TUN tunnel
     * is up it is the network read before the tunnel (the tunnel adapter is not a network the user joined).
     */
    fun network(): Pair<String, String> = physicalNetwork() ?: measureNetwork()

    private fun measureNetwork(): Pair<String, String> {
        val (name, prefix) = runCatching {
            java.net.DatagramSocket().use { s ->
                s.connect(InetSocketAddress(InetAddress.getByName("192.0.2.1"), 9))
                val local = s.localAddress
                val nif = java.net.NetworkInterface.getByInetAddress(local)
                (nif?.displayName ?: "network") to local.hostAddress.substringBeforeLast('.')
            }
        }.getOrDefault("network" to "0.0.0")
        val salt = labSalt()
        val key = MessageDigest.getInstance("SHA-256").digest((salt + "|" + name + "|" + prefix).toByteArray()).take(6).joinToString("") { "%02x".format(it) }
        val kind = when { name.contains("wi-fi", true) || name.contains("wireless", true) || name.contains("wlan", true) -> "Wi-Fi"
            name.contains("ethernet", true) -> "Ethernet"; name.contains("mobile", true) || name.contains("cellular", true) -> "Mobile"; else -> if (fa()) "شبکه" else "Network" }
        return key to "$kind · ${key.take(4)}"
    }

    private fun labSalt(): String {
        val f = File(AppPaths.userDir, "lab.salt")
        return runCatching { f.readText().trim() }.getOrNull()?.takeIf { it.length >= 16 } ?: UUID.randomUUID().toString().also { runCatching { f.writeText(it) } }
    }

    private fun experiment(kind: ExperimentKind, title: String, ok: Boolean, detail: String, cancelled: Boolean = false) {
        val (key, label) = network()
        lab { b -> LabBooks.experiment(LabBooks.seen(b, key, label, System.currentTimeMillis()), LabExperiment(UUID.randomUUID().toString(), kind, key, title,
            when { cancelled -> ExperimentState.CANCELLED; ok -> ExperimentState.PASSED; else -> ExperimentState.FAILED }, detail.take(200), System.currentTimeMillis())) }
    }

    /** Reads this network off the UI thread (NetworkInterface lookups can take seconds on Windows) and marks it seen. */
    fun refreshNetwork() = scope.launch { physicalNetwork()?.let { (k, l) -> lab { LabBooks.seen(it, k, l, System.currentTimeMillis()) } } }

    private fun vpnOn() = c.status.value?.state == TunnelState.CONNECTED

    private fun busyText() = if (fa()) "آزمایش دیگری در LAB در حال اجراست. صبر کنید تا تمام شود یا آن را متوقف کنید." else "Another LAB test is running. Wait for it to finish or stop it first."
    private fun engineMissingText() = if (fa()) "sing-box.exe پیدا نشد؛ برنامه را دوباره نصب کنید." else "sing-box.exe is missing; reinstall the app."
    private fun failedText(e: Throwable) = (if (fa()) "آزمایش با خطا متوقف شد: " else "The test stopped with an error: ") + (e.message ?: e.javaClass.simpleName).take(160)

    /** GET that follows redirects (through the app's local proxy in System Proxy mode), for the service check. */
    private fun serviceFetch(url: String): ServiceCheck.Response {
        val started = System.nanoTime()
        var u = url
        repeat(6) {
            val conn = (URI(u).toURL().openConnection(proxy()) as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000; instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36")
                setRequestProperty("Accept-Language", "en-US,en;q=0.8")
            }
            try {
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                if (code in 300..399 && loc != null) { u = URI(u).resolve(loc).toString(); return@repeat }
                val body = (if (code >= 400) conn.errorStream else conn.inputStream)?.use { String(it.readNBytes(64 * 1024), Charsets.UTF_8) }.orEmpty()
                return ServiceCheck.Response(code, u, body, (System.nanoTime() - started) / 1_000_000)
            } finally { conn.disconnect() }
        }
        return ServiceCheck.Response(310, u, "", (System.nanoTime() - started) / 1_000_000)
    }

    private fun proxy(): Proxy = c.status.value?.takeIf { it.state == TunnelState.CONNECTED }?.localProxyPort?.let {
        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", it)) } ?: Proxy.NO_PROXY

    fun runServices() = scope.launch {
        if (!claim(ExperimentKind.SERVICES)) return@launch
        try {
            val through = vpnOn()
            val partial = mutableListOf<ServiceCheck.Result>()
            val report = ServiceCheck.run({ serviceFetch(it) }, through, cancelled = { labStop.get() }) { r ->
                partial += r
                lab { b -> b.copy(lastServices = ServiceReport(partial.map { com.drfxai.maximus.core.lab.ServiceRow(it.service.id, it.service.title, it.verdict.name, it.detail, it.ms) },
                    null, null, through, System.currentTimeMillis())) }
            }
            lab { it.copy(lastServices = ServiceReport.of(report)) }
            // Through the VPN a refusal belongs to the config's exit, not to this network: no "blocked here" finding then.
            if (!through) report.results.filter { it.verdict != ServiceCheck.Verdict.WORKS && it.verdict != ServiceCheck.Verdict.NOT_RUN }.forEach { r ->
                lab { b -> LabBooks.discover(b, LabDiscovery(DiscoveryKind.SERVICE_BLOCKED, network().first, r.service.title, r.detail, System.currentTimeMillis())) } }
            experiment(ExperimentKind.SERVICES, if (fa()) "بررسی سرویس‌ها" else "Service check", report.results.any { it.verdict == ServiceCheck.Verdict.WORKS },
                report.results.joinToString { "${it.service.title}: ${it.verdict.title}" }, cancelled = labStop.get())
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { c.message.value = failedText(e)
        } finally { labRunning.value = null }
    }

    fun runShadowLink() = scope.launch {
        if (tunnelActive()) { c.message.value = if (fa()) "ShadowLink شبکهٔ فیزیکی را می‌سنجد؛ ابتدا قطع کنید." else "ShadowLink reads the physical network; disconnect first."; return@launch }
        if (!claim(ExperimentKind.SHADOWLINK)) return@launch
        try {
            labStep.value = "captive portal"
            val portal = CaptivePortalProbe.check { url ->
                val conn = (URI(url).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply { connectTimeout = 6000; readTimeout = 6000; instanceFollowRedirects = false }
                try {
                    val code = conn.responseCode
                    // A filter page (4xx/5xx) is still an answer: read its error body instead of throwing, which read as "no reply".
                    val size = (if (code >= 400) conn.errorStream else conn.inputStream)?.use { it.readNBytes(4096).size } ?: 0
                    CaptivePortalProbe.ProbeResponse(code, conn.getHeaderField("Location"), size)
                } finally { conn.disconnect() }
            }
            if (labStop.get()) return@launch
            labStep.value = "DNS"
            val dns = runCatching { InetAddress.getAllByName("www.youtube.com").map { it.hostAddress } }.getOrNull()
            val dnsHonest = dns?.let { list -> list.isNotEmpty() && list.none { a -> a.startsWith("10.10.34.") || (a.contains('.') && !UnlockDnsList.publicIpv4(a)) } }
            if (labStop.get()) return@launch
            labStep.value = "UDP"
            val udp = runCatching { UnlockDnsWire.exchange("1.1.1.1", UnlockDnsWire.query("one.one.one.one"), 2500) != null }.getOrNull()
            if (labStop.get()) return@launch
            labStep.value = "TLS"
            val tls = runCatching { javax.net.ssl.SSLSocketFactory.getDefault().createSocket().use { s ->
                s.soTimeout = 5000
                s.connect(InetSocketAddress(InetAddress.getByName("1.1.1.1"), 443), 5000); (s as javax.net.ssl.SSLSocket).startHandshake(); true } }.getOrDefault(false)
            if (labStop.get()) return@launch
            labStep.value = "services"
            val services = runCatching { ServiceCheck.run({ serviceFetch(it) }, false, cancelled = { labStop.get() }) }.getOrNull()
            // Stopped during the service checks: the NOT_RUN rows would read as "nothing opens" (tunnel only). Keep the last report.
            if (labStop.get()) return@launch
            val (key, label) = network()
            val prior = ShadowLink.priorTransports(labBook.value.discoveries, key)
            val report = ShadowLink.fuse(key, label, ShadowLink.Signals(portal, dnsHonest, udp, tls, services), prior)
            lab { b -> LabBooks.seen(b, key, label, System.currentTimeMillis()).copy(lastShadowLink = report, lastServices = services?.let { ServiceReport.of(it) } ?: b.lastServices) }
            if (dnsHonest == false) lab { b -> LabBooks.discover(b, LabDiscovery(DiscoveryKind.DNS_TAMPERED, key, "DNS", "a censored name came back with a filter or private address", System.currentTimeMillis())) }
            if (portal == CaptivePortalProbe.Portal.CAPTIVE) lab { b -> LabBooks.discover(b, LabDiscovery(DiscoveryKind.CAPTIVE_PORTAL, key, "Portal", "generate_204 did not answer 204", System.currentTimeMillis())) }
            if (udp == false) lab { b -> LabBooks.discover(b, LabDiscovery(DiscoveryKind.TRANSPORT_BLOCKED, key, "UDP", "no DNS answer over UDP from a public resolver", System.currentTimeMillis())) }
            experiment(ExperimentKind.SHADOWLINK, "ShadowLink", report.egress != com.drfxai.maximus.core.lab.Egress.BLOCKED, report.egress.name)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { c.message.value = failedText(e)
        } finally {
            if (labStop.get()) runCatching { experiment(ExperimentKind.SHADOWLINK, "ShadowLink", false, "stopped", cancelled = true) }
            labRunning.value = null; labStep.value = null
        }
    }

    /** Live tests: each saved config through its own tunnel, step by step (address, TCP, tunnel, real page). */
    fun runLive(ids: List<String>? = null) = scope.launch {
        if (tunnelActive()) { c.message.value = if (fa()) "برای آزمایش روی شبکهٔ خودتان ابتدا قطع کنید." else "Disconnect first to test on your own network."; return@launch }
        if (!tester.ready()) { c.message.value = engineMissingText(); return@launch }
        if (!claim(ExperimentKind.LIVE)) return@launch
        val udpProtocols = setOf(com.drfxai.maximus.core.link.NodeProtocol.HYSTERIA2, com.drfxai.maximus.core.link.NodeProtocol.TUIC, com.drfxai.maximus.core.link.NodeProtocol.WIREGUARD)
        try {
            val nodes = c.book.value.nodes.filter { ids == null || it.id in ids }.take(30)
            liveRows.value = nodes.map { LiveRow(it, emptyList(), null) }
            var any = false
            var stopped = false
            for (n in nodes) {
                // A connect started mid-run moves the route into the tunnel: the rest would not measure this network.
                if (labStop.get() || tunnelActive()) { stopped = true; break }
                fun set(steps: List<Pair<String, Boolean?>>, ms: Long? = null) { liveRows.value = liveRows.value.map { if (it.node.id == n.id) it.copy(steps = steps, ms = ms) else it } }
                val steps = mutableListOf<Pair<String, Boolean?>>()
                val addr = runCatching { InetAddress.getByName(n.server) }.getOrNull()
                steps += "DNS" to (addr != null); set(steps.toList())
                val udp = n.protocol in udpProtocols
                val tcp = addr != null && !udp && runCatching { java.net.Socket().use { it.connect(InetSocketAddress(addr, n.port), 5000) }; true }.getOrDefault(false)
                steps += (if (udp) "UDP" else "TCP") to (if (udp) null else tcp)
                set(steps.toList())
                val ok = testOne(n)
                val fresh = c.book.value.nodes.firstOrNull { it.id == n.id }
                steps += "Tunnel + page" to ok; set(steps.toList(), if (ok) fresh?.lastLatencyMs else null)
                any = any || ok
            }
            experiment(ExperimentKind.LIVE, if (fa()) "آزمایش زنده" else "Live tests", any, liveRows.value.count { r -> r.steps.lastOrNull()?.second == true }.toString() + "/" + nodes.size,
                cancelled = stopped)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { c.message.value = failedText(e)
        } finally { labRunning.value = null }
    }

    /** Revive configs that fail here: repaired copies tested with real requests; the first that works is saved as new. */
    fun runRevive() = scope.launch {
        if (tunnelActive()) { c.message.value = if (fa()) "برای احیای کانفیگ‌ها ابتدا قطع کنید." else "Disconnect first to revive configs on your own network."; return@launch }
        if (!tester.ready()) { c.message.value = engineMissingText(); return@launch }
        if (!claim(ExperimentKind.REVIVE)) return@launch
        try {
            val failing = c.book.value.nodes.filter { it.lastTestOk == false && it.link != null }.take(8)
            reviveRows.value = failing.map { ReviveRow(it, emptyList(), null) }
            // Only addresses that passed the clean-IP scan here; a failed probe is not a clean edge.
            val clean = c.cleanIps.value.filter { it.ok }.take(3).map { it.ip }
            var revived = 0
            var stopped = false
            for (n in failing) {
                if (labStop.get() || tunnelActive()) { stopped = true; break }
                val draft = n.link?.let { ConfigDraft.fromLink(it) } ?: continue
                val variants = ConfigRevival.variants(draft, clean)
                val links = variants.map { it.draft.toLink() }.toSet()
                // A working copy from an earlier revival is already saved: don't add another one each run.
                ConfigRevival.alreadyRevived(n, links, c.book.value.nodes)?.let { prev ->
                    reviveRows.value = reviveRows.value.map { if (it.node.id == n.id) it.copy(savedAs = prev.name) else it }
                    continue
                }
                val tried = mutableListOf<Pair<String, Boolean?>>()
                var saved: String? = null
                for (v in variants) {
                    if (labStop.get() || tunnelActive()) { stopped = true; break }
                    val parsed = v.draft.check().second ?: continue
                    val link = v.draft.toLink()
                    if (c.book.value.nodes.any { it.link == link }) continue
                    tried += v.label to null
                    reviveRows.value = reviveRows.value.map { if (it.node.id == n.id) it.copy(tried = tried.toList()) else it }
                    val candidate = store.toNode(parsed, NodeSource.LINK, link = link)
                    val result = tester.test(candidate, 8)
                    val ok = result.isSuccess
                    tried[tried.lastIndex] = v.label to ok
                    reviveRows.value = reviveRows.value.map { if (it.node.id == n.id) it.copy(tried = tried.toList()) else it }
                    if (ok) {
                        val name = ConfigRevival.revivedName(n.name)
                        store.update { b -> b.copy(nodes = b.nodes + candidate.copy(name = name, lastTestOk = true, lastTestAt = System.currentTimeMillis(), lastLatencyMs = result.getOrNull()?.latencyMs)) }
                        c.book.value = store.load(); saved = name; revived++
                        lab { b -> LabBooks.discover(b, LabDiscovery(DiscoveryKind.CONFIG_REVIVED, network().first, n.name, v.label, System.currentTimeMillis())) }
                        break
                    }
                }
                reviveRows.value = reviveRows.value.map { if (it.node.id == n.id) it.copy(tried = tried.toList(), savedAs = saved ?: it.savedAs) else it }
                if (stopped) break
            }
            experiment(ExperimentKind.REVIVE, if (fa()) "احیای کانفیگ‌ها" else "Revive configs", revived > 0, "$revived/${failing.size}", cancelled = stopped)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { c.message.value = failedText(e)
        } finally { labRunning.value = null }
    }

    /** Domain fronting: saves the TLS/CDN config dialled at a clean edge address after a real request passes through it. */
    fun saveFronted(node: Node, edgeIp: String, sni: String, port: String) = scope.launch {
        val d = node.link?.let { ConfigDraft.fromLink(it) } ?: run { c.message.value = if (fa()) "این کانفیگ لینک اشتراک ندارد و نمی‌توان آن را فرانت کرد." else "This config has no share link to front."; return@launch }
        val f = ConfigRevival.fronted(d, edgeIp, sni, port) ?: run { c.message.value = if (fa()) "فقط کانفیگ‌های TLS با WebSocket، gRPC، HTTPUpgrade یا XHTTP قابل فرانت هستند." else "Only TLS configs over WebSocket, gRPC, HTTPUpgrade or XHTTP can be fronted."; return@launch }
        val (err, parsed) = f.check()
        if (parsed == null) { c.message.value = err; return@launch }
        val link = f.toLink()
        if (c.book.value.nodes.any { it.link == link }) { c.message.value = if (fa()) "این کانفیگ فرانت‌شده از قبل ذخیره شده است." else "This fronted config is already saved."; return@launch }
        if (tunnelActive()) { c.message.value = if (fa()) "برای آزمایش روی شبکهٔ خودتان ابتدا قطع کنید." else "Disconnect first to test on your own network."; return@launch }
        if (!tester.ready()) { c.message.value = engineMissingText(); return@launch }
        if (!claim(ExperimentKind.FRONTING)) return@launch
        try {
            val candidate = store.toNode(parsed, NodeSource.LINK, link = link)
            val result = tester.test(candidate, 10)
            val ok = result.isSuccess
            if (ok) { store.update { b -> b.copy(nodes = b.nodes + candidate.copy(lastTestOk = true, lastTestAt = System.currentTimeMillis(), lastLatencyMs = result.getOrNull()?.latencyMs)) }; c.book.value = store.load()
                lab { b -> LabBooks.discover(b, LabDiscovery(DiscoveryKind.FRONTING_WORKS, network().first, node.name, edgeIp, System.currentTimeMillis())) } }
            c.message.value = if (ok) (if (fa()) "کانفیگ فرانت‌شده کار کرد و ذخیره شد." else "The fronted config worked and was saved.") else (if (fa()) "کانفیگ فرانت‌شده پاسخ نداد؛ ذخیره نشد." else "The fronted config did not answer; it was not saved.")
            experiment(ExperimentKind.FRONTING, "Domain fronting", ok, edgeIp)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { c.message.value = failedText(e)
        } finally { labRunning.value = null }
    }

    fun stopLab() = labStop.set(true)

    /** Android "Clear learned network data": the LAB book, automation runs, Unlock server checks and clean IPs. Saved configs stay. */
    fun clearLearned() {
        stopLab()
        lab { LabBook() }
        autoStatus.value = emptyMap(); runCatching { autoFile.delete() }
        liveRows.value = emptyList(); reviveRows.value = emptyList()
        c.cleanIps.value = emptyList()
        c.updateSettings { it.copy(unlock = it.unlock.copy(checks = emptyList())) }
        lastAutoNetwork = null
    }
    fun retireVerified(nodeId: String, network: String) = lab { LabBooks.retire(it, nodeId, network) }
    fun disableVerified(nodeId: String, network: String, off: Boolean) = lab { LabBooks.disable(it, nodeId, network, off) }

    fun refreshResearch() = scope.launch {
        if (researchBusy.value) return@launch
        researchBusy.value = true
        try { research.value = LabResearch.parse(http("https://api.github.com/repos/SagerNet/sing-box/releases?per_page=5", accept = "application/vnd.github+json")) }
        catch (e: Exception) { c.message.value = (if (fa()) "یادداشت‌های انتشار خوانده نشد: " else "Could not read the release notes: ") + (e.message ?: e.javaClass.simpleName).take(120) }
        finally { researchBusy.value = false }
    }

    // ---------------- Connection analytics ----------------
    val analytics = ConnectionAnalytics()
    val analyticsTick = MutableStateFlow(0)
    val pingMs = MutableStateFlow<Long?>(null)

    init {
        scope.launch {
            var n = 0
            var tick = 0
            while (isActive) {
                delay(5000)
                tick++
                val s = c.status.value
                if (s?.state == TunnelState.CONNECTED && n++ % 6 == 0) pingMs.value = runCatching { ping() }.getOrNull()
                if (analytics.record(s, if (s?.state == TunnelState.CONNECTED) pingMs.value else null)) analyticsTick.value++
                // Every minute while no tunnel is up (the old check counted ticks only while connected, so it never ran
                // with the VPN off, which is the only time automation may run).
                // This also keeps the physical network current for the LAB screen and for TUN sessions started later.
                if (tick % 12 == 1 && !tunnelActive()) {
                    val key = runCatching { physicalNetwork()?.first }.getOrNull()
                    if (c.settings.value.labAutomation && key != null && com.drfxai.maximus.core.lab.AutoLab.networkChanged(lastAutoNetwork, key)) {
                        lastAutoNetwork = key; runAutomation(com.drfxai.maximus.core.lab.AutoTrigger.NETWORK_CHANGED) }
                }
            }
        }
        // Network health (Android: connection results per network): a connect that comes up counts as a success here,
        // one that fails as a failure. Nothing else wrote these counts, so health always showed "—".
        scope.launch {
            var last: TunnelState? = null
            c.status.collect { st ->
                val state = st?.state
                if (state != last) {
                    val outcome = when { state == TunnelState.CONNECTED -> true; state == TunnelState.FAILED && last == TunnelState.CONNECTING -> false; else -> null }
                    if (outcome != null) runCatching {
                        physicalNetwork()?.let { (k, l) -> lab { LabBooks.result(LabBooks.seen(it, k, l, System.currentTimeMillis()), k, outcome) } }
                    }
                    if (!routeIsTunnel()) runCatching { physicalNetwork() }
                    last = state
                }
            }
        }
    }

    /** Round trip of a small HTTPS request through the current path (the Android ping card). */
    private fun ping(): Long {
        val t = System.nanoTime()
        val conn = (URI("https://www.gstatic.com/generate_204").toURL().openConnection(proxy()) as HttpURLConnection).apply { connectTimeout = 6000; readTimeout = 6000 }
        try { conn.responseCode } finally { conn.disconnect() }
        return (System.nanoTime() - t) / 1_000_000
    }

    // ---------------- LAB automation ----------------
    @Volatile private var lastAutoNetwork: String? = null
    private val autoFile get() = File(AppPaths.userDir, "automation.json")
    val autoStatus = MutableStateFlow(runCatching { json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(com.drfxai.maximus.core.lab.AutoStatus.serializer()), autoFile.readText()) }
        .getOrDefault(emptyList()).associateBy { it.task })
    val autoRunning = MutableStateFlow(false)

    /** The experiment of [kind] this run recorded at or after [since], or null when the run did not happen (busy, VPN). */
    private fun ranSince(kind: ExperimentKind, since: Long) = labBook.value.experiments.firstOrNull { it.kind == kind && it.at >= since }

    /** Runs the upkeep tasks in order (Android AutomationScheduler), each skipped when a VPN is up or it ran recently here. */
    fun runAutomation(trigger: com.drfxai.maximus.core.lab.AutoTrigger) = scope.launch {
        synchronized(autoRunning) { if (autoRunning.value) return@launch; autoRunning.value = true }
        try {
            for (task in com.drfxai.maximus.core.lab.AutoTask.entries) {
                val key = network().first
                val now = System.currentTimeMillis()
                val failing = c.book.value.nodes.count { it.lastTestOk == false && it.link != null }
                val skip = com.drfxai.maximus.core.lab.AutoLab.skip(task, autoStatus.value[task], trigger, key, tunnelActive(), labRunning.value != null || protocols.value.running || c.cleanRunning.value, failing, now)
                var ok = false; var found = 0
                if (skip == null) when (task) {
                    com.drfxai.maximus.core.lab.AutoTask.NETWORK_CHECK -> { runShadowLink().join(); val r = labBook.value.lastShadowLink; ok = r != null && r.at >= now; found = if (ok) r!!.recommended.size else 0 }
                    com.drfxai.maximus.core.lab.AutoTask.CLEAN_IP_SCAN -> { c.startCleanIps(60).join(); found = c.cleanIps.value.count { it.ok }; ok = found > 0 }
                    com.drfxai.maximus.core.lab.AutoTask.CONFIG_REVIVAL -> {
                        runRevive().join()
                        // OK only when the revival really ran to the end here (not refused, stopped or cut by a connect).
                        val e = ranSince(ExperimentKind.REVIVE, now)
                        ok = e != null && e.state != ExperimentState.CANCELLED
                        found = if (e != null) reviveRows.value.count { it.savedAs != null } else 0
                    }
                }
                val next = com.drfxai.maximus.core.lab.AutoLab.record(task, key, now, skip, ok, found, autoStatus.value[task])
                autoStatus.value = autoStatus.value + (task to next)
                runCatching { writeAtomic(autoFile, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(com.drfxai.maximus.core.lab.AutoStatus.serializer()), autoStatus.value.values.toList())) }
            }
        } finally { autoRunning.value = false }
    }

    // ---------------- Secret chat ----------------
    private val chatFile get() = File(AppPaths.userDir, "secret-chat.dat")
    private val protector = DpapiProtector.forThisOs()
    val chat = SecretChatStore(
        load = { runCatching { String(protector.unprotect(chatFile.readBytes()), Charsets.UTF_8) }.getOrNull() },
        save = { text -> runCatching { if (text == null) chatFile.delete() else chatFile.writeBytes(protector.protect(text.toByteArray(Charsets.UTF_8))) } })
    val chatBook = MutableStateFlow(chat.book)
    fun chatOpen(peer: String, alias: String) = chat.open(peer, alias).also { chatBook.value = chat.book }
    fun chatTimer(id: String, t: EphemeralTimer) { chat.setTimer(id, t); chatBook.value = chat.book }
    fun chatDelete(id: String) { chat.delete(id); chatBook.value = chat.book }
    fun chatNuke() { chat.nuke(); chatBook.value = chat.book }
    fun chatRegenerate() { chat.regenerate(); chatBook.value = chat.book }

    // ---------------- GOD browser ----------------
    val browserTabs = MutableStateFlow(0)
    private val browserDir get() = File(AppPaths.userDir, "browser-sandbox")

    fun edge(): File? = GodBrowser.EDGE_PATHS.map { p -> File(p.replace(Regex("%([^%]+)%")) { m -> System.getenv(m.groupValues[1]) ?: "" }) }.firstOrNull { it.isFile }

    /** Opens [input] in a sandboxed Edge session through the app's tunnel; false when Edge is not found. */
    fun browse(input: String): Boolean {
        val exe = edge() ?: return false
        val url = GodBrowser.target(input)
        val profile = File(browserDir, "profile").apply { mkdirs() }
        val proxy = c.status.value?.takeIf { it.state == TunnelState.CONNECTED }?.localProxyPort?.let { "PROXY 127.0.0.1:$it" }
        val pac = File(browserDir, "maximus.pac").apply { writeText(GodBrowser.pac(proxy)) }
        val args = listOf(exe.absolutePath) + GodBrowser.edgeArgs(profile.absolutePath, pac.toURI().toString(), url, c.settings.value.browserAppWindow)
        return runCatching { ProcessBuilder(args).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start(); browserTabs.value++ ; true }.getOrDefault(false)
    }

    /** Wipe: closes the sandboxed sessions and deletes their profile (cookies, cache, storage). */
    fun wipeBrowser() {
        if (AppPaths.isWindows) runCatching {
            val dir = File(browserDir, "profile").absolutePath.replace("'", "''")
            UnlockSessionShell.run("Get-CimInstance Win32_Process -Filter \"Name='msedge.exe'\" | Where-Object { \$_.CommandLine -like '*$dir*' } | ForEach-Object { Stop-Process -Id \$_.ProcessId -Force -ErrorAction SilentlyContinue }")
        }
        File(browserDir, "profile").deleteRecursively()
        browserTabs.value = 0
    }

    // ---------------- Ghost Rider panic lock ----------------
    /** Disconnect, wipe secret chats, wipe the browser sandbox (the Android panic lock). */
    fun panic() { c.disconnect(); chatNuke(); wipeBrowser(); c.message.value = if (fa()) "قفل اضطراری: قطع شد، چت‌های مخفی و مرورگر پاک شدند." else "Panic lock: disconnected, secret chats and browser wiped." }

    // ---------------- Config editor ----------------
    /** Saves [draft] as an edit of [node] (null = a new config); the error to show, or null. */
    fun saveDraft(node: Node?, draft: ConfigDraft): String? {
        val (err, parsed) = draft.check()
        if (parsed == null) return err
        val link = draft.toLink()
        val compact = Json.encodeToString(JsonObject.serializer(), parsed.outbound)
        if (node == null) {
            store.update { b -> b.copy(nodes = b.nodes + store.toNode(parsed.copy(name = draft.name.trim().ifEmpty { parsed.name }), NodeSource.LINK, link = link)) }
        } else {
            val edited = node.copy(name = draft.name.trim().ifEmpty { node.name }.take(120), protocol = parsed.protocol, server = parsed.server, port = parsed.port,
                outbound = compact, endpoint = parsed.endpoint, cdnTransport = parsed.cdnTransport, link = link,
                lastTestOk = null, lastLatencyMs = null, lastTestAt = null, lastError = null)
            store.replace(edited)
        }
        c.book.value = store.load()
        return null
    }

    /** The SHA-256 of the server's TLS certificate (Android "Fetch certificate fingerprint"), hex. */
    fun fetchFingerprint(address: String, port: Int, sni: String): Result<String> = runCatching {
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
        var cert: java.security.cert.X509Certificate? = null
        ctx.init(null, arrayOf(object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) { cert = chain?.firstOrNull() }
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }), null)
        (ctx.socketFactory.createSocket() as javax.net.ssl.SSLSocket).use { s ->
            if (sni.isNotBlank()) s.sslParameters = s.sslParameters.apply { serverNames = listOf(javax.net.ssl.SNIHostName(sni)) }
            s.connect(InetSocketAddress(address, port), 6000); s.soTimeout = 6000; s.startHandshake()
        }
        MessageDigest.getInstance("SHA-256").digest(cert!!.encoded).joinToString("") { "%02x".format(it) }
    }

    // ---------------- Share / scan ----------------
    /** QR codes visible on this PC's screens right now (Android "Scan from another phone", from the screen instead). */
    fun scanScreen(): List<String> = runCatching {
        val bounds = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.defaultConfiguration.bounds }
        bounds.flatMap { b -> QrImage.decode(java.awt.Robot().createScreenCapture(b)) }.distinct()
    }.getOrDefault(emptyList())

    enum class ScanState { ADDED, ALREADY, REFUSED }
    data class ScanRow(val text: String, val name: String?, val state: ScanState, val nodeId: String?)

    /** Saves the configs read from QR codes: share links only, each once (Android ScanShareScreen's New / Already saved). */
    fun saveScanned(texts: List<String>): List<ScanRow> = texts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(64).map { t ->
        c.book.value.nodes.firstOrNull { it.link == t }?.let { return@map ScanRow(t, it.name, ScanState.ALREADY, it.id) }
        when (val r = com.drfxai.maximus.core.link.ShareLinkParser.parse(t)) {
            is com.drfxai.maximus.core.link.ParseResult.Ok -> {
                val n = store.toNode(r.node, NodeSource.LINK, link = t)
                store.update { b -> b.copy(nodes = b.nodes + n) }
                c.book.value = store.load()
                ScanRow(t, n.name, ScanState.ADDED, n.id)
            }
            is com.drfxai.maximus.core.link.ParseResult.Error -> ScanRow(t, null, ScanState.REFUSED, null)
        }
    }

    // ---------------- helpers ----------------
    /** Write then rename, so a crash or power loss mid-write never leaves a half-written lab.json / automation.json. */
    private fun writeAtomic(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        try { java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE) }
        catch (e: Exception) { f.writeText(text); tmp.delete() } // e.g. antivirus holding the file: fall back to a direct write
    }
    private fun http(url: String, accept: String? = null): String = String(httpBytes(url, 4_000_000, accept), Charsets.UTF_8)
    private fun httpBytes(url: String, max: Int, accept: String? = null): ByteArray {
        val conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 20_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MAXIMUS-VPN-desktop/${BuildInfo.VERSION}")
            accept?.let { setRequestProperty("Accept", it) }
        }
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            val b = conn.inputStream.use { it.readNBytes(max + 1) }
            if (b.size > max) throw IOException("response too large")
            return b
        } finally { conn.disconnect() }
    }
}

/** A one-off PowerShell command from the (non-elevated) app. */
object UnlockSessionShell {
    fun run(command: String): String = com.drfxai.maximus.desktop.helper.UnlockSession.powershell(listOf(command))
}
