package com.example.vpn.smart

/**
 * "Connected via": which variant of a connection carried the traffic that verified it, shown on Home's active path card
 * and in the diagnostic report. Smart Connect and the stealth search try a config as saved and then alternates (a
 * split TLS handshake, another browser fingerprint, junk packets before a WireGuard handshake, a chain hop, a revived
 * copy); this names the one that won, so a user (and a bug report) can tell "as saved" from "worked only fragmented".
 *
 * The winning variant key is the one #357's per-network memory keeps ([com.example.vpn.stealth.StealthPathFinder]
 * rememberKind / the route recipe's variantKey), so what is shown is what will be tried first here next time. Pure.
 */
object ConnectedVia {
    const val AS_SAVED = "As saved"

    data class Input(
        /** The stealth alternate's key ([com.example.vpn.stealth.StealthVariants]), null when the config ran as saved. */
        val variantKey: String? = null,
        /** The alternate's own label (StealthVariants.Variant.label), when it is known. */
        val variantLabel: String? = null,
        /** Engine chain hop titles, entry first (ChainRunner / EngineChain), empty when not a chain. */
        val chainHops: List<String> = emptyList(),
        /** A revived (derived) copy of the config carried the traffic (DerivedRecoveryCandidate). */
        val recovered: Boolean = false,
        /** The engine's own variant, for built-in engines (ConnectionRoute.label: "Aether WARP · MASQUE HTTP/2"). */
        val engineRoute: String? = null,
        /** The connection is a built-in engine program (Sidecars.isEngineProfile). */
        val engine: Boolean = false,
        /** The engine program's own name (EngineChain.titleOf: "Lantern / Radiance"), when one carried the traffic. */
        val engineTitle: String? = null
    )

    /** English labels for the variant keys, used when the alternate's own label is not at hand. */
    fun keyLabel(key: String): String = when {
        key == "fragment" -> "TLS handshake split into small pieces"
        key == "double-fragment" -> "TLS handshake split into 1-byte records and tiny packets"
        key == "fragment+fingerprint" -> "Split handshake with another TLS fingerprint"
        key.startsWith("fingerprint-") -> key.removePrefix("fingerprint-").replaceFirstChar { it.uppercase() } + " TLS fingerprint"
        key == "ech" -> "Encrypted ClientHello (hides the server name)"
        key == "split-first" -> "First packets split into random pieces"
        key == "split-first-three" -> "First three packets split into random pieces"
        key == "noise" -> "Junk packet before the handshake"
        key == "noise-burst" -> "Burst of junk packets before the handshake"
        key.startsWith("record-") -> "TLS records sliced around the server name (" + key.removePrefix("record-") + ")"
        else -> key
    }

    /** What kind of variant a key is, for the report ("fragment", "tls-profile", "junk-packets", "ech", "record-slice"). */
    fun kindOf(key: String?): String = when {
        key == null -> "as-saved"
        key == "fragment" || key == "double-fragment" || key.startsWith("split-first") -> "fragment"
        key == "fragment+fingerprint" -> "fragment+tls-profile"
        key.startsWith("fingerprint-") -> "tls-profile"
        key == "noise" || key == "noise-burst" -> "junk-packets"
        key == "ech" -> "ech"
        key.startsWith("record-") -> "record-slice"
        else -> "other"
    }

    /** The one-line label. */
    fun describe(i: Input): String {
        if (i.chainHops.size > 1) return "Chain: " + i.chainHops.joinToString(" › ")
        val variant = i.variantKey?.let { k -> i.variantLabel?.takeIf { it.isNotBlank() } ?: keyLabel(k) }
        if (variant != null) return if (i.recovered) "$variant (revived copy)" else variant
        if (i.recovered) return "Revived copy of the saved config"
        // A built-in engine reports its own variant in its route ("Serverless · Fragment A", "Aether WARP · WireGuard").
        // Build 197 Iran test: Smart Connect through Lantern said "Connected via: As saved". An engine whose route carries
        // no variant is named by the engine itself ("Lantern / Radiance", "Tor"); "As saved" is left for saved configs.
        if (i.engine) {
            val detail = i.engineRoute?.substringAfter(" · ", "")?.takeIf { it.isNotBlank() && !it.endsWith("not reported") }
            return detail ?: i.engineTitle?.takeIf { it.isNotBlank() }
                ?: i.engineRoute?.substringBefore(" · ")?.takeIf { it.isNotBlank() && !it.endsWith("not reported") }
                ?: AS_SAVED
        }
        return AS_SAVED
    }
}
