package com.example.ui.servers

import androidx.compose.ui.res.stringResource
import com.example.R
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.VlessProfile
import com.example.vpn.sidecar.DnsttSidecar
import com.example.vpn.sidecar.SlipstreamSidecar
import com.example.ui.theme.AppTheme
import kotlinx.coroutines.launch

private val FLOWS = listOf("", "xtls-rprx-vision", "xtls-rprx-vision-udp443")
private val NETWORKS = listOf("tcp", "ws", "grpc", "xhttp", "httpupgrade", "http")
private val SECURITIES = listOf("none", "tls", "reality")
private val FINGERPRINTS = listOf("", "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized", "unsafe")
private val ALPNS = listOf("", "h2", "http/1.1", "h2,http/1.1", "h3", "h3,h2,http/1.1")
private val TARGET_STRATEGIES = listOf(
    "AsIs", "UseIP", "UseIPv4", "UseIPv6", "UseIPv4v6", "UseIPv6v4",
    "ForceIP", "ForceIPv4", "ForceIPv6", "ForceIPv4v6", "ForceIPv6v4"
)

/**
 * Full editor for one node: every field the Xray outbound is built from, grouped like the
 * outbound JSON (server, transport, security, certificate).
 */
@Composable
fun EditConfigScreen(
    profile: VlessProfile,
    onBack: () -> Unit,
    onSave: suspend (VlessProfile) -> String?,
    onDelete: () -> Unit,
    onFetchFingerprint: suspend (address: String, port: Int, sni: String) -> Result<String>
) {
    if (com.example.vpn.sidecar.SoarSidecar().handles(profile)) {
        SoarEditor(profile, onBack, onSave, onDelete)
        return
    }
    if (com.example.vpn.sidecar.CottenDnsSidecar().handles(profile)) {
        CottenDnsEditor(profile, onBack, onSave, onDelete)
    } else if (DnsttSidecar().handles(profile)) {
        DnsTunnelEditor(profile, onBack, onSave, onDelete)
    } else if (SlipstreamSidecar().handles(profile)) {
        SlipstreamEditor(profile, onBack, onSave, onDelete)
    } else {
        XrayConfigEditor(profile, onBack, onSave, onDelete, onFetchFingerprint)
    }
}

