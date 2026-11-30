package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.desktop.AppPaths
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Base64

/**
 * How the UI hands the helper its control directory on the command line. The Windows jpackage launcher passes its
 * arguments to the JVM in the system's ANSI code page, so a path with characters outside it (for example a Persian
 * Windows user name in C:\Users\…\AppData\Local) reached the helper as "?" and the helper could not find its token:
 * it threw, and the launcher showed "Failed to launch JVM". The path now travels as base64url of its UTF-8 bytes,
 * which is plain ASCII under every code page.
 */
object HelperArgs {
    const val HELPER = "--helper"
    const val CONTROL_DIR_B64 = "--control-dir-b64"
    /** Older form (V1.0.1 logon tasks): still read, never written. */
    const val CONTROL_DIR = "--control-dir"
    const val EXIT_WHEN_IDLE = "--exit-when-idle"

    fun encode(path: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8))
    fun decode(b64: String): String = String(Base64.getUrlDecoder().decode(b64.trim()), Charsets.UTF_8)

    fun build(controlDir: File, exitWhenIdle: Boolean): List<String> =
        listOfNotNull(HELPER, CONTROL_DIR_B64, encode(controlDir.absolutePath), if (exitWhenIdle) EXIT_WHEN_IDLE else null)

    private fun value(args: Array<String>, name: String): String? = args.indexOf(name).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }

    /** The control directory the UI named, or null when the arguments name none. */
    fun controlDir(args: Array<String>): File? =
        value(args, CONTROL_DIR_B64)?.let { runCatching { File(decode(it)) }.getOrNull() } ?: value(args, CONTROL_DIR)?.let(::File)
}

/**
 * The helper's own log file and its last fatal error. The log is in the machine-wide data folder
 * (%ProgramData%\MAXIMUS VPN\logs\helper.log), readable by the user; the error note is also written next to the
 * control token so the UI can show it.
 */
object HelperLog {
    const val ERROR_FILE = "helper.error"
    private const val MAX_BYTES = 1_000_000L

    val file: File get() = File(AppPaths.helperDataDir(), "logs/helper.log")

    fun append(line: String, to: File = file) {
        runCatching {
            to.parentFile?.mkdirs()
            if (to.length() > MAX_BYTES) {
                val old = File(to.parentFile, to.name + ".1"); old.delete(); to.renameTo(old)
            }
            to.appendText(line + System.lineSeparator(), Charsets.UTF_8)
        }
    }

    fun stackTrace(t: Throwable): String = StringWriter().also { t.printStackTrace(PrintWriter(it)) }.toString()

    /** What the UI shows when the helper stopped at start-up: the reason and where its log is. */
    fun errorNote(t: Throwable, logPath: String): String =
        "${t.javaClass.simpleName}: ${t.message.orEmpty().take(300)}\nlog: $logPath"

    fun readError(controlDir: File): String? = File(controlDir, ERROR_FILE).takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.takeIf { it.isNotEmpty() }
    fun clearError(controlDir: File) { File(controlDir, ERROR_FILE).delete() }
}
