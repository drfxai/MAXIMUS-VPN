package com.example.panels.servers.tunnel

import com.example.panels.servers.InstalledTool
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerFacts
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerToolCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

/** The dashboard, speed test, web panel and backups of Maximus Tunnel (PR "management & analytics panel"). */
class TunnelPanelTest {
    private val iran = ManagedServer(name = "Tehran", host = "198.51.100.20", location = ServerLocation.IRAN,
        hostKeySha256 = "SHA256:abc", password = "pw", facts = ServerFacts(tcpPorts = setOf(22, 80)))
    private val abroad = ManagedServer(name = "Frankfurt", host = "203.0.113.7", location = ServerLocation.ABROAD,
        hostKeySha256 = "SHA256:def", password = "pw", facts = ServerFacts(tcpPorts = setOf(22, 443)))
    private val token = "0123456789abcdef0123456789abcdef0123456789abcdef"

    private fun spec(web: Boolean = true, public: Boolean = false) = TunnelSpec(
        iranId = iran.id, abroadId = abroad.id, transports = setOf(TunnelTransport.REALITY, TunnelTransport.XHTTP), rotationHours = 24,
        seed = "00112233445566778899aabbccddeeff", avoidPorts = setOf(22, 443),
        fixedPorts = mapOf(TunnelTransport.REALITY to 31001, TunnelTransport.XHTTP to 31002, TunnelTransport.MUX to 31003),
        entryPort = 42001, entryUuid = "11111111-2222-4333-8444-555555555555", entrySni = "www.digikala.com",
        entryPublicKey = "Qjpp4Zp0kE1cvofhWqu_QoqZ_f_bhszCleWdklJqU3I", entryShortId = "a1b2c3d4",
        linkUuid = "66666666-7777-4888-9999-000000000000", exitSni = "www.samsung.com",
        exitPublicKey = "l1IYwESWpLc7k1N7CzQ9a6gW_amt-Q8nNOXWZLDXT3Y", exitShortId = "0f0e0d0c",
        xhttpPath = "/a1b2c3d4e5f6", hyPort = 45000, hyAuth = "A".repeat(24), hyObfs = "b".repeat(24),
        hyLocalPort = 15000, reverseUuid = "77777777-8888-4999-aaaa-bbbbbbbbbbbb", apiPort = 15100,
        tuning = true, watchdog = true, watchPort = 15200, hardened = true,
        webPanel = web, webPort = 15300, webPublic = public, webToken = token
    )

    private fun assets(): Map<String, String> {
        val dir = listOf(File("src/main/assets/tunnel-web"), File("app/src/main/assets/tunnel-web")).first { it.isDirectory }
        return TunnelWeb.FILES.associateWith { File(dir, it).readText() }
    }

    private fun validShell(name: String, script: String) {
        val p = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
        p.outputStream.bufferedWriter().use { it.write(script) }
        val out = p.inputStream.bufferedReader().readText()
        assertEquals("$name: $out", 0, p.waitFor())
    }

    @Test fun everyNewScriptIsValidShell() {
        validShell("metrics-iran", TunnelOps.metrics(TunnelSpec.ROLE_IRAN).text)
        validShell("metrics-abroad", TunnelOps.metrics(TunnelSpec.ROLE_ABROAD).text)
        TunnelOps.SPEED_SIZES.forEach { validShell("speed", TunnelOps.speedTest(true, it).text) }
        validShell("speed-balancer", TunnelOps.speedTest(false, TunnelOps.SPEED_SIZES.first()).text)
        TunnelOps.LogSource.entries.forEach { validShell("logs-${it.id}", TunnelOps.logs(it).text) }
        validShell("backups", TunnelOps.listBackups().text)
        validShell("backup", TunnelOps.createBackup().text)
        validShell("delete", TunnelOps.deleteBackup("maximus-backup-20261227-101500.tar.gz").text)
        validShell("restore", TunnelOps.restoreBackup("maximus-backup-20261227-101500.tar.gz").text)
        validShell("web-on", TunnelWeb.apply(spec(), iran.host, assets()).text)
        validShell("web-public", TunnelWeb.apply(spec(public = true), iran.host, assets()).text)
        validShell("web-off", TunnelWeb.apply(spec(web = false), iran.host, null).text)
        validShell("iran-install", TunnelScripts.iranInstall(spec(), "amd64", abroad.host, false, null, iran.host, assets()).text)
        validShell("uninstall", TunnelScripts.uninstall(TunnelSpec.ROLE_IRAN, 42001, null).text)
    }