@Composable
private fun XrayConfigEditor(
    profile: VlessProfile,
    onBack: () -> Unit,
    onSave: suspend (VlessProfile) -> String?,
    onDelete: () -> Unit,
    onFetchFingerprint: suspend (address: String, port: Int, sni: String) -> Result<String>
) {
    val scope = rememberCoroutineScope()
    var draft by remember(profile.id) { mutableStateOf(profile) }
    var portText by remember(profile.id) { mutableStateOf(profile.port.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var fetching by remember { mutableStateOf(false) }
    var fetchNote by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }

    val edited = draft.copy(port = portText.trim().toIntOrNull() ?: -1)
    val dirty = edited != profile
    val security = draft.security.lowercase().ifBlank { "none" }
    val network = draft.transport.lowercase().ifBlank { "tcp" }

    fun leave() = if (dirty) confirmDiscard = true else onBack()

    fun fetchFingerprint() {
        if (fetching) return
        fetching = true
        fetchNote = null
        scope.launch {
            onFetchFingerprint(draft.address.trim(), edited.port, draft.sni.trim())
                .onSuccess {
                    draft = draft.copy(pinnedPeerCertSha256 = it)
                    fetchNote = "Fetched. Check it matches your server before saving."
                }
                .onFailure { fetchNote = "Could not fetch: ${it.localizedMessage ?: it.javaClass.simpleName}" }
            fetching = false
        }
    }

    BackHandler { leave() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppTheme.colors.background)
            .testTag("edit_config_screen")
    ) {
        EditTopBar(
            title = stringResource(R.string.ui_edit_configuration),
            subtitle = draft.name.ifBlank { "${draft.address}:$portText" },
            saving = saving,
            onBack = { leave() },
            onDelete = { confirmDelete = true }
        ) {
            error = null
            saving = true
            scope.launch {
                val trimmed = edited.copy(
                    name = edited.name.trim(),
                    address = edited.address.trim(),
                    uuid = edited.uuid.trim(),
                    sni = edited.sni.trim(),
                    host = edited.host.trim(),
                    pinnedPeerCertSha256 = edited.pinnedPeerCertSha256.trim()
                )
                val refused = if (trimmed.port !in 1..65535) "Port must be between 1 and 65535." else onSave(trimmed)
                saving = false
                if (refused == null) onBack() else error = refused
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            error?.let { ErrorBanner(it) }

            EditSection(stringResource(R.string.ui_server)) {
                if (draft.profileType == com.example.data.model.ProfileType.VLESS && draft.protocolType in setOf(
                    com.example.data.model.ProtocolType.VLESS, com.example.data.model.ProtocolType.VMESS,
                    com.example.data.model.ProtocolType.TROJAN, com.example.data.model.ProtocolType.SHADOWSOCKS)) {
                    EditDropdown(stringResource(R.string.ui_core), draft.engineType.name, listOf("AUTO", "XRAY", "SING_BOX")) {
                        val core = com.example.data.model.EngineType.valueOf(it)
                        var changed = com.example.vpn.engine.ProfileExtras.with(
                            draft.copy(engineType = core, canonicalFingerprint = ""), "engine", null)
                        changed = com.example.vpn.engine.ProfileExtras.with(changed, "subscriptionPresetCore", null)
                        draft = com.example.vpn.engine.ProfileExtras.with(changed, "coreLocked", core != com.example.data.model.EngineType.AUTO)
                    }
                }
                EditField(stringResource(R.string.ui_remarks), draft.name) { draft = draft.copy(name = it) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditField(stringResource(R.string.ui_address), draft.address, Modifier.weight(1f)) { draft = draft.copy(address = it) }
                    EditField(
                        stringResource(R.string.ui_port), portText, Modifier.width(92.dp),
                        keyboardType = KeyboardType.Number
                    ) { portText = it.filter(Char::isDigit).take(5) }
                }
                val secretLabel = when (draft.protocolType) {
                    com.example.data.model.ProtocolType.VLESS, com.example.data.model.ProtocolType.VMESS -> "UUID (id)"
                    com.example.data.model.ProtocolType.WIREGUARD -> "Private key"
                    else -> "Password"
                }
                EditField(secretLabel, draft.uuid, monospace = true) { draft = draft.copy(uuid = it) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditField(stringResource(R.string.ui_encryption), draft.encryption, Modifier.weight(1f)) { draft = draft.copy(encryption = it) }
                    EditDropdown("Flow", draft.flow, FLOWS, Modifier.weight(1.4f)) { draft = draft.copy(flow = it) }
                }
            }

            EditSection(stringResource(R.string.ui_transport)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val networks = if (draft.protocolType == com.example.data.model.ProtocolType.HYSTERIA2) listOf("hysteria") else NETWORKS
                    EditDropdown(stringResource(R.string.ui_network_2), network, networks, Modifier.weight(1f)) { draft = draft.copy(transport = it) }
                    EditDropdown(stringResource(R.string.ui_target_strategy), draft.targetStrategy.ifBlank { "AsIs" }, TARGET_STRATEGIES, Modifier.weight(1f)) {
                        draft = draft.copy(targetStrategy = if (it == "AsIs") "" else it)
                    }
                }
                when (network) {
                    "grpc" -> EditField(stringResource(R.string.ui_service_name_2), draft.serviceName) { draft = draft.copy(serviceName = it) }
                    "tcp", "hysteria", "udp" -> Unit
                    else -> {
                        EditField(stringResource(R.string.ui_host), draft.host) { draft = draft.copy(host = it) }
                        EditField(stringResource(R.string.ui_path), draft.path, monospace = true) { draft = draft.copy(path = it) }
                        if (network == "xhttp" || network == "splithttp") {
                            val mode = com.example.vpn.engine.ProfileExtras.read(draft)
                                .optString(com.example.vpn.engine.ProfileExtras.XHTTP_MODE).ifBlank { "auto" }
                            EditDropdown(stringResource(R.string.ui_xhttp_mode), mode, com.example.vpn.engine.ProfileExtras.XHTTP_MODES) {
                                draft = com.example.vpn.engine.ProfileExtras.with(
                                    draft, com.example.vpn.engine.ProfileExtras.XHTTP_MODE, if (it == "auto") null else it
                                )
                            }
                            XhttpSplitEditor(draft) { draft = it }
                        }
                    }
                }
                EditField(
                    "finalMask (JSON)", draft.finalMask, monospace = true, minLines = 3,
                    placeholder = "{ \"tcp\": [ … ] }"
                ) { draft = draft.copy(finalMask = it) }
            }

            EditSection(stringResource(R.string.ui_security)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditDropdown("TLS", security, SECURITIES, Modifier.weight(1f)) { draft = draft.copy(security = it) }
                    if (security != "none") {
                        EditDropdown(stringResource(R.string.ui_fingerprint), draft.fingerprint, FINGERPRINTS, Modifier.weight(1f)) {
                            draft = draft.copy(fingerprint = it)
                        }
                    }
                }
                if (security != "none") {
                    EditField("SNI", draft.sni) { draft = draft.copy(sni = it) }
                }
                if (security == "tls") {
                    EditDropdown("ALPN", draft.alpn, ALPNS) { draft = draft.copy(alpn = it) }
                    EditSwitch(
                        title = stringResource(R.string.ui_tls_mixed_case),
                        subtitle = stringResource(R.string.ui_tls_mixed_case_sub),
                        checked = com.example.vpn.stealth.TlsTricks.mixedCaseOn(draft)
                    ) { on ->
                        draft = com.example.vpn.engine.ProfileExtras.with(draft, com.example.vpn.engine.ProfileExtras.TLS_MIXED_CASE, if (on) true else null)
                    }
                    EditField(stringResource(R.string.ui_cipher_suites), draft.cipherSuites, monospace = true) { draft = draft.copy(cipherSuites = it) }
                    EditSwitch(
                        title = "allowInsecure",
                        subtitle = stringResource(R.string.ui_trust_the_server_certificate_pinned),
                        checked = draft.allowInsecure
                    ) {
                        draft = draft.copy(allowInsecure = it)
                        if (it && draft.pinnedPeerCertSha256.isBlank()) fetchFingerprint()
                    }
                }
                if (security == "reality") {
                    EditField(stringResource(R.string.ui_public_key_pbk_2), draft.publicKey, monospace = true) { draft = draft.copy(publicKey = it) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditField("Short ID", draft.shortId, Modifier.weight(1f), monospace = true) { draft = draft.copy(shortId = it) }
                        EditField("SpiderX", draft.spiderX, Modifier.weight(1f), monospace = true) { draft = draft.copy(spiderX = it) }
                    }
                }
            }

            if (security == "tls") {
                FakeTtlSpoofSection(draft) { draft = it }
            }

            if (security == "tls") {
                EditSection(stringResource(R.string.ui_certificate_ech)) {
                    EditField(stringResource(R.string.ui_ech_config_list), draft.echConfigList, monospace = true) { draft = draft.copy(echConfigList = it) }
                    EditField("ECH sockopt (JSON)", draft.echSockopt, monospace = true, minLines = 2) {
                        draft = draft.copy(echSockopt = it)
                    }
                    EditField(
                        stringResource(R.string.ui_verify_peer_certificate_by_name), draft.verifyPeerCertByName,
                        placeholder = "example.com, cdn.example.com"
                    ) { draft = draft.copy(verifyPeerCertByName = it) }
                    EditField(
                        stringResource(R.string.ui_certificate_fingerprint_sha_256), draft.pinnedPeerCertSha256,
                        monospace = true, minLines = 2
                    ) { draft = draft.copy(pinnedPeerCertSha256 = it) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .border(1.dp, AppTheme.colors.primary.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                            .clickable(enabled = !fetching) { fetchFingerprint() }
                            .testTag("fetch_cert_fingerprint"),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (fetching) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = AppTheme.colors.primary)
                        } else {
                            Icon(Icons.Default.Fingerprint, null, tint = AppTheme.colors.primary, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (fetching) stringResource(R.string.ui_fetching) else stringResource(R.string.ui_fetch_certificate_fingerprint),
                            color = AppTheme.colors.primary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                        )
                    }
                    fetchNote?.let { Text(it, color = AppTheme.colors.textMuted, fontSize = 11.sp) }
                }
            }
        }
    }

    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.ui_delete_node),
            text = stringResource(R.string.ui_remove_this_cannot_be_undone, profile.name),
            confirm = stringResource(R.string.ui_delete),
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false }
        )
    }
    if (confirmDiscard) {
        ConfirmDialog(
            title = stringResource(R.string.ui_discard_changes),
            text = stringResource(R.string.ui_your_edits_to_this_node),
            confirm = stringResource(R.string.ui_discard),
            onConfirm = { confirmDiscard = false; onBack() },
            onDismiss = { confirmDiscard = false }
        )
    }
}

