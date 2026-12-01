package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.browser.GodBrowser
import com.drfxai.maximus.core.chat.EphemeralTimer
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.drfxai.maximus.desktop.ui.icons.Outlined
import com.example.ui.theme.AppTheme
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/*
 * The Android GOD-mode tools: Secret chat (ui/chat/SecretChatScreen) and the hardened browser (ui/browser/GodBrowserScreen).
 *
 * Secret chat is the same honest preview as on Android: a 20-digit Atomic ID, local contacts with an auto-shred timer and
 * Delete all; no peer transport exists in either app, so nothing is ever sent. The contacts file is encrypted with
 * Windows DPAPI (current user).
 *
 * The browser cannot be a WebView on Windows (see docs/windows-android-parity.md, "GOD browser"), so it opens a separate,
 * sandboxed Microsoft Edge session: a throwaway profile in the app's folder, InPrivate, a PAC file that sends known
 * trackers to a closed port and everything else through the app's proxy (or the TUN adapter), WebRTC limited to proxied
 * paths, no sync, sign-in, extensions or background mode; Wipe closes those windows and deletes the profile.
 */

private fun copy(text: String) = runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }

private fun timerText(t: EphemeralTimer, lang: String) = when (t) {
    EphemeralTimer.OFF -> S3.OFF.t(lang)
    EphemeralTimer.ONE_MINUTE -> String.format(S3.T_MIN.t(lang), 1)
    EphemeralTimer.FIVE_MINUTES -> String.format(S3.T_MIN.t(lang), 5)
    EphemeralTimer.ONE_HOUR -> String.format(S3.T_HOUR.t(lang), 1)
    EphemeralTimer.TWENTY_FOUR_HOURS -> String.format(S3.T_HOUR.t(lang), 24)
}