    @Test fun readsTakeNoServerLock() {
        listOf(TunnelOps.metrics(TunnelSpec.ROLE_IRAN), TunnelOps.speedTest(false, 5_000_000), TunnelOps.listBackups(),
            TunnelOps.logs(TunnelOps.LogSource.TUNNEL)).forEach { assertFalse(it.text.contains("mutation.lock")) }
        assertTrue(TunnelOps.createBackup().text.contains("mutation.lock"))
    }

    @Test fun webPanelStoresOnlyTheTokenHashAndBindsLoopbackByDefault() {
        val text = TunnelWeb.apply(spec(), iran.host, assets()).text
        assertFalse("the token never reaches the server", text.contains(token))
        assertTrue(text.contains("TOKEN_SHA256=" + TunnelWeb.tokenHash(token)))
        assertTrue(text.contains("BIND=127.0.0.1"))
        assertTrue(text.contains("TLS=0"))
        assertTrue(text.contains("fw_close 15300 tcp"))
        assertFalse(text.contains("fw_allow 15300"))
        assertTrue(text.contains("panel.env 0600"))
        assertEquals("http://127.0.0.1:15300/", TunnelWeb.url(spec(), iran.host))
    }

    @Test fun publicWebPanelIsHttpsOnlyWithItsOwnCertificate() {
        val text = TunnelWeb.apply(spec(public = true), iran.host, assets()).text
        assertTrue(text.contains("TLS=1"))
        assertTrue(text.contains("BIND=0.0.0.0"))
        assertTrue(text.contains("fw_allow 15300 tcp"))
        assertTrue(text.contains("subjectAltName=IP:198.51.100.20"))
        assertTrue(text.contains("result WEB_FP"))
        assertTrue(text.contains("ALLOWED_HOSTS=127.0.0.1 localhost 198.51.100.20"))
        assertEquals("https://198.51.100.20:15300/", TunnelWeb.url(spec(public = true), iran.host))
    }

    @Test fun webPanelIsOptionalInTheInstall() {
        val text = TunnelScripts.iranInstall(spec(), "amd64", abroad.host, false, null, iran.host, assets()).text
        assertTrue(text.contains("The web panel could not be set up; the tunnel itself is fine"))
        // Without the files the install goes on without touching the panel.
        val bare = TunnelScripts.iranInstall(spec(), "amd64", abroad.host, false, null, iran.host, null).text
        assertFalse(bare.contains("panel.py"))
        // Turning it off removes it.
        assertTrue(TunnelScripts.iranInstall(spec(web = false), "amd64", abroad.host, false, null, iran.host, null).text.contains("result WEB off"))
        assertTrue(TunnelScripts.uninstall(TunnelSpec.ROLE_IRAN, 42001, null).text.contains(TunnelWeb.CONF_DIR))
    }

    @Test fun badWebValuesAreRefused() {
        assertTrue(runCatching { TunnelScripts.validate(spec().copy(webToken = "short")) }.isFailure)
        assertTrue(runCatching { TunnelScripts.validate(spec().copy(webToken = "Z".repeat(48))) }.isFailure)
        assertTrue(runCatching { TunnelScripts.validate(spec().copy(webPort = 0)) }.isFailure)
        assertTrue(runCatching { TunnelScripts.validate(spec().copy(webCertSha256 = "x;rm -rf /")) }.isFailure)
        assertTrue(runCatching { TunnelScripts.validate(spec().copy(forwards = listOf(PortForward(15300, 15300, "tcp", "1.2.3.4", 443)))) }.isFailure)
        // A panel that is off needs no token (tunnels set up before it).
        TunnelScripts.validate(spec(web = false).copy(webToken = "", webPort = 0))
    }