/**
 * Opt-in "fake-TTL SNI spoof" for one TLS profile (Android, no root): off by default. On, the
 * profile is dialled through the bundled ByeDPI engine, which first sends a fake ClientHello naming
 * the decoy with a TTL that dies before the server ([com.example.vpn.sidecar.FakeTtlSpoof]).
 */
@Composable
private fun FakeTtlSpoofSection(draft: VlessProfile, onChange: (VlessProfile) -> Unit) {
    val spoof = com.example.vpn.sidecar.FakeTtlSpoof
    val enabled = spoof.isEnabled(draft)
    val blocked = if (enabled) null else spoof.ineligibleReason(draft)
    var sniText by remember(draft.id) { mutableStateOf(spoof.sni(draft).ifBlank { spoof.SUGGESTED_SNIS.first() }) }
    var note by remember(draft.id) { mutableStateOf<String?>(null) }
    val auto = stringResource(R.string.fake_ttl_auto)
    fun ttlLabel(ttl: Int) = if (ttl == spoof.AUTO) auto else ttl.toString()
    fun applySpoof(sni: String, ttl: Int) {
        runCatching { spoof.enable(draft, sni, ttl) }
            .onSuccess { note = null; onChange(it) }
            .onFailure { note = it.message }
    }
    EditSection(stringResource(R.string.fake_ttl_section)) {
        EditSwitch(
            title = stringResource(R.string.fake_ttl_title),
            subtitle = stringResource(R.string.fake_ttl_subtitle),
            checked = enabled
        ) { on ->
            if (on) applySpoof(sniText, spoof.AUTO) else { note = null; onChange(spoof.disable(draft)) }
        }
        if (enabled) {
            EditField(
                stringResource(R.string.fake_ttl_decoy_sni), sniText,
                placeholder = spoof.SUGGESTED_SNIS.first()
            ) { text ->
                sniText = text
                if (text.isNotBlank()) applySpoof(text, spoof.ttl(draft))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                spoof.SUGGESTED_SNIS.take(3).forEach { name ->
                    val selected = spoof.sni(draft) == name
                    Text(
                        name,
                        color = if (selected) AppTheme.colors.primary else AppTheme.colors.textMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .border(1.dp, if (selected) AppTheme.colors.primary else AppTheme.colors.borderSubtle, RoundedCornerShape(8.dp))
                            .clickable { sniText = name; applySpoof(name, spoof.ttl(draft)) }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
            EditDropdown(
                stringResource(R.string.fake_ttl_ttl), ttlLabel(spoof.ttl(draft)),
                spoof.TTL_CHOICES.map { ttlLabel(it) }
            ) { label -> applySpoof(spoof.sni(draft).ifBlank { sniText }, if (label == auto) spoof.AUTO else label.toInt()) }
            Text(stringResource(R.string.fake_ttl_hint), color = AppTheme.colors.textMuted, fontSize = 11.sp)
        }
        (note ?: blocked)?.let {
            Text(stringResource(R.string.fake_ttl_unavailable, it), color = AppTheme.colors.textMuted, fontSize = 11.sp,
                modifier = Modifier.testTag("fake_ttl_unavailable"))
        }
    }
}

/** Top bar of both editors: back, title, delete, save. */
@Composable
private fun EditTopBar(title: String, subtitle: String, saving: Boolean, onBack: () -> Unit, onDelete: () -> Unit, onSave: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TopBarIcon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.ui_back), AppTheme.colors.textPrimary) { onBack() }
        Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, color = AppTheme.colors.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(
                text = subtitle,
                color = AppTheme.colors.textMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        TopBarIcon(Icons.Default.Delete, stringResource(R.string.ui_delete), AppTheme.colors.statusError, Modifier.testTag("edit_config_delete")) { onDelete() }
        if (saving) {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = AppTheme.colors.primary)
            }
        } else {
            TopBarIcon(Icons.Default.Check, stringResource(R.string.ui_save), AppTheme.colors.primary, Modifier.testTag("edit_config_save")) { onSave() }
        }
    }
}

