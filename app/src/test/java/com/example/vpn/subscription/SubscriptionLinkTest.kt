package com.example.vpn.subscription

import com.example.vpn.subscription.SubscriptionLink.Detected
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Subscription link detection, the local-address refusal and the panel headers. Shared with core (Windows). */
class SubscriptionLinkTest {
    private val vless = "vless://3f1a2b4c-5d6e-4f70-8a9b-0c1d2e3f4a5b@example.com:443?security=tls&type=ws#a"

    @Test fun anAddressIsASubscriptionAndLinksAreConfigs() {
        assertEquals(Detected.Subscription("https://panel.example.com/sub/abc"), SubscriptionLink.detect("  https://panel.example.com/sub/abc \n"))
        assertEquals(Detected.Subscription("http://sub.example.org:2096/s/x?format=v2ray"), SubscriptionLink.detect("http://sub.example.org:2096/s/x?format=v2ray"))
        assertTrue(SubscriptionLink.detect(vless) is Detected.Configs)
        assertTrue(SubscriptionLink.detect("$vless\nss://YWVzLTI1Ni1nY206cGFzcw@1.2.3.4:8388#b") is Detected.Configs)
        // A config list that happens to contain an address is still configs, not a subscription.
        assertTrue(SubscriptionLink.detect("https://example.com/sub\n$vless") is Detected.Configs)
        assertTrue(SubscriptionLink.detect("dmxlc3M6Ly9hYmM=") is Detected.Configs)
        assertTrue(SubscriptionLink.detect("proxies:\n  - name: a") is Detected.Configs)
        assertEquals(Detected.Empty, SubscriptionLink.detect("   "))
    }

    @Test fun mirrorsFollowThePrimaryAddress() {
        val d = SubscriptionLink.detect("https://a.example.com/s https://b.example.net/s,https://a.example.com/s\nhttps://127.0.0.1/s")
        assertEquals(Detected.Subscription("https://a.example.com/s", listOf("https://b.example.net/s")), d)
    }

    @Test fun localAndPrivateHostsAreRefused() {
        listOf(
            "http://localhost/sub", "https://127.0.0.1/s", "https://127.8.9.1/s", "http://10.0.0.5/s", "http://172.20.1.1/s",
            "http://192.168.1.1:8080/sub", "http://169.254.169.254/latest/meta-data", "http://0.0.0.0/", "http://[::1]/s",
            "http://[fe80::1]/s", "http://[fd00::5]/s", "http://[::ffff:127.0.0.1]/s", "http://[::ffff:192.168.0.1]/s",
            "http://100.64.0.1/s", "http://2130706433/s", "http://0x7f000001/s", "http://printer.local/s", "http://app.localhost/s",
            "http://metadata.google.internal/computeMetadata",
        ).forEach { url ->
            assertTrue(url, SubscriptionLink.hostRefusal(url) != null)
            assertTrue(url, SubscriptionLink.detect(url) is Detected.Refused)
        }
        listOf("https://sub.example.com/x", "https://1.1.1.1/s", "https://[2606:4700::1111]/s", "http://172.32.0.1/s", "https://cafe.de/s")
            .forEach { assertNull(it, SubscriptionLink.hostRefusal(it)) }
        assertTrue(SubscriptionLink.hostRefusal("ftp://example.com/s") != null)
        assertTrue(SubscriptionLink.hostRefusal("https://user:pw@example.com/s") != null)
    }

    @Test fun titleIsPlainOrBase64() {
        assertEquals("My Panel", SubscriptionLink.title("My Panel"))
        // "base64:" + base64("سرور ویژه")
        val b64 = java.util.Base64.getEncoder().encodeToString("سرور ویژه".toByteArray(Charsets.UTF_8))
        assertEquals("سرور ویژه", SubscriptionLink.title("base64:$b64"))
        assertEquals("Panel", SubscriptionLink.title("base64:" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("Panel".toByteArray())))
        assertNull(SubscriptionLink.title("base64:!!!"))
        assertNull(SubscriptionLink.title("   "))
        assertEquals("a b", SubscriptionLink.title("a\u202E\n b"))
        assertEquals(SubscriptionLink.MAX_TITLE, SubscriptionLink.title("x".repeat(500))!!.length)
    }

