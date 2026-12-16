package com.example.vpn.connections

import android.content.Context
import com.example.data.model.VlessProfile
import com.example.vpn.sidecar.AetherSettings
import com.example.vpn.sidecar.AetherSidecar
import com.example.vpn.sidecar.ChainRunner
import com.example.vpn.sidecar.EngineChain
import com.example.vpn.sidecar.ServerlessSidecar
import com.example.vpn.sidecar.PsiphonSidecar
import com.example.vpn.sidecar.RadianceSidecar
import com.example.vpn.sidecar.ShirokhorshidSidecar
import com.example.vpn.sidecar.TorSidecar

/** Built-ins are kept out of the saved-server race: Direct must never become an implicit VPN exit. */
object BuiltinConnections {
    const val AETHER = "maximus-aether"
    const val DIRECT = "maximus-serverless"
    enum class ConfigFreeMethod(val id: String, val title: String, val description: String, val aetherTransport: String? = null) {
        AETHER_WARP("config-free-aether", "Aether / WARP", "Cloudflare tunnel with on-device registration"),
        TOR_SNOWFLAKE("config-free-tor", "Tor / Snowflake", "Tor through the built-in Snowflake bridge"),
        // Phase 3 (transport diversity): Tor through the app's public WebTunnel bridges (assets/tor/webtunnel-seeds.txt),
        // which look like ordinary HTTPS to a web server. A separately labelled pick; never falls back to Snowflake.
        TOR_WEBTUNNEL("config-free-webtunnel", "Tor / WebTunnel", "Tor through public WebTunnel bridges (HTTPS)"),
        SERVERLESS("config-free-direct", "Serverless Direct", "Direct access with your ISP exit IP"),
        PSIPHON("config-free-psiphon", "Psiphon",
            "Uses configured Psiphon network settings · usually blocked on filtered networks (try Psiphon over Lantern)"),
        SHIROKHORSHID("config-free-shirokhorshid", "Shir o Khorshid",
            "Community Psiphon fork for Iran: Conduit, CDN fronting · usually blocked on filtered networks (try it over Lantern)"),
        PSIPHON_RADIANCE("config-free-psiphon-radiance", "Psiphon over Lantern",
            "Lantern carries the connection to the Psiphon network"),
        // Build 178 field report: Shir o Khorshid alone found no tunnel on a filtered mobile network while Psiphon over Lantern worked. An
        // explicit, separately labelled chain; a plain Shir o Khorshid pick never goes through Lantern by itself.
        SHIROKHORSHID_RADIANCE("config-free-shirokhorshid-radiance", "Shir o Khorshid over Lantern",
            "Lantern carries the connection to Shir o Khorshid (an explicit chain)"),
        // Build 177 (B14): the Radiance engine ships inside the app; "when the engine is installed" was outdated.
        RADIANCE("config-free-radiance", "Lantern / Radiance", "Lantern network; the engine is built into the app"),
        AETHER_H2("config-free-aether-h2", "MASQUE HTTP/2", "TCP transport", "h2"),
        AETHER_H3("config-free-aether-h3", "MASQUE HTTP/3", "QUIC over UDP · needs UDP", "h3"),
        AETHER_WG("config-free-aether-wg", "WireGuard", "WARP over WireGuard · needs UDP", "wireguard"),
        AETHER_GOOL("config-free-aether-gool", "Gool", "WireGuard inside MASQUE", "gool"),
        AETHER_GOOL_CLASSIC("config-free-aether-wiw", "Gool Classic", "WireGuard inside WireGuard · needs UDP", "wiw"),
        AETHER_MIM("config-free-aether-mim", "MASQUE-in-MASQUE", "Nested MASQUE transport", "mim"),
        AETHER_PSIPHON("config-free-aether-psiphon", "Aether → Psiphon",
            "Psiphon exits through an Aether carrier", "h2"),
        AETHER_TOR("config-free-aether-tor", "Aether → Tor", "Tor exits through an Aether carrier", "h2"),
        // Build 178: Cloudflare filtered (cf=0) on every Aether carrier. An explicit pick: WARP MASQUE HTTP/2 dialled through
        // the Lantern hop, so the phone never reaches a filtered Cloudflare address itself. Never inside a plain Aether pick.
        AETHER_LANTERN("config-free-aether-lantern", "Aether over Lantern",
            "WARP through the Lantern network, avoiding filtered Cloudflare addresses (an explicit chain)", "h2"),
        // Build 181 (3.4): Serverless Direct, and sites that do not answer directly go through Lantern (Xray sockopt
        // fallback). An explicit, labelled pick; its exit is still the ISP's for everything that works directly.
        SERVERLESS_LANTERN("config-free-direct-lantern", "Serverless + Lantern",
            "Direct access; sites that do not answer go through Lantern"),
        // Build 181 (Phase 6): the user's own server with its own ECH key (Panels → My Servers → ECH). A separately
        // labelled pick; plain TLS to the same server after ECH failed on this network. Never inside another pick.
        PERSONAL_ECH("config-free-personal-ech", "Personal server (ECH)",
            "Your own server, with ECH and an outer name that passes this network"),
        // Build 181 (Phase 7): the user's own relay Worker on their Cloudflare account (Panels → Cloudflare). A separately
        // labelled pick (VLESS over WebSocket through a scanned clean Cloudflare edge); never inside another pick.
        CLOUDFLARE_RELAY("config-free-cloudflare-relay", "Cloudflare relay",
            "Your own relay on your Cloudflare account"),
        // Build 183: the relay, plus sites hosted on Cloudflare (which a Worker cannot reach) through Lantern, else a saved
        // server verified here (CloudflareSplit). A separately labelled pick next to the relay: the plain relay pick never
        // starts a second engine (chain rule); Smart Connect does this split by itself.
        CLOUDFLARE_RELAY_LANTERN("config-free-cloudflare-relay-lantern", "Cloudflare relay + Lantern (for Cloudflare sites)",
            "Your relay; sites hosted on Cloudflare go through Lantern");