@Composable
fun SecretChatScreen(c: AppController, lang: String, onBack: () -> Unit) {
    val book by c.s3.chatBook.collectAsState()
    val colors = AppTheme.colors
    var peer by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    var peerError by remember { mutableStateOf(false) }
    var confirmNuke by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            SettingsTopBar(AndroidStrings.GOD_SECRET_CHAT_PREVIEW.t(lang), AndroidStrings.UI_MESSAGING_IS_UNAVAILABLE_IN_THIS.t(lang), onBack = onBack)
            SettingsPageColumn {
                // My Atomic ID.
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colors.surfaceCard)
                    .border(1.dp, colors.primary.copy(alpha = 0.25f), RoundedCornerShape(20.dp)).padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconTile(Filled.Fingerprint)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Maximus Atomic ID", color = colors.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp)
                            Text(AndroidStrings.UI_MY_20_DIGIT_ATOMIC_ID.t(lang), color = colors.textMuted, fontSize = 12.sp)
                        }
                        StatusChip(AndroidStrings.UI_OFFLINE.t(lang), colors.statusWarning)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(ltr(book.myAtomicId), color = colors.textPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryButton(if (copied) AndroidStrings.UI_ATOMIC_ID_COPIED_TO_CLIPBOARD.t(lang) else S.COPY.t(lang), Filled.ContentCopy) { copy(book.myAtomicId); copied = true }
                        SecondaryButton(S3.NEW_IDENTITY.t(lang), Filled.Refresh) { c.s3.chatRegenerate(); copied = false }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(AndroidStrings.UI_LOCAL_IDENTIFIER_ONLY_AUTHENTICATED_KEY.t(lang), color = colors.textMuted, fontSize = 12.sp, lineHeight = 16.sp)
                }

                // Unavailable banner.
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.statusWarning.copy(alpha = 0.10f)).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Filled.Info, null, tint = colors.statusWarning, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(AndroidStrings.UI_MESSAGING_PREVIEW_UNAVAILABLE.t(lang), color = colors.textPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        Text(AndroidStrings.UI_MESSAGING_UNAVAILABLE_PEER_TRANSPORT_NOT.t(lang), color = colors.textSecondary, fontSize = 12.5.sp)
                    }
                }

                // Add a contact.
                SettingsSectionLabel(AndroidStrings.UI_SAVE_LOCAL_CONTACT.t(lang))
                SettingsGroup {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LtrField { Field(peer, { peer = it.filter { ch -> ch.isDigit() || ch == '-' }.take(24); peerError = false }, "XXXX-XXXX-XXXX-XXXX-XXXX", mono = true) }
                        Field(alias, { alias = it.take(40) }, AndroidStrings.UI_ALIAS_CONTACT_NAME_OPTIONAL.t(lang))
                        AnimatedVisibility(peerError, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                            Text(AndroidStrings.UI_PLEASE_ENTER_20_VALID_DIGITS.t(lang), color = colors.statusError, fontSize = 12.5.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PrimaryButton(AndroidStrings.UI_SAVE_LOCAL_CONTACT_ID.t(lang), Filled.PersonAdd, enabled = peer.isNotBlank()) {
                                if (c.s3.chatOpen(peer, alias) == null) peerError = true else { peer = ""; alias = "" }
                            }
                        }
                        Text(AndroidStrings.UI_THIS_SAVES_A_LOCAL_CONTACT.t(lang), color = colors.textMuted, fontSize = 12.sp)
                    }
                }

                // Contacts.
                SettingsSectionLabel(String.format(AndroidStrings.UI_LOCAL_CONTACTS.t(lang), book.conversations.size).let { if (lang == "fa") it else it.lowercase().replaceFirstChar(Char::uppercase) })
                SettingsGroup(Modifier.animateContentSize()) {
                    if (book.conversations.isEmpty()) Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Outlined.ChatBubbleOutline, null, tint = colors.textMuted, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(AndroidStrings.UI_NO_LOCAL_CONTACTS.t(lang), color = colors.textSecondary, fontSize = 13.5.sp)
                    }
                    book.conversations.forEachIndexed { i, conv ->
                        if (i > 0) SettingsDivider()
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(36.dp).clip(CircleShape).background(colors.primary.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                                Text(conv.peerAlias.take(1).uppercase(), color = colors.primary, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(conv.peerAlias, color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text(ltr(conv.peerAtomicId), color = colors.textMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                            }
                            // Auto-shred: tap to step through the timers (Android timer menu).
                            SettingsStatusChip(String.format(AndroidStrings.UI_AUTO_SHRED.t(lang), timerText(conv.ephemeralTimer, lang)), colors.primary, onClick = {
                                val all = EphemeralTimer.entries
                                c.s3.chatTimer(conv.id, all[(all.indexOf(conv.ephemeralTimer) + 1) % all.size])
                            })
                            Spacer(Modifier.width(6.dp))
                            RoundIconButton(Filled.DeleteOutline, AndroidStrings.UI_DELETE.t(lang), colors.statusError) { c.s3.chatDelete(conv.id) }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                SecondaryButton(AndroidStrings.UI_DELETE_ALL.t(lang), Filled.Delete, enabled = book.conversations.isNotEmpty(), accent = colors.statusError) { confirmNuke = true }
                SettingsFootnote(S3.CHAT_DPAPI.t(lang))
            }
        }
        ModalOverlay(confirmNuke, onDismiss = { confirmNuke = false }) {
            ConfirmCard(AndroidStrings.UI_DELETE_ALL_LOCAL_CONTACT_DATA.t(lang), S3.CHAT_NUKE_BODY.t(lang), AndroidStrings.UI_DELETE_ALL.t(lang), AndroidStrings.UI_CANCEL.t(lang),
                danger = true, onConfirm = { c.s3.chatNuke(); confirmNuke = false; c.message.value = AndroidStrings.UI_LOCAL_CONTACT_DATA_DELETED.t(lang) }, onCancel = { confirmNuke = false })
        }
    }
}

