package com.drfxai.maximus.core.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Every engine of the Android app and how the Windows app has it. Like the phone, only the core engines are in the
 * installer; the lower-use ones are downloaded in-app (Settings > Engine updates) and checked against the pinned
 * manifest the app was built with ([EngineManifest]). Engines without a Windows build say why.
 */
object WindowsEngines {
    enum class Delivery { BUNDLED, DOWNLOADABLE, NOT_ON_WINDOWS }

    /**
     * [id] is the downloadable engine's folder and manifest id; [main] its program inside that folder (or the bundled
     * file in the app's engine folder); [usedBy] the connections that run it (empty: delivered for advanced use only).
     */
    data class Engine(val id: String, val name: String, val delivery: Delivery, val main: String?, val license: String,
                      val usedBy: List<EngineId> = emptyList(), val note: String = "")

    val ALL: List<Engine> = listOf(
        Engine("sing-box", "sing-box", Delivery.BUNDLED, EngineId.SINGBOX, "GPL-3.0-or-later", listOf(EngineId.NODE)),
        Engine("lantern", "Lantern / Radiance", Delivery.BUNDLED, EngineId.RADIANCE, "GPL-3.0", listOf(EngineId.LANTERN)),
        Engine("psiphon", "Psiphon", Delivery.BUNDLED, EngineId.PSIPHON_EXE, "GPL-3.0", listOf(EngineId.PSIPHON)),
        Engine("shirokhorshid", "Shir o Khorshid", Delivery.BUNDLED, EngineId.SHIROKHORSHID_EXE, "GPL-3.0", listOf(EngineId.SHIROKHORSHID)),
        Engine("tor", "Tor (Snowflake, obfs4, WebTunnel, meek)", Delivery.DOWNLOADABLE, "tor/tor.exe", "BSD-3-Clause", listOf(EngineId.TOR)),
        Engine("masque", "Cloudflare WARP over MASQUE (usque)", Delivery.DOWNLOADABLE, "usque.exe", "MIT", listOf(EngineId.MASQUE)),
        Engine("xray", "Xray-core", Delivery.DOWNLOADABLE, "xray.exe", "MPL-2.0"),
        Engine("serverless", "Serverless (patterniha Xray fork)", Delivery.DOWNLOADABLE, "xray-serverless.exe", "MPL-2.0"),
        Engine("mihomo", "Mihomo", Delivery.DOWNLOADABLE, "mihomo.exe", "GPL-3.0"),
        Engine("dnstt", "dnstt (DNS tunnel)", Delivery.DOWNLOADABLE, "dnstt.exe", "CC0-1.0"),
        // The pinned Aether 2.5.2 with the Android hardening (scripts/connections/harden-aether.py), built for Windows x64
        // by scripts/windows/build-aether.sh; its source is the same Aether-source.tar.gz as Android's.
        Engine("aether", "Aether (Cloudflare WARP: MASQUE, WireGuard)", Delivery.DOWNLOADABLE, EngineId.AETHER_EXE, "AGPL-3.0-only", listOf(EngineId.AETHER)),
        Engine("byedpi", "ByeDPI", Delivery.NOT_ON_WINDOWS, null, "MIT", note = "Android uses it as a per-peer fake-SNI transport; no Windows equivalent yet"),
        Engine("cottendns", "CottenDNS", Delivery.NOT_ON_WINDOWS, null, "MIT", note = "Android-only strict-DNS patches"),
        Engine("soar", "SOAR", Delivery.NOT_ON_WINDOWS, null, "Apache-2.0", note = "Android-only adapter"),
        Engine("slipstream", "Slipstream", Delivery.NOT_ON_WINDOWS, null, "Apache-2.0", note = "C/picoquic; no Windows build yet"),
        Engine("amneziawg", "AmneziaWG", Delivery.NOT_ON_WINDOWS, null, "MIT", note = "Needs its own Windows driver"),
    )

    fun byId(id: String): Engine? = ALL.firstOrNull { it.id == id }
    val downloadable: List<Engine> get() = ALL.filter { it.delivery == Delivery.DOWNLOADABLE }
}

/**
 * The pinned manifest of the downloadable engines (scripts/windows/engine_manifest.py writes it; the app is built with
 * it as a resource, so it is as trustworthy as the installed app itself). A downloaded ZIP is accepted only when its
 * size and SHA-256 equal the manifest's, and only the files the manifest lists are unpacked, each with its own size and
 * SHA-256 checked; any other entry, a path that leaves the engine's folder, or a duplicate refuses the whole ZIP.
 */
