package com.drfxai.maximus.core

import com.drfxai.maximus.core.update.UpdateCheck
import com.drfxai.maximus.core.update.UpdateManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Same-version Windows rebuilds (V1.0.3 republished on the V1.0.7 release, builds 196-201): the signed manifest carries
 * a build number and the updater compares (version, build). A newer version or the same version with a higher build is
 * offered; never a downgrade; a manifest without a build keeps the old version-only rule.
 */
class WindowsUpdaterBuildNumberTest {
    private val k: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val pub = Base64.getEncoder().encodeToString(k.public.encoded)
    private fun sign(bytes: ByteArray) =
        Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").run { initSign(k.private); update(bytes); sign() })
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private val bytes = "setup bytes".toByteArray()
    private fun setupName(v: String) = "MAXIMUS-VPN-V$v-Windows-x64-Setup.exe"
    private fun json(version: String = "1.0.3", tag: String = "V1.0.7", build: String? = "202") =
        """{"schema":"maximus-windows-update/1","version":"$version","tag":"$tag",""" +
            (if (build != null) """"build":$build,""" else "") +
            """"notes":"rebuild","files":[{"name":"${setupName(version)}","size":${bytes.size},"sha256":"${sha(bytes)}"}]}"""
    private fun verified(j: String) = j.toByteArray().let { UpdateManifest.verify(it, sign(UpdateManifest.signedBytes(it)), pub) }

