package com.example.ui.vip

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.ShoppingBag
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.vpn.subscription.VipAccounts
import kotlinx.coroutines.delay

/** How long a revealed recovery code stays on screen. */
private const val REVEAL_MS = 30_000L

@Composable
private fun planName(a: VipAccountUi): String =
    if (a.plan == "launch_free") stringResource(R.string.vip_plan_launch) else a.plan

/** "MXR-ABCDE-…-WXYZ" shown like a card number: the first group, two masked groups, the last four characters. */
internal fun maskRecoveryCode(code: String): String {
    val groups = code.trim().split('-').filter { it.isNotEmpty() }
    if (groups.size < 2) return code.take(4) + " •••• •••• " + code.takeLast(4)
    return groups.first() + " •••• •••• " + groups.last().takeLast(4)
}

/** The collapsed sheet: a grab handle and a 60-dp gold strip. Tap or drag it up to open the full card. */
@Composable
internal fun AccountPeek(c: VipPalette, a: VipAccountUi, persian: Boolean, modifier: Modifier, onOpen: () -> Unit) {
    val open = stringResource(R.string.vip_open_account)
    Column(
        modifier.fillMaxWidth().clip(VipShapes.sheet).background(c.surface1)
            .pointerInput(Unit) { detectVerticalDragGestures { _, drag -> if (drag < -12f) onOpen() } }
            .clickable(onClickLabel = open, role = Role.Button, onClick = onOpen)
            .navigationBarsPadding().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(Modifier.size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(c.surface3))
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth().height(60.dp).clip(VipShapes.card).background(GoldCardBrush).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            EmvChip(Modifier.size(30.dp, 22.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                VText(planName(a), c.onGold, 15.sp, FontWeight.ExtraBold)
                VText(
                    when {
                        a.status == VipAccounts.Status.REGISTERING || a.status == VipAccounts.Status.NONE -> stringResource(R.string.vip_account_setting_up)
                        a.freeMode -> stringResource(R.string.vip_account_free_badge)
                        else -> stringResource(R.string.vip_active_plan)
                    },
                    c.goldLabel, 12.sp, FontWeight.SemiBold
                )
            }
            if (a.status == VipAccounts.Status.READY) {
                DeviceCount(a, persian, c.onGold)
                Spacer(Modifier.width(10.dp))
            }
            Box(Modifier.size(32.dp).clip(CircleShape).background(c.onGold.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.ExpandLess, null, tint = c.onGold, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** "2 of 3" and three pips (filled = used). */
@Composable
private fun DeviceCount(a: VipAccountUi, persian: Boolean, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        VText(stringResource(R.string.vip_x_of_y, VipFormat.num(a.devices, persian), VipFormat.num(a.deviceLimit, persian)), color, 13.sp, FontWeight.Bold)
        Spacer(Modifier.width(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(a.deviceLimit.coerceIn(1, 6)) { i ->
                Box(Modifier.size(16.dp, 6.dp).clip(RoundedCornerShape(3.dp)).background(if (i < a.devices) color else color.copy(alpha = 0.22f)))
            }
        }
    }
}

/** The small EMV chip graphic on the gold card. */
@Composable
private fun EmvChip(modifier: Modifier) {
    Box(
        modifier.clip(RoundedCornerShape(6.dp))
            .background(Brush.linearGradient(listOf(Color(0xFFF6E3B0), Color(0xFFC9A35A), Color(0xFFE9CF8E))))
            .border(1.dp, Color(0x593C280A), RoundedCornerShape(6.dp))
            .drawBehind {
                val line = Color(0x4D3C280A)
                val w = 1.dp.toPx()
                drawLine(line, Offset(size.width / 3, 0f), Offset(size.width / 3, size.height), w)
                drawLine(line, Offset(size.width * 2 / 3, 0f), Offset(size.width * 2 / 3, size.height), w)
                drawLine(line, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), w)
            }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountSheet(c: VipPalette, a: VipAccountUi, persian: Boolean, actions: VipActions, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = c.surface1,
        scrimColor = Color.Black.copy(alpha = 0.66f),
        dragHandle = {
            Box(Modifier.padding(top = 10.dp, bottom = 4.dp).size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(c.surface3))
        }
    ) {
        AccountSheetContent(c, a, persian, actions, onDismiss)
    }
}

/** The full account: gold card, show/copy, devices, activation code, and the purchase that is not open yet. */
@Composable
internal fun AccountSheetContent(c: VipPalette, a: VipAccountUi, persian: Boolean, actions: VipActions, onClose: () -> Unit) {
    val context = LocalContext.current
    var reveal by rememberSaveable { mutableStateOf(false) }
    var copied by rememberSaveable { mutableStateOf(false) }
    var code by rememberSaveable { mutableStateOf("") }
    var emptyError by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(reveal) { if (reveal) { delay(REVEAL_MS); reveal = false } }
    LaunchedEffect(copied) { if (copied) { delay(2_000); copied = false } }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            VText(stringResource(R.string.vip_account_sheet_title), c.text1, 18.sp, FontWeight.ExtraBold, Modifier.weight(1f))
            val close = stringResource(R.string.vip_close)
            Box(
                Modifier.size(48.dp).clip(CircleShape).background(c.surface2).clickable(onClickLabel = close, role = Role.Button, onClick = onClose),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Rounded.Close, close, tint = c.text1, modifier = Modifier.size(20.dp)) }
        }
        Spacer(Modifier.height(12.dp))
        FullGoldCard(c, a, persian, reveal)
        Spacer(Modifier.height(12.dp))
        if (a.status == VipAccounts.Status.OFFLINE) {
            // Personal links are not on yet (server not set up or not answering): a calm note, never an error.
            VText(stringResource(R.string.vip_account_offline), c.text2, 13.sp, maxLines = 3, lineHeight = 19.sp)
            Spacer(Modifier.height(12.dp))
        }

        val recovery = a.recoveryCode
        Row(verticalAlignment = Alignment.CenterVertically) {
            Chip(c, if (reveal) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                stringResource(if (reveal) R.string.vip_account_hide else R.string.vip_account_show), enabled = recovery != null) { reveal = !reveal }
            Spacer(Modifier.width(8.dp))
            Chip(c, Icons.Rounded.ContentCopy, stringResource(if (copied) R.string.vip_copied_short else R.string.vip_account_copy), enabled = recovery != null) {
                if (recovery != null) { copySensitive(context, recovery); copied = true }
            }
            Spacer(Modifier.width(10.dp))
            Icon(Icons.Rounded.Lock, null, tint = c.text3, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            VText(stringResource(R.string.vip_recovery_keep_safe), c.text3, 12.sp, modifier = Modifier.weight(1f), maxLines = 2)
        }

        Spacer(Modifier.height(20.dp))
        DevicesSection(c, a, persian)

        Spacer(Modifier.height(20.dp))
        VText(stringResource(R.string.vip_have_code), c.text1, 14.sp, FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        val error = a.codeOk == false || emptyError
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).height(48.dp).clip(VipShapes.form).background(c.bg)
                    .border(if (error) 1.5.dp else 1.dp, if (error) c.error else c.surface3, VipShapes.form).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Key, null, tint = c.text3, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (code.isEmpty()) Ltr { VText("XXXX-XXXX", c.text3, 14.sp, family = FontFamily.Monospace) }
                    BasicTextField(
                        code, { code = it.take(64); emptyError = false }, singleLine = true, cursorBrush = SolidColor(c.gold),
                        textStyle = TextStyle(color = c.text1, fontSize = 14.sp, fontFamily = FontFamily.Monospace, letterSpacing = 0.4.sp),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (code.isBlank()) emptyError = true else actions.onSubmitCode(code) }),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier.height(48.dp).clip(VipShapes.form).background(c.goldCta)
                    .clickable(enabled = !a.codeBusy, role = Role.Button) { if (code.isBlank()) emptyError = true else actions.onSubmitCode(code) }
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center
            ) {
                if (a.codeBusy) CircularProgressIndicator(Modifier.size(18.dp), color = c.onGold, strokeWidth = 2.dp)
                else VText(stringResource(R.string.vip_account_activate), c.onGold, 14.sp, FontWeight.ExtraBold)
            }
        }
        Spacer(Modifier.height(6.dp))
        val helper = when {
            emptyError -> stringResource(R.string.vip_code_empty)
            a.codeMessage != null -> a.codeMessage
            else -> stringResource(R.string.vip_account_code_hint)
        }
        VText(helper, when { error -> c.error; a.codeOk == true -> c.success; a.codeMessage != null -> c.text2; else -> c.text3 }, 12.sp,
            maxLines = 3, lineHeight = 17.sp)

        Spacer(Modifier.height(16.dp))
        PurchaseSoon(c)
    }
}

