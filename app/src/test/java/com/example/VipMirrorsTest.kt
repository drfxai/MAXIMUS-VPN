package com.example

import com.example.data.model.VlessProfile
import com.example.ui.freeconfigs.FreeNode
import com.example.ui.freeconfigs.NodeHealth
import com.example.ui.vip.VipUiState
import com.example.vpn.subscription.OfficialSigning
import com.example.vpn.subscription.SubscriptionFetcher
import com.example.vpn.subscription.VipBootstrap
import com.example.vpn.subscription.VipBootstrap.Step
import com.example.vpn.subscription.VipMirrorClient
import com.example.vpn.subscription.VipMirrorMemory
import com.example.vpn.subscription.VipMirrors
import com.example.vpn.subscription.VipSubscription
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Every VIP call goes get.drfxai.top -> go.drfxai.top -> workers.dev, moves on at a timeout or 5xx, starts with the
 * address that answered last, accepts a list only when it verifies with the official key whichever address served it,
 * and offers the bootstrap only when the list is empty and every address failed.
 */
class VipMirrorsTest {
    private val get = VipMirrors.PRIMARY
    private val go = VipMirrors.SECONDARY
    private val legacy = VipMirrors.LEGACY

    // ---- order and fallback

    @Test fun theOrderIsGetThenGoThenWorkersDev() {
        assertEquals(listOf("https://get.drfxai.top", "https://go.drfxai.top", "https://maximus-bot.drpouriafx.workers.dev"), VipMirrors.BASES)
        assertEquals(VipSubscription.BASE, legacy)
        assertEquals(listOf("$get/vip", "$go/vip", "$legacy/vip"), VipMirrors.listUrls(null))
        assertEquals(VipSubscription.URL, VipMirrors.listUrls(null).last())
        assertTrue(VipMirrors.BASES.none { it.contains("vpn", ignoreCase = true) && it != legacy })
    }

    @Test fun aTimeoutOrServerErrorMovesToTheNextAddress() {
        val memory = VipMirrorMemory.InMemory()
        val tried = mutableListOf<String>()
        val answer = VipMirrorClient(memory).call { base ->
            tried += base
            when (base) {
                get -> throw java.net.SocketTimeoutException("timeout")
                go -> 502 to "bad gateway"
                else -> 200 to "{\"ok\":true}"
            }
        }
        assertEquals(200 to "{\"ok\":true}", answer)
        assertEquals(listOf(get, go, legacy), tried)
        assertEquals(legacy, memory.lastGood())
    }

    @Test fun theFirstAddressThatAnswersEndsTheCall() {
        val tried = mutableListOf<String>()
        val answer = VipMirrorClient(VipMirrorMemory.InMemory()).call { base -> tried += base; 200 to "store" }
        assertEquals(200 to "store", answer)
        assertEquals(listOf(get), tried)
    }

    @Test fun aClientErrorIsTheWorkersAnswerNotAFailedAddress() {
        val tried = mutableListOf<String>()
        val answer = VipMirrorClient(VipMirrorMemory.InMemory()).call { base -> tried += base; 401 to "{\"error\":\"bad_signature\"}" }
        assertEquals(401, answer.first)
        assertEquals(listOf(get), tried)
    }

    @Test fun theLastGoodAddressIsTriedFirst() {
        assertEquals(listOf(go, get, legacy), VipMirrors.ordered(go))
        assertEquals(listOf(legacy, get, go), VipMirrors.ordered(legacy))
        assertEquals(VipMirrors.BASES, VipMirrors.ordered("https://unknown.example"))
        val memory = VipMirrorMemory.InMemory(go)
        val tried = mutableListOf<String>()
        VipMirrorClient(memory).call { base -> tried += base; 200 to "" }
        assertEquals(listOf(go), tried)
        // It answered nothing now: the next call starts at the one that did.
        VipMirrorClient(memory).call { base -> tried += base; if (base == go) throw java.io.IOException("reset") else 200 to "" }
        assertEquals(get, memory.lastGood())
    }

