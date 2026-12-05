package com.example.manager.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Maximus Manager: the user's own Ubuntu servers, managed over SSH from the phone.
 *
 * Everything in this package is self-contained: it keeps its own encrypted store, SSH sessions and
 * installers, so it never changes the Servers & Panels data the rest of the app keeps.
 */
enum class MmAuth { PASSWORD, KEY }

/** One SSH server. [password] and [privateKey] are secrets: they live only in the encrypted store. */
data class MmServer(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int = 22,
    val username: String = "root",
    val auth: MmAuth = MmAuth.PASSWORD,
    val password: String = "",
    val privateKey: String = "",
    val publicKey: String = "",
    /** OpenSSH-style `SHA256:...` fingerprint the user confirmed (trust on first use). */
    val hostKeySha256: String = "",
    val hostKeyType: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val installs: List<MmInstall> = emptyList()
) {
    val canSignIn: Boolean get() = if (auth == MmAuth.KEY) privateKey.isNotBlank() else password.isNotBlank()

    /** Everything a log or a crash report may show about this server: no secrets. */
    override fun toString(): String = "MmServer(id=$id, name=$name, port=$port, auth=$auth, installs=${installs.size})"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("host", host).put("port", port).put("username", username)
        .put("auth", auth.name).put("password", password).put("privateKey", privateKey).put("publicKey", publicKey)
        .put("hostKeySha256", hostKeySha256).put("hostKeyType", hostKeyType).put("createdAt", createdAt)
        .put("installs", JSONArray().apply { installs.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject): MmServer = MmServer(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = o.optString("name"),
            host = o.optString("host"),
            port = o.optInt("port", 22),
            username = o.optString("username", "root"),
            auth = runCatching { MmAuth.valueOf(o.optString("auth")) }.getOrDefault(MmAuth.PASSWORD),
            password = o.optString("password"),
            privateKey = o.optString("privateKey"),
            publicKey = o.optString("publicKey"),
            hostKeySha256 = o.optString("hostKeySha256"),
            hostKeyType = o.optString("hostKeyType"),
            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
            installs = o.optJSONArray("installs")?.let { a -> (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(MmInstall::fromJson) } }.orEmpty()
        )
    }
}

/**
 * Something the manager installed on a server. Credentials ([secrets]) are shown once after install
 * and then only on request; they are stored encrypted with the server.
 */
data class MmInstall(
    val id: String = UUID.randomUUID().toString(),
    val kind: String,
    val title: String,
    val installedAt: Long = System.currentTimeMillis(),
    /** systemd units (or docker compose projects) that make up the install, for health checks. */
    val units: List<String> = emptyList(),
    /** Public ports the install listens on, as "443/tcp", "8443/udp". */
    val ports: List<String> = emptyList(),
    /** Panel address on the server (often 127.0.0.1:PORT, opened through an SSH tunnel). */
    val panelUrl: String = "",
    val secrets: Map<String, String> = emptyMap(),
    /** Client links the phone can import (vless://, hysteria2://, tuic://, trojan://, slipstream...). */
    val links: List<String> = emptyList(),
    val notes: String = ""
) {
    override fun toString(): String = "MmInstall(kind=$kind, units=$units, ports=$ports, links=${links.size})"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("kind", kind).put("title", title).put("installedAt", installedAt)
        .put("units", JSONArray(units)).put("ports", JSONArray(ports)).put("panelUrl", panelUrl)
        .put("secrets", JSONObject(secrets as Map<*, *>)).put("links", JSONArray(links)).put("notes", notes)

    companion object {
        fun fromJson(o: JSONObject): MmInstall = MmInstall(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            kind = o.optString("kind"),
            title = o.optString("title"),
            installedAt = o.optLong("installedAt"),
            units = o.optJSONArray("units").strings(),
            ports = o.optJSONArray("ports").strings(),
            panelUrl = o.optString("panelUrl"),
            secrets = o.optJSONObject("secrets")?.let { s -> s.keys().asSequence().associateWith { s.optString(it) } }.orEmpty(),
            links = o.optJSONArray("links").strings(),
            notes = o.optString("notes")
        )

        private fun JSONArray?.strings(): List<String> = this?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
    }
}

/** Input checks shared by the add-server form and every command builder. */
object MmValidation {
    private val HOST = Regex("^(?=.{1,253}$)[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$")
    private val IPV6 = Regex("^[0-9A-Fa-f:.]{2,45}$")
    private val USER = Regex("^[a-z_][a-z0-9_.-]{0,31}$")

    fun host(raw: String): String? {
        val h = raw.trim().removePrefix("[").removeSuffix("]")
        return h.takeIf { HOST.matches(it) || (it.contains(':') && IPV6.matches(it)) }
    }

    fun port(raw: String): Int? = raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    fun username(raw: String): String? = raw.trim().takeIf { USER.matches(it) }
}
