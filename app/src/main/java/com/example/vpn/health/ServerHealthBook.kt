package com.example.vpn.health

import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import org.json.JSONObject

/**
 * What the last test of each server found on each network: working, slow, dead (no traffic through it) or unresolved
 * (its name gave no address, not even over DNS-over-HTTPS), with the latency and when. The server list shows it, sorts
 * by it ("Best here") and "Remove dead" reads it. Networks are the coarse network keys (carrier code, "wifi:<fp>"); at
 * most [MAX_NETWORKS] networks and [MAX_PER_NETWORK] servers each are kept, oldest dropped. [load]/[save] hold the JSON.
 */
class ServerHealthBook(private val load: () -> String?, private val save: (String) -> Unit) {
    enum class Status { WORKING, SLOW, DEAD, UNRESOLVED }

    data class Entry(val status: Status, val latencyMs: Long?, val at: Long, val detail: String? = null)

    private val networks: LinkedHashMap<String, LinkedHashMap<String, Entry>> by lazy { parse(load()) }

    @Synchronized
    fun forNetwork(network: String): Map<String, Entry> = networks[network]?.toMap().orEmpty()

    @Synchronized
    fun record(network: String, results: Map<String, Entry>) {
        if (results.isEmpty()) return
        val map = networks.remove(network) ?: LinkedHashMap()
        results.forEach { (id, e) -> map.remove(id); map[id] = e }
        while (map.size > MAX_PER_NETWORK) map.remove(map.keys.first())
        networks[network] = map
        while (networks.size > MAX_NETWORKS) networks.remove(networks.keys.first())
        persist()
    }

    @Synchronized
    fun forget(ids: Collection<String>) {
        if (ids.isEmpty()) return
        networks.values.forEach { m -> ids.forEach { m.remove(it) } }
        persist()
    }

    private fun persist() {
        val root = JSONObject()
        networks.forEach { (net, m) ->
            root.put(net, JSONObject().apply {
                m.forEach { (id, e) ->
                    put(id, JSONObject().put("s", e.status.name).put("at", e.at).apply {
                        e.latencyMs?.let { put("ms", it) }
                        e.detail?.let { put("d", it.take(160)) }
                    })
                }
            })
        }
        save(root.toString())
    }

    companion object {
        const val MAX_NETWORKS = 12
        const val MAX_PER_NETWORK = 1500
        /** A result older than this is shown as untested. */
        const val FRESH_MS = 24 * 3_600_000L

        fun parse(text: String?): LinkedHashMap<String, LinkedHashMap<String, Entry>> {
            val out = LinkedHashMap<String, LinkedHashMap<String, Entry>>()
            val root = runCatching { JSONObject(text ?: return out) }.getOrNull() ?: return out
            root.keys().forEach { net ->
                val m = LinkedHashMap<String, Entry>()
                root.optJSONObject(net)?.let { o ->
                    o.keys().forEach { id ->
                        val e = o.optJSONObject(id) ?: return@forEach
                        val status = runCatching { Status.valueOf(e.optString("s")) }.getOrNull() ?: return@forEach
                        m[id] = Entry(status, if (e.has("ms")) e.optLong("ms") else null, e.optLong("at"), e.optString("d").takeIf { e.has("d") })
                    }
                }
                out[net] = m
            }
            return out
        }

        /** The entry for a test result; null for a result that measured nothing (VPN on, still testing). Pure. */
        fun entryOf(status: ServerTestStatus, now: Long): Entry? = when (status) {
            // A TCP handshake proves no traffic: it is no evidence for or against the server here.
            is ServerTestStatus.Available -> if (status.viaTcp) null else Entry(Status.WORKING, status.latencyMs, now)
            is ServerTestStatus.Slow -> if (status.viaTcp) null else Entry(Status.SLOW, status.latencyMs, now)
            // A test that could not run proves nothing about the server.
            is ServerTestStatus.Unavailable -> if (NodeHealth.notProven(status)) null
                else Entry(if (status.reason.startsWith(UNRESOLVED_PREFIX)) Status.UNRESOLVED else Status.DEAD, null, now, status.reason)
            is ServerTestStatus.InvalidConfig -> Entry(Status.DEAD, null, now, status.error)
            ServerTestStatus.Testing, ServerTestStatus.Idle -> null
        }

        /** The reason a test gives a server whose name resolved nowhere. */
        const val UNRESOLVED_PREFIX = "Server name does not resolve"

        fun fresh(entry: Entry?, now: Long): Entry? = entry?.takeIf { now - it.at in 0..FRESH_MS }

        /**
         * "Best here": working on this network first (fastest first), then slow, then untested (by their last latency),
         * then dead, then unresolved. Ties keep the list order. Pure.
         */
        fun bestHere(profiles: List<VlessProfile>, health: Map<String, Entry>, now: Long): List<VlessProfile> {
            fun rank(p: VlessProfile): Int = when (fresh(health[p.id], now)?.status) {
                Status.WORKING -> 0
                Status.SLOW -> 1
                null -> 2
                Status.DEAD -> 3
                Status.UNRESOLVED -> 4
            }
            fun latency(p: VlessProfile): Long = fresh(health[p.id], now)?.latencyMs ?: p.lastLatencyMs ?: Long.MAX_VALUE
            return profiles.withIndex().sortedWith(compareBy({ rank(it.value) }, { latency(it.value) }, { it.index })).map { it.value }
        }
    }
}

/**
 * Duplicate servers in the list: the same server and credentials with the same way of connecting, saved twice (often
 * from two subscriptions). One of each group is kept: a favourite, else the selected one, else the fastest measured,
 * else the first. Pure.
 */
object ServerDedupe {
    fun key(p: VlessProfile): String = listOf(
        p.profileType.name, p.protocolType.name, p.address.trim().lowercase().removePrefix("[").removeSuffix("]"), p.port.toString(),
        p.uuid.trim(), p.transport.trim().lowercase(), p.security.trim().lowercase(), p.sni.trim().lowercase(),
        p.host.trim().lowercase(), p.path.trim(), p.serviceName.trim(), p.flow.trim(), p.encryption.trim(), p.publicKey.trim(),
        p.shortId.trim(), p.fingerprint.trim().lowercase(), p.alpn.trim(), p.headerType.trim(), p.finalMask.trim(),
        p.echConfigList.trim(), p.extraSettings.trim(), p.allowInsecure.toString(), p.pinnedPeerCertSha256.trim(),
        if (p.rawConfig.isBlank()) "" else p.rawConfig.trim().hashCode().toString()
    ).joinToString("|")

    /** The ids to remove so each group keeps one. */
    fun duplicates(profiles: List<VlessProfile>, selectedId: String?): List<String> =
        profiles.groupBy { key(it) }.values.filter { it.size > 1 }.flatMap { group ->
            val keep = group.firstOrNull { it.isFavorite } ?: group.firstOrNull { it.id == selectedId }
                ?: group.filter { it.lastLatencyMs != null }.minByOrNull { it.lastLatencyMs!! } ?: group.first()
            group.filter { it.id != keep.id && it.id != selectedId && !it.isFavorite }.map { it.id }
        }
}
