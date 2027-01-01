package com.example.ui.panel

import java.net.URI

/**
 * The owner's MAXIMUS Panel address (Settings -> Tools -> MAXIMUS Panel).
 * Only an https origin is accepted: no user info, no query or fragment, an optional port and path.
 * The WebView keeps navigation on exactly this scheme + host + port.
 */
object MaximusPanelUrl {
    const val DEFAULT = "https://edge.drfxai.top:2053"

    sealed interface Result {
        data class Ok(val url: String, val host: String, val port: Int) : Result
        data class Error(val reason: Reason) : Result
    }

    enum class Reason { EMPTY, NOT_HTTPS, BAD_HOST, BAD_PORT, HAS_CREDENTIALS, HAS_QUERY, MALFORMED }

    private val hostRe = Regex("^(?=.{1,253}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$")
    private val schemeOnly = Regex("^[A-Za-z][A-Za-z0-9+.-]*:(?!\\d)")
    private val ipv4Re = Regex("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$")

    fun validate(input: String?): Result {
        var s = input?.trim().orEmpty()
        if (s.isEmpty()) return Result.Error(Reason.EMPTY)
        if (!s.contains("://")) {
            if (schemeOnly.containsMatchIn(s)) return Result.Error(Reason.NOT_HTTPS)  // javascript:, data:, mailto: ...
            s = "https://$s"
        }
        val uri = try { URI(s) } catch (e: Exception) { return Result.Error(Reason.MALFORMED) }
        if (!uri.scheme.equals("https", ignoreCase = true)) return Result.Error(Reason.NOT_HTTPS)
        if (uri.rawUserInfo != null) return Result.Error(Reason.HAS_CREDENTIALS)
        if (uri.rawQuery != null || uri.rawFragment != null) return Result.Error(Reason.HAS_QUERY)
        val host = uri.host?.lowercase() ?: return Result.Error(
            if (uri.rawAuthority?.contains(':') == true) Reason.BAD_PORT else Reason.BAD_HOST)
        if (!(hostRe.matches(host) || ipv4Re.matches(host)) || host.endsWith(".")) return Result.Error(Reason.BAD_HOST)
        val port = uri.port
        if (port != -1 && port !in 1..65535) return Result.Error(Reason.BAD_PORT)
        if (port == -1 && uri.rawAuthority?.endsWith(":") == true) return Result.Error(Reason.BAD_PORT)
        val path = (uri.rawPath ?: "").trimEnd('/')
        val portPart = if (port == -1 || port == 443) "" else ":$port"
        return Result.Ok("https://$host$portPart$path", host, if (port == -1) 443 else port)
    }

    /** True when [url] is on the same https origin as the configured panel (stays in the WebView). */
    fun sameOrigin(panel: Result.Ok, url: String?): Boolean {
        val u = try { URI(url ?: return false) } catch (e: Exception) { return false }
        if (!u.scheme.equals("https", ignoreCase = true)) return false
        val p = if (u.port == -1) 443 else u.port
        return u.host?.lowercase() == panel.host && p == panel.port
    }
}
