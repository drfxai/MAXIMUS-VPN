package com.example.vpn.subscription

import com.example.vpn.dnsfirst.DnsWire
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

/** Build 229: the Ed25519-signed config channel (DNS TXT / Google Drive) and its fallback fetcher. */
class SignedConfigChannelTest {
    private val now = 1_800_000_000_000L
    private val priv = Ed25519PrivateKeyParameters(ByteArray(32) { (it * 7 + 3).toByte() }, 0)
    private val pub = Base64.getEncoder().encodeToString(priv.generatePublicKey().encoded)
    private val otherPriv = Ed25519PrivateKeyParameters(ByteArray(32) { (it * 11 + 1).toByte() }, 0)
    private val configs = "vless://11111111-1111-1111-1111-111111111111@203.0.113.5:443?security=reality&sni=a.example.com&pbk=x#one"

    private fun envelope(seq: Long = 5, iat: Long = now - 1000, exp: Long = now + 86_400_000, id: String = SignedConfigChannel.CHANNEL_ID,
                         body: String = configs, key: Ed25519PrivateKeyParameters = priv): String {
        val payload = JSONObject().put("v", 1).put("id", id).put("seq", seq).put("iat", iat).put("exp", exp).put("configs", body).toString()
        val p64 = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())
        val signed = (SignedConfigChannel.PREFIX + p64).toByteArray(Charsets.US_ASCII)
        val sig = Ed25519Signer().apply { init(true, key); update(signed, 0, signed.size) }.generateSignature()
        return SignedConfigChannel.PREFIX + p64 + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig)
    }

    private fun refused(block: () -> Unit): String {
        try { block() } catch (e: SignedConfigChannel.Refused) { return e.message.orEmpty() }
        fail("expected a refusal"); return ""
    }

    @Test fun validEnvelopeVerifies() {
        val v = SignedConfigChannel.verify(envelope(), 0, now, pub)
        assertEquals(configs, v.configs)
        assertEquals(5L, v.sequence)
    }

    @Test fun builtInKeyIsAValidEd25519Key() {
        assertEquals(32, Base64.getDecoder().decode(SignedConfigChannel.PUBLIC_KEY).size)
        // Nothing signed with a test key passes the built-in one.
        refused { SignedConfigChannel.verify(envelope(), 0, now) }
    }

    @Test fun unsignedTamperedOrForeignCopiesAreRefused() {
        assertTrue(refused { SignedConfigChannel.verify(configs, 0, now, pub) }.contains("unsigned"))
        refused { SignedConfigChannel.verify(envelope(key = otherPriv), 0, now, pub) }
        val e = envelope()
        val tampered = e.substring(0, 12) + (if (e[12] == 'A') 'B' else 'A') + e.substring(13)
        refused { SignedConfigChannel.verify(tampered, 0, now, pub) }
        refused { SignedConfigChannel.verify(envelope(id = "other"), 0, now, pub) }
        refused { SignedConfigChannel.verify(e.substringBeforeLast('.'), 0, now, pub) }
    }

    @Test fun expiredFutureAndRolledBackCopiesAreRefused() {
        assertTrue(refused { SignedConfigChannel.verify(envelope(exp = now - 1), 0, now, pub) }.contains("expired"))
        assertTrue(refused { SignedConfigChannel.verify(envelope(iat = now + 3 * 86_400_000L), 0, now, pub) }.contains("future"))
        assertTrue(refused { SignedConfigChannel.verify(envelope(seq = 4), 5, now, pub) }.contains("Older"))
        assertEquals(5L, SignedConfigChannel.verify(envelope(seq = 5), 5, now, pub).sequence)
    }

    @Test fun txtChunksJoinInAnyOrder() {
        val e = envelope()
        val parts = e.chunked(200)
        val records = parts.mapIndexed { i, c -> "mxc1:${i + 1}/${parts.size}:$c" }.reversed() + "v=spf1 -all"
        assertEquals(e, SignedConfigChannel.fromTxt(records))
        assertEquals(e, SignedConfigChannel.fromTxt(listOf(e)))
        assertNull(SignedConfigChannel.fromTxt(records.drop(1).filter { it.startsWith("mxc1:") }.take(parts.size - 1)))
        assertNull(SignedConfigChannel.fromTxt(listOf("hello")))
    }

    @Test fun driveIdsAndDnsNames() {
        assertEquals("1AbCdEfGhIjKlMnOp", SignedConfigChannel.driveIdFrom("https://drive.google.com/file/d/1AbCdEfGhIjKlMnOp/view?usp=sharing"))
        assertEquals("1AbCdEfGhIjKlMnOp", SignedConfigChannel.driveIdFrom("https://drive.google.com/uc?export=download&id=1AbCdEfGhIjKlMnOp"))
        assertNull(SignedConfigChannel.driveIdFrom("not an id!"))
        assertTrue(SignedConfigChannel.validDnsName("_mxc.example.com"))
        assertTrue(!SignedConfigChannel.validDnsName("bad name.com"))
        assertTrue(SignedConfigChannel.driveUrls("1AbCdEfGhIjKlMnOp").all { it.startsWith("https://") && "1AbCdEfGhIjKlMnOp" in it })
    }

    // ---------------------------------------------------------------- DNS TXT wire

    private fun txtReply(query: ByteArray, records: List<List<String>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(query[0].toInt()); out.write(query[1].toInt())
        out.write(0x81); out.write(0x80)
        out.write(0); out.write(1); out.write(0); out.write(records.size); out.write(0); out.write(0); out.write(0); out.write(0)
        out.write(query, 12, DnsWire.questionEnd(query) - 12)
        for (strings in records) {
            out.write(0xc0); out.write(12)
            out.write(0); out.write(DnsWire.TYPE_TXT); out.write(0); out.write(1)
            out.write(0); out.write(0); out.write(0); out.write(60)
            val rd = ByteArrayOutputStream()
            strings.forEach { s -> val b = s.toByteArray(); rd.write(b.size); rd.write(b) }
            out.write(rd.size() shr 8); out.write(rd.size() and 0xff); out.write(rd.toByteArray())
        }
        return out.toByteArray()
    }

    @Test fun txtAnswersAreParsedAndStringsJoined() {
        val q = DnsWire.query(0x1234, "_mxc.example.com", DnsWire.TYPE_TXT, DnsWire.Edns())
        val reply = txtReply(q, listOf(listOf("mxc1:1/2:ab", "cd"), listOf("mxc1:2/2:ef")))
        assertEquals(listOf("mxc1:1/2:abcd", "mxc1:2/2:ef"), DnsTxtClient.parseTxt(q, reply))
        val other = DnsWire.query(0x9999, "_mxc.example.com", DnsWire.TYPE_TXT)
        assertNull(DnsTxtClient.parseTxt(other, reply))
    }

    @Test fun txtClientFallsBackToTcpWhenTruncatedAndToTheNextResolver() {
        val e = envelope()
        val t = object : DnsTxtClient.Transport {
            override fun udp(server: String, query: ByteArray, timeoutMs: Int): ByteArray? = when (server) {
                "10.0.0.1" -> null
                else -> txtReply(query, emptyList()).also { it[2] = (it[2].toInt() or 0x02).toByte() }
            }
            override fun tcp(server: String, query: ByteArray, timeoutMs: Int): ByteArray? = txtReply(query, listOf(e.chunked(255)))
        }
        val got = DnsTxtClient(listOf("10.0.0.1", "10.0.0.2"), 100, t).lookup("_mxc.example.com")
        assertEquals(listOf(e), got)
    }

    // ---------------------------------------------------------------- fetcher

    @Test fun fetcherTriesDnsThenDriveAndKeepsTheSequenceFloor() {
        val store = ConfigChannelFetcher.InMemory(ConfigChannelFetcher.Settings("_mxc.example.com", "1AbCdEfGhIjKlMnOp"))
        var driveCalls = 0
        val f = ConfigChannelFetcher(store, txt = { listOf("garbage") }, http = { driveCalls++; envelope(seq = 7) }, clock = { now }, key = pub)
        val ok = f.fetch() as ConfigChannelFetcher.Result.Ok
        assertEquals("drive", ok.source)
        assertEquals(1, driveCalls)
        assertEquals(1, ok.failures.size)
        f.accepted(ok, 3)
        assertEquals(7L, store.status().lastSequence)
        // an older copy is refused from then on
        val older = ConfigChannelFetcher(store, txt = { listOf(envelope(seq = 6)) }, http = { envelope(seq = 6) }, clock = { now }, key = pub)
        val failed = older.fetch() as ConfigChannelFetcher.Result.Failed
        assertTrue(failed.reason, failed.reason.contains("Older"))
    }

    @Test fun fetcherPrefersDnsWhenItVerifies() {
        val store = ConfigChannelFetcher.InMemory(ConfigChannelFetcher.Settings("_mxc.example.com", "1AbCdEfGhIjKlMnOp"))
        val f = ConfigChannelFetcher(store, txt = { listOf(envelope(seq = 9)) }, http = { error("not reached") }, clock = { now }, key = pub)
        assertEquals("dns:_mxc.example.com", (f.fetch() as ConfigChannelFetcher.Result.Ok).source)
    }

    @Test fun unconfiguredChannelFails() {
        val f = ConfigChannelFetcher(ConfigChannelFetcher.InMemory(), txt = { emptyList() }, http = { "" }, clock = { now }, key = pub)
        assertTrue(f.fetch() is ConfigChannelFetcher.Result.Failed)
    }
}
