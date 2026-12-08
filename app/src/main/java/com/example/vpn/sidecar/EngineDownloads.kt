package com.example.vpn.sidecar

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Lower-use engine programs (scripts/engines/downloadable.txt) that the standard APK leaves out and the user
 * downloads on demand.
 *
 * Trust: the only list the app believes is [MANIFEST_ASSET], built into the APK by the release workflow and so
 * covered by the APK signature. Each entry pins the GitHub release asset's URL, its compressed size and SHA-256,
 * and the size and SHA-256 of the program it must unpack to. Nothing is read from a remote manifest.
 *
 * Storage: noBackupFilesDir/engine-programs (app-private, 0700, never world-readable or writable, never backed up).
 * A program is written to a temporary file, checked, made read-only and then renamed into place, so a partial or
 * tampered download is never started. Before each start [verifiedForLaunch] hashes it again (once per file
 * version per process).
 *
 * Starting: Android 10+ refuses to exec files from app data (W^X), so [EngineExec] starts these programs through
 * the system dynamic linker (/system/bin/linker64 or /system/bin/linker), which maps them like a library. Older
 * Android runs them directly.
 */
object EngineDownloads {
    const val MANIFEST_ASSET = "engines/downloadable.json"
    const val DIR_NAME = "engine-programs"
    /** Upper bound for one program; the largest (Lantern) is about 90 MB unpacked. */
    const val MAX_PROGRAM_BYTES = 256L * 1024 * 1024
    private val NAME = Regex("[a-z0-9_]{1,32}")
    private val HEX64 = Regex("[0-9a-f]{64}")
    private val ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64")
    /**
     * The only place a pinned engine may come from: this project's GitHub release downloads. GitHub then redirects to
     * its HTTPS asset hosts (objects.githubusercontent.com / release-assets.githubusercontent.com); those redirects
     * are followed as before, HTTPS only, and the pinned size and SHA-256 decide what is installed.
     */
    const val URL_PREFIX = "https://github.com/drfxai/MAXIMUS-VPN/releases/download/"
    /** The release segment: the app release (V1.0.6 layout) or its companion engines-<tag>; dry-run as the build script allows. */
    private val RELEASE_SEGMENT = Regex("(engines-)?(V[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}|dry-run[A-Za-z0-9._-]{0,64})")
    private val ASSET_FILE = Regex("MaximusEngine-[a-z0-9_]{1,32}-(arm64-v8a|armeabi-v7a|x86_64)-[0-9a-f]{12}\\.so\\.gz")

    data class Entry(
        val name: String,
        val version: String,
        val abi: String,
        /** Unpacked program size and SHA-256 (lowercase hex). */
        val size: Long,
        val sha256: String,
        /** The gzip release asset: size, SHA-256 and HTTPS URL. */
        val downloadSize: Long,
        val downloadSha256: String,
        val url: String
    )

    data class Manifest(val release: String, val build: Int, val entries: List<Entry>) {
        val names: List<String> get() = entries.map { it.name }.distinct()

        /** The entry for [name] in the first of [abis] (most preferred first) the manifest has. */
        fun pick(name: String, abis: List<String>): Entry? =
            abis.firstNotNullOfOrNull { abi -> entries.firstOrNull { it.name == name && it.abi == abi } }
    }

    /** Parses and strictly checks [json]. Throws on anything unexpected; the caller then treats engines as missing. */
    fun parse(json: String): Manifest {
        val root = JSONObject(json)
        require(root.getInt("schema") == 1) { "Unknown engine manifest schema" }
        val list = root.getJSONArray("engines")
        val seen = HashSet<String>()
        val entries = (0 until list.length()).map { i ->
            val o = list.getJSONObject(i)
            val e = Entry(
                name = o.getString("name"), version = o.getString("version"), abi = o.getString("abi"),
                size = o.getLong("size"), sha256 = o.getString("sha256"),
                downloadSize = o.getLong("download_size"), downloadSha256 = o.getString("download_sha256"),
                url = o.getString("url")
            )
            require(e.name.matches(NAME)) { "Bad engine name" }
            require(e.abi in ABIS) { "Bad engine ABI" }
            require(e.size in 1..MAX_PROGRAM_BYTES && e.downloadSize in 1..MAX_PROGRAM_BYTES) { "Bad engine size" }
            require(e.sha256.matches(HEX64) && e.downloadSha256.matches(HEX64)) { "Bad engine hash" }
            require(e.version.length in 1..64) { "Bad engine version" }
            require(isAllowedUrl(e.url, e.name, e.abi, e.sha256)) { "Bad engine URL" }
            require(seen.add("${e.name}/${e.abi}")) { "Repeated engine entry" }
            e
        }
        return Manifest(root.optString("release"), root.optInt("build"), entries)
    }

