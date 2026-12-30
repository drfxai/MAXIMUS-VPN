package com.example.vpn.verify

import com.example.vpn.diagnostics.FailureStage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Opens a TCP stream to host:port along the route under test (the VPN network, or an engine's port). */
fun interface Dialer {
    fun open(host: String, port: Int, timeoutMs: Int): Socket
}

/**
 * Real transfers along one route: a small request (the ordinary "does it carry traffic" check), a
 * download whose every byte is counted, and an upload the far side must echo back. Each check is bounded
 * in bytes and time, verifies the reference's certificate and name, and reports a check it could not run
 * as not tested rather than failed.
 *
 * The references are ordinary public services outside Cloudflare first (a Cloudflare Worker exit cannot
 * reach Cloudflare-hosted sites), each with a second reference on another provider. A payload carries no
 * identifier: random text with a random marker at its end.
 */
class TrafficCheck(
    private val dialer: Dialer,
    /** Off only in tests, which run a plain HTTP server on the loopback interface. */
    private val tls: Boolean = true,
    private val downloads: List<Target> = DOWNLOADS,
    private val uploads: List<Target> = UPLOADS,
    private val small: Target = SMALL,
    private val stepTimeoutMs: Int = STEP_TIMEOUT_MS,
    private val random: java.util.Random = SecureRandom(),
    private val sslFactory: () -> SSLSocketFactory = { SSLSocketFactory.getDefault() as SSLSocketFactory },
    private val hostnameVerifier: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val smallFallbacks: List<Target> = if (small == SMALL) SMALL_FALLBACKS else emptyList(),
    private val onTlsVerified: () -> Unit = {},
    /** Upload sizes tried in order on each reference; the first that is not confirmed ends that reference. */
    private val uploadGrades: List<Int> = UPLOAD_GRADES,
    /**
     * The route exits through a Cloudflare Worker (BPB): it cannot reach Cloudflare-hosted references, so
     * those are skipped instead of spending a timeout on them.
     */
    private val cloudflareWorkerExit: Boolean = false,
    /** Total time the graded upload may spend before it starts no further transfer; default 3 steps. */
    private val uploadBudgetMs: Long = stepTimeoutMs * 3L
) {
    /**
     * [echoes]: the reference sends the request body back (the end-of-payload marker proves receipt); a
     * reference that does not echo proves receipt by answering 2xx only after the whole body arrived.
     * [cloudflare]: hosted on Cloudflare, so unreachable through a Cloudflare Worker exit.
     */
    data class Target(val host: String, val port: Int, val path: String, val expectBytes: Int = 0,
                      val echoes: Boolean = true, val cloudflare: Boolean = false) {
        override fun toString(): String = host
    }

    /** What the last [upload] measured, grade by grade on every reference it tried; null before. */
    @Volatile var lastUploadProbe: UploadProbe? = null
        private set

    /** One small request (HTTP 204 expected); returns its round-trip time. Throws on any failure. */
    fun smallRequest(): Long {
        val started = clock()
        var failure: IOException? = null
        for (target in listOf(small) + smallFallbacks) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            try {
                val r = exchange(target, "GET", null, keepBody = false)
                if (r.status !in 200..299) throw IOException("Probe returned HTTP ${r.status}")
                return (clock() - started).coerceAtLeast(1)
            } catch (e: IOException) {
                if (failure == null) failure = e else failure.addSuppressed(e)
            }
        }
        throw failure ?: IOException("No probe reference")
    }

    /**
     * One GET that reads at most [maxBytes] of the body and returns the HTTP status with that much text. Any status
     * counts as an answer: the certificate and name were verified first, so the far side is who it says it is.
     * Throws on a network or TLS failure.
     */
    fun fetchText(t: Target, maxBytes: Int = 8_192): Pair<Int, String> {
        val r = exchange(t, "GET", null, keepBody = true, maxBodyBytes = maxBytes.coerceIn(1, MAX_BODY))
        return r.status to (r.body?.toString(Charsets.UTF_8.name()) ?: "")
    }

    /** The HTTP status of one capped GET to [t] (verified TLS first); throws when no answer came. */
    fun status(t: Target): Int = exchange(t, "GET", null, keepBody = false, maxBodyBytes = 1_024).status

    fun download(): LegResult = firstPassing(downloads.filterNot { cloudflareWorkerExit && it.cloudflare }) { t -> downloadFrom(t) }

    /**
     * Graded upload: [uploadGrades] (16 KB, 64 KB, 256 KB) in turn on each reference, stopping a reference at
     * its first unconfirmed grade and the whole check at the first reference that confirms every grade (or
     * when [uploadBudgetMs] is spent). The leg passes once at least [UPLOAD_PASS_BYTES] were confirmed, so a
     * route whose 64 KB went through but whose 256 KB stalled reads as partial, not as a plain failure; the
     * per-grade detail, bytes written over time and where it stalled are kept in [lastUploadProbe].
     */
    fun upload(): LegResult {
        val started = clock()
        val attempts = mutableListOf<UploadProbe.HostAttempt>()
        val skipped = mutableListOf<String>()
        val notTested = mutableListOf<String>()
        for (t in uploads) {
            if (cloudflareWorkerExit && t.cloudflare) { skipped += t.host; continue }
            if (attempts.isNotEmpty() && clock() - started >= uploadBudgetMs) { skipped += t.host; continue }
            val grades = mutableListOf<UploadProbe.Grade>()
            var reason: String? = null
            for (size in uploadGrades) {
                if (grades.isNotEmpty() && clock() - started >= uploadBudgetMs) break
                val (grade, why) = uploadGrade(t, size)
                grades += grade
                if (why != null) reason = why
                if (grade.outcome != UploadProbe.Outcome.OK) break
            }
            val attempt = UploadProbe.HostAttempt(t.host, grades)
            if (grades.firstOrNull()?.outcome == UploadProbe.Outcome.NOT_TESTED) notTested += reason ?: "${t.host}: not tested"
            attempts += attempt
            if (attempt.complete(uploadGrades)) break
        }
        val probe = UploadProbe(attempts, skipped, uploadGrades)
        lastUploadProbe = probe
        return probe.toLeg(notTested)
    }

    /** Download then upload, as one piece of evidence for [attemptId] on [networkGeneration]. */
    fun both(attemptId: String?, networkGeneration: Int, path: ProbePath): TrafficEvidence {
        val down = download()
        val up = upload()
        return TrafficEvidence(attemptId, networkGeneration, path, down, up, clock(), lastUploadProbe)
    }

    /**
     * Smart Connect's bulk gate ([com.example.vpn.smart.BulkGate]): one download from [t] within [stepTimeoutMs],
     * noting when the last body byte arrived, so a read that stopped at ~16 KB and went quiet can be told from a
     * slow one that was still moving at the deadline.
     */
    fun gateDownload(t: Target = GATE_DOWNLOAD): com.example.vpn.smart.BulkGate.Read {
        val started = clock()
        var total = 0
        var lastByteAt = started
        return try {
            val r = exchange(t, "GET", null, keepBody = false, onBody = { n -> total += n; lastByteAt = clock() })
            if (r.status !in 200..299) com.example.vpn.smart.BulkGate.Read.NotTested("$t answered HTTP ${r.status}")
            else com.example.vpn.smart.BulkGate.Read.Done(r.bodyBytes, clock() - started)
        } catch (e: TransferException) {
            if (e.cause is Socks5.Socks5Exception) return com.example.vpn.smart.BulkGate.Read.NotTested("$t: ${e.cause?.message}")
            // Nothing came at all: the reference (or its name) was not reached; the gate says nothing then.
            if (total == 0 && !e.timedOut) return com.example.vpn.smart.BulkGate.Read.NotTested("$t: ${e.cause?.javaClass?.simpleName ?: "error"}")
            val end = clock()
            com.example.vpn.smart.BulkGate.Read.Cut(total, end - lastByteAt, e.timedOut, end - started)
        }
    }

    /**
     * Issue #463: the bulk gate over several references ([GATE_DOWNLOADS], Cloudflare left out behind a Worker exit):
     * the next is tried while one could not be measured ([com.example.vpn.smart.BulkGate.measured]); returns every read
     * in order, the last one decisive ([com.example.vpn.smart.BulkGate.decisive]).
     */
    fun gateDownloads(targets: List<Target> = GATE_DOWNLOADS, cloudflareWorkerExit: Boolean = false): List<com.example.vpn.smart.BulkGate.Read> {
        val reads = mutableListOf<com.example.vpn.smart.BulkGate.Read>()
        for (t in targets.filterNot { cloudflareWorkerExit && it.cloudflare }) {
            val read = gateDownload(t)
            reads += read
            if (com.example.vpn.smart.BulkGate.measured(read)) break
        }
        return reads
    }

    internal fun downloadFrom(t: Target): LegResult {
        val started = clock()
        return try {
            val r = exchange(t, "GET", null, keepBody = false)
            when {
                r.status !in 200..299 -> LegResult.NotTested("$t answered HTTP ${r.status}")
                r.bodyBytes == t.expectBytes -> LegResult.Passed(r.bodyBytes, clock() - started)
                else -> LegResult.Failed(FailureStage.HTTP_REQUEST_FAILED, r.bodyBytes, stalled = false,
                    reason = "$t sent ${r.bodyBytes} of ${t.expectBytes} bytes")
            }
        } catch (e: TransferException) {
            failed(e, t)
        }
    }

    /**
     * Post-connect speed pick ([com.example.vpn.smart.PostConnectSpeedPick]): one timed download of [t], which may be
     * larger than the ordinary checks (up to [SPEED_PICK_MAX_BODY], never kept in memory). Passed, with its rate, only
     * when every byte arrived within [stepTimeoutMs].
     */
    fun timedDownload(t: Target): LegResult {
        require(t.expectBytes in 1..SPEED_PICK_MAX_BODY)
        val started = clock()
        return try {
            val r = exchange(t, "GET", null, keepBody = false, bodyLimit = SPEED_PICK_MAX_BODY)
            when {
                r.status !in 200..299 -> LegResult.NotTested("$t answered HTTP ${r.status}")
                r.bodyBytes == t.expectBytes -> LegResult.Passed(r.bodyBytes, clock() - started)
                else -> LegResult.Failed(FailureStage.HTTP_REQUEST_FAILED, r.bodyBytes, stalled = false,
                    reason = "$t sent ${r.bodyBytes} of ${t.expectBytes} bytes")
            }
        } catch (e: TransferException) {
            failed(e, t)
        }
    }

    /** One upload of [size] bytes to [t]: the grade, plus a reason when it was not confirmed. */
    internal fun uploadGrade(t: Target, size: Int): Pair<UploadProbe.Grade, String?> {
        val marker = token(32)
        val payload = (token((size - marker.length).coerceAtLeast(0)) + marker).toByteArray(Charsets.US_ASCII)
        val started = clock()
        val timeline = mutableListOf<UploadProbe.Sample>()
        var nextMark = TIMELINE_STEP
        val progress: (Int) -> Unit = { written ->
            if (written >= nextMark || written == payload.size) {
                timeline += UploadProbe.Sample(clock() - started, written)
                while (nextMark <= written) nextMark += TIMELINE_STEP
            }
        }
        fun grade(outcome: UploadProbe.Outcome, sent: Int) =
            UploadProbe.Grade(size, outcome, sent, clock() - started, timeline.toList())
        val path = if (t.echoes) t.path else t.path + (if ('?' in t.path) "&" else "?") + "bytes=$size"
        val target = t.copy(path = path)
        return try {
            val r = exchange(target, "POST", payload, keepBody = t.echoes, progress = progress)
            when {
                r.status !in 200..299 -> grade(UploadProbe.Outcome.NOT_TESTED, payload.size) to "$t answered HTTP ${r.status}"
                // A reference that does not echo answers only after it read the whole Content-Length.
                !t.echoes -> grade(UploadProbe.Outcome.OK, payload.size) to null
                // The marker sits at the very end of the payload: echoed back, every byte before it arrived.
                r.body?.toString(Charsets.US_ASCII.name())?.contains(marker) == true ->
                    grade(UploadProbe.Outcome.OK, payload.size) to null
                else -> grade(UploadProbe.Outcome.NOT_TESTED, payload.size) to "$t did not echo the upload"
            }
        } catch (e: TransferException) {
            if (e.cause is Socks5.Socks5Exception) return grade(UploadProbe.Outcome.NOT_TESTED, 0) to "$t: ${e.cause?.message}"
            // Android would not bind this app's socket to the VPN network: nothing about the route was measured.
            if (e.cause is VpnBindRefusedException) return grade(UploadProbe.Outcome.NOT_TESTED, 0) to "$t: ${e.cause?.message}"
            val stage = if (e.timedOut) FailureStage.TIMEOUT else FailureStage.of(e.cause ?: e)
            // Part of the body went and then nothing more before the deadline: where it stalled. Socket writes
            // count local buffering, so the count is "written locally", not remote receipt.
            val outcome = if (e.timedOut && e.moved > 0) UploadProbe.Outcome.STALLED else UploadProbe.Outcome.FAILED
            if (e.moved > 0 && timeline.lastOrNull()?.bytes != e.moved) timeline += UploadProbe.Sample(clock() - started, e.moved)
            UploadProbe.Grade(size, outcome, e.moved, clock() - started, timeline.toList(), stage) to
                "$t: ${e.cause?.javaClass?.simpleName ?: "error"}"
        }
    }

    private fun failed(e: TransferException, t: Target): LegResult {
        val stage = FailureStage.of(e.cause ?: e)
        // A reference the engine could not reach says nothing about this route's bulk transfers.
        (e.cause as? Socks5.Socks5Exception)?.let { return LegResult.NotTested("$t: ${it.message}") }
        // The app may not use the VPN network (excluded from its own VPN): not testable, never a failure.
        (e.cause as? VpnBindRefusedException)?.let { return LegResult.NotTested("$t: ${it.message}") }
        val stalled = e.moved > 0 && (stage == FailureStage.TIMEOUT || e.timedOut)
        return LegResult.Failed(if (e.timedOut) FailureStage.TIMEOUT else stage, e.moved, stalled,
            "$t: ${e.cause?.javaClass?.simpleName ?: "error"}")
    }

    /** Tries each reference in turn: the first pass wins; otherwise the most telling failure. */
    private fun firstPassing(targets: List<Target>, run: (Target) -> LegResult): LegResult {
        val results = mutableListOf<LegResult>()
        for (t in targets) {
            val r = run(t)
            if (r is LegResult.Passed) return r
            results += r
        }
        val failures = results.filterIsInstance<LegResult.Failed>()
        return failures.firstOrNull { it.stalled }
            ?: failures.firstOrNull { it.stage == FailureStage.CERTIFICATE_VALIDATION_FAILED }
            ?: failures.firstOrNull()
            ?: LegResult.NotTested(results.filterIsInstance<LegResult.NotTested>().joinToString("; ") { it.reason }.ifEmpty { "no reference" })
    }

    private fun token(n: Int): String {
        val sb = StringBuilder(n)
        repeat(n) { sb.append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        return sb.toString()
    }

    internal class Response(val status: Int, val bodyBytes: Int, val body: ByteArrayOutputStream?, val headers: Map<String, String> = emptyMap())

    /** A failed exchange; [moved] is how many body bytes went (upload) or came (download) before it. */
    internal class TransferException(cause: Throwable, val moved: Int, val timedOut: Boolean) : IOException(cause.message, cause)

    /**
     * One HTTP/1.1 request over a fresh connection, bounded by [stepTimeoutMs] in total: a socket write has
     * no timeout of its own, so a watchdog closes the socket at the deadline.
     */
    /**
     * A GET that reads at most [maxBytes] of the body and then closes the connection: for references whose body is
     * large or endless (a video CDN), where only "the server answered 2xx and data started to flow" matters. A
     * `Range` request asks for no more than that. Returns the status and the body bytes read (0..[maxBytes]); a
     * 2xx answer that ends before [maxBytes] is not an error. Throws on any network failure or the deadline.
     */
    internal fun cappedGet(t: Target, maxBytes: Int): Response {
        require(maxBytes in 1..MAX_BODY)
        return exchange(t, "GET", null, keepBody = false,
            extraHeaders = mapOf("Range" to "bytes=0-${maxBytes - 1}"), maxBodyBytes = maxBytes)
    }

    internal fun exchange(t: Target, method: String, payload: ByteArray?, keepBody: Boolean, extraHeaders: Map<String, String> = emptyMap(),
                          progress: ((Int) -> Unit)? = null, onBody: ((Int) -> Unit)? = null, maxBodyBytes: Int? = null,
                          bodyLimit: Int = MAX_BODY): Response {
        require(method in setOf("GET", "HEAD", "POST", "PATCH", "PUT", "DELETE"))
        require(extraHeaders.all { (key, value) -> key.matches(Regex("[A-Za-z0-9-]+")) &&
            value.length <= 8192 && value.none { it == '\r' || it == '\n' } &&
            key.lowercase() !in setOf("host", "content-length", "transfer-encoding", "connection") })
        var moved = 0
        val socket = AtomicReference<Socket?>(null)
        val expired = AtomicBoolean(false)
        val watchdog = WATCHDOG.schedule({ expired.set(true); runCatching { socket.get()?.close() } }, stepTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        try {
            val raw = dialer.open(t.host, t.port, stepTimeoutMs)
            socket.set(raw)
            if (expired.get()) raw.close()
            raw.soTimeout = stepTimeoutMs
            val s = if (tls) secure(raw, t.host, t.port) else raw
            socket.set(s)
            val out = s.getOutputStream()
            val head = buildString {
                append("$method ${t.path} HTTP/1.1\r\n")
                append("Host: ${t.host}\r\n")
                if (extraHeaders.keys.none { it.equals("User-Agent", true) }) append("User-Agent: Mozilla/5.0\r\n")
                if (extraHeaders.keys.none { it.equals("Accept", true) }) append("Accept: */*\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Connection: close\r\n")
                if (payload != null) {
                    if (extraHeaders.keys.none { it.equals("Content-Type", true) }) append("Content-Type: text/plain\r\n")
                    append("Content-Length: ${payload.size}\r\n")
                }
                extraHeaders.forEach { (key, value) -> append("$key: $value\r\n") }
                append("\r\n")
            }
            out.write(head.toByteArray(Charsets.US_ASCII))
            if (payload != null) {
                var off = 0
                while (off < payload.size) {
                    val n = minOf(CHUNK, payload.size - off)
                    out.write(payload, off, n)
                    off += n
                    moved = off
                    progress?.invoke(off)
                }
            }
            out.flush()
            val input = s.getInputStream()
            val headers = readHead(input)
            val status = headers.first
            val body = if (keepBody) ByteArrayOutputStream() else null
            if (payload == null) moved = 0
            val counter: (Int) -> Unit = { n -> if (payload == null) moved += n; onBody?.invoke(n) }
            val length = headers.second["content-length"]?.trim()?.toIntOrNull()
            val chunked = headers.second["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val total = when {
                method == "HEAD" || status == 204 || status == 304 -> 0
                // Capped read: the first bytes of the body (raw, chunk framing included) and no more.
                maxBodyBytes != null -> readFixed(input, if (!chunked && length != null) minOf(length, maxBodyBytes) else maxBodyBytes,
                    body, counter, untilEof = true)
                chunked -> readChunked(input, body, counter, bodyLimit)
                length != null -> readFixed(input, length, body, counter, limit = bodyLimit)
                else -> readFixed(input, bodyLimit, body, counter, untilEof = true, limit = bodyLimit)
            }
            return Response(status, total, body, headers.second)
        } catch (e: Exception) {
            val timedOut = expired.get() || e is SocketTimeoutException
            throw TransferException(if (expired.get() && e !is SocketTimeoutException) SocketTimeoutException("deadline") else e, moved, timedOut)
        } finally {
            watchdog.cancel(false)
            runCatching { socket.get()?.close() }
        }
    }

    private fun secure(raw: Socket, host: String, port: Int): Socket {
        val s = sslFactory().createSocket(raw, host, port, true) as SSLSocket
        s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        s.startHandshake()
        // Checked again explicitly: a reference that is not who it says is a failure, never a pass.
        if (!hostnameVerifier.verify(host, s.session)) {
            throw SSLPeerUnverifiedException("Certificate does not match $host").apply {
                initCause(java.security.cert.CertificateException("name mismatch"))
            }
        }
        onTlsVerified()
        return s
    }

    companion object {
        const val DOWNLOAD_BYTES = 65_536
        /** The largest upload grade; the whole graded check moved this many bytes when it fully passed. */
        const val UPLOAD_BYTES = 262_144
        /** Graded upload sizes: small enough to pass a throttled leg, large enough to show where it stalls. */
        val UPLOAD_GRADES = listOf(16_384, 65_536, UPLOAD_BYTES)
        /** Confirmed bytes from which the upload leg counts as passed (more than the old single 24 KB upload). */
        const val UPLOAD_PASS_BYTES = 65_536
        /** Bytes between two upload timeline samples. */
        const val TIMELINE_STEP = 16_384
        const val STEP_TIMEOUT_MS = 10_000
        private const val MAX_STEP_TIMEOUT_MS = 30_000

        /**
         * The time one transfer gets on a route whose verified small request took [requestMs]. A transfer is
         * that request plus its payload (and, for the upload, the echo coming back), so a route that needs
         * several seconds for one small request gets proportionally longer instead of a fixed 10 s.
         * Never shorter than 10 s nor longer than 30 s.
         */
        fun stepTimeoutFor(requestMs: Long?): Int =
            ((requestMs ?: 0L) * 6).coerceIn(
                // A route whose verified small request already took over a second and a half is slow: give
                // each 64 KB / 24 KB transfer at least 20 s instead of timing out every reference at ~11 s.
                if ((requestMs ?: 0L) >= SLOW_REQUEST_MS) SLOW_STEP_FLOOR_MS.toLong() else STEP_TIMEOUT_MS.toLong(),
                MAX_STEP_TIMEOUT_MS.toLong()).toInt()
        const val SLOW_REQUEST_MS = 1_500L
        const val SLOW_STEP_FLOOR_MS = 20_000
        private const val CHUNK = 4096
        private const val MAX_HEAD = 16 * 1024
        // A 256 KB upload grade is echoed back inside JSON, so the body cap sits above it.
        private const val MAX_BODY = 640 * 1024
        /** The speed pick's download cap ([timedDownload]); its body is counted, never kept. */
        const val SPEED_PICK_MAX_BODY = 4 * 1024 * 1024
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        val SMALL = Target("www.gstatic.com", 443, "/generate_204")
        val SMALL_FALLBACKS = listOf(Target("www.apple.com", 443, "/library/test/success.html"))
        // httpbingo.org (Fly.io, not Cloudflare) is the second reference for both legs: speed.cloudflare.com is
        // unreachable through a Cloudflare CDN/Worker exit, and httpbin.org alone often times out on slow paths.
        // The upload leads with speed.cloudflare.com/__up (no echo, so the graded sizes cost no download), which
        // is skipped when the exit is a Cloudflare Worker; httpbingo.org then httpbin.org echo the body.
        val DOWNLOADS = listOf(
            Target("httpbin.org", 443, "/bytes/$DOWNLOAD_BYTES", DOWNLOAD_BYTES),
            Target("httpbingo.org", 443, "/bytes/$DOWNLOAD_BYTES", DOWNLOAD_BYTES),
            Target("speed.cloudflare.com", 443, "/__down?bytes=$DOWNLOAD_BYTES", DOWNLOAD_BYTES, cloudflare = true)
        )
        /**
         * Post-connect speed pick ([com.example.vpn.smart.PostConnectSpeedPick]): ~2 MB, with 1 MiB references on other
         * providers when Cloudflare is not reachable; the first that works through the server in use times every route.
         */
        val SPEED_PICK_DOWNLOADS = listOf(
            Target("speed.cloudflare.com", 443, "/__down?bytes=${com.example.vpn.smart.PostConnectSpeedPick.DOWNLOAD_BYTES}",
                com.example.vpn.smart.PostConnectSpeedPick.DOWNLOAD_BYTES, cloudflare = true),
            Target("cachefly.cachefly.net", 443, "/1mb.test", 1024 * 1024),
            Target("proof.ovh.net", 443, "/files/1Mb.dat", 1024 * 1024)
        )
        /** The bulk gate's download (Fly.io, not Cloudflare, so it works through a Worker exit and on cf=0). */
        val GATE_DOWNLOAD = Target("httpbingo.org", 443, "/bytes/${com.example.vpn.smart.BulkGate.DOWNLOAD_BYTES}",
            com.example.vpn.smart.BulkGate.DOWNLOAD_BYTES)
        /** The gate's references in order (issue #463): Fly.io first, then httpbin.org, Cloudflare last. */
        val GATE_DOWNLOADS = listOf(
            GATE_DOWNLOAD,
            Target("httpbin.org", 443, "/bytes/${com.example.vpn.smart.BulkGate.DOWNLOAD_BYTES}", com.example.vpn.smart.BulkGate.DOWNLOAD_BYTES),
            Target("speed.cloudflare.com", 443, "/__down?bytes=${com.example.vpn.smart.BulkGate.DOWNLOAD_BYTES}",
                com.example.vpn.smart.BulkGate.DOWNLOAD_BYTES, cloudflare = true)
        )
        val UPLOADS = listOf(
            Target("speed.cloudflare.com", 443, "/__up", echoes = false, cloudflare = true),
            Target("httpbingo.org", 443, "/post"),
            Target("httpbin.org", 443, "/post")
        )

        private val WATCHDOG: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "traffic-check-deadline").apply { isDaemon = true } }
        }

        /** Status line and lower-cased headers. */
        internal fun readHead(input: InputStream): Pair<Int, Map<String, String>> {
            val buf = ByteArrayOutputStream()
            var last4 = 0
            while (true) {
                val b = input.read()
                if (b < 0) throw IOException("Connection closed before the response headers")
                buf.write(b)
                last4 = (last4 shl 8) or b
                if (last4 == 0x0D0A0D0A) break
                if (buf.size() > MAX_HEAD) throw IOException("Response headers too long")
            }
            val lines = buf.toString(Charsets.ISO_8859_1.name()).split("\r\n")
            val status = lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Bad status line")
            val headers = lines.drop(1).mapNotNull { line ->
                val i = line.indexOf(':')
                if (i <= 0) null else line.substring(0, i).trim().lowercase() to line.substring(i + 1).trim()
            }.toMap()
            return status to headers
        }

        private fun readFixed(input: InputStream, length: Int, body: ByteArrayOutputStream?, counter: (Int) -> Unit, untilEof: Boolean = false,
                              limit: Int = MAX_BODY): Int {
            val cap = length.coerceAtMost(limit)
            val buf = ByteArray(8192)
            var total = 0
            while (total < cap) {
                val n = input.read(buf, 0, minOf(buf.size, cap - total))
                if (n < 0) {
                    if (untilEof) break
                    throw IOException("Connection closed after $total of $length bytes")
                }
                body?.write(buf, 0, n)
                total += n
                counter(n)
            }
            return total
        }

        private fun readChunked(input: InputStream, body: ByteArrayOutputStream?, counter: (Int) -> Unit, limit: Int = MAX_BODY): Int {
            var total = 0
            while (true) {
                val sizeLine = readLine(input)
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("Bad chunk size")
                if (size == 0) { readLine(input); return total }
                if (total + size > limit) throw IOException("Response too long")
                total += readFixed(input, size, body, counter, limit = limit)
                readLine(input)
            }
        }

        private fun readLine(input: InputStream): String {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) throw IOException("Connection closed in a chunk")
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
                if (sb.length > 1024) throw IOException("Chunk line too long")
            }
        }
    }
}
