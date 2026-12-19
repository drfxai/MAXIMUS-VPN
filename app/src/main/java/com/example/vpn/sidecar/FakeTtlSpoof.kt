package com.example.vpn.sidecar

import com.example.data.model.EngineType
import com.example.data.model.ProfileType
import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.smart.FakeSniMemory

/**
 * Per-profile "fake-TTL SNI spoof" (opt-in, off by default, no root, Android only).
 *
 * Before the real ClientHello, a fake ClientHello naming an allowed [decoy][KEY_SNI] is sent on the
 * same TCP socket with a TTL too small to reach the server; the kernel then retransmits the real
 * bytes in its place. A DPI on the path reads the decoy name; the server only ever gets the real
 * ClientHello, so the TLS identity and certificate check are unchanged.
 *
 * This is the same technique Hiddify 6.1.0 added to its sing-box fork as `tls_spoof` method
 * `fake-ttl` (hiddify-sing-box common/tlsspoof/h_fake_ttl_linux.go: setsockopt IP_TTL /
 * IPV6_UNICAST_HOPS, vmsplice of the fake from an anonymous page, splice into the socket, then the
 * page is overwritten with the real bytes and the TTL restored). MAXIMUS already ships it natively in
 * the bundled ByeDPI engine (`--fake -1 --ttl N --fake-sni host`, desync.c send_fake on Linux), so
 * the option turns a saved profile into a ByeDPI-dialled profile ([ByedpiSidecar]); libXray (stock
 * XTLS Xray-core) has no equivalent finalmask/sockopt. No code is copied from Hiddify.
 *
 * Stored in the profile's extras like a Lab fake-SNI profile (`engine=byedpi`, `fakeSni`, `fakeTtl`), with
 * `fakeTtl = 0` meaning [automatic][resolveTtl], plus [KEY_OPT_IN] marking it as this option. Only a marked profile may
 * keep a server name as its address (resolved at each connect, [forConnect]) and falls back to a plain connect when the
 * spoof cannot run; Lab profiles and Smart Connect's recovery candidates keep their strict behaviour.
 */
object FakeTtlSpoof {
    const val KEY_SNI = "fakeSni"
    const val KEY_TTL = "fakeTtl"
    /** Set by [enable]: the profile is the user's own per-profile spoof (not a Lab or recovery profile). */
    const val KEY_OPT_IN = "fakeTtlSpoof"
    /** [KEY_TTL] value for "auto": the lowest TTL that carried traffic on this network, else [DEFAULT_TTL]. */
    const val AUTO = 0
    /** Same default as Hiddify's `spoof_ttl`. */
    const val DEFAULT_TTL = 8
    const val MAX_TTL = 32
    /** Offered in the editor; any valid domain can be typed. */
    val SUGGESTED_SNIS = listOf("chatgpt.com", "auth.vercel.com", "www.chess.com", "security.vercel.com", "www.hcaptcha.com")
    /** TTL choices offered in the editor, "auto" first. */
    val TTL_CHOICES = listOf(AUTO, 2, 3, 4, 5, 6, 8, 10, 12, 16, 24, 32)

    /** Physical network identity for [resolveTtl]; the app sets it (same as Lab's), null in tests. */
    @Volatile var networkIdentity: (() -> String?)? = { Sidecars.psiphonNetworkIdentity?.invoke() }

    fun isEnabled(profile: VlessProfile): Boolean = ByedpiSidecar.handles(profile)

    /** True for a profile the user turned the option on for ([enable]); see [KEY_OPT_IN]. */
    fun isOptIn(profile: VlessProfile): Boolean = isEnabled(profile) && ProfileExtras.read(profile).optBoolean(KEY_OPT_IN)

    fun sni(profile: VlessProfile): String = ProfileExtras.read(profile).optString(KEY_SNI)

    fun ttl(profile: VlessProfile): Int = ProfileExtras.read(profile).optInt(KEY_TTL, AUTO)

    /**
     * Why this profile cannot take the spoof, or null when it can. It needs a structured
     * VLESS/VMess/Trojan profile with verified TLS (not REALITY), a TCP-based transport, a public
     * IPv4 address or a server name (resolved to a public IPv4 at connect), no finalMask and no other
     * engine or core lock.
     */
    fun ineligibleReason(profile: VlessProfile): String? {
        val extras = ProfileExtras.read(profile)
        val engine = extras.optString("engine")
        if (engine.isNotBlank() && engine != ByedpiSidecar.ID) return "Another engine is already selected for this profile"
        if (profile.engineType != EngineType.AUTO && profile.engineType != EngineType.XRAY) return "Set the core to AUTO or XRAY"
        if (profile.profileType != ProfileType.VLESS || profile.rawConfig.isNotBlank()) return "Choose a structured TLS profile"
        if (!profile.security.equals("tls", ignoreCase = true)) return "Needs TLS (REALITY and plain profiles are not supported)"
        if (profile.allowInsecure) return "Verified TLS is required (turn off allowInsecure)"
        if (profile.sni.isBlank()) return "Set the real SNI first"
        if (profile.finalMask.isNotBlank()) return "Clear finalMask first"
        if (isLiteralAddress(profile.address)) {
            if (runCatching { com.example.vpn.experimental.FrontedTunnel.publicAddress(profile.address) }
                    .getOrNull()?.contains('.') != true) return "Needs a public IPv4 server address or a server name"
        } else if (runCatching { serverName(profile.address) }.isFailure) return "Needs a public IPv4 server address or a server name"
        // Remaining checks (protocol, transport, port) are ByeDPI's own.
        val trial = runCatching { enable(disable(profile), SUGGESTED_SNIS.first(), AUTO) }
        return trial.exceptionOrNull()?.let { it.message ?: "Not supported for this profile" }
    }

