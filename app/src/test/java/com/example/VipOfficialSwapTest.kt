package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.database.AppDatabase
import com.example.vpn.engine.UniversalImportEngine
import com.example.data.model.VlessProfile
import com.example.data.repository.ServerRepository
import com.example.data.repository.SubscriptionRepository
import com.example.vpn.subscription.OfficialSequences
import com.example.vpn.subscription.OfficialSigning
import com.example.vpn.subscription.OfficialSwap
import com.example.vpn.subscription.SubscriptionManager
import com.example.vpn.subscription.VipSubscription
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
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
 * A verified official list (VIP) is always fully represented in its own subscription, even when the same
 * server was saved earlier from another subscription or a manual import. Dropped favourites stay.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VipOfficialSwapTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val publicKey = java.util.Base64.getEncoder().encodeToString(keys.public.encoded)
    private val now = System.currentTimeMillis()
    private val otherUrl = "https://other.example.com/sub"

    private lateinit var db: AppDatabase
    private lateinit var servers: ServerRepository
    private lateinit var subscriptions: SubscriptionRepository
    private val sequences = OfficialSequences.InMemory()
    private val served = mutableMapOf<String, String>()

    private fun link(n: Int) =
        "vless://11111111-1111-1111-1111-111111111111@198.51.100.$n:443?security=reality&sni=www.example.com&pbk=abc&sid=ab&type=tcp#VIP%20$n"

    private fun envelope(hosts: List<Int>, sequence: Long = now): String {
        val payload = java.util.Base64.getEncoder().encodeToString(hosts.joinToString("\n") { link(it) }.toByteArray())
        val manifest = JSONObject().put("version", 1).put("id", "official-vip").put("sequence", sequence)
            .put("expires", now + 86_400_000L).put("sha256", OfficialSigning.sha256(payload)).toString()
        val sig = java.util.Base64.getEncoder().encodeToString(
            Signature.getInstance("SHA256withECDSA").run { initSign(keys.private); update(manifest.toByteArray()); sign() })
        return JSONObject().put("manifest", manifest).put("signature", sig).put("payload", payload).toString()
    }

    private fun serveVip(hosts: List<Int>, sequence: Long = now) {
        served["${VipSubscription.URL}${OfficialSigning.SUFFIX}"] = envelope(hosts, sequence)
    }

    private fun manager() = SubscriptionManager(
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
        vipPersonal = { null }
    )

    private fun parsed(n: Int, subscriptionUrl: String): VlessProfile =
        UniversalImportEngine.importText(rawText = link(n), sourceFileName = "Other", sourceSubscriptionUrl = subscriptionUrl)
            .validProfiles.single()

    private suspend fun vip() = servers.getProfilesBySubscription(VipSubscription.URL).first()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ServerRepository(db.serverProfileDao())
        subscriptions = SubscriptionRepository(db.subscriptionDao())
    }

    @After fun tearDown() = db.close()

    @Test fun aVipServerAlreadySavedFromAnotherSubscriptionStillAppearsUnderVip() = runBlocking {
        // The same servers as VIP 1 and VIP 2 were imported earlier from another subscription.
        servers.insert(parsed(1, otherUrl))
        servers.insert(parsed(2, otherUrl))
        serveVip((1..4).toList())

        val result = manager().addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL)

        assertTrue(result.errorMessage, result.isSuccess)
        val addresses = vip().map { it.address }.toSet()
        assertEquals((1..4).map { "198.51.100.$it" }.toSet(), addresses)
        // The copies saved from the other subscription are left alone.
        assertEquals(2, servers.getProfilesBySubscription(otherUrl).first().size)
    }

    @Test fun aSecondSyncDoesNotDuplicateServersAlreadySavedFromVip() = runBlocking {
        servers.insert(parsed(1, otherUrl))
        serveVip((1..3).toList())
        val sub = manager().run {
            assertTrue(addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL).isSuccess)
            subscriptions.getSubscriptionByUrl(VipSubscription.URL)!!
        }
        serveVip((1..3).toList(), now + 1)
        assertTrue(manager().syncSubscription(sub).isSuccess)
        assertEquals(3, vip().size)
    }

    @Test fun aDroppedFavouriteIsStillRetainedAndOthersAreRemoved() = runBlocking {
        serveVip((1..3).toList())
        assertTrue(manager().addAndSyncSubscription(VipSubscription.NAME, VipSubscription.URL).isSuccess)
        val favourite = vip().single { it.address == "198.51.100.3" }
        servers.update(favourite.copy(isFavorite = true))

        // The admin replaces 2 and 3 with 4: 2 goes, favourite 3 stays, 4 is added.
        serveVip(listOf(1, 4), now + 1)
        val result = manager().syncSubscription(subscriptions.getSubscriptionByUrl(VipSubscription.URL)!!)

        assertTrue(result.errorMessage, result.isSuccess)
        assertEquals(setOf("198.51.100.1", "198.51.100.3", "198.51.100.4"), vip().map { it.address }.toSet())
        assertTrue(vip().single { it.address == "198.51.100.3" }.isFavorite)
    }

    @Test fun planInsertsFreshServersSavedOnlyElsewhereAndKeepsRetainedRules() {
        val vipUrl = VipSubscription.URL
        val saved = listOf(parsed(1, vipUrl), parsed(2, vipUrl).copy(isFavorite = true), parsed(3, vipUrl))
        val fresh = listOf(parsed(1, vipUrl), parsed(4, vipUrl), parsed(5, vipUrl), parsed(5, vipUrl))
        // 4 is also saved from another subscription; that no longer blocks it.
        val plan = OfficialSwap.plan(saved, fresh, protectedIds = emptySet())

        assertEquals(listOf("198.51.100.4", "198.51.100.5"), plan.insert.map { it.address })
        assertEquals(listOf("198.51.100.3"), plan.delete.map { it.address })
        assertEquals(1, plan.kept)
        assertEquals(1, plan.retained)

        val guarded = OfficialSwap.plan(saved, fresh, protectedIds = setOf(saved[2].id))
        assertTrue(guarded.delete.isEmpty())
        assertEquals(2, guarded.retained)
    }

    @Test fun forceReplacePurgesFavouriteAndProtectedStaleVip() {
        val vipUrl = VipSubscription.URL
        val saved = listOf(parsed(1, vipUrl), parsed(2, vipUrl).copy(isFavorite = true), parsed(3, vipUrl))
        val fresh = listOf(parsed(9, vipUrl))
        val plan = OfficialSwap.plan(saved, fresh, protectedIds = setOf(saved[2].id), forceReplace = true)
        assertEquals(3, plan.delete.size)
        assertEquals(0, plan.retained)
    }
}
