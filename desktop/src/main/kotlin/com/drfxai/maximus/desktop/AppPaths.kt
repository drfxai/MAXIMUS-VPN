package com.drfxai.maximus.desktop

import java.io.File

/** Where the desktop app keeps things. Windows paths; a dev fallback under the home directory elsewhere. */
object AppPaths {
    val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    /** Per-user data: nodes, settings, the helper control token. Only this user (and admins) can read it. */
    val userDir: File by lazy {
        val base = System.getenv("LOCALAPPDATA")?.takeIf { isWindows } ?: (System.getProperty("user.home") + "/.local/share")
        File(base, "MAXIMUS VPN").apply { mkdirs() }
    }

    /** The helper's control files (token, port) live in the user's directory, so only this user can drive it. */
    val controlDir: File get() = File(userDir, "control").apply { mkdirs() }

    /** Engine state for the elevated helper (Radiance and Psiphon data). */
    fun helperDataDir(): File {
        val base = System.getenv("ProgramData")?.takeIf { isWindows } ?: (System.getProperty("user.home") + "/.local/share")
        return File(base, "MAXIMUS VPN").apply { mkdirs() }
    }

    /** The bundled engines: the packaged app's resources dir, or desktop/resources/windows when run from Gradle. */
    val engineDir: File by lazy {
        System.getProperty("compose.application.resources.dir")?.let(::File)?.takeIf { it.isDirectory }
            ?: listOf(File("resources/windows"), File("desktop/resources/windows")).firstOrNull { it.isDirectory }
            ?: File("resources/windows")
    }

    fun engine(name: String): File = File(engineDir, name)

    /** The app's own launcher (jpackage sets this), used to start the helper elevated. */
    val launcher: String? get() = System.getProperty("jpackage.app-path")
}
