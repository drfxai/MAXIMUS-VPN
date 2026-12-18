package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.core.engine.EngineManifest
import com.drfxai.maximus.core.engine.WindowsEngines
import com.drfxai.maximus.core.ipc.EngineState
import com.drfxai.maximus.core.ipc.UpdateInstallRequest
import com.drfxai.maximus.core.update.UpdateManifest
import com.drfxai.maximus.desktop.AppPaths
import com.drfxai.maximus.desktop.BuildInfo
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Folders only administrators can change, for everything the elevated helper runs or reads after it started:
 * %ProgramData%\MAXIMUS VPN with a protected ACL (SYSTEM and Administrators full control, Users read and execute).
 * ProgramData lets any user create a folder there first, so a folder (or anything inside) that is not owned by
 * Administrators or SYSTEM is moved aside or deleted before the ACL is set; children then inherit only that ACL.
 * Before this, the helper kept its run files and engine data in the user's %LOCALAPPDATA%, which any program running
 * as the user could change between two elevated engine starts (audit finding: user-writable helper dirs).
 */
object SecureDirs {
    /** The machine-wide root (also the helper log's folder). */
    val root: File get() = AppPaths.helperDataDir()
    /** The helper's run files (configs it writes for the engines) and engine data. */
    val run: File get() = File(root, "run")
    /** Downloaded engines, unpacked and checked (one folder per engine id). */
    val programs: File get() = File(root, "programs")
    /** Downloads the helper copied here before checking them (updates and engine ZIPs). */
    val staging: File get() = File(root, "staging")
    /** The bundled engines of a portable (not installed) copy, copied here once per helper start. */
    val bundled: File get() = File(root, "bundled")

    private val systemRoot: String get() = System.getenv("SystemRoot") ?: "C:\\Windows"
    val powershellExe: String get() = "$systemRoot\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"
    val msiexecExe: String get() = "$systemRoot\\System32\\msiexec.exe"

    /**
     * The PowerShell that makes [dir] administrators-only (see the class comment). SIDs, not names, so it works on
     * every Windows language: S-1-5-18 SYSTEM, S-1-5-32-544 Administrators, S-1-5-32-545 Users. Pure.
     */
    fun hardenScript(dir: String): String = """
        |${'$'}ErrorActionPreference = 'Stop'
        |${'$'}p = ${psQuote(dir)}
        |# Administrators and SYSTEM; plus this token's own default owner only when that is not Administrators (UAC off,
        |# where elevated and normal programs share one token anyway), so the helper's own files never look foreign.
        |${'$'}ok = @('S-1-5-32-544', 'S-1-5-18', [System.Security.Principal.WindowsIdentity]::GetCurrent().Owner.Value) | Select-Object -Unique
        |function Owner(${'$'}x) { (Get-Acl -LiteralPath ${'$'}x).GetOwner([System.Security.Principal.SecurityIdentifier]).Value }
        |if ((Test-Path -LiteralPath ${'$'}p) -and (${'$'}ok -notcontains (Owner ${'$'}p))) {
        |  Rename-Item -LiteralPath ${'$'}p -NewName ((Split-Path ${'$'}p -Leaf) + '.untrusted-' + [DateTime]::UtcNow.ToString('yyyyMMddHHmmss'))
        |}
        |New-Item -ItemType Directory -Force -Path ${'$'}p | Out-Null
        |& "${'$'}env:SystemRoot\System32\icacls.exe" ${'$'}p /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-32-545:(OI)(CI)RX' /Q | Out-Null
        |if (${'$'}LASTEXITCODE) { throw "icacls failed on the folder (${'$'}LASTEXITCODE)" }
        |Get-ChildItem -LiteralPath ${'$'}p -Recurse -Force | Sort-Object { ${'$'}_.FullName.Length } -Descending | ForEach-Object {
        |  if (${'$'}ok -notcontains (Owner ${'$'}_.FullName)) { Remove-Item -LiteralPath ${'$'}_.FullName -Recurse -Force }
        |}
        |if (Get-ChildItem -LiteralPath ${'$'}p -Force) {
        |  & "${'$'}env:SystemRoot\System32\icacls.exe" (Join-Path ${'$'}p '*') /reset /T /C /Q | Out-Null
        |}
        |'hardened'
        |""".trimMargin()

    fun psQuote(s: String): String = "'" + s.replace("'", "''") + "'"

    @Volatile private var hardened = false

    /** Hardens [root] once per helper process (Windows only; elsewhere it only creates the folders). */
    @Synchronized fun ensure(log: ((String) -> Unit)? = null) {
        if (hardened) return
        if (AppPaths.isWindows) {
            val out = runPowershell(hardenScript(root.absolutePath), 60)
            log?.invoke("secure folder ready: ${out.trim().take(80)}")
        }
        listOf(run, programs, staging).forEach { it.mkdirs() }
        hardened = true
    }