/** The metallic gold card, 208 dp: wordmark and badge, plan, chip, recovery code in the card-number spot, devices. */
@Composable
private fun FullGoldCard(c: VipPalette, a: VipAccountUi, persian: Boolean, reveal: Boolean) {
    Box(
        Modifier.fillMaxWidth().height(208.dp).clip(VipShapes.card).background(GoldCardBrush)
            .drawBehind {
                drawRect(Brush.radialGradient(listOf(Color(0xB3FFF4D6), Color(0x00FFF4D6)), center = Offset(size.width * 0.85f, 0f), radius = size.width * 0.6f))
                // A faint brushed-metal hairline pattern.
                val step = 6.dp.toPx()
                var x = -size.height
                while (x < size.width) {
                    drawLine(Color(0x0DFFFFFF), Offset(x, size.height), Offset(x + size.height * 0.47f, 0f), 1f)
                    x += step
                }
            }
            .padding(20.dp)
    ) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Ltr { VText("MAXIMUS VIP", c.onGold, 13.sp, FontWeight.ExtraBold, letterSpacing = 3.sp) }
                Spacer(Modifier.weight(1f))
                if (a.freeMode) Box(
                    Modifier.height(28.dp).clip(VipShapes.pill).background(Color(0xE61B1407)).padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) { VText(stringResource(R.string.vip_account_free_badge), Color(0xFFF5DCA0), 11.sp, FontWeight.Bold) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    VText(stringResource(R.string.vip_active_plan), c.goldLabel, 11.sp, FontWeight.Bold)
                    VText(planName(a), c.onGold, 26.sp, FontWeight.ExtraBold, lineHeight = 36.sp)
                }
                EmvChip(Modifier.size(36.dp, 28.dp))
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Rounded.Wifi, null, tint = c.onGold.copy(alpha = 0.7f), modifier = Modifier.size(22.dp).rotate(90f))
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    VText(stringResource(R.string.vip_account_recovery), c.goldLabel, 11.sp, FontWeight.Bold)
                    val recovery = a.recoveryCode
                    val shown = when {
                        recovery == null && a.status == VipAccounts.Status.OFFLINE -> stringResource(R.string.vip_account_offline_short)
                        recovery == null -> "—"
                        reveal -> recovery
                        else -> maskRecoveryCode(recovery)
                    }
                    Ltr { VText(shown, c.onGold, 14.sp, FontWeight.Medium, family = FontFamily.Monospace, letterSpacing = 0.4.sp, lineHeight = 22.sp) }
                }
                Spacer(Modifier.width(8.dp))
                Column(horizontalAlignment = Alignment.End) {
                    VText(stringResource(R.string.vip_devices), c.goldLabel, 11.sp, FontWeight.Bold)
                    DeviceCount(a, persian, c.onGold)
                }
            }
        }
    }
}

