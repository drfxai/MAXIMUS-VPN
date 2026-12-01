package com.drfxai.maximus.core.log

import com.example.core.SecretRedactor
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Removes secrets AND personal data from log text, for the Logs screen and for the exported log file.
 *
 * Both levels: everything [SecretRedactor] removes (share links, UUIDs, REALITY keys and short ids, passwords, tokens),
 * the Windows user folder in any path (C:\Users\<name> -> C:\Users\<user>, also with / or escaped \\), the account
 * name and the PC name wherever they appear, e-mail addresses, and the user's own config server names.
 * [Level.EXPORT] also replaces IP addresses (LAN -> <lan-ip>, others -> <ip>; loopback, unspecified and the tunnel's own
 * 172.19.0.0/30 and fdfe:dcba:9876::/126 stay, they identify nobody) and MAC addresses.
 */
object LogPrivacy {
    enum class Level { SCREEN, EXPORT }

    /** What identifies this user on this PC. Names shorter than 2 characters are ignored. */
    data class Identity(
        val userNames: List<String> = emptyList(),
        val pcNames: List<String> = emptyList(),
        /** The user's own config servers (host names or addresses) and other strings that must never appear. */
        val secrets: List<String> = emptyList(),
    ) {
        companion object {
            /** This process's user and PC (Windows: USERNAME, USERPROFILE's folder, COMPUTERNAME). */
            fun current(env: Map<String, String> = System.getenv(), userName: String? = System.getProperty("user.name"),
                        userHome: String? = System.getProperty("user.home")): Identity {
                val users = listOfNotNull(userName, env["USERNAME"], env["USERPROFILE"]?.let(::lastSegment), userHome?.let(::lastSegment))
                val pcs = listOfNotNull(env["COMPUTERNAME"], env["HOSTNAME"], runCatching { java.net.InetAddress.getLocalHost().hostName.substringBefore('.') }.getOrNull())
                return Identity(users, pcs)
            }

            private fun lastSegment(p: String) = p.trimEnd('\\', '/').substringAfterLast('\\').substringAfterLast('/')
        }
    }

    const val USER = "<user>"
    const val PC = "<pc>"
    const val SERVER = "<server>"

    // C:\Users\name\..., C:/Users/name/..., C:\\Users\\name\\... (JSON); the name may contain spaces up to the next separator.
    private val WIN_USER_PATH = Regex("""(?i)([A-Za-z]:(?:\\\\|\\|/)(?:Users|Documents and Settings)(?:\\\\|\\|/))([^\\/:*?"<>|\r\n;,]+?)(?=\\|/|"|'|;|,|\)|])""")
    // A user folder at the end of a phrase ("in C:\Users\name and ..."): up to the first space.
    private val WIN_USER_PATH_TAIL = Regex("""(?i)([A-Za-z]:(?:\\\\|\\|/)(?:Users|Documents and Settings)(?:\\\\|\\|/))(?!<user>)([^\\/\s"':;,]+)""")
    private val UNIX_USER_PATH = Regex("""(/(?:home|Users)/)([^/\s"':;,]+)""")
    private val EMAIL = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val IPV4 = Regex("""(?<![\w.])((?:25[0-5]|2[0-4]\d|1?\d?\d)(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3})(?![\w.]|\.\d)""")
    // Full or compressed IPv6 (needs "::" or 7 colons), optionally in brackets; times like 10:03:27 never match.
    private val IPV6 = Regex("""(?<![\w:.])((?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){0,7}:(?::?[0-9A-Fa-f]{1,4}){0,7}(?:%\w+)?)(?![\w:.])""")
    private val MAC = Regex("""(?<![\w:-])(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}(?![\w:-])""")

    fun redact(text: String, identity: Identity = Identity(), level: Level = Level.SCREEN): String {
        if (text.isEmpty()) return text
        var r = SecretRedactor.redact(text)
        r = WIN_USER_PATH.replace(r) { m -> m.groupValues[1] + USER }
        r = WIN_USER_PATH_TAIL.replace(r) { m -> m.groupValues[1] + USER }
        r = UNIX_USER_PATH.replace(r) { m -> m.groupValues[1] + USER }
        r = EMAIL.replace(r, "<email>")
        identity.secrets.filter { it.length >= 3 }.sortedByDescending { it.length }.forEach { r = r.replace(it, SERVER, ignoreCase = true) }
        identity.userNames.filter { it.length >= 2 && !it.equals("user", true) }.distinct().sortedByDescending { it.length }.forEach { r = word(it).replace(r, USER) }
        identity.pcNames.filter { it.length >= 2 }.distinct().sortedByDescending { it.length }.forEach { r = word(it).replace(r, PC) }
        if (level == Level.EXPORT) {
            r = MAC.replace(r, "<mac>")
            r = IPV6.replace(r) { m -> ipv6(m.groupValues[1]) ?: m.value }
            r = IPV4.replace(r) { m -> ipv4(m.groupValues[1]) }
        }
        return r
    }

    fun redactAll(lines: List<String>, identity: Identity = Identity(), level: Level = Level.SCREEN): List<String> = lines.map { redact(it, identity, level) }

    private fun word(s: String) = Regex("(?i)(?<![A-Za-z0-9_])" + Regex.escape(s) + "(?![A-Za-z0-9_])")

