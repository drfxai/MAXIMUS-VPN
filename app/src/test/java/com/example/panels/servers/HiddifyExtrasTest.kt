package com.example.panels.servers

import com.example.panels.servers.panel.HiddifyAdminApi
import com.example.panels.servers.panel.HiddifyBulk
import com.example.panels.servers.panel.HiddifyProtocolAdvisor
import com.example.panels.servers.panel.HiddifyWarp
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bulk users, the minimal protocol set, the Telegram bot, DNS-tunnel links and the server WARP endpoint. */
class HiddifyExtrasTest {
    private val adminId = "8b7f6b5a-1234-4567-89ab-1234567890ab"
    private val admin = "https://panel.example/AdminPath/$adminId/"
    private val base = "https://panel.example/AdminPath/api/v2/admin/"

    private fun user(uuid: String, name: String = "u") = HiddifyAdminApi.User(uuid = uuid, name = name, limitGb = 10.0, packageDays = 30)

    private class Recorder(val handler: (Request, String?) -> Pair<Int, String>) {
        val requests = mutableListOf<Pair<Request, String?>>()
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = req.body?.let { b -> val buffer = okio.Buffer(); b.writeTo(buffer); buffer.readUtf8() }
            requests += req to body
            val (code, payload) = handler(req, body)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("M").body(payload.toResponseBody()).build()
        }.build()
    }

    @Test fun bulkNamesFollowHiddifyPadding() {
        assertEquals(listOf("shop"), HiddifyBulk.names("shop", 1))
        val n = HiddifyBulk.names(" shop ", 12)
        assertEquals("shop-01", n.first())
        assertEquals("shop-12", n.last())
        assertEquals(12, n.size)
        assertThrows(IllegalArgumentException::class.java) { HiddifyBulk.names("", 3) }
        assertThrows(IllegalArgumentException::class.java) { HiddifyBulk.names("a", HiddifyBulk.MAX_CREATE + 1) }
    }

    @Test fun operationUuidsAreStablePerOperation() {
        val a = HiddifyBulk.operationUuids("op-1", 3)
        assertEquals(a, HiddifyBulk.operationUuids("op-1", 3))
        assertEquals(3, a.toSet().size)
        assertFalse(a.any { it in HiddifyBulk.operationUuids("op-2", 3) })
        assertTrue(a.all { HiddifyAdminApi.isUuid(it) })
    }

    @Test fun bulkBodiesMatchThePanel() {
        val ids = listOf("1b7f6b5a-1234-4567-89ab-1234567890ab")
        val days = HiddifyBulk.actionBody(HiddifyAdminApi.BulkAction.ADD_DAYS, ids, 30, 0.0)
        assertEquals("add_days", days.getString("action"))
        assertEquals(30, days.getInt("days"))
        val gb = HiddifyBulk.actionBody(HiddifyAdminApi.BulkAction.ADD_GB, ids, 0, 5.5)
        assertEquals("add_limits", gb.getString("action"))
        assertEquals(5.5, gb.getDouble("gb"), 0.0)
        assertEquals(0, gb.getInt("days"))
        assertThrows(IllegalArgumentException::class.java) { HiddifyBulk.validateAmounts(HiddifyAdminApi.BulkAction.ADD_DAYS, 0, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { HiddifyBulk.validateAmounts(HiddifyAdminApi.BulkAction.ADD_GB, 0, -1.0) }
    }

    @Test fun bulkActionChunksAndFallsBackOnOlderPanels() {
        val users = (1..250).map { user(java.util.UUID.nameUUIDFromBytes("u$it".toByteArray()).toString()) }
        val rec = Recorder { req, body ->
            assertEquals(base + "users/bulk/", req.url.toString())
            200 to """{"count":${JSONObject(body!!).getJSONArray("uuids").length()},"activating":false}"""
        }
        val seen = mutableListOf<Int>()
        assertEquals(250, HiddifyAdminApi(rec.client).bulkAction(admin, HiddifyAdminApi.BulkAction.DISABLE, users) { d, _ -> seen += d })
        assertEquals(2, rec.requests.size)
        assertEquals(listOf(200, 250), seen)

        val old = Recorder { req, _ ->
            if (req.url.encodedPath.endsWith("users/bulk/")) 404 to "{}"
            else { assertEquals("PATCH", req.method); 200 to """{"user":{"uuid":"${req.url.pathSegments.dropLast(1).last()}","name":"u","enable":false,"status":"disabled"}}""" }
        }
        assertEquals(2, HiddifyAdminApi(old.client).bulkAction(admin, HiddifyAdminApi.BulkAction.DISABLE, users.take(2)))
        assertEquals(listOf("POST", "PATCH", "PATCH"), old.requests.map { it.first.method })
    }

    @Test fun advisorKeepsOnePathPerRoleAndNeverLeavesNothing() {
        fun sw(key: String, on: Boolean = true) = HiddifyAdminApi.ProtocolSwitch(key, key, "proto", on, "apply")
        val a = HiddifyProtocolAdvisor.advise(listOf(sw("vless_enable"), sw("trojan_enable"), sw("reality_enable"), sw("tcp_enable"),
            sw("xhttp_enable"), sw("ws_enable"), sw("grpc_enable"), sw("hysteria_enable"), sw("tuic_enable"), sw("vmess_enable"),
            sw("tls_mixed_case"), sw("telegram_enable"), sw("shadowsocks2022_enable", false)))
        assertEquals("vless_enable", a.keep[HiddifyProtocolAdvisor.Role.BASE])
        assertEquals("reality_enable", a.keep[HiddifyProtocolAdvisor.Role.REALITY])
        assertEquals("xhttp_enable", a.keep[HiddifyProtocolAdvisor.Role.CDN])
        assertEquals("hysteria_enable", a.keep[HiddifyProtocolAdvisor.Role.UDP])
        assertEquals(setOf("trojan_enable", "ws_enable", "grpc_enable", "tuic_enable", "vmess_enable"), a.turnOff.map { it.key }.toSet())
        assertTrue(a.edits.values.none { it })

        val bare = HiddifyProtocolAdvisor.advise(listOf(sw("hysteria_enable"), sw("vmess_enable")))
        assertTrue(bare.turnOff.isEmpty())
    }

    @Test fun telegramResultNeverEchoesTheToken() {
        val token = "123456789:AAbbccddeeffgghhiijjkkllmmnnooppqqr"
        assertTrue(token.matches(HiddifyAdminApi.BOT_TOKEN))
        val ok = HiddifyAdminApi.parseTelegramResult(JSONObject("""{"telegram":{"ok":true,"username":"@shop_bot","error":null}}"""))
        assertTrue(ok.ok)
        assertEquals("shop_bot", ok.username)
        val bad = HiddifyAdminApi.parseTelegramResult(JSONObject("""{"telegram":{"ok":false,"username":"","error":"Unauthorized $token"}}"""))
        assertFalse(bad.ok)
        assertFalse(bad.error!!.contains(token))
        assertEquals("https://t.me/shop_bot?start=admin_$adminId", HiddifyAdminApi.telegramConnectLink("shop_bot", admin))
        val st = HiddifyAdminApi.parseTelegramState(JSONObject("""{"files":[],"telegram":{"bot":true,"connected":false}}"""))
        assertTrue(st.bot); assertFalse(st.connected)
    }

    @Test fun tunnelLinksKeepOnlyDnsTunnels() {
        val raw = """[
          {"name":"DNSTT","protocol":"dnstt","category":"config","link":"dnstt://abc@t.example?pubkey=x"},
          {"name":"Sub","protocol":"","category":"subscription","link":"https://x.example/sub"},
          {"name":"VLESS","protocol":"vless","category":"config","link":"vless://id@h:443"},
          {"name":"Bad","protocol":"slipstream","category":"config","link":"javascript://alert(1)"},
          {"name":"Slip","protocol":"slipstream","category":"config","link":"slipstream://k@s.example"}]"""
        val links = HiddifyAdminApi.parseTunnelLinks(raw)
        assertEquals(listOf("dnstt", "slipstream"), links.map { it.protocol })
        assertTrue(HiddifyAdminApi.parseTunnelLinks("not json").isEmpty())
    }

    @Test fun warpCandidatesArePublicIpv4Only() {
        assertEquals(listOf("162.159.198.1", "162.159.198.2"),
            HiddifyWarp.candidates("162.159.198.1:443, 162.159.198.2\n10.0.0.1 192.168.1.1 999.1.1.1 example.com 162.159.198.1"))
        assertEquals(HiddifyWarp.MAX_CANDIDATES, HiddifyWarp.candidates((1..10).joinToString(" ") { "8.8.8.$it" }).size)
        assertThrows(IllegalArgumentException::class.java) { HiddifyWarp.tryScript(listOf("127.0.0.1")) }
    }

    @Test fun warpScriptsAreGuardedAndParse() {
        val read = HiddifyWarp.readScript().text
        assertTrue(read.contains("data/services/warp/usque/config.json"))
        assertFalse(read.contains('§'))
        val tryIt = HiddifyWarp.tryScript(listOf("162.159.198.1", "162.159.198.2")).text
        assertTrue(tryIt.contains("for ip in 162.159.198.1 162.159.198.2; do"))
        assertTrue(tryIt.contains("maximus-bak"))
        assertFalse(tryIt.contains("@@"))
        val out = HiddifyWarp.parseOutcome(mapOf("ENGINE" to "usque", "ENDPOINT" to "162.159.198.2", "SERVICE" to "active", "TRACE" to "on",
            "TRY_1" to "162.159.198.1:fail:20000", "TRY_2" to "162.159.198.2:ok:6100", "WINNER" to "162.159.198.2"))
        assertEquals("162.159.198.2", out.winner)
        assertEquals(2, out.attempts.size)
        assertFalse(out.attempts[0].ok)
        assertTrue(out.state.working)
        assertEquals(HiddifyWarp.Engine.USQUE, out.state.engine)
        val off = HiddifyWarp.parseState(mapOf("ENGINE" to "none", "SERVICE" to "none", "TRACE" to ""))
        assertEquals(HiddifyWarp.Engine.NONE, off.engine)
        assertFalse(off.working)
        assertNull(HiddifyWarp.parseOutcome(mapOf("WINNER" to "x")).winner)
    }
}
