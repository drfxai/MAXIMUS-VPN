package com.example.panels.servers.tunnel

/**
 * BackPack (https://github.com/AminMGMT/BackPack, AGPL-3.0, by AminMGMT) as a second engine of Maximus
 * Tunnel. It runs BackPack's reverse engine: the Iran server is BackPack's "server" (it listens on the
 * tunnel port and exposes the forwarded ports), the server abroad is BackPack's "client" (it dials the
 * Iran server with the shared token and delivers each connection to a service on itself). The app writes
 * BackPack's own TOML file and systemd unit, exactly in the layout BackPack's menu uses (/etc/backpack,
 * backpack-<name>.service), so `sudo backpack` on either server still sees and manages the tunnel.
 */
enum class BackPackTransport(val id: String, val title: String, val udp: Boolean) {
    TCP("tcp", "TCP", false),
    TCPMUX("tcpmux", "TCP Mux", false),
    STEALTH("stealth", "TCP + Stealth", false),
    WSMUX("wsmux", "WS Mux", false),
    KCP("kcp", "UDP + KCP + FEC", true);

    /** Multiplexes over smux (BackPack's IsMux). */
    val mux: Boolean get() = this == TCPMUX || this == WSMUX || this == KCP
    /** Runs BackPack's plain engine, whose defaults are its Turbo preset (BackPack's onPlainEngine). */
    val plain: Boolean get() = this == TCP || this == TCPMUX || this == WSMUX
    /** Takes `peer_auth = "required"` (BackPack's SupportsPeerAuth): the token never crosses the wire. */
    val peerAuth: Boolean get() = plain

    companion object {
        val DEFAULT = TCPMUX
        fun byId(id: String?): BackPackTransport? = entries.firstOrNull { it.id == id }
    }
}

enum class BackPackPreset(val id: String, val title: String) {
    BALANCE("balance", "Balance"), TURBO("turbo", "Turbo"), AGGRESSIVE("aggressive", "Aggressive");

    companion object {
        val DEFAULT = TURBO
        fun byId(id: String?): BackPackPreset? = entries.firstOrNull { it.id == id }
    }
}

/**
 * MAIN carries traffic on its own (the phone connects to a forwarded port on the Iran server and lands on
 * the same service abroad); BACKUP is a standby reverse link on its own tunnel port next to an existing
 * tunnel, so a blocked main link still leaves a way through. Each is one BackPack tunnel per server pair.
 */
enum class BackPackRole(val id: String, val toolId: String, val tunnelName: String) {
    MAIN("main", "backpack-main", "maximus-bp"),
    BACKUP("backup", "backpack-backup", "maximus-bp-backup");

    val unit: String get() = "backpack-$tunnelName"

    companion object {
        fun byId(id: String?): BackPackRole? = entries.firstOrNull { it.id == id }
        fun byTool(toolId: String?): BackPackRole? = entries.firstOrNull { it.toolId == toolId }
        val TOOL_IDS: Set<String> get() = entries.map { it.toolId }.toSet()
    }
}

/** One forwarded port: what arrives on the Iran server's [listen] goes to 127.0.0.1:[target] on the server abroad. */
data class BackPackPort(val listen: Int, val target: Int) {
    /** BackPack's `ports` entry. */
    val mapping: String get() = "$listen=127.0.0.1:$target"

    override fun toString(): String = if (listen == target) "$listen" else "$listen=$target"