@Composable
private fun Chip(c: VipPalette, icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.minimumInteractiveComponentSize().height(40.dp).clip(VipShapes.chip).background(c.surface2)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = if (enabled) c.goldText else c.disabled, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        VText(label, if (enabled) c.text1 else c.text3, 13.sp, FontWeight.Bold)
    }
}

/**
 * This phone and how many others share the account. The server already has GET /vip/devices and
 * DELETE /vip/devices/<id>, but [VipAccounts] does not call them yet, so other devices are shown as a count only.
 */
// TODO(vip-devices): list the account's devices from GET /vip/devices (signed, via VipAccounts) and add "Remove" with a
//  confirmation dialog that calls DELETE /vip/devices/<id>; the current device ("this_device": true) cannot be removed.
@Composable
private fun DevicesSection(c: VipPalette, a: VipAccountUi, persian: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        VText(stringResource(R.string.vip_devices), c.text2, 13.sp, FontWeight.SemiBold, Modifier.weight(1f))
        VText(stringResource(R.string.vip_x_of_y, VipFormat.num(a.devices, persian), VipFormat.num(a.deviceLimit, persian)), c.text1, 13.sp, FontWeight.Bold)
        val free = (a.deviceLimit - a.devices).coerceAtLeast(0)
        if (a.status == VipAccounts.Status.READY) {
            Dot(c.text2)
            VText(stringResource(R.string.vip_slots_free, VipFormat.num(free, persian)), c.text2, 13.sp)
        }
    }
    Spacer(Modifier.height(8.dp))
    Column(Modifier.fillMaxWidth().clip(VipShapes.card).background(c.surface2)) {
        DeviceRow(c, Icons.Rounded.PhoneAndroid, stringResource(R.string.vip_this_device)) {
            Box(Modifier.height(24.dp).clip(VipShapes.pill).background(c.success.copy(alpha = 0.14f)).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                VText(stringResource(R.string.vip_this_device_tag), c.success, 11.sp, FontWeight.Bold)
            }
        }
        val others = (a.devices - 1).coerceAtLeast(0)
        if (others > 0) {
            Box(Modifier.padding(horizontal = 12.dp).fillMaxWidth().height(1.dp).background(c.surface3))
            DeviceRow(c, Icons.Rounded.Devices, stringResource(R.string.vip_other_devices, VipFormat.num(others, persian))) {
                VText(stringResource(R.string.vip_remove_soon), c.text3, 12.sp)
            }
        }
    }
}