    /**
     * True only for https://github.com/drfxai/MAXIMUS-VPN/releases/download/<release>/<asset>, where <release> is an
     * app release or its engines-<tag> companion and <asset> is exactly the hash-named file for [name]/[abi]/[sha256]:
     * no other host, owner, repository, extra path, query, fragment, escapes or dot segments.
     */
    fun isAllowedUrl(url: String, name: String, abi: String, sha256: String): Boolean {
        if (!url.startsWith(URL_PREFIX)) return false
        if (url.any { it.isWhitespace() || it == '?' || it == '#' || it == '\\' || it == '%' || it == '@' }) return false
        val parts = url.removePrefix(URL_PREFIX).split('/')
        if (parts.size != 2) return false
        val (release, asset) = parts
        return release.matches(RELEASE_SEGMENT) && asset.matches(ASSET_FILE) &&
            asset == "MaximusEngine-$name-$abi-${sha256.take(12)}.so.gz"
    }

    // ---- State -----------------------------------------------------------------------------------------------

    @Volatile private var appContext: Context? = null
    @Volatile private var manifestCache: Manifest? = null
    @Volatile private var manifestLoaded = false
    /** Test hook: overrides the manifest and directory (no Android needed). */
    @Volatile internal var testOverride: Pair<Manifest?, File>? = null
    /** CPU ABIs this phone runs, most preferred first. */
    @Volatile internal var deviceAbis: () -> List<String> = { Build.SUPPORTED_ABIS.toList() }

