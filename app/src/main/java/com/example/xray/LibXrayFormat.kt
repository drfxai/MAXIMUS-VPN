package com.example.xray

import com.example.vpn.sidecar.ForkConfigFormat
import org.json.JSONObject

/**
 * The bundled libXray v26.12.31 (Xray-core b1ed35bdafa1) merged upstream's "Config: Remove legacy nested format in every
 * proxy outbound" (XTLS/Xray-core #7505): a VLESS/VMess outbound with `settings.vnext`, or a Trojan/Shadowsocks/SOCKS/
 * HTTP outbound with `settings.servers`, is refused with `The feature VLESS outbound "settings.vnext" has been removed`.
 * [XrayConfigBuilder] and imported configs still write the nested form, so everything handed to libXray (runXray and
 * pingBatch) is flattened here first, with the same [ForkConfigFormat] the Serverless fork already uses. The flat form
 * is also what Xray 26.11.x accepts, so this is safe for every core the app has shipped. A config that is not JSON is
 * passed through unchanged (libXray reports its own error). Pure.
 */
object LibXrayFormat {
    /** [json] with every proxy outbound in the flat form. */
    fun config(json: String): String = runCatching { ForkConfigFormat.config(JSONObject(json)).toString() }.getOrDefault(json)

    /** Flattens [config] in place and returns it. */
    fun config(config: JSONObject): JSONObject = ForkConfigFormat.config(config)

    /** A libXray `pingBatch` request with each item's `xrayJson` flattened; any other request is returned unchanged. */
    fun request(request: String): String = runCatching {
        val root = JSONObject(request)
        val configs = root.optJSONObject("payload")?.optJSONArray("configs") ?: return request
        for (i in 0 until configs.length()) {
            val item = configs.optJSONObject(i) ?: continue
            if (item.has("xrayJson")) item.put("xrayJson", config(item.optString("xrayJson")))
        }
        root.toString()
    }.getOrDefault(request)
}
