package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.link.ConfigDraft
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.OutboundFields
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * The Android Add server / Edit configuration screens (ui/addserver/AddServerScreen, ui/servers/EditConfigScreen) as
 * one editor: protocol, SERVER BASICS, PROTOCOL & SECURITY, Transport, Certificate (fetch the SHA-256 fingerprint) and
 * Advanced, with the live "Valid … configuration" line, Save, and Android's "Discard changes?" guard. Every field maps
 * to the share link (core ConfigDraft), so what is saved is exactly what the parser and sing-box read.
 */

private fun protocolTitle(p: String) = when (p) { "ss" -> "Shadowsocks"; "hysteria2" -> "Hysteria2"; "tuic" -> "TUIC"; "wireguard" -> "WireGuard"
    "vmess" -> "VMess"; "trojan" -> "Trojan"; else -> "VLESS" }

/** The credential field's label for [protocol] (UUID, password or private key). */
fun credentialLabel(protocol: String, lang: String): String = when (protocol) {
    "vless", "vmess" -> AndroidStrings.UI_UUID_USER_ID.t(lang)
    "tuic" -> S3.ED_UUID_PASSWORD.t(lang)
    "wireguard" -> S3.ED_PRIVATE_KEY.t(lang)
    else -> S3.ED_PASSWORD.t(lang)
}

