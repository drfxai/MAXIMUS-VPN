package com.example.vpn.subscription

import java.net.URI

/** Recognizes a pasted subscription, including a bare domain/path. Never guesses an IP or disables TLS. */
object SubscriptionInput {
    fun url(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 8192 || text.any { it.isWhitespace() || it.isISOControl() }) return null
        if (text.contains("://") && !text.startsWith("https://", true) && !text.startsWith("http://", true)) return null
        val candidate = if (text.contains("://")) text else "https://$text"
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        if (uri.host.isNullOrBlank() || uri.userInfo != null || uri.port !in -1..65535 || uri.port == 0) return null
        if (!text.contains("://") && !uri.host.contains('.')) return null
        // Hiddify's shared All Configurations URL is a browser page; request its official
        // machine-readable endpoint instead. Match the explicit UI marker and UUID shape,
        // never rewrite arbitrary provider URLs or their hostname/certificate identity.
        val parts = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        if (uri.rawQuery.orEmpty().split('&').any { it.equals("allConfigs=true", true) } &&
            parts.size == 2 && parts[0].matches(Regex("[A-Za-z0-9_-]{1,256}")) &&
            runCatching { java.util.UUID.fromString(parts[1]).toString() == parts[1] }.getOrDefault(false)) {
            return URI(uri.scheme, null, uri.host, uri.port, "/${parts[0]}/${parts[1]}/sub/", null, null).toASCIIString()
        }
        return candidate
    }

    /**
     * The subscription to download for what was pasted in Nodes > Add or Add subscription: one address (also a bare
     * domain/path), several addresses (the first is the subscription, the rest its mirrors), an app import link
     * (clash://, sing-box://, hiddify://, v2rayng://, maximus://) or an address inside a message ([PastedSubscription]).
     * Each address goes through [url] (the Hiddify page rewrite). Null when the text holds configurations or nothing usable.
     */
    fun target(raw: String): PastedSubscription.Found? {
        url(raw)?.let { return PastedSubscription.Found(it) }
        val found = PastedSubscription.find(raw) ?: return null
        val urls = (listOf(found.url) + found.mirrors).mapNotNull { url(it) }.distinct()
        if (urls.isEmpty()) return null
        return found.copy(url = urls.first(), mirrors = urls.drop(1))
    }

    /** [target] as the text SubscriptionManager.addAndSyncSubscription reads: the subscription, then each mirror on its own line. */
    fun sourcesText(found: PastedSubscription.Found): String = (listOf(found.url) + found.mirrors).joinToString("\n")

    fun failure(error: Throwable): String {
        val causes = generateSequence(error) { it.cause }.take(8).toList()
        return when {
            causes.any { it is javax.net.ssl.SSLPeerUnverifiedException } ->
                "TLS hostname verification failed. Install a trusted certificate for the exact subscription hostname, or use a panel-provided address covered by its certificate. Browser access after a certificate warning does not validate this link."
            causes.any { it is javax.net.ssl.SSLHandshakeException } ->
                "TLS handshake failed. Check the certificate chain, expiry, device clock and network path. Certificate verification remains enabled."
            else -> com.example.panels.servers.ServerLogSanitizer.redact(error.message ?: "Subscription request failed")
        }
    }
}