    @Test fun headersGiveUsageExpiryIntervalAndSupport() {
        val headers = mapOf(
            "profile-title" to "base64:" + java.util.Base64.getEncoder().encodeToString("VIP".toByteArray()),
            "subscription-userinfo" to "upload=1024; download=2048; total=10737418240; expire=1767225600",
            "profile-update-interval" to "12",
            "support-url" to "https://t.me/support",
        )
        val meta = SubscriptionLink.meta { headers[it] }
        assertEquals("VIP", meta.title)
        assertEquals(3072L, meta.usage!!.used)
        assertEquals(10737418240L, meta.usage!!.total)
        assertEquals(1767225600_000L, meta.usage!!.expiresAtMs)
        assertEquals(12, meta.updateIntervalHours)
        assertEquals("https://t.me/support", meta.supportUrl)
        assertTrue(SubscriptionLink.meta { null }.isEmpty)
        assertNull(SubscriptionLink.supportUrl("javascript:alert(1)"))
        assertEquals("tg://resolve?domain=x", SubscriptionLink.supportUrl("tg://resolve?domain=x"))
        assertNull(SubscriptionLink.updateIntervalHours("0"))
        assertNull(SubscriptionLink.usage("garbage"))
    }

    @Test fun userAgentDefaultsToV2rayNAndStaysOneLine() {
        assertEquals(SubscriptionLink.DEFAULT_USER_AGENT, SubscriptionLink.userAgent(null))
        assertEquals(SubscriptionLink.DEFAULT_USER_AGENT, SubscriptionLink.userAgent("  "))
        assertEquals("ClashMeta/1.18", SubscriptionLink.userAgent("ClashMeta/1.18"))
        assertEquals("sing-boxX-Evil: 1", SubscriptionLink.userAgent("sing-box\r\nX-Evil: 1"))
        assertTrue(SubscriptionLink.DEFAULT_USER_AGENT.startsWith("v2rayN/"))
    }

    @Test fun ipv6LiteralsParse() {
        assertFalse(SubscriptionLink.isRestrictedHost("2001:db8::1"))
        assertTrue(SubscriptionLink.isRestrictedHost("::"))
        assertTrue(SubscriptionLink.isRestrictedHost("not:an:ipv6:zz"))
        assertTrue(SubscriptionLink.isRestrictedHost("64:ff9b::10.0.0.1"))
    }

    @Test fun deviceHeadersCarryAPerHostIdThatIsNotAHardwareId() {
        val id = "UE42LJXu4DbiCaBvQk7Zp2Lw"
        assertTrue(SubscriptionLink.isValidInstallId(id))
        // The same HMAC as hiddify-app's hwidForHost, so a panel sees one id format from both apps.
        assertEquals("ae9437464ea55a0da501d7dc4e89abfe", SubscriptionLink.hwidForHost(id, "panel.example"))
        val h = SubscriptionLink.deviceHeaders(" https://Panel.example:2096/sub/abc?x=1 ", id, "Android", "15", "Google Pixel 8")
        assertEquals("ae9437464ea55a0da501d7dc4e89abfe", h["x-hwid"])
        assertTrue(Regex("^[a-zA-Z0-9=-]{10,64}$").matches(h.getValue("x-hwid")))
        assertEquals("Android", h["x-device-os"]); assertEquals("15", h["x-ver-os"]); assertEquals("Google Pixel 8", h["x-device-model"])
        assertTrue(SubscriptionLink.hwidForHost(id, "other.example") != h["x-hwid"])
        assertTrue(SubscriptionLink.hwidForHost("another-install-id-00000", "panel.example") != h["x-hwid"])
        // Unknown values are left out; a header can never carry a line break.
        val w = SubscriptionLink.deviceHeaders("https://panel.example/s", id, "Windows", "10.0\r\nX-Evil: 1", null)
        assertEquals(setOf("x-hwid", "x-device-os", "x-ver-os"), w.keys)
        assertFalse(w.getValue("x-ver-os").contains('\n'))
        // No valid install id, or no host: nothing is sent.
        assertTrue(SubscriptionLink.deviceHeaders("https://panel.example/s", null, "Android", "15", "x").isEmpty())
        assertTrue(SubscriptionLink.deviceHeaders("https://panel.example/s", "short", "Android", "15", "x").isEmpty())
        assertTrue(SubscriptionLink.deviceHeaders("not a url", id, "Android", "15", "x").isEmpty())
        val ids = (1..50).map { SubscriptionLink.newInstallId() }.toSet()
        assertEquals(50, ids.size)
        assertTrue(ids.all { SubscriptionLink.isValidInstallId(it) })
    }
}
