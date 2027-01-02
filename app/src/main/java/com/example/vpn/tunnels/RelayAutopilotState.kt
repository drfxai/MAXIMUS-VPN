package com.example.vpn.tunnels

import org.json.JSONObject

/**
 * What maximus-autopilot (scripts/tunnel-autopilot) reports on the owner's Iran relay in
 * `/run/maximus-autopilot/state.json`, read over the owner's pinned SSH session ([RelayAutopilotScripts.read]).
 * Only the fields the Tunnels tab shows are kept; unknown or missing fields read as empty. Pure apart from org.json.
 */
data class RelayAutopilot(
    val current: String?,
    val since: Long,
    val pin: String?,
    val warm: List<String>,
    val switchesLastHour: Int,
    val tierName: String?,
    val lastResort: Boolean,
    val paths: List<RelayPath>,
    /** Seconds since the epoch at which the autopilot wrote the state. */
    val ts: Long,
    /** Tags the owner parked from the app (`/run/maximus-autopilot/park`). */
    val ownerParked: Set<String> = emptySet()
) {
    /** The state is older than [maxAgeS] at [nowS]: the autopilot may have stopped. */
    fun stale(nowS: Long, maxAgeS: Long = STALE_AFTER_S): Boolean = ts <= 0 || nowS - ts > maxAgeS

    fun path(tag: String): RelayPath? = paths.firstOrNull { it.tag == tag }

    /** Units the paths run on: the only units the app may restart on the relay. */
    val units: Set<String> get() = paths.mapNotNull { it.unit }.toSet()

    companion object {
        const val STALE_AFTER_S = 120L

        fun parse(text: String?): RelayAutopilot? {
            if (text.isNullOrBlank()) return null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
            val paths = o.optJSONObject("paths") ?: return null
            val tier = o.optJSONObject("tier")
            val list = paths.keys().asSequence().sorted().mapNotNull { tag ->
                paths.optJSONObject(tag)?.let { RelayPath.parse(tag, it) }
            }.toList()
            val warm = o.optJSONArray("warm")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) } }
                .orEmpty()
            return RelayAutopilot(
                current = o.optString("current").takeIf { it.isNotBlank() && it != "null" },
                since = o.optLong("since"),
                pin = o.optString("pin").takeIf { it.isNotBlank() && it != "null" },
                warm = warm,
                switchesLastHour = o.optInt("switches_last_hour"),
                tierName = tier?.optString("name")?.takeIf { it.isNotBlank() && it != "null" },
                lastResort = tier?.optBoolean("last_resort") ?: false,
                paths = list,
                ts = o.optLong("ts")
            )
        }

        /** The owner's park file: one tag per line; anything that is not a path tag is dropped. */
        fun parseParked(text: String?): Set<String> =
            text.orEmpty().lineSequence().map { it.trim() }.filter { RelayAutopilotScripts.validTag(it) }.toSet()
    }
}

data class RelayPath(
    val tag: String,
    val family: String,
    val cls: String,
    val score: Long,
    val ewmaBps: Long,
    val ttfbS: Double,
    val reliability: Double,
    /** null: not probed yet. */
    val live: Boolean?,
    val liveFails: Int,
    val quarantinedS: Long,
    val quarantineStep: Int,
    val familyHold: Boolean,
    /** "parked" / "standby" by the tier policy, "owner" when the owner parked it, null when free. */
    val tierHold: String?,
    val unit: String?,
    val crashState: String?,
    val crashError: String?,
    val lastBulk: Long,
    val verdict: String,
    val reason: String
) {
    val carrier: CarrierType get() = CarrierType.ofRelay(tag, family)
    val crashLooping: Boolean get() = crashState != null

    companion object {
        fun parse(tag: String, o: JSONObject): RelayPath {
            val crash = o.optJSONObject("crash")
            fun str(key: String) = o.optString(key).takeIf { it.isNotBlank() && it != "null" }
            return RelayPath(
                tag = tag,
                family = str("family") ?: tag,
                cls = str("class").orEmpty(),
                score = o.optLong("score"),
                ewmaBps = o.optLong("ewma_bps"),
                ttfbS = o.optDouble("ttfb", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                reliability = o.optDouble("reliability", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                live = if (o.has("live") && !o.isNull("live")) o.optBoolean("live") else null,
                liveFails = o.optInt("live_fails"),
                quarantinedS = o.optLong("quarantined_s"),
                quarantineStep = o.optInt("quarantine_step"),
                familyHold = o.optBoolean("family_hold"),
                tierHold = str("tier_hold"),
                unit = str("unit"),
                crashState = crash?.optString("state")?.takeIf { it.isNotBlank() } ?: if (crash != null) "crash-looping" else null,
                crashError = crash?.optString("last_error")?.takeIf { it.isNotBlank() && it != "null" },
                lastBulk = o.optLong("last_bulk"),
                verdict = str("last_bulk_verdict").orEmpty(),
                reason = str("last_bulk_reason").orEmpty()
            )
        }
    }
}
