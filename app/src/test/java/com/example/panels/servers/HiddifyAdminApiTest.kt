package com.example.panels.servers

import com.example.panels.servers.panel.HiddifyAdminApi
import com.example.panels.servers.panel.HiddifyScripts
import com.example.panels.servers.panel.HiddifyUsers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/** HiddifyPanel v14.2.0 admin API v2 as the app's panel section uses it. */
class HiddifyAdminApiTest {
    private val adminId = "8b7f6b5a-1234-4567-89ab-1234567890ab"
    private val userId = "1b7f6b5a-1234-4567-89ab-1234567890ab"
    private val admin = "https://panel.example/AdminPath/$adminId/"
    private val base = "https://panel.example/AdminPath/api/v2/admin/"

    private fun userJson(uuid: String = userId, extra: String = "") =
        """{"uuid":"$uuid","name":"Ali","comment":"","enable":true,"status":"active","current_usage_GB":12.5,"usage_limit_GB":50,
           "package_days":30,"remaining_days":21,"start_date":"2026-12-19","expire_date":"2027-01-18","mode":"no_reset",
           "days_to_reset":null,"last_online":"2026-12-27T20:00:00+00:00"$extra}"""

    private fun page(users: String = "[${userJson()}]", canAdd: Boolean = true) =
        """{"users":$users,"can_add":$canAdd,"read_only":false,"link_domains":[
           {"domain":"cdn.example","label":"CDN","kind":"cdn","base":"https://cdn.example/UserPath/"},
           {"domain":"panel.example","label":"panel.example","kind":"current","base":"https://panel.example/UserPath/"},
           {"domain":"bad","base":"http://bad.example/UserPath/"},
           {"domain":"bad2","base":"https://bad2.example/a/b/"}]}"""

