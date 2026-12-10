package com.example.ui.home

import com.example.data.model.AppSettings
import com.example.data.model.RoutingMode

/** The two routing choices on Home: Global (everything through the VPN) or Iran mode (Iranian sites direct). */
enum class HomeRouting { GLOBAL, IRAN }

object HomeRoutingPolicy {
    fun of(mode: RoutingMode): HomeRouting = if (mode.usesGeoFiles) HomeRouting.IRAN else HomeRouting.GLOBAL

    /**
     * The routing mode a tap on [choice] stores, or null when nothing changes. Global is the default
     * "Bypass LAN" mode (LAN can never go through a remote server); Iran mode keeps "+ block ads" if it was set.
     */
    fun modeFor(choice: HomeRouting, current: RoutingMode): RoutingMode? = when (choice) {
        HomeRouting.GLOBAL -> if (current.usesGeoFiles) RoutingMode.RULE_BYPASS_LAN else null
        HomeRouting.IRAN -> if (current.usesGeoFiles) null else RoutingMode.IRAN_DIRECT
    }

    /** GOD MODE and GHOST RIDER send everything through the tunnel whatever is chosen here. */
    fun forcedGlobal(settings: AppSettings): Boolean =
        !com.example.vpn.safety.OperatingModePolicy.of(settings.operationalMode).userRouting
}
