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
    /** A refused request; [code] lets a caller fall back on older panels (404) without reading the text. */
    class HttpError(val code: Int, message: String) : IOException(message)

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


    // ------------------------------------------------------------------ bulk users (resellers)

    enum class BulkAction(val wire: String) { ENABLE("enable"), DISABLE("disable"), DELETE("delete"), ADD_DAYS("add_days"), ADD_GB("add_limits") }

    data class BulkCreateResult(val created: Int, val alreadyThere: Int, val activating: Boolean, val viaBulkEndpoint: Boolean)

    /**
     * One action on many users: `users/bulk/` (HiddifyPanel 14.2), sent in chunks so [progress]
     * moves; on a panel without it (404 on the first chunk) the same change user by user.
     * Returns how many users the panel changed.
     */
    fun bulkAction(adminUrl: String, action: BulkAction, users: List<User>, days: Int = 0, gb: Double = 0.0,
                   progress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int {
        require(users.isNotEmpty() && users.size <= HiddifyBulk.MAX_SELECTED) { "Select between 1 and ${HiddifyBulk.MAX_SELECTED} users" }
        require(users.all { isUuid(it.uuid) })
        HiddifyBulk.validateAmounts(action, days, gb)
        val admin = HiddifyQuickSetup.admin(adminUrl)
        val chunks = users.distinctBy { it.uuid }.chunked(HiddifyBulk.CHUNK)
        val total = chunks.sumOf { it.size }
        var done = 0
        for ((index, part) in chunks.withIndex()) {
            val body = HiddifyBulk.actionBody(action, part.map { it.uuid }, days, gb)
            val out = try {
                send(admin, "users/bulk/", "POST", body.toString().toRequestBody(JSON))
            } catch (e: HttpError) {
                if (e.code != 404 || index > 0) throw e
                return bulkOneByOne(adminUrl, action, users.distinctBy { it.uuid }, days, gb, progress)
            }
            done += out.optInt("count", part.size).coerceIn(0, part.size)
            progress(done, total)
        }
        return done
    }

    private fun bulkOneByOne(adminUrl: String, action: BulkAction, users: List<User>, days: Int, gb: Double, progress: (Int, Int) -> Unit): Int {
        var done = 0
        for (u in users) {
            when (action) {
                BulkAction.DELETE -> deleteUser(adminUrl, u.uuid)
                else -> updateUser(adminUrl, u.uuid, HiddifyBulk.singleEdit(action, u, days, gb))
            }
            done++
            progress(done, users.size)
        }
        return done
    }

    /**
     * Creates [count] users named like Hiddify's own bulk dialog (`prefix-01` … `prefix-N`, the bare
     * prefix for one). Uses `users/bulk-create/` when the panel has it; otherwise one by one with
     * UUIDs derived from the operation id [op], so running the same operation again after a lost
     * answer finishes it instead of making duplicates. A bulk-create answer that was lost is caught
     * by the name check: names already taken are refused, never created twice.
     */
    fun bulkCreate(adminUrl: String, prefix: String, count: Int, days: Int, limitGb: Double, op: String,
                   progress: (done: Int, total: Int) -> Unit = { _, _ -> }): BulkCreateResult {
        val names = HiddifyBulk.names(prefix, count)
        require(days in 1..MAX_DAYS && limitGb.isFinite() && limitGb > 0 && limitGb <= MAX_GB) { "Enter valid days and traffic quota" }
        require(isUuid(op))
        val admin = HiddifyQuickSetup.admin(adminUrl)
        val page = users(adminUrl)
        require(!page.readOnly) { "The panel does not permit creating another user" }
        val ids = HiddifyBulk.operationUuids(op, count)
        val present = page.users.mapTo(HashSet()) { it.uuid }
        val resumed = ids.count { it in present }
        if (resumed == 0) {
            require(page.canAdd) { "The panel does not permit creating another user" }
            val taken = HiddifyBulk.takenNames(page.users, names)
            require(taken == 0) { "$taken of these names already exist (an earlier bulk create may have finished). Refresh the list or pick another name." }
            val body = JSONObject().put("name", prefix.trim()).put("count", count).put("package_days", days)
                .put("usage_limit_GB", limitGb).put("enable", true)
            try {
                val out = send(admin, "users/bulk-create/", "POST", body.toString().toRequestBody(JSON))
                val made = out.optInt("count", -1)
                if (made < 0) throw IOException("The panel did not confirm the users. Refresh the list before trying again.")
                progress(made, count)
                return BulkCreateResult(made, 0, out.optBoolean("activating"), viaBulkEndpoint = true)
            } catch (e: HttpError) {
                if (e.code != 404) throw e
            }
        }
        var made = 0
        names.forEachIndexed { i, name ->
            if (ids[i] !in present) {
                val b = JSONObject().put("uuid", ids[i]).put("name", name).put("package_days", days)
                    .put("usage_limit_GB", limitGb).put("enable", true)
                send(admin, "users/", "POST", b.toString().toRequestBody(JSON))
                made++
            }
            progress(i + 1, count)
        }
        return BulkCreateResult(made, resumed, activating = false, viaBulkEndpoint = false)
    }

    // ------------------------------------------------------------------ Telegram bot (automatic backups)

    data class TelegramState(val bot: Boolean, val connected: Boolean)

    data class TelegramResult(val ok: Boolean, val username: String?, val error: String?)

    /** The backup page in one read: the server's backups and whether the Telegram bot and this admin are connected. */
    fun backupState(adminUrl: String): Pair<List<BackupFile>, TelegramState> {
        val o = get(HiddifyQuickSetup.admin(adminUrl), "backup/")
        return parseBackups(o) to parseTelegramState(o)
    }

    /**
     * Saves the bot token in Hiddify's settings (`PUT settings/`, super admin). The token goes only
     * to the panel, is never stored by the app, and the answer is read for the bot's check only.
     */
    fun setTelegramBotToken(adminUrl: String, token: String): TelegramResult {
        val t = token.trim()
        require(t.matches(BOT_TOKEN)) { "This does not look like a bot token from @BotFather" }
        val body = JSONObject().put("values", JSONObject().put("telegram_bot_token", t))
        val out = send(HiddifyQuickSetup.admin(adminUrl), "settings/", "PUT", body.toString().toRequestBody(JSON))
        return parseTelegramResult(out)
    }

    /** Makes a backup and sends it to this admin's Telegram (not kept on the server). */
    fun sendBackupToTelegram(adminUrl: String) {
        send(HiddifyQuickSetup.admin(adminUrl), "backup/telegram/", "POST", "{}".toRequestBody(JSON))
    }

    // ------------------------------------------------------------------ last-resort (DNS tunnel) links

    data class TunnelLink(val name: String, val protocol: String, val link: String)

    /**
     * DNS-tunnel links (DNSTT, Slipstream, MasterDNS) the panel lists for one user on its user API
     * (`<user page>api/v2/user/all-configs/`). Only the user's own page is asked, never with the
     * admin key; a panel that has none, or no such API, gives an empty list.
     */
    fun lastResortLinks(page: String): List<TunnelLink> {
        val uri = URI(page)
        require(uri.scheme == "https" && uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawPath.orEmpty().matches(USER_PAGE_PATH)) { "Invalid user page" }
        val raw = runCatching { text(Request.Builder().url("${page}api/v2/user/all-configs/").build()) }.getOrNull() ?: return emptyList()
        return parseTunnelLinks(raw)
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
                throw HttpError(response.code, errorText(response.code, hint))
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
        internal val BOT_TOKEN = Regex("[0-9]{8,12}:[A-Za-z0-9_-]{30,40}")
        private val BOT_TOKEN_LIKE = BOT_TOKEN
        private val BOT_NAME = Regex("[A-Za-z0-9_]{5,32}")
        private val USER_PAGE_PATH = Regex("/[A-Za-z0-9_-]{1,256}/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/")
        /** HiddifyPanel's DNS gateway protocols (proxy_v3 DNS_GATEWAY_PROTOS). */
        val DNS_TUNNEL_PROTOCOLS = setOf("dnstt", "slipstream", "masterdns")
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
                .ifBlank { o.optJSONArray("errors")?.optString(0).orEmpty() }
                .ifBlank { o.optJSONObject("field_errors")?.let { f -> f.keys().asSequence().firstOrNull()?.let { k -> f.optJSONArray(k)?.optString(0) } }.orEmpty() }
            val clean = raw.replace(UUID_LIKE, "…").replace(BOT_TOKEN_LIKE, "…").filter { !it.isISOControl() }.trim().take(200)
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

        internal fun parseTelegramState(o: JSONObject): TelegramState {
            val t = o.optJSONObject("telegram") ?: return TelegramState(bot = false, connected = false)
            return TelegramState(t.optBoolean("bot"), t.optBoolean("connected"))
        }

        /** Only the bot check of the settings answer; the rest (every setting, the token among them) is not read. */
        internal fun parseTelegramResult(o: JSONObject): TelegramResult {
            val t = o.optJSONObject("telegram") ?: return TelegramResult(ok = false, username = null, error = "The panel saved the token but did not report the bot. Check it in the official panel.")
            val name = t.optString("username").removePrefix("@").takeIf { it.matches(BOT_NAME) }
            val err = if (t.isNull("error")) null else t.optString("error").replace(BOT_TOKEN_LIKE, "…").replace(UUID_LIKE, "…")
                .filter { !it.isISOControl() }.take(200).ifBlank { null }
            return TelegramResult(t.optBoolean("ok") && err == null, name, err)
        }

        /** The panel's deep link that ties this admin's Telegram account to the bot (what "Connect Telegram" opens). */
        fun telegramConnectLink(botUsername: String, adminUrl: String): String {
            require(botUsername.matches(BOT_NAME))
            return "https://t.me/$botUsername?start=admin_${HiddifyQuickSetup.admin(adminUrl).key}"
        }

        internal fun parseTunnelLinks(raw: String): List<TunnelLink> {
            val arr = runCatching { JSONArray(raw.trim()) }.getOrNull() ?: return emptyList()
            return (0 until minOf(arr.length(), 2000)).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                if (o.optString("category", "config") != "config") return@mapNotNull null
                val link = o.optString("link").trim()
                val scheme = link.substringBefore("://", "").lowercase()
                val proto = o.optString("protocol").lowercase().takeIf { it in DNS_TUNNEL_PROTOCOLS }
                    ?: scheme.takeIf { it in DNS_TUNNEL_PROTOCOLS } ?: return@mapNotNull null
                if (scheme.isEmpty() || !scheme.matches(Regex("[a-z][a-z0-9+.-]{1,20}")) || scheme in setOf("http", "javascript", "data", "file", "intent") ||
                    link.length > 4096 || link.any { it.isISOControl() || it == ' ' }) return@mapNotNull null
                TunnelLink(o.optString("name").filter { !it.isISOControl() }.take(80).ifBlank { proto }, proto, link)
            }.distinctBy { it.link }.take(20)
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