    private class Recorder(val handler: (Request, String?) -> Pair<Int, String>) {
        val requests = mutableListOf<Pair<Request, String?>>()
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = req.body?.let { b ->
                val buffer = okio.Buffer(); b.writeTo(buffer)
                if (b.contentType()?.subtype == "gzip") GZIPInputStream(buffer.inputStream()).readBytes().toString(Charsets.UTF_8) else buffer.readUtf8()
            }
            requests += req to body
            val (code, payload) = handler(req, body)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("M")
                .header("Location", "https://evil.example/").body(payload.toResponseBody()).build()
        }.build()
    }

    @Test fun usersPageParsesStatusUsageAndSafeLinkDomainsWithAdminOriginFirst() {
        val rec = Recorder { req, _ ->
            assertEquals(base + "users/", req.url.toString())
            assertEquals(adminId, req.header("Hiddify-API-Key"))
            200 to page()
        }
        val p = HiddifyAdminApi(rec.client).users(admin)
        assertEquals(1, p.users.size)
        val u = p.users[0]
        assertEquals(12.5, u.usageGb, 0.001)
        assertEquals(50.0, u.limitGb, 0.001)
        assertEquals(21, u.remainingDays)
        assertTrue(u.started)
        assertEquals(0.25f, u.usageFraction, 0.001f)
        assertEquals(listOf("https://panel.example/UserPath/", "https://cdn.example/UserPath/"), p.linkDomains.map { it.base })
        val t = java.time.OffsetDateTime.parse("2026-12-27T20:00:00+00:00").toInstant().toEpochMilli()
        assertTrue(u.online(t + 60_000))
        assertFalse(u.online(t + 6 * 60_000))
    }

    @Test fun createPostsOfficialFieldsOnceAndRecoversAnExistingOperation() {
        val rec = Recorder { req, body ->
            if (req.method == "GET") 200 to page(users = "[]")
            else {
                val o = JSONObject(body!!)
                assertEquals(userId, o.getString("uuid"))
                assertEquals(30, o.getInt("package_days"))
                assertEquals(20.5, o.getDouble("usage_limit_GB"), 0.0)
                assertTrue(o.getBoolean("enable"))
                200 to """{"user":${userJson()}}"""
            }
        }
        val u = HiddifyAdminApi(rec.client).createUser(admin, "Ali", 30, 20.5, userId)
        assertEquals(userId, u.uuid)
        assertEquals(listOf("GET", "POST"), rec.requests.map { it.first.method })

        val again = Recorder { req, _ -> assertEquals("GET", req.method); 200 to page(canAdd = false) }
        assertEquals(userId, HiddifyAdminApi(again.client).createUser(admin, "Ali", 30, 20.5, userId).uuid)
        assertEquals(1, again.requests.size)

        val full = Recorder { _, _ -> 200 to page(users = "[]", canAdd = false) }
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi(full.client).createUser(admin, "Ali", 30, 20.5, userId) }
        assertEquals(1, full.requests.size)
    }

    @Test fun editsUseOnePatchWithOnlyTheChangedFields() {
        val rec = Recorder { req, body ->
            assertEquals("PATCH", req.method)
            assertEquals(base + "users/$userId/", req.url.toString())
            val o = JSONObject(body!!)
            assertEquals(setOf("enable", "reset_usage"), o.keys().asSequence().toSet())
            assertFalse(o.getBoolean("enable"))
            200 to """{"user":${userJson(extra = ",\"x\":1").replace("\"enable\":true", "\"enable\":false").replace("\"active\"", "\"disabled\"")}}"""
        }
        val u = HiddifyAdminApi(rec.client).updateUser(admin, userId, HiddifyAdminApi.UserEdit(enable = false, resetUsage = true))
        assertFalse(u.enable)
        assertEquals("disabled", u.status)
        assertEquals(1, rec.requests.size)
    }

    @Test fun editValidationMatchesThePanelLimits() {
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi.UserEdit().toJson() }
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi.UserEdit(packageDays = 10001).toJson() }
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi.UserEdit(limitGb = -1.0).toJson() }
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi.UserEdit(mode = "hourly").toJson() }
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi.UserEdit(name = " ").toJson() }
        val o = HiddifyAdminApi.UserEdit(name = " Sara ", packageDays = 60, limitGb = 0.0, mode = "monthly", resetDays = true).toJson()
        assertEquals("Sara", o.getString("name"))
        assertEquals(60, o.getInt("package_days"))
        assertTrue(o.getBoolean("reset_days"))
    }

    @Test fun deleteIsOneDeleteAndInvalidIdsNeverReachThePanel() {
        val rec = Recorder { req, _ -> assertEquals("DELETE", req.method); 200 to """{"status":200,"msg":"ok"}""" }
        HiddifyAdminApi(rec.client).deleteUser(admin, userId)
        assertEquals(1, rec.requests.size)
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi(rec.client).deleteUser(admin, "../../admin") }
        assertEquals(1, rec.requests.size)
    }

    @Test fun redirectsAreNotFollowedAndErrorsCarryNoBodyOrKeys() {
        for (code in listOf(301, 302, 307, 401, 403, 404, 500)) {
            val rec = Recorder { _, _ -> code to "secret-body $adminId" }
            val e = assertThrows(IOException::class.java) { HiddifyAdminApi(rec.client).users(admin) }
            assertEquals(1, rec.requests.size)
            assertFalse(e.message.orEmpty().contains("secret-body"))
            assertFalse(e.message.orEmpty().contains(adminId))
        }
        // The panel's own one-line reason is shown, with any UUID masked.
        val rec = Recorder { _, _ -> 400 to """{"message":"Active user limit reached for $adminId","detail":{}}""" }
        val e = assertThrows(IOException::class.java) {
            HiddifyAdminApi(rec.client).updateUser(admin, userId, HiddifyAdminApi.UserEdit(enable = true))
        }
        assertTrue(e.message!!.startsWith("Active user limit reached"))
        assertFalse(e.message!!.contains(adminId))
    }

    @Test fun serverStatsAndProtocolSwitches() {
        val stats = HiddifyAdminApi.parseSystemStats(JSONObject("""{"stats":{"system":{"cpu_percent":12.5,"ram_used":1.2,"ram_total":2,
            "disk_used":10,"disk_total":40,"hiddify_used":1.1,"net_total_cumulative_GB":123.4,"total_connections":80,"total_unique_ips":9,
            "load_avg_1min":0.3,"num_cpus":2}},"usage_history":{}}"""))
        assertEquals(80, stats.connections)
        assertEquals(2, stats.cpus)
        assertEquals(123.4, stats.netTotalGb, 0.001)

        val rec = Recorder { req, body ->
            assertEquals("PUT", req.method)
            assertEquals(base + "protocols/", req.url.toString())
            assertEquals(true, JSONObject(body!!).getJSONObject("values").getBoolean("hysteria_enable"))
            200 to """{"items":[{"key":"hysteria_enable","label":"Hysteria2","category":"proxies","enabled":true,"apply_mode":"apply_config"},
                {"key":"bad key","label":"x","enabled":true}],"restart_mode":"apply_config"}"""
        }
        val (list, mode) = HiddifyAdminApi(rec.client).setProtocols(admin, mapOf("hysteria_enable" to true))
        assertEquals(listOf("hysteria_enable"), list.map { it.key })
        assertEquals("apply_config", mode)
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi(rec.client).setProtocols(admin, mapOf("a;b" to true)) }
    }

    @Test fun backupDownloadStreamsJsonOnlyAndRestoreIsTwoChecked() {
        val ok = Recorder { req, _ -> assertEquals(base + "backup/download/", req.url.toString()); 200 to """{"admin_users":[]}""" }
        val out = ByteArrayOutputStream()
        assertTrue(HiddifyAdminApi(ok.client).downloadBackup(admin, out) > 0)
        assertEquals("""{"admin_users":[]}""", out.toString("UTF-8"))
        val html = Recorder { _, _ -> 200 to "<html>login</html>" }
        assertThrows(IOException::class.java) { HiddifyAdminApi(html.client).downloadBackup(admin, ByteArrayOutputStream()) }

        val phone = """{"admin_users":[{"uuid":"x"}],"users":[]}""".toByteArray()
        val rec = Recorder { req, body ->
            assertEquals(base + "backup/restore/", req.url.toString())
            val o = JSONObject(body!!)
            assertTrue(o.getBoolean("dry_run"))
            assertTrue(o.getJSONObject("data").has("admin_users"))
            200 to """{"summary":{"users":3,"admins":1,"domains":2,"settings":40,"nodes":0,"admin_path_changes":true}}"""
        }
        val (summary, token) = HiddifyAdminApi(rec.client).prepareRestore(admin, null, phone,
            HiddifyAdminApi.RestoreOptions(false, false, false), dryRun = true)
        assertEquals(3, summary.users)
        assertTrue(summary.adminPathChanges)
        assertNull(token)
        assertEquals("gzip", rec.requests[0].first.body!!.contentType()!!.subtype)

        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi.validatePhoneBackup("""{"users":[]}""".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) {
            HiddifyAdminApi(rec.client).prepareRestore(admin, "../../etc/passwd", null, HiddifyAdminApi.RestoreOptions(true, true, true), dryRun = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HiddifyAdminApi(rec.client).prepareRestore(admin, "2026_12_27__10_00_00.json", null, HiddifyAdminApi.RestoreOptions(false, false, false), dryRun = false)
        }
        assertEquals(1, rec.requests.size)
    }

    @Test fun userLinksFollowHiddifysUserPage() {
        val l = HiddifyAdminApi.links("https://panel.example/UserPath/", userId, "Ali Reza")
        assertEquals("https://panel.example/UserPath/$userId/", l.page)
        assertEquals("hiddify://import/https://panel.example/UserPath/$userId/#Ali%20Reza", l.hiddifyApp)
        assertEquals("${l.page}sub/", l.sub)
        assertEquals("${l.page}singbox/", l.singbox)
        assertEquals("${l.page}clashmeta/", l.clashMeta)
        assertFalse(l.page.contains(adminId))
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi.links("http://panel.example/UserPath/", userId, "x") }
        assertThrows(IllegalArgumentException::class.java) { HiddifyAdminApi.links("https://panel.example/a/b/", userId, "x") }
    }

    @Test fun searchFilterAndFieldParsing() {
        val now = System.currentTimeMillis()
        val users = listOf(
            HiddifyAdminApi.User("00000000-0000-4000-8000-000000000001", "Ali", status = "active", lastOnlineEpochMs = now - 1000),
            HiddifyAdminApi.User("00000000-0000-4000-8000-000000000002", "Sara", comment = "family", status = "disabled", enable = false),
            HiddifyAdminApi.User("10000000-0000-4000-8000-000000000003", "Reza", status = "expired")
        )
        assertEquals(listOf("Sara"), HiddifyUsers.select(users, "FAMI", HiddifyUsers.Filter.ALL, now).map { it.name })
        assertEquals(listOf("Reza"), HiddifyUsers.select(users, "1000", HiddifyUsers.Filter.ALL, now).map { it.name })
        assertEquals(listOf("Ali"), HiddifyUsers.select(users, "", HiddifyUsers.Filter.ONLINE, now).map { it.name })
        assertEquals("Ali", HiddifyUsers.select(users, "", HiddifyUsers.Filter.ALL, now).first().name)
        val c = HiddifyUsers.counts(users, now)
        assertEquals(1, c.online); assertEquals(1, c.disabled); assertEquals(1, c.expired)
        assertEquals(30, HiddifyUsers.parseDays("۳۰"))
        assertNull(HiddifyUsers.parseDays("0"))
        assertNull(HiddifyUsers.parseDays("10001"))
        assertEquals(1.5, HiddifyUsers.parseGb("1,5")!!, 0.0)
        assertEquals(20.0, HiddifyUsers.parseGb("۲۰")!!, 0.0)
        assertNull(HiddifyUsers.parseGb("0"))
        assertNull(HiddifyUsers.parseGb("1e3"))
        assertEquals("∞", HiddifyUsers.gb(0.0, unlimitedWhenZero = true))
        assertEquals("512 MB", HiddifyUsers.gb(0.5))
    }

    @Test fun pinnedToTheCurrentStableHiddifyRelease() {
        assertEquals("v14.2.0", HiddifyScripts.VERSION)
        assertTrue(Regex("^[0-9a-f]{40}$").matches(HiddifyScripts.VERSION_COMMIT))
        assertTrue(Regex("^[0-9a-f]{64}$").matches(HiddifyScripts.RELEASE_ZIP_SHA256))
        assertNotNull(HiddifyScripts.INSTALLER_SHA256["utils.sh"])
    }
}