/** Public resolvers offered as one-tap additions in the DNS tunnel editor. */
private val RESOLVER_PRESETS = listOf(
    "Cloudflare DoH" to "https://1.1.1.1/dns-query",
    "Google DoH" to "https://8.8.8.8/dns-query",
    "Quad9 DoH" to "https://9.9.9.9/dns-query",
    "Cloudflare UDP" to "1.1.1.1:53",
    "Google UDP" to "8.8.8.8:53"
)

/**
 * Editor for a DNS tunnel (dnstt) profile: the tunnel and backup domains, the server key, the
 * resolvers and the query rate. Saving checks everything the way an imported link is checked.
 */
@Composable
private fun DnsTunnelEditor(
    profile: VlessProfile,
    onBack: () -> Unit,
    onSave: suspend (VlessProfile) -> String?,
    onDelete: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val initial = remember(profile.id) { runCatching { DnsttSidecar.settings(profile) }.getOrNull() }
    var name by remember(profile.id) { mutableStateOf(profile.name) }
    var domain by remember(profile.id) { mutableStateOf(initial?.domain ?: profile.address) }
    var pubkey by remember(profile.id) { mutableStateOf(initial?.pubkey.orEmpty()) }
    var backups by remember(profile.id) { mutableStateOf(initial?.backupDomains.orEmpty().joinToString("\n")) }
    var resolvers by remember(profile.id) {
        mutableStateOf(initial?.resolvers?.joinToString("\n") { DnsttSidecar.resolverLine(it) } ?: DnsttSidecar.DEFAULT_DOH)
    }
    var qps by remember(profile.id) { mutableStateOf(initial?.qps ?: DnsttSidecar.DEFAULT_QPS) }
    var perResolver by remember(profile.id) { mutableStateOf(initial?.perResolver ?: false) }
    var alphabet by remember(profile.id) { mutableStateOf(initial?.alphabet.orEmpty()) }
    var socksUser by remember(profile.id) { mutableStateOf(initial?.socksUser.orEmpty()) }
    var socksPass by remember(profile.id) { mutableStateOf(initial?.socksPass.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }

    val resolverCount = DnsttSidecar.parseResolverLines(resolvers).size
    val built: Result<VlessProfile> = runCatching {
        val s = DnsttSidecar.validate(
            pubkey, domain, DnsttSidecar.parseResolverLines(resolvers), initial?.utls.orEmpty(), qps.toString(),
            backups.split('\n', ',', ' ').map { it.trim() }.filter { it.isNotEmpty() }, perResolver, alphabet,
            socksUser, socksPass
        )
        DnsttSidecar.withSettings(profile.copy(name = name.trim().ifEmpty { "DNS tunnel ${s.domain}" }), s)
    }
    val dirty = built.getOrNull()?.let { it != profile } ?: true

    fun leave() = if (dirty) confirmDiscard = true else onBack()
    BackHandler { leave() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppTheme.colors.background)
            .testTag("edit_dns_tunnel_screen")
    ) {
        EditTopBar(stringResource(R.string.ui_edit_dns_tunnel), name.ifBlank { domain }, saving, onBack = { leave() }, onDelete = { confirmDelete = true }) {
            val p = built.getOrElse { error = it.message ?: "Check the settings."; return@EditTopBar }
            error = null
            saving = true
            scope.launch {
                val refused = onSave(p)
                saving = false
                if (refused == null) onBack() else error = refused
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            error?.let { ErrorBanner(it) }

            EditSection(stringResource(R.string.ui_tunnel)) {
                EditField(stringResource(R.string.ui_remarks), name) { name = it }
                EditField(stringResource(R.string.ui_tunnel_domain), domain, monospace = true, placeholder = "t.example.com", keyboardType = KeyboardType.Uri) { domain = it }
                EditField(stringResource(R.string.ui_server_public_key), pubkey, monospace = true, minLines = 2, placeholder = stringResource(R.string.ui_t_64_hex_digits)) { pubkey = it }
            }

            EditSection(stringResource(R.string.ui_backup_domains)) {
                EditField(
                    stringResource(R.string.ui_one_per_line_up_to, DnsttSidecar.MAX_BACKUP_DOMAINS), backups, monospace = true, minLines = 2,
                    placeholder = "t.example.net", keyboardType = KeyboardType.Uri
                ) { backups = it }
                Hint(stringResource(R.string.ui_dnstt_backup_domains_hint))
            }

            EditSection(stringResource(R.string.ui_resolvers)) {
                EditField(
                    stringResource(R.string.ui_one_per_line_up_to, DnsttSidecar.MAX_RESOLVERS), resolvers, monospace = true, minLines = 3,
                    placeholder = "https://1.1.1.1/dns-query", keyboardType = KeyboardType.Uri
                ) { resolvers = it }
                ChipRow(RESOLVER_PRESETS.filter { (_, v) -> resolvers.lines().none { it.trim().equals(v, true) } }.map { it.first }) { label ->
                    val v = RESOLVER_PRESETS.first { it.first == label }.second
                    resolvers = (resolvers.trimEnd().takeIf { it.isNotEmpty() }?.plus("\n").orEmpty()) + v
                }
                Hint(stringResource(R.string.ui_dnstt_resolvers_hint))
            }

            EditSection(stringResource(R.string.ui_query_names)) {
                EditField(stringResource(R.string.ui_query_alphabet), alphabet, monospace = true, placeholder = "default", keyboardType = KeyboardType.Ascii) { alphabet = it }
                Hint(stringResource(R.string.ui_query_alphabet_hint))
            }

            EditSection(stringResource(R.string.ui_socks_login)) {
                EditField(stringResource(R.string.ui_socks_username), socksUser, monospace = true) { socksUser = it }
                EditField(stringResource(R.string.ui_socks_password), socksPass, monospace = true,
                    keyboardType = KeyboardType.Password, password = true) { socksPass = it }
                Hint(stringResource(R.string.ui_socks_login_hint))
            }

            EditSection(stringResource(R.string.ui_query_rate)) {
                FieldLabel(stringResource(R.string.ui_dns_queries_per_second))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (1..DnsttSidecar.MAX_QPS).forEach { n ->
                        val on = n == qps
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (on) AppTheme.colors.primary.copy(alpha = 0.16f) else AppTheme.colors.surfaceInput)
                                .border(1.dp, if (on) AppTheme.colors.primary else AppTheme.colors.borderSubtle, RoundedCornerShape(10.dp))
                                .clickable(role = Role.RadioButton) { qps = n }
                                .testTag("dns_qps_$n"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(n.toString(), color = if (on) AppTheme.colors.primary else AppTheme.colors.textPrimary,
                                fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium)
                        }
                    }
                }
                EditSwitch(
                    title = stringResource(R.string.ui_count_the_limit_per_resolver),
                    subtitle = if (resolverCount > 1) stringResource(R.string.ui_faster_with_several_resolvers_but) else stringResource(R.string.ui_needs_two_or_more_resolvers),
                    checked = perResolver && resolverCount > 1
                ) { perResolver = it }
                val total = if (perResolver && resolverCount > 1) qps * resolverCount else qps
                Text(
                    if (total > DnsttSidecar.MAX_QPS) stringResource(R.string.ui_up_to_queries_a_second, total)
                    else androidx.compose.ui.platform.LocalContext.current.resources.getQuantityString(R.plurals.dns_queries_per_second_total, total, total),
                    color = if (total > DnsttSidecar.MAX_QPS) AppTheme.colors.statusWarning else AppTheme.colors.textMuted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
                // DNS tunnels are slow by design: about 1.2 KB down per query.
                Hint(stringResource(R.string.ui_dnstt_speed_hint, (total * DnsttSidecar.BYTES_PER_QUERY + 512) / 1_024))
            }
        }
    }

    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.ui_delete_node),
            text = stringResource(R.string.ui_remove_this_cannot_be_undone, profile.name),
            confirm = stringResource(R.string.ui_delete),
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false }
        )
    }
    if (confirmDiscard) {
        ConfirmDialog(
            title = stringResource(R.string.ui_discard_changes),
            text = stringResource(R.string.ui_your_edits_to_this_node),
            confirm = stringResource(R.string.ui_discard),
            onConfirm = { confirmDiscard = false; onBack() },
            onDismiss = { confirmDiscard = false }
        )
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, color = AppTheme.colors.textMuted, fontSize = 11.sp, lineHeight = 15.sp)
}

