package com.drfxai.maximus.core.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * In-app update check against GitHub Releases: the newest non-draft release whose Windows files are newer than this
 * build. Installing in-app needs the release's signed manifest ([UpdateManifest]); SHA256SUMS-windows.txt alone is
 * not trusted for an install. Pure parts here; the desktop app does the HTTP.
 */
object UpdateCheck {
    const val API = "https://api.github.com/repos/drfxai/MAXIMUS-VPN/releases?per_page=10"
    const val SUMS = "SHA256SUMS-windows.txt"
    private val json = Json { ignoreUnknownKeys = true }

    data class Asset(val name: String, val size: Long, val url: String)
    data class Offer(
        val tag: String, val version: String, val installer: Asset, val sums: Asset, val notesUrl: String?,
        /** The signed update manifest and its signature ([UpdateManifest]); without both the update is not installed in-app. */
        val manifest: Asset? = null, val signature: Asset? = null,
        /** The release text (changelog), shown as plain text; never trusted for anything else. */
        val notes: String = "",
        /** The build number from the verified signed manifest ([withManifest]); null until then or when it has none. */
        val build: Int? = null,
    ) {
        val signed: Boolean get() = manifest != null && signature != null
        /** "V1.0.3", or "V1.0.3 (201)" when the signed manifest gave a build number. */
        val display: String get() = display(version, build)
        /** What "Later" stores: the version, plus the build when there is one, so a newer rebuild is not hidden. */
        val snoozeKey: String get() = if (build != null) "$version+$build" else version
    }

    /** "V1.0.3", or "V1.0.3 (201)" with a build number above 0. */
    fun display(version: String, build: Int?): String =
        "V" + version.trim().removePrefix("V").removePrefix("v") + (if (build != null && build > 0) " ($build)" else "")

    private val winName = Regex("^MAXIMUS-VPN-V(\\d+\\.\\d+\\.\\d+)-Windows-x64(-Setup\\.exe|\\.msi)$")

    /** -1 / 0 / 1 for dotted numeric versions ("1.0.10" > "1.0.9"); a leading V is ignored. */
    fun compare(a: String, b: String): Int {
        fun parts(v: String) = v.trim().removePrefix("V").removePrefix("v").split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    /**
     * The update to offer for [current] from the releases list JSON, preferring the installer kind the user has
     * ([preferSetup]: Setup.exe, else the MSI). Null when nothing newer exists.
     *
     * With [sameVersion] a release carrying the same version is a candidate too (the newest listed one when versions
     * tie): it is only a possible same-version rebuild, so the caller must offer it only after [withManifest] accepts
     * its verified signed manifest (a higher build number). A newer version always wins over the same version.
     */
    fun pick(releasesJson: String, current: String, preferSetup: Boolean, sameVersion: Boolean = false): Offer? {
        val arr = runCatching { json.parseToJsonElement(releasesJson) as JsonArray }.getOrNull() ?: return null
        val offers = arr.mapNotNull { el ->
            val r = el as? JsonObject ?: return@mapNotNull null
            if (r.bool("draft") || r.bool("prerelease")) return@mapNotNull null
            val assets = (r["assets"] as? JsonArray).orEmpty().mapNotNull { a ->
                val o = a as? JsonObject ?: return@mapNotNull null
                Asset(o.str("name") ?: return@mapNotNull null, (o["size"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null,
                    o.str("browser_download_url") ?: return@mapNotNull null)
            }
            val sums = assets.firstOrNull { it.name == SUMS } ?: return@mapNotNull null
            val wins = assets.mapNotNull { a -> winName.matchEntire(a.name)?.let { m -> Triple(a, m.groupValues[1], m.groupValues[2]) } }
            val chosen = wins.firstOrNull { (it.third == "-Setup.exe") == preferSetup } ?: wins.firstOrNull() ?: return@mapNotNull null
            Offer(r.str("tag_name") ?: "", chosen.second, chosen.first, sums, r.str("html_url"),
                assets.firstOrNull { it.name == UpdateManifest.FILE }, assets.firstOrNull { it.name == UpdateManifest.SIGNATURE_FILE },
                notes(r.str("body").orEmpty()))
        }
        return offers.filter { compare(it.version, current).let { c -> c > 0 || (sameVersion && c == 0) } }
            .maxWithOrNull { a, b -> compare(a.version, b.version) }
    }

    /**
     * [offer] completed with its verified signed manifest [m] (UpdateManifest.verify passed): its build number and
     * notes. Null when it must not be offered: a same-version offer is kept only when the manifest is for this
     * release and version, lists the installer, and has a higher build than [currentBuild] (UpdateManifest.isNewer).
     * A newer-version offer is kept as before (the install re-checks everything against the manifest).
     */
    fun withManifest(offer: Offer, m: UpdateManifest.Manifest, current: String, currentBuild: Int): Offer? {
        val enriched = offer.copy(notes = m.notes.ifBlank { offer.notes }, build = m.build)
        if (compare(offer.version, current) > 0) return enriched
        val ok = m.tag == offer.tag && compare(m.version, offer.version) == 0 && m.entry(offer.installer.name) != null &&
            UpdateManifest.isNewer(m, current, currentBuild)
        return if (ok) enriched else null
    }

    /** The release text as plain changelog lines: no HTML comments, at most [max] characters. */
    fun notes(body: String, max: Int = 4000): String =
        body.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "").replace("\r\n", "\n").trim().let { if (it.length > max) it.take(max).trimEnd() + "…" else it }

    /** "Later" on the launch pop-up hides that version for a day (the Android AppUpdateChecker.SNOOZE_MS). */
    const val SNOOZE_MS = 24L * 60 * 60 * 1000

    /**
     * Whether the launch pop-up offers [offerVersion] (an [Offer.snoozeKey]: "1.0.3" or "1.0.3+201"), given what
     * "Later" stored. A key with a build number matches only the same version and build, so a newer rebuild pops up.
     */
    fun shouldPopup(offerVersion: String, snoozedVersion: String, snoozedUntil: Long, now: Long): Boolean {
        if (snoozedVersion.isEmpty() || now >= snoozedUntil) return true
        val same = if ('+' in offerVersion || '+' in snoozedVersion) offerVersion.trim() == snoozedVersion.trim()
            else compare(offerVersion, snoozedVersion) == 0
        return !same
    }

    /** The SHA-256 for [fileName] from a SHA256SUMS file ("<64 hex>  <name>" lines), lower-case, or null. */
    fun sumFor(sums: String, fileName: String): String? = sums.lineSequence().map { it.trim().trimEnd('\r') }.mapNotNull { line ->
        val m = Regex("^([0-9a-fA-F]{64})\\s+\\*?(.+)$").matchEntire(line) ?: return@mapNotNull null
        if (m.groupValues[2].trim() == fileName) m.groupValues[1].lowercase() else null
    }.firstOrNull()

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    sealed class Verdict {
        data object Ok : Verdict()
        data class WrongSize(val expected: Long, val actual: Long) : Verdict()
        data class WrongHash(val expected: String, val actual: String) : Verdict()
        data object NoSum : Verdict()
    }

    /** Checks a downloaded [file] against the release's size and SHA256SUMS line. */
    fun verify(file: File, asset: Asset, sums: String): Verdict {
        if (file.length() != asset.size) return Verdict.WrongSize(asset.size, file.length())
        val expected = sumFor(sums, asset.name) ?: return Verdict.NoSum
        val actual = file.inputStream().use(::sha256)
        return if (actual == expected) Verdict.Ok else Verdict.WrongHash(expected, actual)
    }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.content == "true"
}
