package com.example.vpn.cleanip

import java.io.InputStream
import java.net.InetSocketAddress
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Clean-IP scanner v2, stage 3: one small HTTP request over TLS through a scanned edge, with the config's own TLS name
 * and Host, after the handshake stage passed. It answers two questions the handshake cannot:
 *
 * - **Does data flow?** Filters in Iran often let a TLS handshake finish and then reset or black-hole the first
 *   request. An edge that completed TLS but returned no HTTP status ([Trace.dataOk] false) sinks in the ranking.
 * - **Which data centre answered?** The colo (an IATA airport code such as FRA, or a country code for CDNs that
 *   publish one), read from Cloudflare's `/cdn-cgi/trace` (`colo=`) or from the response headers other CDNs set
 *   (the same headers XIU2/CloudflareSpeedTest reads: `cf-ray`, `x-amz-cf-pop`, `x-served-by`, Bunny's `server`,
 *   CDN77's `x-77-pop`, Gcore's `x-id`). Shown beside each result and usable as a preference.
 *
 * Parsing is pure; [live] is the network probe (replaced in tests). Bodies are read up to [MAX_BYTES] only.
 */
object EdgeTrace {
    /** [ms]: TCP + TLS + first response; [status]: the HTTP status, null when none arrived; [colo]: upper case or null. */
    data class Trace(val ms: Long, val status: Int?, val colo: String?, val dataOk: Boolean)

    const val MAX_BYTES = 16 * 1024
    private val COLO_LINE = Regex("(^|\\n)colo=[A-Za-z]+\\r?\\n")

    /** The request path: Cloudflare answers `/cdn-cgi/trace` for every proxied name; other CDNs get `/`. */
    fun path(cdn: Cdn): String = if (cdn == Cdn.CLOUDFLARE) "/cdn-cgi/trace" else "/"

    /** The raw HTTP/1.1 request, with CR/LF stripped from the name so a config cannot inject headers. */
    fun request(cdn: Cdn, host: String): String {
        val h = host.replace("\r", "").replace("\n", "").trim()
        return "GET ${path(cdn)} HTTP/1.1\r\nHost: $h\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n"
    }

