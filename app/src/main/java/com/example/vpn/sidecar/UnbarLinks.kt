package com.example.vpn.sidecar

import com.example.data.model.VlessProfile
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Base64

/**
 * Unbar's config interchange for Soar DNS-tunnel servers, read into this app's [SoarSidecar] profiles.
 *
 * Unbar (github.com/viahamed/unbar, GPL-3.0, by Break The Barriers) runs Soar (getlantern/soar, Apache-2.0); its
 * servers (unbar-server, Soar v0.2.7 + the "unbar-pad5" answer padding) speak the unchanged Soar wire protocol, so the
 * Soar client this app already bundles connects to them. Only the public interchange format is read here (no Unbar
 * code is copied): a config is
 * `{"v":1,"name":"...","zone":"t.example.com","pubkey":"<Ed25519 public key, Base64>","resolverMode":"DISCOVERY",
 *   "resolvers":[],"country":"IR"}`, and it travels as
 *  - `unbar://<base64url JSON>` (current links),
 *  - `unbar://import?data=<base64url JSON>` (older links),
 *  - `unbar://<zone>?pubkey=...&name=...&resolvers=a,b` (parameter links),
 *  - the JSON object itself, or a subscription file that is a JSON array of such objects.
 *
 * The app's own `soar://` links (WhiteDNS profile v1: base64 of
 * `{"schema":"whitedns.profile","version":1,"profile":{"name","engine":"soar","server":{"domain","public_key"},"resolvers":[...]}}`)
 * are read here too ([parse] hands them to [WhiteDnsProfileLinks]), and such a profile object is accepted in JSON
 * text and subscription arrays beside Unbar's own objects.
 *
 * An empty resolver list means "discover": Unbar scans its built-in Iranian list. This app gives such a profile
 * [SoarSidecar.DEFAULT_RESOLVERS] (Iranian resolvers that reach tunnel zones from inside Iran, then public ones); the
 * DNS-tunnel ladder then replaces them with what it verified on the current network. Soar itself probes the answer
 * size per resolver path (512 bytes up to 1232) and moves to TCP/53 where UDP fails ("auto"), which is the auto-MTU.
 */
object UnbarLinks {
    const val SCHEME = "unbar"
    const val SOAR_SCHEME = "soar"
    const val WHITEDNS_SCHEMA = "whitedns.profile"
    private const val MAX_TEXT = 64 * 1024

    data class Config(val name: String, val zone: String, val pubkey: String, val resolvers: List<String>, val country: String = "IR")

    /** True when [o] looks like an Unbar config object (zone + pubkey). */
    fun isConfigObject(o: JSONObject?): Boolean = o != null && (isWhiteDnsSoar(o) ||
        o.optString("zone").isNotBlank() && o.optString("pubkey").isNotBlank())

    /** True for a WhiteDNS v1 Soar profile object (the JSON inside the app's `soar://` links). */
    fun isWhiteDnsSoar(o: JSONObject): Boolean {
        if (o.optString("schema") != WHITEDNS_SCHEMA || o.optInt("version", 0) != 1) return false
        val p = o.optJSONObject("profile") ?: return false
        val s = p.optJSONObject("server") ?: return false
        return (!p.has("engine") || p.optString("engine") == "soar") &&
            s.optString("domain").isNotBlank() && s.optString("public_key").isNotBlank()
    }

    /** True when [text] is a JSON object or array of Unbar configs. */
    fun isConfigJson(text: String): Boolean {
        val t = text.trim()
        return runCatching {
            when {
                t.startsWith("{") -> isConfigObject(JSONObject(t))
                t.startsWith("[") -> JSONArray(t).let { a -> a.length() in 1..500 && (0 until a.length()).all { isConfigObject(a.optJSONObject(it)) } }
                else -> false
            }
        }.getOrDefault(false)
    }

    fun fromJson(o: JSONObject): Config {
        if (o.has("schema")) {
            require(isWhiteDnsSoar(o)) { "Unsupported DNS profile schema" }
            val p = o.getJSONObject("profile")
            val s = p.getJSONObject("server")
            val rs = p.optJSONArray("resolvers")
            val resolvers = if (rs == null) emptyList() else (0 until rs.length()).map { rs.optString(it).trim() }.filter { it.isNotEmpty() }
            return Config(p.optString("name").trim().take(120), s.getString("domain").trim(), s.getString("public_key").trim(), resolvers)
        }
        require(!o.has("v") || o.optInt("v", 1) == 1) { "Unsupported Unbar config version" }
        val rs = o.optJSONArray("resolvers")
        val resolvers = if (rs == null) emptyList() else (0 until rs.length()).map { rs.optString(it).trim() }.filter { it.isNotEmpty() }
        return Config(o.optString("name").trim().take(120), o.getString("zone").trim(), o.getString("pubkey").trim(),
            resolvers, o.optString("country", "IR"))
    }

