package com.example.vpn.agent

import org.json.JSONObject

/**
 * One row of the on-device agent's experience journal ([AgentJournal]). Append-only: once written, an event is never
 * changed and never deleted (old rows may move, byte for byte, into a compressed archive segment; see [JournalArchiver]).
 *
 * Holds no address, UUID, password or SSID: a config is referenced by its one-way fingerprint
 * ([com.example.data.model.VlessProfile.effectiveFingerprint]), a network by its key ([com.example.vpn.smart.NetworkIdentity]:
 * `cell:<MCCMNC>` or a salted Wi-Fi hash). Pure.
 *
 * @property uid globally unique id (device-random), so an imported backup merges without duplicates.
 * @property seq the local store's row number (0 before it is stored).
 * @property arm the [AgentArm.key] the event is about (a path kind plus the settings it ran with), when there is one.
 * @property ok the outcome: true success, false failure, null not an outcome (a probe, a fingerprint, a note).
 * @property detail free-form JSON (measurements, reasons, parameters); never secrets.
 */
data class AgentEvent(
    val uid: String,
    val at: Long,
    val type: Type,
    val network: String = "",
    val arm: String? = null,
    val config: String? = null,
    val ok: Boolean? = null,
    val kbps: Long? = null,
    val latencyMs: Long? = null,
    val reason: String? = null,
    val detail: String? = null,
    val seq: Long = 0L
) {
    enum class Type(val code: String) {
        /** A connect attempt through one config began (race racer, failover candidate, manual connect). */
        CONNECT_ATTEMPT("attempt"),
        /** A connect attempt ended: verified traffic or not, with time to traffic. */
        CONNECT_RESULT("result"),
        /** A path that carried traffic died mid-session (watchdog failover). */
        DEATH("death"),
        /** A throughput sample through the running path (the 50 KB/s floor is judged on it). */
        THROUGHPUT("throughput"),
        /** The transfer check's upload through a path. */
        UPLOAD("upload"),
        /** The connect-time network check (UDP, Cloudflare, SNI filter, DoH per resolver, RTTs, MTU). */
        PROBE("probe"),
        /** A network fingerprint was seen (transport, carrier code / Wi-Fi hash, time-of-day bucket). */
        FINGERPRINT("fingerprint"),
        /** A make-before-break hot swap or failover switch, with its result. */
        SWITCH("switch"),
        /** A clean IP / Cloudflare front / DoH / fragment / SNI setting that was tried or kept. */
        SETTING("setting"),
        /** The self-healer found a broken state and took (or advised) an action. */
        HEAL("heal"),
        /** The tuner moved a parameter inside its safe bounds. */
        TUNE("tune"),
        /** The policy changed version (upgrade or rollback). */
        POLICY("policy"),
        /** A subscription refresh ran. */
        SUBSCRIPTION("subscription"),
        /** The agent used one of the app's capabilities as an action ([AgentCapability]). */
        ACTION("action"),
        /** Anything else worth remembering (import, archive segment written, journal error). */
        NOTE("note");

        companion object {
            fun byCode(code: String?): Type = values().firstOrNull { it.code == code } ?: NOTE
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("u", uid); put("t", at); put("y", type.code)
        if (network.isNotEmpty()) put("n", network)
        arm?.let { put("a", it) }
        config?.let { put("c", it) }
        ok?.let { put("o", it) }
        kbps?.let { put("k", it) }
        latencyMs?.let { put("l", it) }
        reason?.let { put("r", it) }
        detail?.let { put("d", it) }
        if (seq > 0) put("s", seq)
    }

    companion object {
        fun fromJson(o: JSONObject): AgentEvent = AgentEvent(
            uid = o.getString("u"), at = o.getLong("t"), type = Type.byCode(o.optString("y")),
            network = o.optString("n", ""),
            arm = o.optString("a").ifEmpty { null },
            config = o.optString("c").ifEmpty { null },
            ok = if (o.has("o")) o.getBoolean("o") else null,
            kbps = if (o.has("k")) o.getLong("k") else null,
            latencyMs = if (o.has("l")) o.getLong("l") else null,
            reason = o.optString("r").ifEmpty { null },
            detail = o.optString("d").ifEmpty { null },
            seq = o.optLong("s", 0L)
        )

        /** A random 128-bit id (hex). */
        fun newUid(random: java.util.Random = java.security.SecureRandom()): String {
            val b = ByteArray(16).also(random::nextBytes)
            return b.joinToString("") { "%02x".format(it) }
        }
    }
}
