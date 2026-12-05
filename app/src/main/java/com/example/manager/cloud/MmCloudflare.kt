package com.example.manager.cloud

import com.example.manager.core.MmCloudflareDeploy
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/** A Cloudflare or panel error, already worded for the user. [code] is Cloudflare's error code when it gave one. */
class MmCloudflareError(message: String, val code: Int = 0, val httpCode: Int = 0) : Exception(message)

/** A released Maximus-Panel build: the bundled Worker and the SHA-256 the release lists for it. */
class MmPanelBuild(val version: String, val workerJs: ByteArray, val sha256: String)

/**
 * What the panel answered at `<url>/api/state`. [cfError] is the Cloudflare error code shown instead of
 * the panel (1101: the Worker threw an exception; 1102: it ran out of CPU time).
 */
data class MmPanelHealth(
    val ok: Boolean,
    val httpCode: Int,
    val version: String = "",
    val setupDone: Boolean = false,
    val cfError: Int = 0,
    val detail: String = ""
)

/**
 * Deploys and updates Maximus-Panel (github.com/drfxai/Maximus-Panel) on the user's own Cloudflare
 * account with the user's API token, the way its wrangler.toml describes it: one ES module Worker
 * (`worker.js`), a KV namespace bound as `KV`, `PANEL_PATH`, a `SETUP_KEY` secret for the first-run
 * form, the hourly housekeeping cron, and the workers.dev route.
 *
 * Nothing here works around Cloudflare's own controls: an error page from Cloudflare (such as 1101) is
 * reported as it is, with what it means.
 */