        fun profile(): VlessProfile = when (this) {
            AETHER_WARP -> AetherSidecar.profile()
            TOR_SNOWFLAKE -> TorSidecar.profile(name = title)
            // Only the bundled WebTunnel lines; with none, missingDependency() stops the pick (an empty list would be Snowflake).
            TOR_WEBTUNNEL -> TorSidecar.profile(bridges = BuiltinConnections.webTunnelBridges().joinToString("\n"), name = title)
            SERVERLESS -> ServerlessSidecar.profile()
            SERVERLESS_LANTERN -> ServerlessSidecar.profile(advanced = AetherSettings(alias = title)).let { p ->
                p.copy(extraSettings = org.json.JSONObject(p.extraSettings).put(ServerlessSidecar.KEY_LANTERN_FALLBACK, true).toString())
            }
            PSIPHON -> PsiphonSidecar.profile()
            // Placeholder until a server has ECH (missingDependency() then explains); resolve() reads the real config.
            PERSONAL_ECH -> VlessProfile(name = title, address = "127.0.0.1", port = 443, uuid = "00000000-0000-0000-0000-000000000000",
                security = "tls", sni = "personal-ech.invalid")
            // Placeholder until a relay is connected (missingDependency() explains); resolve() reads the real one.
            CLOUDFLARE_RELAY, CLOUDFLARE_RELAY_LANTERN -> VlessProfile(name = title, address = "127.0.0.1", port = 443, uuid = "00000000-0000-0000-0000-000000000000",
                transport = "ws", security = "tls", sni = "cloudflare-relay.invalid")
            SHIROKHORSHID -> ShirokhorshidSidecar.profile()
            PSIPHON_RADIANCE -> ChainRunner.profile(EngineChain.Chain(listOf(
                EngineChain.Hop(PsiphonSidecar.ID), EngineChain.Hop(RadianceSidecar.id)
            )), titleOf = EngineChain::titleOf).copy(name = title)
            RADIANCE -> RadianceSidecar.profile()
            SHIROKHORSHID_RADIANCE -> ChainRunner.profile(EngineChain.Chain(listOf(
                EngineChain.Hop(ShirokhorshidSidecar.ID), EngineChain.Hop(RadianceSidecar.id)
            )), titleOf = EngineChain::titleOf).copy(name = title)
            AETHER_LANTERN -> AetherSidecar.profile(transport = "h2", advanced = AetherSettings(alias = title)).let { p ->
                p.copy(extraSettings = org.json.JSONObject(p.extraSettings)
                    .put(com.example.vpn.sidecar.LanternRelayHop.EXTRA, true).toString())
            }
            else -> AetherSidecar.profile(
                transport = requireNotNull(aetherTransport),
                advanced = AetherSettings(
                    alias = title,
                    psiphon = if (this == AETHER_PSIPHON) "chain" else "off",
                    tor = if (this == AETHER_TOR) "chain" else "off"
                )
            )
        }.copy(id = id)