    /** The config a link or JSON text carries; throws [IllegalArgumentException] with a user-facing message. */
    fun decode(input: String): Config {
        val t = input.trim()
        require(t.isNotEmpty() && t.length <= MAX_TEXT) { "Empty or oversized Unbar config" }
        if (t.startsWith("{")) return fromJson(JSONObject(t))
        if (t.startsWith("$SOAR_SCHEME://", ignoreCase = true)) {
            val payload = t.substringAfter("://").filterNot { it.isWhitespace() }
            return fromJson(JSONObject(b64(payload)))
        }
        require(t.startsWith("$SCHEME://", ignoreCase = true)) { "Not an unbar:// or soar:// link" }
        val rest = t.substring(SCHEME.length + 3)
        val query = rest.substringAfter('?', "")
        val params = query.split('&').filter { it.isNotEmpty() }
            .associate { decodeUrl(it.substringBefore('=')).lowercase() to decodeUrl(it.substringAfter('=', "")) }
        params["data"]?.takeIf { it.isNotBlank() }?.let { return fromJson(JSONObject(b64(it))) }
        val head = rest.substringBefore('?').substringBefore('#').trim().removeSuffix("/")
        runCatching { b64(head) }.getOrNull()?.takeIf { it.trim().startsWith("{") }?.let { return fromJson(JSONObject(it)) }
        // Parameter links: unbar://<zone>?pubkey=...
        val zone = params["zone"] ?: head.takeIf { it.isNotEmpty() && it != "import" }
            ?: throw IllegalArgumentException("Missing zone in the Unbar link")
        val key = params["pubkey"] ?: params["key"] ?: throw IllegalArgumentException("Missing public key in the Unbar link")
        val resolvers = params["resolvers"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return Config(params["name"].orEmpty().ifBlank { zone }, zone, key, resolvers, params["country"] ?: "IR")
    }

    /** A Soar profile for [c]; throws with a user-facing message. */
    fun toProfile(c: Config): VlessProfile {
        val key = normalizeKey(c.pubkey)
        val resolvers = c.resolvers.map { it.removeSuffix(":53") }.filter { r ->
            runCatching { CottenDnsSidecar.resolver(r) }.isSuccess
        }.distinct().take(64).ifEmpty { SoarSidecar.DEFAULT_RESOLVERS }
        val zone = CottenDnsSidecar.domain(c.zone)
        return SoarSidecar.profile(zone, key, resolvers, JSONObject(), c.name.ifBlank { "Soar $zone" })
    }

    /** A Soar profile from an `unbar://` link, the app's own `soar://` link, or a config JSON object. */
    fun parse(input: String): VlessProfile {
        val t = input.trim()
        if (t.startsWith("$SOAR_SCHEME://", ignoreCase = true)) {
            // The app's own WhiteDNS soar:// link keeps its own reader (Soar tuning, resolver limits); one without a
            // resolver list gets the defaults like an Unbar link.
            val compact = t.filterNot { it.isWhitespace() }
            return runCatching { WhiteDnsProfileLinks.parse(compact) }.getOrElse { first ->
                val c = runCatching { decode(compact) }.getOrElse { throw first }
                if (c.resolvers.isNotEmpty()) throw first
                toProfile(c)
            }
        }
        return toProfile(decode(t))
    }

    /** Every profile in an Unbar subscription (a JSON array of configs, or one config object). */
    fun parseSubscription(text: String): List<VlessProfile> {
        val t = text.trim()
        if (t.startsWith("{")) return listOf(toProfile(fromJson(JSONObject(t))))
        val a = JSONArray(t)
        require(a.length() in 1..500) { "An Unbar subscription holds 1 to 500 servers" }
        return (0 until a.length()).map { toProfile(fromJson(a.getJSONObject(it))) }
    }

    /** A Soar profile typed in by hand: name, tunnel domain (zone) and the server's Ed25519 public key (Base64). */
    fun manual(name: String, zone: String, pubkey: String): VlessProfile =
        toProfile(Config(name.trim(), zone.trim(), pubkey.trim(), emptyList()))

    /** The `unbar://` link for a Soar profile (the resolvers it carries travel with it). */
    fun toLink(profile: VlessProfile): String {
        val o = SoarSidecar.config(profile)
        val rs = o.getJSONArray("resolvers")
        val json = JSONObject().put("v", 1).put("name", profile.name).put("zone", o.getString("domain"))
            .put("pubkey", profile.uuid).put("resolverMode", "DISCOVERY")
            .put("resolvers", JSONArray((0 until rs.length()).map { rs.getString(it) })).put("country", "IR")
        return "$SCHEME://" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toString().toByteArray(Charsets.UTF_8))
    }

    /** Standard Base64 of a 32-byte key, whichever Base64 alphabet or padding it came in. */
    fun normalizeKey(key: String): String {
        val k = key.trim()
        val bytes = runCatching { Base64.getDecoder().decode(k) }.getOrNull()
            ?: runCatching { Base64.getUrlDecoder().decode(k.trimEnd('=')) }.getOrNull()
            ?: throw IllegalArgumentException("The Soar public key is not Base64")
        require(bytes.size == 32) { "The Soar public key must be 32 bytes (an Ed25519 key)" }
        return Base64.getEncoder().encodeToString(bytes)
    }

    private fun b64(s: String): String {
        val clean = s.trim().filterNot { it.isWhitespace() }
        val bytes = runCatching { Base64.getUrlDecoder().decode(clean.trimEnd('=')) }.getOrNull()
            ?: Base64.getDecoder().decode(clean)
        return bytes.toString(Charsets.UTF_8)
    }

    private fun decodeUrl(v: String): String = runCatching { URLDecoder.decode(v.replace("+", "%2B"), "UTF-8") }.getOrDefault(v)
}
