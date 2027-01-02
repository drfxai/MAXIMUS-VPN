package com.example.vpn.engine.registry

import com.example.vpn.engine.EngineSelectionPolicy

/**
 * Every engine the app has or plans, with what it can carry and where it comes from. New engines
 * (Mihomo, AmneziaWG, Psiphon, Tor, DNS tunnels...) are added here first, as [EngineDescriptor.bundled]
 * false, and become selectable only once bundled, license-reviewed and pinned.
 *
 * [CAPABILITIES] is the runtime protocol capability matrix; a test keeps the
 * two from drifting from what RuntimeCapabilities actually accepts.
 */
object EngineRegistry {
    data class EngineDescriptor(
        val id: String,
        val name: String,
        /** Upstream version the build pins, or null when not bundled. */
        val version: String?,
        /** SPDX license of what is shipped. */
        val license: String,
        val bundled: Boolean,
        /** The runtime it maps to when bundled. */
        val runtime: EngineSelectionPolicy.Runtime?
    )

    val XRAY = EngineDescriptor("xray", "Xray-core (libXray)", "libXray v26.12.31", "MPL-2.0 (Xray-core), MIT (libXray)",
        bundled = true, runtime = EngineSelectionPolicy.Runtime.XRAY)
    val KOTLIN_TUNNEL = EngineDescriptor("kotlin-tunnel", "Kotlin packet tunnel", "in app", "Proprietary (this app)",
        bundled = true, runtime = EngineSelectionPolicy.Runtime.KOTLIN_TUNNEL)
    /**
     * Engines the plan calls for that are not bundled. Each needs its own native library, a license
     * decision and a pinned, hash-checked download before it can appear as a runtime.
     */
    /** Separate engine programs (vpn/sidecar): bundled, but carried behind Xray rather than being a runtime. */
    val BYEDPI = EngineDescriptor("byedpi", "Native fake-SNI TCP carrier", "306b65d4acb3", "MIT", bundled = true, runtime = null)
    val MIHOMO = EngineDescriptor("mihomo", "Mihomo (separate program)", com.example.vpn.sidecar.MihomoSidecar.VERSION, "GPL-3.0",
        bundled = true, runtime = null)
    val AMNEZIAWG = EngineDescriptor("amneziawg", "AmneziaWG native", "v3.1.20261221 (1015ffbe5c7c)", "MIT", bundled = true, runtime = null)
    /** WARP needs no engine of its own: a registered device runs on Xray's WireGuard client. */
    val WARP = EngineDescriptor("warp", "Cloudflare WARP (WireGuard on Xray)", "in app", "Proprietary (this app)",
        bundled = true, runtime = null)
    val PSIPHON = EngineDescriptor("psiphon", "Psiphon tunnel-core (separate program)", "515c9365b86d", "GPL-3.0",
        bundled = true, runtime = null)
    /** Shir o Khorshid, the community Psiphon fork for Iran (separate program, scripts/engines/shirokhorshid.sh). */
    val SHIROKHORSHID = EngineDescriptor("shirokhorshid", "Shir o Khorshid tunnel-core (Psiphon fork, separate program)",
        com.example.vpn.sidecar.ShirokhorshidSidecar.REVISION, "GPL-3.0", bundled = true, runtime = null)
    val RADIANCE = EngineDescriptor("radiance", "Lantern / Radiance",
        com.example.vpn.sidecar.RadianceSidecar.REVISION, "GPL-3.0-only", bundled = true, runtime = null)
    val TOR = EngineDescriptor("tor", "Tor (in app) with lyrebird bridges (separate program)",
        "tor-android 0.4.9.6, lyrebird 0.10.2 (0b5d00a0abb2)", "BSD-3-Clause (Tor, lyrebird), GPL-3.0 parts of lyrebird",
        bundled = true, runtime = null)
    val NAIVE = EngineDescriptor("naive", "NaiveProxy", null, "BSD-3-Clause", bundled = false, runtime = null)
    val DNS_TUNNEL = EngineDescriptor("dns-tunnel", "DNS tunnel (dnstt, separate program)", "v1.20260501.0", "CC0-1.0",
        bundled = true, runtime = null)
    val COTTEN_DNS = EngineDescriptor("cotten-dns", "CottenDNS / CottenMax (beta, separate program)",
        com.example.vpn.sidecar.CottenDnsSidecar.REVISION, "MIT (CottenDNS), Apache-2.0 (Soar)", bundled = true, runtime = null)
    val SOAR = EngineDescriptor("soar", "SOAR (separate program)", com.example.vpn.sidecar.SoarSidecar.REVISION,
        "Apache-2.0", bundled = true, runtime = null)
    val VAYDNS = EngineDescriptor("vaydns", "VayDNS DNS tunnel (native format, many resolvers; separate program)",
        com.example.vpn.sidecar.VaydnsSidecar.VERSION, "CC0-1.0", bundled = true, runtime = null)
    val SLIPSTREAM = EngineDescriptor("slipstream", "Slipstream QUIC DNS tunnel (deprecated; separate program)",
        "main 397850b1 (2026-04-11)", "Apache-2.0 (slipstream), MIT (picoquic/picotls), Apache-2.0 (OpenSSL)",
        bundled = true, runtime = null)
    val MASQUE = EngineDescriptor("masque", "Cloudflare WARP over MASQUE (usque, separate program)", "v4.2.1", "MIT",
        bundled = true, runtime = null)

