package com.example.xray

import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import org.json.JSONArray
import org.json.JSONObject

/**
 * XHTTP split up/down: Xray's `downloadSettings`, a second stream (address, port, security, its own
 * xhttpSettings) that carries the download half of an XHTTP connection while the upload half goes to the
 * profile's own address. A common set-up (Hiddify, 3X-UI): upload through a CDN, download straight from the
 * server over REALITY.
 *
 * Where it lives: inside the XHTTP `extra` object ([ProfileExtras.XHTTP_EXTRA]), exactly as share links carry
 * it (`extra={"downloadSettings":{…}}`), so an imported link round-trips unchanged on export. Xray reads
 * `downloadSettings` from `extra` the same as from xhttpSettings itself.
 *
 * Engines: stock Xray only (sing-box has no XHTTP). The generated config gets the VPN socket mark on the
 * download stream too ([prepareForXray]); without it the download dialer's sockets would loop into the tunnel.
 */
object XhttpSplit {
    const val KEY = "downloadSettings"
    val SECURITIES = listOf("none", "tls", "reality")

    /** The fields the node editor edits; every other key of an imported `downloadSettings` is kept as it was. */
    data class Download(
        val address: String,
        val port: Int = 443,
        val security: String = "none",
        val sni: String = "",
        val fingerprint: String = "",
        val publicKey: String = "",
        val shortId: String = "",
        val spiderX: String = "",
        val alpn: String = "",
        val path: String = "",
        val host: String = "",
        val mode: String = ""
    )