    /**
     * Turns the spoof on (or updates it) in place. Keeps the profile id and lets the editor's save
     * recompute the fingerprint. Throws with a readable message when the profile or values are invalid.
     */
    fun enable(profile: VlessProfile, decoySni: String, ttl: Int): VlessProfile {
        require(ttl == AUTO || ttl in 1..MAX_TTL) { "Fake packet TTL must be auto or 1–$MAX_TTL" }
        require(profile.engineType == EngineType.AUTO || profile.engineType == EngineType.XRAY) { "Set the core to AUTO or XRAY" }
        val base = disable(profile)
        val extras = ProfileExtras.read(base)
        require(extras.optString("engine").isBlank()) { "Another engine is already selected for this profile" }
        val decoy = ByedpiSidecar.decoyDomain(decoySni)
        extras.put("engine", ByedpiSidecar.ID).put(KEY_SNI, decoy).put(KEY_TTL, ttl).put(KEY_OPT_IN, true)
        val enabled = base.copy(extraSettings = extras.toString())
        ByedpiSidecar.problem(enabled)?.let { throw IllegalArgumentException(it) }
        return enabled
    }

    /** Removes the spoof (and an MD5 flag a Lab profile may carry); other extras stay as they were. */
    fun disable(profile: VlessProfile): VlessProfile {
        val extras = ProfileExtras.read(profile)
        if (extras.optString("engine") != ByedpiSidecar.ID) return profile
        extras.remove("engine"); extras.remove(KEY_SNI); extras.remove(KEY_TTL); extras.remove(ByedpiSidecar.KEY_MD5SIG)
        extras.remove(KEY_OPT_IN)
        return profile.copy(extraSettings = extras.toString())
    }

    /**
     * The TTL ByeDPI is started with. A fixed value is used as is. Auto takes the lowest TTL that
     * carried real traffic on this network in Smart Connect's fake-SNI search ([FakeSniMemory],
     * kept 3 days), else [DEFAULT_TTL]. The TTL is a property of the path (hops to the DPI), so the
     * remembered value is used whatever decoy found it. Pure apart from [memory].
     */
    fun resolveTtl(saved: Int, memory: FakeSniMemory.State): Int =
        if (saved in 1..MAX_TTL) saved
        else memory.ttlWinner?.ttl?.takeIf { it in 1..MAX_TTL } ?: DEFAULT_TTL

    /** [resolveTtl] on the current network. */
    fun resolveTtl(saved: Int): Int {
        if (saved in 1..MAX_TTL) return saved
        val network = runCatching { networkIdentity?.invoke() }.getOrNull()
        return resolveTtl(saved, runCatching { FakeSniMemory.state(network) }.getOrDefault(FakeSniMemory.State()))
    }

    /** True when [address] is written as an IP address (v4 or v6), not a server name. Pure. */
    fun isLiteralAddress(address: String): Boolean {
        val a = address.trim().removePrefix("[").removeSuffix("]")
        return a.matches(Regex("[0-9.]+")) || (a.contains(':') && a.matches(Regex("[0-9a-fA-F:.]+")))
    }

    /**
     * [address] as a server name ByeDPI can be locked to once resolved: a public DNS name (IDN to ASCII, lower
     * case, at least two labels, a non-numeric top label), never localhost or a `.local`/`.lan`/`.internal` name.
     * Throws when it is not one. Pure.
     */
    fun serverName(address: String): String {
        val name = ByedpiSidecar.decoyDomain(address.trim().trimEnd('.'))
        val top = name.substringAfterLast('.')
        require(!top.all { it.isDigit() } && top !in setOf("local", "lan", "internal", "localhost", "home", "arpa")) {
            "Not a public server name"
        }
        return name
    }

    /**
     * The profile one connect dials. For the user's own spoof ([isOptIn]) on a server name, the name is looked up
     * with [resolve] (the service's resolveEndpoint: outside the tunnel, DoH or the private lookup, exactly what Smart
     * Connect's fake-SNI recovery uses) and ByeDPI is locked to the public IPv4 it gave, the name staying the TLS SNI
     * and Host. Each connect resolves again. When the name does not resolve or the result cannot take the spoof
     * (IPv6, private address, anything [ByedpiSidecar.problem] refuses), the spoof is dropped for this connect and the
     * profile connects plainly (still resolved when it was), with [log] saying why: the option never breaks a profile.
     * Every other profile is returned as it is. Interruption and cancellation propagate.
     */
    fun forConnect(profile: VlessProfile, resolve: (VlessProfile) -> VlessProfile, log: (String) -> Unit = {}): VlessProfile {
        if (!isOptIn(profile)) return profile
        val dialled = if (isLiteralAddress(profile.address)) profile else try {
            resolve(profile)
        } catch (e: Exception) {
            if (e is InterruptedException || e is kotlinx.coroutines.CancellationException) throw e
            log("Fake-TTL SNI spoof skipped for this connect: the server name did not resolve " +
                "(${e.javaClass.simpleName}); connecting without it.")
            return disable(profile)
        }
        ByedpiSidecar.problem(dialled)?.let { why ->
            log("Fake-TTL SNI spoof skipped for this connect ($why); connecting without it.")
            return disable(dialled)
        }
        if (dialled.address != profile.address) log("Fake-TTL SNI spoof: server name resolved to a public IPv4; ByeDPI is locked to it.")
        return dialled
    }
}
