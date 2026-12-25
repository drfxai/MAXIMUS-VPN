package com.example

import com.example.vpn.engine.UniversalImportEngine
import com.example.vpn.subscription.OfficialSwap
import com.example.vpn.subscription.VipSubscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The six live VIP config shapes must all parse and survive a manual-refresh forced replace:
 * Locations shows exactly these six, never a stale subset.
 */
class VipSixConfigsTest {
    private val uuid = "11111111-1111-1111-1111-111111111111"
    private val links = listOf(
        "vless://$uuid@relay.example.com:443?security=tls&sni=relay.example.com&fp=firefox&alpn=h2&type=xhttp&mode=auto&path=%2Fabc&host=relay.example.com&encryption=none#VIP%20Tunnel",
        "vless://$uuid@fast.example.com:443?security=reality&sni=www.example.com&fp=safari&pbk=abc&sid=ab&type=tcp&headerType=none&flow=xtls-rprx-vision&encryption=none#VIP%20Reality%20Fast",
        "hy2://$uuid@cloud.example.com:36099?sni=cloud.example.com&obfs=salamander&obfs-password=secret#VIP%20Hysteria2%20Fast",
        "trojan://$uuid@cloud.example.com:443?security=reality&sni=www.example.com&fp=chrome&pbk=abc&sid=ab&type=tcp&headerType=none#VIP%20Trojan%20Fast",
        "vless://$uuid@stream.example.com:443?security=reality&sni=www.example.com&fp=edge&pbk=abc&sid=ab&type=xhttp&mode=auto&path=%2Fabc&host=stream.example.com&encryption=none#VIP%20XHTTP%20Fast",
        "vless://$uuid@link.example.com:443?security=reality&sni=www.example.com&fp=ios&pbk=abc&sid=ab&type=grpc&serviceName=svc&mode=multigun&encryption=none#VIP%20gRPC%20Fast"
    )

    @Test fun allSixVipShapesParse() {
        val result = UniversalImportEngine.importText(
            rawText = links.joinToString("\n"),
            sourceFileName = "MAXIMUS VIP",
            sourceSubscriptionUrl = VipSubscription.URL
        )
        assertEquals(result.invalidEntries.toString(), 6, result.validProfiles.size)
        assertEquals(
            setOf("VIP Tunnel", "VIP Reality Fast", "VIP Hysteria2 Fast", "VIP Trojan Fast", "VIP XHTTP Fast", "VIP gRPC Fast"),
            result.validProfiles.map { it.name }.toSet()
        )
    }

    @Test fun manualRefreshForceReplaceDropsStaleSubset() {
        val fresh = UniversalImportEngine.importText(
            links.joinToString("\n"), "MAXIMUS VIP", VipSubscription.URL
        ).validProfiles
        // The phone is stuck with two stale configs, one of them a favourite.
        val stale = fresh.filter { it.name in setOf("VIP Trojan Fast", "VIP Hysteria2 Fast") }
            .mapIndexed { i, p -> if (i == 0) p.copy(isFavorite = true) else p }
        val plan = OfficialSwap.plan(stale, fresh, protectedIds = setOf(stale[0].id), forceReplace = true)
        assertTrue(plan.retained == 0)
        // Every fresh config not already saved is inserted; with the kept two that is all six.
        assertEquals(4, plan.insert.size)
        assertEquals(6, plan.kept + plan.insert.size)
    }
}
