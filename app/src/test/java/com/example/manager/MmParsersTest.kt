package com.example.manager

import com.example.manager.core.MmParsers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MmParsersTest {

    private val osRelease = """
        PRETTY_NAME="Ubuntu 24.04.1 LTS"
        NAME="Ubuntu"
        VERSION_ID="24.04"
        VERSION="24.04.1 LTS (Noble Numbat)"
        VERSION_CODENAME=noble
        ID=ubuntu
        ID_LIKE=debian
        UBUNTU_CODENAME=noble
    """.trimIndent()

    @Test
    fun osRelease() {
        val os = MmParsers.osRelease(osRelease)
        assertEquals("ubuntu", os.id)
        assertEquals("24.04", os.versionId)
        assertEquals("Ubuntu 24.04.1 LTS", os.pretty)
        assertEquals("noble", os.codename)
        assertTrue(os.supportedUbuntu)
        assertFalse(MmParsers.osRelease("ID=debian\nVERSION_ID=\"12\"").supportedUbuntu)
        assertFalse(MmParsers.osRelease("ID=ubuntu\nVERSION_ID=\"23.10\"").supportedUbuntu)
    }

    @Test
    fun meminfo() {
        val m = MmParsers.memory("""
            MemTotal:        2014856 kB
            MemFree:          120000 kB
            MemAvailable:    1007428 kB
            Buffers:           50000 kB
            Cached:           600000 kB
            SwapTotal:       1048572 kB
            SwapFree:        1048572 kB
        """.trimIndent())
        assertEquals(2014856L, m.totalKb)
        assertEquals(1007428L, m.availableKb)
        assertEquals(50, m.usedPercent)
        assertEquals(1048572L, m.swapTotalKb)
        // Old kernels without MemAvailable
        assertEquals(770000L, MmParsers.memory("MemTotal: 1000000 kB\nMemFree: 120000 kB\nBuffers: 50000 kB\nCached: 600000 kB").availableKb)
    }

    @Test
    fun freeBytes() {
        val m = MmParsers.free("""
                           total        used        free      shared  buff/cache   available
            Mem:      2063212544   612139008   189267968     1503232  1261805568  1278533632
            Swap:     1073737728           0  1073737728
        """.trimIndent())
        assertEquals(2063212544L / 1024, m.totalKb)
        assertEquals(1278533632L / 1024, m.availableKb)
        assertEquals(1073737728L / 1024, m.swapFreeKb)
    }

    @Test
    fun df() {
        val d = MmParsers.disk("""
            Filesystem        1-blocks       Used   Available Capacity Mounted on
            /dev/vda1      41555521536 9122430976 32416313344      22% /
        """.trimIndent())
        assertEquals(41555521536L, d.totalBytes)
        assertEquals(32416313344L, d.freeBytes)
        assertEquals(21, d.usedPercent)
        assertEquals(0L, MmParsers.disk("garbage").totalBytes)
    }

    @Test
    fun cpu() {
        assertEquals(50, MmParsers.cpuPercent("cpu  100 0 100 800 0 0 0 0 0 0", "cpu  200 0 100 900 0 0 0 0 0 0"))
        assertEquals(0, MmParsers.cpuPercent("cpu 1 1 1 1", "cpu 1 1 1 1"))
        assertEquals(0, MmParsers.cpuPercent("nonsense", "cpu 1 2 3 4"))
    }

    @Test
    fun netRates() {
        val a = """
            Inter-|   Receive                                                |  Transmit
             face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
                lo:  5000      50    0    0    0     0          0         0     5000      50    0    0    0     0       0          0
              eth0: 1000000   900    0    0    0     0          0         0   2000000    800    0    0    0     0       0          0
            docker0: 10 1 0 0 0 0 0 0 10 1 0 0 0 0 0 0
        """.trimIndent()
        val b = a.replace("eth0: 1000000", "eth0: 1500000").replace("2000000    800", "2100000    800")
        val rates = MmParsers.netRates(a, b, 1.0)
        assertEquals(1, rates.size)
        assertEquals("eth0", rates[0].iface)
        assertEquals(500000L, rates[0].rxPerSec)
        assertEquals(100000L, rates[0].txPerSec)
    }

    @Test
    fun ssListeners() {
        val ports = MmParsers.ports("""
            udp   UNCONN 0      0          127.0.0.53%lo:53         0.0.0.0:*    users:(("systemd-resolve",pid=500,fd=13))
            udp   UNCONN 0      0                0.0.0.0:8443       0.0.0.0:*    users:(("sing-box",pid=900,fd=7))
            tcp   LISTEN 0      4096             0.0.0.0:22         0.0.0.0:*    users:(("sshd",pid=700,fd=3))
            tcp   LISTEN 0      4096           127.0.0.1:2053       0.0.0.0:*    users:(("x-ui",pid=800,fd=9))
            tcp   LISTEN 0      4096                [::]:22            [::]:*    users:(("sshd",pid=700,fd=4))
            tcp   LISTEN 0      511                    *:443              *:*
        """.trimIndent())
        val public = ports.filter { it.public }
        assertTrue(public.any { it.port == 22 && !it.udp && it.process == "sshd" })
        assertTrue(public.any { it.port == 8443 && it.udp && it.process == "sing-box" })
        assertTrue(public.any { it.port == 443 && it.process == "" })
        assertFalse(public.any { it.port == 2053 })
        assertFalse(public.any { it.port == 53 })
        assertEquals(2, ports.count { it.port == 22 })
    }

    @Test
    fun systemctlUnits() {
        val s = MmParsers.services("""
            cron.service                 loaded active running Regular background program processing daemon
            ssh.service                  loaded active running OpenBSD Secure Shell server
            ● x-ui.service               loaded failed failed  x-ui Service
            not-a-unit line
        """.trimIndent())
        assertEquals(listOf("cron.service", "ssh.service", "x-ui.service"), s.map { it.unit })
        assertEquals("OpenBSD Secure Shell server", s[1].description)
    }

    @Test
    fun ufwStatus() {
        val u = MmParsers.ufw("""
            Status: active
            Logging: on (low)
            Default: deny (incoming), allow (outgoing), disabled (routed)
            New profiles: skip

            To                         Action      From
            --                         ------      ----
            22/tcp                     ALLOW IN    Anywhere
            443                        ALLOW IN    Anywhere
            22/tcp (v6)                ALLOW IN    Anywhere (v6)
        """.trimIndent())
        assertTrue(u.installed); assertTrue(u.active)
        assertEquals(3, u.rules.size)
        assertTrue(u.defaults.startsWith("deny (incoming)"))
        val off = MmParsers.ufw("Status: inactive")
        assertTrue(off.installed); assertFalse(off.active)
        assertFalse(MmParsers.ufw("ufw: not installed").installed)
    }

    @Test
    fun wholeFactsOutput() {
        val out = """
            @@OS
            OSRELEASE
            @@UNAME
            Linux 6.8.0-49-generic x86_64
            @@HOSTNAME
            vps
            @@UPTIME
            93784.55 180000.00
            @@LOAD
            0.42 0.30 0.25 1/180 4242
            @@NPROC
            2
            @@MEM
            MemTotal: 1000000 kB
            MemAvailable: 250000 kB
            @@DISK
            Filesystem 1-blocks Used Available Capacity Mounted on
            /dev/sda1 100 40 60 40% /
            @@CPU1
            cpu 0 0 0 100 0 0 0 0
            @@NET1
            eth0: 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0
            @@CPU2
            cpu 50 0 0 150 0 0 0 0
            @@NET2
            eth0: 1000 0 0 0 0 0 0 0 2000 0 0 0 0 0 0 0
            @@PORTS
            tcp LISTEN 0 128 0.0.0.0:22 0.0.0.0:*
            @@SERVICES
            ssh.service loaded active running OpenBSD Secure Shell server
            @@FAILED
            @@UFW
            Status: inactive
            @@CC
            cubic
            @@QDISC
            fq_codel
            @@SWAP
            Filename Type Size Used Priority
            @@SUDO
            root
            @@SSHD
            port 22
            port 2222
            passwordauthentication yes
            @@REBOOT
            yes
            @@UPGRADES
            12;3
            @@END
        """.trimIndent().replace("OSRELEASE", osRelease)
        val f = MmParsers.facts(out)
        assertTrue(f.os.supportedUbuntu)
        assertEquals("x86_64", f.arch)
        assertEquals("amd64", f.debArch)
        assertEquals(93784L, f.uptimeSec)
        assertEquals(2, f.cpus)
        assertEquals(50, f.cpuPercent)
        assertEquals(75, f.mem.usedPercent)
        assertEquals(40, f.disk.usedPercent)
        assertEquals(1000L, f.net.single().rxPerSec)
        assertTrue(f.portInUse(22))
        assertFalse(f.portInUse(22, udp = true))
        assertEquals(1, f.services.size)
        assertTrue(f.failed.isEmpty())
        assertFalse(f.ufw.active)
        assertFalse(f.bbr)
        assertFalse(f.swapOn)
        assertEquals("root", f.privilege)
        assertEquals(listOf(22, 2222), f.sshPorts)
        assertEquals(true, f.passwordAuth)
        assertTrue(f.rebootRequired)
        assertEquals(12, f.upgrades)
        assertEquals(3, f.securityUpgrades)
        assertNull(MmParsers.facts("").upgrades)
    }
}
