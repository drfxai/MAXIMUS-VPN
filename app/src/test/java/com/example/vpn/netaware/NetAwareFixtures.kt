package com.example.vpn.netaware

import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile

/** Configs shaped like the 2026-12-29 Irancell report (domain-only hosts, placeholder credentials). */
internal object NetAwareFixtures {
    const val IRANCELL = "cell:43235"
    const val HOME_WIFI = "wifi:7f3a9c"

    fun hy2(id: String = "hy2-fast", name: String = "US · VIP Hysteria2 Fast") = VlessProfile(id = id, name = name,
        address = "hy.example.org", port = 443, uuid = "placeholder", protocolType = ProtocolType.HYSTERIA2, transport = "udp",
        security = "tls", sni = "hy.example.org", createdAt = 0L)

    fun reality(id: String = "tunnel-reality", name: String = "US · VIP Tunnel Reality") = VlessProfile(id = id, name = name,
        address = "reality.example.org", port = 443, uuid = "placeholder", security = "reality", transport = "tcp",
        sni = "www.example.com", createdAt = 0L)

    fun xhttp(id: String = "tunnel-xhttp", name: String = "US · VIP Tunnel XHTTP") = VlessProfile(id = id, name = name,
        address = "xhttp.example.org", port = 443, uuid = "placeholder", security = "tls", transport = "xhttp",
        sni = "xhttp.example.org", path = "/x", createdAt = 0L)

    fun ws(id: String = "tunnel-ws", name: String = "US · VIP Tunnel WS") = VlessProfile(id = id, name = name,
        address = "ws.example.org", port = 443, uuid = "placeholder", security = "tls", transport = "ws",
        sni = "ws.example.org", path = "/w", createdAt = 0L)

    fun grpc(id: String = "grpc-fast", name: String = "US · VIP gRPC Fast") = VlessProfile(id = id, name = name,
        address = "grpc.example.org", port = 443, uuid = "placeholder", security = "tls", transport = "grpc",
        sni = "grpc.example.org", serviceName = "g", createdAt = 0L)

    /** The same config after a subscription refresh: a new list id, the same content. */
    fun refreshed(p: VlessProfile): VlessProfile = p.copy(id = p.id + "-refreshed", createdAt = 99L)

    /** A family lookup that needs no Android (the real one also asks the engine registry about DNS tunnels). */
    val family: (VlessProfile) -> PathFamily.Family = { if (it.protocolType == ProtocolType.HYSTERIA2) PathFamily.Family.UDP else PathFamily.Family.TCP }

    class MemoryStore { var text: String? = null; val load = { text }; val save = { t: String -> text = t } }
}
