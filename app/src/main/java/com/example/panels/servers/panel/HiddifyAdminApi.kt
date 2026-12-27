package com.example.panels.servers.panel

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * The admin side of HiddifyPanel's API v2 that Maximus uses to run a Hiddify panel from the phone.
 *
 * Contract audited against HiddifyPanel v14.2.0 (9f811a25), the panel that Hiddify-Manager v14.2.0
 * installs: `admin/users/` (the users page of the v2 dashboard: list, create, PATCH, DELETE),
 * `admin/server_status/`, `admin/protocols/` (global protocol switches), `admin/apply/`, and
 * `admin/backup/...` (download, server backups, two-step restore). v14.0 panels have the same
 * users page; anything older answers 404 and the app asks for an update.
 *
 * Rules kept from [HiddifyQuickSetup]: redirects are never followed (the API key must never reach
 * another origin), mutations are never retried automatically, responses are size-limited, and an
 * error never carries the response body or the key back to the caller. Only the panel's own short
 * `message` is shown, with anything that looks like a UUID masked.
 */
class HiddifyAdminApi(client: OkHttpClient = OkHttpClient()) {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build()

    data class LinkDomain(val domain: String, val label: String, val kind: String, val base: String)

    data class User(
        val uuid: String,
        val name: String,
        val comment: String = "",
        val enable: Boolean = true,
        /** active, disabled, expired or no_data, as the panel reports it. */
        val status: String = "active",
        val usageGb: Double = 0.0,
        val limitGb: Double = 0.0,
        val packageDays: Int = 0,
        val remainingDays: Int = 0,
        /** Null until the first connection: the package starts then. */
        val startDate: String? = null,
        val expireDate: String? = null,
        val mode: String = "no_reset",
        val daysToReset: Int? = null,
        val lastOnlineEpochMs: Long? = null
    ) {
        val started: Boolean get() = startDate != null
        fun online(nowMs: Long): Boolean = lastOnlineEpochMs != null && nowMs - lastOnlineEpochMs in 0..ONLINE_WINDOW_MS
        val usageFraction: Float get() = if (limitGb <= 0.0) 0f else (usageGb / limitGb).toFloat().coerceIn(0f, 1f)
    }

    data class UsersPage(
        val users: List<User>,
        val canAdd: Boolean,
        val readOnly: Boolean,
        val linkDomains: List<LinkDomain>
    )

    /** What the panel may change on a user. Null fields are left as they are. */
    data class UserEdit(
        val name: String? = null,
        val comment: String? = null,
        val packageDays: Int? = null,
        val limitGb: Double? = null,
        val enable: Boolean? = null,
        val mode: String? = null,
        val resetUsage: Boolean = false,
        val resetDays: Boolean = false
    ) {
        fun toJson(): JSONObject {
            val o = JSONObject()
            name?.let { o.put("name", validName(it)) }
            comment?.let { require(it.length <= 512 && it.none { c -> c.isISOControl() && c != '\n' }) { "Comment is too long" }; o.put("comment", it) }
            packageDays?.let { require(it in 0..MAX_DAYS) { "Days must be between 0 and $MAX_DAYS" }; o.put("package_days", it) }
            limitGb?.let { require(it.isFinite() && it in 0.0..MAX_GB.toDouble()) { "Traffic must be between 0 and $MAX_GB GB" }; o.put("usage_limit_GB", it) }
            enable?.let { o.put("enable", it) }
            mode?.let { require(it in MODES) { "Unknown reset mode" }; o.put("mode", it) }
            if (resetUsage) o.put("reset_usage", true)
            if (resetDays) o.put("reset_days", true)
            require(o.length() > 0) { "Nothing to change" }
            return o
        }
    }

    data class SystemStats(
        val cpuPercent: Double,
        val ramUsedGb: Double,
        val ramTotalGb: Double,
        val diskUsedGb: Double,
        val diskTotalGb: Double,
        val hiddifyUsedGb: Double,
        val netTotalGb: Double,
        val connections: Int,
        val uniqueIps: Int,
        val load1: Double,
        val cpus: Int
    )