/** One-tap additions, wrapping onto more lines as needed. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(labels: List<String>, onClick: (String) -> Unit) {
    if (labels.isEmpty()) return
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        labels.forEach { label ->
            Text(
                "+ $label",
                color = AppTheme.colors.primary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .border(1.dp, AppTheme.colors.primary.copy(alpha = 0.45f), RoundedCornerShape(50))
                    .clickable(role = Role.Button) { onClick(label) }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }
}

@Composable
private fun TopBarIcon(icon: ImageVector, description: String, tint: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun ErrorBanner(message: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(AppTheme.colors.statusError.copy(alpha = 0.12f))
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Default.ErrorOutline, null, tint = AppTheme.colors.statusError, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(message, color = AppTheme.colors.statusError, fontSize = 12.sp)
    }
}

@Composable
private fun EditSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(AppTheme.colors.surfaceCard)
            .border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            title.uppercase(),
            color = AppTheme.colors.textMuted,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
        content()
    }
}

@Composable
private fun FieldLabel(label: String) {
    Text(
        label,
        color = AppTheme.colors.textSecondary,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 2.dp, bottom = 3.dp)
    )
}

@Composable
private fun EditField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
    minLines: Int = 1,
    placeholder: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    onValueChange: (String) -> Unit
) {
    Column(modifier = modifier.fillMaxWidth()) {
        FieldLabel(label)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = minLines == 1,
            minLines = minLines,
            maxLines = if (minLines == 1) 1 else 8,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            visualTransformation = if (password) androidx.compose.ui.text.input.PasswordVisualTransformation()
                else androidx.compose.ui.text.input.VisualTransformation.None,
            textStyle = TextStyle(
                color = AppTheme.colors.textPrimary,
                fontSize = if (monospace) 12.sp else 13.sp,
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default
            ),
            cursorBrush = SolidColor(AppTheme.colors.primary),
            modifier = Modifier.fillMaxWidth().testTag("edit_field_$label"),
            decorationBox = { inner ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AppTheme.colors.surfaceInput)
                        .border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    contentAlignment = if (minLines == 1) Alignment.CenterStart else Alignment.TopStart
                ) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        Text(placeholder, color = AppTheme.colors.textFaint, fontSize = 12.sp)
                    }
                    inner()
                }
            }
        )
    }
}

@Composable
private fun EditDropdown(
    label: String,
    value: String,
    options: List<String>,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val choices = if (value in options) options else listOf(value) + options
    Column(modifier = modifier.fillMaxWidth()) {
        FieldLabel(label)
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(AppTheme.colors.surfaceInput)
                    .border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(10.dp))
                    .clickable(role = Role.DropdownList) { expanded = true }
                    .padding(start = 10.dp, end = 6.dp)
                    .testTag("edit_dropdown_$label"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    value.ifBlank { "none" },
                    color = if (value.isBlank()) AppTheme.colors.textMuted else AppTheme.colors.textPrimary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(Icons.Default.ExpandMore, null, tint = AppTheme.colors.textMuted, modifier = Modifier.size(18.dp))
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.background(AppTheme.colors.surfaceCard)
            ) {
                choices.forEach { option ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                option.ifBlank { "none" },
                                color = if (option == value) AppTheme.colors.primary else AppTheme.colors.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (option == value) FontWeight.SemiBold else FontWeight.Normal
                            )
                        },
                        onClick = { expanded = false; onSelect(option) }
                    )
                }
            }
        }
    }
}

@Composable
private fun EditSwitch(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = AppTheme.colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = AppTheme.colors.textMuted, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.scale(0.8f),
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = AppTheme.colors.primary,
                uncheckedThumbColor = AppTheme.colors.toggleThumb,
                uncheckedTrackColor = AppTheme.colors.toggleTrack,
                uncheckedBorderColor = AppTheme.colors.borderSubtle
            )
        )
    }
}

@Composable
private fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = AppTheme.colors.textPrimary) },
        text = { Text(text, color = AppTheme.colors.textSecondary) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirm, color = AppTheme.colors.statusError, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_cancel), color = AppTheme.colors.textSecondary) }
        },
        containerColor = AppTheme.colors.surfaceCard
    )
}

/**
 * Editor for a Slipstream profile: the tunnel domain, the resolvers, the congestion-control algorithm
 * and whether the server certificate is pinned. Saving checks everything the way an imported link is.
 */
