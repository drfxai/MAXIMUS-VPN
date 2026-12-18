package com.drfxai.maximus.core.ipc

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.failure.Failure
import com.drfxai.maximus.core.verify.ExitInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The UI ↔ privileged helper protocol: one JSON object per line over a loopback TCP connection. Every request
 * carries the token the UI wrote to its own per-user control directory; the helper compares it in constant time and
 * answers nothing else to a request without it. The helper binds 127.0.0.1 only.
 */
@Serializable
enum class IpcOp {
    PING, STATUS, CONNECT, DISCONNECT, VERIFY, LOGS, INSTALL_TASK, REMOVE_TASK, SHUTDOWN,
    /** Install a downloaded update: the helper copies it to its own folder, re-checks the signed manifest, size,
     *  SHA-256 and Authenticode there, then starts the installer and exits ([UpdateInstallRequest]). */
    INSTALL_UPDATE,
    /** The downloadable engines and their state ([IpcResponse.engines]). */
    ENGINES,
    /** Install a downloaded engine ZIP against the pinned manifest ([EngineInstallRequest]). */
    INSTALL_ENGINE,
    /** Remove a downloaded engine ([EngineInstallRequest.id]). */
    REMOVE_ENGINE,
}

/** The UI downloaded and checked an update; the helper checks it again on its own copy before installing. */
@Serializable
data class UpdateInstallRequest(
    /** The downloaded installer (in the user's folder). */
    val path: String,
    /** windows-update.json as downloaded (base64, so its exact bytes reach the signature check) and its signature. */
    val manifestBase64: String,
    val signatureBase64: String,
    /** The release the manifest was found on, and the installer's file name. */
    val tag: String,
    val name: String,
)

@Serializable
data class EngineInstallRequest(val id: String, val path: String? = null)

/** A downloadable engine as the helper has it. */
@Serializable
data class EngineState(val id: String, val pinnedVersion: String?, val installedVersion: String?, val size: Long = 0, val asset: String? = null)

@Serializable
data class ConnectRequest(
    val smart: Boolean,
    /** The manual pick; null for Smart Connect. */
    val pick: Candidate? = null,
    /** Personal configs Smart Connect may use (or the picked one), with their sing-box outbound JSON. */
    val nodes: List<NodeSpec> = emptyList(),
    val includeNodesInSmart: Boolean = false,
    val killSwitch: Boolean = false,
    /** The candidate key that carried verified traffic last time (Smart Connect tries it first). */
    val verifiedHere: String? = null,
    /**
     * Test mode (the installed app's --selftest): start and verify the engine through its local proxy, but do not
     * bring up the system tunnel. Never set by the UI.
     */
    val engineCheckOnly: Boolean = false,
    /** Iranian sites direct, user rules, App Bypass, ping direct. */
    val routing: com.drfxai.maximus.core.routing.RoutingSettings = com.drfxai.maximus.core.routing.RoutingSettings(),
    /** Mobile/LAN Gateway port, or null when off (the default). */
    val gatewayPort: Int? = null,
    val gatewayUser: String? = null,
    val gatewayPass: String? = null,
    /** Psiphon / Shir o Khorshid exit country (ISO code), empty for any. */
    val psiphonRegion: String = "",
    /** Shir o Khorshid CDN edge IPs/CIDRs and SNI names (text as the user typed it). */
    val cdnEdgeIps: String = "",
    val cdnEdgeSni: String = "",
    /**
     * Aether's carrier: "auto" (HTTP/3 → HTTP/2 → HTTP/3 handshake via Psiphon → WireGuard) or one carrier key
     * ([com.drfxai.maximus.core.engine.AetherLaunch.MODES]).
     */
    val aetherMode: String = "auto",
    /** Real-path preflight (YouTube generate_204 + one more through the tunnel) before Connected. */
    val preflight: Boolean = true,
    val mode: ConnectionMode = ConnectionMode.TUN,
    /**
     * System Proxy mode's loopback port (Settings > Connection), or null for a free port each Connect (the default).
     * See [com.drfxai.maximus.core.net.LocalProxyPort].
     */
    val localProxyPort: Int? = null,
    /** Unlock mode (mode = DNS_UNLOCK): the servers to answer from, best first, and query shaping. */
    val unlock: UnlockRequest? = null,
    /**
     * TUN mode only (the elevated helper): sing-box `tls.spoof` with this allowed name on a directly dialled personal
     * config ([com.drfxai.maximus.core.singbox.TlsSpoof.SNIS]); null (the default) leaves it off.
     */
    val tlsSpoof: String? = null,
    /**
     * Candidate keys Smart Connect tries last: the stall watchdog found them carrying no data mid-session
     * ([com.example.vpn.smart.StallWatch]); set by the helper itself on its reconnect, never by the UI.
     */
    val avoid: List<String> = emptyList(),
)

