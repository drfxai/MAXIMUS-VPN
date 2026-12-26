package com.example

import com.example.vpn.engine.UniversalImportEngine
import com.example.vpn.subscription.OfficialSwap
import com.example.vpn.subscription.VipSubscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The six live VIP config shapes must all parse and survive a manual-refresh forced replace:
 * Locations shows exactly these six, never a stale subset. Robolectric for android.util.Base64,
 * which the signed manifest payload decoding uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VipSixConfigsTest {
    private val uuid = "11111111-1111-1111-1111-111111111111"
    // Exact live shapes (2026-12-26): hiddify=1 first, unencoded xhttp path, grpc authority/multigun,
    // country-prefixed names for the map pin. Credentials/hosts are placeholders.
    private val links = listOf(
        "vless://$uuid@relay.example.com:443?hiddify=1&fp=firefox&sni=edge.example.com&security=tls&alpn=h2&type=xhttp&mode=auto&path=/abcDEF123&host=edge.example.com&encryption=none#US%20%C2%B7%20VIP%20Tunnel",
        "vless://$uuid@fast.example.com:443?hiddify=1&fp=safari&sni=www.example.com&security=reality&pbk=abcDEF123&sid=abcd&type=tcp&headerType=none&flow=xtls-rprx-vision&encryption=none#US%20%C2%B7%20VIP%20Reality%20Fast",
        "hy2://$uuid@cloud.example.com:36099?sni=fast.example.com&obfs=salamander&obfs-password=secret#US%20%C2%B7%20VIP%20Hysteria2%20Fast",
        "trojan://$uuid@cloud.example.com:443?hiddify=1&fp=chrome&sni=www.example.com&security=reality&pbk=abcDEF123&sid=abcd&type=tcp&headerType=none#US%20%C2%B7%20VIP%20Trojan%20Fast",
        "vless://$uuid@stream.example.com:443?hiddify=1&fp=edge&sni=www.example.com&security=reality&pbk=abcDEF123&sid=abcd&type=xhttp&mode=auto&path=/abcDEF123&host=www.example.com&encryption=none#US%20%C2%B7%20VIP%20XHTTP%20Fast",
        "vless://$uuid@link.example.com:443?hiddify=1&fp=ios&sni=www.example.com&security=reality&pbk=abcDEF123&sid=abcd&type=grpc&serviceName=svc123&mode=multigun&authority=www.example.com&encryption=none#US%20%C2%B7%20VIP%20gRPC%20Fast"
    )

    @Test fun allSixVipShapesParse() {
        val result = UniversalImportEngine.importText(
            rawText = links.joinToString("\n"),
            sourceFileName = "MAXIMUS VIP",
            sourceSubscriptionUrl = VipSubscription.URL
        )
        assertEquals(result.invalidEntries.toString(), 6, result.validProfiles.size)
        assertEquals(0, result.invalidCount)
        assertEquals(
            setOf("US · VIP Tunnel", "US · VIP Reality Fast", "US · VIP Hysteria2 Fast", "US · VIP Trojan Fast", "US · VIP XHTTP Fast", "US · VIP gRPC Fast"),
            result.validProfiles.map { it.name }.toSet()
        )
        assertEquals(4, result.vlessCount)
    }

    @Test fun base64ManifestPayloadParsesAllSix() {
        // The personal signed manifest payload is base64 of the newline-joined links.
        val payload = java.util.Base64.getEncoder().encodeToString(links.joinToString("\n").toByteArray(Charsets.UTF_8))
        val result = UniversalImportEngine.importText(payload, "MAXIMUS VIP", VipSubscription.URL)
        assertEquals(result.invalidEntries.toString(), 6, result.validProfiles.size)
        assertEquals(4, result.vlessCount)
    }

    @Test fun manualRefreshForceReplaceDropsStaleSubset() {
        val fresh = UniversalImportEngine.importText(
            links.joinToString("\n"), "MAXIMUS VIP", VipSubscription.URL
        ).validProfiles
        // The phone is stuck with two stale configs (old names, no country prefix), one a favourite.
        val stale = fresh.filter { it.name in setOf("US · VIP Trojan Fast", "US · VIP Hysteria2 Fast") }
            .mapIndexed { i, p -> p.copy(name = p.name.removePrefix("US · "), isFavorite = i == 0) }
        val plan = OfficialSwap.plan(stale, fresh, protectedIds = setOf(stale[0].id), forceReplace = true)
        assertTrue(plan.retained == 0)
        // Every fresh config not already saved is inserted; with the kept two that is all six.
        assertEquals(4, plan.insert.size)
        assertEquals(6, plan.kept + plan.insert.size)
        // Kept servers are refreshed from the fresh list: the country prefix reaches the phone,
        // while id and favourite flag stay with the saved row.
        assertEquals(2, plan.update.size)
        assertEquals(setOf("US · VIP Trojan Fast", "US · VIP Hysteria2 Fast"), plan.update.map { it.name }.toSet())
        assertEquals(stale.map { it.id }.toSet(), plan.update.map { it.id }.toSet())
        assertEquals(1, plan.update.count { it.isFavorite })
    }
}
