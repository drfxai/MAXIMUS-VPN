package com.example.vpn.engine

import android.util.Base64
import com.example.core.AppResult
import com.example.data.model.CanonicalFingerprint
import com.example.data.model.EngineType
import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.UniversalImportResult
import com.example.data.model.VlessProfile
import com.example.mihomo.MihomoParser
import com.example.vless.VlessParser
import com.example.xray.XrayConfigParser
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID

object UniversalImportEngine {

    /**
     * Imports a single string or multi-line configuration text (or raw file content).
     */
    fun importText(rawText: String, sourceFileName: String? = null, sourceSubscriptionUrl: String? = null): UniversalImportResult {
        return importMultipleSources(listOf(ImportSource(rawText, sourceFileName, sourceSubscriptionUrl)))
    }

    data class ImportSource(
        val content: String,
        val fileName: String? = null,
        val subscriptionUrl: String? = null
    )

    /**
     * Imports multiple files, URLs, or strings simultaneously, performing parsing,
     * normalization, protocol breakdown, and canonical fingerprint deduplication.
     */
    fun importMultipleSources(sources: List<ImportSource>): UniversalImportResult {
        var totalConfigsFound = 0
        var vlessCount = 0
        var vmessCount = 0
        var trojanCount = 0
        var hysteria2Count = 0
        var tuicCount = 0
        var shadowsocksCount = 0
        var socks5Count = 0
        var httpCount = 0
        var invalidCount = 0
        var unsupportedCount = 0

        val seenFingerprints = mutableSetOf<String>()
        val validProfiles = mutableListOf<VlessProfile>()
        val duplicateProfiles = mutableListOf<VlessProfile>()
        val invalidEntries = mutableListOf<String>()
        val invalidReasons = mutableListOf<String>()

        for (source in sources) {
            val content = source.content.trim()
            if (content.isBlank()) continue

            val rawProfiles = parseRawSource(content, source.fileName, source.subscriptionUrl)
            totalConfigsFound += rawProfiles.size

            for (parsedItem in rawProfiles) {
                when (parsedItem) {
                    is ParsedItem.Success -> {
                        val profile = parsedItem.profile
                        when (profile.protocolType) {
                            ProtocolType.VLESS -> vlessCount++
                            ProtocolType.VMESS -> vmessCount++
                            ProtocolType.TROJAN -> trojanCount++
                            ProtocolType.HYSTERIA2 -> hysteria2Count++
                            ProtocolType.TUIC -> tuicCount++
                            ProtocolType.SHADOWSOCKS -> shadowsocksCount++
                            ProtocolType.SOCKS5 -> socks5Count++
                            ProtocolType.HTTP -> httpCount++
                            ProtocolType.WIREGUARD, ProtocolType.MIXED -> {}
                        }

                        val fp = if (profile.canonicalFingerprint.isNotBlank()) {
                            profile.canonicalFingerprint
                        } else {
                            CanonicalFingerprint.computeFromProfile(profile)
                        }

                        val normalized = profile.copy(
                            canonicalFingerprint = fp,
                            sourceFile = source.fileName,
                            sourceSubscription = source.subscriptionUrl
                        )

                        if (seenFingerprints.contains(fp)) {
                            duplicateProfiles.add(normalized)
                        } else {
                            seenFingerprints.add(fp)
                            validProfiles.add(normalized)
                        }
                    }
                    is ParsedItem.Invalid -> {
                        invalidCount++
                        invalidEntries.add("${parsedItem.reason}: ${parsedItem.rawSnippet}")
                        invalidReasons.add(parsedItem.reason)
                    }
                    is ParsedItem.Unsupported -> {
                        unsupportedCount++
                        invalidEntries.add("${parsedItem.reason}: ${parsedItem.rawSnippet}")
                        invalidReasons.add(parsedItem.reason)
                    }
                }
            }
        }

        return UniversalImportResult(
            filesProcessed = sources.size,
            configurationsFound = totalConfigsFound,
            vlessCount = vlessCount,
            vmessCount = vmessCount,
            trojanCount = trojanCount,
            hysteria2Count = hysteria2Count,
            tuicCount = tuicCount,
            shadowsocksCount = shadowsocksCount,
            socks5Count = socks5Count,
            httpCount = httpCount,
            validCount = validProfiles.size,
            duplicateCount = duplicateProfiles.size,
            invalidCount = invalidCount,
            unsupportedCount = unsupportedCount,
            validProfiles = validProfiles,
            duplicateProfiles = duplicateProfiles,
            invalidEntries = invalidEntries,
            invalidReasons = invalidReasons
        )
    }

