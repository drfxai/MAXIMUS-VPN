package com.drfxai.maximus.core.engine

import com.example.vpn.sidecar.AetherTlsProfiles
import com.example.vpn.sidecar.TlsKeyExchange

/**
 * How the Windows helper starts Aether 2.5.2 (downloadable engine "aether", the same pinned and hardened build as Android:
 * scripts/connections/harden-aether.py). Mirrors Android's AetherSidecar for the config-free case:
 *
 *  - `--scan turbo` on every automatic MASQUE attempt (Android AetherFirstGateway; Iran VPS 2026-12-10: turbo served in
 *    3–8 s where balanced took 56–69 s).
 *  - The MASQUE TLS names as Aether 2.5's list (`AETHER_MASQUE_SNI=a,b`): [SNI_PRIMARY] first, then [SNI_EXTRAS]
 *    (Android AetherSniProbe.masqueSniList on IPv4: `chatgpt.com`, then `www.chess.com`). Never Aether's default
 *    `www.cloudflare.com`, whose MASQUE is dropped on Iran's IPv4.
 *  - HTTP/2 sends its ClientHello whole (no `--fragment`: Iran drops fragmented ClientHellos since 2026-11).
 *  - HTTP/3 carries `--opener auto` (STUN / QUIC v2 opener ahead of the handshake).
 *  - The automatic ladder is HTTP/3 → HTTP/2 → HTTP/3 with the handshake through Psiphon in [VIA_REGION] → WireGuard
 *    (Android build 200 after #398: HTTP/3 first, then HTTP/2, the handshake-via follow-up, WireGuard).
 *  - WARP-in-WARP (gool over HTTP/2) uses `--nat64 auto` (exit through a public NAT64 abroad) when chosen.
 *  - The engine's own SOCKS port needs the per-session user and password (MAXIMUS_SOCKS_USER/PASS), it prints
 *    `MAXIMUS_AETHER_SOCKS_READY:<port>` when it serves, and `MAXIMUS_AETHER_TLS_GROUP:<h2|h3>:<id>` after each MASQUE
 *    handshake (the post-quantum badge reads only that line, [parseGroup]).
 *
 * Pure: builds argument lists and parses lines; the helper (desktop ConnectionManager) runs the program.
 */
object AetherLaunch {
    /** One carrier Aether can use; [seconds] is its window inside the connection's budget. */
    enum class Carrier(val key: String, val seconds: Int, val label: String) {
        H3("h3", 75, "MASQUE HTTP/3"),
        H2("h2", 60, "MASQUE HTTP/2"),
        /** HTTP/3 whose handshake goes through Psiphon abroad; the QUIC connection then moves to the direct line. */
        H3_VIA("h3-via", 90, "MASQUE HTTP/3, handshake via Psiphon"),
        WIREGUARD("wireguard", 75, "WireGuard"),
        /** WireGuard over MASQUE HTTP/2 (WARP-in-WARP), its WireGuard hop through a public NAT64 ([NAT64]). */
        GOOL("gool", 120, "WARP-in-WARP over HTTP/2, NAT64 exit");

        val masque: Boolean get() = this != WIREGUARD
        val needsPsiphon: Boolean get() = this == H3_VIA

        companion object { fun fromKey(key: String): Carrier? = entries.firstOrNull { it.key == key } }
    }

    const val AUTO = "auto"
    /** Settings > Anti-censorship > Aether: "auto" (the ladder) or one carrier key. */
    val MODES: List<String> = listOf(AUTO) + Carrier.entries.map { it.key }
    val AUTO_LADDER = listOf(Carrier.H3, Carrier.H2, Carrier.H3_VIA, Carrier.WIREGUARD)

    const val SCAN = "turbo"
    const val SNI_PRIMARY = "chatgpt.com"
    val SNI_EXTRAS = listOf("www.chess.com")
    /** At most this many names per start (Android AetherSniProbe.LIST_SIZE). */
    const val SNI_LIST_SIZE = 3
    /** Where `--handshake-via` starts Psiphon (Android AetherSettings.VIA_DEFAULT_REGION: from Iran WARP lands on FRA). */
    const val VIA_REGION = "DE"
    const val NAT64 = "auto"
    const val OPENER = "auto"
    /** Aether's own startup and validation windows (Android AetherSidecar). */
    const val STARTUP_SECONDS = 45
    const val VALIDATE_SECONDS = 12
    /** The bundled resolvers Aether's DNS uses (Android: BundledResolvers.known of the same four). */
    val DNS = listOf("1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4")