@Composable
private fun SlipstreamEditor(
    profile: VlessProfile,
    onBack: () -> Unit,
    onSave: suspend (VlessProfile) -> String?,
    onDelete: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val initial = remember(profile.id) { runCatching { SlipstreamSidecar.settings(profile) }.getOrNull() }
    var name by remember(profile.id) { mutableStateOf(profile.name) }
    var domain by remember(profile.id) { mutableStateOf(initial?.domain ?: profile.address) }
    var resolvers by remember(profile.id) {
        mutableStateOf(initial?.resolvers?.joinToString("\n") ?: SlipstreamSidecar.DEFAULT_RESOLVER)
    }
    var bbr by remember(profile.id) { mutableStateOf((initial?.congestionControl ?: SlipstreamSidecar.DEFAULT_CC) == "bbr") }
    val certPem = initial?.certPem.orEmpty()
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }

    val built: Result<VlessProfile> = runCatching {
        val s = SlipstreamSidecar.validate(
            domain, SlipstreamSidecar.parseResolverLines(resolvers), if (bbr) "bbr" else "dcubic", certPem
        )
        SlipstreamSidecar.withSettings(profile.copy(name = name.trim().ifEmpty { "Slipstream ${s.domain}" }), s)
    }
    val dirty = built.getOrNull()?.let { it != profile } ?: true

    fun leave() = if (dirty) confirmDiscard = true else onBack()
    BackHandler { leave() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppTheme.colors.background)
            .testTag("edit_slipstream_screen")
    ) {
        EditTopBar(stringResource(R.string.ui_edit_slipstream), name.ifBlank { domain }, saving, onBack = { leave() }, onDelete = { confirmDelete = true }) {
            val p = built.getOrElse { error = it.message ?: "Check the settings."; return@EditTopBar }
            error = null
            saving = true
            scope.launch {
                val refused = onSave(p)
                saving = false
                if (refused == null) onBack() else error = refused
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            error?.let { ErrorBanner(it) }
            Text(
                stringResource(R.string.ui_slipstream_deprecated),
                color = AppTheme.colors.statusWarning, fontSize = 12.sp, lineHeight = 16.sp,
                modifier = Modifier.testTag("slipstream_deprecated")
            )

            EditSection(stringResource(R.string.ui_tunnel)) {
                EditField(stringResource(R.string.ui_remarks), name) { name = it }
                EditField(stringResource(R.string.ui_tunnel_domain), domain, monospace = true, placeholder = "t.example.com", keyboardType = KeyboardType.Uri) { domain = it }
            }

            EditSection(stringResource(R.string.ui_resolvers)) {
                EditField(
                    stringResource(R.string.ui_one_per_line_up_to, SlipstreamSidecar.MAX_RESOLVERS), resolvers, monospace = true, minLines = 3,
                    placeholder = "1.1.1.1", keyboardType = KeyboardType.Uri
                ) { resolvers = it }
                ChipRow(SLIPSTREAM_RESOLVER_PRESETS.filter { (_, v) -> resolvers.lines().none { it.trim().equals(v, true) } }.map { it.first }) { label ->
                    val v = SLIPSTREAM_RESOLVER_PRESETS.first { it.first == label }.second
                    resolvers = (resolvers.trimEnd().takeIf { it.isNotEmpty() }?.plus("\n").orEmpty()) + v
                }
                Hint("Plain-UDP DNS resolvers by IP address (a bare address uses port 53). Slipstream spreads the " +
                    "connection over all of them and keeps going when one slows down.")
            }

            EditSection(stringResource(R.string.ui_speed)) {
                EditSwitch(
                    title = stringResource(R.string.ui_bbr_congestion_control),
                    subtitle = stringResource(R.string.ui_often_faster_on_long_or),
                    checked = bbr
                ) { bbr = it }
            }

            EditSection(stringResource(R.string.ui_security)) {
                Hint(
                    if (certPem.isNotBlank())
                        stringResource(R.string.ui_this_profile_pins_the_server)
                    else
                        "This profile has no pinned certificate, so the tunnel is not authenticated. Import it again from a " +
                            "link that carries the certificate, or set the server up from the Install Center, to pin it."
                )
            }
        }
    }

    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.ui_delete_node),
            text = stringResource(R.string.ui_remove_this_cannot_be_undone, profile.name),
            confirm = stringResource(R.string.ui_delete),
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false }
        )
    }
    if (confirmDiscard) {
        ConfirmDialog(
            title = stringResource(R.string.ui_discard_changes),
            text = stringResource(R.string.ui_your_edits_to_this_node),
            confirm = stringResource(R.string.ui_discard),
            onConfirm = { confirmDiscard = false; onBack() },
            onDismiss = { confirmDiscard = false }
        )
    }
}