        fun missingDependency(): String? = when (this) {
            AETHER_PSIPHON -> com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(PSIPHON.profile())
            AETHER_TOR -> com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(TOR_SNOWFLAKE.profile())
            TOR_WEBTUNNEL -> if (BuiltinConnections.webTunnelBridges().isEmpty()) "No WebTunnel bridges are bundled in this build." else null
            AETHER_LANTERN, SHIROKHORSHID_RADIANCE, SERVERLESS_LANTERN -> com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(RADIANCE.profile())
            PERSONAL_ECH -> if (com.example.vpn.smartsni.PersonalEch.available()) null
                else "Turn on ECH for your server in Panels → My Servers first."
            CLOUDFLARE_RELAY, CLOUDFLARE_RELAY_LANTERN -> if (CloudflareRelayRuntime.available()) null
                else "Connect your Cloudflare account in Panels → Cloudflare first."
            else -> null
        }
    }

    /** The bundled public WebTunnel bridge lines (at most [MAX_WEBTUNNEL_BRIDGES]); empty where assets are absent. */
    fun webTunnelBridges(): List<String> =
        com.example.vpn.smart.RecoveryEngineCatalog.webTunnelSeeds().distinct().take(MAX_WEBTUNNEL_BRIDGES)

    /** Tor tries every bridge line it is given; the TLS pre-check orders them, so a dozen is plenty. */
    const val MAX_WEBTUNNEL_BRIDGES = 12

    /**
     * Why the connection [id] must not start, when it is a built-in that did not resolve here ([resolved] false), such as
     * Personal server (ECH) with no ECH server or Cloudflare relay with no relay; null otherwise. Build 187 emulator test
     * (2026-12-02): a Connect for either fell through to the selected or first saved config (a free VLESS node ran under
     * the relay's pick). A built-in pick is exact, so the service fails with this text instead. Pure but for [reasonOf].
     */
    fun unavailablePick(id: String?, resolved: Boolean,
                        reasonOf: (ConfigFreeMethod) -> String? = { it.missingDependency() },
                        resolvedProfile: VlessProfile? = null): String? {
        if (id.isNullOrBlank() || !isBuiltin(id)) return null
        val method = ConfigFreeMethod.entries.firstOrNull { it.id == id }
        // 2026-12-03 emulator test: a Connect intent for Personal server (ECH) / Cloudflare relay that is not set up ran
        // the 127.0.0.1 placeholder for 33 s. A resolved pick still fails when its dependency is missing (the check the
        // picker and fallbackProfile already make) or when what resolved is the placeholder itself.
        if (resolved && method?.let(reasonOf).isNullOrBlank() && !isPlaceholder(resolvedProfile)) return null
        val title = method?.title ?: if (id == DIRECT) ConfigFreeMethod.SERVERLESS.title else ConfigFreeMethod.AETHER_WARP.title
        val reason = method?.let(reasonOf)?.trim()?.takeIf { it.isNotEmpty() } ?: "it is not available in this build."
        return "$title cannot start: $reason No other connection was started."
    }

