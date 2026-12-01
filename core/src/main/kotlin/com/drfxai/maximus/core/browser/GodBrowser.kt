package com.drfxai.maximus.core.browser

import java.net.URLEncoder

/**
 * The Android GOD browser (app/.../ui/browser) on Windows. Android embeds a hardened WebView; a desktop Compose app has
 * no built-in web engine, and bundling one (JCEF/Chromium ~150 MB, or JavaFX WebKit, which lags years behind on
 * security fixes) would make the app several times larger and ship a browser engine the app cannot keep patched. The
 * closest faithful version opens each session in Microsoft Edge (always present on Windows 11 and patched by Windows
 * Update) as a separate sandboxed instance: a throwaway profile the app wipes, no sign-in, sync, extensions or
 * history, WebRTC kept off non-proxied UDP, and a PAC file that routes through the app's tunnel and blocks known
 * trackers. Everything here builds that launch; the desktop app starts the process.
 */
object GodBrowser {
    const val HOME = "https://www.google.com"

    /** What the address bar opens: a link as typed, a bare domain over https, anything else a Google search (Android rule). */
    fun target(input: String): String {
        val text = input.trim()
        return when {
            text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true) -> text
            text.isEmpty() -> HOME
            text.contains('.') && !text.contains(' ') -> "https://$text"
            else -> "https://www.google.com/search?q=" + URLEncoder.encode(text, "UTF-8")
        }
    }

    /** Tracker and ad hosts the PAC file answers with a dead proxy (the same families Android's WebView filter blocks). */
    val TRACKERS = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "google-analytics.com", "googletagmanager.com",
        "googletagservices.com", "adservice.google.com", "scorecardresearch.com", "facebook.net", "connect.facebook.net",
        "analytics.twitter.com", "ads-twitter.com", "amazon-adsystem.com", "adnxs.com", "criteo.com", "criteo.net", "taboola.com",
        "outbrain.com", "quantserve.com", "hotjar.com", "mixpanel.com", "segment.io", "branch.io", "appsflyer.com", "adjust.com",
        "yandex.ru/metrika", "mc.yandex.ru", "clarity.ms", "bat.bing.com", "moatads.com", "pubmatic.com", "rubiconproject.com",
        "openx.net", "casalemedia.com", "smartadserver.com", "zedo.com", "chartbeat.com", "newrelic.com", "nr-data.net",
    ).map { it.substringBefore('/') }.distinct()

    /**
     * The PAC file: trackers to a closed loopback port (the request fails at once), everything else to [proxy] when the
     * app runs a local proxy ("SOCKS5 127.0.0.1:port") or DIRECT (TUN mode already carries the browser's traffic).
     */
    fun pac(proxy: String?): String = buildString {
        append("function FindProxyForURL(url, host) {\n  host = host.toLowerCase();\n  var t = [")
        append(TRACKERS.joinToString(",") { "\"$it\"" })
        append("];\n  for (var i = 0; i < t.length; i++) { if (host == t[i] || dnsDomainIs(host, \".\" + t[i])) return \"PROXY 127.0.0.1:9\"; }\n")
        append("  return \"").append(proxy?.let { "$it; " } ?: "").append(if (proxy != null) "PROXY 127.0.0.1:9" else "DIRECT").append("\";\n}\n")
    }

    /**
     * Edge's command line for one sandboxed session. [profileDir] is the throwaway profile, [pacUrl] the file: URL of
     * [pac]. No first-run, sync, sign-in, extensions, background mode or crash upload; WebRTC limited to proxied paths.
     */
    fun edgeArgs(profileDir: String, pacUrl: String, url: String, appWindow: Boolean): List<String> = buildList {
        add("--user-data-dir=$profileDir")
        add("--proxy-pac-url=$pacUrl")
        add("--no-first-run"); add("--no-default-browser-check"); add("--disable-sync"); add("--disable-extensions")
        add("--disable-background-mode"); add("--disable-crash-reporter"); add("--disable-breakpad")
        add("--force-webrtc-ip-handling-policy=disable_non_proxied_udp"); add("--webrtc-ip-handling-policy=disable_non_proxied_udp")
        add("--disable-features=msEdgeSidebarV2,msImplicitSignin,msShoppingTrigger,msEdgeCollections,MediaRouter")
        add("--inprivate")
        if (appWindow) add("--app=$url") else add(url)
    }

    /** The places Edge lives on Windows 11, most common first. */
    val EDGE_PATHS = listOf(
        "%ProgramFiles(x86)%\\Microsoft\\Edge\\Application\\msedge.exe",
        "%ProgramFiles%\\Microsoft\\Edge\\Application\\msedge.exe",
        "%LOCALAPPDATA%\\Microsoft\\Edge\\Application\\msedge.exe",
    )
}