@Composable
private fun DeviceRow(c: VipPalette, icon: androidx.compose.ui.graphics.vector.ImageVector, name: String, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(c.surface1), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = c.goldText, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(10.dp))
        VText(name, c.text1, 14.sp, FontWeight.Bold, Modifier.weight(1f))
        trailing()
    }
}

/** "Buy a subscription · Soon": a dashed, disabled row that is announced as such and does nothing. */
@Composable
private fun PurchaseSoon(c: VipPalette) {
    val description = stringResource(R.string.vip_buy_soon_description)
    val dash = Color(0xFF7C88A6)
    Row(
        Modifier.fillMaxWidth().height(48.dp)
            .drawBehind {
                drawRoundRect(dash.copy(alpha = 0.6f), cornerRadius = CornerRadius(14.dp.toPx()),
                    style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))))
            }
            .clearAndSetSemantics { contentDescription = description; disabled() },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center
    ) {
        Icon(Icons.Rounded.ShoppingBag, null, tint = dash, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        VText(stringResource(R.string.vip_buy), dash, 14.sp, FontWeight.Bold)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.height(22.dp).clip(VipShapes.pill).background(c.surface2).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            VText(stringResource(R.string.vip_soon), c.text2, 11.sp, FontWeight.Bold)
        }
    }
}

/** Copies the recovery code and marks the clip sensitive, so Android 13+ hides it from the clipboard preview. */
private fun copySensitive(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText("MAXIMUS VIP", text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    }
    cm.setPrimaryClip(clip)
}