    sealed class ParsedItem {
        data class Success(val profile: VlessProfile) : ParsedItem()
        data class Invalid(val rawSnippet: String, val reason: String) : ParsedItem()
        data class Unsupported(val rawSnippet: String, val reason: String = "Unsupported protocol/format") : ParsedItem()
    }

    private fun parseRawSource(rawContent: String, fileName: String?, subUrl: String?): List<ParsedItem> {
        val trimmed = rawContent.trim()

        // One WhiteDNS share link can be line-wrapped by a clipboard or chat client.
        // Do not combine separate links or interpret decoded JSON as an Xray config.
        if ((trimmed.startsWith("cottendns://", true) || trimmed.startsWith("soar://", true) || trimmed.startsWith("masterdns://", true)) &&
            trimmed.substringAfter("://").all { it.isWhitespace() || it.code < 128 && (it.isLetterOrDigit() || it in "-_/+=") }) {
            return listOf(parseSingleUri(trimmed.filterNot { it.isWhitespace() }, fileName, subUrl))
        }

        // Unbar / Soar: one unbar:// link (possibly line-wrapped), or an Unbar config object / subscription array.
        if (trimmed.startsWith("unbar://", true) && trimmed.lines().count { it.isNotBlank() } == 1) {
            return listOf(parseSingleUri(trimmed, fileName, subUrl))
        }
        if ((trimmed.startsWith("{") || trimmed.startsWith("[")) && com.example.vpn.sidecar.UnbarLinks.isConfigJson(trimmed)) {
            return try {
                com.example.vpn.sidecar.UnbarLinks.parseSubscription(trimmed).map {
                    ParsedItem.Success(it.copy(sourceFile = fileName, sourceSubscription = subUrl))
                }
            } catch (e: Exception) {
                listOf(ParsedItem.Invalid("Unbar config [redacted]", e.message ?: "Invalid Unbar config"))
            }
        }

        // 1. Check if Base64 encoded subscription/bundle (single-line or multi-line MIME base64)
        val compactBase64 = trimmed.filterNot { it.isWhitespace() }
        if (!trimmed.startsWith("{") && !trimmed.startsWith("proxies:") && !trimmed.startsWith("vless://") && isLikelyBase64(compactBase64)) {
            val decoded = decodeBase64Safe(compactBase64)
            if (decoded != null && decoded.isNotBlank() && decoded != trimmed &&
                (decoded.contains("://") || decoded.startsWith("{") || decoded.startsWith("[") || decoded.contains("proxies:"))) {
                return parseRawSource(decoded, fileName, subUrl)
            }
        }

        // 2. WireGuard / AmneziaWG .conf file
        if (WireGuardConf.looksLikeConf(trimmed)) {
            return listOf(parseWireGuardConf(trimmed, fileName, subUrl))
        }

        // Hiddify Full Xray subscriptions are arrays of complete configurations, not URI lines.
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            return try {
                val configs = org.json.JSONArray(trimmed)
                require(configs.length() <= 500) { "Too many JSON configurations (maximum 500)" }
                (0 until configs.length()).flatMap { i ->
                    val config = configs.optJSONObject(i)
                    if (config == null) listOf(ParsedItem.Invalid("JSON item $i [redacted]", "Expected a configuration object"))
                    else {
                        val parsed = parseJsonConfig(config.toString(), fileName, subUrl)
                        // Keep the complete Xray route, not flattened outbounds that can drop chain hops
                        // or transport fields. Distinct full configurations need distinct identities.
                        val complete = parsed.filterIsInstance<ParsedItem.Success>().filter { it.profile.rawConfig.isNotBlank() }
                        if (complete.isEmpty()) parsed else complete.map { item ->
                            val digest = java.security.MessageDigest.getInstance("SHA-256")
                                .digest(item.profile.rawConfig.toByteArray(Charsets.UTF_8))
                                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                            ParsedItem.Success(item.profile.copy(canonicalFingerprint = "xray-json:$digest"))
                        }
                    }
                }
            } catch (_: Exception) {
                listOf(ParsedItem.Invalid("JSON subscription [redacted]", "Invalid or oversized JSON configuration array"))
            }
        }

