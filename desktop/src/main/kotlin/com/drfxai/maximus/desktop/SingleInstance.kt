package com.drfxai.maximus.desktop

import com.example.vpn.engine.DeepLinkImport
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import java.security.SecureRandom
import java.util.Locale

/**
 * One app per Windows user. The first start holds a lock file and listens on a loopback port written to the user's
 * control directory with a random token; a second start (a `maximus:` link opened from the browser, or the shortcut)
 * hands its link to the first one and exits, and the first one shows its window and the confirm dialog.
 */
object SingleInstance {
    private const val MAX_LINE = DeepLinkImport.MAX_LINK + 64
    private var lock: FileLock? = null
    private var server: ServerSocket? = null

    /** The flag the `maximus:` protocol command puts before the link (`"<exe>" --open-url "%1"`). */
    const val OPEN_URL = "--open-url"

    /**
     * True when this start came from a link: the protocol command's [OPEN_URL] first, or any argument that is an import
     * link (an older `"<exe>" "%1"` registration). Such a start is only ever the app; helper and self-test flags in the
     * same command line are ignored, because a link that broke out of its quotes may have put them there.
     */
    fun launchedByLink(args: Array<String>): Boolean =
        args.firstOrNull() == OPEN_URL || args.any { a -> a.trim().removeSurrounding("\"").let { schemeOf(it) in DeepLinkImport.SCHEMES } }

    /**
     * The import link on the command line, if any. After [OPEN_URL] exactly one argument must follow, and it must be a
     * clean `maximus://` link; any extra argument means the link broke out of its quotes, and nothing is taken. Without
     * the flag (older registration, or a link given by hand) the first clean import link of a supported scheme is taken.
     */
    fun linkFromArgs(args: Array<String>): String? {
        if (args.firstOrNull() == OPEN_URL) {
            if (args.size != 2) return null
            return args[1].trim().takeIf { cleanLink(it) && schemeOf(it) == com.drfxai.maximus.desktop.win.UrlProtocol.SCHEME }
        }
        return args.asSequence().map { it.trim().removeSurrounding("\"") }.firstOrNull { a ->
            schemeOf(a) in DeepLinkImport.SCHEMES && cleanLink(a)
        }
    }

    private fun schemeOf(a: String): String = a.substringBefore("://", "").lowercase(Locale.ROOT)

    /** A link as one URL: within the size cap, with no quotes, spaces or control characters (browsers encode them). */
    private fun cleanLink(a: String): Boolean = a.length <= DeepLinkImport.MAX_LINK &&
        a.substringAfter("://", "").isNotEmpty() && a.none { it == '"' || it.isWhitespace() || it.isISOControl() }

    /** One line of at most [max] bytes from [input], without its line end; null at end of stream or when longer. */
    internal fun readBoundedLine(input: java.io.InputStream, max: Int): String? {
        val buf = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            if (buf.size() >= max) return null
            buf.write(b)
        }
        return buf.toString(Charsets.UTF_8.name()).removeSuffix("\r")
    }

    /** The two lines a second start sends: the token, then the link (empty: only show the window). */
    fun message(token: String, link: String?): String = token + "\n" + link.orEmpty().replace("\r", "").replace("\n", "") + "\n"

    /** The link in [lines] when the token matches; "" for show-only; null when the token is wrong. */
    fun read(lines: List<String>, token: String): String? {
        if (lines.isEmpty() || lines[0] != token) return null
        return lines.getOrNull(1).orEmpty().trim().take(DeepLinkImport.MAX_LINK)
    }

    /**
     * True when this process is the app (it now owns the lock and calls [onMessage] with each later start's link, or
     * null to just show the window); false when another one was running and took [link].
     */
    fun claim(link: String?, dir: File = AppPaths.controlDir, onMessage: (String?) -> Unit): Boolean {
        val lockFile = File(dir, "instance.lock")
        val portFile = File(dir, "instance.port")
        val channel = runCatching { RandomAccessFile(lockFile, "rw").channel }.getOrNull() ?: return true
        var held = runCatching { channel.tryLock() }.getOrNull()
        // Another start owns it: hand the link over. It may still be starting (no port yet) or closing (an update
        // restarting the app); in the second case the lock frees and this start becomes the app instead.
        var tries = 0
        while (held == null) {
            if (handOff(portFile, link)) return false
            if (++tries >= 40) return false
            Thread.sleep(250)
            held = runCatching { channel.tryLock() }.getOrNull()
        }
        lock = held
        runCatching {
            val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val s = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8) }
            server = s
            portFile.writeText("${s.localPort}\n$token\n")
            Thread({
                while (!s.isClosed) {
                    val c = runCatching { s.accept() }.getOrNull() ?: continue
                    runCatching {
                        c.use { sock ->
                            sock.soTimeout = 3000
                            // Bounded reads: a local process cannot make this hold an unbounded line before the token check.
                            val input = java.io.BufferedInputStream(sock.getInputStream())
                            val first = readBoundedLine(input, MAX_LINE)
                            val lines = if (first == null) emptyList() else listOfNotNull(first, readBoundedLine(input, MAX_LINE))
                            val got = read(lines, token)
                            sock.getOutputStream().write((if (got != null) "ok\n" else "no\n").toByteArray())
                            if (got != null) onMessage(got.ifEmpty { null })
                        }
                    }
                }
            }, "maximus-single-instance").apply { isDaemon = true }.start()
        }
        return true
    }

    private fun handOff(portFile: File, link: String?): Boolean = runCatching {
        val (port, token) = portFile.readLines().let { it[0].trim().toInt() to it[1].trim() }
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1500)
            s.soTimeout = 3000
            s.getOutputStream().write(message(token, link).toByteArray())
            s.getOutputStream().flush()
            s.getInputStream().bufferedReader().readLine() == "ok"
        }
    }.getOrDefault(false)
}
