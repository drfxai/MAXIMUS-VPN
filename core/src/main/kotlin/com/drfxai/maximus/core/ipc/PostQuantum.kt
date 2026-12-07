package com.drfxai.maximus.core.ipc

import com.drfxai.maximus.core.engine.EngineId
import com.example.vpn.sidecar.TlsKeyExchange

/**
 * 2026-12-07: the Windows post-quantum badge ("Protected by post-quantum encryption" under the status on Home), the
 * Android PostQuantumStatus rule. The patched usque (scripts/engines/usque-pq.py) offers X25519MLKEM768 first with X25519
 * as the fallback and prints the key exchange each MASQUE handshake negotiated; the helper keeps the latest report of
 * each running usque ([HelperStatus.keyExchangeGroup]). The badge shows only from that report, never from configuration.
 */
object PostQuantum {
    /**
     * The group the helper reports for the running MASQUE programs' latest handshakes: a hybrid id only when every one
     * of them negotiated a hybrid group; otherwise the first classical one; null when none has reported. Pure.
     */
    fun aggregate(groups: Collection<Int>): Int? = when {
        groups.isEmpty() -> null
        TlsKeyExchange.allHybrid(groups) -> groups.first()
        else -> groups.first { !TlsKeyExchange.isHybrid(it) }
    }

    /** Home shows the badge: connected through the MASQUE (usque) engine whose handshake negotiated a hybrid group. Pure. */
    fun badgeVisible(status: HelperStatus?): Boolean =
        status != null && status.state == TunnelState.CONNECTED && status.current == EngineId.MASQUE.key &&
            TlsKeyExchange.isHybrid(status.keyExchangeGroup)
}