@Composable
fun ConfigEditorScreen(c: AppController, lang: String, node: Node?, onDone: () -> Unit) {
    val original = remember(node?.id) { node?.link?.let { ConfigDraft.fromLink(it) } ?: if (node == null) ConfigDraft.blank("vless") else null }
    // A config saved from JSON (no share link) has no field form: show what it holds and keep the JSON editor for it.
    if (original == null && node != null) { JsonOnlyNotice(c, lang, node, onDone); return }
    var d by remember(node?.id) { mutableStateOf(original!!) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var fpBusy by remember { mutableStateOf(false) }
    var fp by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val dirty = d != original
    val (checkError, parsed) = remember(d) { d.check() }
    val back = { if (dirty) confirmDiscard = true else onDone() }
    val colors = AppTheme.colors
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            SettingsTopBar(if (node == null) AndroidStrings.UI_ADD_A_SERVER.t(lang) else AndroidStrings.UI_EDIT_CONFIGURATION.t(lang),
                node?.name ?: protocolTitle(d.protocol), onBack = back)
            SettingsPageColumn {
                SettingsSectionLabel(AndroidStrings.UI_PROTOCOL.t(lang), first = true)
                SettingsChips(ConfigDraft.PROTOCOLS, d.protocol, ::protocolTitle, { p -> if (p != d.protocol) d = ConfigDraft.blank(p).copy(name = d.name, address = d.address, secret = d.secret) })

                SettingsSectionLabel(sentence(AndroidStrings.UI_SERVER_BASICS.t(lang), lang))
                SettingsGroup {
                    FieldBlock(AndroidStrings.UI_REMARKS.t(lang)) { Field(d.name, { d = d.copy(name = it.take(120)) }, AndroidStrings.UI_SERVER_NAME.t(lang)) }
                    Row(Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(2f)) { FieldBlock(AndroidStrings.UI_HOST_ADDRESS.t(lang)) { Field(d.address, { d = d.copy(address = it.trim()) }, "server.example.com", mono = true) } }
                        Box(Modifier.weight(1f)) { FieldBlock(AndroidStrings.UI_PORT.t(lang)) { Field(d.port, { v -> d = d.copy(port = v.filter(Char::isDigit).take(5)) }, "443", mono = true) } }
                    }
                    FieldBlock(credentialLabel(d.protocol, lang)) { Field(d.secret, { d = d.copy(secret = it.trim()) }, if (d.protocol in setOf("vless", "vmess")) "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx" else "", mono = true) }
                }

                SettingsSectionLabel(sentence(AndroidStrings.UI_PROTOCOL_SECURITY.t(lang), lang))
                SettingsGroup {
                    when (d.protocol) {
                        "vless" -> {
                            FieldBlock(AndroidStrings.UI_FLOW_E_G_XTLS_RPRX.t(lang)) { SettingsChips(ConfigDraft.FLOWS, d.flow, { it.ifEmpty { S3.NONE.t(lang) } }, { d = d.copy(flow = it) }) }
                            FieldBlock(AndroidStrings.UI_ENCRYPTION.t(lang)) { Field(d.encryption, { d = d.copy(encryption = it.trim()) }, "none", mono = true) }
                        }
                        "vmess" -> FieldBlock(AndroidStrings.UI_ENCRYPTION.t(lang)) { SettingsChips(ConfigDraft.VMESS_CIPHERS, d.encryption.ifEmpty { "auto" }, { it }, { d = d.copy(encryption = it) }) }
                        "ss" -> FieldBlock(AndroidStrings.UI_ENCRYPTION.t(lang)) { SettingsChips(ConfigDraft.SS_METHODS, d.encryption, { it }, { d = d.copy(encryption = it) }) }
                        else -> {}
                    }
                    if (d.protocol in setOf("vless", "vmess", "trojan")) {
                        FieldBlock(AndroidStrings.UI_SECURITY_LAYER.t(lang)) { SettingsChips(ConfigDraft.SECURITIES, d.security, { securityTitle(it, lang) }, { d = d.copy(security = it) }) }
                    }
                    if (d.security != "none" || d.protocol in setOf("hysteria2", "tuic")) {
                        FieldBlock(AndroidStrings.UI_SNI_SERVER_NAME.t(lang)) { Field(d.sni, { d = d.copy(sni = it.trim()) }, "www.example.com", mono = true) }
                        if (d.protocol !in setOf("hysteria2", "tuic")) FieldBlock(AndroidStrings.UI_FINGERPRINT.t(lang)) {
                            SettingsChips(ConfigDraft.FINGERPRINTS, d.fingerprint, { it.ifEmpty { S3.NONE.t(lang) } }, { d = d.copy(fingerprint = it) }) }
                        // cipherSuites take effect with the "unsafe" fingerprint (plain Go TLS); uTLS fixes its own list.
                        if (d.security == "tls" && d.protocol in setOf("vless", "trojan")) FieldBlock(AndroidStrings.UI_CIPHER_SUITES.t(lang)) {
                            Field(d.cipherSuites, { d = d.copy(cipherSuites = it.trim()) }, "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256:…", mono = true) }
                        FieldBlock("ALPN") { SettingsChips(ConfigDraft.ALPNS, d.alpn, { it.ifEmpty { S3.NONE.t(lang) } }, { d = d.copy(alpn = it) }) }
                    }
                    if (d.security == "reality") {
                        FieldBlock(AndroidStrings.UI_PUBLIC_KEY_PBK.t(lang)) { Field(d.publicKey, { d = d.copy(publicKey = it.trim()) }, "", mono = true) }
                        Row(Modifier.fillMaxWidth()) {
                            Box(Modifier.weight(1f)) { FieldBlock(AndroidStrings.UI_SHORT_ID_SID.t(lang)) { Field(d.shortId, { d = d.copy(shortId = it.trim()) }, "", mono = true) } }
                            Box(Modifier.weight(1f)) { FieldBlock("SpiderX (spx)") { Field(d.spiderX, { d = d.copy(spiderX = it.trim()) }, "/", mono = true) } }
                        }
                    }
                    if (d.protocol == "hysteria2") FieldBlock(S3.ED_OBFS.t(lang)) { Field(d.obfsPassword, { d = d.copy(obfsPassword = it.trim()) }, "", mono = true) }
                    if (d.protocol == "wireguard") {
                        FieldBlock(AndroidStrings.UI_SERVER_PUBLIC_KEY.t(lang)) { Field(d.peerPublicKey, { d = d.copy(peerPublicKey = it.trim()) }, "", mono = true) }
                        FieldBlock(S3.ED_LOCAL_ADDRESS.t(lang)) { Field(d.localAddress, { d = d.copy(localAddress = it.trim()) }, "10.0.0.2/32", mono = true) }
                    }
                    if (d.protocol in setOf("wireguard") || (d.security == "none" && d.protocol in setOf("ss"))) SettingsFootnote(S3.ED_NO_TLS.t(lang), Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }

                if (d.protocol in setOf("vless", "vmess", "trojan")) {
                    SettingsSectionLabel(AndroidStrings.UI_TRANSPORT.t(lang))
                    SettingsGroup {
                        FieldBlock(AndroidStrings.UI_NETWORK_2.t(lang)) { SettingsChips(ConfigDraft.NETWORKS, d.network, { networkTitle(it) }, { d = d.copy(network = it) }) }
                        if (d.network in setOf("ws", "httpupgrade", "http", "xhttp")) {
                            FieldBlock(AndroidStrings.UI_HOST_HEADER.t(lang)) { Field(d.host, { d = d.copy(host = it.trim()) }, "cdn.example.com", mono = true) }
                            FieldBlock(AndroidStrings.UI_PATH.t(lang)) { Field(d.path, { d = d.copy(path = it.trim()) }, "/", mono = true) }
                        }
                        if (d.network == "grpc") FieldBlock(AndroidStrings.UI_SERVICE_NAME_2.t(lang)) { Field(d.serviceName, { d = d.copy(serviceName = it.trim()) }, "grpc", mono = true) }
                        if (d.network == "xhttp") FieldBlock(AndroidStrings.UI_XHTTP_MODE.t(lang)) {
                            SettingsChips(ConfigDraft.XHTTP_MODES, d.xhttpMode, { it.ifEmpty { "auto" } }, { d = d.copy(xhttpMode = it) }) }
                    }
                }

                if (d.security == "tls" || d.protocol in setOf("hysteria2", "tuic")) {
                    SettingsSectionLabel(AndroidStrings.UI_CERTIFICATE_ECH.t(lang))
                    SettingsGroup {
                        SettingsSwitchRow(AndroidStrings.UI_VERIFY_PEER_CERTIFICATE_BY_NAME.t(lang), !d.allowInsecure, { d = d.copy(allowInsecure = !it) },
                            subtitle = if (d.allowInsecure) S3.ED_INSECURE.t(lang) else null, icon = Filled.VerifiedUser)
                        SettingsDivider()
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(AndroidStrings.UI_CERTIFICATE_FINGERPRINT_SHA_256.t(lang), color = colors.textPrimary, fontSize = 14.sp, maxLines = 1)
                                Text(fp?.let { ltr(it.chunked(2).joinToString(":").take(47) + "…") } ?: S3.ED_FP_HINT.t(lang), color = colors.textMuted, fontSize = 12.sp, maxLines = 2)
                            }
                            if (fpBusy) CircularProgressIndicator(Modifier.size(18.dp), color = colors.primary, strokeWidth = 2.dp)
                            else SecondaryButton(AndroidStrings.UI_FETCH_CERTIFICATE_FINGERPRINT.t(lang), Filled.Fingerprint, enabled = d.address.isNotBlank() && d.portNumber != null) {
                                fpBusy = true
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) { c.s3.fetchFingerprint(d.address, d.portNumber!!, d.sni.ifBlank { d.address }) }
                                    fp = r.getOrNull(); if (r.isFailure) error = S3.ED_FP_FAILED.t(lang); fpBusy = false
                                }
                            }
                        }
                    }
                }

                SettingsAdvanced(AndroidStrings.UI_ADVANCED_CONFIGURATION.t(lang)) {
                    SettingsGroup {
                        Column(Modifier.padding(16.dp)) {
                            Text(S3.ED_LINK.t(lang), color = colors.textSecondary, fontSize = 12.5.sp)
                            Spacer(Modifier.height(6.dp))
                            Text(ltr(d.toLink()), color = colors.textLight, fontSize = 12.sp, maxLines = 6, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                            if (d.extras.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Text(String.format(S3.ED_EXTRAS.t(lang), d.extras.keys.joinToString(", ")), color = colors.textMuted, fontSize = 12.sp, maxLines = 3)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                val valid = parsed != null
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background((if (valid) colors.statusConnected else colors.statusWarning).copy(alpha = 0.10f)).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (valid) Filled.CheckCircle else Filled.Info, null, tint = if (valid) colors.statusConnected else colors.statusWarning, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(if (valid) String.format(AndroidStrings.UI_VALID_CONFIGURATION.t(lang), protocolTitle(d.protocol), networkTitle(d.network))
                        else editorError(checkError, lang), color = colors.textPrimary, fontSize = 13.sp, maxLines = 3)
                }
                AnimatedVisibility(error != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    Text(error.orEmpty(), color = colors.statusError, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, start = 4.dp))
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PrimaryButton(AndroidStrings.UI_SAVE_SERVER.t(lang), Filled.Check, enabled = valid && (dirty || node == null)) {
                        val e = c.s3.saveDraft(node, d)
                        if (e == null) { c.message.value = String.format(AndroidStrings.UI_SERVER_SAVED.t(lang), d.name.ifBlank { d.address }); onDone() } else error = editorError(e, lang)
                    }
                    SecondaryButton(AndroidStrings.UI_CANCEL.t(lang), null) { back() }
                }
            }
        }
        ModalOverlay(confirmDiscard, onDismiss = { confirmDiscard = false }) {
            ConfirmCard(AndroidStrings.UI_DISCARD_CHANGES.t(lang), AndroidStrings.UI_YOUR_EDITS_TO_THIS_NODE.t(lang), AndroidStrings.UI_DISCARD.t(lang),
                AndroidStrings.UI_CANCEL.t(lang), danger = true, onConfirm = { confirmDiscard = false; onDone() }, onCancel = { confirmDiscard = false })
        }
    }
}