    /** The carriers one connection tries, in order. Unknown modes fall back to the automatic ladder. Pure. */
    fun ladder(mode: String): List<Carrier> = Carrier.fromKey(mode)?.let { listOf(it) } ?: AUTO_LADDER

    /** The MASQUE TLS names, as Aether 2.5 takes them (comma-separated). Pure. */
    fun sniList(): List<String> = (listOf(SNI_PRIMARY) + SNI_EXTRAS).distinct().take(SNI_LIST_SIZE)

    /** Files Aether keeps its WARP identity in (created by Aether itself on the first start). */
    data class Identity(val masque: String, val wireguard: String)

    /**
     * The command line for [carrier] on loopback [port]. [psiphonExe] is required for [Carrier.H3_VIA] (Aether starts it
     * as its own child for the handshake). Pure.
     */
    fun command(exe: String, carrier: Carrier, port: Int, identity: Identity, psiphonExe: String? = null): List<String> {
        require(port in 1..65535)
        require(!carrier.needsPsiphon || !psiphonExe.isNullOrBlank()) { "the handshake through Psiphon needs psiphon.exe" }
        return buildList {
            addAll(listOf(exe, "--bind", "127.0.0.1:$port",
                "--config", identity.masque, "--masque-config", identity.masque, "--wg-config", identity.wireguard,
                "--scan", SCAN, "--quick-reconnect", "--tls-verify",
                "--startup-secs", STARTUP_SECONDS.toString(), "--validate-secs", VALIDATE_SECONDS.toString()))
            addAll(when (carrier) {
                Carrier.H3, Carrier.H3_VIA -> listOf("--masque", "--h3")
                Carrier.H2 -> listOf("--masque", "--h2")
                Carrier.WIREGUARD -> listOf("--wg")
                Carrier.GOOL -> listOf("--gool", "--h2")
            })
            add("--dual")
            // The Chrome profile (X25519MLKEM768 offered first, X25519 fallback): Android's Auto outside Irancell networks.
            if (carrier.masque) addAll(AetherTlsProfiles.arguments(AetherTlsProfiles.AUTO))
            if (carrier == Carrier.H3 || carrier == Carrier.H3_VIA) addAll(listOf("--opener", OPENER))
            if (carrier == Carrier.H3_VIA) addAll(listOf("--handshake-via", VIA_REGION, "--psiphon-bin", psiphonExe!!))
            if (carrier == Carrier.GOOL) addAll(listOf("--nat64", NAT64))
        }
    }

    /** The engine's environment: SOCKS credentials, certificate checks, resolvers, MASQUE names, Psiphon's settings. Pure. */
    fun environment(carrier: Carrier, user: String, pass: String, psiphonConfig: String? = null): Map<String, String> = buildMap {
        require(user.isNotEmpty() && pass.isNotEmpty()) { "Aether's SOCKS port always needs a user and password" }
        put("MAXIMUS_SOCKS_USER", user)
        put("MAXIMUS_SOCKS_PASS", pass)
        put("AETHER_TLS_VERIFY", "1")
        put("AETHER_DNS", DNS.joinToString(","))
        put("RUST_LOG", "warn")
        if (carrier == Carrier.H2 || carrier == Carrier.H3 || carrier == Carrier.H3_VIA) put("AETHER_MASQUE_SNI", sniList().joinToString(","))
        if (carrier.needsPsiphon && psiphonConfig != null) put("AETHER_PSIPHON_CONFIG", psiphonConfig)
    }

    /** `MAXIMUS_AETHER_SOCKS_READY:<port>` for exactly [port]. */
    fun readyLine(port: Int): Regex = Regex("^MAXIMUS_AETHER_SOCKS_READY:$port$")

    private val GROUP = Regex("^MAXIMUS_AETHER_TLS_GROUP:(h2|h3):(\\d{1,5})$")

    /** The patched Aether's negotiated-group line (harden-aether.py), or null for any other line. Pure. */
    fun parseGroup(line: String): TlsKeyExchange.Report? = GROUP.matchEntire(line.trim())?.let { m ->
        m.groupValues[2].toIntOrNull()?.takeIf { it in 0..0xFFFF }?.let { TlsKeyExchange.Report(m.groupValues[1], it) }
    }

    /** A gateway scan that tried every candidate and found none (`MAXIMUS_AETHER_SCAN_EXHAUSTED`): move on at once. */
    fun scanExhausted(line: String): Boolean = line.trim() == "MAXIMUS_AETHER_SCAN_EXHAUSTED"
}
