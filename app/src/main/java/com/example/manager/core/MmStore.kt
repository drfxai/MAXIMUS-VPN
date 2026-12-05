package com.example.manager.core

import android.content.Context
import com.example.data.security.SecureStorage
import org.json.JSONArray
import org.json.JSONObject

/** Seals and opens text. The app uses the Android Keystore AES-GCM key; tests use a fake. */
interface SecretBox {
    /** Returns the sealed text, or throws when it cannot be sealed (never stores plaintext). */
    fun seal(plain: String): String
    /** Returns the plain text, or null when the sealed text cannot be opened. */
    fun open(sealed: String): String?
}

/** [SecretBox] backed by the app's Keystore master key (AES-256-GCM, a fresh IV per value). */
class KeystoreSecretBox(private val context: Context) : SecretBox {
    override fun seal(plain: String): String {
        if (plain.isEmpty()) return ""
        val sealed = SecureStorage.encrypt(plain, context)
        check(sealed.isNotEmpty()) { "The phone's secure key store is not available; nothing was saved" }
        return sealed
    }

    override fun open(sealed: String): String? =
        if (sealed.isEmpty()) "" else SecureStorage.decrypt(sealed, context).takeIf { it.isNotEmpty() }
}

/** Where the store keeps its one sealed blob. */
interface BlobFile {
    fun read(): String?
    fun write(value: String)
}

/**
 * The manager's servers, installs and Cloudflare deployments. The whole list (including hosts,
 * passwords, keys and panel credentials) is kept as one AES-GCM sealed JSON blob, so nothing about a
 * server is readable outside the app even on a rooted backup.
 */
class MmStore(private val box: SecretBox, private val file: BlobFile) {
    @Volatile private var cache: Snapshot? = null

    data class Snapshot(val servers: List<MmServer> = emptyList(), val cloudflare: List<MmCloudflareDeploy> = emptyList(), val cfToken: String = "")

    @Synchronized
    fun load(): Snapshot {
        cache?.let { return it }
        val raw = file.read().orEmpty()
        val snapshot = if (raw.isBlank()) Snapshot() else {
            val json = box.open(raw) ?: error("Saved Maximus Manager data could not be unlocked on this phone")
            parse(json)
        }
        cache = snapshot
        return snapshot
    }

    fun servers(): List<MmServer> = load().servers

    fun server(id: String): MmServer? = servers().firstOrNull { it.id == id }

    @Synchronized
    fun upsert(server: MmServer) = save(load().let { s ->
        s.copy(servers = if (s.servers.any { it.id == server.id }) s.servers.map { if (it.id == server.id) server else it } else s.servers + server)
    })

    @Synchronized
    fun remove(id: String) = save(load().let { s -> s.copy(servers = s.servers.filterNot { it.id == id }) })

    @Synchronized
    fun addInstall(serverId: String, install: MmInstall) {
        val server = server(serverId) ?: return
        upsert(server.copy(installs = server.installs.filterNot { it.kind == install.kind } + install))
    }

    @Synchronized
    fun removeInstall(serverId: String, installId: String) {
        val server = server(serverId) ?: return
        upsert(server.copy(installs = server.installs.filterNot { it.id == installId }))
    }

    @Synchronized
    fun saveCloudflare(deploy: MmCloudflareDeploy) = save(load().let { s ->
        s.copy(cloudflare = s.cloudflare.filterNot { it.accountId == deploy.accountId && it.scriptName == deploy.scriptName } + deploy)
    })

    @Synchronized
    fun removeCloudflare(accountId: String, scriptName: String) = save(load().let { s ->
        s.copy(cloudflare = s.cloudflare.filterNot { it.accountId == accountId && it.scriptName == scriptName })
    })

    @Synchronized
    fun setCloudflareToken(token: String) = save(load().copy(cfToken = token.trim()))

    @Synchronized
    private fun save(snapshot: Snapshot) {
        file.write(box.seal(serialize(snapshot)))
        cache = snapshot
    }

    companion object {
        fun forContext(context: Context): MmStore {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("maximus_manager_v1", Context.MODE_PRIVATE)
            return MmStore(KeystoreSecretBox(app), object : BlobFile {
                override fun read(): String? = prefs.getString("blob", null)
                override fun write(value: String) { check(prefs.edit().putString("blob", value).commit()) { "Could not save" } }
            })
        }

        internal fun serialize(s: Snapshot): String = JSONObject()
            .put("v", 1)
            .put("servers", JSONArray().apply { s.servers.forEach { put(it.toJson()) } })
            .put("cloudflare", JSONArray().apply { s.cloudflare.forEach { put(it.toJson()) } })
            .put("cfToken", s.cfToken)
            .toString()

        internal fun parse(json: String): Snapshot {
            val o = JSONObject(json)
            val servers = o.optJSONArray("servers")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(MmServer::fromJson) } }.orEmpty()
            val cf = o.optJSONArray("cloudflare")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(MmCloudflareDeploy::fromJson) } }.orEmpty()
            return Snapshot(servers, cf, o.optString("cfToken"))
        }
    }
}

/** A Maximus-Panel worker the manager deployed to the user's Cloudflare account. */
data class MmCloudflareDeploy(
    val accountId: String,
    val accountName: String,
    val scriptName: String,
    val kvNamespaceId: String,
    val url: String,
    val version: String,
    val deployedAt: Long = System.currentTimeMillis(),
    val setupKey: String = ""
) {
    override fun toString(): String = "MmCloudflareDeploy(script=$scriptName, version=$version)"

    fun toJson(): JSONObject = JSONObject().put("accountId", accountId).put("accountName", accountName)
        .put("scriptName", scriptName).put("kv", kvNamespaceId).put("url", url).put("version", version)
        .put("deployedAt", deployedAt).put("setupKey", setupKey)

    companion object {
        fun fromJson(o: JSONObject) = MmCloudflareDeploy(
            o.optString("accountId"), o.optString("accountName"), o.optString("scriptName"), o.optString("kv"),
            o.optString("url"), o.optString("version"), o.optLong("deployedAt"), o.optString("setupKey")
        )
    }
}