    @Test fun whenEveryAddressFailsNothingIsRememberedAndTheErrorSurfaces() {
        val memory = VipMirrorMemory.InMemory(go)
        assertThrows(java.io.IOException::class.java) {
            VipMirrorClient(memory).call { throw java.net.UnknownHostException("filtered") }
        }
        assertEquals(go, memory.lastGood())
        val last = VipMirrorClient(VipMirrorMemory.InMemory()).call { base -> (if (base == legacy) 503 else 500) to base }
        assertEquals(503 to legacy, last)
    }

    @Test fun backgroundRetryBacksOff() {
        assertEquals(30_000L, VipMirrors.backoffMs(1))
        assertEquals(120_000L, VipMirrors.backoffMs(2))
        assertEquals(600_000L, VipMirrors.backoffMs(3))
        assertEquals(600_000L, VipMirrors.backoffMs(9))
        assertEquals(6_000L, VipMirrors.ATTEMPT_TIMEOUT_MS)
    }

    @Test fun mirrorsForwardOnlyTheVipPaths() {
        assertTrue(VipMirrors.forwarded("/vip"))
        assertTrue(VipMirrors.forwarded("/vip.signed"))
        assertTrue(VipMirrors.forwarded("/vip/store"))
        assertTrue(VipMirrors.forwarded("/vip/orders/abc/claim"))
        assertFalse(VipMirrors.forwarded("/sub"))
        assertFalse(VipMirrors.forwarded("/admin"))
        assertEquals(get, VipMirrors.baseOf("$get/vip"))
        assertNull(VipMirrors.baseOf("https://get.drfxai.top.evil.example/vip"))
    }

    // ---- signatures do not depend on the host

    @Test fun theOfficialIdIsKeyedByPathNotHost() {
        for (base in VipMirrors.BASES) {
            assertEquals("official-vip", OfficialSigning.idFor("$base/vip"))
            assertEquals("official-vip", OfficialSigning.idFor("$base/vip/"))
            assertEquals("official-vip", OfficialSigning.idFor("$base/vip.signed"))
            assertTrue(OfficialSigning.isOfficial("$base/vip"))
        }
        assertEquals("official-vip", OfficialSigning.idFor("https://maximus-bot.drpouriafx.workers.dev/vip"))
        assertEquals("official-sub", OfficialSigning.idFor("https://maximus-bot.drpouriafx.workers.dev/sub"))
    }

