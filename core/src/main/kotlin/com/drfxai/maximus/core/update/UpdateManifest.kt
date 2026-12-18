package com.drfxai.maximus.core.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The signed Windows update manifest (windows-update.json + windows-update.json.sig on the release). The release
 * workflow (windows-desktop.yml, publish job) writes it with the name, size and SHA-256 of every Windows file and signs
 * it with ECDSA P-256 (the project's HUB_SIGNING_KEY, whose public half every official build carries). The signature
 * covers [SIGNED_PREFIX] + the manifest bytes, so no other document signed with that key (the free config list's
 * manifest) can pass as an update manifest, and this one cannot pass as a list.
 *
 * The app installs a download only when: the signature checks against the key built into the app, the manifest is
 * for a newer (version, build) than the running app ([isNewer]: a newer version, or the same version with a higher
 * build number) and for the release it was found on, and the file's size and SHA-256 equal the manifest's. A release without a signed manifest is never installed in-app (the user is sent to the release
 * page instead); SHA256SUMS-windows.txt alone is not trusted. Authenticode is checked as well (see [authenticodeAccepts]).
 */
object UpdateManifest {
    const val SCHEMA = "maximus-windows-update/1"
    const val FILE = "windows-update.json"
    const val SIGNATURE_FILE = "windows-update.json.sig"
    const val SIGNED_PREFIX = "MAXIMUS-WINDOWS-UPDATE-V1\n"
    private const val MAX_BYTES = 64 * 1024
    /** Upper bound for a build number (GitHub run numbers are far below it). */
    const val MAX_BUILD = 99_999_999

    private val json = Json { ignoreUnknownKeys = true }
    private val sha = Regex("^[0-9a-f]{64}$")
    private val version = Regex("^\\d+\\.\\d+\\.\\d+$")
    private val fileName = Regex("^MAXIMUS-VPN-V\\d+\\.\\d+\\.\\d+-Windows-x64(-Setup\\.exe|\\.msi|-Portable\\.zip)$")
    private val thumbprint = Regex("^[0-9A-F]{40}$")

    @Serializable
    data class Entry(val name: String, val size: Long, val sha256: String)

    /**
     * Authenticode policy of the release. [signed] false: the files carry no Authenticode signature (the project has
     * no code-signing certificate yet), and a file that does carry one must still be valid. [signed] true: every
     * installer must be Authenticode-valid and signed by a certificate whose SHA-1 thumbprint is in [thumbprints].
     */
    @Serializable
    data class Authenticode(val signed: Boolean = false, val thumbprints: List<String> = emptyList())

    @Serializable
    data class Manifest(
        val schema: String,
        val version: String,
        val tag: String,
        val files: List<Entry>,
        val authenticode: Authenticode = Authenticode(),
        /** Short release notes the workflow copied from the release text (display only). */
        val notes: String = "",
        /**
         * The Windows build number of these files (windows-desktop.yml's run number, the same one built into the app as
         * BuildInfo.BUILD). Signed with the rest, so a same-version rebuild can be offered without a version bump.
         * Absent in manifests written before it existed: then only a newer version is offered (the old rule).
         * Apps from before this field ignore it (unknown keys are skipped), so a newer version still reaches them.
         */
        val build: Int? = null,
    ) {
        fun entry(name: String): Entry? = files.firstOrNull { it.name == name }
    }

    class Refused(message: String) : IllegalArgumentException(message)

    /** The bytes the signature covers. */
    fun signedBytes(manifestJson: ByteArray): ByteArray = SIGNED_PREFIX.toByteArray(Charsets.US_ASCII) + manifestJson

    /**
     * Checks [signatureBase64] (DER ECDSA, base64) over [manifestJson] with [publicKeyBase64] (X.509 DER, base64) and
     * parses it. Throws [Refused] with the reason; never returns an unchecked manifest.
     */
    fun verify(manifestJson: ByteArray, signatureBase64: String, publicKeyBase64: String): Manifest {
        if (publicKeyBase64.isBlank()) throw Refused("This build has no update signing key")
        if (manifestJson.isEmpty() || manifestJson.size > MAX_BYTES) throw Refused("The update manifest is missing or too large")
        val sig = runCatching { Base64.getMimeDecoder().decode(signatureBase64.trim()) }.getOrNull()
        if (sig == null || sig.isEmpty()) throw Refused("The update manifest is not signed")
        val ok = runCatching {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64.trim())))
            Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(signedBytes(manifestJson)); verify(sig) }
        }.getOrDefault(false)
        if (!ok) throw Refused("The update manifest's signature does not match")
        val m = runCatching { json.decodeFromString(Manifest.serializer(), String(manifestJson, Charsets.UTF_8)) }.getOrNull()
            ?: throw Refused("The update manifest is unreadable")
        if (m.schema != SCHEMA) throw Refused("Unknown update manifest schema")
        if (!version.matches(m.version)) throw Refused("The update manifest's version is malformed")
        if (m.tag.isBlank() || m.tag.length > 40) throw Refused("The update manifest names no release")
        if (m.files.isEmpty()) throw Refused("The update manifest lists no files")
        if (m.build != null && m.build !in 1..MAX_BUILD) throw Refused("The update manifest's build number is malformed")
        m.files.forEach { e ->
            if (!fileName.matches(e.name) || !sha.matches(e.sha256) || e.size <= 0) throw Refused("The update manifest has a malformed entry")
            // Each file must be for the manifest's own version: an older installer cannot be passed off as this one.
            if (!e.name.startsWith("MAXIMUS-VPN-V${m.version}-")) throw Refused("The update manifest lists a file of another version")
        }
        if (m.authenticode.signed && (m.authenticode.thumbprints.isEmpty() || m.authenticode.thumbprints.any { !thumbprint.matches(it) })) {
            throw Refused("The update manifest's Authenticode policy is malformed")
        }
        return m
    }

    /**
     * Whether [m] is newer than the running app ([current] version, [currentBuild] its BuildInfo.BUILD): a newer
     * version, or the same version with a higher build number. An older version is never newer (no downgrade). The
     * same version needs a build number on both sides: a manifest without one, or an app built without one
     * ([currentBuild] 0, a local build), is not offered the same version again (the rule before build numbers).
     */
    fun isNewer(m: Manifest, current: String, currentBuild: Int): Boolean {
        val c = UpdateCheck.compare(m.version, current)
        if (c != 0) return c > 0
        val b = m.build ?: return false
        return currentBuild > 0 && b > currentBuild
    }

    /**
     * The offer is acceptable: the manifest was found on release [tag], is newer than the running app ([isNewer] with
     * [current] and [currentBuild]), and lists [installerName]. Returns the manifest's entry for it.
     */
    fun entryFor(m: Manifest, tag: String, current: String, installerName: String, currentBuild: Int = 0): Entry {
        if (m.tag != tag) throw Refused("The update manifest belongs to another release (${m.tag.take(40)})")
        if (!isNewer(m, current, currentBuild)) throw Refused("The update manifest is not newer than this version and build")
        return m.entry(installerName) ?: throw Refused("The update manifest does not list $installerName")
    }

    sealed class FileVerdict {
        data object Ok : FileVerdict()
        data class WrongSize(val expected: Long, val actual: Long) : FileVerdict()
        data class WrongHash(val expected: String, val actual: String) : FileVerdict()
    }

    /** Size first (cheap), then SHA-256. */
    fun checkFile(file: File, entry: Entry): FileVerdict {
        if (file.length() != entry.size) return FileVerdict.WrongSize(entry.size, file.length())
        val actual = file.inputStream().use(UpdateCheck::sha256)
        return if (actual == entry.sha256) FileVerdict.Ok else FileVerdict.WrongHash(entry.sha256, actual)
    }

    /**
     * Authenticode, as Windows reported it for the downloaded file ([status]: Get-AuthenticodeSignature's Status,
     * e.g. Valid, NotSigned, HashMismatch; [signerThumbprint]: the signer certificate's SHA-1 thumbprint).
     * [pinned] are thumbprints built into the app: when any are pinned, only a Valid signature by one of them passes,
     * whatever the manifest says. Otherwise the manifest's policy decides; a file that carries a broken or untrusted
     * signature is refused even when the release is unsigned.
     */
    fun authenticodeAccepts(policy: Authenticode, pinned: List<String>, status: String, signerThumbprint: String?): Boolean {
        val thumb = signerThumbprint?.uppercase()?.trim()
        val required = pinned.map { it.uppercase() }.ifEmpty { if (policy.signed) policy.thumbprints.map { it.uppercase() } else emptyList() }
        if (required.isNotEmpty()) return status == "Valid" && thumb != null && thumb in required
        return status == "NotSigned" || status == "Valid"
    }
}