@Composable
fun GodBrowserScreen(c: AppController, lang: String, onBack: () -> Unit) {
    val colors = AppTheme.colors
    val settings by c.settings.collectAsState()
    val status by c.status.collectAsState()
    val tabs by c.s3.browserTabs.collectAsState()
    var input by remember { mutableStateOf("") }
    var notFound by remember { mutableStateOf(false) }
    val edge = remember { c.s3.edge() }
    val connected = status?.state == TunnelState.CONNECTED
    fun open(u: String) { notFound = !c.s3.browse(u) }
    Column(Modifier.fillMaxSize()) {
        SettingsTopBar(AndroidStrings.UI_HARDENED_BROWSER.t(lang), "GOD Mode Secure Sandbox", onBack = onBack)
        SettingsPageColumn {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colors.surfaceCard)
                .border(1.dp, Color(0xFFE11D48).copy(alpha = 0.35f), RoundedCornerShape(20.dp)).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.Security, null, tint = colors.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    LtrField { Field(input, { input = it.take(2048) }, AndroidStrings.UI_SEARCH_OR_TYPE_URL.t(lang), mono = true) }
                }
                Spacer(Modifier.width(10.dp))
                PrimaryButton(S3.BR_OPEN.t(lang), com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled.OpenInNew, enabled = input.isNotBlank() && edge != null) { open(input) }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusChip(AndroidStrings.UI_SANDBOX.t(lang), Color(0xFFE11D48), Color(0xFFE11D48).copy(alpha = 0.12f))
                Spacer(Modifier.width(8.dp))
                Text(String.format(AndroidStrings.UI_TRACKERS_BLOCKED_APP_TRAFFIC_FOLLOWS.t(lang), GodBrowser.TRACKERS.size), color = colors.textMuted, fontSize = 12.sp, maxLines = 2)
            }
            AnimatedVisibility(notFound || edge == null) {
                Text(S3.BR_NO_EDGE.t(lang), color = colors.statusError, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, start = 4.dp))
            }
            if (!connected) Text(S3.BR_NOT_CONNECTED.t(lang), color = colors.statusWarning, fontSize = 12.5.sp, modifier = Modifier.padding(top = 8.dp, start = 4.dp))

            SettingsSectionLabel(S3.BR_QUICK.t(lang))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("duckduckgo.com", "wikipedia.org", "news.ycombinator.com", "github.com").forEach { site ->
                    SettingsChip(ltr(site), false, { if (edge != null) open(site) else notFound = true })
                }
            }

            SettingsSectionLabel(S3.BR_PROTECTION.t(lang))
            SettingsGroup {
                Feature(Filled.DeleteOutline, S3.BR_F_PROFILE.t(lang), S3.BR_F_PROFILE_D.t(lang))
                SettingsDivider()
                Feature(Filled.Shield, S3.BR_F_TRACKERS.t(lang), String.format(S3.BR_F_TRACKERS_D.t(lang), GodBrowser.TRACKERS.size))
                SettingsDivider()
                Feature(Filled.VpnLock, S3.BR_F_WEBRTC.t(lang), S3.BR_F_WEBRTC_D.t(lang))
                SettingsDivider()
                Feature(Filled.Lock, S3.BR_F_NOSYNC.t(lang), S3.BR_F_NOSYNC_D.t(lang))
            }

            SettingsSectionLabel(S3.BR_WINDOW.t(lang))
            SettingsGroup {
                SettingsSwitchRow(S3.BR_APP_WINDOW.t(lang), settings.browserAppWindow, { on -> c.updateSettings { it.copy(browserAppWindow = on) } },
                    subtitle = S3.BR_APP_WINDOW_D.t(lang), icon = Filled.Layers)
            }

            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SecondaryButton(S3.BR_WIPE.t(lang), Filled.Delete, accent = colors.statusError) {
                    c.s3.wipeBrowser(); c.message.value = AndroidStrings.UI_SESSION_WIPED_CACHE_SHREDDED_CLEANLY.t(lang)
                }
                Spacer(Modifier.width(12.dp))
                if (tabs > 0) Text(String.format(S3.BR_SESSIONS.t(lang), tabs), color = colors.textMuted, fontSize = 12.5.sp)
            }
            SettingsFootnote(S3.BR_FOOT.t(lang))
        }
    }
}

@Composable
private fun Feature(icon: ImageVector, title: String, body: String) {
    val colors = AppTheme.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        SettingsIconTile(icon)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(body, color = colors.textMuted, fontSize = 12.5.sp, lineHeight = 17.sp)
        }
    }
}
