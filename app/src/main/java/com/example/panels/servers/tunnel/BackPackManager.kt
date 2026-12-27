package com.example.panels.servers.tunnel

import com.example.panels.servers.ActionProgress
import com.example.panels.servers.InstalledTool
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.RemoteShell
import com.example.panels.servers.ScriptProgress
import com.example.panels.servers.ServerFacts
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerRandom
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.SshShell
import com.example.panels.servers.ToolScript
import com.example.panels.servers.ToolScripts
import java.security.MessageDigest

/** What a BackPack setup left behind: both servers with the tunnel recorded, and the first status read. */
data class BackPackOutcome(val iran: ManagedServer, val abroad: ManagedServer, val spec: BackPackSpec, val status: BackPackStatus?)

/**
 * Sets up and manages BackPack tunnels (see [BackPackSpec]) over pinned SSH. The Iran side is set up
 * first, because the server abroad dials it; a first setup that fails abroad removes the Iran side again.
 * Blocking: call it off the main thread. [fetchProgram] downloads a release archive on the phone for a
 * server that cannot reach GitHub; its SHA-256 is checked before it is sent.
 */
class BackPackManager(
    private val connect: (ManagedServer) -> RemoteShell = { SshShell.open(it) },
    private val fetchProgram: (String) -> ByteArray? = { null }
) {
    val steps = listOf("Check both servers", "Set up the Iran server", "Set up the server abroad", "Check the link")

    private fun run(shell: RemoteShell, script: ToolScript, progress: ActionProgress?, timeoutMs: Long = 10 * 60_000L): Map<String, String> {
        val reader = ScriptProgress(onStep = {}, onLog = { progress?.log(it) })
        val result = shell.run(script.text, timeoutMs) { reader.line(it) }
        if (result.exitCode != 0) {
            val tail = result.output.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("##") }.toList().takeLast(2).joinToString(" · ")
            throw TunnelScriptException(result.exitCode, tail.ifBlank { "The server reported an error (exit ${result.exitCode})" }.take(220))
        }
        return reader.results
    }

    private fun facts(shell: RemoteShell) = ServerFacts.parse(shell.run(ServerFacts.SCRIPT, 60_000L).output)

    /**
     * A new tunnel (or an update of [previous], which keeps its token) for [iran] and [abroad] from the
     * user's choices. [tunnelPort] null picks a free port; [ports] empty forwards [defaultTargets].
     */
    fun plan(
        iran: ManagedServer, abroad: ManagedServer, role: BackPackRole, transport: BackPackTransport, preset: BackPackPreset,
        tunnelPort: Int?, ports: List<BackPackPort>, previous: BackPackSpec? = null,
        proxyProtocol: Boolean = previous?.proxyProtocol ?: false
    ): BackPackSpec {
        require(iran.location == ServerLocation.IRAN && abroad.location == ServerLocation.ABROAD) { "Pick one server in Iran and one abroad" }
        val busy = iranBusy(iran, role, previous)
        val port = tunnelPort ?: previous?.tunnelPort ?: ServerRandom.port(busy)
        val forwards = ports.ifEmpty { defaultPorts(iran, abroad, role, previous, port) }
        // The Maximus Tunnel exit abroad, when this pair has one: this link forwards a port to it for the
        // phone profile and (BACKUP) the balancer's failover. PROXY protocol would put a header in front of
        // REALITY, which the exit does not read, so with it on the link carries only the user's ports.
        val exit = exitTargetOf(iran, abroad)
        val exitPort = if (exit > 0 && !proxyProtocol) previous?.exitPort?.takeIf { it > 0 }
            ?: ServerRandom.port(busy + port + forwards.map { it.listen }) else 0
        return BackPackSpec(
            iranId = iran.id, abroadId = abroad.id, role = role, transport = transport, preset = preset,
            token = previous?.token ?: TunnelRandom.hex(16),
            tunnelPort = port, ports = forwards,
            createdAt = previous?.createdAt ?: System.currentTimeMillis(),
            exitPort = exitPort, exitTarget = if (exitPort > 0) exit else 0,
            proxyProtocol = proxyProtocol
        ).also { validatePorts(it, busy) }
    }

    /** The loopback port of the Maximus Tunnel's BackPack exit on [abroad] for this pair; 0 when there is none. */
    fun exitTargetOf(iran: ManagedServer, abroad: ManagedServer): Int =
        iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.let { TunnelSpec.fromSettings(it.settings) }
            ?.takeIf { it.abroadId == abroad.id && it.bpFailover && it.bpExitPort > 0 }?.bpExitPort ?: 0

    /** Validates [spec] and that none of its Iran ports is taken by anything but itself. */
    fun validatePorts(spec: BackPackSpec, busy: Set<Int>) {
        BackPackScripts.validate(spec)
        require(spec.tunnelPort !in busy) { "Port ${spec.tunnelPort} is already used on the Iran server; pick another tunnel port" }
        spec.allPorts.firstOrNull { it.listen in busy }?.let { error("Port ${it.listen} is already used on the Iran server; map it to another port (e.g. ${it.listen + 10000}=${it.target})") }
    }

    /** Ports already taken on the Iran server, without the ones [previous] itself listens on. */
    fun iranBusy(iran: ManagedServer, role: BackPackRole, previous: BackPackSpec?): Set<Int> {
        val f = iran.facts
        val own = previous?.let { setOf(it.tunnelPort) + it.allPorts.map { p -> p.listen } }.orEmpty()
        val listening = (f?.tcpPorts.orEmpty() + f?.udpPorts.orEmpty()) - own
        // The other BackPack tunnel and Maximus Tunnel on this server keep their ports even when not listening right now.
        val others = BackPackRole.entries.filter { it != role }.mapNotNull { r ->
            iran.tool(r.toolId)?.let { BackPackSpec.fromSettings(it.settings) }
        }.flatMap { listOf(it.tunnelPort) + it.allPorts.map { p -> p.listen } }
        val maximus = iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.let { TunnelSpec.fromSettings(it.settings) }?.let { ownPorts(it) }.orEmpty()
        return listening + others + maximus + setOf(22, iran.sshPort)
    }

    /**
     * The services abroad to forward by default: every public TCP port the server abroad listens on, without SSH,
     * DNS, panels' admin ports and Maximus Tunnel's own ports, at most [BackPackScripts.MAX_PORTS].
     */
    fun defaultTargets(abroad: ManagedServer): List<Int> {
        val f = abroad.facts ?: return emptyList()
        val panels = abroad.tools.filter { it.id == ServerToolCatalog.XUI || it.id == ServerToolCatalog.HIDDIFY }.mapNotNull { it.port }
        val maximus = abroad.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.let { TunnelSpec.fromSettings(it.settings) }?.let { ownPorts(it) }.orEmpty()
        val skip = setOf(22, 25, 53, 111, abroad.sshPort) + panels + maximus
        // Public listeners only when the inspection knows them: loopback ports are internal (APIs, helpers).
        return (f.publicTcpPorts ?: f.tcpPorts).filter { it in 1..65535 && it !in skip }.sorted().take(BackPackScripts.MAX_PORTS)
    }

    /** [defaultTargets] mapped to the same port on the Iran server where it is free, else to a free random port. */
    fun defaultPorts(iran: ManagedServer, abroad: ManagedServer, role: BackPackRole, previous: BackPackSpec?, tunnelPort: Int): List<BackPackPort> {
        val taken = iranBusy(iran, role, previous).toMutableSet().apply { add(tunnelPort) }
        return defaultTargets(abroad).map { target ->
            val listen = if (target !in taken) target else ServerRandom.port(taken)
            taken += listen
            BackPackPort(listen, target)
        }
    }

    /** Sets up both sides: Iran (server) first, then abroad (client), then reads the status. */
    fun install(iranServer: ManagedServer, abroadServer: ManagedServer, planned: BackPackSpec, progress: ActionProgress): BackPackOutcome {
        progress.step(1)
        val previous = iranServer.tool(planned.role.toolId)?.let { BackPackSpec.fromSettings(it.settings) }
        val (iranFacts, abroadFacts) = connect(iranServer).use { facts(it) } to connect(abroadServer).use { facts(it) }
        iranFacts.blocker()?.let { error("Iran server: $it") }
        abroadFacts.blocker()?.let { error("Server abroad: $it") }
        val iranArch = iranFacts.goArch!!
        val abroadArch = abroadFacts.goArch!!
        val iran = iranServer.copy(facts = iranFacts, checkedAt = System.currentTimeMillis())
        val abroad = abroadServer.copy(facts = abroadFacts, checkedAt = System.currentTimeMillis())
        validatePorts(planned, iranBusy(iran, planned.role, previous))
        val spec = planned

        progress.step(2)
        progress.log("Iran server: ${iran.host} (BackPack ${spec.transport.title}, ${spec.preset.title}, tunnel port ${spec.tunnelPort})")
        connect(iran).use { shell ->
            try {
                run(shell, BackPackScripts.iranInstall(spec, iranArch), progress)
            } catch (e: TunnelScriptException) {
                if (e.exitCode != ToolScripts.EXIT_DOWNLOAD) throw e
                progress.log("The Iran server cannot download BackPack from GitHub; sending the verified release from this phone")
                relay(shell, iranArch, abroad, progress)
                run(shell, BackPackScripts.iranInstall(spec, iranArch), progress)
            }
        }

        progress.step(3)
        progress.log("Server abroad: ${abroad.host}")
        try {
            connect(abroad).use { shell ->
                try {
                    run(shell, BackPackScripts.abroadInstall(spec, abroadArch, iran.host), progress)
                } catch (e: TunnelScriptException) {
                    if (e.exitCode != ToolScripts.EXIT_DOWNLOAD) throw e
                    progress.log("The server abroad cannot download BackPack from GitHub; sending the verified release from this phone")
                    relay(shell, abroadArch, iran, progress)
                    run(shell, BackPackScripts.abroadInstall(spec, abroadArch, iran.host), progress)
                }
            }
        } catch (e: Exception) {
            if (previous == null) {
                progress.log("Removing the Iran side again")
                runCatching { connect(iran).use { run(it, BackPackScripts.uninstall(spec.role), progress) } }.exceptionOrNull()?.let(e::addSuppressed)
            }
            throw e
        }

        progress.step(4)
        var status: BackPackStatus? = null
        for (attempt in 1..VERIFY_ATTEMPTS) {
            Thread.sleep(VERIFY_WAIT_MS)
            status = runCatching { status(iran, spec.role) }.onFailure { progress.log("Could not read the status: ${it.message.orEmpty().take(160)}") }.getOrNull()
            if (status?.online == true) break
        }
        val read = status
        progress.log(when {
            read == null -> "The link could not be verified"
            read.online -> "The server abroad is linked" + (read.peer.takeIf { it.isNotBlank() }?.let { " from $it" } ?: "")
            read.active -> "BackPack runs on the Iran server, but the server abroad is not linked yet (${read.state})"
            else -> "BackPack is not running on the Iran server"
        })
        val now = System.currentTimeMillis()
        val iranTool = InstalledTool(spec.role.toolId, port = spec.tunnelPort, settings = spec.toSettings(TunnelSpec.ROLE_IRAN))
        val abroadTool = InstalledTool(spec.role.toolId, port = null, settings = spec.toSettings(TunnelSpec.ROLE_ABROAD))
        return BackPackOutcome(iran.withTool(iranTool).copy(checkedAt = now), abroad.withTool(abroadTool).copy(checkedAt = now), spec, status)
    }

    /**
     * Sends the verified archive to [target]'s staging folder: downloaded on this phone, or else by
     * [other] (the server that reached GitHub). The SHA-256 is checked here and again on the server.
     */
    private fun relay(target: RemoteShell, arch: String, other: ManagedServer, progress: ActionProgress) {
        val name = BackPackScripts.archive(arch)
        val expected = BackPackScripts.sha(arch)
        fun ok(b: ByteArray?) = b != null && sha256(b) == expected
        var data = runCatching { fetchProgram(name) }.getOrNull()
        if (ok(data)) progress.log("Downloaded $name on this phone (checksum ok)")
        else {
            progress.log("Fetching $name through ${other.displayName}")
            data = runCatching {
                connect(other).use { shell ->
                    val staged = run(shell, BackPackScripts.stage(arch), null)["STAGED"].orEmpty()
                    try { shell.download(staged) } finally { runCatching { shell.run("rm -f '$staged'", 30_000L) } }
                }
            }.getOrNull()
        }
        check(ok(data)) { "Could not get a verified copy of $name. Turn on a VPN on this phone and try again." }
        target.upload(data!!, "${ToolScripts.STAGE_DIR}/$name")
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun status(iran: ManagedServer, role: BackPackRole): BackPackStatus = connect(iran).use { shell ->
        BackPackStatus.fromResults(run(shell, BackPackScripts.status(role), null, 60_000L))
    }

    fun logs(server: ManagedServer, role: BackPackRole): List<String> = connect(server).use { shell ->
        val lines = mutableListOf<String>()
        run(shell, BackPackScripts.logs(role), object : ActionProgress {
            override fun step(index: Int) = Unit
            override fun log(line: String) { lines += line }
        }, 60_000L)
        lines
    }

    /** Removes [role]'s tunnel from one server; the other side is removed by its own call. */
    fun uninstall(server: ManagedServer, role: BackPackRole): ManagedServer {
        connect(server).use { run(it, BackPackScripts.uninstall(role), null, 3 * 60_000L) }
        return server.withoutTool(role.toolId)
    }

    private companion object {
        const val VERIFY_ATTEMPTS = 3
        const val VERIFY_WAIT_MS = 4_000L
    }
}
