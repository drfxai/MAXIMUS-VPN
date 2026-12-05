package com.drfxai.maximus.core.store

import com.drfxai.maximus.core.link.ImportResult
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeSource
import com.drfxai.maximus.core.link.ParsedNode
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.link.SubscriptionDecoder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.UUID

/** Encrypts the stored nodes at rest. On Windows: DPAPI (current user). */
interface DataProtector {
    /** Short name stored in the file header, so a file written by another protector is not misread. */
    val id: String
    fun protect(plain: ByteArray): ByteArray
    fun unprotect(sealed: ByteArray): ByteArray
}

/** No encryption (development on non-Windows hosts only). */
object PlainProtector : DataProtector {
    override val id = "plain"
    override fun protect(plain: ByteArray) = plain
    override fun unprotect(sealed: ByteArray) = sealed
}

@Serializable
data class NodeBook(val nodes: List<Node> = emptyList(), val subscriptions: List<Subscription> = emptyList())

/**
 * The user's personal configs and subscriptions, in one file: "MXN1:<protector id>\n" + protected JSON.
 * Writes go to a temp file first and replace the old one, so a crash never leaves half a file.
 */
class NodeStore(private val file: File, private val protector: DataProtector) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val compact = Json

    @Synchronized fun load(): NodeBook {
        if (!file.exists()) return NodeBook()
        val bytes = file.readBytes()
        val nl = bytes.indexOf('\n'.code.toByte())
        require(nl > 0) { "node file has no header" }
        val header = String(bytes, 0, nl, Charsets.US_ASCII)
        require(header == "MXN1:${protector.id}") { "node file was written with another protector (${header.take(20)})" }
        val plain = protector.unprotect(bytes.copyOfRange(nl + 1, bytes.size))
        return json.decodeFromString(NodeBook.serializer(), String(plain, Charsets.UTF_8))
    }

    @Synchronized fun save(book: NodeBook) {
        file.parentFile?.mkdirs()
        val body = protector.protect(json.encodeToString(NodeBook.serializer(), book).toByteArray(Charsets.UTF_8))
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes("MXN1:${protector.id}\n".toByteArray(Charsets.US_ASCII) + body)
        if (!tmp.renameTo(file)) { file.delete(); check(tmp.renameTo(file)) { "could not replace ${file.name}" } }
    }

    @Synchronized fun update(change: (NodeBook) -> NodeBook): NodeBook = change(load()).also(::save)

    fun toNode(p: ParsedNode, source: NodeSource, subscriptionId: String? = null, link: String? = null, id: String = UUID.randomUUID().toString()) = Node(
        id = id, name = p.name, protocol = p.protocol, server = p.server, port = p.port,
        outbound = compact.encodeToString(JsonObject.serializer(), p.outbound), endpoint = p.endpoint,
        cdnTransport = p.cdnTransport, source = source, subscriptionId = subscriptionId, link = link,
    )

    /** Adds what [result] parsed as manual nodes; returns how many were new (identical outbounds are skipped). */
    fun addImported(result: ImportResult, source: NodeSource, links: List<String?> = emptyList()): Int {
        var added = 0
        update { book ->
            val existing = book.nodes.map { it.outbound }.toMutableSet()
            val fresh = result.nodes.mapIndexedNotNull { i, p ->
                val n = toNode(p, source, link = links.getOrNull(i))
                if (existing.add(n.outbound)) n else null
            }
            added = fresh.size
            book.copy(nodes = book.nodes + fresh)
        }
        return added
    }

    /**
     * Replaces the nodes of one subscription with what its URL returned now, keeping test results of nodes whose
     * outbound did not change. Manual nodes are never touched. [meta] is what the answer's headers said (title, usage,
     * expiry...). A subscription already stored keeps what the user changed meanwhile (its name, preset, User-Agent):
     * only the update's own fields are written over it.
     */
    fun applySubscription(sub: Subscription, body: String, now: Long,
                          meta: com.example.vpn.subscription.SubscriptionLink.Meta = com.example.vpn.subscription.SubscriptionLink.Meta()): ImportResult {
        val result = SubscriptionDecoder.decode(body)
        update { book ->
            if (result.isEmpty) {
                book.copy(subscriptions = book.subscriptions.map { if (it.id == sub.id) it.copy(lastError = result.errors.firstOrNull() ?: "empty") else it })
            } else {
                val old = book.nodes.filter { it.subscriptionId == sub.id }.associateBy { it.outbound }
                val fresh = result.nodes.map { p ->
                    val n = toNode(p, NodeSource.SUBSCRIPTION, subscriptionId = sub.id)
                    old[n.outbound]?.let { prev -> n.copy(id = prev.id, lastTestAt = prev.lastTestAt, lastLatencyMs = prev.lastLatencyMs, lastTestOk = prev.lastTestOk) } ?: n
                }.distinctBy { it.outbound }
                val subs = if (book.subscriptions.any { it.id == sub.id }) book.subscriptions.map { if (it.id == sub.id) it.withMeta(meta).copy(lastUpdatedAt = now, lastError = null) else it }
                    else book.subscriptions + sub.withMeta(meta).copy(lastUpdatedAt = now, lastError = null)
                book.copy(nodes = book.nodes.filter { it.subscriptionId != sub.id } + fresh, subscriptions = subs)
            }
        }
        return result
    }

    fun delete(nodeId: String) = update { b -> b.copy(nodes = b.nodes.filter { it.id != nodeId }) }

    fun deleteSubscription(subId: String) = update { b ->
        b.copy(nodes = b.nodes.filter { it.subscriptionId != subId }, subscriptions = b.subscriptions.filter { it.id != subId })
    }

    fun replace(node: Node) = update { b -> b.copy(nodes = b.nodes.map { if (it.id == node.id) node else it }) }
}
