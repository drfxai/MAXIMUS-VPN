package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.log.LogExport
import com.drfxai.maximus.core.log.LogPrivacy
import com.drfxai.maximus.core.store.NodeBook
import com.drfxai.maximus.desktop.helper.HelperLog
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * The log files on disk and the redacted export the user can save or send: helper.log (+ helper.log.1) under
 * %ProgramData%\MAXIMUS VPN\logs, and proxy-mode.log and app.log under %LOCALAPPDATA%\MAXIMUS VPN\logs.
 * Every line goes through [LogPrivacy] at the export level: no user or PC name, path, IP or MAC address, config server,
 * key, password or UUID leaves the PC.
 */
object LogFiles {
    /** This user and PC, read once. */
    val identity: LogPrivacy.Identity by lazy { LogPrivacy.Identity.current() }

    /** [identity] plus the user's own config servers and subscription hosts, which must never appear in a shared file. */
    fun identity(book: NodeBook): LogPrivacy.Identity = identity.copy(secrets = (book.nodes.map { it.server } +
        book.subscriptions.mapNotNull { runCatching { java.net.URI(it.url).host }.getOrNull() }).filter { it.isNotBlank() }.distinct())

    fun header(now: LocalDateTime = LocalDateTime.now()): List<String> = LogExport.header(BuildInfo.VERSION,
        "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, Java ${System.getProperty("java.version")}",
        now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))

    /** The files the export reads, by part name; a missing file is left out. */
    fun sources(): List<Pair<String, File>> {
        val helperLog = HelperLog.file
        return listOf(
            "Helper (previous)" to File(helperLog.parentFile, helperLog.name + ".1"),
            "Helper" to helperLog,
            "System Proxy mode" to File(AppPaths.userDir, "logs/proxy-mode.log"),
            "App" to File(AppPaths.userDir, "logs/app.log"),
        )
    }

    private fun readTail(f: File, max: Int = 5000): List<String> =
        runCatching { if (f.isFile) f.readLines(Charsets.UTF_8).takeLast(max) else emptyList() }.getOrDefault(emptyList())

    /** The parts of the export: summary, the live lines on screen, then each log file. Redaction happens in [LogExport]. */
    fun parts(summary: List<String>, live: List<String>, files: List<Pair<String, File>> = sources()): List<LogExport.Part> = buildList {
        add(LogExport.Part("Summary", summary))
        if (live.isNotEmpty()) add(LogExport.Part("Live log", live))
        files.forEach { (name, f) -> readTail(f).takeIf { it.isNotEmpty() }?.let { add(LogExport.Part(name, it)) } }
    }

    /** Writes the redacted export to [target]: a zip, or one text file when the name ends in .txt. */
    fun export(target: File, summary: List<String>, live: List<String>, book: NodeBook, files: List<Pair<String, File>> = sources()) {
        val id = identity(book)
        val parts = parts(summary, live, files)
        target.absoluteFile.parentFile?.mkdirs()
        if (target.name.endsWith(".txt", ignoreCase = true)) target.writeText(LogExport.text(header(), parts, id), Charsets.UTF_8)
        else target.writeBytes(LogExport.zip(header(), parts, id))
    }

    /** Documents\MAXIMUS VPN (the user's own folder, so the file can be attached anywhere). */
    fun shareDir(): File {
        val home = System.getenv("USERPROFILE")?.takeIf { AppPaths.isWindows } ?: System.getProperty("user.home")
        return File(File(home, "Documents"), "MAXIMUS VPN").apply { mkdirs() }
    }

    /** Puts [f] on the clipboard as a file (paste into Telegram, mail, chat) and shows it in Explorer. */
    fun reveal(f: File) {
        runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(FileSelection(listOf(f)), null) }
        if (AppPaths.isWindows) runCatching { ProcessBuilder("explorer", "/select,", f.absolutePath).start() }
    }

    private class FileSelection(private val files: List<File>) : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.javaFileListFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.javaFileListFlavor
        override fun getTransferData(flavor: DataFlavor): Any = if (isDataFlavorSupported(flavor)) files else throw UnsupportedFlavorException(flavor)
    }

    val DNS_NAMES = listOf("www.youtube.com", "www.google.com", "telegram.org")

    /** DNS path check: each name must resolve to public IPv4 only (no AAAA, no filtered/private answer). */
    fun dnsPath(names: List<String> = DNS_NAMES, resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }): String {
        val started = System.nanoTime()
        val results = names.map { n -> n to runCatching { resolve(n) } }
        val ms = (System.nanoTime() - started) / 1_000_000
        return dnsSummary(results.map { (n, r) -> n to r.getOrNull() }, ms)
    }

    /** "DNS OK • 3/3 names public IPv4 • no IPv6 • 42 ms", or what went wrong (names only, never addresses). */
    fun dnsSummary(results: List<Pair<String, List<InetAddress>?>>, ms: Long): String {
        val failed = results.filter { it.second.isNullOrEmpty() }.map { it.first }
        val v6 = results.filter { r -> r.second.orEmpty().any { it is Inet6Address } }.map { it.first }
        val filtered = results.filter { r -> r.second.orEmpty().any { it is Inet4Address && !isPublic(it) } }.map { it.first }
        val ok = results.size - failed.size - filtered.size
        val problems = buildList {
            if (failed.isNotEmpty()) add("no answer: ${failed.joinToString()}")
            if (filtered.isNotEmpty()) add("private/filtered answer: ${filtered.joinToString()}")
            if (v6.isNotEmpty()) add("IPv6 answer: ${v6.joinToString()}")
        }
        return if (problems.isEmpty()) "DNS OK • $ok/${results.size} names public IPv4 • no IPv6 • $ms ms"
        else "DNS problem • " + problems.joinToString(" • ") + " • $ms ms"
    }

    fun isPublic(a: Inet4Address): Boolean {
        val b = a.address.map { it.toInt() and 0xff }
        return !(a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress ||
            (b[0] == 100 && b[1] in 64..127) || (b[0] == 198 && b[1] in 18..19) || b[0] == 0 || b[0] >= 240)
    }
}
