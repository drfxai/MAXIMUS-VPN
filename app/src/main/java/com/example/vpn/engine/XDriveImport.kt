package com.example.vpn.engine

import com.example.data.model.EngineType
import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Xray JSON configs that use the XDRIVE transport (`streamSettings.network: "xdrive"` with `xdriveSettings`): the
 * client never dials the server, it writes the connection's data as files into a shared storage folder (Google Drive,
 * S3, a templated HTTP API or a local folder) that the server polls. Xray-core (>= 26.11.8, the bundled libXray is
 * newer) refuses such a config unless it is VLESS with VLESS Encryption (not `none`), no `flow`, and Mux enabled on
 * the client, so the same rules are checked here at import and a config that breaks them is refused with the reason.
 *
 * An accepted config is kept whole as one Xray JSON profile ([VlessProfile.rawConfig]): the structured fields cannot
 * carry `xdriveSettings`. It is marked [EXTRA] so Smart Connect never picks it on its own (it is slow to set up, a
 * long Google session is a pattern of its own, and the account behind the folder is the user's to risk), and the
 * server list shows a "Google-fronted" badge when the storage is Google Drive. Pure apart from org.json.
 */
object XDriveImport {
    const val EXTRA = "xdrive"
    const val EXTRA_SERVICE = "xdriveService"
    const val NETWORK = "xdrive"
    private val GOOGLE_SERVICES = setOf("google-drive", "google drive")

    sealed class Result {
        data class Ok(val profile: VlessProfile) : Result()
        data class Refused(val reason: String) : Result()
    }

    /** True when [json] (a full config or a single outbound) has an XDRIVE outbound. */
    fun detect(json: String): Boolean = runCatching { xdriveOutbounds(root(JSONObject(json.trim()))).isNotEmpty() }
        .getOrDefault(false)

    /** null when [json] is not an XDRIVE config; otherwise the profile to import or why it was refused. */
    fun parse(json: String, fileName: String? = null, subUrl: String? = null): Result? {
        val parsed = runCatching { JSONObject(json.trim()) }.getOrNull() ?: return null
        val root = root(parsed)
        val outbounds = xdriveOutbounds(root)
        if (outbounds.isEmpty()) return null
        val ob = outbounds.first()
        problem(ob)?.let { return Result.Refused(it) }
        val stream = ob.getJSONObject("streamSettings")
        val xd = stream.getJSONObject("xdriveSettings")
        val service = xd.optString("service").trim()
        val (address, port, user) = endpoint(ob.optJSONObject("settings") ?: JSONObject())
        // The first outbound is what unmatched traffic uses: put the XDRIVE outbound first so it carries everything.
        val all = root.optJSONArray("outbounds") ?: JSONArray()
        if (all.optJSONObject(0) !== ob) {
            val reordered = JSONArray().put(ob)
            for (i in 0 until all.length()) all.optJSONObject(i)?.takeIf { it !== ob }?.let { reordered.put(it) }
            root.put("outbounds", reordered)
        }
        var profile = VlessProfile(
            name = ob.optString("tag").takeIf { it.isNotBlank() && it != "proxy" } ?: "XDRIVE",
            address = address.ifBlank { "127.0.0.1" },
            port = port,
            uuid = user.optString("id"),
            encryption = user.optString("encryption"),
            transport = NETWORK,
            security = stream.optString("security", "none").ifBlank { "none" },
            profileType = ProfileType.XRAY_JSON,
            protocolType = ProtocolType.VLESS,
            engineType = EngineType.XRAY,
            rawConfig = root.toString(),
            sourceFile = fileName,
            sourceSubscription = subUrl,
            nodeCount = 1
        )
        profile = ProfileExtras.with(profile, EXTRA, true)
        profile = ProfileExtras.with(profile, EXTRA_SERVICE, service.lowercase(Locale.ROOT))
        // Placeholder addresses are common (the server is never dialed): tell configs apart by their whole JSON.
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(profile.rawConfig.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return Result.Ok(profile.copy(canonicalFingerprint = "xray-json:xdrive:$digest"))
    }

    /** Why Xray would refuse this XDRIVE outbound, or null when it meets the rules. */
    fun problem(ob: JSONObject): String? {
        if (!ob.optString("protocol").equals("vless", true)) return "XDRIVE runs only with VLESS"
        val stream = ob.optJSONObject("streamSettings") ?: return "XDRIVE outbound has no streamSettings"
        val xd = stream.optJSONObject("xdriveSettings") ?: return "XDRIVE outbound has no xdriveSettings"
        if (xd.optString("service").isBlank()) return "xdriveSettings has no service"
        if (xd.optString("remoteFolder").isBlank()) return "xdriveSettings has no remoteFolder"
        val (_, _, user) = endpoint(ob.optJSONObject("settings") ?: JSONObject())
        val enc = user.optString("encryption").trim()
        if (enc.isEmpty() || enc.equals("none", true)) return "XDRIVE needs VLESS Encryption (encryption is empty or none)"
        if (user.optString("flow").isNotBlank()) return "XDRIVE does not support VLESS flow"
        if (ob.optJSONObject("mux")?.optBoolean("enabled") != true) return "XDRIVE needs Mux enabled on the client"
        return null
    }

    /** True for a profile imported from an XDRIVE config (kept out of automatic choices). */
    fun isXDrive(p: VlessProfile): Boolean =
        p.transport.equals(NETWORK, true) || ProfileExtras.read(p).optBoolean(EXTRA)

    /** True when the XDRIVE storage is Google Drive (the server list shows the "Google-fronted" badge). */
    fun googleFronted(p: VlessProfile): Boolean =
        isXDrive(p) && ProfileExtras.read(p).optString(EXTRA_SERVICE).lowercase(Locale.ROOT) in GOOGLE_SERVICES

    /** A config root; a single outbound object is wrapped as `{"outbounds":[it]}`. */
    private fun root(json: JSONObject): JSONObject =
        if (json.has("outbounds")) json else if (json.has("protocol")) JSONObject().put("outbounds", JSONArray().put(json)) else json

    private fun xdriveOutbounds(root: JSONObject): List<JSONObject> {
        val arr = root.optJSONArray("outbounds") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter {
            it.optJSONObject("streamSettings")?.optString("network")?.equals(NETWORK, true) == true
        }
    }

    /** Address, port and the VLESS user, from `vnext[0]` or the flat settings newer cores use. */
    private fun endpoint(settings: JSONObject): Triple<String, Int, JSONObject> {
        val server = settings.optJSONArray("vnext")?.optJSONObject(0)
        val user = server?.optJSONArray("users")?.optJSONObject(0)
            ?: settings.optJSONArray("users")?.optJSONObject(0)
            ?: settings
        val src = server ?: settings
        return Triple(src.optString("address"), src.optInt("port", 443), user)
    }
}