    @Test fun webSettingsRoundTripAndOldTunnelsStayOff() {
        val s = spec(public = true).copy(webCertSha256 = "AB:".repeat(31) + "CD")
        assertEquals(s, TunnelSpec.fromSettings(s.toSettings(TunnelSpec.ROLE_IRAN)))
        val old = s.toSettings(TunnelSpec.ROLE_IRAN).filterKeys { !it.startsWith("web") }
        val parsed = TunnelSpec.fromSettings(old)!!
        assertFalse(parsed.webPanel); assertEquals(0, parsed.webPort); assertEquals("", parsed.webToken)
    }

    @Test fun planTurnsTheWebPanelOnAndKeepsItsTokenOnUpdate() {
        val checks = TunnelChecks(iran, abroad, emptyList(), listOf("www.digikala.com"), listOf("www.samsung.com", "dl.google.com"), true, 0, true, true)
        val m = TunnelManager(connect = { error("no ssh in tests") })
        val first = m.plan(checks, setOf(TunnelTransport.REALITY), 24)
        assertTrue(first.webPanel); assertFalse(first.webPublic)
        assertTrue(first.webPort in 10_000..19_999)
        assertEquals(48, first.webToken.length)
        val again = m.plan(checks, setOf(TunnelTransport.REALITY, TunnelTransport.XHTTP), 12, previous = first)
        assertEquals(first.webToken, again.webToken); assertEquals(first.webPort, again.webPort)
        assertTrue(first.webPort !in setOf(first.watchPort, first.apiPort, first.hyLocalPort, first.rvProbePort))
        assertFalse(m.plan(checks, setOf(TunnelTransport.REALITY), 24, previous = first, webPanel = false).webPanel)
    }

    @Test fun backupNamesCannotEscapeRoot() {
        assertTrue(TunnelOps.validBackupName("maximus-backup-20261227-101500.tar.gz"))
        assertTrue(TunnelOps.validBackupName("maximus-backup-20261227-101500-before.tar.gz"))
        for (bad in listOf("../etc/shadow", "maximus-backup-1.tar.gz", "maximus-backup-20261227-101500.tar.gz;rm -rf /", "/root/x"))
            assertTrue(bad, runCatching { TunnelOps.deleteBackup(bad) }.isFailure)
        val restore = TunnelOps.restoreBackup("maximus-backup-20261227-101500.tar.gz").text
        assertTrue("members are checked before anything is extracted", restore.indexOf("grep -Ev") < restore.indexOf("tar -xzf"))
        assertTrue("a safety copy is made first", restore.indexOf("-before.tar.gz") < restore.indexOf("tar -xzf"))
    }