    /** Host names of the not-set-up placeholders of [ConfigFreeMethod.profile] (never dialable). */
    private val PLACEHOLDER_SNI = setOf("personal-ech.invalid", "cloudflare-relay.invalid")

    /** [p] is a built-in's not-set-up placeholder (loopback address, `.invalid` SNI): it must never run. */
    fun isPlaceholder(p: VlessProfile?): Boolean = p != null && p.address == "127.0.0.1" && p.sni in PLACEHOLDER_SNI

    /** Whether [id] is one of the built-in (config-free) connections rather than a saved config. */
    fun isBuiltin(id: String?): Boolean = id != null && (id == AETHER || id == DIRECT || ConfigFreeMethod.entries.any { it.id == id })

    fun resolve(context: Context, id: String): VlessProfile? {
        if (id == com.example.vpn.antisanction.AntiSanctionChain.PROFILE_ID) return com.example.vpn.antisanction.AntiSanctionChain.profile()
        ConfigFreeMethod.entries.firstOrNull { it.id == id }?.let { method ->
            return when (method) {
                ConfigFreeMethod.AETHER_WARP -> resolve(context, AETHER)?.copy(id = id)
                ConfigFreeMethod.SERVERLESS -> resolve(context, DIRECT)?.copy(id = id)
                // The user's Direct settings, plus the Lantern fallback.
                ConfigFreeMethod.SERVERLESS_LANTERN -> resolve(context, DIRECT)?.let { p ->
                    p.copy(id = id, name = method.title, extraSettings = org.json.JSONObject(p.extraSettings)
                        .put(ServerlessSidecar.KEY_LANTERN_FALLBACK, true).toString())
                } ?: method.profile()
                ConfigFreeMethod.SHIROKHORSHID -> ShirokhorshidSidecar.profile(ShirokhorshidSettings.load(context)).copy(id = id)
                // The ECH-enabled server that is not failing here; ECH itself is added at connect (PersonalEch).
                ConfigFreeMethod.PERSONAL_ECH -> com.example.vpn.smartsni.PersonalEch.profile(BuiltinMethodMemory.network())
                    ?.copy(id = id, name = method.title)
                // The relay through this network's best scanned Cloudflare edge (or its own name when none is kept).
                ConfigFreeMethod.CLOUDFLARE_RELAY, ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN -> CloudflareRelayRuntime.profile(BuiltinMethodMemory.network())
                    ?.copy(id = id, name = method.title)
                else -> method.profile()
            }
        }
        if (id != AETHER && id != DIRECT) return null
        val p = context.getSharedPreferences("galaxy_connections", Context.MODE_PRIVATE)
        return runCatching {
            val family = p.getString(if (id == DIRECT) "direct_family" else "aether_family", p.getString("family", "auto"))
                .takeIf { it in AetherSidecar.families } ?: "auto"
            fun advanced(key: String) = AetherSettings.read(org.json.JSONObject(p.getString(key, "{}") ?: "{}"))
            if (id == AETHER) AetherSidecar.profile(
                p.getString("transport", "auto").takeIf { it in AetherSidecar.transports } ?: "auto",
                family, AetherSidecar.savedFragment(p.getBoolean("fragment", AetherSidecar.DEFAULT_FRAGMENT),
                    p.getBoolean(AetherSidecar.FRAGMENT_CHOSEN, false)), advanced("aether_advanced")
            ) else ServerlessSidecar.profile(
                p.getString("variant", "auto").takeIf { it in ServerlessSidecar.variants } ?: "auto",
                family, p.getBoolean("vpnFallback", false),
                p.getString("direct_resolver", "auto").takeIf { it in ServerlessSidecar.resolvers } ?: "auto",
                advanced("direct_advanced"),
                ServerlessSidecar.decoySni(p.getString("direct_decoy_sni", null))
            )
        }.getOrElse { if (id == AETHER) AetherSidecar.profile() else ServerlessSidecar.profile() }
    }
}
