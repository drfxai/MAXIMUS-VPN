package com.example.vless

import com.example.core.AppResult
import com.example.core.VpnException
import com.example.data.model.VlessProfile
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

object VlessValidator {

    private val UUID_HYPHEN_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val UUID_HEX_REGEX = Regex("^[0-9a-fA-F]{32}$")

    /**
     * Validates a VlessProfile thoroughly and throws specific VpnExceptions on violation.
     */
    fun validate(profile: VlessProfile) {
        // Profiles a separate engine program carries, alone or as a chain (Ghost Rider's Psiphon -> Tor),
        // are checked by that engine (RuntimeCapabilities); they have no server address or port of their own.
        if (com.example.vpn.sidecar.Sidecars.isEngineProfile(profile)) return
        if (profile.address.isBlank()) {
            throw VpnException.MissingHost()
        }

        if (profile.port !in 1..65535) {
            throw VpnException.InvalidPort(profile.port)
        }

        if (profile.uuid.isBlank() && profile.protocolType !in listOf(com.example.data.model.ProtocolType.HTTP, com.example.data.model.ProtocolType.SOCKS5)) {
            throw VpnException.MissingUuid()
        }

        if (profile.protocolType == com.example.data.model.ProtocolType.VLESS && !isValidUuid(profile.uuid)) {
            throw VpnException.InvalidUuid(profile.uuid)
        }

        val validTransports = listOf("tcp", "ws", "grpc", "http", "h2", "quic", "kcp", "xhttp", "splithttp", "httpupgrade", "hysteria", "udp")
        if (profile.transport.lowercase() !in validTransports) {
            throw VpnException.UnsupportedTransport(profile.transport)
        }

        // REALITY checks
        if (profile.security.equals("reality", ignoreCase = true)) {
            if (profile.publicKey.isBlank()) {
                throw VpnException.ConfigurationError("REALITY security requires a Public Key (pbk).")
            }
            if (profile.sni.isBlank()) {
                throw VpnException.ConfigurationError("REALITY security requires a Server Name (SNI).")
            }
        }
    }

    fun isValidUuid(uuid: String): Boolean {
        val trimmed = uuid.trim()
        return UUID_HYPHEN_REGEX.matches(trimmed) || UUID_HEX_REGEX.matches(trimmed)
    }
}

data class BatchParseResult(
    val successfulProfiles: List<VlessProfile>,
    val failedEntries: List<FailedEntry>
)

data class FailedEntry(
    val rawLine: String,
    val errorMessage: String
)

object VlessParser {

    /** The reason given for a link whose {{uuid}} / {{pass}} placeholder reached the app unfilled. */
    const val UNFILLED_TEMPLATE =
        "Unfilled VIP template link ({{uuid}}/{{pass}} not replaced by the server; per-account credentials such as VIP_CRED_SECRET are not set)"

    private val TEMPLATE_REGEX = Regex("""\{\{\s*(uuid|pass|password|id)\s*\}\}""", RegexOption.IGNORE_CASE)