    private fun ipv4(ip: String): String {
        val o = ip.split('.').map { it.toInt() }
        return when {
            o[0] == 127 || ip == "0.0.0.0" -> ip
            o[0] == 172 && o[1] == 19 && o[2] == 0 && o[3] < 4 -> ip // the TUN's own address
            o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168) || (o[0] == 169 && o[1] == 254) || (o[0] == 100 && o[1] in 64..127) -> "<lan-ip>"
            else -> "<ip>"
        }
    }

    private fun ipv6(s: String): String? {
        if (s.count { it == ':' } < 2) return null
        val bare = s.substringBefore('%')
        if (!bare.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' }) return null
        if (bare.split("::").size > 2) return null
        val l = bare.lowercase()
        return when {
            l == "::" || l == "::1" -> s
            l.startsWith("fdfe:dcba:9876:") -> s // the TUN's own address
            l.startsWith("fe80:") || l.startsWith("fc") || l.startsWith("fd") -> "<lan-ip6>"
            else -> "<ip6>"
        }
    }
}

/** What the exported log file holds: named parts (helper log, app log, engine logs, summary), each redacted. */
object LogExport {
    data class Part(val name: String, val lines: List<String>)

    fun header(version: String, os: String, createdAt: String): List<String> = listOf(
        "MAXIMUS VPN desktop $version log export",
        "Created: $createdAt",
        "System: $os",
        "Secrets and personal data removed: user and PC names, paths, IP and MAC addresses, config servers, keys, passwords, UUIDs.",
    )

    /** One text file: every part under its own heading. */
    fun text(header: List<String>, parts: List<Part>, identity: LogPrivacy.Identity): String = buildString {
        header.forEach { appendLine(it) }
        parts.forEach { p ->
            appendLine(); appendLine("===== ${p.name} (${p.lines.size} lines) =====")
            p.lines.forEach { appendLine(LogPrivacy.redact(it, identity, LogPrivacy.Level.EXPORT)) }
        }
    }

    /** A zip: the combined text as maximus-log.txt plus one redacted file per part. */
    fun zip(header: List<String>, parts: List<Part>, identity: LogPrivacy.Identity): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            fun put(name: String, body: String) { z.putNextEntry(ZipEntry(name)); z.write(body.toByteArray(Charsets.UTF_8)); z.closeEntry() }
            put("maximus-log.txt", text(header, parts, identity))
            parts.forEach { p -> put(fileName(p.name), p.lines.joinToString("\n") { LogPrivacy.redact(it, identity, LogPrivacy.Level.EXPORT) } + "\n") }
        }
        return out.toByteArray()
    }

    fun fileName(part: String) = part.lowercase().replace(Regex("[^a-z0-9.-]+"), "-").trim('-').ifEmpty { "log" } + ".txt"

    /** MAXIMUS-VPN-log-20261130-0912.zip */
    fun defaultName(stamp: java.time.LocalDateTime, zip: Boolean = true): String =
        "MAXIMUS-VPN-log-" + stamp.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")) + if (zip) ".zip" else ".txt"
}

/** The Android Logs screen's filters and console colours, decided per line (desktop lines are "HH:MM:SS [source] text"). */
object LogLines {
    enum class Category { ERRORS, VPN, SERVER, UI }
    enum class Tone { REPORT, FATAL, ERROR, WARN, CONFIG, TUNNEL, SERVER, UI, PLAIN }

    private val ENGINE_SOURCES = setOf("sing-box", "radiance", "psiphon", "shirokhorshid", "chain-node", "tunnel", "vpn", "engine", "dns")
    private val APP_SOURCES = setOf("app", "ui", "settings", "parser", "proxy", "update", "finder")

    fun source(line: String): String = Regex("\\[([A-Za-z0-9_-]{2,24})]").find(line)?.groupValues?.get(1)?.lowercase() ?: "app"

    private fun has(line: String, vararg w: String) = w.any { line.contains(it, ignoreCase = true) }

    fun isProblem(line: String) = has(line, "[ERROR]", "[WARN]", "[FATAL]", "[CRASH]", "[REPORT]", " ERROR ", " WARN ", "FATAL", "panic", " failed", "failure", "error:", "timeout", "timed out", "refused", "kill switch")

    fun categories(line: String): Set<Category> = buildSet {
        val src = source(line)
        if (isProblem(line)) add(Category.ERRORS)
        if (src in ENGINE_SOURCES || has(line, "tunnel", "tun ", "engine", "sing-box", "outbound", "inbound")) add(Category.VPN)
        if (has(line, "dns", "ping", "latency", "cloudflare", "exit ", "trace", "real-path", "server", "dial ", "connection")) add(Category.SERVER)
        if (src in APP_SOURCES || has(line, "[REPORT]", "settings", "import", "config")) add(Category.UI)
    }

    fun tone(line: String): Tone = when {
        has(line, "[REPORT]") -> Tone.REPORT
        has(line, "[FATAL]", "[CRASH]", " FATAL ", "panic:") -> Tone.FATAL
        has(line, "[ERROR]", " ERROR ", " failed", "error:", "refused", "kill switch") -> Tone.ERROR
        has(line, "[WARN]", " WARN ", "timeout", "timed out") -> Tone.WARN
        has(line, "[CONFIG]", "[PARSER]", "import", "subscription") -> Tone.CONFIG
        source(line) in ENGINE_SOURCES || has(line, "connected via", "tunnel", "passed") -> Tone.TUNNEL
        has(line, "dns", "cloudflare", "server") -> Tone.SERVER
        source(line) in APP_SOURCES -> Tone.UI
        else -> Tone.PLAIN
    }
}