    val MATRIX_TRANSPORT = EngineDescriptor("matrix-transport", "Matrix Transport (Aether-derived, separate program)",
        "1.6.0 / secure-v1", "AGPL-3.0-only", bundled = true, runtime = null)

    val SING_BOX = EngineDescriptor("sing-box", "sing-box (separate program)",
        com.example.vpn.sidecar.SingBoxSidecar.VERSION, "GPL-3.0-or-later", bundled = true, runtime = null)

    val AETHER = EngineDescriptor("aether", "Aether / WARP", "2.5.4 / authenticated", "AGPL-3.0-only", true, null)
    val SERVERLESS = EngineDescriptor("serverless", "Direct Serverless (Patterniha Xray)", "v65 / 26.12.30", "MPL-2.0", true, null)
    val ENGINES = listOf(AETHER, SERVERLESS, XRAY, KOTLIN_TUNNEL, BYEDPI, MIHOMO, SING_BOX, AMNEZIAWG, WARP, PSIPHON, SHIROKHORSHID, RADIANCE, TOR, NAIVE, DNS_TUNNEL, COTTEN_DNS, SOAR, VAYDNS, SLIPSTREAM, MASQUE, MATRIX_TRANSPORT)

    fun descriptorFor(runtime: EngineSelectionPolicy.Runtime): EngineDescriptor =
        ENGINES.first { it.runtime == runtime }

    /** Protocol or feature -> how far it has come. */
    val CAPABILITIES: Map<String, CapabilityState> = linkedMapOf(
        "VLESS REALITY Vision" to CapabilityState.VERIFIED_WORKING,
        "VLESS WebSocket TLS (CDN)" to CapabilityState.VERIFIED_WORKING,
        "VLESS Encryption" to CapabilityState.VERIFIED_WORKING,
        "Hysteria2" to CapabilityState.VERIFIED_WORKING,
        "WireGuard" to CapabilityState.VERIFIED_WORKING,
        "VLESS plain TCP" to CapabilityState.ENGINE_SUPPORTED,
        "VMess" to CapabilityState.ENGINE_SUPPORTED,
        "Trojan" to CapabilityState.ENGINE_SUPPORTED,
        "Shadowsocks" to CapabilityState.ENGINE_SUPPORTED,
        "XHTTP" to CapabilityState.ENGINE_SUPPORTED,
        "gRPC" to CapabilityState.ENGINE_SUPPORTED,
        "HTTPUpgrade" to CapabilityState.ENGINE_SUPPORTED,
        "SOCKS5 without login" to CapabilityState.ENGINE_SUPPORTED,
        "Xray JSON" to CapabilityState.ENGINE_SUPPORTED,
        "AmneziaWG junk packets" to CapabilityState.ENGINE_SUPPORTED,
        "TUIC (Mihomo)" to CapabilityState.VERIFIED_WORKING,
        "Mihomo / Clash proxies" to CapabilityState.ENGINE_SUPPORTED,
        "AmneziaWG custom headers (Mihomo)" to CapabilityState.ENGINE_SUPPORTED,
        "Cloudflare WARP" to CapabilityState.ENGINE_SUPPORTED,
        "HTTP proxy with login" to CapabilityState.PARSE_SUPPORTED,
        "Psiphon (needs this build's Psiphon settings)" to CapabilityState.ENGINE_SUPPORTED,
        "Shir o Khorshid (Psiphon fork: Conduit, CDN fronting)" to CapabilityState.ENGINE_SUPPORTED,
        "Tor (Snowflake, obfs4, WebTunnel bridges)" to CapabilityState.ENGINE_SUPPORTED,
        "NaiveProxy" to CapabilityState.NONE,
        "DNS tunnel (dnstt)" to CapabilityState.ENGINE_SUPPORTED,
        "CottenDNS / CottenMax beta (needs matching server)" to CapabilityState.PARSE_SUPPORTED,
        "SOAR (user-supplied server and resolvers)" to CapabilityState.PARSE_SUPPORTED,
        "Slipstream (QUIC DNS tunnel)" to CapabilityState.ENGINE_SUPPORTED,
        "VayDNS (native format, parallel resolvers, TCP/53)" to CapabilityState.ENGINE_SUPPORTED,
        "Soar / Unbar links and subscriptions" to CapabilityState.ENGINE_SUPPORTED
    )

