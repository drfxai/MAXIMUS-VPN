package com.example.vpn.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder
import java.util.Base64

/** One-tap import links: every accepted form, and everything that must be refused. Shared with core (desktop). */
class DeepLinkImportTest {
    private val vless = "vless://11111111-2222-3333-4444-555555555555@example.com:443?type=ws&security=tls#node"
    private val trojan = "trojan://pw@example.org:443#t"
    // Browsers send a space as %20 in a URL; a bare '+' stays '+' (Base64 and share links carry it).
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun sub(link: String) = DeepLinkImport.parse(link) as DeepLinkImport.Request.Subscription
    private fun cfg(link: String) = DeepLinkImport.parse(link) as DeepLinkImport.Request.Config

    @Test fun maximusImportQueryUrl() {
        val r = sub("maximus://import?url=${enc("https://sub.example.com/s/abc?token=1&x=2")}&name=${enc("My sub")}")
        assertEquals("https://sub.example.com/s/abc?token=1&x=2", r.url)
        assertEquals("My sub", r.name)
        assertEquals("sub.example.com", r.host)
        assertTrue(!r.insecure)
    }

    @Test fun maximusImportPathKeepsItsOwnQuery() {
        val r = sub("maximus://import/https://sub.example.com/list?token=abc")
        assertEquals("https://sub.example.com/list?token=abc", r.url)
        val e = sub("maximus://import/${enc("https://sub.example.com/list?token=abc")}")
        assertEquals("https://sub.example.com/list?token=abc", e.url)
    }

    @Test fun maximusImportOfAShareLinkIsAConfig() {
        val r = cfg("maximus://import?url=${enc(vless)}")
        assertEquals(1, r.count)
        assertEquals(vless, r.text)
    }

    @Test fun maximusAddBase64InEveryAlphabet() {
        val payload = "$vless\n$trojan\nnot a link"
        val std = Base64.getEncoder().encodeToString(payload.toByteArray())
        val url = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())
        for (b in listOf(std, url, std.trimEnd('='), enc(std))) {
            val r = cfg("maximus://add/$b")
            assertEquals(2, r.count)
            assertEquals("$vless\n$trojan", r.text)
        }
    }

    @Test fun otherClientsLinkFormats() {
        val u = "https://sub.example.com/x"
        assertEquals(u, sub("hiddify://import/$u#Hname").url)
        assertEquals("Hname", sub("hiddify://import/$u#Hname").name)
        assertEquals(u, sub("v2rayng://install-sub?url=${enc(u)}").url)
        assertEquals(u, sub("v2rayng://install-config?url=${enc(u)}").url)
        assertEquals(u, sub("clash://install-config?url=${enc(u)}&name=C").url)
        assertEquals("C", sub("clashmeta://install-config?url=${enc(u)}&name=C").name)
        assertEquals(u, sub("sing-box://import-remote-profile?url=${enc(u)}#S").url)
        assertEquals("S", sub("SING-BOX://import-remote-profile?url=${enc(u)}#S").name)
    }

    @Test fun plainHttpIsAcceptedButFlagged() {
        assertTrue(sub("maximus://import?url=${enc("http://sub.example.com/x")}").insecure)
    }

    @Test fun plainHttpIsRefusedWhereOnlyHttpsWorks() {
        assertNull(DeepLinkImport.parse("maximus://import?url=${enc("http://sub.example.com/x")}", allowHttp = false))
        assertNull(DeepLinkImport.parse("hiddify://import/http://sub.example.com/x", allowHttp = false))
        assertTrue(DeepLinkImport.parse("maximus://import?url=${enc("https://sub.example.com/x")}", allowHttp = false)
            is DeepLinkImport.Request.Subscription)
        // Share links are not URLs to fetch: unaffected.
        assertEquals(1, (DeepLinkImport.parse("maximus://import?url=${enc(vless)}", allowHttp = false) as DeepLinkImport.Request.Config).count)
    }

    @Test fun namesLoseBidiOverridesAndZeroWidthCharacters() {
        val r = sub("maximus://import?url=${enc("https://x.com/s")}&name=${enc("safe\u202Etxt.exe\u200B\u2066x")}")
        assertEquals("safetxt.exex", r.name)
    }

    @Test fun refusesUnsafeOrUnknownLinks() {
        listOf(
            "", "https://example.com", "tg://import?url=https://x.com", "maximus:import?url=https://x.com",
            "maximus://delete?url=${enc("https://x.com")}", "maximus://import", "maximus://import?url=",
            "maximus://import?url=${enc("file:///sdcard/a.txt")}", "maximus://import?url=${enc("javascript:alert(1)")}",
            "maximus://import?url=${enc("content://x/y")}", "maximus://import?url=${enc("https://user:pass@evil.com/x")}",
            "maximus://import?url=${enc("https:///nohost")}", "maximus://import?url=${enc("https://a.com/x y")}",
            "maximus://add/${Base64.getEncoder().encodeToString("hello world".toByteArray())}", "maximus://add/!!!",
            "hiddify://install-config?url=${enc("https://x.com")}", "v2rayng://import/${enc("https://x.com")}",
            "clash://import-remote-profile?url=${enc("https://x.com")}", "vless://not-an-import",
            "maximus://import?url=${enc("vless://")}",
        ).forEach { assertNull(it, DeepLinkImport.parse(it)) }
    }

    @Test fun refusesOversizedInput() {
        assertNull(DeepLinkImport.parse("maximus://import?url=" + enc("https://x.com/" + "a".repeat(DeepLinkImport.MAX_LINK))))
    }

    @Test fun namesAreCleanedAndCapped() {
        val r = sub("maximus://import?url=${enc("https://x.com/s")}&name=${enc("a\u0000b\nc" + "z".repeat(200))}")
        assertTrue(r.name.none { it.isISOControl() })
        assertEquals(DeepLinkImport.MAX_NAME, r.name.length)
    }

    @Test fun plusSurvivesInBase64AndLinks() {
        val link = "ss://YWVzLTI1Ni1nY206cGFzcw+@example.com:8388#s"
        assertEquals(link, cfg("maximus://import?url=${link.replace("#", "%23")}").text)
    }

    @Test fun unencodedUrlKeepsItsOwnParameters() {
        val r = sub("v2rayng://install-sub?url=https://x.example.com/sub?token=a&b=c#Mine")
        assertEquals("https://x.example.com/sub?token=a&b=c", r.url)
        assertEquals("Mine", r.name)
        assertEquals("https://x.example.com/s?k=1&t=2", sub("clash://install-config?name=N&url=https://x.example.com/s?k=1&t=2").url)
        assertEquals("N", sub("clash://install-config?name=N&url=https://x.example.com/s?k=1&t=2").name)
        assertEquals("https://x.example.com/x", sub("v2rayng://install-sub/?url=${enc("https://x.example.com/x")}").url)
    }

    @Test fun pathFormNeverReadsTheEmbeddedUrlsQueryAsTheName() {
        val r = sub("maximus://import/https://sub.example.com/s?name=Official")
        assertEquals("https://sub.example.com/s?name=Official", r.url)
        assertEquals("", r.name)
    }

    @Test fun refusesLocalAndPrivateHosts() {
        listOf("http://127.0.0.1:8080/x", "http://localhost/x", "http://LOCALHOST./x", "http://router.local/", "http://a.localhost/",
            "http://192.168.1.1/", "http://10.0.0.5/", "http://172.20.1.1/", "http://169.254.169.254/latest", "http://100.64.0.1/",
            "http://0.0.0.0/", "http://[::1]/x", "http://[fe80::1]/", "http://[fd00::1]/", "http://[::ffff:127.0.0.1]/",
            "http://2130706433/", "http://0x7f.0.0.1/", "http://127.1/", "http://nas.lan/", "http://box.home.arpa/",
        ).forEach { u -> assertNull(u, DeepLinkImport.parse("maximus://import?url=${enc(u)}")) }
        // Public hosts are fine.
        assertEquals("https://8.8.8.8/x", sub("maximus://import?url=${enc("https://8.8.8.8/x")}").url)
        assertEquals("https://[2606:4700::1]/x", sub("maximus://import?url=${enc("https://[2606:4700::1]/x")}").url)
        assertTrue(DeepLinkImport.isLocalAddress(byteArrayOf(127, 0, 0, 1)))
        assertTrue(!DeepLinkImport.isLocalAddress(byteArrayOf(1, 1, 1, 1)))
    }

    @Test fun configsListWhereTrafficGoes() {
        val vmessJson = """{"v":"2","ps":"x","add":"vm.example.net","port":"8443","id":"a"}"""
        val vmess = "vmess://" + Base64.getEncoder().encodeToString(vmessJson.toByteArray())
        val ssLegacy = "ss://" + Base64.getEncoder().encodeToString("aes-256-gcm:pw@ss.example.org:8388".toByteArray()) + "#s"
        val r = cfg("maximus://add/" + Base64.getUrlEncoder().encodeToString("$vless\n$trojan\n$vmess\n$ssLegacy\nhy2://pw@[2001:db8::1]:443".toByteArray()))
        assertEquals(listOf("VLESS \u00B7 example.com:443", "Trojan \u00B7 example.org:443", "VMess \u00B7 vm.example.net:8443",
            "Shadowsocks \u00B7 ss.example.org:8388", "Hysteria2 \u00B7 [2001:db8::1]:443"), r.endpoints.map { it.toString() })
    }

    @Test fun shareLinkDetection() {
        assertTrue(DeepLinkImport.isShareLink(vless))
        assertTrue(DeepLinkImport.isShareLink("HY2://pw@h:443"))
        assertTrue(!DeepLinkImport.isShareLink("https://example.com"))
        assertTrue(!DeepLinkImport.isShareLink("vless://"))
    }
}
