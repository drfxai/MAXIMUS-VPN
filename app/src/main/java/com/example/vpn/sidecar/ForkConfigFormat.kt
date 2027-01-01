package com.example.vpn.sidecar

import org.json.JSONObject

/**
 * patterniha/Xray-core v26.12.1 (the Serverless program, scripts/engines/serverless.sh) merged upstream's
 * "Config: Remove legacy nested format in every proxy outbound" (XTLS/Xray-core #7505): VLESS, VMess, Trojan,
 * Shadowsocks, SOCKS and HTTP outbounds take `address`, `port` and the user's fields directly in `settings`, and the
 * old `settings.vnext[0].users[0]` / `settings.servers[0]` form now fails with `"address" is not set`.
 *
 * The app's own Xray builder still writes the nested form, so every config the app hands to the fork goes through
 * [config] first. Since the bundled libXray moved to v26.12.31 (the same upstream change), the app's own core needs the
 * flat form too: [com.example.xray.LibXrayFormat] applies this to everything sent to libXray. Only the first server and first user are kept: the fork's
 * flat form has room for one, and the app never writes more than one. An outbound that is already flat, or whose
 * protocol has no nested form (freedom, blackhole, dns, wireguard, hysteria…), is returned unchanged. Pure.
 *
 * The JSON names were checked in infra/conf (vless.go, vmess.go, trojan.go, shadowsocks.go, socks.go, http.go) of
 * patterniha/Xray-core 15494e0 (v26.12.1), unchanged in be084ad (v26.12.15) and ee532fc (v26.12.20); no code is copied.
 */
object ForkConfigFormat {
    private val VNEXT = setOf("vless", "vmess")
    private val SERVERS = setOf("trojan", "shadowsocks", "socks", "http")

    /** Flattens every outbound of [root] in place and returns [root]. */
    fun config(root: JSONObject): JSONObject {
        val outbounds = root.optJSONArray("outbounds") ?: return root
        for (i in 0 until outbounds.length()) outbounds.optJSONObject(i)?.let { outbound(it) }
        return root
    }

    /** Flattens [outbound] in place (see the type comment) and returns it. */
    fun outbound(outbound: JSONObject): JSONObject {
        val protocol = outbound.optString("protocol").lowercase()
        val settings = outbound.optJSONObject("settings") ?: return outbound
        when (protocol) {
            in VNEXT -> {
                val server = settings.optJSONArray("vnext")?.optJSONObject(0) ?: return outbound
                val flat = JSONObject()
                copyServer(server, flat)
                server.optJSONArray("users")?.optJSONObject(0)?.let { user -> copyAll(user, flat) }
                // A VMess user's legacy "alterId" is gone from the flat form (AEAD only).
                flat.remove("alterId")
                copyRest(settings, flat, "vnext")
                outbound.put("settings", flat)
            }
            in SERVERS -> {
                val server = settings.optJSONArray("servers")?.optJSONObject(0) ?: return outbound
                val flat = JSONObject()
                copyServer(server, flat)
                // SOCKS and HTTP keep their credentials in a users list; the flat form has `user` / `pass`.
                server.optJSONArray("users")?.optJSONObject(0)?.let { user ->
                    user.optString("user").takeIf { it.isNotEmpty() }?.let { flat.put("user", it) }
                    user.optString("pass").takeIf { it.isNotEmpty() }?.let { flat.put("pass", it) }
                    if (user.has("level") && !flat.has("level")) flat.put("level", user.opt("level"))
                }
                for (key in server.keys()) if (key !in setOf("address", "port", "users")) flat.put(key, server.get(key))
                copyRest(settings, flat, "servers")
                outbound.put("settings", flat)
            }
        }
        return outbound
    }

    /** True when [outbound] still has the nested form the fork refuses. */
    fun nested(outbound: JSONObject): Boolean {
        val protocol = outbound.optString("protocol").lowercase()
        val settings = outbound.optJSONObject("settings") ?: return false
        return (protocol in VNEXT && settings.has("vnext")) || (protocol in SERVERS && settings.has("servers"))
    }

    private fun copyServer(server: JSONObject, flat: JSONObject) {
        server.opt("address")?.let { flat.put("address", it) }
        server.opt("port")?.let { flat.put("port", it) }
    }

    private fun copyAll(from: JSONObject, to: JSONObject) {
        for (key in from.keys()) if (!to.has(key)) to.put(key, from.get(key))
    }

    /** Settings next to the nested list (for example VLESS `multiplex`, HTTP `headers`) stay as they are. */
    private fun copyRest(settings: JSONObject, flat: JSONObject, nestedKey: String) {
        for (key in settings.keys()) if (key != nestedKey && !flat.has(key)) flat.put(key, settings.get(key))
    }

}