        // 3. Check if JSON (Xray or Sing-box)
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            return parseJsonConfig(trimmed, fileName, subUrl)
        }

        // 4. Check if YAML (Mihomo / Clash)
        if (trimmed.contains("proxies:") || trimmed.contains("proxy-groups:") || trimmed.contains("mixed-port:")) {
            return parseYamlConfig(trimmed, subUrl)
        }

        // 5. Line-by-line URI parsing (VLESS, VMess, Trojan, SS, HY2, TUIC, SOCKS5, HTTP)
        val lines = trimmed.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("//") && !it.startsWith("#") }

        val items = mutableListOf<ParsedItem>()
        for (line in lines) {
            items.add(parseSingleUri(line, fileName, subUrl))
        }
        return items
    }

    private fun parseSingleUri(uriString: String, fileName: String?, subUrl: String?): ParsedItem {
        val lower = uriString.lowercase()
        // A {{uuid}}/{{pass}} placeholder the server never filled: name that cause for every scheme.
        if (lower.contains("://") && VlessParser.isUnfilledTemplate(uriString.substringBefore('#'))) {
            return ParsedItem.Invalid(uriString.take(60), VlessParser.UNFILLED_TEMPLATE)
        }
        return when {
            lower.startsWith("vless://") -> {
                when (val res = VlessParser.parse(uriString)) {
                    is AppResult.Success -> ParsedItem.Success(res.data.copy(sourceFile = fileName, sourceSubscription = subUrl))
                    is AppResult.Error -> ParsedItem.Invalid(uriString.take(60), res.userFriendlyMessage)
                }
            }
            lower.startsWith(com.example.vpn.share.ShareCode.PREFIX) -> {
                com.example.vpn.share.ShareCode.decode(uriString)
                    ?.let { ParsedItem.Success(it.profile.copy(sourceFile = fileName, sourceSubscription = subUrl)) }
                    ?: ParsedItem.Invalid(uriString.take(60), "Damaged MAXIMUS share code")
            }
            lower.startsWith("vmess://") -> {
                parseVmessUri(uriString, fileName, subUrl)
            }
            lower.startsWith("trojan://") -> {
                parseTrojanUri(uriString, fileName, subUrl)
            }
            lower.startsWith("ss://") -> {
                parseShadowsocksUri(uriString, fileName, subUrl)
            }
            lower.startsWith("hysteria2://") || lower.startsWith("hy2://") -> {
                parseHysteria2Uri(uriString, fileName, subUrl)
            }
            lower.startsWith("obfs4 ") || lower.startsWith("webtunnel ") || lower.startsWith("snowflake ") ||
                lower.startsWith("meek_lite ") || lower.startsWith("bridge ") -> {
                // A Tor bridge line, as bridges.torproject.org and @GetBridgesBot hand them out.
                val profile = com.example.vpn.sidecar.TorSidecar.profile(uriString)
                when (val problem = com.example.vpn.sidecar.TorSidecar.problemOf(profile)) {
                    null -> ParsedItem.Success(profile.copy(sourceFile = fileName, sourceSubscription = subUrl))
                    else -> ParsedItem.Invalid(uriString.take(60), problem)
                }
            }
            lower.startsWith("soar://") -> try {
                // The app's WhiteDNS soar:// link (UnbarLinks hands it to WhiteDnsProfileLinks; no resolvers = defaults).
                ParsedItem.Success(com.example.vpn.sidecar.UnbarLinks.parse(uriString)
                    .copy(sourceFile = fileName, sourceSubscription = subUrl))
            } catch (_: Exception) {
                ParsedItem.Invalid("DNS profile [redacted]", "Invalid or unsupported WhiteDNS profile")
            }
            lower.startsWith("cottendns://") || lower.startsWith("masterdns://") -> try {
                ParsedItem.Success(com.example.vpn.sidecar.WhiteDnsProfileLinks.parse(uriString)
                    .copy(sourceFile = fileName, sourceSubscription = subUrl))
            } catch (_: Exception) {
                ParsedItem.Invalid("DNS profile [redacted]", "Invalid or unsupported WhiteDNS profile")
            }
            lower.startsWith("unbar://") -> try {
                // Unbar's Soar DNS-tunnel config (unbar://<base64url JSON>, unbar://import?data=, unbar://<zone>?pubkey=).
                ParsedItem.Success(com.example.vpn.sidecar.UnbarLinks.parse(uriString)
                    .copy(sourceFile = fileName, sourceSubscription = subUrl))
            } catch (e: Exception) {
                ParsedItem.Invalid("unbar://[redacted]", e.message ?: "Invalid Unbar link")
            }
            lower.startsWith("vaydns://") -> try {
                // VayDNS native-format DNS tunnel (many resolvers at once, TCP/53 fallback).
                ParsedItem.Success(com.example.vpn.sidecar.VaydnsSidecar.parse(uriString)
                    .copy(sourceFile = fileName, sourceSubscription = subUrl))
            } catch (e: IllegalArgumentException) {
                ParsedItem.Invalid("vaydns://[redacted]", e.message ?: "Invalid VayDNS link")
            }
            lower.startsWith("maximus-cotten://") -> try {
                ParsedItem.Success(com.example.vpn.sidecar.CottenDnsSidecar.parse(uriString)
                    .copy(sourceFile = fileName, sourceSubscription = subUrl))
            } catch (e: IllegalArgumentException) {
                // Do not echo a credential-bearing input URI on an invalid import.
                ParsedItem.Invalid("maximus-cotten://[redacted]", "Invalid MAXIMUS CottenDNS link")
            }
            lower.startsWith("dnstt://") -> try {
                // A DNS tunnel for near-total blackouts, run by the dnstt engine program.
                ParsedItem.Success(com.example.vpn.sidecar.DnsttSidecar.parse(uriString)
                    .copy(sourceFile = fileName, sourceSubscription = subUrl))
            } catch (e: IllegalArgumentException) {
                // Do not echo a credential-bearing input URI on an invalid import.
                ParsedItem.Invalid("dnstt://[redacted]", e.message ?: "Invalid DNS tunnel link")
            }
            lower.startsWith("slipstream://") -> try {
                // A QUIC-over-DNS tunnel (slipstream engine program) for the same near-total blackouts.
                ParsedItem.Success(com.example.vpn.sidecar.SlipstreamSidecar.parse(uriString)
                    .copy(sourceFile = fileName, sourceSubscription = subUrl))
            } catch (e: IllegalArgumentException) {
                ParsedItem.Invalid(uriString.take(60), e.message ?: "Invalid Slipstream link")
            }
            lower.startsWith("tuic://") -> {
                // Xray has no TUIC client; these run on the Mihomo engine.
                parseTuicUri(uriString, fileName, subUrl)
            }
            lower.startsWith("wireguard://") || lower.startsWith("wg://") -> {
                parseWireGuardUri(uriString, fileName, subUrl)
            }
            lower.startsWith("socks5://") || lower.startsWith("socks://") -> {
                parseSocks5Uri(uriString, fileName, subUrl)
            }
            lower.startsWith("http://") || lower.startsWith("https://") -> {
                // If it's a proxy link
                if (uriString.contains("@") && !uriString.contains(" ")) {
                    parseHttpProxyUri(uriString, fileName, subUrl)
                } else {
                    ParsedItem.Invalid(uriString.take(60), "HTTP URL is a subscription endpoint or web link")
                }
            }
            else -> {
                ParsedItem.Unsupported(uriString.take(60))
            }
        }
    }

    fun parseVmessUri(uriString: String, fileName: String? = null, subUrl: String? = null): ParsedItem {
        return try {
            val base64Data = uriString.substringAfter("vmess://").trim()
            val decodedJson = decodeBase64Safe(base64Data)
                ?: return ParsedItem.Invalid(uriString.take(60), "Invalid VMess Base64 encoding")

            val json = JSONObject(decodedJson)
            val add = json.optString("add")
            val port = json.optInt("port", 443)
            val id = json.optString("id")
            val aid = json.optInt("aid", 0)
            val net = json.optString("net", "tcp")
            val type = json.optString("type", "none")
            val host = json.optString("host", "")
            val path = json.optString("path", "")
            val tls = json.optString("tls", "")
            val sni = json.optString("sni", host)
            val ps = json.optString("ps", "VMess-$add")

            if (add.isBlank() || id.isBlank() || port <= 0) {
                return ParsedItem.Invalid(uriString.take(60), "VMess missing server or UUID")
            }

            val profile = VlessProfile(
                id = UUID.randomUUID().toString(),
                name = ps,
                address = add,
                port = port,
                uuid = id,
                encryption = "auto",
                transport = net.lowercase(),
                security = if (tls.equals("tls", ignoreCase = true)) "tls" else "none",
                sni = sni,
                host = host,
                path = path,
                headerType = type,
                profileType = ProfileType.VLESS,
                protocolType = ProtocolType.VMESS,
                engineType = EngineType.XRAY,
                sourceFile = fileName,
                sourceSubscription = subUrl,
                nodeCount = 1
            )
            ParsedItem.Success(vmessExtras(profile, json))
        } catch (e: Exception) {
            ParsedItem.Invalid(uriString.take(60), "Failed to parse VMess JSON: ${e.message}")
        }
    }

    /**
     * The TLS and dial keys a VMess JSON link may carry besides the classic ones: `fp`, `alpn` (v2rayN), and the
     * PattN (patterniha) keys `cs`, `vcn`, `pcs`, `cp`, `esr`, `dialMode`, `tut`, kept as the same fields a
     * vless:// link with those query keys gets ([ProfileExtras.pattFromQuery]). Blank or JSON-null values are skipped.
     */
    internal fun vmessExtras(profile: VlessProfile, json: JSONObject): VlessProfile {
        fun text(key: String): String =
            json.opt(key)?.takeIf { it != JSONObject.NULL }?.toString()?.trim().orEmpty()
        val tls = profile.copy(
            fingerprint = text("fp").ifEmpty { profile.fingerprint },
            alpn = text("alpn").ifEmpty { profile.alpn },
            cipherSuites = text("cs").ifEmpty { profile.cipherSuites },
            verifyPeerCertByName = text("vcn").ifEmpty { profile.verifyPeerCertByName },
            pinnedPeerCertSha256 = text("pcs").ifEmpty { profile.pinnedPeerCertSha256 },
        )
        val patt = listOf("dialMode", "tut", "esr", "cp").associateWith { text(it) }.filterValues { it.isNotEmpty() }
        return ProfileExtras.pattFromQuery(tls, patt)
    }

    /**
     * Percent-decodes a link's user info. A literal '+' is part of the password there (BPB, like the
     * WHATWG URL API, leaves it unescaped), so it must not become a space as in form decoding.
     */
    private fun decodeUserInfo(str: String): String = safeDecodeUrl(str.replace("+", "%2B"))

    private fun safeDecodeUrl(str: String?): String {
        if (str.isNullOrBlank()) return ""
        return try {
            URLDecoder.decode(str, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            str
        }
    }

    private data class ParsedUriComponents(
        val scheme: String,
        val userInfo: String,
        val host: String,
        val port: Int,
        val query: String,
        val fragment: String
    )

    private fun extractUriComponents(uriString: String, vararg validSchemes: String): ParsedUriComponents? {
        val trimmed = uriString.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep == -1) return null
        val scheme = trimmed.substring(0, schemeSep).lowercase()
        if (validSchemes.isNotEmpty() && !validSchemes.any { it.equals(scheme, ignoreCase = true) }) {
            return null
        }
        val withoutScheme = trimmed.substring(schemeSep + 3)

        val fragmentIdx = withoutScheme.indexOf('#')
        val beforeFragment = if (fragmentIdx != -1) withoutScheme.substring(0, fragmentIdx) else withoutScheme
        val fragment = if (fragmentIdx != -1) withoutScheme.substring(fragmentIdx + 1) else ""

        val queryIdx = beforeFragment.indexOf('?')
        val mainPart = if (queryIdx != -1) beforeFragment.substring(0, queryIdx) else beforeFragment
        val queryString = if (queryIdx != -1) beforeFragment.substring(queryIdx + 1) else ""

        // The last '@' ends the user part: passwords in shared links often contain a raw '@'.
        val atIdx = mainPart.lastIndexOf('@')
        val userInfo = if (atIdx != -1) mainPart.substring(0, atIdx) else ""
        // "host:443/" (a slash before the query) carries no path for these links.
        val hostPort = (if (atIdx != -1) mainPart.substring(atIdx + 1) else mainPart).substringBefore('/')

        val host: String
        val port: Int
        if (hostPort.startsWith("[")) {
            val closing = hostPort.indexOf(']')
            if (closing == -1) return null
            host = hostPort.substring(1, closing)
            val after = hostPort.substring(closing + 1)
            val colon = after.indexOf(':')
            port = if (colon != -1) after.substring(colon + 1).toIntOrNull() ?: -1 else -1
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon != -1) {
                host = hostPort.substring(0, colon)
                port = hostPort.substring(colon + 1).toIntOrNull() ?: -1
            } else {
                host = hostPort
                port = -1
            }
        }
        return ParsedUriComponents(scheme, userInfo, host, port, queryString, fragment)
    }

    fun parseTrojanUri(uriString: String, fileName: String? = null, subUrl: String? = null): ParsedItem {
        return try {
            val comp = extractUriComponents(uriString, "trojan")
                ?: return ParsedItem.Invalid(uriString.take(60), "Malformed Trojan URI structure")
            val password = decodeUserInfo(comp.userInfo)
            if (password.isBlank() || comp.host.isBlank()) {
                return ParsedItem.Invalid(uriString.take(60), "Trojan link missing password or host")
            }
            val name = if (comp.fragment.isNotBlank()) {
                safeDecodeUrl(comp.fragment)
            } else "Trojan-${comp.host}"

            val params = parseQueryParams(comp.query)
            val sni = params["sni"] ?: params["peer"] ?: comp.host
            val transport = params["type"] ?: "tcp"
            val security = params["security"] ?: "tls"
            val path = params["path"] ?: ""
            val alpn = params["alpn"] ?: ""

            val profile = VlessProfile(
                id = UUID.randomUUID().toString(),
                name = name,
                address = comp.host,
                port = if (comp.port in 1..65535) comp.port else 443,
                uuid = password,
                encryption = "none",
                transport = transport,
                security = security,
                sni = sni,
                path = path,
                host = params["host"] ?: sni,
                alpn = alpn,
                serviceName = params["serviceName"].orEmpty(),
                fingerprint = params["fp"].orEmpty(),
                publicKey = params["pbk"].orEmpty(),
                shortId = params["sid"].orEmpty(),
                spiderX = params["spx"].orEmpty(),
                headerType = params["headerType"].orEmpty(),
                pinnedPeerCertSha256 = params["pcs"].orEmpty(),
                echConfigList = params["ech"].orEmpty(),
                profileType = ProfileType.VLESS,
                protocolType = ProtocolType.TROJAN,
                engineType = EngineType.XRAY,
                sourceFile = fileName,
                sourceSubscription = subUrl,
                nodeCount = 1
            ).let { ProfileExtras.fromQuery(it, params) }
            ParsedItem.Success(profile)
        } catch (e: Exception) {
            ParsedItem.Invalid(uriString.take(60), "Malformed Trojan link: ${e.message}")
        }
    }

    private fun parseHostPort(rawHostPort: String, defaultPort: Int = 8388): Pair<String, Int> {
        val trimmed = rawHostPort.trim()
        if (trimmed.startsWith("[")) {
            val closing = trimmed.indexOf(']')
            if (closing != -1) {
                val host = trimmed.substring(1, closing)
                val after = trimmed.substring(closing + 1)
                val colon = after.indexOf(':')
                val port = if (colon != -1) after.substring(colon + 1).toIntOrNull() ?: defaultPort else defaultPort
                return Pair(host, port)
            }
        }
        val colon = trimmed.lastIndexOf(':')
        return if (colon != -1) {
            val host = trimmed.substring(0, colon)
            val port = trimmed.substring(colon + 1).toIntOrNull() ?: defaultPort
            Pair(host, port)
        } else {
            Pair(trimmed, defaultPort)
        }
    }

    fun parseShadowsocksUri(uriString: String, fileName: String? = null, subUrl: String? = null): ParsedItem {
        return try {
            val withoutScheme = uriString.substringAfter("ss://").trim()
            val fragmentIdx = withoutScheme.indexOf('#')
            val name = if (fragmentIdx != -1) {
                safeDecodeUrl(withoutScheme.substring(fragmentIdx + 1))
            } else "Shadowsocks"

            val mainPart = if (fragmentIdx != -1) withoutScheme.substring(0, fragmentIdx) else withoutScheme

            var method = "aes-128-gcm"
            var password = ""
            var host = ""
            var port = 8388

            if (mainPart.contains("@")) {
                val userAndServer = mainPart.split("@", limit = 2)
                var userInfo = userAndServer[0]
                val decodedUser = decodeBase64Safe(userInfo)
                if (decodedUser != null && decodedUser.contains(":")) {
                    userInfo = decodedUser
                }
                val uParts = userInfo.split(":", limit = 2)
                method = uParts[0]
                password = if (uParts.size > 1) uParts[1] else ""

                val hostPort = userAndServer[1].substringBefore("?")
                val (parsedHost, parsedPort) = parseHostPort(hostPort, 8388)
                host = parsedHost
                port = parsedPort
            } else {
                val decoded = decodeBase64Safe(mainPart)
                    ?: return ParsedItem.Invalid(uriString.take(60), "Invalid Shadowsocks Base64 encoding")
                val atIdx = decoded.indexOf("@")
                if (atIdx != -1) {
                    val uParts = decoded.substring(0, atIdx).split(":", limit = 2)
                    method = uParts[0]
                    password = if (uParts.size > 1) uParts[1] else ""
                    val (parsedHost, parsedPort) = parseHostPort(decoded.substring(atIdx + 1), 8388)
                    host = parsedHost
                    port = parsedPort
                } else {
                    return ParsedItem.Invalid(uriString.take(60), "Malformed Shadowsocks payload")
                }
            }

            if (host.isBlank() || password.isBlank()) {
                return ParsedItem.Invalid(uriString.take(60), "Shadowsocks missing host or password")
            }

            val profile = VlessProfile(
                id = UUID.randomUUID().toString(),
                name = name.ifBlank { "SS-$host" },
                address = host,
                port = port,
                uuid = password,
                encryption = method,
                transport = "tcp",
                security = "none",
                profileType = ProfileType.VLESS,
                protocolType = ProtocolType.SHADOWSOCKS,
                engineType = EngineType.XRAY,
                sourceFile = fileName,
                sourceSubscription = subUrl,
                nodeCount = 1
            )
            ParsedItem.Success(profile)
        } catch (e: Exception) {
            ParsedItem.Invalid(uriString.take(60), "Failed to parse Shadowsocks link: ${e.message}")
        }
    }

    fun parseHysteria2Uri(uriString: String, fileName: String? = null, subUrl: String? = null): ParsedItem = try {
        ParsedItem.Success(ProtocolLinks.parseHysteria2(uriString).copy(sourceFile = fileName, sourceSubscription = subUrl))
    } catch (e: Exception) {
        ParsedItem.Invalid(uriString.take(60), "Failed to parse Hysteria2 link: ${e.message}")
    }

    fun parseWireGuardUri(uriString: String, fileName: String? = null, subUrl: String? = null): ParsedItem = try {
        ParsedItem.Success(ProtocolLinks.parseWireGuard(uriString).copy(sourceFile = fileName, sourceSubscription = subUrl))
    } catch (e: Exception) {
        ParsedItem.Invalid(uriString.take(60), "Failed to parse WireGuard link: ${e.message}")
    }


    fun parseWireGuardConf(text: String, fileName: String? = null, subUrl: String? = null): ParsedItem = try {
        val name = fileName?.substringAfterLast('/')?.removeSuffix(".conf")
        ParsedItem.Success(WireGuardConf.parse(text, name).copy(sourceFile = fileName, sourceSubscription = subUrl))
    } catch (e: WireGuardConf.Unsupported) {
        ParsedItem.Unsupported(text.lineSequence().firstOrNull().orEmpty().take(60), e.message.orEmpty())
    } catch (e: Exception) {
        ParsedItem.Invalid(text.take(60), "Failed to parse WireGuard file: ${e.message}")
    }

    fun parseTuicUri(uriString: String, fileName: String? = null, subUrl: String? = null): ParsedItem {
        return try {
            val comp = extractUriComponents(uriString, "tuic")
                ?: return ParsedItem.Invalid(uriString.take(60), "Malformed TUIC URI structure")
            val auth = comp.userInfo
            if (comp.host.isBlank()) {
                return ParsedItem.Invalid(uriString.take(60), "TUIC link missing host")
            }
            val name = if (comp.fragment.isNotBlank()) {
                safeDecodeUrl(comp.fragment)
            } else "TUIC-${comp.host}"

            val params = parseQueryParams(comp.query)
            val port = if (comp.port in 1..65535) comp.port else 443
            val proxy = com.example.vpn.sidecar.MihomoSidecar.fromTuicLink(safeDecodeUrl(auth), comp.host, port, params, name)
            val profile = com.example.vpn.sidecar.MihomoSidecar.profile(proxy, sourceUrl = subUrl, sourceFile = fileName)
            ParsedItem.Success(profile)
        } catch (e: Exception) {
            ParsedItem.Invalid(uriString.take(60), "Failed to parse TUIC link: ${e.message}")
        }
    }

    fun parseSocks5Uri(uriString: String, fileName: String? = null, subUrl: String? = null): ParsedItem {
        return try {
            val comp = extractUriComponents(uriString, "socks5", "socks")
                ?: return ParsedItem.Invalid(uriString.take(60), "Malformed SOCKS5 URI structure")
            if (comp.host.isBlank()) {
                return ParsedItem.Invalid(uriString.take(60), "SOCKS5 link missing host")
            }
            val name = if (comp.fragment.isNotBlank()) {
                safeDecodeUrl(comp.fragment)
            } else "SOCKS5-${comp.host}"

            val profile = VlessProfile(
                id = UUID.randomUUID().toString(),
                name = name,
                address = comp.host,
                port = if (comp.port in 1..65535) comp.port else 1080,
                uuid = comp.userInfo,
                encryption = "none",
                transport = "tcp",
                security = "none",
                profileType = ProfileType.VLESS,
                protocolType = ProtocolType.SOCKS5,
                engineType = EngineType.XRAY,
                sourceFile = fileName,
                sourceSubscription = subUrl,
                nodeCount = 1
            )
            ParsedItem.Success(profile)
        } catch (e: Exception) {
            ParsedItem.Invalid(uriString.take(60), "Failed to parse SOCKS5 link: ${e.message}")
        }
    }

    fun parseHttpProxyUri(uriString: String, fileName: String? = null, subUrl: String? = null): ParsedItem {
        return try {
            val comp = extractUriComponents(uriString, "http", "https")
                ?: return ParsedItem.Invalid(uriString.take(60), "Malformed HTTP proxy URI structure")
            if (comp.host.isBlank()) {
                return ParsedItem.Invalid(uriString.take(60), "HTTP proxy link missing host")
            }
            val name = if (comp.fragment.isNotBlank()) {
                safeDecodeUrl(comp.fragment)
            } else "HTTP-${comp.host}"

            val profile = VlessProfile(
                id = UUID.randomUUID().toString(),
                name = name,
                address = comp.host,
                port = if (comp.port in 1..65535) comp.port else 8080,
                uuid = comp.userInfo,
                encryption = "none",
                transport = "tcp",
                security = if (comp.scheme.equals("https", ignoreCase = true)) "tls" else "none",
                profileType = ProfileType.VLESS,
                protocolType = ProtocolType.HTTP,
                engineType = EngineType.XRAY,
                sourceFile = fileName,
                sourceSubscription = subUrl,
                nodeCount = 1
            )
            ParsedItem.Success(profile)
        } catch (e: Exception) {
            ParsedItem.Invalid(uriString.take(60), "Failed to parse HTTP proxy link: ${e.message}")
        }
    }

    private fun parseJsonConfig(jsonStr: String, fileName: String?, subUrl: String?): List<ParsedItem> {
        // XDRIVE (storage transport): kept whole, checked against Xray's VLESS Encryption + Mux rules (XDriveImport).
        when (val xd = XDriveImport.parse(jsonStr, fileName, subUrl)) {
            is XDriveImport.Result.Ok -> return listOf(ParsedItem.Success(xd.profile))
            is XDriveImport.Result.Refused -> return listOf(ParsedItem.Invalid("XDRIVE config [redacted]", xd.reason))
            null -> Unit
        }
        val parsedProfiles = XrayConfigParser.parseJson(jsonStr)
        if (parsedProfiles.isEmpty()) {
            // Check if sing-box JSON format
            return try {
                val json = JSONObject(jsonStr)
                val outbounds = json.optJSONArray("outbounds")
                val items = mutableListOf<ParsedItem>()
                if (outbounds != null) {
                    for (i in 0 until outbounds.length()) {
                        val ob = outbounds.getJSONObject(i)
                        val type = ob.optString("type")
                        val tag = ob.optString("tag", "SingBox Node $i")
                        val server = ob.optString("server")
                        val port = ob.optInt("server_port", 443)
                        val uuid = ob.optString("uuid", ob.optString("password", ""))

                        if (server.isNotBlank() && port > 0) {
                            val protocol = when (type.lowercase()) {
                                "vless" -> ProtocolType.VLESS
                                "vmess" -> ProtocolType.VMESS
                                "trojan" -> ProtocolType.TROJAN
                                "shadowsocks" -> ProtocolType.SHADOWSOCKS
                                "hysteria2" -> ProtocolType.HYSTERIA2
                                "tuic" -> ProtocolType.TUIC
                                else -> ProtocolType.VLESS
                            }
                            items.add(
                                ParsedItem.Success(
                                    VlessProfile(
                                        name = tag,
                                        address = server,
                                        port = port,
                                        uuid = uuid,
                                        profileType = ProfileType.XRAY_JSON,
                                        protocolType = protocol,
                                        engineType = EngineType.XRAY,
                                        rawConfig = ob.toString(),
                                        sourceFile = fileName,
                                        sourceSubscription = subUrl
                                    )
                                )
                            )
                        }
                    }
                }
                if (items.isNotEmpty()) items else listOf(ParsedItem.Invalid(jsonStr.take(60), "No valid outbounds found in JSON"))
            } catch (e: Exception) {
                listOf(ParsedItem.Invalid(jsonStr.take(60), "Invalid Xray/Sing-box JSON format: ${e.message}"))
            }
        }
        return parsedProfiles.map { ParsedItem.Success(it.copy(sourceFile = fileName, sourceSubscription = subUrl)) }
    }

    private fun parseYamlConfig(yamlStr: String, subUrl: String?): List<ParsedItem> {
        val profiles = MihomoParser.toVlessProfiles(yamlStr, subUrl)
        if (profiles.isEmpty()) {
            return listOf(ParsedItem.Invalid(yamlStr.take(60), "No valid proxies found in YAML"))
        }
        return profiles.map { ParsedItem.Success(it) }
    }

    private fun isLikelyBase64(str: String): Boolean {
        if (str.length < 8) return false
        val clean = str.trim()
        val base64Chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=\n\r-_"
        return clean.all { it in base64Chars }
    }

    private fun decodeBase64Safe(input: String): String? {
        // URL_SAFE replaces '+' and '/' in the alphabet, so combining it with DEFAULT rejected
        // standard Base64 (used by most panels, including BPB). Try each alphabet on its own.
        val text = input.trim()
        for (flags in intArrayOf(Base64.DEFAULT, Base64.URL_SAFE)) {
            try {
                return String(Base64.decode(text, flags), StandardCharsets.UTF_8)
            } catch (_: Exception) {
                // try the other alphabet
            }
        }
        return null
    }

    private fun parseQueryParams(query: String?): Map<String, String> {
        if (query.isNullOrBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            val idx = pair.indexOf("=")
            if (idx > 0) {
                val key = safeDecodeUrl(pair.substring(0, idx))
                val value = safeDecodeUrl(pair.substring(idx + 1))
                result[key] = value
            }
        }
        return result
    }
}
