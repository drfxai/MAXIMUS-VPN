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

    @Test fun shareLinkDetection() {
        assertTrue(DeepLinkImport.isShareLink(vless))
        assertTrue(DeepLinkImport.isShareLink("HY2://pw@h:443"))
        assertTrue(!DeepLinkImport.isShareLink("https://example.com"))
        assertTrue(!DeepLinkImport.isShareLink("vless://"))
    }
}
