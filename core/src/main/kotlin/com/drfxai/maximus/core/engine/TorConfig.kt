package com.drfxai.maximus.core.engine

/**
 * Tor on Windows (downloadable engine "tor": the Tor Expert Bundle's tor.exe with lyrebird). As on Android
 * (TorSidecar, SnowflakeRendezvous), it starts through Tor's own built-in Snowflake bridges, racing two rendezvous:
 * the AMP cache (Google-fronted, Tor's advice for Iran) for the first bridge and Amazon SQS for the second, so the two
 * Bridge lines never share a fingerprint. The lines are Tor's built-in ones, verbatim (the SQS credentials are the
 * public, send-only ones Tor ships). Pure.
 *
 * Tor reads a SOCKS user name and password as circuit isolation, not as a login, so its port has no per-session
 * password; it listens on a fresh loopback port each session and only the tunnel uses it.
 */
object TorConfig {
    const val FP_A = "2B280B23E1107BB62ABFC40DDCC8824814F80A72"
    const val FP_B = "8838024498816A039FCBBAB14E6F40A0843051FA"
    private const val ICE = "stun:stun.antisip.com:3478,stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478," +
        "stun:stun.voipgate.com:3478,stun:stun.mixvoip.com:3478,stun:stun.nextcloud.com:3478," +
        "stun:stun.bethesda.net:3478,stun:stun.nextcloud.com:443"
    private const val ICE_SQS = "stun:stun.antisip.com:3478,stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478," +
        "stun:stun.voipgate.com:3478,stun:stun.nextcloud.com:3478,stun:stun.bethesda.net:3478,stun:stun.nextcloud.com:443"
    private const val TAIL = "utls-imitate=hellorandomizedalpn"

    /** AMP cache rendezvous, bridge A. */
    val AMP_A = "snowflake 192.0.2.5:80 $FP_A fingerprint=$FP_A url=https://snowflake-broker.torproject.net/ " +
        "ampcache=https://cdn.ampproject.org/ front=www.google.com ice=$ICE $TAIL"
    /** Amazon SQS rendezvous, bridge B. */
    val SQS_B = "snowflake 192.0.2.6:80 $FP_B fingerprint=$FP_B sqsqueue=https://sqs.us-east-1.amazonaws.com/893902434899/snowflake-broker " +
        "sqscreds=eyJhd3MtYWNjZXNzLWtleS1pZCI6IkFLSUE1QUlGNFdKSlhTN1lIRUczIiwiYXdzLXNlY3JldC1rZXkiOiI3U0RNc0pBNHM1RitXZWJ1L3pMOHZrMFFXV0lsa1c2Y1dOZlVsQ0tRIn0= " +
        "ice=$ICE_SQS $TAIL"
    val DEFAULT_BRIDGES = listOf(AMP_A, SQS_B)

    /** Tor's "Bootstrapped 100%" notice: a circuit is ready. */
    val READY = Regex("Bootstrapped 100%")

    private val TRANSPORTS = setOf("snowflake", "obfs4", "webtunnel", "meek_lite")

    /** A torrc path value: Tor reads quoted strings with C escapes. */
    fun quote(path: String): String = "\"" + path.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** [lyrebird] relative to Tor's working folder, e.g. pluggable_transports\\lyrebird.exe. */
    fun torrc(socksPort: Int, lyrebird: String, dataDir: String, geoip: String?, geoip6: String?, bridges: List<String> = DEFAULT_BRIDGES): String {
        require(socksPort in 1..65535)
        require(bridges.isNotEmpty())
        // Tor splits the plugin line on spaces and does not unquote it: the program is given relative to Tor's working
        // folder (as Tor Browser does), so a folder name with a space ("MAXIMUS VPN") never reaches that line.
        require(lyrebird.isNotEmpty() && lyrebird.none { it.isWhitespace() || it == '"' }) { "lyrebird path must have no spaces" }
        bridges.forEach { line ->
            require(line.substringBefore(' ') in TRANSPORTS) { "unsupported bridge type" }
            require(line.none { it.isISOControl() } && line.length <= 2000) { "malformed bridge line" }
        }
        return buildString {
            appendLine("SocksPort 127.0.0.1:$socksPort")
            appendLine("ClientOnly 1")
            appendLine("AvoidDiskWrites 1")
            appendLine("DataDirectory ${quote(dataDir)}")
            geoip?.let { appendLine("GeoIPFile ${quote(it)}") }
            geoip6?.let { appendLine("GeoIPv6File ${quote(it)}") }
            appendLine("UseBridges 1")
            appendLine("ClientTransportPlugin ${TRANSPORTS.sorted().joinToString(",")} exec $lyrebird")
            bridges.forEach { appendLine("Bridge $it") }
            appendLine("Log notice stdout")
        }
    }
}
