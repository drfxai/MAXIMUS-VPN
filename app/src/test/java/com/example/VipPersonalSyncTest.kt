package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.database.AppDatabase
import com.example.data.repository.ServerRepository
import com.example.data.repository.SubscriptionRepository
import com.example.vpn.subscription.OfficialSequences
import com.example.vpn.subscription.OfficialSigning
import com.example.vpn.subscription.SubscriptionManager
import com.example.vpn.subscription.VipEntitlementRefused
import com.example.vpn.subscription.VipPersonalSource
import com.example.vpn.subscription.VipSubscription
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * The VIP subscription comes from the personal signed link when this install has an account, and from the shared
 * /vip.signed when it has none or the personal link fails: nobody is locked out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VipPersonalSyncTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val publicKey = java.util.Base64.getEncoder().encodeToString(keys.public.encoded)
    private val now = System.currentTimeMillis()
    private val account = "0123456789abcdef0123456789abcdef"

    private lateinit var db: AppDatabase
    private lateinit var servers: ServerRepository
    private lateinit var subscriptions: SubscriptionRepository
    private val sequences = OfficialSequences.InMemory()
    private val served = mutableMapOf<String, String>()

    private fun link(n: Int) =
        "vless://11111111-1111-1111-1111-111111111111@198.51.100.$n:443?security=reality&sni=www.example.com&pbk=abc&sid=ab&type=tcp#VIP%20$n"

    private fun envelope(range: IntRange, id: String, accountId: String? = null, tier: String = "", expired: Boolean = false): String =
        envelopeOf(range.map { link(it) }, id, accountId, tier, expired)

    private fun envelopeOf(lines: List<String>, id: String, accountId: String? = null, tier: String = "", expired: Boolean = false): String {
        val payload = java.util.Base64.getEncoder().encodeToString(lines.joinToString("\n").toByteArray())
        val manifest = JSONObject().put("version", 1).put("id", id).put("sequence", now).put("expires", now + 86_400_000L)
            .put("sha256", OfficialSigning.sha256(payload)).apply {
                accountId?.let { put("account", JSONObject().put("id", it).put("plan", "launch_free").put("mode", "free").put("devices", 2).put("device_limit", 3).put("tier", tier).put("expired", expired)) }
            }.toString()
        val sig = java.util.Base64.getEncoder().encodeToString(
            Signature.getInstance("SHA256withECDSA").run { initSign(keys.private); update(manifest.toByteArray()); sign() })
        return JSONObject().put("manifest", manifest).put("signature", sig).put("payload", payload).toString()
    }

    private class FakeSource(val answer: () -> Pair<String, String>?) : VipPersonalSource {
        var seen: OfficialSigning.AccountInfo? = null
        override fun fetch() = answer()
        override fun verified(info: OfficialSigning.AccountInfo) { seen = info }
    }

    private fun manager(source: VipPersonalSource?, vipActive: () -> Boolean = { false }) = SubscriptionManager(
        subscriptions, servers,
        download = { url -> served[url] ?: throw java.io.IOException("unreachable") },
        staggerMs = 10,
        freeListEnabled = { true },
        lastKnownGood = { null },
        inUseIds = { emptySet() },
        retainedStore = null,
        intelSink = null,
        officialKey = publicKey,
        officialSequences = sequences,
        officialMirrorBases = "",
        vipPersonal = { source },
        vipActive = vipActive
    )

    private suspend fun vip() = servers.getProfilesBySubscription(VipSubscription.URL).first()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ServerRepository(db.serverProfileDao())
        subscriptions = SubscriptionRepository(db.subscriptionDao())
        served["${VipSubscription.URL}${OfficialSigning.SUFFIX}"] = envelope(1..2, "official-vip")
    }

    @After fun tearDown() = db.close()

    @Test fun thePersonalSignedListIsUsedWhenTheInstallHasAnAccount() = runBlocking {
        val source = FakeSource { account to envelope(1..4, OfficialSigning.personalId(account), account) }
        val result = manager(source).addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(4, vip().size)
        assertEquals(account, source.seen?.id)
        assertEquals(2, source.seen?.devices)
        assertEquals(now, sequences.last(OfficialSigning.personalId(account)))
    }

    @Test fun withoutAnAccountTheSharedListIsUsed() = runBlocking {
        val result = manager(FakeSource { null }).addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(2, vip().size)
    }

    @Test fun aFailingOrForeignPersonalLinkNeverFallsBackToTheSharedList() = runBlocking {
        // Personal-only VIP: a failing personal link must not substitute the shared list.
        val down = manager(FakeSource { throw java.io.IOException("HTTP 503") }).addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertFalse(down.errorMessage, down.isSuccess)
        assertEquals(0, vip().size)
        val other = "f".repeat(32)
        val foreign = FakeSource { account to envelope(1..6, OfficialSigning.personalId(other), other) }
        val result = manager(foreign).syncSubscription(subscriptions.getSubscriptionByUrl(VipSubscription.URL)!!)
        assertFalse(result.errorMessage, result.isSuccess)
        assertEquals(0, vip().size)
        assertEquals(null, foreign.seen)
    }

    @Test fun anExpiredOrBlockedAccountDoesNotFallBackToTheSharedList() = runBlocking {
        val expired = FakeSource { throw VipEntitlementRefused("plan_expired", "This account's plan has expired.") }
        val result = manager(expired).addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertFalse("an expired account must not get the shared VIP list", result.isSuccess)
        assertEquals(0, vip().size)
    }

    @Test fun activeVipCutsFreeConfigsAndFreeSyncIsNotFetched() = runBlocking {
        // Seed a favourite free config; active VIP must cut it too.
        servers.insertAllWithDeduplication(listOf(com.example.data.model.VlessProfile(
            name = "Free favourite", address = "198.51.100.9", port = 443,
            uuid = "22222222-2222-2222-2222-222222222222", isFavorite = true,
            subscriptionUrl = com.example.vpn.hub.FreeConfigList.URL,
            sourceSubscription = com.example.vpn.hub.FreeConfigList.URL)))
        assertEquals(1, servers.getProfilesBySubscription(com.example.vpn.hub.FreeConfigList.URL).first().size)
        val source = FakeSource { account to envelope(1..6, OfficialSigning.personalId(account), account, tier = "vip") }
        val result = manager(source).addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(6, vip().size)
        assertEquals("free configs are cut while VIP is active", 0,
            servers.getProfilesBySubscription(com.example.vpn.hub.FreeConfigList.URL).first().size)
        // And the free list is not even fetched while VIP is active.
        val free = manager(source, vipActive = { true })
            .addAndSyncSubscription(com.example.vpn.hub.FreeConfigList.NAME, com.example.vpn.hub.FreeConfigList.URL)
        assertEquals(SubscriptionManager.FREE_HIDDEN_VIP, free.errorMessage)
    }

    // ---- build 214 field report: "the VIP section does not update and the configs are not shown"

    private suspend fun seedFour() {
        val ok = manager(FakeSource { account to envelope(1..4, OfficialSigning.personalId(account), account, tier = "vip") })
            .addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)
        assertTrue(ok.errorMessage, ok.isSuccess)
        assertEquals(4, vip().size)
    }

    private suspend fun sub() = subscriptions.getSubscriptionByUrl(VipSubscription.URL)!!

    @Test fun aForcedManualRefreshThatFailsKeepsTheCachedList() = runBlocking {
        seedFour()
        for (source in listOf(
            FakeSource { throw java.io.IOException("HTTP 503: no_configs") },
            FakeSource { throw java.io.IOException("HTTP 401: unknown_device") },
            FakeSource { throw VipEntitlementRefused("plan_expired", "over") },
            FakeSource { account to "not a signed envelope" },
            FakeSource { account to envelope(1..6, OfficialSigning.personalId("f".repeat(32)), "f".repeat(32)) },
            FakeSource { account to envelope(IntRange.EMPTY, OfficialSigning.personalId(account), account, tier = "vip") },
        )) {
            val r = manager(source).syncSubscription(sub(), forceVipReplace = true)
            assertFalse(r.errorMessage, r.isSuccess)
            assertTrue("the real reason is reported: ${r.errorMessage}", !r.errorMessage.isNullOrBlank())
            assertEquals("a failed forced refresh must never wipe the VIP list", 4, vip().size)
        }
    }

    @Test fun losingTheAccountOnThePhoneNeverReplacesTheVipServersWithTheSharedList() = runBlocking {
        seedFour()
        // The account record is gone for a moment (revoked link being restored): the shared list is not used.
        val r = manager(FakeSource { null }).syncSubscription(sub(), forceVipReplace = true)
        assertFalse(r.isSuccess)
        assertEquals(SubscriptionManager.VIP_ACCOUNT_NOT_READY, r.errorMessage)
        assertEquals(4, vip().size)
        assertTrue(vip().all { it.name.startsWith("VIP ") && it.name.substringAfter("VIP ").toInt() in 1..4 })
    }

    @Test fun aVerifiedListReplacesEverythingOnAForcedRefresh() = runBlocking {
        seedFour()
        val r = manager(FakeSource { account to envelope(3..8, OfficialSigning.personalId(account), account, tier = "vip") })
            .syncSubscription(sub(), forceVipReplace = true)
        assertTrue(r.errorMessage, r.isSuccess)
        assertEquals((3..8).map { "VIP $it" }.toSet(), vip().map { it.name }.toSet())
    }

    @Test fun anEndedPlanSaysSoInsteadOfSilentlyShowingFreeServers() = runBlocking {
        seedFour()
        val r = manager(FakeSource { account to envelope(10..12, OfficialSigning.personalId(account), account, tier = "free", expired = true) })
            .syncSubscription(sub())
        assertTrue(r.errorMessage, r.isSuccess)
        assertEquals(SubscriptionManager.VIP_PLAN_ENDED, r.errorMessage)
        assertEquals(3, vip().size)
    }

    // ---- build 216 report: 4 unreadable VLESS configs threw away the whole verified VIP list

    private val template = "vless://{{uuid}}@198.51.100.99:443?security=tls&sni=www.example.com&type=ws#VIP%20Template"

    @Test fun readableConfigsAreAppliedAndUnreadableOnesSkippedWithANote() = runBlocking {
        seedFour()
        val lines = listOf(link(5), link(6), template, template.replace("198.51.100.99", "198.51.100.98"), "vless://broken@:443#VIP%20Broken")
        val r = manager(FakeSource { account to envelopeOf(lines, OfficialSigning.personalId(account), account, tier = "vip") })
            .syncSubscription(sub(), forceVipReplace = true)
        assertTrue(r.errorMessage, r.isSuccess)
        assertEquals(setOf("VIP 5", "VIP 6"), vip().map { it.name }.toSet())
        val note = r.errorMessage.orEmpty()
        assertTrue(note, note.startsWith("VIP list updated; 3 config(s) skipped"))
        assertTrue(note, note.contains("{{uuid}}"))
        assertFalse(note, note.contains("198.51.100"))
    }

    @Test fun aListWithNothingReadableKeepsThePreviousServers() = runBlocking {
        seedFour()
        val r = manager(FakeSource { account to envelopeOf(listOf(template), OfficialSigning.personalId(account), account, tier = "vip") })
            .syncSubscription(sub(), forceVipReplace = true)
        assertFalse(r.isSuccess)
        assertTrue(r.errorMessage, r.errorMessage.orEmpty().contains("could read none"))
        assertEquals(4, vip().size)
    }

    @Test fun skippingNeverRelaxesSignatureChecks() = runBlocking {
        seedFour()
        // A mixed list whose signature does not verify (tampered payload) is refused whole, as before.
        val good = JSONObject(envelopeOf(listOf(link(7), template), OfficialSigning.personalId(account), account, tier = "vip"))
        good.put("payload", java.util.Base64.getEncoder().encodeToString(link(8).toByteArray()))
        val r = manager(FakeSource { account to good.toString() }).syncSubscription(sub(), forceVipReplace = true)
        assertFalse(r.isSuccess)
        assertEquals(4, vip().size)
    }
}