    /** `colo=` from a `/cdn-cgi/trace` body, upper case, or null. */
    fun coloFromTrace(body: String): String? = body.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("colo=") }
        ?.substringAfter('=')?.trim()?.uppercase()
        ?.takeIf { it.length in 2..4 && it.all(Char::isLetter) }

    /** The data centre code from response headers (keys in any case), or null when no known header carries one. */
    fun coloFromHeaders(headers: Map<String, String>): String? {
        val h = headers.mapKeys { it.key.trim().lowercase() }.mapValues { it.value.trim() }
        fun letters(s: String?, n: Int) = s?.takeIf { it.length == n && it.all(Char::isLetter) }?.uppercase()
        // Cloudflare: cf-ray: 8f1c2a3b4c5d6e7f-FRA
        letters(h["cf-ray"]?.substringAfterLast('-', ""), 3)?.let { return it }
        // CloudFront: x-amz-cf-pop: FRA56-P5
        letters(h["x-amz-cf-pop"]?.take(3), 3)?.let { return it }
        // Fastly: x-served-by: cache-fra-eddf8230045-FRA (the last hop is the edge this phone reached)
        h["x-served-by"]?.split(',')?.lastOrNull()?.trim()?.let { v ->
            letters(v.substringAfterLast('-', ""), 3)?.let { return it }
            letters(v.removePrefix("cache-").take(3), 3)?.let { return it }
        }
        // Bunny: server: BunnyCDN-DE1-1052
        h["server"]?.takeIf { it.startsWith("BunnyCDN-", ignoreCase = true) }?.let { v ->
            letters(v.substringAfter('-').take(2), 2)?.let { return it }
        }
        // CDN77: x-77-pop: frankfurtDE
        h["x-77-pop"]?.let { v -> letters(v.takeLast(2), 2)?.let { return it } }
        // Gcore: x-id: fr5-hw-edge-gc39 (a two-letter city code)
        h["x-id"]?.let { v -> letters(v.take(2), 2)?.let { return it } }
        return null
    }

    /** Status code, headers and body of a raw HTTP/1.x response (possibly cut short). Pure. */
    fun parse(raw: String): Triple<Int?, Map<String, String>, String> {
        val split = raw.indexOf("\r\n\r\n").takeIf { it >= 0 }
        val head = if (split != null) raw.substring(0, split) else raw
        val body = if (split != null) raw.substring(split + 4) else ""
        val lines = head.split("\r\n")
        val status = lines.firstOrNull()?.takeIf { it.startsWith("HTTP/") }?.split(' ')?.getOrNull(1)?.toIntOrNull()
        val headers = LinkedHashMap<String, String>()
        lines.drop(1).forEach { l -> val i = l.indexOf(':'); if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
        return Triple(status, headers, body)
    }

    /** A [Trace] from a raw response that took [ms]. Pure. */
    fun judge(raw: String, ms: Long): Trace {
        val (status, headers, body) = parse(raw)
        return Trace(ms.coerceAtLeast(1), status, coloFromTrace(body) ?: coloFromHeaders(headers), status != null)
    }

    /**
     * One request through edge [ip] with [sni] (certificate checked for it) and Host [host]. Never throws: a reset or
     * timeout after the handshake is a [Trace] whose [Trace.dataOk] is false.
     */
    fun live(ip: String, port: Int, sni: String, host: String, cdn: Cdn, timeoutMs: Int): Trace {
        val start = System.nanoTime()
        fun elapsed() = ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
        return try {
            com.example.panels.CleanIpOptimizer.directSocket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, sni, port, true) as SSLSocket
                ssl.soTimeout = timeoutMs
                ssl.sslParameters = ssl.sslParameters.apply {
                    serverNames = listOf(SNIHostName(sni)); endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
                ssl.outputStream.apply { write(request(cdn, host).toByteArray()); flush() }
                val raw = readBounded(ssl.inputStream)
                judge(raw, elapsed())
            }
        } catch (_: Exception) {
            Trace(elapsed(), null, null, false)
        }
    }

    private fun readBounded(input: InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        try {
            while (out.size() < MAX_BYTES) {
                val n = input.read(buf, 0, minOf(buf.size, MAX_BYTES - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
                // Enough to judge: the headers and a trace body (which is a few hundred bytes).
                val s = out.toString(Charsets.ISO_8859_1.name())
                val split = s.indexOf("\r\n\r\n")
                if (split >= 0) {
                    val body = s.substring(split + 4)
                    if (body.length > 2048 || COLO_LINE.containsMatchIn(body)) break
                }
            }
        } catch (_: Exception) { /* a timeout after some bytes still judges what arrived */ }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    /** Country (ISO 3166 alpha-2) of common colos seen from Iran and nearby, for a flag; unknown codes give null. */
    private val COLO_COUNTRY = mapOf(
        "FRA" to "DE", "MUC" to "DE", "DUS" to "DE", "HAM" to "DE", "TXL" to "DE", "BER" to "DE", "STR" to "DE",
        "AMS" to "NL", "IST" to "TR", "ESB" to "TR", "DXB" to "AE", "FJR" to "AE", "AUH" to "AE", "LHR" to "GB",
        "MAN" to "GB", "CDG" to "FR", "MRS" to "FR", "MXP" to "IT", "FCO" to "IT", "VIE" to "AT", "WAW" to "PL",
        "ARN" to "SE", "HEL" to "FI", "MAD" to "ES", "BCN" to "ES", "OTP" to "RO", "SOF" to "BG", "PRG" to "CZ",
        "ZRH" to "CH", "GVA" to "CH", "BRU" to "BE", "CPH" to "DK", "OSL" to "NO", "KBP" to "UA", "TBS" to "GE",
        "EVN" to "AM", "GYD" to "AZ", "BAH" to "BH", "DOH" to "QA", "KWI" to "KW", "MCT" to "OM", "RUH" to "SA",
        "JED" to "SA", "DMM" to "SA", "AMM" to "JO", "BEY" to "LB", "TLV" to "IL", "CAI" to "EG", "BGW" to "IQ",
        "EBL" to "IQ", "BSR" to "IQ", "IKA" to "IR", "THR" to "IR", "BOM" to "IN", "DEL" to "IN", "MAA" to "IN",
        "SIN" to "SG", "HKG" to "HK", "NRT" to "JP", "KIX" to "JP", "ICN" to "KR", "LAX" to "US", "SJC" to "US",
        "SEA" to "US", "IAD" to "US", "EWR" to "US", "ORD" to "US", "DFW" to "US", "ATL" to "US", "MIA" to "US",
        "YYZ" to "CA", "GRU" to "BR", "SYD" to "AU", "JNB" to "ZA", "LED" to "RU", "DME" to "RU", "SVO" to "RU",
        "SVX" to "RU", "KHI" to "PK", "ISB" to "PK", "LHE" to "PK", "ALA" to "KZ", "TAS" to "UZ", "BUD" to "HU",
        "ATH" to "GR", "LIS" to "PT", "DUB" to "IE", "KJA" to "RU", "KZN" to "RU"
    )

    /** ISO country of a 3-letter colo, or null. */
    fun countryOf(colo: String?): String? = colo?.uppercase()?.let { COLO_COUNTRY[it] }

    /** A flag emoji for a 3-letter colo whose country is known, else the globe. */
    fun flag(colo: String?): String {
        val cc = countryOf(colo) ?: return "🌐"
        return cc.map { c -> String(Character.toChars(0x1F1E6 + (c - 'A'))) }.joinToString("")
    }
}
