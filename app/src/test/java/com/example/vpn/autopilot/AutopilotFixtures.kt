package com.example.vpn.autopilot

import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile

/** Configs shaped like the build 221 Irancell pool (domain-only hosts, placeholder credentials, no real addresses). */
internal object AutopilotFixtures {
    const val IRANCELL = "cell:43235"
    const val MCI = "cell:43211"

    fun reality(id: String, host: String = "$id.example.org", sni: String = "www.example.com") = VlessProfile(id = id, name = "VIP $id",
        address = host, port = 443, uuid = "placeholder", security = "reality", transport = "tcp", sni = sni, createdAt = 0L)

    fun ws(id: String, host: String = "$id.example.org") = VlessProfile(id = id, name = "VIP $id", address = host, port = 443,
        uuid = "placeholder", security = "tls", transport = "ws", sni = host, path = "/w", createdAt = 0L)

    fun grpc(id: String, host: String = "$id.example.org") = VlessProfile(id = id, name = "VIP $id", address = host, port = 443,
        uuid = "placeholder", security = "tls", transport = "grpc", sni = host, serviceName = "g", createdAt = 0L)

    fun hy2(id: String = "hy2") = VlessProfile(id = id, name = "VIP Hysteria2", address = "hy.example.org", port = 443,
        uuid = "placeholder", protocolType = ProtocolType.HYSTERIA2, transport = "udp", security = "tls", sni = "hy.example.org", createdAt = 0L)

    fun trojanPlain(id: String = "trojan-plain") = VlessProfile(id = id, name = "Trojan plain", address = "t.example.org", port = 80,
        uuid = "placeholder", protocolType = ProtocolType.TROJAN, transport = "tcp", security = "none", createdAt = 0L)

    fun trojanTls(id: String = "trojan-tls") = VlessProfile(id = id, name = "Trojan TLS", address = "t.example.org", port = 443,
        uuid = "placeholder", protocolType = ProtocolType.TROJAN, transport = "tcp", security = "tls", sni = "t.example.org", createdAt = 0L)

    /** A diverse TCP pool: two hosts per carrier, three carriers. */
    val pool: List<VlessProfile> = listOf(reality("r1"), ws("w1"), grpc("g1"), reality("r2"), ws("w2"), grpc("g2"))

    class MemoryStore { var text: String? = null; val load = { text }; val save = { t: String -> text = t } }
}
