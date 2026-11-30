package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.IpcOp
import com.drfxai.maximus.core.ipc.NodeSpec
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeSource
import com.drfxai.maximus.core.link.SingBoxJsonImporter
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.link.SubscriptionDecoder
import com.drfxai.maximus.core.link.SubscriptionUrl
import com.drfxai.maximus.core.store.NodeBook
import com.drfxai.maximus.core.store.NodeStore
import com.drfxai.maximus.core.verify.CloudflareProbe
import com.drfxai.maximus.desktop.helper.EngineFiles
import com.drfxai.maximus.desktop.win.Autostart
import com.drfxai.maximus.desktop.win.DpapiProtector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.UUID

/** The UI's state and actions. All blocking work runs on Dispatchers.IO. */
class AppController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = NodeStore(File(AppPaths.userDir, "nodes.dat"), DpapiProtector.forThisOs())
    private val helper by lazy { HelperClient() }
    private val tester = NodeTester()
    private val compact = Json
    private val prettyJson = Json { prettyPrint = true }

    val settings = MutableStateFlow(DesktopSettings.load())
    val book = MutableStateFlow(runCatching { store.load() }.getOrElse { NodeBook() })
    val status = MutableStateFlow<HelperStatus?>(null)
    val message = MutableStateFlow<String?>(null)
    val logs = MutableStateFlow<List<String>>(emptyList())
    val testing = MutableStateFlow<Set<String>>(emptySet())
    val busy = MutableStateFlow(false)
    val autostart = MutableStateFlow(Autostart.isEnabled())

    val lang: StateFlow<String> get() = languageFlow
    private val languageFlow = MutableStateFlow(settings.value.language)

    init {
        // Poll the helper only while it already runs; never start it (no UAC prompt) just to show status.
        scope.launch {
            while (isActive) {
                val s = runCatching { helper.call(IpcOp.STATUS, start = false).status }.getOrNull()
                if (s != null) onStatus(s)
                delay(1000)
            }
        }
    }

    private fun onStatus(s: HelperStatus) {
        val previous = status.value
        status.value = s
        if (s.state == TunnelState.CONNECTED && previous?.state != TunnelState.CONNECTED && settings.value.selection == "smart") {
            s.current?.let { key -> updateSettings { it.copy(verifiedHere = key) } }
        }
    }

    fun updateSettings(change: (DesktopSettings) -> DesktopSettings) {
        val next = change(settings.value)
        settings.value = next
        languageFlow.value = next.language
        runCatching { DesktopSettings.save(next) }
    }

    private fun spec(n: Node) = NodeSpec(n.id, n.name, n.outbound, n.endpoint, n.cdnTransport, n.lastTestOk, n.lastLatencyMs)

    fun connect() = scope.launch {
        busy.value = true
        try {
            val sel = settings.value.selection
            val nodes = book.value.nodes
            val req = when {
                sel == "smart" -> ConnectRequest(true, null, nodes.map(::spec), settings.value.includeNodesInSmart, settings.value.killSwitch, settings.value.verifiedHere)
                sel.startsWith("node:") -> {
                    val id = sel.removePrefix("node:")
                    ConnectRequest(false, Candidate(EngineId.NODE, id), nodes.filter { it.id == id }.map(::spec), false, settings.value.killSwitch)
                }
                else -> ConnectRequest(false, Candidate(EngineId.fromKey(sel) ?: EngineId.LANTERN), emptyList(), false, settings.value.killSwitch)
            }
            val r = helper.call(IpcOp.CONNECT, req)
            r.status?.let(::onStatus)
            if (!r.ok) message.value = r.error
        } catch (e: HelperStartException) {
            message.value = HelperStartException.text(e.reason, e.detail, e.logPath, languageFlow.value)
        } catch (e: Exception) {
            message.value = e.message
        } finally { busy.value = false }
    }

    /** The Smart connect button: switch the selection to Smart Connect and connect. */
    fun connectSmart() { updateSettings { it.copy(selection = "smart") }; connect() }

    fun disconnect() = scope.launch { runCatching { helper.call(IpcOp.DISCONNECT, start = false) }.onSuccess { it.status?.let(::onStatus) }.onFailure { message.value = it.message } }
    fun verify() = scope.launch { runCatching { helper.call(IpcOp.VERIFY, start = false) }.onSuccess { it.status?.let(::onStatus) }.onFailure { message.value = it.message } }
    fun refreshLogs() = scope.launch { logs.value = runCatching { helper.call(IpcOp.LOGS, start = false).logs.orEmpty() }.getOrElse { listOf("helper is not running: ${it.message}") } }

    fun setHelperTask(enabled: Boolean) = scope.launch {
        runCatching { helper.call(if (enabled) IpcOp.INSTALL_TASK else IpcOp.REMOVE_TASK) }
            .onSuccess { if (!it.ok) message.value = it.error }.onFailure { message.value = it.message }
    }

    fun setAutostart(enabled: Boolean) { if (Autostart.set(enabled)) autostart.value = enabled else message.value = "autostart works in the installed app only" }

    /** Paste box: links, JSON, base64 lists or a subscription URL. */
    fun import(text: String) = scope.launch {
        val t = text.trim()
        if (SubscriptionUrl.looksLikeSubscription(t)) {
            val sub = Subscription(UUID.randomUUID().toString(), runCatching { java.net.URI(t).host }.getOrNull() ?: "subscription", t)
            refreshSubscription(sub)
            return@launch
        }
        val result = SubscriptionDecoder.decode(t)
        val links = if (t.startsWith("{") || t.startsWith("[")) emptyList() else t.lines().map { it.trim() }.filter { it.contains("://") }
        val added = runCatching { store.addImported(result, if (links.isEmpty()) NodeSource.JSON else NodeSource.LINK, links.takeIf { it.size == result.nodes.size } ?: emptyList()) }
            .getOrElse { message.value = it.message; 0 }
        book.value = store.load()
        message.value = String.format(com.drfxai.maximus.desktop.ui.S.IMPORTED.t(lang.value), added, result.errors.size + (result.nodes.size - added)) +
            (result.errors.firstOrNull()?.let { "\n$it" } ?: "")
    }

    fun importFile(file: File) { if (file.length() <= SubscriptionDecoder.MAX_BYTES) import(file.readText()) else message.value = "file is larger than 4 MiB" }

    private fun refreshSubscription(sub: Subscription) {
        val body = runCatching { SubscriptionFetcher.fetch(sub.url) }
        body.onSuccess { b ->
            val r = store.applySubscription(sub, b, System.currentTimeMillis())
            message.value = "${sub.name}: ${r.nodes.size}" + (r.errors.firstOrNull()?.let { " — $it" } ?: "")
        }.onFailure { e ->
            store.update { bk -> if (bk.subscriptions.any { it.id == sub.id }) bk.copy(subscriptions = bk.subscriptions.map { if (it.id == sub.id) it.copy(lastError = e.message) else it }) else bk }
            message.value = "${sub.name}: ${e.message}"
        }
        book.value = store.load()
    }

    fun refresh(subId: String) = scope.launch { book.value.subscriptions.firstOrNull { it.id == subId }?.let { refreshSubscription(it) } }
    fun refreshAll() = scope.launch { book.value.subscriptions.forEach { refreshSubscription(it) } }
    fun deleteSubscription(id: String) = scope.launch { store.deleteSubscription(id); book.value = store.load() }
    fun delete(id: String) = scope.launch {
        store.delete(id); book.value = store.load()
        if (settings.value.selection == "node:$id") updateSettings { it.copy(selection = "smart") }
    }

    /** Saves a rename and/or an edited outbound; false when the JSON is not one valid sing-box outbound/endpoint. */
    fun saveEdit(node: Node, name: String, outboundJson: String): Boolean {
        val parsed = SingBoxJsonImporter.import(outboundJson).nodes.singleOrNull() ?: return false
        val edited = node.copy(
            name = name.trim().ifEmpty { node.name }.take(120),
            outbound = compact.encodeToString(JsonObject.serializer(), parsed.outbound),
            endpoint = parsed.endpoint, cdnTransport = parsed.cdnTransport, server = parsed.server, port = parsed.port,
            link = if (compact.encodeToString(JsonObject.serializer(), parsed.outbound) == node.outbound) node.link else null,
            lastTestOk = null, lastLatencyMs = null, lastTestAt = null, lastError = null,
        )
        store.replace(edited); book.value = store.load()
        return true
    }

    fun prettyOutbound(node: Node): String = runCatching {
        prettyJson.encodeToString(JsonObject.serializer(), compact.parseToJsonElement(node.outbound) as JsonObject)
    }.getOrDefault(node.outbound)

    fun test(id: String) = scope.launch { testOne(id) }
    fun testAll() = scope.launch { book.value.nodes.map { it.id }.forEach { testOne(it) } }

    private fun testOne(id: String) {
        val node = book.value.nodes.firstOrNull { it.id == id } ?: return
        testing.value = testing.value + id
        val r = tester.test(node)
        val now = System.currentTimeMillis()
        val updated = r.fold(
            { node.copy(lastTestAt = now, lastTestOk = true, lastLatencyMs = it.latencyMs, lastError = null) },
            { node.copy(lastTestAt = now, lastTestOk = false, lastLatencyMs = null, lastError = (it.message ?: "failed").take(160)) },
        )
        runCatching { store.replace(updated) }
        book.value = store.load()
        testing.value = testing.value - id
    }

    fun diagnostics() = scope.launch {
        val files = EngineFiles(AppPaths.engineDir)
        val lines = buildList {
            add("MAXIMUS VPN desktop ${BuildInfo.VERSION}, ${System.getProperty("os.name")} ${System.getProperty("os.arch")}, Java ${System.getProperty("java.version")}")
            add("engines: ${AppPaths.engineDir}")
            add("available: ${files.available().joinToString { it.key }}")
            add("missing: ${files.missing().ifEmpty { listOf("none") }.joinToString()}")
            add("helper running: ${helper.reachable()}")
            add("Cloudflare direct: ${CloudflareProbe().probe().label}")
            add("node store: ${if (AppPaths.isWindows) "DPAPI (current user)" else "plain (non-Windows dev)"}, ${book.value.nodes.size} nodes")
        }
        logs.value = lines + listOf("") + runCatching { helper.call(IpcOp.LOGS, start = false).logs.orEmpty() }.getOrDefault(emptyList())
    }
}