class MmCloudflare(
    private val token: String,
    private val http: OkHttpClient = defaultClient(),
    private val api: String = "https://api.cloudflare.com/client/v4",
    private val github: String = "https://api.github.com"
) {
    data class Account(val id: String, val name: String)

    init {
        require(TOKEN.matches(token.trim())) { "That does not look like a Cloudflare API token" }
    }

    /** Checks the token is active. */
    fun verify() {
        val r = cf(get("/user/tokens/verify"))
        val status = r.optJSONObject("result")?.optString("status").orEmpty()
        if (status != "active") throw MmCloudflareError("This Cloudflare token is $status")
    }

    fun accounts(): List<Account> {
        val a = cf(get("/accounts?per_page=50")).optJSONArray("result") ?: JSONArray()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Account(it.optString("id"), it.optString("name")) }
            .filter { it.id.isNotBlank() }
    }

    /** The account's workers.dev subdomain, created (from [preferred]) when it has none yet. */
    fun workersSubdomain(accountId: String, preferred: String = "mx-" + random(8)): String {
        val have = runCatching { cf(get("/accounts/$accountId/workers/subdomain")).optJSONObject("result")?.optString("subdomain").orEmpty() }
            .getOrDefault("")
        if (have.isNotBlank()) return have
        val made = cf(req("/accounts/$accountId/workers/subdomain").put(JSONObject().put("subdomain", preferred).toString().toRequestBody(JSON)).build())
        return made.optJSONObject("result")?.optString("subdomain").orEmpty().ifBlank { preferred }
    }

    fun createKv(accountId: String, title: String): String {
        val r = cf(req("/accounts/$accountId/storage/kv/namespaces").post(JSONObject().put("title", title).toString().toRequestBody(JSON)).build())
        return r.optJSONObject("result")?.optString("id").orEmpty().ifBlank { throw MmCloudflareError("Cloudflare did not return a KV namespace") }
    }

    fun scriptExists(accountId: String, script: String): Boolean =
        http.newCall(get("/accounts/$accountId/workers/scripts/$script/settings")).execute().use { it.isSuccessful }

    /**
     * Uploads the Worker with its bindings. [keepSecrets] (updates) keeps the Worker's existing secrets, the way
     * wrangler deploy does: a script upload replaces every binding, so without it an update would delete SETUP_KEY and
     * any secret the user added in the dashboard (BOT_TOKEN, for example).
     */
    fun upload(accountId: String, script: String, build: MmPanelBuild, kvId: String, setupKey: String,
               panelPath: String = PANEL_PATH, keepSecrets: Boolean = false) {
        val metadata = metadata(kvId, setupKey, panelPath, keepSecrets)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("metadata", null, metadata.toString().toRequestBody(JSON))
            .addFormDataPart(MODULE, MODULE, build.workerJs.toRequestBody(JS))
            .build()
        cf(req("/accounts/$accountId/workers/scripts/$script").put(body).build())
    }

    fun setCron(accountId: String, script: String, crons: List<String> = CRONS) {
        val body = JSONArray().apply { crons.forEach { put(JSONObject().put("cron", it)) } }
        cf(req("/accounts/$accountId/workers/scripts/$script/schedules").put(body.toString().toRequestBody(JSON)).build())
    }

    fun enableWorkersDev(accountId: String, script: String) {
        cf(req("/accounts/$accountId/workers/scripts/$script/subdomain")
            .post(JSONObject().put("enabled", true).put("previews_enabled", false).toString().toRequestBody(JSON)).build())
    }

    /** Downloads the latest Maximus-Panel release and checks worker.js against its SHA256SUMS. */
    fun latestPanel(): MmPanelBuild {
        val rel = http.newCall(Request.Builder().url("$github/repos/$PANEL_REPO/releases/latest")
            .header("Accept", "application/vnd.github+json").build()).execute().use { r ->
            if (!r.isSuccessful) throw MmCloudflareError("Could not read the latest Maximus-Panel release (HTTP ${r.code})", httpCode = r.code)
            JSONObject(r.body?.string().orEmpty())
        }
        val tag = rel.optString("tag_name")
        val assets = rel.optJSONArray("assets") ?: JSONArray()
        fun asset(name: String) = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }.firstOrNull { it.optString("name") == name }
            ?.optString("browser_download_url").orEmpty()
        val workerUrl = asset(MODULE).ifBlank { throw MmCloudflareError("Release $tag has no worker.js") }
        val sumsUrl = asset("SHA256SUMS").ifBlank { throw MmCloudflareError("Release $tag has no SHA256SUMS") }
        val sums = parseSums(String(download(sumsUrl, 64 * 1024), Charsets.UTF_8))
        val expected = sums[MODULE] ?: throw MmCloudflareError("SHA256SUMS of $tag does not list worker.js")
        val bytes = download(workerUrl, 16 * 1024 * 1024)
        val actual = sha256(bytes)
        if (!actual.equals(expected, ignoreCase = true)) throw MmCloudflareError("worker.js of $tag does not match its SHA-256; nothing was uploaded")
        return MmPanelBuild(tag, bytes, actual)
    }

    /** A new panel: KV namespace, Worker, cron and workers.dev route. */
    fun deploy(account: Account, script: String, build: MmPanelBuild, onLog: (String) -> Unit = {}): MmCloudflareDeploy {
        require(SCRIPT.matches(script)) { "Worker names use a-z, 0-9 and -, up to 54 characters" }
        if (scriptExists(account.id, script)) throw MmCloudflareError("A Worker named $script already exists in this account; pick another name")
        onLog("workers.dev subdomain")
        val sub = workersSubdomain(account.id)
        onLog("KV namespace")
        val kv = createKv(account.id, "$script-kv")
        val setupKey = random(24)
        onLog("Uploading Maximus-Panel ${build.version}")
        upload(account.id, script, build, kv, setupKey)
        onLog("Hourly housekeeping (cron)")
        setCron(account.id, script)
        onLog("workers.dev route")
        enableWorkersDev(account.id, script)
        return MmCloudflareDeploy(account.id, account.name, script, kv, "https://$script.$sub.workers.dev$PANEL_PATH", build.version, setupKey = setupKey)
    }

    /** Uploads [build] over an existing deploy, keeping its KV namespace (users, settings) and setup key. */
    fun update(deploy: MmCloudflareDeploy, build: MmPanelBuild, onLog: (String) -> Unit = {}): MmCloudflareDeploy {
        onLog("Uploading Maximus-Panel ${build.version}")
        // SETUP_KEY is not re-sent: it and the user's own secrets are kept on Cloudflare (keep_bindings).
        upload(deploy.accountId, deploy.scriptName, build, deploy.kvNamespaceId, setupKey = "", keepSecrets = true)
        setCron(deploy.accountId, deploy.scriptName)
        return deploy.copy(version = build.version, deployedAt = System.currentTimeMillis())
    }

    fun check(url: String): MmPanelHealth = check(http, url)

    private fun download(url: String, max: Int): ByteArray = http.newCall(Request.Builder().url(url).build()).execute().use { r ->
        if (!r.isSuccessful) throw MmCloudflareError("Download failed (HTTP ${r.code})", httpCode = r.code)
        val bytes = r.body?.bytes() ?: ByteArray(0)
        if (bytes.isEmpty() || bytes.size > max) throw MmCloudflareError("Download has an unexpected size")
        bytes
    }

    private fun req(path: String) = Request.Builder().url(api + path).header("Authorization", "Bearer ${token.trim()}")
    private fun get(path: String) = req(path).get().build()

    private fun cf(request: Request): JSONObject = http.newCall(request).execute().use { r -> parse(r) }

    companion object {
        const val PANEL_REPO = "drfxai/Maximus-Panel"
        const val MODULE = "worker.js"
        const val PANEL_PATH = "/panel"
        const val COMPATIBILITY_DATE = "2025-09-01"
        val COMPATIBILITY_FLAGS = listOf("global_fetch_strictly_public")
        val CRONS = listOf("17 * * * *")
        val SCRIPT = Regex("^[a-z0-9](?:[a-z0-9-]{0,52}[a-z0-9])?$")
        private val TOKEN = Regex("^[A-Za-z0-9_-]{30,64}$")
        private val JSON = "application/json".toMediaType()
        private val JS = "application/javascript+module".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()

        /** Binding types an update keeps from the Worker's previous version (wrangler's default for secrets). */
        val KEEP_ON_UPDATE = listOf("secret_text", "secret_key")

        /**
         * The upload metadata, matching Maximus-Panel's wrangler.toml. A blank [setupKey] sends no SETUP_KEY binding;
         * [keepSecrets] adds `keep_bindings` so the Worker's existing secrets survive the upload.
         */
        fun metadata(kvId: String, setupKey: String, panelPath: String = PANEL_PATH, keepSecrets: Boolean = false): JSONObject {
            val bindings = JSONArray()
                .put(JSONObject().put("type", "kv_namespace").put("name", "KV").put("namespace_id", kvId))
                .put(JSONObject().put("type", "plain_text").put("name", "PANEL_PATH").put("text", panelPath))
            if (setupKey.isNotBlank()) bindings.put(JSONObject().put("type", "secret_text").put("name", "SETUP_KEY").put("text", setupKey))
            return JSONObject()
                .put("main_module", MODULE)
                .put("compatibility_date", COMPATIBILITY_DATE)
                .put("compatibility_flags", JSONArray(COMPATIBILITY_FLAGS))
                .put("bindings", bindings)
                .apply { if (keepSecrets) put("keep_bindings", JSONArray(KEEP_ON_UPDATE)) }
        }

        /** `sha256  name` lines (sha256sum output) to name → hash. */
        fun parseSums(text: String): Map<String, String> = text.lineSequence().mapNotNull { line ->
            val m = Regex("^([0-9a-fA-F]{64})\\s+\\*?(\\S+)\\s*$").find(line.trim()) ?: return@mapNotNull null
            m.groupValues[2].substringAfterLast('/') to m.groupValues[1].lowercase()
        }.toMap()

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun random(n: Int): String {
            val chars = "abcdefghijkmnopqrstuvwxyz23456789"
            val r = SecureRandom()
            return (1..n).map { chars[r.nextInt(chars.length)] }.joinToString("")
        }

        /**
         * The Cloudflare error code on an error page, or 0. Cloudflare answers a failing Worker with
         * `error code: 1101` (plain text) or an HTML page titled "Worker threw exception | ... Error 1101".
         */
        fun cloudflareErrorCode(body: String): Int {
            val m = Regex("error code:\\s*(1\\d{3})", RegexOption.IGNORE_CASE).find(body)
                ?: Regex("Error\\s*(?:<[^>]*>\\s*)*(1\\d{3})").find(body)
            return m?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }

        /** Reads the panel's public `/api/state`. Never throws. */
        fun check(http: OkHttpClient, url: String): MmPanelHealth = try {
            http.newCall(Request.Builder().url(url.trimEnd('/') + "/api/state").header("Accept", "application/json").build()).execute().use { r ->
                val body = r.body?.string().orEmpty().take(64 * 1024)
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (r.isSuccessful && json?.optBoolean("ok") == true) {
                    MmPanelHealth(true, r.code, json.optString("version"), json.optBoolean("setupDone"))
                } else {
                    MmPanelHealth(false, r.code, cfError = cloudflareErrorCode(body), detail = if (json == null) body.take(200) else json.optString("error"))
                }
            }
        } catch (e: Exception) {
            MmPanelHealth(false, 0, detail = e.message.orEmpty().take(200))
        }

        internal fun parse(r: Response): JSONObject {
            val text = r.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (json != null && json.optBoolean("success")) return json
            val err = json?.optJSONArray("errors")?.optJSONObject(0)
            val code = err?.optInt("code") ?: 0
            val message = err?.optString("message").orEmpty()
            throw MmCloudflareError(explain(r.code, code, message), code, r.code)
        }

        /** Cloudflare API errors in plain words. */
        fun explain(http: Int, code: Int, message: String): String = when {
            http == 401 || code == 10000 || code == 9109 -> "Cloudflare refused the token (missing permission or wrong account). It needs Workers Scripts Edit, Workers KV Storage Edit and Account Settings Read."
            http == 403 -> "The token has no permission for this (${message.ifBlank { "HTTP 403" }})."
            http == 429 || code == 971 -> "Cloudflare is rate-limiting requests; try again in a few minutes."
            message.isNotBlank() -> "Cloudflare: $message" + if (code > 0) " ($code)" else ""
            else -> "Cloudflare answered HTTP $http"
        }
    }
}
