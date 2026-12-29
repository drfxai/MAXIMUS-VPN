package com.example.vpn.netaware

/**
 * Keepalive of the proxy connection (issue #463, section 3.9).
 *
 * Carrier NAT on Iranian mobile data drops idle TCP mappings; a tunnel that was quiet for a minute then fails its next
 * request and looks dead to the watchdog. The proxy outbound's TCP socket therefore sends a kernel keepalive after
 * [TCP_IDLE_S] seconds of silence and every [TCP_INTERVAL_S] seconds after that (a 0-byte ACK each, no payload, so the
 * cost is a few hundred bytes a minute on an idle tunnel and nothing while traffic flows). 30 s / 15 s stays well under
 * the shortest carrier NAT timeouts seen (about 60 s) without waking the radio more than a busy app would.
 *
 * The TUN MTU on mobile data stays [com.example.vpn.smart.TunMtuDefaults.CELLULAR_MTU] (1400), unchanged.
 */
object KeepalivePolicy {
    const val TCP_IDLE_S = 30
    const val TCP_INTERVAL_S = 15
}