private val SLIPSTREAM_RESOLVER_PRESETS = listOf(
    "Cloudflare" to "1.1.1.1",
    "Google" to "8.8.8.8",
    "Quad9" to "9.9.9.9"
)

/** CottenMax has a separate editor so Xray fields cannot silently corrupt its settings. */
@Composable
private fun CottenDnsEditor(profile: VlessProfile, onBack: () -> Unit,
                            onSave: suspend (VlessProfile) -> String?, onDelete: () -> Unit) {
    val initial = remember(profile.id) { runCatching { com.example.vpn.sidecar.CottenDnsSidecar.settings(profile) }.getOrNull() }
    val scope = rememberCoroutineScope()
    var name by remember(profile.id) { mutableStateOf(profile.name) }
    var domain by remember(profile.id) { mutableStateOf(initial?.domain ?: profile.address) }
    var resolvers by remember(profile.id) { mutableStateOf(initial?.resolvers?.joinToString("\n").orEmpty()) }
    var transport by remember(profile.id) { mutableStateOf(initial?.transport ?: "auto") }
    var backups by remember(profile.id) { mutableStateOf(initial?.backups?.joinToString("\n").orEmpty()) }
    var tlsName by remember(profile.id) { mutableStateOf(initial?.tlsName.orEmpty()) }
    var mode by remember(profile.id) { mutableStateOf(initial?.mode ?: "cottenmax") }
    var modeMenu by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    fun lines(value: String) = value.lines().map { it.trim() }.filter { it.isNotEmpty() }
    fun leave() { if (!saving) discard = true }
    BackHandler { leave() }
    Column(Modifier.fillMaxSize().background(AppTheme.colors.background).testTag("edit_cotten_dns_screen")) {
        EditTopBar("CottenDNS", name, saving, { leave() }, { remove = true }) {
            val next = runCatching {
                com.example.vpn.sidecar.CottenDnsSidecar.withSettings(profile.copy(name = name.trim().ifBlank { "CottenDNS" }),
                    com.example.vpn.sidecar.CottenDnsSidecar.Settings(domain, profile.uuid, lines(resolvers), transport.trim(), lines(backups), tlsName, mode, initial?.method ?: 5))
            }.getOrElse { error = it.message ?: "Check the CottenDNS settings"; return@EditTopBar }
            saving = true
            scope.launch {
                val failure = onSave(next)
                saving = false
                if (failure == null) onBack() else error = failure
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (mode == "masterdns") {
                Hint(stringResource(R.string.ui_tunnel_mode_masterdns))
            } else {
                Box {
                    TextButton(onClick = { modeMenu = true }, enabled = !saving) {
                        Text(if (mode == "legacy") stringResource(R.string.ui_tunnel_mode_normal) else stringResource(R.string.ui_tunnel_mode_cottenmax))
                    }
                    DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.ui_normal)) }, onClick = { mode = "legacy"; modeMenu = false })
                        DropdownMenuItem(text = { Text("CottenMax") }, onClick = { mode = "cottenmax"; modeMenu = false })
                    }
                }
                Hint(stringResource(R.string.ui_cottenmax_requires_a_compatible_server))
            }
            error?.let { Text(it, color = AppTheme.colors.statusError) }
            EditField(stringResource(R.string.ui_name), name) { name = it }
            EditField(stringResource(R.string.ui_delegated_tunnel_domain), domain, monospace = true) { domain = it }
            EditField(stringResource(R.string.ui_resolvers_one_ip_port_per), resolvers, monospace = true, minLines = 3) { resolvers = it }
            EditField(stringResource(R.string.ui_dns_transport_auto_udp_tcp), transport, monospace = true) { transport = it }
            EditField(stringResource(R.string.ui_tls_certificate_name_optional_for), tlsName, monospace = true) { tlsName = it }
            EditField(stringResource(R.string.ui_backup_domains_on_compatible_servers), backups, monospace = true, minLines = 2) { backups = it }
            Hint(stringResource(R.string.ui_the_server_key_is_preserved))
            Hint(stringResource(R.string.ui_dot_and_doh_keep_the))
        }
    }
    if (discard) ConfirmDialog(stringResource(R.string.ui_discard_changes), stringResource(R.string.ui_unsaved_edits_will_be_lost), "Discard", { onBack() }, { discard = false })
    if (remove) ConfirmDialog(stringResource(R.string.ui_delete_node), stringResource(R.string.ui_remove_this_cottendns_profile), "Delete", { remove = false; onDelete() }, { remove = false })
}


