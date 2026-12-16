package com.example.vpn.sidecar

import org.json.JSONObject
import java.net.Inet6Address
import java.net.InetAddress

/** Values shared by the editor, saved built-in and native launch. No shell parsing. */
data class AetherSettings(
    val scan: String = "balanced",
    val noize: String = "auto",
    val endpoint: String = "",
    val apiAddress: String = "",
    val apiHost: String = "",
    val fragmentSize: String = "",
    val fragmentDelay: String = "",
    val ech: Boolean = false,
    val apiSni: String = "",
    /**
     * MASQUE TLS client profile. [AetherTlsProfiles.AUTO] (the default) lets the app pick it per firewall; a concrete
     * name the user chose is always sent as it is.
     */
    val fingerprint: String = AetherTlsProfiles.AUTO,
    val alias: String = "",
    val exitNode: String = "",
    val exitFinalMask: String = "",
    val exitDialMode: String = "",
    val tor: String = "off",
    val psiphon: String = "off",
    val apiRoute: String = "auto",
    /** WireGuard data-plane MTU (blank = engine default 1280). Only WireGuard and WARP-in-WARP use it. */
    val mtu: String = "",
    /**
     * The user's own Cloudflare Worker that relays the WARP account calls (blank = none), for example
     * https://warp-api.me.workers.dev/<secret>. Only Aether's account API lane uses it (AETHER_API_RELAY).
     */
    val apiRelay: String = "",
    /**
     * Aether 2.5 openers: what goes ahead of every MASQUE HTTP/3 handshake (`--opener`). Iran drops an unknown UDP flow
     * after about a dozen packets (the handshake passes, then the tunnel carries nothing); a flow that starts with a STUN
     * request is let through, and a QUIC v2 first packet gets past filters that only know v1. "auto" (the default, on for
     * every HTTP/3 attempt) sends both and moves to what answered; "stun", "quic-v2" or "off" are the user's own choice.
     * HTTP/2 is TCP and WireGuard has no opener upstream, so only HTTP/3 carriers send it.
     * Iran VPS (37.202.246.137), 2026-12-16, MASQUE HTTP/3, IPv4, SNI chatgpt.com: 2.4.0 without opener and 2.5.2
     * `--opener off` found no gateway in 80 s; `auto` up in 3.5 s (chatgpt.com 200, 1.66 MB/s), `stun` 2.5 s (1.97 MB/s),
     * `quic-v2` alone nothing. "auto" stays the default since it carries the STUN case and adapts per network.
     */
    val opener: String = "auto",
    /**
     * Aether 2.5 `--handshake-via`: the HTTP/3 handshake goes through Psiphon in a region abroad, then the same QUIC
     * connection moves to the direct line (full speed, exit in that region). "auto" (default): the automatic ladder
     * tries it once, as a fallback after the direct carriers; "off": never; a region code: every HTTP/3 attempt uses it.
     * Iran VPS 2026-12-16: `--handshake-via DE` up in 11.1 s (exit DE via FRA, chatgpt.com 200, 1.63 MB/s).
     */
    val handshakeVia: String = "auto",
    /**
     * Aether 2.5 `--nat64` for WireGuard over MASQUE (gool): its WireGuard hop is dialled through a public NAT64 from
     * inside WARP, so the exit is in that NAT64's country. "off" (default, the exit stays as before 2.5), "auto" (NL, GB,
     * FI or US, whichever answers; direct when none does) or one country. Iran VPS 2026-12-16: gool over HTTP/2 failed
     * with `--nat64 auto` and `off` alike (120 s), so it stays off.
     */
    val nat64: String = "off"
) {
    fun problem(carrier: String? = null): String? = when {
        apiRoute !in apiRoutes -> "Unsupported account API route"
        scan !in scans -> "Unsupported scan mode"
        noize !in noises -> "Unsupported obfuscation"
        endpoint.isNotBlank() && !socketAddress(endpoint) -> "Endpoint must be an IP and port, for example 162.159.192.1:2408 or [2606:4700::1]:443"
        apiAddress.isNotBlank() && apiAddress !in apiHosts && !ip(apiAddress) -> "API address must be an IP or a supported Cloudflare API name"
        apiHost.isNotBlank() && apiHost !in apiHosts -> "Choose a supported Cloudflare API host"
        fingerprint !in AetherTlsProfiles.choices -> "Unsupported TLS fingerprint"
        apiSni.isNotBlank() && apiSni !in apiHosts -> "Choose a supported API TLS name"
        apiSni.isNotBlank() && apiHost.isNotBlank() && apiSni != apiHost -> "Cloudflare requires API SNI and host to match"
        tor !in relayModes || psiphon !in relayModes -> "Unsupported Tor or Psiphon mode"
        carrier in listOf("wireguard", "wiw") && (tor == "reverse" || psiphon == "reverse") -> "Reverse carriers require MASQUE over HTTP/2"
        tor == "reverse" && psiphon == "reverse" -> "Choose one reverse carrier"
        (tor == "only" && psiphon != "off") || (psiphon == "only" && tor != "off") -> "A standalone carrier runs on its own"
        exitFinalMask.length > 32768 || (exitFinalMask.isNotBlank() && runCatching { JSONObject(exitFinalMask) }.isFailure) -> "finalMask must be a JSON object"
        exitDialMode.length > 512 || exitDialMode.any { it.isISOControl() } -> "Invalid dialMode"
        alias.length > 120 -> "Alias is too long"
        !validMtu(mtu) -> "WireGuard MTU must be ${MTU_RANGE.first}–${MTU_RANGE.last}"
        opener !in openers -> "Unsupported HTTP/3 opener"
        handshakeVia !in handshakeVias -> "Unsupported handshake region"
        nat64 !in nat64s -> "Unsupported NAT64 exit"
        handshakeVia in VIA_REGIONS && (tor != "off" || psiphon != "off") -> "Handshake via Psiphon runs without a Tor or Psiphon carrier"
        !validRelay(apiRelay) -> "WARP API relay must be an https:// address of your own Cloudflare Worker"
        !range(fragmentSize, 1..16384) -> "Fragment size must be 1–16384 bytes or an ascending range"
        !range(fragmentDelay, 0..1000) -> "Fragment delay must be 0–1000 ms or an ascending range"
        else -> null
    }

    val endpointAddress: String get() = if (endpoint.startsWith("[")) endpoint.substringAfter('[').substringBefore(']')
        else endpoint.substringBeforeLast(':', endpoint)
    val endpointPort: String get() = endpoint.substringAfterLast(':', "").takeIf { endpoint.contains(':') }.orEmpty()

    fun withEndpoint(address: String = endpointAddress, port: String = endpointPort): AetherSettings {
        val host = address.trim().removePrefix("[").removeSuffix("]")
        val combined = if (host.isBlank() && port.isBlank()) "" else
            (if (host.contains(':')) "[$host]" else host) + ":" + port.trim()
        return copy(endpoint = combined)
    }

    fun write(json: JSONObject): JSONObject = json.put("scan", scan).put("noize", noize)
        .put("endpoint", endpoint.trim()).put("apiAddress", apiAddress.trim())
        .put("apiHost", apiHost).put("fragmentSize", fragmentSize.trim())
        .put("fragmentDelay", fragmentDelay.trim()).put("ech", ech)
        .put("apiSni", apiSni).put("fingerprint", fingerprint).put(FINGERPRINT_CHOSEN, fingerprint != AetherTlsProfiles.AUTO)
        .put("alias", alias.trim())
        .put("exitNode", exitNode).put("exitFinalMask", exitFinalMask).put("exitDialMode", exitDialMode.trim())
        .put("tor", tor).put("psiphon", psiphon).put("apiRoute", apiRoute).put("mtu", mtu.trim())
        .put("apiRelay", apiRelay.trim()).put("opener", opener).put("handshakeVia", handshakeVia).put("nat64", nat64)

    fun arguments(carrier: String, fragment: Boolean): List<String> {
        require(problem() == null) { problem().orEmpty() }
        return buildList {
            if (noize != "auto" && carrier !in listOf("h2", "gool", "mim")) addAll(listOf("--noize", noize))
            if (endpoint.isNotBlank()) {
                val flag = when (carrier) {
                    "h2", "gool" -> "--h2-peer"
                    "wiw" -> "--wiw-outer"
                    "mim" -> "--mim-outer"
                    else -> "--peer"
                }
                addAll(listOf(flag, endpoint.trim()))
            }
            if (apiAddress.isNotBlank()) addAll(listOf("--api-address", apiAddress.trim()))
            if (apiHost.isNotBlank()) {
                // The account API's HTTP host and authenticated TLS name must agree.
                addAll(listOf("--api-host", apiHost))
            }
            if (apiSni.isNotBlank() || apiHost.isNotBlank()) {
                addAll(listOf("--api-sni", apiSni.ifBlank { apiHost }))
                if (apiHost.isBlank()) addAll(listOf("--api-host", apiSni))
            }
            val masque = carrier !in listOf("wireguard", "wiw")
            if (fragment && carrier in listOf("h2", "gool", "mim")) {
                add("--fragment")
                if (fragmentSize.isNotBlank()) addAll(listOf("--fragment-size", fragmentSize.trim()))
                if (fragmentDelay.isNotBlank()) addAll(listOf("--fragment-delay", fragmentDelay.trim()))
            }
            if (ech && masque) addAll(listOf("--ech", "auto"))
            if (masque) addAll(AetherTlsProfiles.arguments(fingerprint))
            if (endpoint.isBlank() && carrier in listOf("wiw", "mim")) add(if (carrier == "wiw") "--wiw-scan" else "--mim-scan")
            // Aether 2.5: openers on every HTTP/3 flow (Iran drops unknown UDP flows), the HTTP/3 handshake through Psiphon
            // abroad, and gool's NAT64 exit. The Psiphon program itself is added by AetherSidecar.
            if (carrier == "h3") addAll(listOf("--opener", opener))
            viaRegion(carrier)?.let { addAll(listOf("--handshake-via", it)) }
            if (carrier == "gool") addAll(listOf("--nat64", nat64))
        }
    }

    /** The region the HTTP/3 handshake goes through ([handshakeVia] set to a region), or null. Pure. */
    fun viaRegion(carrier: String): String? = handshakeVia.takeIf { carrier == "h3" && it in VIA_REGIONS }

    /** Engine environment for the WireGuard MTU, only for carriers that use it and only when set. */
    fun environment(carrier: String): Map<String, String> =
        if (carrier in listOf("wireguard", "wiw") && mtu.isNotBlank() && validMtu(mtu)) mapOf(MTU_ENV to mtu.trim()) else emptyMap()

    companion object {
        /** Accepted WireGuard MTUs. Below 1180 IPv6 inside the tunnel breaks; above 1420 nothing is gained. */
        val MTU_RANGE = 1180..1420
        /** The automatic retry value: middle of the 1180–1220 band that survives Iranian mobile carriers. */
        const val MTU_RETRY = 1200
        const val MTU_ENV = "AETHER_WG_MTU"
        /**
         * Written next to the fingerprint since Auto exists. A saved "chrome" without it is the old default, not a
         * choice (the Irancell attempt already replaced it with Firefox), so it reads back as Auto.
         */
        const val FINGERPRINT_CHOSEN = "fingerprintChosen"
        fun readFingerprint(json: JSONObject): String {
            val saved = json.optString("fingerprint", AetherTlsProfiles.AUTO).ifBlank { AetherTlsProfiles.AUTO }
            return if (saved == "chrome" && !json.optBoolean(FINGERPRINT_CHOSEN)) AetherTlsProfiles.AUTO else saved
        }
        /**
         * A relay address as the engine accepts it (scripts/connections/aether/maximus_api_lane.rs parse_relay):
         * https://name[:443][/plain-path], a DNS name host, no credentials, query or "..". Blank is valid (no relay).
         */
        fun validRelay(value: String): Boolean {
            val text = value.trim()
            if (text.isEmpty()) return true
            if (!text.startsWith("https://") || text.length > 300) return false
            val rest = text.removePrefix("https://")
            val authority = rest.substringBefore('/')
            val path = if (rest.contains('/')) "/" + rest.substringAfter('/') else "/"
            val host = when {
                !authority.contains(':') -> authority
                authority.substringAfterLast(':') == "443" -> authority.substringBeforeLast(':')
                else -> return false
            }.lowercase()
            val labels = host.split('.')
            val labelOk = { l: String -> l.isNotEmpty() && l.length <= 63 && !l.startsWith('-') && !l.endsWith('-') &&
                l.all { it in 'a'..'z' || it in '0'..'9' || it == '-' } }
            if (host.length > 253 || labels.size < 2 || !labels.all(labelOk) || labels.last().all { it in '0'..'9' }) return false
            return path.length <= 256 && !path.contains("..") &&
                path.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "/-_.~" }
        }
        fun validMtu(value: String): Boolean = value.isBlank() ||
            (value.trim().all { it in '0'..'9' } && value.trim().length <= 4 && value.trim().toInt() in MTU_RANGE)
        val apiRoutes = listOf("auto", "native", "oob")
        val relayModes = listOf("off", "chain", "reverse", "only")
        val openers = listOf("auto", "stun", "quic-v2", "off")
        /** Regions where `--handshake-via` starts Psiphon. From Iran WARP lands on FRA, which DE reaches (Aether docs). */
        val VIA_REGIONS = listOf("DE", "NL", "GB", "FI", "US")
        /** The region the automatic ladder's handshake-via fallback uses. */
        const val VIA_DEFAULT_REGION = "DE"
        val handshakeVias = listOf("auto", "off") + VIA_REGIONS
        val nat64s = listOf("off", "auto", "NL", "GB", "FI", "US")
        val keyKinds = listOf("all", "wg", "masque", "gool-classic", "mim", "gool")
        val scans = listOf("turbo", "balanced", "thorough", "verified", "ironclad")
        val noises = listOf("auto", "off", "light", "firewall", "balanced", "gfw", "aggressive")
        val apiHosts = listOf("", "api.devices.cloudflare.com", "api.cloudflareclient.com")
        fun read(json: JSONObject) = AetherSettings(
            json.optString("scan", "balanced"), json.optString("noize", "auto"),
            json.optString("endpoint"), json.optString("apiAddress"), json.optString("apiHost"),
            json.optString("fragmentSize"), json.optString("fragmentDelay"), json.optBoolean("ech"),
            json.optString("apiSni"), readFingerprint(json), json.optString("alias"),
            json.optString("exitNode"), json.optString("exitFinalMask"), json.optString("exitDialMode"),
            json.optString("tor", "off"), json.optString("psiphon", "off"), json.optString("apiRoute", "auto"),
            json.optString("mtu"), json.optString("apiRelay"), json.optString("opener", "auto").ifBlank { "auto" },
            json.optString("handshakeVia", "auto").ifBlank { "auto" }, json.optString("nat64", "off").ifBlank { "off" })

        private fun range(value: String, bounds: IntRange): Boolean {
            if (value.isBlank()) return true
            val parts = value.trim().split('-')
            if (parts.size !in 1..2) return false
            val numbers = parts.map { part ->
                if (part.isEmpty() || !part.all { it in '0'..'9' }) return false
                part.toIntOrNull()?.takeIf { it in bounds } ?: return false
            }
            return numbers.first() <= numbers.last()
        }
        private fun ip(value: String): Boolean {
            if (value.contains(':')) return value.matches(Regex("[0-9a-fA-F:]+")) &&
                runCatching { InetAddress.getByName(value) is Inet6Address }.getOrDefault(false)
            val parts = value.split('.')
            return parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.length <= 3 &&
                p.all { it in '0'..'9' } && (p.toIntOrNull() ?: 256) in 0..255 }
        }
        private fun socketAddress(value: String): Boolean {
            val text = value.trim()
            val host = if (text.startsWith("[")) text.substringAfter('[').substringBefore(']')
                else text.substringBeforeLast(':', "")
            if (text.startsWith("[") && !text.matches(Regex("\\[[0-9a-fA-F:]+\\]:[0-9]{1,5}"))) return false
            if (!text.startsWith("[") && host.contains(':')) return false
            val portText = text.substringAfterLast(':', "")
            if (portText.length !in 1..5 || !portText.all { it in '0'..'9' }) return false
            val port = portText.toIntOrNull()
            return ip(host) && port != null && port in 1..65535
        }
    }
}
