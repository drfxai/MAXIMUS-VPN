package com.example.vpn.subscription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder
import java.util.Base64

/** Nodes > Add / Add subscription: the subscription inside what was pasted. Shared with core (desktop). */
class PastedSubscriptionTest {
    private val vless = "vless://11111111-2222-3333-4444-555555555555@edge.example.com:443?type=ws&security=tls#node"
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    @Test fun aPlainAddressWithMirrorsIsOneSubscription() {
        val f = PastedSubscription.find("https://sub.example.com/s/abc\nhttps://mirror.example.net/s/abc, https://sub.example.com/s/abc")!!
        assertEquals("https://sub.example.com/s/abc", f.url)
        assertEquals(listOf("https://mirror.example.net/s/abc"), f.mirrors)
        assertFalse(f.embedded)
        assertNull(f.name)
    }

    @Test fun anAddressInsideAMessageIsFound() {
        val f = PastedSubscription.find("Your subscription link: https://panel.example.com/sub/u-123?token=x (valid 30 days).\nBackup: https://cdn.example.org/sub/u-123.")!!
        assertEquals("https://panel.example.com/sub/u-123?token=x", f.url)
        assertEquals(listOf("https://cdn.example.org/sub/u-123"), f.mirrors)
        assertTrue(f.embedded)
    }

    @Test fun persianMessageAroundTheAddress() {
        val f = PastedSubscription.find("لینک اشتراک شما:\nhttps://panel.example.com/sub/abc\nاعتبار ۳۰ روز")!!
        assertEquals("https://panel.example.com/sub/abc", f.url)
        assertTrue(f.embedded)
    }

    @Test fun appImportLinksCarryTheAddressAndName() {
        val url = "https://sub.example.com/s/abc?token=1&x=2"
        val clash = PastedSubscription.find("clash://install-config?url=${enc(url)}&name=${enc("My panel")}")!!
        assertEquals(url, clash.url)
        assertEquals("My panel", clash.name)
        val singBox = PastedSubscription.find("sing-box://import-remote-profile?url=${enc(url)}#${enc("Box")}")!!
        assertEquals(url, singBox.url)
        assertEquals("Box", singBox.name)
        val hiddify = PastedSubscription.find("hiddify://import/$url")!!
        assertEquals(url, hiddify.url)
        assertNull(hiddify.name)
        assertEquals(url, PastedSubscription.find("v2rayng://install-config?url=${enc(url)}")!!.url)
        assertEquals(url, PastedSubscription.find("  maximus://import?url=${enc(url)}  ")!!.url)
    }

    @Test fun configurationsAreLeftToTheImporter() {
        assertNull(PastedSubscription.find(vless))
        assertNull(PastedSubscription.find("$vless\ntrojan://pw@example.org:443#t"))
        // A share link whose name or path holds an address stays a config.
        assertNull(PastedSubscription.find("vless://11111111-2222-3333-4444-555555555555@a.example:443?path=/x#https://b.example/sub"))
        assertNull(PastedSubscription.find("Config: $vless more at https://site.example.com"))
        assertNull(PastedSubscription.find("{\"outbounds\":[{\"protocol\":\"vless\",\"tag\":\"https://x.example\"}]}"))
        assertNull(PastedSubscription.find("proxies:\n  - name: a\n    server: https://x.example\n"))
        assertNull(PastedSubscription.find(Base64.getEncoder().encodeToString(vless.toByteArray())))
        // An import link that carries configs, not a subscription.
        assertNull(PastedSubscription.find("maximus://import?url=${enc(vless)}"))
    }

    @Test fun localAndEmptyInputsAreRefused() {
        assertNull(PastedSubscription.find(""))
        assertNull(PastedSubscription.find("   "))
        assertNull(PastedSubscription.find("just some words"))
        assertNull(PastedSubscription.find("https://127.0.0.1/sub"))
        assertNull(PastedSubscription.find("Router: http://192.168.1.1/admin"))
        assertNull(PastedSubscription.find("clash://install-config?url=${enc("https://10.0.0.5/sub")}"))
        assertNull(PastedSubscription.find("x".repeat(PastedSubscription.MAX_TEXT + 1) + " https://a.example.com/sub"))
        // A local address beside a real one: only the real one is kept.
        val f = PastedSubscription.find("Panel http://192.168.1.1 sub https://panel.example.com/s/1")!!
        assertEquals("https://panel.example.com/s/1", f.url)
        assertTrue(f.mirrors.isEmpty())
    }

    @Test fun trailingPunctuationIsNotPartOfTheAddress() {
        assertEquals("https://a.example/b", PastedSubscription.trimUrl("https://a.example/b)."))
        assertEquals("https://a.example/b(1)", PastedSubscription.trimUrl("https://a.example/b(1)"))
        assertEquals("https://a.example/b", PastedSubscription.trimUrl("https://a.example/b،"))
    }

    @Test fun atMostEightAddresses() {
        val text = "links: " + (1..12).joinToString(" ") { "https://m$it.example.com/s" }
        val f = PastedSubscription.find(text)!!
        assertEquals(PastedSubscription.MAX_URLS, 1 + f.mirrors.size)
    }
}
