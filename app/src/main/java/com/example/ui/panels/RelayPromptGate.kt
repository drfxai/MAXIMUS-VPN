package com.example.ui.panels

import com.example.data.model.ConnectionStatus
import com.example.vpn.verify.RouteVerification

/**
 * When the "Get a free private relay" sheet ("You're connected…") may open. Build 196 Iran retest: it opened while Home
 * still said VERIFYING TRAFFIC. Only a connection whose traffic was verified counts, and only once that state has held
 * for [SETTLE_MS] (a brief CONNECTED before a re-check does not). Pure.
 */
object RelayPromptGate {
    const val SETTLE_MS = 3_000L

    private val VERIFIED = setOf(
        RouteVerification.BIDIRECTIONAL_VERIFIED, RouteVerification.DEVICE_TRAFFIC_VERIFIED,
        RouteVerification.ENGINE_PROXY_VERIFIED, RouteVerification.TUNNEL_TRAFFIC_VERIFIED,
        RouteVerification.REVIVED_AND_VERIFIED
    )

    fun verified(status: ConnectionStatus, verification: RouteVerification): Boolean =
        status == ConnectionStatus.CONNECTED && verification in VERIFIED
}
