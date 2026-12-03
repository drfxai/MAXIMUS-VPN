package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.core.smart.NetworkKey
import com.drfxai.maximus.core.smart.NetworkMemory
import java.io.File
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * Identifies the network the PC is on now, for per-network memory (Psiphon regions, Smart Connect winners). It reads,
 * locally: the adapter of the default route (found by "connecting" a UDP socket, which sends nothing), its hardware
 * address and subnet, and on Wi-Fi the network name from `netsh wlan show interfaces`. None of these is stored or
 * logged; only [NetworkKey.of] of them is. Null when no physical network is found (or only the tunnel's adapter).
 */
object NetworkIdentity {
    fun parts(): List<String>? = runCatching {
        val local = DatagramSocket().use { s -> s.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)), 53)); s.localAddress }
        if (local == null || local.isAnyLocalAddress || local.isLoopbackAddress) return null
        val nic = NetworkInterface.getByInetAddress(local) ?: return null
        val name = (nic.displayName ?: nic.name).lowercase()
        // The tunnel's own adapter (wintun / sing-box) is not a network.
        if ("wintun" in name || "sing-box" in name || "maximus" in name) return null
        val mac = nic.hardwareAddress?.joinToString(":") { "%02x".format(it) }
        val subnet = nic.interfaceAddresses.firstOrNull { it.address == local }?.let { ia -> subnetOf(local, ia.networkPrefixLength.toInt()) }
        listOfNotNull(mac, subnet, wifiName())
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    internal fun subnetOf(a: InetAddress, prefix: Int): String? {
        if (a !is Inet4Address || prefix !in 0..32) return null
        val v = a.address.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
        val mask = if (prefix == 0) 0L else (0xffffffffL shl (32 - prefix)) and 0xffffffffL
        val n = v and mask
        return "${n shr 24 and 0xff}.${n shr 16 and 0xff}.${n shr 8 and 0xff}.${n and 0xff}/$prefix"
    }

    /** The connected Wi-Fi network's name (Windows only), or null. */
    private fun wifiName(): String? {
        if (!System.getProperty("os.name", "").lowercase().contains("windows")) return null
        return runCatching {
            val p = ProcessBuilder("netsh", "wlan", "show", "interfaces").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(4, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
            parseSsid(text)
        }.getOrNull()
    }

    /** The "SSID : name" line of netsh output (not "BSSID"). Pure. */
    internal fun parseSsid(netsh: String): String? = netsh.lineSequence().map { it.trim() }
        .firstOrNull { it.startsWith("SSID") && !it.startsWith("BSSID") && it.contains(':') }
        ?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }
}

/** The per-network memory file (atomic writes). The helper and System Proxy mode each keep one next to their run folder. */
class NetworkMemoryFile(private val file: File, private val identity: () -> List<String>? = NetworkIdentity::parts) {
    @Synchronized fun load(): NetworkMemory = NetworkMemory.parse(runCatching { file.readText() }.getOrNull())

    @Synchronized fun update(change: (NetworkMemory) -> NetworkMemory) {
        val next = change(load().salted())
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(NetworkMemory.render(next))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }

    /** The current network's key (a salt is created and saved on first use); null when no network identifies itself. */
    fun currentKey(): String? {
        val parts = identity() ?: return null
        var salt = load().salt
        if (salt.isEmpty()) { update { it }; salt = load().salt }
        return NetworkKey.of(salt, parts)
    }
}