    companion object {
        private val LINE = Regex("^(\\d{1,5})(?:\\s*[=:>]\\s*(\\d{1,5}))?$")

        /** `443` (same port on both) or `8443=443` (Iran port = port abroad); null when it does not read. */
        fun parse(text: String): BackPackPort? {
            val m = LINE.matchEntire(text.trim()) ?: return null
            val listen = m.groupValues[1].toInt()
            val target = m.groupValues[2].ifEmpty { m.groupValues[1] }.toInt()
            if (listen !in 1..65535 || target !in 1..65535) return null
            return BackPackPort(listen, target)
        }

        /** Several ports separated by commas, spaces or new lines; throws on the first that does not read. */
        fun parseUser(text: String): List<BackPackPort> = text.split(',', ';', '\n', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            .map { requireNotNull(parse(it)) { "Cannot read the port \"$it\" (use 443 or 8443=443)" } }

        fun format(list: List<BackPackPort>): String = list.joinToString(",")
    }
}

/** One BackPack tunnel between a server pair, stored on both servers as the [BackPackRole.toolId] tool. */
data class BackPackSpec(
    val iranId: String,
    val abroadId: String,
    val role: BackPackRole,
    val transport: BackPackTransport,
    val preset: BackPackPreset,
    /** Shared secret, made on the phone ([TunnelRandom.hex]). */
    val token: String,
    /** Where the Iran server listens for the server abroad (TCP, or UDP for KCP). */
    val tunnelPort: Int,
    val ports: List<BackPackPort>,
    val createdAt: Long = System.currentTimeMillis()
) {
    val name: String get() = role.tunnelName

    fun toSettings(side: String): Map<String, String> = mapOf(
        TunnelSpec.K_ROLE to side,
        "iranId" to iranId, "abroadId" to abroadId,
        "bpRole" to role.id, "transport" to transport.id, "preset" to preset.id,
        "token" to token, "tunnelPort" to tunnelPort.toString(),
        "ports" to BackPackPort.format(ports), "version" to BackPackScripts.VERSION,
        "createdAt" to createdAt.toString()
    )

    companion object {
        fun fromSettings(s: Map<String, String>): BackPackSpec? = runCatching {
            BackPackSpec(
                iranId = s.getValue("iranId"), abroadId = s.getValue("abroadId"),
                role = BackPackRole.byId(s["bpRole"])!!,
                transport = BackPackTransport.byId(s["transport"])!!,
                preset = BackPackPreset.byId(s["preset"]) ?: BackPackPreset.DEFAULT,
                token = s.getValue("token"), tunnelPort = s.getValue("tunnelPort").toInt(),
                ports = s["ports"].orEmpty().split(',').mapNotNull { BackPackPort.parse(it) },
                createdAt = s["createdAt"]?.toLongOrNull() ?: 0L
            )
        }.getOrNull()
    }
}

/**
 * The tuning a BackPack preset writes, taken from BackPack v2.2.0's tunnelspec.ApplyPreset,
 * applyPlainPreset and ApplyKCPPreset (internal/manage/tunnelspec/preset.go), so a tunnel set up here
 * carries the same numbers BackPack's own menu would write for that preset and transport.
 */
data class BackPackTuning(
    val keepAlive: Int, val heartbeat: Int, val channelSize: Int,
    val pool: Int, val aggressivePool: Boolean, val sockBuf: Int,
    val muxCon: Int, val muxVersion: Int, val muxFrame: Int, val muxRecv: Int, val muxStream: Int,
    val dialTimeout: Int = 0, val retryInterval: Int = 0,
    val kcpWindow: Int = 0, val kcpData: Int = 0, val kcpParity: Int = 0
) {
    companion object {
        private const val MB = 1024 * 1024

        fun of(t: BackPackTransport, p: BackPackPreset): BackPackTuning {
            var r = when (p) {
                BackPackPreset.BALANCE -> BackPackTuning(75, 40, 2048, 4, false, 4 * MB, 4, 2, 32768, 4 * MB, 256 * 1024)
                BackPackPreset.TURBO -> BackPackTuning(75, 40, 4096, 8, false, 8 * MB, 8, 2, 32768, 16 * MB, 2 * MB)
                BackPackPreset.AGGRESSIVE -> BackPackTuning(60, 25, 8192, 16, true, 32 * MB, 16, 2, 65535, 32 * MB, 16 * MB)
            }
            // A transport without mux spends one pool connection per user connection.
            if (!t.mux) r = when (p) {
                BackPackPreset.TURBO -> r.copy(pool = 16)
                BackPackPreset.AGGRESSIVE -> r.copy(pool = 32)
                BackPackPreset.BALANCE -> r
            }
            if (t.plain) {
                // The plain engine's own defaults are Turbo; the other two move from there.
                r = r.copy(keepAlive = 75, heartbeat = 40, channelSize = 2048, pool = 8, aggressivePool = false,
                    dialTimeout = 10, retryInterval = 3, sockBuf = 0, muxCon = 8, muxVersion = 2, muxFrame = 32768,
                    muxStream = 2 * MB, muxRecv = 8 * 2 * MB)
                r = when (p) {
                    BackPackPreset.BALANCE -> r.copy(pool = if (t.mux) r.pool else 4, channelSize = 1024)
                    BackPackPreset.AGGRESSIVE -> r.copy(pool = 32, aggressivePool = true, heartbeat = 20, channelSize = 4096, muxCon = 4)
                    BackPackPreset.TURBO -> r
                }
            }
            if (t == BackPackTransport.KCP) r = when (p) {
                BackPackPreset.BALANCE -> r.copy(kcpWindow = 512, kcpData = 10, kcpParity = 2)
                BackPackPreset.TURBO -> r.copy(kcpWindow = 1024, kcpData = 10, kcpParity = 3)
                BackPackPreset.AGGRESSIVE -> r.copy(kcpWindow = 2048, kcpData = 10, kcpParity = 4)
            }
            return r
        }
    }
}

/** BackPack's TOML for both ends, in the key order and form of BackPack's own Spec.Render. */
object BackPackConfigs {
    private fun header(spec: BackPackSpec) =
        "# Written by MAXIMUS VPN (Maximus Tunnel, BackPack ${BackPackScripts.VERSION}); manage it from the app.\n# name = \"${spec.name}\"\n\n"

