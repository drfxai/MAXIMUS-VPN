package com.example.vpn.sidecar

import org.json.JSONArray
import org.json.JSONObject

/**
 * Writes a Mihomo configuration as YAML that Mihomo's parser always accepts.
 *
 * Build 190 diagnostic: Mihomo stopped with "Parse config error: yaml: found unknown escape character". The config was
 * `JSONObject.toString()`, on the assumption that JSON is valid YAML; Android's org.json escapes every "/" as "\/", which
 * YAML 1.1 parsers reject, and it is easy to produce other JSON-only escapes from server names, paths and regexes. This
 * writer emits flow-style YAML whose strings are double-quoted with only the escapes every YAML parser knows: `\\`, `\"`,
 * `\n`, `\r`, `\t` and `\uXXXX` for other control and invisible characters. Emoji and other printable characters are
 * written as they are; an unpaired surrogate becomes U+FFFD. Pure.
 */
object MihomoYaml {
    fun encode(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null, JSONObject.NULL -> out.append("null")
            is JSONObject -> {
                out.append('{')
                val keys = value.keys().asSequence().toList()
                keys.forEachIndexed { i, k ->
                    if (i > 0) out.append(", ")
                    quote(out, k)
                    out.append(": ")
                    write(out, value.opt(k))
                }
                out.append('}')
            }
            is Map<*, *> -> {
                out.append('{')
                value.entries.forEachIndexed { i, (k, v) ->
                    if (i > 0) out.append(", ")
                    quote(out, k.toString())
                    out.append(": ")
                    write(out, v)
                }
                out.append('}')
            }
            is JSONArray -> {
                out.append('[')
                for (i in 0 until value.length()) {
                    if (i > 0) out.append(", ")
                    write(out, value.opt(i))
                }
                out.append(']')
            }
            is Iterable<*> -> {
                out.append('[')
                value.forEachIndexed { i, v -> if (i > 0) out.append(", "); write(out, v) }
                out.append(']')
            }
            is Boolean -> out.append(value.toString())
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is Double -> if (value.isFinite()) out.append(numberText(value)) else quote(out, value.toString())
            is Float -> if (value.isFinite()) out.append(numberText(value.toDouble())) else quote(out, value.toString())
            is Number -> out.append(value.toString())
            else -> quote(out, value.toString())
        }
    }

    private fun numberText(d: Double): String =
        if (d == Math.rint(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString()

    /** A double-quoted YAML scalar using only the escapes every YAML parser accepts. */
    fun quote(text: String): String = StringBuilder().also { quote(it, text) }.toString()

    private fun quote(out: StringBuilder, text: String) {
        out.append('"')
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' -> out.append("\\\\")
                c == '"' -> out.append("\\\"")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                    out.append(c).append(text[i + 1]); i++
                }
                Character.isSurrogate(c) -> out.append('\uFFFD')
                needsEscape(c) -> out.append("\\u").append(String.format("%04X", c.code))
                else -> out.append(c)
            }
            i++
        }
        out.append('"')
    }

    /** Control characters, C1 controls, the byte-order mark and the line/paragraph separators. */
    private fun needsEscape(c: Char): Boolean =
        c.code < 0x20 || c.code in 0x7F..0x9F || c == '\uFEFF' || c == '\u2028' || c == '\u2029' || c == '\uFFFE' || c == '\uFFFF'
}
