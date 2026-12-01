package com.drfxai.maximus.core

import com.drfxai.maximus.core.log.LogExport
import com.drfxai.maximus.core.log.LogLines
import com.drfxai.maximus.core.log.LogPrivacy
import com.drfxai.maximus.core.log.LogPrivacy.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/** Made-up names and documentation addresses only (RFC 5737 / RFC 3849). */
class LogPrivacyTest {
    private val id = LogPrivacy.Identity(userNames = listOf("Example Person", "examplep"), pcNames = listOf("EXAMPLE-PC"),
        secrets = listOf("de1.example.com", "198.51.100.20"))

    @Test fun windowsUserFolderInEveryPathForm() {
        val cases = mapOf(
            """engines in C:\Users\Example Person\AppData\Local\MAXIMUS VPN\app""" to """engines in C:\Users\<user>\AppData\Local\MAXIMUS VPN\app""",
            """C:/Users/someone/AppData/x.log""" to """C:/Users/<user>/AppData/x.log""",
            """{"path":"C:\\Users\\Someone Else\\AppData\\run\\sing-box.json"}""" to """{"path":"C:\\Users\\<user>\\AppData\\run\\sing-box.json"}""",
            """open c:\users\bob: access denied""" to """open c:\users\<user>: access denied""",
            """home C:\Users\bob and more""" to """home C:\Users\<user> and more""",
            """/home/alice/.local/share/MAXIMUS VPN""" to """/home/<user>/.local/share/MAXIMUS VPN""",
        )
        cases.forEach { (inp, want) -> assertEquals(inp, want, LogPrivacy.redact(inp)) }
    }

    @Test fun accountPcNamesEmailsAndServers() {
        val r = LogPrivacy.redact("user examplep on EXAMPLE-PC (Example Person) mail a.b@example.org node de1.example.com 198.51.100.20:51820", id)
        assertEquals("user <user> on <pc> (<user>) mail <email> node <server> <server>:51820", r)
        // A name inside another word is left alone.
        assertEquals("examplepx", LogPrivacy.redact("examplepx", id))
    }

    @Test fun secretsFromTheSharedRedactor() {
        val link = "vless://e572842f-7022-4352-ab81-550188c76ef3@de1.example.com:443?security=reality&pbk=ZAIt09yHWEal9pyrjOG0MbwhanqLbH4no8FMP8kk224&sid=1b104ffb06a46329#x"
        val r = LogPrivacy.redact("import $link password=hunter2 uuid 3f0e1c2a-1111-4222-8333-444455556666", id, Level.EXPORT)
        listOf("e572842f", "ZAIt09", "1b104ffb", "hunter2", "3f0e1c2a", "de1.example.com").forEach { assertFalse(it, r.contains(it)) }
    }

    @Test fun exportReplacesAddressesButKeepsTunnelLoopbackAndTimes() {
        val line = "10:03:29 [sing-box] inbound/tun[tun-in]: 172.19.0.1:50312 -> [2001:db8::10]:443 via 192.168.1.23 from 203.0.113.42 " +
            "lo 127.0.0.1 tun6 fdfe:dcba:9876::1 ll fe80::1%12 mac aa:51:42:06:e4:1a any 0.0.0.0 dns ::1"
        val r = LogPrivacy.redact(line, level = Level.EXPORT)
        assertEquals("10:03:29 [sing-box] inbound/tun[tun-in]: 172.19.0.1:50312 -> [<ip6>]:443 via <lan-ip> from <ip> " +
            "lo 127.0.0.1 tun6 fdfe:dcba:9876::1 ll <lan-ip6> mac <mac> any 0.0.0.0 dns ::1", r)
        // The screen keeps addresses (they are what the user debugs with) but never the user folder.
        assertTrue(LogPrivacy.redact(line).contains("203.0.113.42"))
    }

    @Test fun versionsAndPortsAreNotAddresses() {
        val line = "sing-box 1.14.5 started (0.01s), listen 127.0.0.1:10808, build 1.0.1 (185)"
        assertEquals(line, LogPrivacy.redact(line, level = Level.EXPORT))
    }

    @Test fun currentIdentityReadsWindowsVariables() {
        val i = LogPrivacy.Identity.current(mapOf("USERNAME" to "examplep", "USERPROFILE" to "C:\\Users\\Example Person", "COMPUTERNAME" to "EXAMPLE-PC"), "examplep", "C:\\Users\\Example Person")
        assertTrue("Example Person" in i.userNames && "examplep" in i.userNames)
        assertTrue("EXAMPLE-PC" in i.pcNames)
    }

    @Test fun exportZipHasTheCombinedFileAndOnePerPartAllRedacted() {
        val parts = listOf(LogExport.Part("Helper", listOf("10:00:00 [helper] engines in C:\\Users\\Example Person\\AppData on EXAMPLE-PC from 203.0.113.9")),
            LogExport.Part("App (System Proxy mode)", listOf("10:00:01 [proxy] ok")))
        val zip = LogExport.zip(LogExport.header("1.0.1", "Windows 11 amd64", "2026-11-30 09:00"), parts, id)
        val names = ArrayList<String>(); val all = StringBuilder()
        ZipInputStream(ByteArrayInputStream(zip)).use { z -> while (true) { val e = z.nextEntry ?: break; names += e.name; all.append(z.readBytes().toString(Charsets.UTF_8)) } }
        assertEquals(listOf("maximus-log.txt", "helper.txt", "app-system-proxy-mode.txt"), names)
        listOf("Example Person", "EXAMPLE-PC", "203.0.113.9").forEach { assertFalse(it, all.contains(it)) }
        assertTrue(all.contains("C:\\Users\\<user>\\AppData"))
        assertEquals("MAXIMUS-VPN-log-20261130-0905.zip", LogExport.defaultName(java.time.LocalDateTime.of(2026, 11, 30, 9, 5)))
    }

    @Test fun androidFiltersAndTones() {
        val err = "10:03:30 [sing-box] ERROR connection: open outbound connection: context deadline exceeded"
        assertTrue(LogLines.Category.ERRORS in LogLines.categories(err)); assertTrue(LogLines.Category.VPN in LogLines.categories(err))
        assertEquals(LogLines.Tone.ERROR, LogLines.tone(err))
        assertEquals(LogLines.Tone.WARN, LogLines.tone("10:03:29 [sing-box] WARN outbound/socks[proxy]: i/o timeout"))
        assertEquals(LogLines.Tone.TUNNEL, LogLines.tone("10:03:27 [helper] connected via Psiphon over Lantern in 21s"))
        assertEquals(LogLines.Tone.REPORT, LogLines.tone("10:04:00 [REPORT] YouTube does not open"))
        assertTrue(LogLines.Category.SERVER in LogLines.categories("10:02:11 [helper] Cloudflare reachability cf=0/6"))
        assertTrue(LogLines.Category.UI in LogLines.categories("10:02:11 [proxy] system proxy set"))
        assertEquals("sing-box", LogLines.source("10:03:24 [sing-box] started"))
    }
}