/** A config saved as sing-box JSON: what it holds, and the JSON editor that already exists for it. */
@Composable
private fun JsonOnlyNotice(c: AppController, lang: String, node: Node, onDone: () -> Unit) {
    val s = remember(node.id) { OutboundFields.summary(node.outbound) }
    Column(Modifier.fillMaxSize()) {
        SettingsTopBar(AndroidStrings.UI_EDIT_CONFIGURATION.t(lang), node.name, onBack = onDone)
        SettingsPageColumn {
            SettingsGroup {
                s.forEach { (k, v) -> SettingsInfoLine(k, ltr(v)) }
            }
            SettingsFootnote(S3.ED_JSON_ONLY.t(lang))
        }
    }
}

/** A small confirm dialog in the app's card style. */
@Composable
internal fun ConfirmCard(title: String, body: String, confirm: String, cancel: String, danger: Boolean, onConfirm: () -> Unit, onCancel: () -> Unit) {
    val colors = AppTheme.colors
    Column(Modifier.widthIn(max = 420.dp).clip(RoundedCornerShape(24.dp)).background(colors.surface).padding(24.dp)) {
        Text(title, color = colors.textPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        Text(body, color = colors.textSecondary, fontSize = 14.sp, lineHeight = 20.sp)
        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
            SecondaryButton(cancel, null) { onCancel() }
            SecondaryButton(confirm, null, accent = if (danger) colors.statusError else colors.primary) { onConfirm() }
        }
    }
}

