package com.drfxai.maximus.core

import com.drfxai.maximus.core.link.ConfigDraft
import com.drfxai.maximus.core.link.ParseResult
import com.drfxai.maximus.core.link.ShareLinkParser
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Links from Maximus Manager's post-quantum Xray installs on the Windows app, which runs sing-box. sing-box has
 * no VLESS Encryption and no REALITY ML-DSA-65 check, so: a VLESS Encryption link is refused by name (never
 * silently downgraded to a config the server rejects), and `pqv` alone is kept but not checked.
 */
class PostQuantumLinkTest {
    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val pbk = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
    private val enc = "mlkem768x25519plus.native.0rtt.SHHrZdO_ZY_-GbD3JaNLD0jx8PYWaEAxuaHaOcTKXA4"
    private val pqv = "H80vby0RU7L0eHDGWGv1_3r4Ha3whDu7thVNlO9TxNw" + "A".repeat(2603 - 43)

    private fun link(encryption: String = "none", extra: String = "") =
        "vless://$uuid@203.0.113.9:443?encryption=$encryption&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com&fp=chrome" +
            "&pbk=$pbk&sid=abcd1234$extra&type=tcp#VPS"

    @Test fun vlessEncryptionIsRefusedByNameNotDowngraded() {
        val r = ShareLinkParser.parse(link(enc))
        assertTrue(r is ParseResult.Error)
        assertEquals(ShareLinkParser.VLESS_ENCRYPTION_UNSUPPORTED, (r as ParseResult.Error).reason)
        // Mixed case and other values still fail with a clear reason.
        assertTrue(ShareLinkParser.parse(link("aes-128-gcm")) is ParseResult.Error)
        assertTrue(ShareLinkParser.parse(link("NONE")) is ParseResult.Ok)
    }

    @Test fun pqvAloneStillConnectsWithoutTheExtraCheck() {
        val r = ShareLinkParser.parse(link(extra = "&pqv=$pqv"))
        assertTrue(r.toString(), r is ParseResult.Ok)
        val tls = (r as ParseResult.Ok).node.outbound["tls"]!!.jsonObject
        assertEquals("chrome", tls["utls"]!!.jsonObject["fingerprint"]!!.jsonPrimitive.content)
        assertEquals(pbk, tls["reality"]!!.jsonObject["public_key"]!!.jsonPrimitive.content)
    }

    @Test fun editorKeepsTheVlessEncryptionKeyAndThePqv() {
        val d = ConfigDraft.fromLink(link(enc, "&pqv=$pqv"))!!
        assertEquals(enc, d.encryption)
        assertEquals(pqv, d.extras["pqv"])
        val again = d.toLink()
        assertTrue(again, again.contains("encryption=$enc"))
        assertTrue(again.contains("pqv=$pqv"))
        // Saving is refused with the reason, rather than writing "encryption=none" over the key.
        assertEquals(ShareLinkParser.VLESS_ENCRYPTION_UNSUPPORTED, d.check().first)
        // A plain link still writes encryption=none.
        val plain = ConfigDraft.fromLink(link())!!
        assertTrue(plain.toLink().contains("encryption=none"))
        assertEquals(null, plain.check().first)
    }
}
