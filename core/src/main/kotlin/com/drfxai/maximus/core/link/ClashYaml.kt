package com.drfxai.maximus.core.link

import java.net.URLEncoder
import java.util.Base64

/**
 * Clash / Mihomo YAML subscriptions: the `proxies:` list turned into share links, so the one share-link parser
 * ([ShareLinkParser]) builds every sing-box outbound. Block and flow (`- {name: a, type: ss, ...}`) items are read;
 * proxy groups, rules and the rest of the file are ignored. Only the YAML that Clash subscriptions use is understood
 * (maps, lists, plain and quoted scalars), not anchors or multi-line strings.
 */
object ClashYaml {
    private val PROXIES = Regex("(?m)^(\\s*)proxies\\s*:\\s*(\\[.*)?$")

    fun looksLike(text: String): Boolean = PROXIES.containsMatchIn(text)

    data class Converted(val links: List<String>, val errors: List<String>)

    fun toLinks(text: String): Converted {
        val items = proxies(text) ?: return Converted(emptyList(), listOf("Clash/Mihomo YAML without a proxies list"))
        val links = ArrayList<String>()
        val errors = ArrayList<String>()
        items.forEachIndexed { i, item ->
            val map = item as? Map<*, *>
            if (map == null) { errors += "Clash proxy ${i + 1}: not a map"; return@forEachIndexed }
            runCatching { link(map) }
                .onSuccess { links += it }
                .onFailure { errors += "Clash proxy ${i + 1} (${str(map["type"]) ?: "?"}): ${it.message ?: "not supported"}" }
        }
        if (links.isEmpty() && errors.isEmpty()) errors += "Clash/Mihomo YAML has no proxies"
        return Converted(links, errors)
    }

    // ---- The proxies list ----

    internal fun proxies(text: String): List<Any?>? {
        val lines = text.replace("\r\n", "\n").replace('\t', ' ').lines()
        val start = lines.indexOfFirst { PROXIES.matches(it) }
        if (start < 0) return null
        val head = lines[start]
        val baseIndent = head.indexOfFirst { it != ' ' }
        val inlineFlow = head.substringAfter(':').trim()
        if (inlineFlow.startsWith("[")) return Flow(inlineFlow).value() as? List<Any?>
        val body = ArrayList<String>()
        for (line in lines.drop(start + 1)) {
            val stripped = stripComment(line)
            if (stripped.isBlank()) continue
            val indent = stripped.indexOfFirst { it != ' ' }
            if (indent < baseIndent || (indent == baseIndent && !stripped.trimStart().startsWith("-"))) break
            body += stripped
        }
        if (body.isEmpty()) return emptyList()
        return Block(body).list(body.first().indexOfFirst { it != ' ' })
    }

    private fun stripComment(line: String): String {
        var quote: Char? = null
        for (i in line.indices) {
            val c = line[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '#' && (i == 0 || line[i - 1] == ' ') -> return line.substring(0, i).trimEnd()
            }
        }
        return line.trimEnd()
    }

    /** Indentation-based block YAML over pre-cleaned lines. */
    private class Block(val lines: List<String>) {
        var pos = 0
        fun indentOf(i: Int) = lines[i].indexOfFirst { it != ' ' }

        fun list(indent: Int): List<Any?> {
            val out = ArrayList<Any?>()
            while (pos < lines.size && indentOf(pos) == indent && lines[pos].trimStart().startsWith("-")) {
                val line = lines[pos]
                val rest = line.trimStart().removePrefix("-").trimStart()
                val itemIndent = indent + (line.trimStart().length - rest.length)
                when {
                    rest.isEmpty() -> { pos++; out += if (pos < lines.size && indentOf(pos) > indent) node(indentOf(pos)) else null }
                    rest.startsWith("{") || rest.startsWith("[") -> { pos++; out += Flow(rest).value() }
                    keyOf(rest) != null -> {
                        // "- key: value" opens a map whose further keys sit at the item's own indentation.
                        out += map(itemIndent, first = " ".repeat(itemIndent) + rest)
                    }
                    else -> { pos++; out += scalar(rest) }
                }
            }
            return out
        }

        fun map(indent: Int, first: String? = null): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            var line: String? = first
            while (true) {
                val text = line ?: (if (pos < lines.size && indentOf(pos) == indent && !lines[pos].trimStart().startsWith("-")) lines[pos] else break)
                pos++
                line = null
                val entry = text.trimStart()
                val key = keyOf(entry) ?: break
                val value = entry.substring(key.second).trim()
                out[key.first] = when {
                    value.isNotEmpty() && (value.startsWith("{") || value.startsWith("[")) -> Flow(value).value()
                    value.isNotEmpty() -> scalar(value)
                    pos < lines.size && indentOf(pos) > indent -> node(indentOf(pos))
                    // A list may sit at the key's own indentation ("alpn:\n- h2").
                    pos < lines.size && indentOf(pos) == indent && lines[pos].trimStart().startsWith("-") -> list(indent)
                    else -> null
                }
            }
            return out
        }

