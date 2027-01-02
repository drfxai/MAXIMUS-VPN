package com.example.vpn.sidecar

import com.example.data.model.VlessProfile
import java.io.File
import java.net.ServerSocket
import java.security.SecureRandom

/** The sidecar engines the app knows, and where their programs are on this phone. */
object Sidecars {
    /** Registered engines, strongest first. Each engine file adds itself here. */
    val ENGINES: List<SidecarEngine> by lazy {
        listOf(
            AetherSidecar,
            ServerlessSidecar,
            RadianceSidecar,
            ByedpiSidecar,
            SingBoxSidecar,
            MihomoSidecar,
            PsiphonSidecar(
                configProvider = ::psiphonNetworkSettings,
                privateConfigProvider = { id -> privatePsiphonSettings?.invoke(id) }
            ),
            ShirokhorshidSidecar(configProvider = ::psiphonNetworkSettings, rejectCidrs = ::iranCidrs),
            DnsttSidecar(),
            CottenDnsSidecar(),
            SoarSidecar(),
            VaydnsSidecar(),
            SlipstreamSidecar(),
            MasqueSidecar,
            MatrixTransportSidecar,
            TorSidecar { torrc, port -> (torStarter ?: error("Tor needs Android to run")).invoke(torrc, port) }
        )
    }

    /** This app uses the same local physical network identity as LAB for Psiphon tactics. */
    @Volatile var psiphonNetworkIdentity: (() -> String)? = null
    @Volatile var psiphonLinkDns: (() -> List<String>)? = null
    /** True when the physical link is metered (cellular, hotspot); Psiphon then gets a longer start budget. */
    @Volatile var psiphonLinkMetered: (() -> Boolean)? = null
    /** Optional per-install settings, encrypted by the application; never written to an APK. */
    @Volatile var psiphonSettings: (() -> String?)? = null
    /** Only encrypted per-user private server profiles; never falls back to public settings. */
    @Volatile var privatePsiphonSettings: ((String) -> String?)? = null

    /** Starts the Tor library; set once by the app. */
    @Volatile var torStarter: ((String, Int) -> RunningEngine)? = null

    /** Directory Android extracted the APK's native libraries to; set once by the app. */
    @Volatile var nativeLibraryDir: String? = null

    /** Opens a file from the APK's assets; set once by the app. */
    @Volatile var openAsset: ((String) -> java.io.InputStream)? = null

    internal fun psiphonNetworkSettings(): String? =
        psiphonSettings?.invoke()?.takeIf { it.isNotBlank() } ?: PsiphonSidecar.assetProvider { name ->
            openAsset?.invoke(name) ?: throw java.io.FileNotFoundException(name)
        }.invoke()

    /** IPv4 ranges of Iran from the bundled GeoIP list (assets/geo/geoip-lite.dat), read once it is readable. */
    @Volatile private var iranRanges: List<String>? = null

    internal fun iranCidrs(): List<String> = iranRanges ?: runCatching {
        openAsset?.invoke("geo/geoip-lite.dat")?.use { GeoIpCidrs.ipv4(it.readBytes(), "IR") }
    }.getOrNull()?.takeIf { it.isNotEmpty() }?.also { iranRanges = it }.orEmpty()

    fun psiphon(): PsiphonSidecar = ENGINES.filterIsInstance<PsiphonSidecar>().single()

    /**
     * The engine's program: the one Android installed from the APK, or else one the user downloaded
     * ([EngineDownloads], pinned by this APK). Start it with [EngineExec.command] so a downloaded one is checked and
     * run through the linker.
     */
    fun executable(engine: SidecarEngine): File? =
        nativeLibraryDir?.let { File(it, "lib${engine.binary}.so") }?.takeIf { it.isFile && it.canExecute() }
            ?: runCatching { EngineDownloads.installed(engine.binary) }.getOrNull()

    /** True when the engine's program is on this phone: inside this build, or downloaded. */
    fun isBundled(engine: SidecarEngine): Boolean = executable(engine) != null

    /** True when this build left the engine out but can download it for this phone, and it is not downloaded yet. */
    fun canDownload(engine: SidecarEngine): Boolean =
        !isBundled(engine) && runCatching { EngineDownloads.isDownloadable(engine.binary) }.getOrDefault(false)

    fun forProfile(profile: VlessProfile): SidecarEngine? =
        if (com.example.vpn.engine.AmneziaNativeEngine.handles(profile)) null else ENGINES.firstOrNull { it.handles(profile) }

    /** True when [profile] runs on a bundled engine: a lone sidecar, or a chain of them. */
    fun isEngineProfile(profile: VlessProfile): Boolean =
        com.example.vpn.engine.AmneziaNativeEngine.handles(profile) || forProfile(profile) != null || ChainRunner.isChain(profile) ||
            com.example.vpn.antisanction.AntiSanctionChain.handles(profile)

    fun freeLoopbackPort(): Int = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }

    fun randomToken(bytes: Int = 18): String {
        val raw = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }
}