object EngineManifest {
    const val SCHEMA = "maximus-windows-engines/1"
    const val RESOURCE = "engines/windows-engines.json"
    const val ASSET_PREFIX = "MAXIMUS-VPN-Windows-engine-"
    /** The largest engine ZIP or unpacked file the helper will take. */
    const val MAX_BYTES = 200L * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }
    private val sha = Regex("^[0-9a-f]{64}$")
    private val safePath = Regex("^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$")
    private val idPattern = Regex("^[a-z][a-z0-9-]{1,31}$")

    @Serializable
    data class FileEntry(val path: String, val size: Long, val sha256: String)

    @Serializable
    data class Engine(val id: String, val version: String, val asset: String, val size: Long, val sha256: String, val files: List<FileEntry>)

    @Serializable
    data class Manifest(val schema: String = SCHEMA, val engines: List<Engine> = emptyList()) {
        fun engine(id: String): Engine? = engines.firstOrNull { it.id == id }
    }

    class Refused(message: String) : IllegalArgumentException(message)

    val EMPTY = Manifest()

    fun safe(path: String): Boolean = safePath.matches(path) && path.split('/').none { it == "." || it == ".." }

    /** Parses and checks the manifest's shape (ids, names, hashes, paths); throws [Refused]. */
    fun parse(text: String): Manifest {
        val m = runCatching { json.decodeFromString(Manifest.serializer(), text) }.getOrNull() ?: throw Refused("engine manifest unreadable")
        if (m.schema != SCHEMA) throw Refused("unknown engine manifest schema")
        if (m.engines.map { it.id }.toSet().size != m.engines.size) throw Refused("duplicate engine in manifest")
        m.engines.forEach { e ->
            if (!idPattern.matches(e.id)) throw Refused("bad engine id")
            if (!e.asset.startsWith("$ASSET_PREFIX${e.id}-") || !e.asset.endsWith(".zip") || !safe(e.asset)) throw Refused("bad asset name for ${e.id}")
            if (!sha.matches(e.sha256) || e.size !in 1..MAX_BYTES) throw Refused("bad hash or size for ${e.id}")
            if (e.files.isEmpty() || e.files.map { it.path.lowercase() }.toSet().size != e.files.size) throw Refused("bad file list for ${e.id}")
            e.files.forEach { f -> if (!safe(f.path) || !sha.matches(f.sha256) || f.size !in 0..MAX_BYTES) throw Refused("bad file entry in ${e.id}") }
        }
        return m
    }

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** The downloaded ZIP itself: size, then SHA-256. Throws [Refused]. */
    fun checkZip(zip: File, e: Engine) {
        if (zip.length() != e.size) throw Refused("${e.id}: size ${zip.length()} is not the pinned ${e.size}")
        val got = zip.inputStream().use(::sha256)
        if (got != e.sha256) throw Refused("${e.id}: SHA-256 does not match the pinned one")
    }

    /**
     * Unpacks [zip] (already checked with [checkZip]) into [dest], which must be empty: only the listed files, each
     * written then checked against its own size and SHA-256. Throws [Refused] on anything unexpected; the caller deletes
     * [dest] then.
     */
    fun unpack(zip: File, e: Engine, dest: File) {
        val want = e.files.associateBy { it.path }
        val seen = HashSet<String>()
        val root = dest.canonicalFile
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val entry = z.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name
                val f = want[name] ?: throw Refused("${e.id}: unexpected file $name in the ZIP")
                if (!seen.add(name)) throw Refused("${e.id}: $name appears twice")
                val out = File(root, name).canonicalFile
                if (!out.path.startsWith(root.path + File.separator)) throw Refused("${e.id}: $name leaves the engine folder")
                out.parentFile.mkdirs()
                val md = MessageDigest.getInstance("SHA-256")
                var total = 0L
                out.outputStream().use { o ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = z.read(buf); if (n < 0) break
                        total += n
                        if (total > f.size) throw Refused("${e.id}: $name is larger than pinned")
                        md.update(buf, 0, n); o.write(buf, 0, n)
                    }
                }
                val got = md.digest().joinToString("") { "%02x".format(it) }
                if (total != f.size || got != f.sha256) throw Refused("${e.id}: $name does not match the pinned SHA-256")
            }
        }
        if (seen.size != want.size) throw Refused("${e.id}: the ZIP is missing ${want.keys.first { it !in seen }}")
    }

    /** An installed engine folder still holds exactly what the manifest pins (checked before each start). */
    fun intact(dir: File, e: Engine): Boolean = e.files.all { f ->
        val file = File(dir, f.path)
        file.isFile && file.length() == f.size && file.inputStream().use(::sha256) == f.sha256
    }
}