        fun node(indent: Int): Any? = if (lines[pos].trimStart().startsWith("-")) list(indent) else map(indent)

        /** The key of "key: value" and where its value starts, or null. */
        fun keyOf(entry: String): Pair<String, Int>? {
            if (entry.startsWith("\"") || entry.startsWith("'")) {
                val q = entry[0]
                val end = entry.indexOf(q, 1)
                if (end < 0) return null
                val colon = end + 1 + (entry.length - end - 1 - entry.substring(end + 1).trimStart().length)
                return if (entry.startsWith(":", colon) && (colon + 1 >= entry.length || entry[colon + 1] == ' ')) entry.substring(1, end) to colon + 1 else null
            }
            val colon = Regex(":( |$)").find(entry)?.range?.first ?: return null
            val key = entry.substring(0, colon).trim()
            return if (key.isEmpty() || key.startsWith("{") || key.startsWith("[")) null else key to colon + 1
        }
    }

    /** Flow YAML: `{a: 1, b: [x, y], c: {d: e}}`. */
    private class Flow(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i] == ' ') i++ }
        fun value(): Any? {
            ws()
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                else -> scalar(token(stops = ",}]"))
            }
        }
        fun obj(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            i++ // {
            while (true) {
                ws()
                if (i >= s.length) return out
                if (s[i] == '}') { i++; return out }
                if (s[i] == ',') { i++; continue }
                val key = unquote(token(stops = ":,}").trim())
                ws()
                if (i < s.length && s[i] == ':') { i++; out[key] = value() } else out[key] = null
            }
        }
        fun arr(): List<Any?> {
            val out = ArrayList<Any?>()
            i++ // [
            while (true) {
                ws()
                if (i >= s.length) return out
                if (s[i] == ']') { i++; return out }
                if (s[i] == ',') { i++; continue }
                out += value()
            }
        }
        fun token(stops: String): String {
            ws()
            val start = i
            if (i < s.length && (s[i] == '"' || s[i] == '\'')) {
                val q = s[i]; i++
                while (i < s.length && s[i] != q) { if (q == '"' && s[i] == '\\') i++; i++ }
                i++
                return s.substring(start, minOf(i, s.length))
            }
            // A colon only ends a key when a space or end follows (so "a:b" values and IPv6 stay whole).
            while (i < s.length && s[i] !in stops.replace(":", "") &&
                !(':' in stops && s[i] == ':' && (i + 1 >= s.length || s[i + 1] == ' '))) i++
            return s.substring(start, i).trim()
        }
    }

    private fun unquote(v: String): String = when {
        v.length >= 2 && v.startsWith("\"") && v.endsWith("\"") -> v.substring(1, v.length - 1)
            .replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n").replace("\\t", "\t")
        v.length >= 2 && v.startsWith("'") && v.endsWith("'") -> v.substring(1, v.length - 1).replace("''", "'")
        else -> v
    }

    private fun scalar(v: String): Any? {
        val t = v.trim()
        if (t.isEmpty() || t == "~" || t == "null") return null
        return unquote(t)
    }

    // ---- One proxy to a share link ----

    private fun str(v: Any?): String? = when (v) {
        null -> null
        is String -> v.trim().ifEmpty { null }
        is Map<*, *>, is List<*> -> null
        else -> v.toString()
    }
    private fun bool(v: Any?) = str(v)?.lowercase() in setOf("true", "yes", "1", "on")
    private fun map(v: Any?): Map<*, *> = v as? Map<*, *> ?: emptyMap<String, Any?>()
    private fun list(v: Any?): List<String> = when (v) {
        is List<*> -> v.mapNotNull { str(it) }
        is String -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        else -> emptyList()
    }
    private fun enc(v: String): String = URLEncoder.encode(v, Charsets.UTF_8).replace("+", "%20")
    private fun hostPart(h: String) = if (h.contains(':') && !h.startsWith("[")) "[$h]" else h

    private fun query(params: List<Pair<String, String?>>): String =
        params.filter { !it.second.isNullOrEmpty() }.joinToString("&") { "${it.first}=${enc(it.second!!)}" }.let { if (it.isEmpty()) "" else "?$it" }

    internal fun link(p: Map<*, *>): String {
        val type = str(p["type"])?.lowercase() ?: error("no type")
        val name = str(p["name"]) ?: type
        val server = str(p["server"]) ?: error("no server")
        val port = str(p["port"])?.toIntOrNull()?.takeIf { it in 1..65535 } ?: error("no valid port")
        val fragment = "#" + enc(name)
        val sni = str(p["servername"]) ?: str(p["sni"])
        val insecure = if (bool(p["skip-cert-verify"])) "1" else null
        val alpn = list(p["alpn"]).joinToString(",").ifEmpty { null }
        val fp = str(p["client-fingerprint"])
        val at = "@${hostPart(server)}:$port"
        return when (type) {
            "ss", "shadowsocks" -> {
                val method = str(p["cipher"]) ?: error("no cipher")
                val password = str(p["password"]) ?: ""
                val plugin = ssPlugin(str(p["plugin"]), map(p["plugin-opts"]))
                "ss://" + enc("$method:$password") + at + query(listOf("plugin" to plugin)) + fragment
            }
            "vmess" -> {
                val net = str(p["network"])?.lowercase() ?: "tcp"
                val t = transport(net, p)
                val obj = linkedMapOf<String, Any>(
                    "v" to "2", "ps" to name, "add" to server, "port" to port.toString(),
                    "id" to (str(p["uuid"]) ?: error("no uuid")), "aid" to (str(p["alterId"]) ?: "0"),
                    "scy" to (str(p["cipher"]) ?: "auto"), "net" to net, "type" to "none",
                    "host" to (t["host"] ?: ""), "path" to (t["path"] ?: t["serviceName"] ?: ""),
                    "tls" to (if (bool(p["tls"])) "tls" else ""), "sni" to (sni ?: ""), "alpn" to (alpn ?: ""), "fp" to (fp ?: ""),
                )
                val json = obj.entries.joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"${v.toString().replace("\\", "\\\\").replace("\"", "\\\"")}\"" }
                "vmess://" + Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
            }
            "vless", "trojan" -> {
                val secret = if (type == "vless") str(p["uuid"]) ?: error("no uuid") else str(p["password"]) ?: error("no password")
                val net = str(p["network"])?.lowercase() ?: "tcp"
                val reality = map(p["reality-opts"])
                val security = when {
                    reality.isNotEmpty() -> "reality"
                    type == "trojan" -> if (p.containsKey("tls") && !bool(p["tls"])) "none" else "tls"
                    bool(p["tls"]) -> "tls"
                    else -> "none"
                }
                val t = transport(net, p)
                "$type://" + enc(secret) + at + query(listOf(
                    "encryption" to (if (type == "vless") (str(p["encryption"])?.ifEmpty { null } ?: "none") else null),
                    "security" to security, "type" to net, "flow" to str(p["flow"]),
                    "sni" to sni, "fp" to fp, "alpn" to alpn, "allowInsecure" to insecure,
                    "pbk" to str(reality["public-key"]), "sid" to str(reality["short-id"]),
                    "host" to t["host"], "path" to t["path"], "serviceName" to t["serviceName"],
                )) + fragment
            }
            "hysteria2", "hy2" -> {
                val password = str(p["password"]) ?: str(p["auth"]) ?: ""
                "hysteria2://" + enc(password) + at + query(listOf(
                    "sni" to sni, "insecure" to insecure, "alpn" to alpn, "mport" to str(p["ports"]),
                    "obfs" to str(p["obfs"]), "obfs-password" to str(p["obfs-password"]),
                )) + fragment
            }
            "tuic" -> {
                val uuid = str(p["uuid"]) ?: error("no uuid")
                "tuic://" + enc(uuid) + ":" + enc(str(p["password"]) ?: "") + at + query(listOf(
                    "sni" to sni, "insecure" to insecure, "alpn" to alpn,
                    "congestion_control" to str(p["congestion-controller"]), "udp_relay_mode" to str(p["udp-relay-mode"]),
                    "disable_sni" to (if (bool(p["disable-sni"])) "1" else null),
                )) + fragment
            }
            else -> error("type '$type' is not supported")
        }
    }

    /** host / path / serviceName of a Clash transport's options. */
    private fun transport(net: String, p: Map<*, *>): Map<String, String?> = when (net) {
        "ws" -> map(p["ws-opts"]).let { o ->
            val headers = map(o["headers"])
            val host = str(headers["Host"]) ?: str(headers["host"])
            val ed = str(o["max-early-data"])?.toIntOrNull()?.takeIf { it > 0 }
            val path = (str(o["path"]) ?: "/").let { if (ed != null && "ed=" !in it) "$it?ed=$ed" else it }
            mapOf("host" to host, "path" to path)
        }
        "grpc" -> mapOf("serviceName" to str(map(p["grpc-opts"])["grpc-service-name"]))
        "h2", "http" -> map(p["h2-opts"]).let { o -> mapOf("host" to list(o["host"]).joinToString(",").ifEmpty { null }, "path" to str(o["path"])) }
        "httpupgrade" -> map(p["http-upgrade-opts"]).ifEmpty { map(p["ws-opts"]) }.let { o ->
            mapOf("host" to (str(o["host"]) ?: str(map(o["headers"])["Host"])), "path" to str(o["path"]))
        }
        else -> emptyMap()
    }

    private fun ssPlugin(name: String?, opts: Map<*, *>): String? {
        return when (name?.lowercase()) {
            null -> null
            "obfs" -> "obfs-local;obfs=${str(opts["mode"]) ?: "http"}" + (str(opts["host"])?.let { ";obfs-host=$it" } ?: "")
            "v2ray-plugin" -> buildString {
                append("v2ray-plugin;mode=${str(opts["mode"]) ?: "websocket"}")
                if (bool(opts["tls"])) append(";tls")
                str(opts["host"])?.let { append(";host=$it") }
                str(opts["path"])?.let { append(";path=$it") }
            }
            else -> error("Shadowsocks plugin '$name' is not supported")
        }
    }
}