/** The Unlock DNS servers the helper's loopback forwarder asks, in order (the UI's ranked pick first). */
@Serializable
data class UnlockRequest(val servers: List<UnlockServer>, val shaping: Boolean = false)

@Serializable
data class UnlockServer(val ip: String, val tcp: Boolean = false, val shape: com.drfxai.maximus.core.unlock.QueryShape? = null)

/** How system traffic reaches the tunnel. */
@Serializable
enum class ConnectionMode { TUN, SYSTEM_PROXY, DNS_UNLOCK }

@Serializable
data class NodeSpec(
    val id: String,
    val name: String,
    val outbound: String,
    val endpoint: Boolean,
    val cdnTransport: Boolean = false,
    val lastTestOk: Boolean? = null,
    val lastLatencyMs: Long? = null,
    /** Phase 3: the user's own personal server; Smart Connect may use it even when other configs are left out. */
    val personal: Boolean = false,
    /** For a personal server: whether its path needs Cloudflare directly (replaces [cdnTransport] for the cf=0 rule). */
    val personalNeedsCloudflare: Boolean = false,
    /** Rides UDP (WireGuard, Hysteria2, TUIC, QUIC transport); see [com.drfxai.maximus.core.link.NodeTransport]. */
    val needsUdp: Boolean = false,
)

@Serializable
enum class TunnelState { IDLE, CONNECTING, CONNECTED, KILL_SWITCH, FAILED, DISCONNECTING }

@Serializable
data class Attempt(val candidate: String, val label: String, val ok: Boolean, val seconds: Long, val failure: Failure? = null)

/** One planned Smart Connect attempt (candidate key and its label), in the order the helper will try them. */
@Serializable
data class PlanStep(val candidate: String, val label: String)

@Serializable
data class HelperStatus(
    val state: TunnelState = TunnelState.IDLE,
    val current: String? = null,
    val currentLabel: String? = null,
    val exit: ExitInfo? = null,
    val failure: Failure? = null,
    val attempts: List<Attempt> = emptyList(),
    val cloudflare: CloudflareState? = null,
    val connectedSinceMs: Long? = null,
    val helperVersion: String = "",
    val message: String = "",
    /** Live totals from sing-box's stats API (bytes), and the LAN gateway address when it is on. */
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val gatewayAddress: String? = null,
    val mode: ConnectionMode = ConnectionMode.TUN,
    /** System Proxy mode: the loopback port Windows' proxy settings point at. */
    val localProxyPort: Int? = null,
    /** This session is Smart Connect (it may move between candidates), and the order it planned (Smart Connect sheet). */
    val smart: Boolean = false,
    val plan: List<PlanStep> = emptyList(),
    /** Unlock mode: the server answering now, its last round trip, and the Home badges (service -> reachable, null = checking). */
    val unlockServer: String? = null,
    val unlockMs: Long? = null,
    val unlockServices: Map<String, Boolean?> = emptyMap(),
    /** What the network classifier measured before this session planned (key=value summary, no addresses). */
    val network: String? = null,
    /**
     * "Connected via": which variant of the connection reached verified (a Psiphon ladder rung such as region DE over
     * TCP only or CDN-fronted meek, a chain's hops); null for a connection that ran as saved.
     */
    val via: String? = null,
    /**
     * The exit country the connection claims (ISO code): the personal config's name (flag, code or country name) or the
     * Psiphon region chosen in settings; null when it claims none. The UI compares it with the measured exit (ExitTruth).
     */
    val claimedCountry: String? = null,
    /**
     * The TLS key exchange (IANA group id, e.g. 4588 = X25519MLKEM768) the running MASQUE (usque) handshakes negotiated,
     * as usque reported it ([PostQuantum.aggregate]); null before any handshake, when not connected, or for other
     * engines. The Home post-quantum badge reads only this ([PostQuantum.badgeVisible]).
     */
    val keyExchangeGroup: Int? = null,
)