    /** True when [text] still holds a {{uuid}}-style placeholder, raw or percent-encoded (%7B%7Buuid%7D%7D). */
    fun isUnfilledTemplate(text: String): Boolean {
        if (TEMPLATE_REGEX.containsMatchIn(text)) return true
        if (!text.contains("%7B", ignoreCase = true)) return false
        return TEMPLATE_REGEX.containsMatchIn(runCatching { URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrDefault(text))
    }

    /**
     * Parses a single VLESS URI string into a VlessProfile.
     */
    fun parse(rawUri: String): AppResult<VlessProfile> {
        val trimmed = rawUri.trim()
        if (!trimmed.startsWith("vless://", ignoreCase = true)) {
            return AppResult.Error(
                VpnException.InvalidVlessUrl("URI must start with 'vless://' scheme."),
                "Invalid link scheme: Must begin with vless://"
            )
        }

        try {
            // Strip vless://
            val withoutScheme = trimmed.substring(8)
            val fragmentIndex = withoutScheme.indexOf('#')
            val beforeFragment = if (fragmentIndex != -1) withoutScheme.substring(0, fragmentIndex) else withoutScheme
            val fragment = if (fragmentIndex != -1) withoutScheme.substring(fragmentIndex + 1) else ""

            val serverName = if (fragment.isNotBlank()) {
                decodeUrl(fragment)
            } else {
                "VLESS Server"
            }

            val queryIndex = beforeFragment.indexOf('?')
            val mainPart = if (queryIndex != -1) beforeFragment.substring(0, queryIndex) else beforeFragment
            val queryString = if (queryIndex != -1) beforeFragment.substring(queryIndex + 1) else ""

            // A server-side template the server never filled ({{uuid}}), raw or percent-encoded: say so, since
            // "invalid UUID" would hide that the fix is on the server (per-account credentials not configured).
            if (isUnfilledTemplate(mainPart)) {
                return AppResult.Error(
                    VpnException.MissingUuid(),
                    UNFILLED_TEMPLATE
                )
            }

            // Main part: uuid@host:port, optionally followed by a path ("host:443/?type=ws", as sing-box,
            // Hiddify and v2rayN exports write it). The path in the authority carries nothing for VLESS.
            val atIndex = mainPart.lastIndexOf('@')
            if (atIndex == -1) {
                return AppResult.Error(
                    VpnException.MissingUuid(),
                    "Invalid VLESS configuration: Missing UUID before '@'."
                )
            }

            val rawUuid = mainPart.substring(0, atIndex).trim()
            val uuid = (if (rawUuid.contains('%')) decodeUrl(rawUuid) else rawUuid).trim()
            val hostPort = mainPart.substring(atIndex + 1).substringBefore('/').trim()
            if (uuid.isNotEmpty() && !VlessValidator.isValidUuid(uuid)) {
                // Name the field and a short, masked preview so a report pinpoints it without leaking the id.
                val preview = if (uuid.length <= 4) "'$uuid'" else "'${uuid.take(4)}…' (${uuid.length} chars)"
                return AppResult.Error(
                    VpnException.InvalidUuid(uuid),
                    "Invalid VLESS configuration: user id $preview is not a UUID"
                )
            }

            val host: String
            val port: Int

            if (hostPort.startsWith("[")) {
                val closingBracket = hostPort.indexOf(']')
                if (closingBracket == -1) {
                    return AppResult.Error(
                        VpnException.InvalidVlessUrl("Malformed bracketed IPv6 address."),
                        "Invalid VLESS configuration: Unclosed IPv6 bracket."
                    )
                }
                host = hostPort.substring(1, closingBracket).trim()
                if (host.isBlank()) {
                    return AppResult.Error(
                        VpnException.MissingHost(),
                        "Invalid VLESS configuration: Empty host address."
                    )
                }
                val afterBracket = hostPort.substring(closingBracket + 1)
                if (afterBracket.isEmpty()) {
                    port = 443
                } else {
                    if (!afterBracket.startsWith(":")) {
                        return AppResult.Error(
                            VpnException.InvalidVlessUrl("Malformed bracketed host address."),
                            "Invalid VLESS configuration: Expected port after IPv6 bracket."
                        )
                    }
                    val portStr = afterBracket.substring(1).trim()
                    port = portStr.toIntOrNull()
                        ?: return AppResult.Error(
                            VpnException.InvalidPort(-1),
                            "Invalid VLESS configuration: Port '$portStr' is not a valid number."
                        )
                }
            } else {
                val lastColon = hostPort.lastIndexOf(':')
                if (hostPort.indexOf(':') != lastColon) {
                    return AppResult.Error(
                        VpnException.InvalidVlessUrl("IPv6 addresses must be enclosed in brackets."),
                        "Invalid VLESS configuration: Bracket IPv6 addresses as [host]."
                    )
                }
                if (lastColon == -1) {
                    host = hostPort.trim()
                    if (host.isBlank()) {
                        return AppResult.Error(
                            VpnException.MissingHost(),
                            "Invalid VLESS configuration: Empty host address."
                        )
                    }
                    port = 443
                } else {
                    host = hostPort.substring(0, lastColon).trim()
                    if (host.isBlank()) {
                        return AppResult.Error(
                            VpnException.MissingHost(),
                            "Invalid VLESS configuration: Empty host address."
                        )
                    }
                    val portStr = hostPort.substring(lastColon + 1).trim()
                    port = portStr.toIntOrNull()
                        ?: return AppResult.Error(
                            VpnException.InvalidPort(-1),
                            "Invalid VLESS configuration: Port '$portStr' is not a valid number."
                        )
                }
            }

            // Parse Query Parameters
            val params = parseQueryParams(queryString)

            val encryption = params["encryption"] ?: "none"
            val transport = params["type"] ?: params["net"] ?: "tcp"
            val security = params["security"] ?: "none"
            val sni = params["sni"] ?: params["serverName"] ?: params["peer"] ?: ""
            val wsHost = params["host"] ?: ""
            val path = params["path"] ?: "/"
            val serviceName = params["serviceName"] ?: params["service_name"] ?: ""
            val flow = params["flow"] ?: ""
            val fingerprint = params["fp"] ?: params["fingerprint"] ?: ""
            val publicKey = params["pbk"] ?: params["publicKey"] ?: params["public_key"] ?: ""
            val shortId = params["sid"] ?: params["shortId"] ?: params["short_id"] ?: ""
            val spiderX = params["spx"] ?: params["spiderX"] ?: ""
            val alpn = params["alpn"] ?: ""
            val headerType = params["headerType"] ?: ""
            val pinnedCert = params["pcs"] ?: ""
            val verifyByName = params["vcn"] ?: ""
            val echConfig = params["ech"] ?: ""

            val effectiveSni = if (sni.isNotBlank()) sni else wsHost
            val effectiveHost = if (wsHost.isNotBlank()) wsHost else effectiveSni

            val profile = VlessProfile(
                name = serverName,
                address = host,
                port = port,
                uuid = uuid,
                encryption = encryption,
                transport = transport.lowercase(),
                security = security.lowercase(),
                sni = effectiveSni,
                host = effectiveHost,
                path = path,
                serviceName = serviceName,
                flow = flow,
                fingerprint = fingerprint,
                publicKey = publicKey,
                shortId = shortId,
                spiderX = spiderX,
                alpn = alpn,
                headerType = headerType,
                pinnedPeerCertSha256 = pinnedCert,
                verifyPeerCertByName = verifyByName,
                echConfigList = echConfig
            ).let { com.example.vpn.engine.ProfileExtras.fromQuery(it, params) }

            // Validate
            VlessValidator.validate(profile)

            return AppResult.Success(profile)
        } catch (e: VpnException) {
            // Which field failed, e.g. "Unsupported transport type: foo." or "REALITY security requires a Public Key (pbk)."
            return AppResult.Error(e, "Invalid VLESS configuration: ${e.message ?: "validation error"}")
        } catch (e: Exception) {
            return AppResult.Error(
                VpnException.InvalidVlessUrl(e.message ?: "Failed to parse URI"),
                "Invalid VLESS configuration format: ${e.localizedMessage}"
            )
        }
    }

    /**
     * Parses multiple lines containing VLESS URLs (e.g. from clipboard or file).
     */
    fun parseBatch(rawText: String): BatchParseResult {
        val lines = rawText.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("//") && !it.startsWith("#") }

        val successful = mutableListOf<VlessProfile>()
        val failed = mutableListOf<FailedEntry>()

        for (line in lines) {
            when (val result = parse(line)) {
                is AppResult.Success -> successful.add(result.data)
                is AppResult.Error -> failed.add(FailedEntry(line, result.userFriendlyMessage))
            }
        }

        return BatchParseResult(successful, failed)
    }