    data class ProtocolSwitch(val key: String, val label: String, val category: String, val enabled: Boolean, val applyMode: String)

    data class BackupFile(val name: String, val size: Long, val created: String)

    data class BackupSummary(val users: Int, val admins: Int, val domains: Int, val settings: Int, val nodes: Int, val adminPathChanges: Boolean)

    data class RestoreOptions(val settings: Boolean, val users: Boolean, val domains: Boolean) {
        val any: Boolean get() = settings || users || domains
    }

    data class UserLinks(
        /** The user's page on the panel: what the Hiddify app imports. */
        val page: String,
        val hiddifyApp: String,
        val auto: String,
        val sub: String,
        val sub64: String,
        val singbox: String,
        val clashMeta: String
    )

    // ------------------------------------------------------------------ users

    fun users(adminUrl: String): UsersPage {
        val admin = HiddifyQuickSetup.admin(adminUrl)
        return parseUsersPage(get(admin, "users/"), admin.origin)
    }

    /**
     * Creates one user under the operation id [uuid]. When an earlier attempt's answer was lost
     * the same id finds the user that was made, instead of making another.
     */
    fun createUser(adminUrl: String, name: String, days: Int, limitGb: Double, uuid: String): User {
        validName(name)
        require(days in 1..MAX_DAYS && limitGb.isFinite() && limitGb > 0 && limitGb <= MAX_GB) { "Enter valid days and traffic quota" }
        require(isUuid(uuid))
        val admin = HiddifyQuickSetup.admin(adminUrl)
        val page = users(adminUrl)
        page.users.firstOrNull { it.uuid == uuid }?.let { return it }
        require(page.canAdd && !page.readOnly) { "The panel does not permit creating another user" }
        val body = JSONObject().put("uuid", uuid).put("name", name.trim())
            .put("package_days", days).put("usage_limit_GB", limitGb).put("enable", true)
        val created = send(admin, "users/", "POST", body.toString().toRequestBody(JSON))
        val user = created.optJSONObject("user")?.let { parseUser(it) }
        check(user?.uuid == uuid) { "User creation was not confirmed. Retry with the same form to check its status." }
        return user!!
    }

    fun updateUser(adminUrl: String, uuid: String, edit: UserEdit): User {
        require(isUuid(uuid))
        val body = edit.toJson()
        val admin = HiddifyQuickSetup.admin(adminUrl)
        val result = send(admin, "users/$uuid/", "PATCH", body.toString().toRequestBody(JSON))
        return result.optJSONObject("user")?.let { parseUser(it) }?.takeIf { it.uuid == uuid }
            ?: throw IOException("The panel did not confirm the change. Refresh the list to see the user as it is.")
    }

    fun deleteUser(adminUrl: String, uuid: String) {
        require(isUuid(uuid))
        send(HiddifyQuickSetup.admin(adminUrl), "users/$uuid/", "DELETE", null)
    }

    // ------------------------------------------------------------------ server

    fun systemStats(adminUrl: String): SystemStats =
        parseSystemStats(get(HiddifyQuickSetup.admin(adminUrl), "server_status/"))

    fun protocols(adminUrl: String): List<ProtocolSwitch> =
        parseProtocols(get(HiddifyQuickSetup.admin(adminUrl), "protocols/"))

    /** Saves protocol switches. Returns the strongest apply step they need: nothing, apply_config or reinstall. */
    fun setProtocols(adminUrl: String, values: Map<String, Boolean>): Pair<List<ProtocolSwitch>, String> {
        require(values.isNotEmpty() && values.size <= 200 && values.keys.all { it.matches(KEY) }) { "Nothing to save" }
        val body = JSONObject().put("values", JSONObject(values))
        val out = send(HiddifyQuickSetup.admin(adminUrl), "protocols/", "PUT", body.toString().toRequestBody(JSON))
        val mode = out.optString("restart_mode", "nothing").takeIf { it in APPLY_MODES } ?: "nothing"
        return parseProtocols(out) to mode
    }