    fun verified(): List<String> = CAPABILITIES.filterValues { it == CapabilityState.VERIFIED_WORKING }.keys.toList()

    /**
     * Native files required in release APKs: sidecars, the Tor library, and the AmneziaWG
     * executable and Android TUN library.
     * A test keeps this list in sync with scripts/check-apk.py.
     */
    fun requiredNativePrograms(): Set<String> =
        com.example.vpn.sidecar.Sidecars.ENGINES.map { it.binary }.toSet() + TOR_LIBRARY + AMNEZIAWG.id + "amneziawg_android"

    /** The Tor library inside the APK (libtor.so); the lyrebird program is TorSidecar's. */
    const val TOR_LIBRARY = "tor"

    /**
     * Every engine's state on [network] (a NetworkIdentity key): from this build, this install's
     * settings and what [ledger] saw. The LAB, diagnostics and the report all read this.
     */
    fun statuses(network: String, ledger: EngineLedger = EngineLedger.shared): List<EngineStatus> = ENGINES.map { d ->
        val engine = com.example.vpn.sidecar.Sidecars.ENGINES.firstOrNull { it.id == d.id }
        val bundled = if (d.id == AMNEZIAWG.id) com.example.vpn.engine.AmneziaNativeEngine.available()
            else engine?.let { com.example.vpn.sidecar.Sidecars.isBundled(it) }
        // Account-bound engines must not be shown as AVAILABLE without their private
        // configuration, even when the native executable is present in the APK.
        val problem = if (d.id == MATRIX_TRANSPORT.id) {
            runCatching {
                com.example.vpn.sidecar.MatrixTransportSidecar.configurationProblem(
                    java.io.File(com.example.RayApplication.instance.noBackupFilesDir, "engines/matrix-transport"))
            }.getOrNull()
        } else if (engine is com.example.vpn.sidecar.ShirokhorshidSidecar) {
            runCatching { engine.problem(com.example.vpn.sidecar.ShirokhorshidSidecar.profile()) }.getOrElse { it.message ?: "settings could not be read" }
        } else (engine as? com.example.vpn.sidecar.PsiphonSidecar)?.let { p ->
            runCatching { p.problem(com.example.vpn.sidecar.PsiphonSidecar.profile()) }.getOrElse { it.message ?: "settings could not be read" }
        }
        val status = ledger.status(d, network, bundled, problem)
        // A downloadable engine that is not downloaded yet: say where to get it instead of "not in this APK".
        if (status.state == EngineState.NOT_BUNDLED && engine != null &&
            runCatching { com.example.vpn.sidecar.Sidecars.canDownload(engine) }.getOrDefault(false))
            status.copy(detail = "not downloaded yet; download it in Settings › Engine updates")
        else status
    }

    fun status(engineId: String, network: String, ledger: EngineLedger = EngineLedger.shared): EngineStatus? =
        statuses(network, ledger).firstOrNull { it.engineId == engineId }
}