@Composable
private fun SoarEditor(profile: VlessProfile, onBack: () -> Unit,
                       onSave: suspend (VlessProfile) -> String?, onDelete: () -> Unit) {
    val initial = remember(profile.id) { runCatching { com.example.vpn.sidecar.SoarSidecar.config(profile) }.getOrNull() }
    val scope = rememberCoroutineScope()
    var name by remember(profile.id) { mutableStateOf(profile.name) }
    var resolvers by remember(profile.id) { mutableStateOf(initial?.getJSONArray("resolvers")?.let { a ->
        (0 until a.length()).joinToString("\n") { a.getString(it) }
    }.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    BackHandler { if (!saving) discard = true }
    Column(Modifier.fillMaxSize().background(AppTheme.colors.background).testTag("edit_soar_screen")) {
        EditTopBar("SOAR", name, saving, { if (!saving) discard = true }, { remove = true }) {
            val next = runCatching { com.example.vpn.sidecar.SoarSidecar.withResolvers(profile.copy(name = name.trim().ifBlank { "SOAR" }), resolvers) }
                .getOrElse { error = "Check the resolver list: one IP[:port] per line, no duplicates, up to 64."; return@EditTopBar }
            saving = true
            scope.launch { val failure = onSave(next); saving = false; if (failure == null) onBack() else error = failure }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            error?.let { Text(it, color = AppTheme.colors.statusError) }
            EditField(stringResource(R.string.ui_name), name) { name = it }
            Hint("Server: ${profile.address}. Import a new soar:// link to change its domain or public key.")
            EditField(stringResource(R.string.ui_resolvers_one_ip_port_per), resolvers, monospace = true, minLines = 6) { resolvers = it }
            Hint(stringResource(R.string.ui_manual_resolvers_only_no_built))
        }
    }
    if (discard) ConfirmDialog(stringResource(R.string.ui_discard_changes), stringResource(R.string.ui_unsaved_edits_will_be_lost), "Discard", { onBack() }, { discard = false })
    if (remove) ConfirmDialog(stringResource(R.string.ui_delete_node), stringResource(R.string.ui_remove_this_soar_profile), "Delete", { remove = false; onDelete() }, { remove = false })
}

/** XHTTP split up/down (Xray `downloadSettings`): the download half from another address, often REALITY direct. */
@Composable
private fun XhttpSplitEditor(draft: VlessProfile, onChange: (VlessProfile) -> Unit) {
    val current = com.example.xray.XhttpSplit.of(draft)
    var on by remember { mutableStateOf(current != null) }
    EditSwitch(
        title = stringResource(R.string.ui_xhttp_split),
        subtitle = stringResource(R.string.ui_xhttp_split_sub),
        checked = on
    ) {
        on = it
        if (!it) onChange(com.example.xray.XhttpSplit.withDownload(draft, null))
    }
    if (!on) return
    val d = current ?: com.example.xray.XhttpSplit.Download(address = "")
    fun set(next: com.example.xray.XhttpSplit.Download) = onChange(com.example.xray.XhttpSplit.withDownload(draft, next))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        EditField(stringResource(R.string.ui_xhttp_split_address), d.address, Modifier.weight(1f)) { set(d.copy(address = it.trim())) }
        EditField(stringResource(R.string.ui_port), d.port.toString(), Modifier.width(92.dp), keyboardType = KeyboardType.Number) {
            set(d.copy(port = it.filter(Char::isDigit).take(5).toIntOrNull()?.coerceIn(1, 65535) ?: 443))
        }
    }
    EditDropdown("TLS", d.security, com.example.xray.XhttpSplit.SECURITIES) { set(d.copy(security = it)) }
    if (d.security != "none") EditField("SNI", d.sni) { set(d.copy(sni = it.trim())) }
    if (d.security == "reality") {
        EditField("publicKey (pbk)", d.publicKey, monospace = true) { set(d.copy(publicKey = it.trim())) }
        EditField("shortId (sid)", d.shortId, monospace = true) { set(d.copy(shortId = it.trim())) }
    }
    EditField(stringResource(R.string.ui_host), d.host) { set(d.copy(host = it.trim())) }
    EditField(stringResource(R.string.ui_path), d.path, monospace = true) { set(d.copy(path = it.trim())) }
}
