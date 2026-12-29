package com.example.vpn.autopilot

import com.example.data.model.VlessProfile

/**
 * The diversity constraint of the Autopilot scorer (P0 item 7): two consecutive paths must not share host, SNI,
 * protocol and carrier all at once. Build 221: all 14 configs ended on the same few destinations and died together, so
 * switching protocol on the same destination did not help. Pure.
 *
 * A path's [Signature] is its server host, its TLS name (SNI, else Host header, else host), its protocol and its
 * carrier (transport: tcp / ws / grpc / xhttp ...). Nothing in it is logged: [Signature.redacted] is a short hash.
 */
object DiversityGuard {
    data class Signature(val host: String, val sni: String, val protocol: String, val carrier: String) {
        /** A short one-way token for logs and cooldown keys (no host name, no address). */
        val redacted: String get() = Integer.toHexString((host + "|" + sni + "|" + protocol + "|" + carrier).hashCode())
    }

    fun signatureOf(p: VlessProfile): Signature {
        val host = p.address.trim().removePrefix("[").removeSuffix("]").lowercase()
        val sni = p.sni.ifBlank { p.host }.ifBlank { host }.trim().lowercase()
        return Signature(host, sni, p.protocolType.name, p.transport.trim().lowercase().ifBlank { "tcp" })
    }

    /** True when [a] and [b] would count as "the same path" for the constraint (every part equal). */
    fun same(a: Signature, b: Signature): Boolean = a == b

    /** How many of the four parts [a] and [b] share (0..4); fewer is more diverse. */
    fun overlap(a: Signature, b: Signature): Int =
        listOf(a.host == b.host, a.sni == b.sni, a.protocol == b.protocol, a.carrier == b.carrier).count { it }

    /**
     * [candidates] (best first) reordered for the next switch away from [current] (and [previous], the one before it):
     * candidates with the same full signature as [current] are dropped while any other exists; the rest keep their
     * order, but a candidate sharing host or SNI with [current] goes behind the ones that share neither (the filter
     * pairs IP and SNI, so the same destination is likely to die the same way). Never empties a non-empty list made
     * only of identical paths: then they are kept (the caller still cools burned routes down).
     */
    fun <T> order(candidates: List<T>, current: Signature?, previous: Signature? = null, signature: (T) -> Signature): List<T> {
        if (current == null || candidates.isEmpty()) return candidates
        val distinct = candidates.filter { !same(signature(it), current) && (previous == null || !same(signature(it), previous)) }
        val pool = distinct.ifEmpty { candidates.filter { !same(signature(it), current) } }.ifEmpty { candidates }
        val (fresh, sharedDestination) = pool.partition {
            val s = signature(it)
            s.host != current.host && s.sni != current.sni
        }
        return fresh + sharedDestination
    }

    /** True when the sequence of [paths] never has two consecutive identical signatures. */
    fun <T> diverse(paths: List<T>, signature: (T) -> Signature): Boolean =
        paths.zipWithNext().none { (a, b) -> same(signature(a), signature(b)) }
}