    @Test fun buildNumberIsReadAndSigned() {
        val m = verified(json())
        assertEquals(202, m.build)
        // The build is covered by the signature: changing it breaks the manifest.
        val original = json(build = "202").toByteArray()
        val sig = sign(UpdateManifest.signedBytes(original))
        val bumped = json(build = "999").toByteArray()
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.verify(bumped, sig, pub) }
        // Malformed build numbers are refused.
        for (bad in listOf("0", "-1", "100000000")) assertThrows(bad, UpdateManifest.Refused::class.java) { verified(json(build = bad)) }
        // A manifest written before build numbers still verifies, with no build.
        assertNull(verified(json(build = null)).build)
    }

    @Test fun versionThenBuildDecidesWhatIsNewer() {
        val same202 = verified(json(build = "202"))
        assertTrue(UpdateManifest.isNewer(same202, "1.0.3", 201))
        assertTrue(UpdateManifest.isNewer(same202, "1.0.3", 196))
        assertFalse(UpdateManifest.isNewer(same202, "1.0.3", 202)) // the same build
        assertFalse(UpdateManifest.isNewer(same202, "1.0.3", 203)) // an older build: never a downgrade
        assertFalse(UpdateManifest.isNewer(same202, "1.0.4", 1)) // an older version, whatever its build
        assertFalse(UpdateManifest.isNewer(same202, "1.0.3", 0)) // a local build without a number is not offered the same version
        // A newer version wins whatever the builds are.
        val newer = verified(json(version = "1.0.4", build = "5"))
        assertTrue(UpdateManifest.isNewer(newer, "1.0.3", 500))
        // No build in the manifest: the old version-only rule.
        val noBuild = verified(json(build = null))
        assertFalse(UpdateManifest.isNewer(noBuild, "1.0.3", 1))
        assertTrue(UpdateManifest.isNewer(noBuild, "1.0.2", 1))
        assertTrue(UpdateManifest.isNewer(verified(json(version = "1.0.4", build = null)), "1.0.3", 201))
    }

    @Test fun entryForAcceptsASameVersionRebuildOnlyWithAHigherBuild() {
        val m = verified(json(build = "202"))
        assertEquals(setupName("1.0.3"), UpdateManifest.entryFor(m, "V1.0.7", "1.0.3", setupName("1.0.3"), currentBuild = 201).name)
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.entryFor(m, "V1.0.7", "1.0.3", setupName("1.0.3"), currentBuild = 202) }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.entryFor(m, "V1.0.7", "1.0.3", setupName("1.0.3"), currentBuild = 300) }
        // Without the caller's build (the old call) the same version is refused, as before.
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.entryFor(m, "V1.0.7", "1.0.3", setupName("1.0.3")) }
        // The release must still match.
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.entryFor(m, "V1.0.8", "1.0.3", setupName("1.0.3"), currentBuild = 201) }
    }

    private fun release(tag: String, winVersion: String, signed: Boolean = true, prerelease: Boolean = false) =
        """{"tag_name":"$tag","html_url":"h-$tag","draft":false,"prerelease":$prerelease,"body":"notes $tag","assets":[""" +
            """{"name":"${setupName(winVersion)}","size":${bytes.size},"browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/$tag/${setupName(winVersion)}"},""" +
            """{"name":"SHA256SUMS-windows.txt","size":1,"browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/$tag/SHA256SUMS-windows.txt"}""" +
            (if (signed) """,{"name":"windows-update.json","size":1,"browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/$tag/windows-update.json"},""" +
                """{"name":"windows-update.json.sig","size":1,"browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/$tag/windows-update.json.sig"}""" else "") +
            "]}"

    @Test fun pickConsidersTheSameVersionOnlyWhenAsked() {
        val list = "[${release("V1.0.7", "1.0.3")},${release("V1.0.6", "1.0.2")}]"
        // The old behaviour (and apps without a build number): the same version is never a candidate.
        assertNull(UpdateCheck.pick(list, "1.0.3", preferSetup = true))
        val o = UpdateCheck.pick(list, "1.0.3", preferSetup = true, sameVersion = true)!!
        assertEquals("V1.0.7", o.tag)
        assertEquals("1.0.3", o.version)
        // Older releases are never candidates, and a newer version wins over a same-version rebuild.
        assertNull(UpdateCheck.pick(list, "1.0.4", preferSetup = true, sameVersion = true))
        val withNewer = "[${release("V1.0.8", "1.0.4")},${release("V1.0.7", "1.0.3")}]"
        assertEquals("1.0.4", UpdateCheck.pick(withNewer, "1.0.3", preferSetup = true, sameVersion = true)!!.version)
        // The companion engines prerelease is still never offered.
        assertNull(UpdateCheck.pick("[${release("engines-V1.0.7", "1.0.3", prerelease = true)}]", "1.0.3", true, sameVersion = true))
    }

    @Test fun withManifestKeepsASameVersionOfferOnlyForAHigherSignedBuild() {
        val offer = UpdateCheck.pick("[${release("V1.0.7", "1.0.3")}]", "1.0.3", preferSetup = true, sameVersion = true)!!
        val kept = UpdateCheck.withManifest(offer, verified(json(build = "202")), "1.0.3", 201)
        assertNotNull(kept)
        assertEquals(202, kept!!.build)
        assertEquals("rebuild", kept.notes)
        assertEquals("V1.0.3 (202)", kept.display)
        assertEquals("1.0.3+202", kept.snoozeKey)
        assertNull(UpdateCheck.withManifest(offer, verified(json(build = "202")), "1.0.3", 202)) // already installed
        assertNull(UpdateCheck.withManifest(offer, verified(json(build = "202")), "1.0.3", 250)) // downgrade
        assertNull(UpdateCheck.withManifest(offer, verified(json(build = null)), "1.0.3", 201)) // old manifest: old rule
        assertNull(UpdateCheck.withManifest(offer, verified(json(build = "202", tag = "V1.0.6")), "1.0.3", 201)) // another release
        assertNull(UpdateCheck.withManifest(offer, verified(json(build = "202")), "1.0.3", 0)) // local build
        // A newer version keeps its offer (as before), now with the build when there is one.
        val newerOffer = UpdateCheck.pick("[${release("V1.0.8", "1.0.4")}]", "1.0.3", preferSetup = true)!!
        assertEquals(7, UpdateCheck.withManifest(newerOffer, verified(json(version = "1.0.4", tag = "V1.0.8", build = "7")), "1.0.3", 300)!!.build)
        assertEquals("V1.0.4", UpdateCheck.withManifest(newerOffer, verified(json(version = "1.0.4", tag = "V1.0.8", build = null)), "1.0.3", 300)!!.display)
    }

    @Test fun laterHidesOnlyThatBuild() {
        val now = 1_000L
        val until = now + UpdateCheck.SNOOZE_MS
        assertFalse(UpdateCheck.shouldPopup("1.0.3+202", "1.0.3+202", until, now))
        assertTrue(UpdateCheck.shouldPopup("1.0.3+203", "1.0.3+202", until, now)) // a newer rebuild pops up
        assertTrue(UpdateCheck.shouldPopup("1.0.3+202", "1.0.3+202", until, until)) // the day is over
        // Version-only keys (old settings, manifests without a build) keep the old rule.
        assertFalse(UpdateCheck.shouldPopup("1.0.4", "V1.0.4", until, now))
        assertTrue(UpdateCheck.shouldPopup("1.0.3+202", "1.0.3", until, now))
        assertTrue(UpdateCheck.shouldPopup("1.0.5", "1.0.4", until, now))
    }

    @Test fun displayShowsTheBuildOnlyWhenKnown() {
        assertEquals("V1.0.3", UpdateCheck.display("1.0.3", null))
        assertEquals("V1.0.3", UpdateCheck.display("V1.0.3", 0))
        assertEquals("V1.0.3 (201)", UpdateCheck.display("1.0.3", 201))
    }
}