    @Test fun metricsAreRead() {
        val r = mapOf(
            "TIME" to "1766800000", "SYS_CPU" to "37", "SYS_CORES" to "2", "SYS_LOAD" to "0.50 0.40 0.30",
            "SYS_MEM" to "2000000 500000", "SYS_DISK" to "20000000 5000000", "SYS_UPTIME" to "86400", "SYS_NET" to "1000 2000",
            "SVC_maximus-tunnel" to "active", "SVC_maximus-tunnel-web" to "active", "SVC_maximus-tunnel-hy" to "off",
            "TRAFFIC_t-reality-31001" to "100:900", "TRAFFIC_fw-tcp-8443" to "5:6", "BALANCER" to "t-reality-31001", "WATCH_MS" to "180",
            "WATCH" to "ok 1766800000", "WATCH_EVENTS" to "1766700000 1766750000 ", "ROTATED" to "1766790000"
        )
        val m = TunnelMetrics.fromResults(r, r - "TRAFFIC_t-reality-31001")
        assertEquals(37, m.iran!!.cpuPercent); assertEquals(75, m.iran!!.memPercent); assertEquals(75, m.iran!!.diskPercent)
        assertEquals(listOf(0.5, 0.4, 0.3), m.iran!!.load)
        assertEquals(180L, m.balancerMs); assertEquals("t-reality-31001", m.balancerPick)
        assertEquals(listOf(1766700000L, 1766750000L), m.watchEvents); assertEquals(2, m.watch!!.restarts)
        assertEquals(1766790000L, m.rotatedAt); assertTrue(m.webActive)
        assertEquals(TunnelStatus.Traffic(100, 900), m.traffic["t-reality-31001"])
        assertNull(ServerMetrics.fromResults(emptyMap()))
        assertNull(TunnelMetrics.fromResults(r + ("WATCH_MS" to "fail") + ("BALANCER" to "x; rm"), null).balancerMs)
    }

    @Test fun speedTestResultsAreRead() {
        val r = SpeedTestResult.fromResults(mapOf(
            "ST_t-xhttp-3100" to "idle:120,loaded:340,down:52000000,up:-",
            "ST_balancer" to "idle:110,loaded:300,down:61000000,up:20000000",
            "ST_t-hy2" to "fail:no-answer"
        ))
        assertEquals(listOf("balancer", "t-hy2", "t-xhttp-3100"), r.map { it.target })
        assertEquals(61_000_000L, r[0].downBps); assertEquals(300L, r[0].loadedMs); assertTrue(r[0].ok)
        assertEquals("no-answer", r[1].error); assertFalse(r[1].ok)
        assertNull(r[2].upBps); assertTrue(r[2].ok)
    }

    @Test fun serverBackupListIsReadAndFiltered() {
        val list = ServerBackup.fromResults(mapOf(
            "BK_1" to "maximus-backup-20261227-101500.tar.gz 2048 1766830500",
            "BK_2" to "maximus-backup-20261226-101500.tar.gz 1024 1766744100",
            "BK_3" to "evil;name 1 1"
        ))
        assertEquals(2, list.size); assertEquals(2048L, list[0].sizeBytes)
    }

    @Test fun historyDerivesThroughputAndSurvivesCounterResets() {
        var h = TunnelHistory()
        h = h.add(TunnelHistory.Sample(t = 0, up = 0, down = 0))
        h = h.add(TunnelHistory.Sample(t = 10_000, up = 500_000, down = 750_000, balancerMs = 90, paths = mapOf("t-hy2" to null, "t-rv" to 120)))
        h = h.add(TunnelHistory.Sample(t = 20_000, up = 10, down = 10)) // Xray restarted
        val tp = h.throughput()
        assertEquals(1_000_000L, tp[0].second)
        assertNull(tp[1].second)
        val back = TunnelHistory.fromJson(h.toJson())
        assertEquals(h, back)
        assertEquals(listOf<Long?>(null), back.pathSeries("t-hy2"))
        repeat(TunnelHistory.MAX + 50) { h = h.add(TunnelHistory.Sample(t = 30_000L + it)) }
        assertEquals(TunnelHistory.MAX, h.samples.size)
        assertEquals(TunnelHistory(), TunnelHistory.fromJson("not json"))
    }

    @Test fun historyStoreMovesWithAReplacedServer() {
        val dir = Files.createTempDirectory("hist").toFile()
        try {
            val store = TunnelHistoryStore(dir)
            store.add("old-id", TunnelHistory.Sample(t = 1, balancerMs = 5))
            store.add("new-id", TunnelHistory.Sample(t = 2, balancerMs = 6))
            store.move("old-id", "new-id")
            assertEquals(listOf(1L, 2L), store.load("new-id").samples.map { it.t })
            assertTrue(store.load("old-id").samples.isEmpty())
            assertTrue(runCatching { store.load("../etc") }.isFailure)
        } finally { dir.deleteRecursively() }
    }

