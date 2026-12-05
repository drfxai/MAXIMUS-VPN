package com.drfxai.maximus.core

import com.drfxai.maximus.core.link.ClashYaml
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.link.SubscriptionDecoder
import com.drfxai.maximus.core.link.SubscriptionUrl
import com.drfxai.maximus.core.store.DataProtector
import com.drfxai.maximus.core.store.NodeStore
import com.example.vpn.subscription.SubscriptionLink
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

/** Subscription formats beyond share links (Clash/Mihomo YAML, SIP008) and the panel headers kept per subscription. */
class SubscriptionFormatsTest {
    private val uuid = "3f1a2b4c-5d6e-4f70-8a9b-0c1d2e3f4a5b"

    private val clash = """
        mixed-port: 7890
        proxies:
          - name: "SS one"
            type: ss
            server: 1.2.3.4
            port: 8388
            cipher: aes-256-gcm
            password: "p@ss:word"
          - {name: VLESS WS, type: vless, server: cdn.example.com, port: 443, uuid: $uuid, network: ws, tls: true, servername: sni.example.com, client-fingerprint: chrome, ws-opts: {path: /ws, headers: {Host: h.example.com}}}
          - name: reality
            type: vless
            server: 5.6.7.8
            port: 443
            uuid: $uuid
            network: tcp
            flow: xtls-rprx-vision
            tls: true
            servername: www.microsoft.com
            reality-opts:
              public-key: ${Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })}
              short-id: ab12
          - name: trojan grpc
            type: trojan
            server: t.example.com
            port: 443
            password: secret
            network: grpc
            grpc-opts:
              grpc-service-name: svc
          - name: vm
            type: vmess
            server: v.example.com
            port: 80
            uuid: $uuid
            alterId: 0
            cipher: auto
          - name: hy
            type: hysteria2
            server: h.example.com
            port: 443
            password: pw
            alpn:
              - h3
          - name: tu
            type: tuic
            server: tu.example.com
            port: 443
            uuid: $uuid
            password: pw
          - name: unknown
            type: snell
            server: s.example.com
            port: 1
        proxy-groups:
          - name: auto
            type: url-test
            proxies: [SS one]
        rules:
          - MATCH,auto
    """.trimIndent()

    @Test fun clashYamlBecomesNodes() {
        val r = SubscriptionDecoder.decode(clash)
        assertEquals(r.errors.toString(), 7, r.nodes.size)
        assertEquals(listOf("SS one", "VLESS WS", "reality", "trojan grpc", "vm", "hy", "tu"), r.nodes.map { it.name })
        assertTrue(r.errors.single().contains("snell"))
        val ss = r.nodes[0].outbound
        assertEquals("p@ss:word", ss["password"]!!.jsonPrimitive.content)
        val ws = r.nodes[1].outbound
        assertEquals("ws", ws["transport"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("/ws", ws["transport"]!!.jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals("sni.example.com", ws["tls"]!!.jsonObject["server_name"]!!.jsonPrimitive.content)
        assertTrue(r.nodes[1].cdnTransport)
        assertNotNull(r.nodes[2].outbound["tls"]!!.jsonObject["reality"])
        assertEquals("svc", r.nodes[3].outbound["transport"]!!.jsonObject["service_name"]!!.jsonPrimitive.content)
        assertEquals(NodeProtocol.VMESS, r.nodes[4].protocol)
        assertEquals(NodeProtocol.HYSTERIA2, r.nodes[5].protocol)
        assertEquals(NodeProtocol.TUIC, r.nodes[6].protocol)
    }

    @Test fun clashYamlAtColumnZeroAndBase64Wrapped() {
        val yaml = "proxies:\n- name: a\n  type: ss\n  server: 9.9.9.9\n  port: 443\n  cipher: chacha20-ietf-poly1305\n  password: x\nrules: []\n"
        assertEquals(1, SubscriptionDecoder.decode(yaml).nodes.size)
        assertEquals(1, SubscriptionDecoder.decode(Base64.getEncoder().encodeToString(yaml.toByteArray())).nodes.size)
        assertTrue(ClashYaml.looksLike(yaml))
    }

    @Test fun sip008BecomesShadowsocksNodes() {
        val doc = """{"version":1,"servers":[
            {"id":"1","remarks":"Tokyo","server":"jp.example.com","server_port":8388,"password":"pw","method":"aes-128-gcm"},
            {"server":"x.example.com","server_port":443,"password":"pw","method":"aes-256-gcm","plugin":"obfs-local","plugin_opts":"obfs=http;obfs-host=a.com"},
            {"server":"bad.example.com"}
        ]}"""
        val r = SubscriptionDecoder.decode(doc)
        assertEquals(2, r.nodes.size)
        assertEquals("Tokyo", r.nodes[0].name)
        assertEquals(NodeProtocol.SHADOWSOCKS, r.nodes[0].protocol)
        assertEquals("obfs-local", r.nodes[1].outbound["plugin"]!!.jsonPrimitive.content)
        assertEquals(1, r.errors.size)
    }

    @Test fun subscriptionUrlsRefuseLocalHosts() {
        assertNotNull(SubscriptionUrl.validate("http://127.0.0.1:2096/sub/x"))
        assertNotNull(SubscriptionUrl.validate("http://192.168.1.10/sub"))
        assertNotNull(SubscriptionUrl.validate("http://[::1]/sub"))
        assertEquals(null, SubscriptionUrl.validate("https://panel.example.com:2096/sub/x"))
    }

    private object Plain : DataProtector {
        override val id = "plain"
        override fun protect(plain: ByteArray) = plain
        override fun unprotect(sealed: ByteArray) = sealed
    }

    @Test fun headersAreKeptAndAnAutoNameTakesTheTitle() {
        val dir = Files.createTempDirectory("subs").toFile()
        try {
            val store = NodeStore(File(dir, "nodes.dat"), Plain)
            val link = "ss://" + Base64.getUrlEncoder().withoutPadding().encodeToString("aes-128-gcm:pw".toByteArray()) + "@1.2.3.4:8388#a"
            val sub = Subscription("s1", "panel.example.com", "https://panel.example.com/sub", autoName = true, userAgent = "ClashMeta")
            val meta = SubscriptionLink.meta(mapOf(
                "profile-title" to "base64:" + Base64.getEncoder().encodeToString("My VIP".toByteArray()),
                "subscription-userinfo" to "upload=10; download=20; total=1000; expire=1767225600",
                "support-url" to "https://t.me/help",
            )::get)
            store.applySubscription(sub, link, 1000, meta)
            val saved = store.load().subscriptions.single()
            assertEquals("My VIP", saved.name)
            assertEquals(30L, saved.usedBytes)
            assertEquals(1000L, saved.totalBytes)
            assertEquals(1767225600_000L, saved.expiresAtMs)
            assertEquals("https://t.me/help", saved.supportUrl)
            assertEquals("ClashMeta", saved.userAgent)
            // The user renamed it while the next update ran: the update keeps the user's name and their other fields.
            store.update { b -> b.copy(subscriptions = b.subscriptions.map { it.copy(name = "Mine", autoName = false, excludedCountries = listOf("IR")) }) }
            store.applySubscription(sub, link, 2000, SubscriptionLink.Meta())
            val again = store.load().subscriptions.single()
            assertEquals("Mine", again.name)
            assertEquals(listOf("IR"), again.excludedCountries)
            assertEquals(30L, again.usedBytes)
            assertEquals(2000L, again.lastUpdatedAt)
        } finally { dir.deleteRecursively() }
    }
}