    /** Actions Hiddify is still running (apply, install, update...). */
    fun runningActions(adminUrl: String): List<String> {
        val arr = get(HiddifyQuickSetup.admin(adminUrl), "apply/").optJSONArray("running") ?: return emptyList()
        return (0 until arr.length()).map { arr.optString(it) }.filter { it.matches(KEY) }
    }

    /** Starts "apply" (write configs) or "install" (reinstall) the way Hiddify's Apply page does. */
    fun startApply(adminUrl: String, action: String) {
        require(action in setOf("apply", "install"))
        send(HiddifyQuickSetup.admin(adminUrl), "apply/$action/", "POST", "{}".toRequestBody(JSON))
    }

    // ------------------------------------------------------------------ backups

    fun backups(adminUrl: String): List<BackupFile> = parseBackups(get(HiddifyQuickSetup.admin(adminUrl), "backup/"))

    /** Makes a backup on the server, kept with Hiddify's automatic ones. Returns its file name. */
    fun makeServerBackup(adminUrl: String): String {
        val out = send(HiddifyQuickSetup.admin(adminUrl), "backup/files/", "POST", "{}".toRequestBody(JSON))
        return out.optString("created").takeIf { it.matches(BACKUP_NAME) } ?: throw IOException("The panel did not confirm the backup")
    }