    /** The `downloadSettings` of an XHTTP `extra` object, or null when it has none (or no address). */
    fun of(extra: JSONObject?): Download? {
        val d = extra?.optJSONObject(KEY) ?: return null
        val address = d.optString("address").trim()
        if (address.isEmpty()) return null
        val security = d.optString("security", "none").trim().lowercase().ifBlank { "none" }
        val tls = d.optJSONObject("tlsSettings")
        val reality = d.optJSONObject("realitySettings")
        val sec = if (security == "reality") reality else if (security == "tls") tls else null
        val xs = d.optJSONObject("xhttpSettings") ?: d.optJSONObject("splithttpSettings")
        val alpn = tls?.optJSONArray("alpn")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { s -> s.isNotEmpty() } }.joinToString(",")
        }.orEmpty()
        return Download(
            address = address,
            port = d.optInt("port", 443),
            security = security,
            sni = sec?.optString("serverName").orEmpty(),
            fingerprint = sec?.optString("fingerprint").orEmpty(),
            publicKey = if (security == "reality") reality?.optString("publicKey").orEmpty() else "",
            shortId = if (security == "reality") reality?.optString("shortId").orEmpty() else "",
            spiderX = if (security == "reality") reality?.optString("spiderX").orEmpty() else "",
            alpn = if (security == "tls") alpn else "",
            path = xs?.optString("path").orEmpty(),
            host = xs?.optString("host").orEmpty(),
            mode = xs?.optString("mode").orEmpty()
        )
    }

    /** The split download of [profile], or null. */
    fun of(profile: VlessProfile): Download? = of(ProfileExtras.read(profile).optJSONObject(ProfileExtras.XHTTP_EXTRA))

    private fun putOrRemove(obj: JSONObject, key: String, value: String) {
        if (value.isBlank()) obj.remove(key) else obj.put(key, value.trim())
    }

    /** [d] as a `downloadSettings` object, written over [base] (an imported one) so keys the editor does not show stay. */
    fun toJson(d: Download, base: JSONObject? = null): JSONObject {
        val out = if (base != null) JSONObject(base.toString()) else JSONObject()
        val security = d.security.trim().lowercase().takeIf { it in SECURITIES } ?: "none"
        out.put("address", d.address.trim())
        out.put("port", d.port)
        out.put("network", out.optString("network").ifBlank { "xhttp" })
        out.put("security", security)
        when (security) {
            "tls" -> {
                out.remove("realitySettings")
                val t = out.optJSONObject("tlsSettings")?.let { JSONObject(it.toString()) } ?: JSONObject()
                putOrRemove(t, "serverName", d.sni)
                putOrRemove(t, "fingerprint", d.fingerprint)
                val alpn = d.alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (alpn.isEmpty()) t.remove("alpn") else t.put("alpn", JSONArray(alpn))
                out.put("tlsSettings", t)
            }
            "reality" -> {
                out.remove("tlsSettings")
                val r = out.optJSONObject("realitySettings")?.let { JSONObject(it.toString()) } ?: JSONObject()
                putOrRemove(r, "serverName", d.sni)
                putOrRemove(r, "fingerprint", d.fingerprint)
                putOrRemove(r, "publicKey", d.publicKey)
                putOrRemove(r, "shortId", d.shortId)
                putOrRemove(r, "spiderX", d.spiderX)
                out.put("realitySettings", r)
            }
            else -> {
                out.remove("tlsSettings")
                out.remove("realitySettings")
            }
        }
        val xs = (out.optJSONObject("xhttpSettings") ?: out.optJSONObject("splithttpSettings"))
            ?.let { JSONObject(it.toString()) } ?: JSONObject()
        out.remove("splithttpSettings")
        putOrRemove(xs, "path", d.path)
        putOrRemove(xs, "host", d.host)
        putOrRemove(xs, "mode", d.mode.takeUnless { it == "auto" }.orEmpty())
        if (xs.length() == 0) out.remove("xhttpSettings") else out.put("xhttpSettings", xs)
        return out
    }

    /** [profile] with its split download set to [d], or removed when [d] is null or has no address. */
    fun withDownload(profile: VlessProfile, d: Download?): VlessProfile {
        val extra = ProfileExtras.read(profile).optJSONObject(ProfileExtras.XHTTP_EXTRA)
            ?.let { JSONObject(it.toString()) } ?: JSONObject()
        if (d == null || d.address.isBlank()) extra.remove(KEY) else extra.put(KEY, toJson(d, extra.optJSONObject(KEY)))
        return ProfileExtras.with(profile, ProfileExtras.XHTTP_EXTRA, if (extra.length() == 0) null else extra)
    }

    /**
     * The XHTTP `extra` for the generated Xray config: a `downloadSettings` gets the VPN socket [mark] (kept with any
     * other sockopt it has), `network` xhttp when missing, and a REALITY download stream the same post-quantum
     * fingerprint swap as the main one ([RealityFingerprint]). [extra] is not changed.
     */
    fun prepareForXray(extra: JSONObject, mark: Int, profileName: String = ""): JSONObject {
        if (extra.optJSONObject(KEY) == null) return extra
        val out = JSONObject(extra.toString())
        val ds = out.getJSONObject(KEY)
        if (ds.optString("network").isBlank()) ds.put("network", "xhttp")
        if (ds.optString("security").isBlank()) ds.put("security", "none")
        val sock = ds.optJSONObject("sockopt") ?: JSONObject()
        sock.put("mark", mark)
        ds.put("sockopt", sock)
        if (ds.optString("security").equals("reality", ignoreCase = true)) {
            ds.optJSONObject("realitySettings")?.let { r ->
                val fp = RealityFingerprint.forRealityLogged(r.optString("fingerprint", ""), "$profileName (download)")
                if (fp.isBlank()) r.remove("fingerprint") else r.put("fingerprint", fp)
            }
        }
        return out
    }

    /** The download stream's address when it is a host name (not an IP literal), else null. */
    fun downloadHostName(profile: VlessProfile): String? {
        val raw = of(profile)?.address?.trim()?.removePrefix("[")?.removeSuffix("]") ?: return null
        return raw.takeUnless { isIpLiteral(it) }
    }

    internal fun isIpLiteral(a: String): Boolean =
        a.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) || (a.contains(':') && a.matches(Regex("[0-9a-fA-F:.]+")))

    /**
     * [profile] with its download stream dialling [ip] (resolved privately, outside the tunnel) instead of its host
     * name. The name is kept for TLS/REALITY `serverName` and the XHTTP Host header when those were empty.
     */
    fun pinDownload(profile: VlessProfile, ip: String): VlessProfile {
        val extra = ProfileExtras.read(profile).optJSONObject(ProfileExtras.XHTTP_EXTRA)
            ?.let { JSONObject(it.toString()) } ?: return profile
        val ds = extra.optJSONObject(KEY) ?: return profile
        val hostName = ds.optString("address").trim().removePrefix("[").removeSuffix("]")
        if (hostName.isEmpty() || isIpLiteral(hostName)) return profile
        ds.put("address", ip)
        when (ds.optString("security").lowercase()) {
            "tls" -> {
                val t = ds.optJSONObject("tlsSettings") ?: JSONObject().also { ds.put("tlsSettings", it) }
                if (t.optString("serverName").isBlank()) t.put("serverName", hostName)
            }
            "reality" -> {
                val r = ds.optJSONObject("realitySettings") ?: JSONObject().also { ds.put("realitySettings", it) }
                if (r.optString("serverName").isBlank()) r.put("serverName", hostName)
            }
        }
        val xs = ds.optJSONObject("xhttpSettings") ?: JSONObject().also { ds.put("xhttpSettings", it) }
        if (xs.optString("host").isBlank()) xs.put("host", hostName)
        return ProfileExtras.with(profile, ProfileExtras.XHTTP_EXTRA, extra)
            .copy(canonicalFingerprint = profile.effectiveFingerprint)
    }

    /**
     * The XHTTP `extra` of an imported Xray JSON `xhttpSettings` block: its own `extra` object plus the keys Xray
     * also accepts directly in xhttpSettings (downloadSettings, xmux, xPaddingBytes, …); path, host and mode have
     * columns of their own. Null when nothing is left.
     */
    fun extraFromSettings(xs: JSONObject): JSONObject? {
        val out = xs.optJSONObject("extra")?.let { JSONObject(it.toString()) } ?: JSONObject()
        val own = setOf("path", "host", "mode", "extra")
        xs.keys().forEach { k -> if (k !in own && !out.has(k)) out.put(k, xs.get(k)) }
        return out.takeIf { it.length() > 0 }
    }
}