    /**
     * Converts a VlessProfile into a standard VLESS URI for export/sharing.
     */
    fun toUri(profile: VlessProfile): String {
        val queryParams = mutableListOf<String>()
        // A profile imported from a patterniha link keeps patterniha's short keys so the link opens in PattN too.
        val patt = com.example.vpn.engine.ProfileExtras.usesPatternihaKeys(profile)
        if (profile.cipherSuites.isNotBlank()) queryParams.add("${if (patt) "cs" else "cipherSuites"}=${encodeUrl(profile.cipherSuites)}")
        if (profile.finalMask.isNotBlank()) queryParams.add("${if (patt) "fm" else "finalmask"}=${encodeUrl(profile.finalMask)}")
        if (profile.engineType == com.example.data.model.EngineType.SING_BOX) queryParams.add("core=sing-box")

        if (profile.transport.isNotBlank()) {
            queryParams.add("type=${encodeUrl(profile.transport)}")
        }
        if (profile.security.isNotBlank() && profile.security != "none") {
            queryParams.add("security=${encodeUrl(profile.security)}")
        }
        if (profile.encryption.isNotBlank() && profile.encryption != "none") {
            queryParams.add("encryption=${encodeUrl(profile.encryption)}")
        }
        if (profile.flow.isNotBlank()) {
            queryParams.add("flow=${encodeUrl(profile.flow)}")
        }
        if (profile.sni.isNotBlank()) {
            queryParams.add("sni=${encodeUrl(profile.sni)}")
        }
        if (profile.host.isNotBlank()) {
            queryParams.add("host=${encodeUrl(profile.host)}")
        }
        if (profile.path.isNotBlank() && profile.path != "/") {
            queryParams.add("path=${encodeUrl(profile.path)}")
        }
        if (profile.serviceName.isNotBlank()) {
            queryParams.add("serviceName=${encodeUrl(profile.serviceName)}")
        }
        if (profile.fingerprint.isNotBlank()) {
            queryParams.add("fp=${encodeUrl(profile.fingerprint)}")
        }
        if (profile.publicKey.isNotBlank()) {
            queryParams.add("pbk=${encodeUrl(profile.publicKey)}")
        }
        if (profile.shortId.isNotBlank()) {
            queryParams.add("sid=${encodeUrl(profile.shortId)}")
        }
        if (profile.spiderX.isNotBlank()) {
            queryParams.add("spx=${encodeUrl(profile.spiderX)}")
        }
        if (profile.alpn.isNotBlank()) {
            queryParams.add("alpn=${encodeUrl(profile.alpn)}")
        }
        if (profile.headerType.isNotBlank()) {
            queryParams.add("headerType=${encodeUrl(profile.headerType)}")
        }
        if (profile.pinnedPeerCertSha256.isNotBlank()) {
            queryParams.add("pcs=${encodeUrl(profile.pinnedPeerCertSha256)}")
        }
        if (profile.verifyPeerCertByName.isNotBlank()) {
            queryParams.add("vcn=${encodeUrl(profile.verifyPeerCertByName)}")
        }
        if (profile.echConfigList.isNotBlank()) {
            queryParams.add("ech=${encodeUrl(profile.echConfigList)}")
        }
        val extras = com.example.vpn.engine.ProfileExtras.read(profile)
        extras.optString(com.example.vpn.engine.ProfileExtras.XHTTP_MODE).takeIf { it.isNotBlank() }?.let {
            queryParams.add("mode=${encodeUrl(it)}")
        }
        extras.optJSONObject(com.example.vpn.engine.ProfileExtras.XHTTP_EXTRA)?.let {
            queryParams.add("extra=${encodeUrl(it.toString())}")
        }
        extras.optString(com.example.vpn.engine.ProfileExtras.MLDSA65_VERIFY).takeIf { it.isNotBlank() }?.let {
            queryParams.add("pqv=${encodeUrl(it)}")
        }
        com.example.vpn.stealth.TlsTricks.query(profile).forEach { (key, value) ->
            queryParams.add("$key=${encodeUrl(value)}")
        }
        com.example.vpn.engine.ProfileExtras.pattQuery(profile).forEach { (key, value) ->
            queryParams.add("$key=${encodeUrl(value)}")
        }

        val queryString = if (queryParams.isNotEmpty()) "?${queryParams.joinToString("&")}" else ""
        val fragmentString = if (profile.name.isNotBlank()) "#${encodeUrl(profile.name)}" else ""

        val hostFormatted = when {
            profile.address.startsWith("[") && profile.address.endsWith("]") -> profile.address
            profile.address.contains(":") -> "[${profile.address}]"
            else -> profile.address
        }
        return "vless://${profile.uuid}@$hostFormatted:${profile.port}$queryString$fragmentString"
    }

    private fun parseQueryParams(queryString: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (queryString.isBlank()) return map

        val pairs = queryString.split('&')
        for (pair in pairs) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val key = decodeUrl(pair.substring(0, idx))
                val value = decodeUrl(pair.substring(idx + 1))
                map[key] = value
            } else if (pair.isNotBlank()) {
                map[decodeUrl(pair)] = ""
            }
        }
        return map
    }

    private fun decodeUrl(str: String): String {
        return try {
            URLDecoder.decode(str, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            str
        }
    }

    private fun encodeUrl(str: String): String {
        return try {
            URLEncoder.encode(str, StandardCharsets.UTF_8.name()).replace("+", "%20")
        } catch (_: Exception) {
            str
        }
    }
}