    /**
     * Streams a backup of the panel as it is now into [out]. The file holds every user and admin
     * key, so it only goes where the user picked. Returns the number of bytes written.
     */
    fun downloadBackup(adminUrl: String, out: OutputStream): Long {
        val admin = HiddifyQuickSetup.admin(adminUrl)
        val request = Request.Builder().url(endpoint(admin, "backup/download/")).header(KEY_HEADER, admin.key).build()
        return call(request) { body ->
            var total = 0L
            var first = true
            val buffer = ByteArray(16 * 1024)
            body.use { stream ->
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    if (first && n > 0) {
                        val lead = String(buffer, 0, minOf(n, 64), Charsets.UTF_8).trimStart()
                        if (lead.isNotEmpty() && !lead.startsWith("{")) throw IOException("The panel did not return a backup file")
                        if (lead.isNotEmpty()) first = false
                    }
                    total += n
                    if (total > MAX_BACKUP_BYTES) throw IOException("The backup is larger than the app accepts")
                    out.write(buffer, 0, n)
                }
            }
            if (total == 0L) throw IOException("The panel returned an empty backup")
            total
        }
    }

    /**
     * Step one of a restore: checks a backup ([serverFile] on the server, or [phoneBackup] read from
     * the phone) and, unless [dryRun], keeps it on the panel under a one-time token for 15 minutes.
     */
    fun prepareRestore(adminUrl: String, serverFile: String?, phoneBackup: ByteArray?, options: RestoreOptions, dryRun: Boolean): Pair<BackupSummary, String?> {
        require((serverFile == null) != (phoneBackup == null))
        if (!dryRun) require(options.any) { "Choose at least one part to restore" }
        val admin = HiddifyQuickSetup.admin(adminUrl)
        val flags = JSONObject().put("settings", options.settings).put("users", options.users)
            .put("domains", options.domains).put("dry_run", dryRun)
        val body: RequestBody = if (serverFile != null) {
            require(serverFile.matches(BACKUP_NAME)) { "Invalid backup name" }
            flags.put("file", serverFile).toString().toRequestBody(JSON)
        } else {
            val data = validatePhoneBackup(phoneBackup!!)
            gzipBody(flags, data)
        }
        val out = send(admin, "backup/restore/", "POST", body)
        val summary = parseSummary(out.optJSONObject("summary") ?: throw IOException("The panel could not read this backup"))
        val token = out.optString("token").takeIf { it.matches(TOKEN) }
        if (!dryRun && token == null) throw IOException("The panel did not prepare the restore")
        return summary to token
    }

    /** Step two: restores what [token] holds, then Hiddify reinstalls itself (a few minutes). */
    fun runRestore(adminUrl: String, token: String) {
        require(token.matches(TOKEN))
        send(HiddifyQuickSetup.admin(adminUrl), "backup/restore/run/", "POST",
            JSONObject().put("token", token).toString().toRequestBody(JSON))
    }

    // ------------------------------------------------------------------ transport

    private fun endpoint(admin: HiddifyQuickSetup.Admin, path: String) = "${admin.origin}/${admin.path}/api/v2/admin/$path"

    private fun get(admin: HiddifyQuickSetup.Admin, path: String): JSONObject =
        JSONObject(text(Request.Builder().url(endpoint(admin, path)).header(KEY_HEADER, admin.key).build()))

    private fun send(admin: HiddifyQuickSetup.Admin, path: String, method: String, body: RequestBody?): JSONObject {
        val request = Request.Builder().url(endpoint(admin, path)).header(KEY_HEADER, admin.key).method(method, body).build()
        val raw = text(request).trim()
        return if (raw.startsWith("{")) JSONObject(raw) else JSONObject()
    }

    private fun text(request: Request): String = call(request) { stream ->
        stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > MAX_JSON_BYTES) throw IOException("Panel response exceeds limit")
                out.write(buffer, 0, n)
            }
            out.toByteArray().toString(Charsets.UTF_8)
        }
    }

    private fun <T> call(request: Request, read: (java.io.InputStream) -> T): T = try {
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val hint = if (response.code in 400..499 && response.code !in setOf(401, 403, 404)) {
                    runCatching { response.peekBody(16L * 1024).string() }.getOrNull()?.let { panelMessage(it) }
                } else null
                throw IOException(errorText(response.code, hint))
            }
            read(response.body.byteStream())
        }
    } catch (e: javax.net.ssl.SSLException) {
        throw IOException(com.example.vpn.subscription.SubscriptionInput.failure(e))
    }

    private fun gzipBody(flags: JSONObject, data: ByteArray): RequestBody = object : RequestBody() {
        override fun contentType() = "application/gzip".toMediaType()
        override fun writeTo(sink: BufferedSink) {
            GZIPOutputStream(sink.outputStream()).let { gz ->
                // {"settings":…,"data":<the backup as it is>} without parsing the backup twice.
                val head = flags.toString()
                gz.write(head.substring(0, head.length - 1).toByteArray())
                gz.write(",\"data\":".toByteArray())
                gz.write(data)
                gz.write("}".toByteArray())
                gz.finish()
            }
        }
    }

    companion object {
        const val KEY_HEADER = "Hiddify-API-Key"
        const val MAX_DAYS = 10000
        const val MAX_GB = 1_000_000
        /** Hiddify's own "online" window on its dashboard. */
        const val ONLINE_WINDOW_MS = 5 * 60_000L
        const val MAX_JSON_BYTES = 8 * 1024 * 1024
        const val MAX_BACKUP_BYTES = 256L * 1024 * 1024
        /** A backup read from the phone is parsed once to check it; this keeps that in memory bounds. */
        const val MAX_PHONE_BACKUP_BYTES = 48 * 1024 * 1024
        val MODES = listOf("no_reset", "daily", "weekly", "monthly")
        private val APPLY_MODES = setOf("nothing", "apply_config", "reinstall")
        private val JSON = "application/json".toMediaType()
        private val KEY = Regex("[A-Za-z0-9_]{1,64}")
        internal val BACKUP_NAME = Regex("\\d{4}_\\d{2}_\\d{2}__\\d{2}_\\d{2}_\\d{2}\\.json")
        private val TOKEN = Regex("[\\w-]{20,64}")
        private val UUID_LIKE = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

        fun isUuid(s: String) = runCatching { UUID.fromString(s).toString() == s }.getOrDefault(false)

        fun validName(name: String): String {
            val t = name.trim()
            require(t.isNotEmpty() && t.length <= 80 && t.none { it.isISOControl() }) { "Enter a user name (up to 80 characters)" }
            return t
        }

        internal fun errorText(code: Int, hint: String?): String = when (code) {
            in 300..399 -> "The panel answered with a redirect; the admin key was not sent on. Recover the admin link over SSH."
            401, 403 -> "Hiddify denied access. Recover the admin link and check that this admin may do this."
            404 -> "This Hiddify feature is not available on this panel version. Update Hiddify, or use the official panel."
            409 -> hint ?: "Hiddify is busy with another action. Try again when it finishes."
            410 -> hint ?: "The restore expired. Start it again."
            413 -> "The panel refused the file as too large."
            in 400..499 -> hint ?: "Hiddify refused the request (HTTP $code)."
            else -> "Hiddify request failed (HTTP $code). Check the panel before repeating a change."
        }

        /** The panel's own one-line reason, never the rest of the body, with UUIDs (keys) masked. */
        internal fun panelMessage(body: String): String? {
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val raw = o.optString("message").ifBlank { o.optJSONObject("detail")?.optString("message").orEmpty() }
            val clean = raw.replace(UUID_LIKE, "…").filter { !it.isISOControl() }.trim().take(200)
            return clean.ifBlank { null }
        }

        internal fun parseUsersPage(o: JSONObject, adminOrigin: String): UsersPage {
            val arr = o.optJSONArray("users") ?: throw IOException("The panel did not return a user list")
            require(arr.length() <= 100_000) { "Too many users" }
            val users = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { parseUser(it) } }
            return UsersPage(users, o.optBoolean("can_add", false), o.optBoolean("read_only", false),
                linkDomains(o.optJSONArray("link_domains"), adminOrigin))
        }

        internal fun parseUser(o: JSONObject): User? {
            val uuid = o.optString("uuid").lowercase()
            if (!isUuid(uuid)) return null
            fun d(k: String) = o.optDouble(k, 0.0).takeIf { it.isFinite() } ?: 0.0
            fun s(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotBlank() && it.length <= 64 }
            return User(
                uuid = uuid,
                name = o.optString("name").filter { !it.isISOControl() }.take(512).ifBlank { uuid.take(8) },
                comment = o.optString("comment").take(512),
                enable = o.optBoolean("enable", true),
                status = o.optString("status").takeIf { it in setOf("active", "disabled", "expired", "no_data") }
                    ?: if (!o.optBoolean("enable", true)) "disabled" else "active",
                usageGb = d("current_usage_GB"),
                limitGb = d("usage_limit_GB"),
                packageDays = o.optInt("package_days", 0),
                remainingDays = o.optInt("remaining_days", 0),
                startDate = s("start_date"),
                expireDate = s("expire_date"),
                mode = o.optString("mode").takeIf { it in MODES } ?: "no_reset",
                daysToReset = if (o.isNull("days_to_reset") || !o.has("days_to_reset")) null else o.optInt("days_to_reset"),
                lastOnlineEpochMs = s("last_online")?.let(::epochMs)
            )
        }

        /** ISO date-time with offset (what v14 sends), or a bare date-time read as UTC. */
        internal fun epochMs(iso: String): Long? = runCatching {
            java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        }.recoverCatching {
            java.time.LocalDateTime.parse(iso).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()?.takeIf { it > 0 }

        /** User-link bases that are HTTPS with a single safe path segment; the admin's own origin first. */
        internal fun linkDomains(arr: JSONArray?, adminOrigin: String): List<LinkDomain> {
            if (arr == null) return emptyList()
            val out = (0 until minOf(arr.length(), 200)).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val base = o.optString("base")
                val uri = runCatching { URI(base) }.getOrNull() ?: return@mapNotNull null
                if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null || uri.rawQuery != null ||
                    uri.rawFragment != null || uri.port !in listOf(-1, 443) || !uri.rawPath.orEmpty().matches(Regex("/[A-Za-z0-9_-]{1,256}/"))) return@mapNotNull null
                LinkDomain(uri.host, o.optString("label").filter { !it.isISOControl() }.take(80).ifBlank { uri.host },
                    o.optString("kind").takeIf { it.matches(KEY) } ?: "direct", "https://${uri.rawAuthority}${uri.rawPath}")
            }.distinctBy { it.base }
            return out.sortedBy { if ("https://" + URI(it.base).rawAuthority == adminOrigin) 0 else 1 }
        }

        internal fun parseSystemStats(o: JSONObject): SystemStats {
            val s = o.optJSONObject("stats")?.optJSONObject("system") ?: throw IOException("The panel did not return server stats")
            fun d(k: String) = s.optDouble(k, 0.0).takeIf { it.isFinite() && it >= 0 } ?: 0.0
            return SystemStats(d("cpu_percent"), d("ram_used"), d("ram_total"), d("disk_used"), d("disk_total"), d("hiddify_used"),
                d("net_total_cumulative_GB"), s.optInt("total_connections", 0), s.optInt("total_unique_ips", 0), d("load_avg_1min"), s.optInt("num_cpus", 0))
        }

        internal fun parseProtocols(o: JSONObject): List<ProtocolSwitch> {
            val arr = o.optJSONArray("items") ?: throw IOException("The panel did not return protocol switches")
            return (0 until minOf(arr.length(), 300)).mapNotNull { i ->
                val it = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = it.optString("key").takeIf { k -> k.matches(KEY) } ?: return@mapNotNull null
                ProtocolSwitch(key, it.optString("label").filter { c -> !c.isISOControl() }.take(120).ifBlank { key },
                    it.optString("category").take(40), it.optBoolean("enabled"),
                    it.optString("apply_mode").takeIf { m -> m in APPLY_MODES } ?: "apply_config")
            }
        }

        internal fun parseBackups(o: JSONObject): List<BackupFile> {
            val arr = o.optJSONArray("files") ?: return emptyList()
            return (0 until minOf(arr.length(), 500)).mapNotNull { i ->
                val f = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = f.optString("name").takeIf { it.matches(BACKUP_NAME) } ?: return@mapNotNull null
                BackupFile(name, f.optLong("size", 0), f.optString("created").take(40))
            }
        }

        internal fun parseSummary(o: JSONObject) = BackupSummary(o.optInt("users"), o.optInt("admins"), o.optInt("domains"),
            o.optInt("settings"), o.optInt("nodes"), o.optBoolean("admin_path_changes"))

        /** A Hiddify backup is one JSON object with an admin_users section. */
        internal fun validatePhoneBackup(data: ByteArray): ByteArray {
            require(data.isNotEmpty() && data.size <= MAX_PHONE_BACKUP_BYTES) { "Pick a Hiddify backup under ${MAX_PHONE_BACKUP_BYTES / 1024 / 1024} MB" }
            val o = runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull()
            require(o != null && o.has("admin_users")) { "This is not a Hiddify backup file" }
            return data
        }

        // ------------------------------------------------------------------ links

        /** The links Hiddify's user page offers, built on one of the panel's own user-link [base]s. */
        fun links(base: String, uuid: String, name: String): UserLinks {
            require(isUuid(uuid))
            val uri = URI(base)
            require(uri.scheme == "https" && uri.rawPath.orEmpty().matches(Regex("/[A-Za-z0-9_-]{1,256}/")) && uri.userInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null) { "Invalid user link domain" }
            val page = "https://${uri.rawAuthority}${uri.rawPath}$uuid/"
            val title = URLEncoder.encode(name.trim().ifBlank { "Hiddify" }.take(80), "UTF-8").replace("+", "%20")
            return UserLinks(page, "hiddify://import/$page#$title", "${page}auto/", "${page}sub/", "${page}sub64/", "${page}singbox/", "${page}clashmeta/")
        }
    }
}