    private fun StringBuilder.common(spec: BackPackSpec, t: BackPackTuning) {
        // Without it BackPack runs `sysctl -w` on eleven machine-wide keys (socket buffer defaults of 16 MB,
        // somaxconn, tcp_fin_timeout, ...) at every start, overwriting the tuning Hiddify, Maximus Tunnel or
        // the user already set on the server. The unit's LimitNOFILE already covers the file limit it skips.
        append("skip_optz = true\n")
        if (t.sockBuf > 0) { append("so_rcvbuf = ${t.sockBuf}\n"); append("so_sndbuf = ${t.sockBuf}\n") }
        if (spec.transport == BackPackTransport.KCP) {
            append("kcp_mtu = 1250\n"); append("kcp_interval = 10\n"); append("kcp_resend = 2\n")
            append("kcp_nodelay = 1\n"); append("kcp_nocongestion = 1\n")
            append("kcp_sndwnd = ${t.kcpWindow}\n"); append("kcp_rcvwnd = ${t.kcpWindow}\n")
            append("kcp_acknodelay = true\n")
            append("kcp_datashards = ${t.kcpData}\n"); append("kcp_parityshards = ${t.kcpParity}\n")
        }
    }

    private fun StringBuilder.mux(t: BackPackTuning, key: String) {
        append("$key = ${t.muxCon}\n"); append("mux_version = ${t.muxVersion}\n")
        append("mux_framesize = ${t.muxFrame}\n"); append("mux_recievebuffer = ${t.muxRecv}\n")
        append("mux_streambuffer = ${t.muxStream}\n")
    }

    /** The Iran server's `[server]` file. */
    fun server(spec: BackPackSpec): String {
        val t = BackPackTuning.of(spec.transport, spec.preset)
        return buildString {
            append(header(spec))
            append("[server]\n")
            append("bind_addr = \"0.0.0.0:${spec.tunnelPort}\"\n")
            append("transport = \"${spec.transport.id}\"\n")
            append("preset = \"${spec.preset.id}\"\n")
            append("token = \"${spec.token}\"\n")
            if (spec.transport.peerAuth) append("peer_auth = \"required\"\n")
            append("channel_size = ${t.channelSize}\n")
            append("keepalive_period = ${t.keepAlive}\n")
            append("nodelay = true\n")
            append("heartbeat = ${t.heartbeat}\n")
            append("log_level = \"info\"\n")
            common(spec, t)
            append("accept_udp = false\n")
            append("port_protocol = \"tcp\"\n")
            if (spec.transport.mux) mux(t, "mux_con")
            // PROXY protocol stays off: the services abroad do not expect its header.
            append("proxy_protocol = false\n")
            append("sniffer = false\n")
            append("ports = [\n")
            spec.ports.forEach { append("    \"${it.mapping}\",\n") }
            append("]\n")
        }
    }

    /** The server abroad's `[client]` file; it dials [iranHost]. */
    fun client(spec: BackPackSpec, iranHost: String): String {
        val t = BackPackTuning.of(spec.transport, spec.preset)
        val host = if (iranHost.contains(':')) "[$iranHost]" else iranHost
        return buildString {
            append(header(spec))
            append("[client]\n")
            append("remote_addr = \"$host:${spec.tunnelPort}\"\n")
            append("transport = \"${spec.transport.id}\"\n")
            append("preset = \"${spec.preset.id}\"\n")
            append("token = \"${spec.token}\"\n")
            if (spec.transport.peerAuth) append("peer_auth = \"required\"\n")
            append("connection_pool = ${t.pool}\n")
            append("aggressive_pool = ${t.aggressivePool}\n")
            append("keepalive_period = ${t.keepAlive}\n")
            append("nodelay = true\n")
            if (t.retryInterval != 0) append("retry_interval = ${t.retryInterval}\n")
            if (t.dialTimeout != 0) append("dial_timeout = ${t.dialTimeout}\n")
            append("log_level = \"info\"\n")
            common(spec, t)
            if (spec.transport.mux) mux(t, "mux_session")
            append("sniffer = false\n")
        }
    }

    /** BackPack's own unit (core.UnitFor), byte for byte, so its menu never rewrites it. */
    fun unit(name: String): String = """
        [Unit]
        Description=Backpack Tunnel ($name)
        After=network.target

        [Service]
        Type=simple
        ExecStart=${BackPackScripts.BIN} -c ${BackPackScripts.CONF_DIR}/$name.toml
        Restart=always
        RestartSec=3
        LimitNOFILE=1048576

        [Install]
        WantedBy=multi-user.target
    """.trimIndent() + "\n"
}

/** What the status check read on the Iran server. */
data class BackPackStatus(
    /** systemd says the unit is running. */
    val active: Boolean,
    /** BackPack's own verdict (`backpack tunnel status`): online when the server abroad holds its control channel. */
    val state: String,
    val peer: String = "",
    val checkedAt: Long = System.currentTimeMillis()
) {
    val online: Boolean get() = active && state == "online"

    companion object {
        fun fromResults(r: Map<String, String>): BackPackStatus =
            BackPackStatus(active = r["ACTIVE"] == "yes", state = r["STATE"].orEmpty().ifBlank { "unknown" }, peer = r["PEER"].orEmpty())
    }
}
