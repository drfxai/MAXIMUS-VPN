package com.example.manager

import com.example.manager.cloud.MmCloudflare
import com.example.manager.cloud.MmCloudflareError
import com.example.manager.cloud.MmPanelBuild
import com.example.manager.core.MmHealth
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MmCloudflareTest {
    private lateinit var server: MockWebServer
    private val requests = mutableListOf<RecordedRequest>()
    private val token = "t".repeat(40)
    private val worker = "export default { fetch() { return new Response('ok') } }".toByteArray()

    private fun ok(result: Any = JSONObject()) = MockResponse().setBody(JSONObject().put("success", true).put("errors", JSONArray()).put("result", result).toString())

    @Before
    fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val p = request.path.orEmpty()
                return when {
                    p == "/cf/user/tokens/verify" -> ok(JSONObject().put("status", "active"))
                    p.startsWith("/cf/accounts?") -> ok(JSONArray().put(JSONObject().put("id", "acc1").put("name", "Mine")))
                    p == "/cf/accounts/acc1/workers/subdomain" && request.method == "GET" -> ok(JSONObject().put("subdomain", "sub"))
                    p == "/cf/accounts/acc1/workers/scripts/taken/settings" -> ok()
                    p.endsWith("/settings") -> MockResponse().setResponseCode(404).setBody("{\"success\":false,\"errors\":[{\"code\":10007,\"message\":\"not found\"}]}")
                    p == "/cf/accounts/acc1/storage/kv/namespaces" -> ok(JSONObject().put("id", "kv1"))
                    p == "/cf/accounts/acc1/workers/scripts/mx-panel" && request.method == "PUT" -> ok(JSONObject().put("id", "mx-panel"))
                    p.endsWith("/schedules") -> ok(JSONObject())
                    p.endsWith("/scripts/mx-panel/subdomain") -> ok(JSONObject().put("enabled", true))
                    p == "/cf/accounts/acc2/storage/kv/namespaces" -> MockResponse().setResponseCode(403)
                        .setBody("{\"success\":false,\"errors\":[{\"code\":10000,\"message\":\"Authentication error\"}]}")
                    p == "/gh/repos/drfxai/Maximus-Panel/releases/latest" -> MockResponse().setBody(JSONObject().put("tag_name", "V9.9.9").put("assets", JSONArray()
                        .put(JSONObject().put("name", "worker.js").put("browser_download_url", server.url("/dl/worker.js").toString()))
                        .put(JSONObject().put("name", "SHA256SUMS").put("browser_download_url", server.url("/dl/SHA256SUMS").toString()))).toString())
                    p == "/dl/worker.js" -> MockResponse().setBody(String(worker))
                    p == "/dl/SHA256SUMS" -> MockResponse().setBody(sums)
                    p == "/panel/api/state" -> MockResponse().setBody("{\"ok\":true,\"version\":\"1.0.1\",\"setupDone\":false}")
                    p == "/broken/api/state" -> MockResponse().setResponseCode(500).setBody("error code: 1101")
                    p == "/html/api/state" -> MockResponse().setResponseCode(500)
                        .setBody("<title>Worker threw exception | example.workers.dev | Cloudflare</title><h1><span>Error</span> <span>1101</span></h1>")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private var sums = ""
    private fun cf() = MmCloudflare(token, OkHttpClient(), api = server.url("/cf").toString().trimEnd('/'), github = server.url("/gh").toString().trimEnd('/'))

    @Test
    fun rejectsSomethingThatIsNotAToken() {
        assertThrows(IllegalArgumentException::class.java) { MmCloudflare("short") }
    }

    @Test
    fun verifiesAndListsAccounts() {
        cf().verify()
        assertEquals(listOf(MmCloudflare.Account("acc1", "Mine")), cf().accounts())
        assertEquals("Bearer $token", requests.first().getHeader("Authorization"))
    }

    @Test
    fun metadataMatchesTheWranglerConfig() {
        val m = MmCloudflare.metadata("kv1", "setup-secret")
        assertEquals("worker.js", m.getString("main_module"))
        assertEquals("2025-09-01", m.getString("compatibility_date"))
        assertEquals("global_fetch_strictly_public", m.getJSONArray("compatibility_flags").getString(0))
        val b = m.getJSONArray("bindings")
        val byName = (0 until b.length()).map { b.getJSONObject(it) }.associateBy { it.getString("name") }
        assertEquals("kv_namespace", byName.getValue("KV").getString("type"))
        assertEquals("kv1", byName.getValue("KV").getString("namespace_id"))
        assertEquals("/panel", byName.getValue("PANEL_PATH").getString("text"))
        assertEquals("secret_text", byName.getValue("SETUP_KEY").getString("type"))
    }

    @Test
    fun downloadsTheReleaseAndChecksItsHash() {
        sums = "${MmCloudflare.sha256(worker)}  worker.js\n"
        val build = cf().latestPanel()
        assertEquals("V9.9.9", build.version)
        assertTrue(build.workerJs.contentEquals(worker))
    }

    @Test
    fun refusesAWorkerThatDoesNotMatchItsHash() {
        sums = "${"0".repeat(64)}  worker.js\n"
        val e = assertThrows(MmCloudflareError::class.java) { cf().latestPanel() }
        assertTrue(e.message!!.contains("SHA-256"))
    }

    @Test
    fun deploysWorkerKvCronAndRoute() {
        val d = cf().deploy(MmCloudflare.Account("acc1", "Mine"), "mx-panel", MmPanelBuild("V1", worker, MmCloudflare.sha256(worker)))
        assertEquals("https://mx-panel.sub.workers.dev/panel", d.url)
        assertEquals("kv1", d.kvNamespaceId)
        assertEquals(24, d.setupKey.length)
        val upload = requests.first { it.method == "PUT" && it.path == "/cf/accounts/acc1/workers/scripts/mx-panel" }
        val body = upload.body.readUtf8()
        assertTrue(body.contains("name=\"metadata\""))
        assertTrue(body.contains("filename=\"worker.js\""))
        assertTrue(body.contains("application/javascript+module"))
        assertTrue(body.contains("\"namespace_id\":\"kv1\""))
        val cron = requests.first { it.path!!.endsWith("/schedules") }.body.readUtf8()
        assertEquals("17 * * * *", JSONArray(cron).getJSONObject(0).getString("cron"))
        assertTrue(requests.any { it.method == "POST" && it.path!!.endsWith("/scripts/mx-panel/subdomain") })
    }

    @Test
    fun updateKeepsKvSetupKeyAndTheUsersOwnSecrets() {
        val first = cf().deploy(MmCloudflare.Account("acc1", "Mine"), "mx-panel", MmPanelBuild("V1", worker, ""))
        val deployBody = requests.first { it.method == "PUT" && it.path == "/cf/accounts/acc1/workers/scripts/mx-panel" }.body.readUtf8()
        assertTrue("a new deploy sets SETUP_KEY", deployBody.contains(first.setupKey))
        assertFalse(deployBody.contains("keep_bindings"))
        requests.clear()
        val next = cf().update(first, MmPanelBuild("V2", worker, ""))
        assertEquals("V2", next.version)
        assertEquals(first.setupKey, next.setupKey)
        val body = requests.first { it.method == "PUT" && it.path == "/cf/accounts/acc1/workers/scripts/mx-panel" }.body.readUtf8()
        assertTrue(body.contains("\"namespace_id\":\"kv1\""))
        // An upload replaces every binding: the update keeps the Worker's secrets (SETUP_KEY, a BOT_TOKEN set in the
        // dashboard) instead of re-sending or dropping them.
        assertTrue(body.contains("\"keep_bindings\":[\"secret_text\",\"secret_key\"]"))
        assertFalse(body.contains(first.setupKey))
        assertFalse(requests.any { it.path!!.contains("/storage/kv/namespaces") })
    }

    @Test
    fun metadataWithoutASetupKeySendsNoSecret() {
        val m = MmCloudflare.metadata("kv1", "", keepSecrets = true)
        val b = m.getJSONArray("bindings")
        assertFalse((0 until b.length()).any { b.getJSONObject(it).getString("type") == "secret_text" })
        assertEquals(listOf("secret_text", "secret_key"), m.getJSONArray("keep_bindings").let { a -> (0 until a.length()).map(a::getString) })
    }

    @Test
    fun refusesToOverwriteAWorkerItDidNotCreate() {
        val e = assertThrows(MmCloudflareError::class.java) { cf().deploy(MmCloudflare.Account("acc1", "Mine"), "taken", MmPanelBuild("V1", worker, "")) }
        assertTrue(e.message!!.contains("already exists"))
    }

    @Test
    fun explainsAMissingPermission() {
        val e = assertThrows(MmCloudflareError::class.java) { cf().createKv("acc2", "x") }
        assertEquals(10000, e.code)
        assertTrue(e.message!!.contains("Workers KV Storage Edit"))
    }

    @Test
    fun panelHealthAndError1101() {
        val http = OkHttpClient()
        val good = MmCloudflare.check(http, server.url("/panel").toString())
        assertTrue(good.ok); assertEquals("1.0.1", good.version)
        val bad = MmCloudflare.check(http, server.url("/broken").toString())
        assertFalse(bad.ok); assertEquals(1101, bad.cfError)
        val html = MmCloudflare.check(http, server.url("/html").toString())
        assertEquals(1101, html.cfError)
        val down = MmCloudflare.check(http, "http://127.0.0.1:1/panel")
        assertFalse(down.ok); assertEquals(0, down.cfError)
    }

    @Test
    fun parsesSha256Sums() {
        val h = "a".repeat(64)
        assertEquals(mapOf("worker.js" to h), MmCloudflare.parseSums("$h  worker.js\n\nnot a line\n"))
        assertEquals(mapOf("worker.js" to h), MmCloudflare.parseSums("$h *dist/worker.js"))
    }

    @Test
    fun healthAlertsAfterTwoFailuresAndClearsOnRecovery() {
        val down = MmHealth.Check("srv:1", "One", ok = false, reason = "timeout")
        val up = down.copy(ok = true)
        val r1 = MmHealth.next(emptyMap(), listOf(down))
        assertTrue(r1.alerts.isEmpty()); assertEquals(1, r1.fails["srv:1"])
        val r2 = MmHealth.next(r1.fails, listOf(down))
        assertEquals(listOf(down), r2.alerts)
        val r3 = MmHealth.next(r2.fails, listOf(down))
        assertTrue("no repeat alert", r3.alerts.isEmpty())
        val r4 = MmHealth.next(r3.fails, listOf(up))
        assertEquals(listOf(up), r4.recovered); assertNull(r4.fails["srv:1"])
        assertTrue(MmHealth.next(r1.fails, listOf(up)).recovered.isEmpty())
    }

    @Test
    fun healthScriptIsReadOnlyAndRejectsOddUnitNames() {
        val s = MmHealth.serverScript(listOf("x-ui", "maximus-mm-sing-box", "bad;rm -rf /", "docker"))
        assertTrue(s.contains("x-ui maximus-mm-sing-box docker"))
        assertFalse(s.contains("rm -rf"))
        assertEquals("echo MM_OK", MmHealth.serverScript(emptyList()))
        assertEquals(listOf("x-ui"), MmHealth.downUnits("MM_DOWN x-ui\nMM_OK\n"))
        assertEquals(emptyList<String>(), MmHealth.downUnits("MM_OK"))
        assertNull(MmHealth.downUnits("Connection closed"))
    }
}
