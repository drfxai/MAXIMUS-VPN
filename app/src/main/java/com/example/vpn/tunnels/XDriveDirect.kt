package com.example.vpn.tunnels

import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.engine.XDriveImport
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Build 229 (experimental): XDRIVE direct mode. The relay's maximus-xdrive-client carries the relay → exit leg through a
 * Google Drive folder; in direct mode the phone does the same itself: the bundled libXray's XDRIVE transport writes the
 * connection's data as files into the shared folder and the exit server polls it, so no packet of the tunnel crosses the
 * international border from the phone (only Google's own HTTPS API calls do).
 *
 * What ships: the config shape ([build], the same `streamSettings.network: "xdrive"` + `xdriveSettings` outbound the
 * relay uses, checked by [XDriveImport.problem]: VLESS + VLESS Encryption, no flow, Mux on), the `maximus-xdrive:` link
 * ([link] / [parseLink]), and the switch: while it is off XDRIVE configs stay manual picks as before; while it is on the
 * NIN ordering ([com.example.vpn.autopilot.NinCarrierOrder]) races them right after the user's own relay when the
 * international link is cut. Labelled experimental: the storage account is the user's to risk and it is slow to start.
 */
object XDriveDirect {
    const val LINK_PREFIX = "maximus-xdrive:"
    const val EXTRA_DIRECT = "xdriveDirect"
    const val DEFAULT_SERVICE = "google-drive"
    const val DEFAULT_MUX = 64

    data class Params(
        val name: String = "XDRIVE direct",
        val service: String = DEFAULT_SERVICE,
        val remoteFolder: String,
        /** Storage credentials in the order the XDRIVE transport expects (for Google Drive: client id, client secret, refresh token). */
        val secrets: List<String>,
        val uuid: String,
        /** VLESS Encryption (`mlkem768x25519plus...`); XDRIVE refuses `none`. */
        val encryption: String,
        val muxConcurrency: Int = DEFAULT_MUX
    )

    /** The full client config: one XDRIVE outbound first, then direct and block. */
    fun build(p: Params): JSONObject {
        require(p.remoteFolder.isNotBlank()) { "The remote folder is required" }
        require(p.secrets.isNotEmpty() && p.secrets.all { it.isNotBlank() }) { "The storage credentials are required" }
        require(Regex("^[0-9a-fA-F-]{32,36}$").matches(p.uuid.trim())) { "Invalid UUID" }
        require(p.muxConcurrency in 1..1024)
        val user = JSONObject().put("id", p.uuid.trim()).put("encryption", p.encryption.trim())
        val ob = JSONObject().put("tag", p.name.ifBlank { "XDRIVE direct" }).put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject().put("address", "drive.invalid").put("port", 443)
                .put("users", JSONArray().put(user)))))
            .put("streamSettings", JSONObject().put("network", XDriveImport.NETWORK).put("security", "none")
                .put("xdriveSettings", JSONObject().put("service", p.service).put("remoteFolder", p.remoteFolder.trim())
                    .put("secrets", JSONArray().apply { p.secrets.forEach { put(it.trim()) } })))
            .put("mux", JSONObject().put("enabled", true).put("concurrency", p.muxConcurrency))
        XDriveImport.problem(ob)?.let { throw IllegalArgumentException(it) }
        return JSONObject().put("outbounds", JSONArray().put(ob)
            .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
            .put(JSONObject().put("tag", "block").put("protocol", "blackhole")))
    }

    /** A shareable `maximus-xdrive:<base64url JSON>` link of [config] (it carries the storage credentials: share privately). */
    fun link(config: JSONObject): String =
        LINK_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(config.toString().toByteArray(Charsets.UTF_8))

    /** The config JSON of a `maximus-xdrive:` link, or of pasted XDRIVE JSON; null when it is neither. */
    fun parseLink(text: String): String? {
        val t = text.trim()
        if (t.startsWith(LINK_PREFIX)) {
            val raw = runCatching { Base64.getUrlDecoder().decode(t.removePrefix(LINK_PREFIX).trimEnd('=')) }.getOrNull() ?: return null
            return String(raw, Charsets.UTF_8).takeIf { XDriveImport.detect(it) }
        }
        return t.takeIf { it.startsWith("{") && XDriveImport.detect(it) }
    }

    /** Imports pasted text (link or JSON) as an XDRIVE direct profile; the reason on refusal. */
    fun import(text: String): Result<VlessProfile> {
        val json = parseLink(text) ?: return Result.failure(IllegalArgumentException("Not an XDRIVE config or maximus-xdrive: link"))
        return when (val r = XDriveImport.parse(json)) {
            is XDriveImport.Result.Ok -> Result.success(ProfileExtras.with(r.profile, EXTRA_DIRECT, true))
            is XDriveImport.Result.Refused -> Result.failure(IllegalArgumentException(r.reason))
            null -> Result.failure(IllegalArgumentException("Not an XDRIVE config"))
        }
    }

    fun isDirect(p: VlessProfile): Boolean = XDriveImport.isXDrive(p) && ProfileExtras.read(p).optBoolean(EXTRA_DIRECT)

    /** The experimental switch (Tunnels tab). Off by default; read without an app context it is off. */
    fun enabled(): Boolean = runCatching {
        com.example.RayApplication.instance.getSharedPreferences(TunnelPrefs.PREFS, android.content.Context.MODE_PRIVATE)
            .getBoolean(TunnelPrefs.K_XDRIVE_DIRECT, false)
    }.getOrDefault(false)
}