    /** Runs a script with -EncodedCommand (no quoting through the command line); throws on a non-zero exit. */
    fun runPowershell(script: String, seconds: Long = 60): String {
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val p = ProcessBuilder(powershellExe, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded)
            .redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread({ runCatching { p.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { if (out.length < 8000) out.appendLine(it) } } }, "ps-out")
            .apply { isDaemon = true; start() }
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) { p.destroyForcibly(); throw IllegalStateException("powershell timed out") }
        reader.join(1000)
        if (p.exitValue() != 0) throw IllegalStateException("powershell exit ${p.exitValue()}: ${out.toString().take(300)}")
        return out.toString()
    }

    /** Copies [from] into [staging] under [name] (replacing an older copy) and returns the copy. */
    fun stage(from: File, name: String): File {
        require(name.matches(Regex("^[A-Za-z0-9._-]{1,120}$"))) { "bad file name" }
        staging.mkdirs()
        val to = File(staging, name)
        Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return to
    }

    /**
     * A portable copy runs from a folder its user can change. Its bundled engines are copied here (when they differ)
     * so that, once the helper runs, nothing it starts can be swapped by a non-elevated program. Returns the folder to
     * run engines from.
     */
    fun bundledCopy(source: File, log: (String) -> Unit): File {
        val dest = bundled.apply { mkdirs() }
        source.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(source).path
            val to = File(dest, rel)
            if (!to.isFile || to.length() != f.length() || sha(to) != sha(f)) {
                to.parentFile.mkdirs()
                Files.copy(f.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        log("portable copy: engines run from the administrators-only copy in $dest")
        return dest
    }

    private fun sha(f: File) = f.inputStream().use(EngineManifest::sha256)
}

/** The pinned manifest of the downloadable engines this build carries (generated at build time; empty in a dev build). */
object PinnedEngines {
    val manifest: EngineManifest.Manifest by lazy {
        val text = PinnedEngines::class.java.classLoader.getResourceAsStream(EngineManifest.RESOURCE)?.use { it.readBytes().toString(Charsets.UTF_8) }
        if (text.isNullOrBlank()) EngineManifest.EMPTY else runCatching { EngineManifest.parse(text) }.getOrDefault(EngineManifest.EMPTY)
    }
}

/**
 * The downloaded engines (the helper's side): installs a ZIP the UI downloaded after checking it against the pinned
 * manifest on the helper's own copy, unpacks only the pinned files into an administrators-only folder, and removes.
 * [root] is [SecureDirs.programs] in the helper; tests pass a temporary folder.
 */
class EngineStore(private val root: File, private val manifest: EngineManifest.Manifest = PinnedEngines.manifest,
                  private val stagingDir: File = File(root.parentFile, "staging")) {
    private val versionFile = ".maximus-engine-version"

    fun folder(id: String): File = File(root, id)

    /** The installed version of [id] when its folder holds the pinned files (sizes only: cheap; see [intact]). */
    fun installedVersion(id: String): String? {
        val e = manifest.engine(id) ?: return null
        val dir = folder(id)
        val v = File(dir, versionFile).takeIf { it.isFile }?.readText()?.trim() ?: return null
        if (v != e.version) return null
        return v.takeIf { e.files.all { f -> File(dir, f.path).let { it.isFile && it.length() == f.size } } }
    }

    /** Full check (SHA-256 of every file) right before an engine starts. */
    fun intact(id: String): Boolean {
        val e = manifest.engine(id) ?: return false
        return installedVersion(id) != null && EngineManifest.intact(folder(id), e)
    }

    /** The program of [id] (WindowsEngines main) when installed, else null. */
    fun program(id: String): File? {
        val main = WindowsEngines.byId(id)?.main ?: return null
        if (installedVersion(id) == null) return null
        return File(folder(id), main).takeIf { it.isFile }
    }

    fun states(): List<EngineState> = WindowsEngines.downloadable.map { w ->
        val e = manifest.engine(w.id)
        EngineState(w.id, e?.version, installedVersion(w.id), e?.size ?: 0, e?.asset)
    }

    /** Copies [zip] to the staging folder, checks it, unpacks into a new folder, then swaps it in. */
    @Synchronized fun install(id: String, zip: File) {
        val e = manifest.engine(id) ?: throw EngineManifest.Refused("$id is not in this build's engine manifest")
        if (!zip.isFile || zip.length() > EngineManifest.MAX_BYTES) throw EngineManifest.Refused("$id: the download is missing or too large")
        stagingDir.mkdirs(); root.mkdirs()
        val copy = File(stagingDir, e.asset)
        Files.copy(zip.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val fresh = File(root, ".$id.new")
        try {
            EngineManifest.checkZip(copy, e)
            fresh.deleteRecursively(); fresh.mkdirs()
            EngineManifest.unpack(copy, e, fresh)
            File(fresh, versionFile).writeText(e.version)
            val dir = folder(id)
            val old = File(root, ".$id.old")
            old.deleteRecursively()
            if (dir.exists() && !dir.renameTo(old)) throw EngineManifest.Refused("$id: the installed engine is in use; disconnect first")
            if (!fresh.renameTo(dir)) { old.renameTo(dir); throw EngineManifest.Refused("$id: could not move the engine into place") }
            old.deleteRecursively()
        } finally {
            fresh.deleteRecursively()
            copy.delete()
        }
    }

    @Synchronized fun remove(id: String) {
        if (WindowsEngines.byId(id)?.delivery != WindowsEngines.Delivery.DOWNLOADABLE) throw EngineManifest.Refused("$id cannot be removed")
        val dir = folder(id)
        if (dir.exists() && !dir.deleteRecursively()) throw EngineManifest.Refused("$id is in use; disconnect first")
    }
}

/**
 * Installs an update the UI downloaded: the helper copies the file into its own folder and checks that copy again
 * (signed manifest with the key built into this app, release, version, size, SHA-256, Authenticode), then starts the
 * installer detached (msiexec for the MSI, Setup.exe silently) after a short pause in which the helper and the app exit,
 * so the installer can replace their files. The same UpgradeCode / AppId upgrade the install in place.
 */
object UpdateInstaller {
    /** Authenticode signer thumbprints this build pins (none yet: the project has no code-signing certificate). */
    val PINNED_THUMBPRINTS: List<String> = emptyList()

    data class Checked(val file: File, val manifest: UpdateManifest.Manifest)

    /**
     * All the checks, on the helper's own copy; [authenticode] reports (status, thumbprint) for a file. [currentBuild]
     * is this build's BuildInfo.BUILD: the same version is installed only with a higher signed build number.
     */
    fun check(req: UpdateInstallRequest, staging: File, current: String, publicKey: String, currentBuild: Int = 0,
              authenticode: (File) -> Pair<String, String?>): Checked {
        val bytes = runCatching { Base64.getDecoder().decode(req.manifestBase64) }.getOrNull() ?: throw UpdateManifest.Refused("manifest not readable")
        val m = UpdateManifest.verify(bytes, req.signatureBase64, publicKey)
        val entry = UpdateManifest.entryFor(m, req.tag, current, req.name, currentBuild)
        if (entry.name.endsWith("-Portable.zip")) throw UpdateManifest.Refused("the portable ZIP is not installed by the updater")
        val src = File(req.path)
        if (!src.isFile) throw UpdateManifest.Refused("the downloaded file is missing")
        staging.mkdirs()
        val copy = File(staging, entry.name)
        Files.copy(src.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING)
        when (val v = UpdateManifest.checkFile(copy, entry)) {
            UpdateManifest.FileVerdict.Ok -> Unit
            else -> { copy.delete(); throw UpdateManifest.Refused("the installer does not match the signed manifest: $v") }
        }
        val (status, thumb) = authenticode(copy)
        if (!UpdateManifest.authenticodeAccepts(m.authenticode, PINNED_THUMBPRINTS, status, thumb)) {
            copy.delete(); throw UpdateManifest.Refused("Authenticode check failed: $status")
        }
        return Checked(copy, m)
    }

    /** Get-AuthenticodeSignature on [file]: (Status, signer thumbprint or null). */
    fun authenticodeOf(file: File): Pair<String, String?> {
        if (!AppPaths.isWindows) return "NotSigned" to null
        val out = SecureDirs.runPowershell("""
            |${'$'}s = Get-AuthenticodeSignature -LiteralPath ${SecureDirs.psQuote(file.absolutePath)}
            |"status=" + ${'$'}s.Status
            |if (${'$'}s.SignerCertificate) { "thumb=" + ${'$'}s.SignerCertificate.Thumbprint }
            |""".trimMargin(), 60)
        val status = Regex("(?m)^status=(\\w+)").find(out)?.groupValues?.get(1) ?: "Unknown"
        val thumb = Regex("(?m)^thumb=([0-9A-Fa-f]{40})").find(out)?.groupValues?.get(1)
        return status to thumb
    }

    /**
     * The script that waits for the helper and the app to exit, then runs the installer (MSI: msiexec /passive, which
     * replaces the installed product through its UpgradeCode; Setup.exe: silent, same AppId). Pure.
     */
    fun installerScript(file: File): String {
        val f = SecureDirs.psQuote(file.absolutePath)
        val run = if (file.name.endsWith(".msi", true))
            "Start-Process -FilePath ${SecureDirs.psQuote(SecureDirs.msiexecExe)} -ArgumentList @('/i', ('\"' + $f + '\"'), '/passive', '/norestart') -Wait"
        else "Start-Process -FilePath $f -ArgumentList @('/SILENT', '/SUPPRESSMSGBOXES', '/NORESTART', '/CLOSEAPPLICATIONS') -Wait"
        return "Start-Sleep -Seconds 5\n$run\n"
    }

    /** Starts [installerScript] in its own PowerShell, which outlives the helper. */
    fun launch(file: File) {
        val encoded = Base64.getEncoder().encodeToString(installerScript(file).toByteArray(Charsets.UTF_16LE))
        ProcessBuilder(SecureDirs.powershellExe, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-EncodedCommand", encoded)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    }

    fun publicKey(): String = BuildInfo.HUB_PUBLIC_KEY
}