@Composable
private fun FieldBlock(label: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Text(label, color = AppTheme.colors.textSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 4.dp, bottom = 6.dp), maxLines = 1)
        content()
    }
}

private fun sentence(s: String, lang: String) = if (lang == "fa") s else s.lowercase().replaceFirstChar { it.uppercase() }.replace("&", "&")
private fun securityTitle(s: String, lang: String) = when (s) { "tls" -> "TLS"; "reality" -> "REALITY"; else -> S3.NONE.t(lang) }
private fun networkTitle(n: String) = when (n) { "ws" -> "WebSocket"; "grpc" -> "gRPC"; "httpupgrade" -> "HTTPUpgrade"; "http" -> "HTTP/2"; "xhttp" -> "XHTTP"
    "udp" -> "UDP"; else -> "TCP" }

/** The core's English check messages, worded in the app language. */
fun editorError(e: String?, lang: String): String = when {
    e == null -> ""
    e.startsWith("Address") -> S3.ED_ERR_ADDRESS.t(lang)
    e.startsWith("Port") -> S3.ED_ERR_PORT.t(lang)
    e.startsWith("The credential") -> S3.ED_ERR_SECRET.t(lang)
    e.startsWith("REALITY") -> S3.ED_ERR_PBK.t(lang)
    else -> (if (lang == "fa") "کانفیگ نامعتبر است: " else "Not a valid config: ") + ltr(e)
}