    /** Files hashed since this process started: path -> (length, mtime). */
    private val verified = ConcurrentHashMap<String, Pair<Long, Long>>()

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        scope.launch { runCatching { removeStale() } }
    }

    fun manifest(): Manifest? {
        testOverride?.let { return it.first }
        if (manifestLoaded) return manifestCache
        val context = appContext ?: return null
        synchronized(this) {
            if (!manifestLoaded) {
                manifestCache = runCatching {
                    context.assets.open(MANIFEST_ASSET).use { parse(it.readBytes().toString(Charsets.UTF_8)) }
                }.getOrNull()
                manifestLoaded = true
            }
        }
        return manifestCache
    }

    fun directory(): File? = testOverride?.second ?: appContext?.let { File(it.noBackupFilesDir, DIR_NAME) }

    /** Engines this build can download for this phone (empty for a full build or one without a manifest). */
    fun available(): List<String> = manifest()?.let { m -> m.names.filter { m.pick(it, deviceAbis()) != null } }.orEmpty()

    fun isDownloadable(binary: String): Boolean = manifest()?.pick(binary, deviceAbis()) != null

    fun entry(binary: String): Entry? = manifest()?.pick(binary, deviceAbis())

    fun programFile(dir: File, binary: String) = File(dir, "lib$binary.so")
    private fun pinFile(dir: File, binary: String) = File(dir, "lib$binary.so.sha256")

    /**
     * The installed program for [binary] when it matches this APK's pins (cheap check: size and the pin recorded
     * at install). Null when it is not downloaded or was downloaded for another build.
     */
    fun installed(binary: String): File? {
        val dir = directory() ?: return null
        val entry = entry(binary) ?: return null
        return installedIn(dir, entry)
    }

    internal fun installedIn(dir: File, entry: Entry): File? {
        val file = programFile(dir, entry.name)
        val pin = pinFile(dir, entry.name)
        if (!file.isFile || file.length() != entry.size || !pin.isFile) return null
        val recorded = runCatching { pin.readText().trim() }.getOrNull() ?: return null
        return file.takeIf { recorded == "${entry.abi} ${entry.sha256}" }
    }

    /**
     * Hashes [file] against this APK's pin before it is started, once per file version per process. Returns false
     * (and deletes the file) when it no longer matches.
     */
    fun verifiedForLaunch(file: File): Boolean {
        val dir = directory() ?: return false
        if (file.parentFile?.canonicalPath != dir.canonicalPath) return false
        val binary = file.name.removePrefix("lib").removeSuffix(".so")
        val entry = entry(binary) ?: return false
        if (installedIn(dir, entry)?.canonicalPath != file.canonicalPath) return false
        val stamp = file.length() to file.lastModified()
        if (verified[file.canonicalPath] == stamp) return true
        val ok = runCatching { sha256(file.inputStream()) == entry.sha256 }.getOrDefault(false)
        if (ok) verified[file.canonicalPath] = stamp else delete(binary)
        return ok
    }

    /** True when [file] is a downloaded program (under the private engine directory). */
    fun isDownloaded(file: File): Boolean {
        val dir = directory() ?: return false
        return runCatching { file.parentFile?.canonicalPath == dir.canonicalPath }.getOrDefault(false)
    }

    // ---- Install ---------------------------------------------------------------------------------------------

    sealed interface Progress {
        data class Downloading(val percent: Int) : Progress
        data class Failed(val reason: String) : Progress
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val _progress = MutableStateFlow<Map<String, Progress>>(emptyMap())
    /** Downloads in progress or failed, by binary name; the settings screen shows these. */
    val progress: StateFlow<Map<String, Progress>> = _progress.asStateFlow()
    private val _changes = MutableStateFlow(0)
    /** Bumped whenever an engine is installed or removed, so screens re-read [installed]. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            // GitHub redirects release downloads to its HTTPS asset host; never follow a switch to plain HTTP.
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Build 197 Iran test: Smart Connect's first Lantern download failed with `Unable to resolve host "github.com"`
     * about 3 s after the VPN permission was granted (the phone's own NTP lookup failed at the same moment), so the
     * first Smart Connect fell to the slow saved-server race (124 s instead of about 23 s). A failure before the
     * first byte that looks like a short network gap (no DNS answer, refused or timed-out connect, no route) is now
     * retried after these pauses (about 17 s in all, inside Smart Connect's 60 s download budget); retries alternate
     * between the default route and the phone's physical network, looked up directly. A failure after bytes have
     * arrived, or a check failure (size, hash, HTTP status), is never retried.
     */
    internal val RETRY_DELAYS_MS = longArrayOf(2_000, 3_000, 5_000, 7_000)

    /** True when [e] (or its cause) is a connect-phase network gap worth one more try. */
    internal fun isTransient(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth++ < 5) {
            if (t is java.net.UnknownHostException || t is java.net.ConnectException ||
                t is java.net.SocketTimeoutException || t is java.net.NoRouteToHostException) return true
            t = t.cause
        }
        return false
    }

    /** Attempt [attempt] (0-based) goes over the physical network instead of the default route: every odd retry. */
    internal fun usePhysical(attempt: Int): Boolean = attempt % 2 == 1

    /** [client] bound to the phone's physical network (names looked up there too), or null when there is none. */
    private fun physicalClient(context: Context): OkHttpClient? = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        val net = com.example.vpn.smart.NetworkCapabilityDetector.physical(cm) ?: return null
        client.newBuilder().socketFactory(net.socketFactory).dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = net.getAllByName(hostname).toList()
        }).build()
    }.getOrNull()

    /** Starts (or keeps) the download of [binary] in the background. */
    fun download(context: Context, binary: String) {
        init(context)
        val entry = entry(binary) ?: return
        if (jobs[binary]?.isActive == true) return
        _progress.update { it + (binary to Progress.Downloading(0)) }
        jobs[binary] = scope.launch {
            try {
                com.example.update.UpdateNetworkPolicy.requireAllowed(context)
                val dir = directory() ?: error("No app storage")
                var attempt = 0
                while (true) {
                    var started = false
                    try {
                        downloadOnce(context, binary, entry, dir, if (usePhysical(attempt)) physicalClient(context) ?: client else client) { started = true }
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (started || attempt >= RETRY_DELAYS_MS.size || !isTransient(e)) throw e
                        kotlinx.coroutines.delay(RETRY_DELAYS_MS[attempt++])
                        com.example.update.UpdateNetworkPolicy.requireAllowed(context)
                    }
                }
                _progress.update { it - binary }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _progress.update { it - binary }
                throw e
            } catch (e: Exception) {
                _progress.update { it + (binary to Progress.Failed(e.message?.take(120) ?: e.javaClass.simpleName)) }
            } finally {
                jobs.remove(binary)
                _changes.update { it + 1 }
            }
        }
    }

    private suspend fun downloadOnce(context: Context, binary: String, entry: Entry, dir: File, http: OkHttpClient, onBytes: () -> Unit) {
        val request = Request.Builder().url(entry.url).build()
        http.newCall(request).execute().use { reply ->
            check(reply.isSuccessful) { "HTTP ${reply.code}" }
            check(reply.request.url.isHttps) { "Insecure redirect" }
            val body = reply.body ?: error("Empty download")
            check(body.contentLength() <= entry.downloadSize) { "Download is larger than pinned" }
            onBytes()
            body.byteStream().use { input ->
                install(dir, entry, input) { percent ->
                    com.example.update.UpdateNetworkPolicy.requireAllowed(context)
                    _progress.update { it + (binary to Progress.Downloading(percent)) }
                }
            }
        }
    }

    fun cancel(binary: String) {
        jobs.remove(binary)?.cancel()
        _progress.update { it - binary }
    }

    fun dismissFailure(binary: String) = _progress.update { m -> if (m[binary] is Progress.Failed) m - binary else m }

    fun delete(binary: String): Boolean {
        val dir = directory() ?: return false
        require(binary.matches(NAME))
        pinFile(dir, binary).delete()
        val file = programFile(dir, binary)
        verified.remove(file.absolutePath)
        runCatching { verified.remove(file.canonicalPath) }
        val gone = !file.exists() || file.delete()
        _changes.update { it + 1 }
        return gone
    }

    /**
     * Reads the gzip asset from [input], checks its size and SHA-256 against [entry], unpacks it (bounded by the
     * pinned program size), checks the program's SHA-256, then puts it in place read-only. Throws on any mismatch
     * and leaves nothing behind. [progress] gets 0..100 over the compressed bytes.
     */
    internal suspend fun install(dir: File, entry: Entry, input: InputStream, progress: suspend (Int) -> Unit = {}): File {
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create engine folder" }
        protectDirectory(dir)
        val packed = File.createTempFile(".dl-${entry.name}-", ".gz", dir)
        val unpacked = File.createTempFile(".in-${entry.name}-", ".so", dir)
        try {
            protectFile(packed)
            protectFile(unpacked)
            val packedDigest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            var lastPercent = -1
            FileOutputStream(packed).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                    check(count <= entry.downloadSize) { "Download is larger than pinned" }
                    packedDigest.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                    val percent = (count * 100 / entry.downloadSize).toInt()
                    if (percent != lastPercent) { lastPercent = percent; progress(percent) }
                }
                out.fd.sync()
            }
            check(count == entry.downloadSize) { "Download is incomplete" }
            check(hex(packedDigest.digest()) == entry.downloadSha256) { "Download checksum mismatch" }

            val programDigest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            GZIPInputStream(packed.inputStream().buffered()).use { gz ->
                FileOutputStream(unpacked).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = gz.read(buffer)
                        if (n < 0) break
                        written += n
                        check(written <= entry.size) { "Engine program is larger than pinned" }
                        programDigest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                    }
                    out.fd.sync()
                }
            }
            check(written == entry.size) { "Engine program size mismatch" }
            check(hex(programDigest.digest()) == entry.sha256) { "Engine program checksum mismatch" }
            checkElf(unpacked, entry.abi)

            // Owner read + execute only: nobody can rewrite it in place, and no other app can read it.
            check(unpacked.setWritable(false, false) && unpacked.setReadable(false, false) &&
                unpacked.setExecutable(false, false) && unpacked.setReadable(true, true) &&
                unpacked.setExecutable(true, true)) { "Cannot protect engine program" }
            val target = programFile(dir, entry.name)
            val pin = pinFile(dir, entry.name)
            synchronized(this) {
                pin.delete()
                if (target.exists()) check(target.delete()) { "Cannot replace engine program" }
                check(unpacked.renameTo(target)) { "Cannot place engine program" }
                val pinTemp = File(dir, ".pin-${entry.name}")
                pinTemp.writeText("${entry.abi} ${entry.sha256}")
                protectFile(pinTemp)
                check(pinTemp.renameTo(pin)) { "Cannot record engine pin" }
            }
            verified[target.canonicalPath] = target.length() to target.lastModified()
            return target
        } finally {
            packed.delete()
            unpacked.delete()
        }
    }

    /** Removes programs and leftovers that this APK's manifest no longer pins (e.g. after an app update). */
    internal fun removeStale() {
        val dir = directory() ?: return
        val files = dir.listFiles() ?: return
        val keep = HashSet<String>()
        manifest()?.let { m ->
            m.names.forEach { name ->
                val entry = m.pick(name, deviceAbis()) ?: return@forEach
                if (installedIn(dir, entry) != null) keep += listOf("lib$name.so", "lib$name.so.sha256")
            }
        }
        files.filter { it.name !in keep }.forEach { it.delete() }
    }

    private fun protectDirectory(dir: File) {
        dir.setReadable(false, false); dir.setWritable(false, false); dir.setExecutable(false, false)
        dir.setReadable(true, true); dir.setWritable(true, true); dir.setExecutable(true, true)
    }

    private fun protectFile(file: File) {
        check(file.setReadable(false, false) && file.setWritable(false, false) &&
            file.setReadable(true, true) && file.setWritable(true, true)) { "Cannot protect engine file" }
    }

    internal fun checkElf(file: File, abi: String) {
        val header = ByteArray(20)
        val n = file.inputStream().use { it.read(header) }
        check(n == 20 && header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte() && header[5] == 1.toByte()) { "Not an engine program" }
        val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
        val expected = when (abi) { "arm64-v8a" -> 2 to 183; "armeabi-v7a" -> 1 to 40; "x86_64" -> 2 to 62; else -> error("ABI") }
        check(header[4].toInt() == expected.first && machine == expected.second) { "Engine program is for another CPU" }
    }

    internal fun sha256(input: InputStream): String = input.use {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) { val n = it.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        hex(digest.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /** Friendly names for the settings list; the binary name otherwise. */
    fun displayName(binary: String): String = when (binary) {
        "radiance" -> "Lantern / Radiance"
        "mihomo" -> "Mihomo"
        "shirokhorshid" -> "Shir o Khorshid"
        "usque" -> "MASQUE (usque)"
        "cottendns" -> "CottenDNS"
        "matrixtransport" -> "Matrix transport"
        "dnstt" -> "DNS tunnel (dnstt)"
        "slipstream" -> "Slipstream"
        "soar" -> "SOAR"
        else -> binary
    }
}

/** How a program file is started: directly when it is Android-installed, through the linker when downloaded. */
object EngineExec {
    /** Test hook for the Android version. */
    @Volatile internal var sdkInt: () -> Int = { Build.VERSION.SDK_INT }

    /**
     * [command] with a downloaded program (first element) checked against its pin and, on Android 10+, prefixed
     * with the system linker. Other commands are returned unchanged.
     */
    fun command(command: List<String>): List<String> {
        val program = command.firstOrNull()?.let(::File) ?: return command
        if (!EngineDownloads.isDownloaded(program)) return command
        check(EngineDownloads.verifiedForLaunch(program)) { "Downloaded engine failed its integrity check; download it again" }
        return wrap(command, program)
    }

    internal fun wrap(command: List<String>, program: File): List<String> {
        if (sdkInt() < 29) return command
        // An ELF's class byte says 32- or 64-bit; each has its own linker.
        val is64 = program.inputStream().use { s -> ByteArray(5).also { s.read(it) }[4].toInt() == 2 }
        val linker = if (is64) "/system/bin/linker64" else "/system/bin/linker"
        return listOf(linker, program.absolutePath) + command.drop(1)
    }
}