    private val official = ec()
    private val forger = ec()
    private val officialKey = java.util.Base64.getEncoder().encodeToString(official.public.encoded)
    private val now = System.currentTimeMillis()
    private fun ec(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun envelope(payload: String, signer: KeyPair = official, id: String = "official-vip"): String {
        val manifest = JSONObject().put("version", 1).put("id", id).put("sequence", now).put("expires", now + 86_400_000L)
            .put("sha256", OfficialSigning.sha256(payload)).toString()
        val sig = java.util.Base64.getEncoder().encodeToString(
            Signature.getInstance("SHA256withECDSA").run { initSign(signer.private); update(manifest.toByteArray()); sign() })
        return JSONObject().put("manifest", manifest).put("signature", sig).put("payload", payload).toString()
    }

    private fun fetch(served: Map<String, String>): SubscriptionFetcher.Outcome = SubscriptionFetcher(
        download = { url -> OfficialSigning.download(url, { served[it] ?: throw java.io.IOException("unreachable") }, OfficialSigning.idFor(url), 0, officialKey, now).payload },
        count = { body -> body.lines().count { it.contains("://") } },
        staggerMs = 5_000,
        deadlineMs = 20_000
    ).fetch(VipMirrors.listUrls(null))

    @Test fun anInvalidSignatureIsRefusedFromEveryMirror() {
        val list = "vless://a@198.51.100.1:443#A\nvless://b@198.51.100.2:443#B"
        val bad = mapOf(
            "$get/vip.signed" to envelope(list, signer = forger),
            "$go/vip.signed" to list,
            "$legacy/vip.signed" to envelope(list, id = "official-sub")
        )
        val refused = fetch(bad)
        assertTrue(refused is SubscriptionFetcher.Outcome.AllFailed)
        assertEquals(3, refused.failures.size)
        // A good copy on the last address is still found behind two bad ones.
        val fixed = fetch(bad + ("$legacy/vip.signed" to envelope(list)))
        assertTrue(fixed is SubscriptionFetcher.Outcome.Fetched)
        assertEquals("$legacy/vip", (fixed as SubscriptionFetcher.Outcome.Fetched).url)
        // And the same signed copy verifies from the first mirror.
        val viaGet = fetch(mapOf("$get/vip.signed" to envelope(list))) as SubscriptionFetcher.Outcome.Fetched
        assertEquals("$get/vip", viaGet.url)
    }

    // ---- bootstrap and help

    @Test fun bootstrapOnlyWhenTheListIsEmptyAndEveryMirrorFailed() {
        fun step(servers: Boolean = false, fetching: Boolean = false, failed: Boolean = true, configured: Boolean = true,
                 available: Boolean = true, tried: Boolean = false) =
            VipBootstrap.decide(servers, fetching, failed, configured, available, tried)
        assertEquals(Step.OFFER_BOOTSTRAP, step())
        assertEquals(Step.SHOW_LIST, step(servers = true))
        assertEquals(Step.LOADING, step(fetching = true))
        assertEquals(Step.LOADING, step(failed = false))
        assertEquals(Step.HELP, step(configured = false))
        assertEquals(Step.HELP, step(available = false))
        assertEquals(Step.HELP, step(tried = true))
    }

    @Test fun theBootstrapConfigComesOnlyFromTheBuild() {
        val link = "vless://11111111-1111-1111-1111-111111111111@198.51.100.9:443?security=tls#bootstrap"
        assertEquals(link, VipBootstrap.config(java.util.Base64.getEncoder().encodeToString(link.toByteArray())))
        assertNull(VipBootstrap.config(""))
        assertNull(VipBootstrap.config("not base64 !!"))
        assertNull(VipBootstrap.config(java.util.Base64.getEncoder().encodeToString("plain text".toByteArray())))
        assertFalse(VipBootstrap.configured(""))
        // Not wired yet: the screen goes to the Telegram help instead of offering a button that cannot run.
        assertFalse(VipBootstrap.runner.available)
        assertEquals("https://t.me/DrFXAi", VipBootstrap.telegramUrl(""))
        assertEquals("https://t.me/SomeBot", VipBootstrap.telegramUrl("https://t.me/SomeBot"))
        assertEquals("https://t.me/DrFXAi", VipBootstrap.telegramUrl("https://evil.example/x"))
    }

    @Test fun cachedServersStayOnScreenWhenEveryMirrorFails() {
        val node = FreeNode(VlessProfile(id = "v", name = "v", address = "203.0.113.1", port = 443, uuid = "u", security = "reality"), null, null, NodeHealth.QUEUED)
        val failedWithCache = VipUiState(loading = false, nodes = listOf(node), listFailed = true, bootstrapConfigured = true, bootstrapAvailable = true)
        assertEquals(Step.SHOW_LIST, failedWithCache.emptyStep)
        val failedEmpty = VipUiState(loading = false, listFailed = true)
        assertEquals(Step.HELP, failedEmpty.emptyStep)
        assertEquals(Step.OFFER_BOOTSTRAP, failedEmpty.copy(bootstrapConfigured = true, bootstrapAvailable = true).emptyStep)
        assertEquals(Step.LOADING, VipUiState(loading = false, syncing = true, listFailed = true).emptyStep)
    }
}