    @Test fun phoneBackupsOpenOnlyWithTheirKey() {
        val tool = InstalledTool(ServerToolCatalog.MAXIMUS_TUNNEL, port = 42001, settings = spec().toSettings(TunnelSpec.ROLE_IRAN))
        val contents = TunnelBackup.Contents(listOf(iran.withTool(tool), abroad), mapOf(iran.id to "[]"))
        val sealed = TunnelBackup.seal(contents, "before update", "Tehran → Frankfurt", iran.id, TunnelBackup.Mode.PASSPHRASE,
            passphrase = "correct horse".toCharArray(), iterations = 20_000)
        assertFalse("nothing secret is readable", sealed.contains("pw") && sealed.contains(token))
        assertFalse(sealed.contains(token))
        val header = TunnelBackup.header(sealed)!!
        assertEquals("before update", header.label); assertEquals(TunnelBackup.Mode.PASSPHRASE, header.mode)
        val open = TunnelBackup.open(sealed, "correct horse".toCharArray())
        assertEquals(contents.servers.map { it.id }, open.servers.map { it.id })
        assertEquals(token, TunnelSpec.fromSettings(open.servers[0].tool(ServerToolCatalog.MAXIMUS_TUNNEL)!!.settings)!!.webToken)
        assertEquals("pw", open.servers[0].password)
        assertEquals("[]", open.history[iran.id])
        val wrong = runCatching { TunnelBackup.open(sealed, "wrong horse!".toCharArray()) }
        assertTrue(wrong.exceptionOrNull()?.message.orEmpty().contains("Wrong passphrase"))
        // The readable header is authenticated too.
        val tampered = sealed.replace("before update", "after update")
        assertTrue(runCatching { TunnelBackup.open(tampered, "correct horse".toCharArray()) }.isFailure)
        assertTrue(runCatching { TunnelBackup.seal(contents, "x", "p", iran.id, TunnelBackup.Mode.PASSPHRASE, passphrase = "short".toCharArray()) }.isFailure)
    }

    @Test fun keystoreBackupsNeedThePhonesKey() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val other = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        val sealed = TunnelBackup.seal(TunnelBackup.Contents(listOf(iran)), "k", "p", iran.id, TunnelBackup.Mode.KEYSTORE, keystoreKey = key)
        assertEquals(iran.id, TunnelBackup.open(sealed, keystoreKey = key).servers.single().id)
        assertTrue(runCatching { TunnelBackup.open(sealed, keystoreKey = other) }.isFailure)
        assertTrue(runCatching { TunnelBackup.open(sealed) }.isFailure)
    }

    @Test fun backupStoreListsAndDeletes() {
        val dir = Files.createTempDirectory("bk").toFile()
        try {
            val store = TunnelBackupStore(dir)
            val key = SecretKeySpec(ByteArray(32), "AES")
            val a = store.save(TunnelBackup.seal(TunnelBackup.Contents(listOf(iran)), "a", "p", iran.id, TunnelBackup.Mode.KEYSTORE, keystoreKey = key, now = 1))
            val b = store.save(TunnelBackup.seal(TunnelBackup.Contents(listOf(iran)), "b", "p", iran.id, TunnelBackup.Mode.KEYSTORE, keystoreKey = key, now = 2))
            assertEquals(listOf("b", "a"), store.list().map { it.label })
            assertTrue(store.delete(a.id)); assertFalse(store.delete("../x"))
            assertEquals(listOf(b.id), store.list().map { it.id })
            assertTrue(runCatching { store.save("{\"format\":\"other\"}") }.isFailure)
            assertNotEquals(a.id, b.id)
        } finally { dir.deleteRecursively() }
    }
}