@Serializable
data class IpcRequest(val token: String, val op: IpcOp, val connect: ConnectRequest? = null,
                      val update: UpdateInstallRequest? = null, val engine: EngineInstallRequest? = null)

@Serializable
data class IpcResponse(val ok: Boolean, val error: String? = null, val status: HelperStatus? = null, val logs: List<String>? = null,
                       val engines: List<EngineState>? = null)

object IpcCodec {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    const val MAX_LINE = 1 shl 20

    fun newToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun tokenMatches(expected: String, given: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), given.toByteArray(Charsets.UTF_8))

    fun readLine(reader: BufferedReader): String? {
        val sb = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString()
            sb.append(c.toChar())
            if (sb.length > MAX_LINE) throw IOException("IPC line too long")
        }
    }
}

class IpcServer(
    private val token: String,
    private val handler: (IpcRequest) -> IpcResponse,
    port: Int = 0,
) : AutoCloseable {
    init { require(token.length >= 32) { "token too short" } }
    private val server = ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 16) }
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "ipc").apply { isDaemon = true } }
    private val running = AtomicBoolean(true)
    val port: Int get() = server.localPort

    fun start(): IpcServer {
        Thread({
            while (running.get()) {
                val s = try { server.accept() } catch (e: SocketException) { break }
                pool.execute { serve(s) }
            }
        }, "ipc-accept").apply { isDaemon = true }.start()
        return this
    }

    private fun serve(socket: Socket): Unit = socket.use { s ->
        s.soTimeout = 30_000
        if (!s.inetAddress.isLoopbackAddress) return@use
        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
        while (true) {
            val line = try { IpcCodec.readLine(reader) } catch (e: IOException) { null } ?: return@use
            val response = try {
                val req = IpcCodec.json.decodeFromString(IpcRequest.serializer(), line)
                if (!IpcCodec.tokenMatches(token, req.token)) {
                    writer.write(IpcCodec.json.encodeToString(IpcResponse.serializer(), IpcResponse(false, "unauthorized")) + "\n"); writer.flush()
                    return@use
                }
                handler(req)
            } catch (e: Exception) {
                IpcResponse(false, "bad request")
            }
            writer.write(IpcCodec.json.encodeToString(IpcResponse.serializer(), response) + "\n")
            writer.flush()
        }
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        pool.shutdownNow()
    }
}

class IpcClient(private val port: Int, private val token: String, private val timeoutMs: Int = 10_000) {
    fun call(op: IpcOp, connect: ConnectRequest? = null): IpcResponse = call(op, connect, null, null, timeoutMs)

    /** As [call], with the update / engine payloads and a longer answer timeout (an engine unpack checks every file). */
    fun call(op: IpcOp, connect: ConnectRequest?, update: UpdateInstallRequest?, engine: EngineInstallRequest?, answerTimeoutMs: Int): IpcResponse {
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeoutMs)
            s.soTimeout = answerTimeoutMs
            val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
            writer.write(IpcCodec.json.encodeToString(IpcRequest.serializer(), IpcRequest(token, op, connect, update, engine)) + "\n")
            writer.flush()
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val line = IpcCodec.readLine(reader) ?: throw IOException("helper closed the connection")
            return IpcCodec.json.decodeFromString(IpcResponse.serializer(), line)
        }
    }
}
