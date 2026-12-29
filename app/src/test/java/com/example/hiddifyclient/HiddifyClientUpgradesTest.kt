package com.example.hiddifyclient

import com.example.core.AppResult
import com.example.data.model.AppSettings
import com.example.data.model.VlessProfile
import com.example.vless.VlessParser
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.smart.SubscriptionGroup
import com.example.vpn.stealth.StealthVariants
import com.example.vpn.stealth.TlsTricks
import com.example.xray.XhttpSplit
import com.example.xray.XrayConfigBuilder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

/** Hiddify-inspired client upgrades: subscription Auto group, XHTTP split up/down, mixed-case SNI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HiddifyClientUpgradesTest {
    private val tls = VlessProfile(
        id = "t1", name = "CDN", address = "cdn.example.com", port = 443,
        uuid = "11111111-2222-3333-4444-555555555555", transport = "xhttp", security = "tls",
        sni = "cdn.example.com", host = "cdn.example.com", fingerprint = "chrome", createdAt = 0L
    )
    private val reality = tls.copy(id = "r1", security = "reality", transport = "tcp", publicKey = "pbk", shortId = "ab",
        flow = "xtls-rprx-vision", sni = "www.example.com", host = "")

    private fun proxy(p: VlessProfile): JSONObject {
        val outbounds = JSONObject(XrayConfigBuilder.buildJson(p, AppSettings())).getJSONArray("outbounds")
        return (0 until outbounds.length()).map { outbounds.getJSONObject(it) }.first { it.optString("tag") == "proxy" }
    }

    // ---- Auto group ----------------------------------------------------------------------------

    @Test fun autoGroupLimitsTheRaceToOneSubscription() {
        val a = tls.copy(id = "a", sourceSubscription = "https://sub.example/auto/")
        val b = tls.copy(id = "b", sourceSubscription = "https://sub.example/auto/")
        val c = tls.copy(id = "c", sourceSubscription = "https://other.example/")
        val d = tls.copy(id = "d")
        val all = listOf(a, b, c, d)
        assertEquals(listOf("a", "b"), SubscriptionGroup.limit(all, "https://sub.example/auto/").map { it.id })
        assertEquals(all, SubscriptionGroup.limit(all, null))
        assertEquals(all, SubscriptionGroup.limit(all, "https://gone.example/"))
        assertNull(SubscriptionGroup.key(d))
        assertEquals("b", SubscriptionGroup.start(listOf(a, b), selectedId = "a") { it.id == "b" }?.id)
        assertEquals("a", SubscriptionGroup.start(listOf(a, b), selectedId = "a") { false }?.id)
        assertFalse(SubscriptionGroup.describe("https://sub.example/auto/secret-token").contains("secret"))
    }

    // ---- XHTTP split ---------------------------------------------------------------------------

    @Test fun splitDownloadRoundTripsAndGetsTheVpnMark() {
        val d = XhttpSplit.Download(address = "direct.example.com", port = 8443, security = "reality", sni = "www.speedtest.net",
            fingerprint = "edge", publicKey = "PBK", shortId = "01", path = "/dl", mode = "stream-one")
        val p = XhttpSplit.withDownload(tls, d)
        val back = XhttpSplit.of(p)!!
        assertEquals("direct.example.com", back.address)
        assertEquals(8443, back.port)
        assertEquals("reality", back.security)
        assertEquals("PBK", back.publicKey)
        assertEquals("/dl", back.path)

        val extra = proxy(p).getJSONObject("streamSettings").getJSONObject("xhttpSettings").getJSONObject("extra")
        val ds = extra.getJSONObject(XhttpSplit.KEY)
        assertEquals(XrayConfigBuilder.SO_MARK_VPN, ds.getJSONObject("sockopt").getInt("mark"))
        assertEquals("xhttp", ds.getString("network"))
        // REALITY download streams get the same post-quantum fingerprint swap as the main stream.
        assertNotEquals("edge", ds.getJSONObject("realitySettings").optString("fingerprint"))

        assertNull(XhttpSplit.of(XhttpSplit.withDownload(p, null)))
    }

    @Test fun splitDownloadSurvivesShareLinksAndIpPinning() {
        val p = XhttpSplit.withDownload(tls, XhttpSplit.Download(address = "direct.example.com", security = "tls", sni = "direct.example.com"))
        val link = VlessParser.toUri(p)
        assertTrue(link.contains("extra="))
        val parsed = (VlessParser.parse(link) as AppResult.Success).data
        assertEquals("direct.example.com", XhttpSplit.of(parsed)?.address)

        assertEquals("direct.example.com", XhttpSplit.downloadHostName(p))
        val pinned = XhttpSplit.pinDownload(p, "198.51.100.7")
        val pd = XhttpSplit.of(pinned)!!
        assertEquals("198.51.100.7", pd.address)
        assertEquals("direct.example.com", pd.sni)
        assertEquals("direct.example.com", pd.host)
        assertNull(XhttpSplit.downloadHostName(pinned))
    }

    // ---- Mixed-case SNI ------------------------------------------------------------------------

    @Test fun mixedCaseKeepsTheNameAndChangesTheCase() {
        val out = TlsTricks.mixedCase("www.example.com", Random(7))
        assertEquals("www.example.com", out.lowercase())
        assertNotEquals("www.example.com", out)
        assertEquals("1.2.3.4", TlsTricks.mixedCase("1.2.3.4"))
    }

    @Test fun hiddifyLinkTricksAreReadAppliedAndExported() {
        val parsed = (VlessParser.parse(
            "vless://11111111-2222-3333-4444-555555555555@cdn.example.com:443?security=tls&type=ws&sni=cdn.example.com&host=cdn.example.com&path=%2F&fp=chrome&mc=1&padsize=50-200#h"
        ) as AppResult.Success).data
        assertTrue(TlsTricks.mixedCaseOn(parsed))
        assertEquals("50-200", TlsTricks.padding(parsed))
        val name = proxy(parsed).getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName")
        assertEquals("cdn.example.com", name.lowercase())
        val again = VlessParser.toUri(parsed)
        assertTrue(again.contains("mc=1"))
        assertTrue(again.contains("padsize=50-200"))
    }

    @Test fun mixedCaseIsALadderStepForTlsOnly() {
        val v = StealthVariants.of(tls.copy(transport = "ws")).firstOrNull { it.key == StealthVariants.MIXED_CASE_SNI }
        assertTrue(v != null && TlsTricks.mixedCaseOn(v.profile))
        assertTrue(StealthVariants.of(reality).none { it.key == StealthVariants.MIXED_CASE_SNI })
        assertFalse(TlsTricks.mixedCaseApplies(reality))
        assertTrue(ProfileExtras.read(TlsTricks.withMixedCase(tls.copy(sni = ""))).optBoolean(ProfileExtras.TLS_MIXED_CASE))
        assertEquals("cdn.example.com", TlsTricks.withMixedCase(tls.copy(sni = "")).sni)
    }
}
