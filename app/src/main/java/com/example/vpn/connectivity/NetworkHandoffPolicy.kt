package com.example.vpn.connectivity

/**
 * Only a change of the selected physical network invalidates a connection, not another VPN's callback.
 *
 * 2026-12-07 Iran retest (V1.0.7 build 196): "Physical network changed; rebuilding the tunnel" fired 2–4 s after
 * Connect on 9 of 17 runs (Psiphon, Shir o Khorshid, Lantern chains, Aether over Lantern) while the emulator's network
 * never changed. Causes fixed here:
 *  - The pick among several physical networks (Wi-Fi + cellular) used `activeNetwork`, which becomes the VPN's own
 *    network once the tunnel is up (the app is inside it), so the tie-break moved to another physical network.
 *    [select] now keeps the network already selected while it is still there, and follows the system default only
 *    when that default is a physical network.
 *  - Capability-only callbacks (signal strength, VALIDATED flaps) reordered the candidates; they no longer can.
 *  - IPv6 temporary/privacy addresses rotate on the same network; the identity ([identity]) keeps only the IPv4
 *    addresses and the IPv6 /64 prefixes, so a rotation inside the same prefix is no change.
 *  - A change must still hold [CONFIRM_MS] later ([confirmed]) before the tunnel is rebuilt.
 */
class NetworkHandoffPolicy {
    private var observed = false
    private var selected: String? = null

    /** Commits [next] as the selected identity; true when it differs from the one committed before (not the first). */
    @Synchronized fun observe(next: String?): Boolean {
        val changed = observed && selected != next
        selected = next
        observed = true
        return changed
    }

    /** Whether [next] would be a change ([observe] would return true), without committing it. */
    @Synchronized fun differs(next: String?): Boolean = observed && selected != next

    /** The identity committed last (null before the first observation or with no physical network). */
    @Synchronized fun current(): String? = selected

    /** One physical (non-VPN) network with Internet, as the service sees it in a callback. */
    data class Candidate(
        /** Android's network handle (Network.toString(), the netId). */
        val id: String,
        val validated: Boolean,
        val wifi: Boolean,
        /** Its link addresses as "address/prefix". */
        val addresses: List<String>
    )

    companion object {
        /** How long a new network identity must hold before the tunnel is rebuilt. */
        const val CONFIRM_MS = 1_500L

        /**
         * The physical network the tunnel rides on. [defaultId]: the system default when it is a physical network
         * (null when the default is a VPN, as it is for this app inside its own tunnel). [previousId]: the network
         * selected before. Order: the physical default; else the previous network while it is still present; else
         * validated first, then Wi-Fi. Pure.
         */
        fun select(candidates: List<Candidate>, defaultId: String?, previousId: String?): Candidate? {
            if (candidates.isEmpty()) return null
            candidates.firstOrNull { it.id == defaultId }?.let { return it }
            candidates.firstOrNull { it.id == previousId }?.let { return it }
            return candidates.sortedWith(compareByDescending<Candidate> { it.validated }.thenByDescending { it.wifi }).first()
        }

        /**
         * What identifies [c] for a handoff: its network handle, its IPv4 addresses and the /64 prefixes of its global
         * IPv6 addresses (link-local and the host part of IPv6 addresses are left out: privacy addresses rotate on the
         * same network). Null for no network. Pure.
         */
        fun identity(c: Candidate?): String? {
            if (c == null) return null
            val parts = c.addresses.mapNotNull { a ->
                val addr = a.substringBefore('/').trim().removePrefix("[").removeSuffix("]")
                when {
                    addr.isBlank() -> null
                    ':' !in addr -> "v4:$addr"
                    addr.lowercase().startsWith("fe8") || addr.lowercase().startsWith("fe9") ||
                        addr.lowercase().startsWith("fea") || addr.lowercase().startsWith("feb") -> null
                    else -> "v6:" + v6Prefix64(addr)
                }
            }.distinct().sorted()
            return c.id + ":" + parts.joinToString(",")
        }

        /** The first four groups (the /64 prefix) of an IPv6 address, expanding "::". Pure. */
        fun v6Prefix64(address: String): String {
            val a = address.substringBefore('%').lowercase()
            val groups = if ("::" in a) {
                val head = a.substringBefore("::").split(':').filter { it.isNotEmpty() }
                val tail = a.substringAfter("::").split(':').filter { it.isNotEmpty() }
                head + List((8 - head.size - tail.size).coerceAtLeast(0)) { "0" } + tail
            } else a.split(':')
            return groups.take(4).joinToString(":") { it.trimStart('0').ifEmpty { "0" } }
        }

        /**
         * Whether a confirmed change from [committed] to [next] needs no rebuild: the pick moved to another physical
         * network while the committed one is still up with the same identity ([present]: the identities of every
         * physical network now). The engines' sockets on it keep working, so the caller commits [next] without a
         * rebuild; a later loss of the network now committed, or a change of its addresses, still rebuilds.
         * PR #381 Iran re-verification (emulator with Wi-Fi + cellular): the system default moved between the two
         * while Wi-Fi re-validated, and "Physical network changed (net 101 → net 100)" rebuilt Aether over Lantern
         * 7 s after Connect though neither network went away. Pure.
         */
        fun committedStillUp(committed: String?, next: String?, present: Collection<String>): Boolean =
            committed != null && next != null && committed.substringBefore(':') != next.substringBefore(':') &&
                committed in present

        /**
         * A rebuild is due only when the identity seen at the callback ([first]) is still the one seen [CONFIRM_MS]
         * later ([second]) and it differs from the identity committed before ([committed]). Pure.
         */
        fun confirmed(committed: String?, first: String?, second: String?): Boolean = first == second && second != committed

        /** For the log: what changed between [from] and [to]. Pure. */
        fun describe(from: String?, to: String?): String = when {
            from == null && to == null -> "no physical network"
            from == null -> "a physical network appeared (net ${to!!.substringBefore(':')})"
            to == null -> "the physical network was lost (net ${from.substringBefore(':')})"
            from.substringBefore(':') != to.substringBefore(':') ->
                "another physical network (net ${from.substringBefore(':')} → net ${to.substringBefore(':')})"
            else -> "same network (net ${to.substringBefore(':')}), its addresses changed"
        }
    }
}
