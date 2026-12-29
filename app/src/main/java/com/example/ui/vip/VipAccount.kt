package com.example.ui.vip

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
import kotlinx.coroutines.launch

/** How long a revealed recovery code stays on screen. */
private const val REVEAL_MS = 30_000L

@Composable
private fun planName(a: VipAccountUi): String = when (a.plan) {
    "launch_free" -> stringResource(R.string.vip_plan_launch)
    "trial", "trial3" -> stringResource(R.string.vip_plan_trial)
    "vip_1m" -> stringResource(R.string.vip_plan_vip_1m)
    "vip_3m" -> stringResource(R.string.vip_plan_vip_3m)
    else -> a.plan
}

/** The plan as the card names it: "Free mode", "Trial · 72h test", "VIP 1 month"… */
@Composable
internal fun planTitle(a: VipAccountUi, s: VipPlan.Status, persian: Boolean): String = when (s.kind) {
    VipPlan.Kind.FREE_MODE -> stringResource(R.string.vip_plan_free_mode)
    VipPlan.Kind.TRIAL_72H -> stringResource(R.string.vip_plan_trial_72h, VipFormat.num((a.store?.trial3Hours ?: 0).takeIf { it > 0 } ?: 72, persian))
    else -> planName(a)
}

/** "2 days", "5 hours" or "Expired": the big number on the card. */
@Composable
internal fun timeLeft(s: VipPlan.Status, persian: Boolean): String {
    val res = LocalContext.current.resources
    return when {
        s.expired -> stringResource(R.string.vip_expired)
        s.lessThanADay -> res.getQuantityString(R.plurals.vip_hours_n, s.hoursLeft, VipFormat.num(s.hoursLeft, persian))
        else -> res.getQuantityString(R.plurals.vip_days_n, s.daysLeft, VipFormat.num(s.daysLeft, persian))
    }
}

/** A thin bar: how much of the plan is still left (full = just started). */
@Composable
private fun LeftBar(remaining: Float, color: Color, track: Color, modifier: Modifier) {
    Box(modifier.height(5.dp).clip(RoundedCornerShape(3.dp)).background(track)) {
        Box(Modifier.fillMaxWidth(remaining.coerceIn(0.02f, 1f)).height(5.dp).clip(RoundedCornerShape(3.dp)).background(color))
    }
}

/** The plan's remaining time, or null while setting up or in free (launch) mode, where no end is enforced. */
internal fun planTimeOf(a: VipAccountUi, persian: Boolean, now: Long = System.currentTimeMillis()): VipFormat.PlanTime? {
    if (a.freeMode || a.status == VipAccounts.Status.REGISTERING || a.status == VipAccounts.Status.NONE) return null
    return VipFormat.planTime(a.planExpires, a.expired, now, persian)
}

/**
 * The plan's time. On the full card ([short] false) it takes two lines, "30 days left" over "until 25 Jan 2027", so the
 * end date is never cut off next to the chip; the collapsed strip keeps one line, "3 days left • until 8 Dey", without
 * the year.
 */
@Composable
private fun PlanTimeLine(t: VipFormat.PlanTime, persian: Boolean, color: Color, size: androidx.compose.ui.unit.TextUnit, short: Boolean) {
    val left = when (t.left) {
        VipFormat.PlanLeft.NO_EXPIRY -> stringResource(R.string.vip_plan_no_expiry)
        VipFormat.PlanLeft.DAYS -> stringResource(R.string.vip_plan_days_left, VipFormat.num(t.days, persian))
        VipFormat.PlanLeft.ONE_DAY -> stringResource(R.string.vip_plan_one_day_left)
        VipFormat.PlanLeft.UNDER_A_DAY -> stringResource(R.string.vip_plan_under_a_day)
        VipFormat.PlanLeft.EXPIRED -> stringResource(R.string.vip_plan_expired)
    }
    val date = if (short) t.shortDate else t.date
    val until = if (date.isEmpty()) "" else
        stringResource(if (t.left == VipFormat.PlanLeft.EXPIRED) R.string.vip_plan_ended_on else R.string.vip_plan_until, date)
    if (!short) {
        Column {
            VText(left, color, size, FontWeight.SemiBold)
            if (until.isNotEmpty()) VText(until, color.copy(alpha = color.alpha * 0.8f), size * 0.92f, FontWeight.Medium)
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        VText(left, color, size, FontWeight.SemiBold, Modifier.weight(1f, fill = false))
        if (until.isNotEmpty()) {
            Dot(color)
            VText(until, color, size, FontWeight.SemiBold, Modifier.weight(1f, fill = false))
        }
    }
}

/** "MXR-ABCDE-…-WXYZ" shown like a card number: the first group, two masked groups, the last four characters. */
internal fun maskRecoveryCode(code: String): String {
    val groups = code.trim().split('-').filter { it.isNotEmpty() }
    if (groups.size < 2) return code.take(4) + " •••• •••• " + code.takeLast(4)
    return groups.first() + " •••• •••• " + groups.last().takeLast(4)
}

/**
 * The collapsed sheet: a grab handle and the gold strip with the active plan and the time it has left ("3 days left •
 * until 8 Dey"). Tap or drag it up to open the full card.
 */
@Composable
internal fun AccountPeek(c: VipPalette, a: VipAccountUi, persian: Boolean, modifier: Modifier, onOpen: () -> Unit) {
    val open = stringResource(R.string.vip_open_account)
    val now = remember(a) { System.currentTimeMillis() }
    val plan = a.planStatus(now)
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
            Modifier.fillMaxWidth().height(64.dp)
                .shadow(12.dp, VipShapes.card, ambientColor = c.gold.copy(alpha = 0.5f), spotColor = c.gold.copy(alpha = 0.5f))
                .clip(VipShapes.card).background(GoldCardBrush).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            EmvChip(Modifier.size(30.dp, 22.dp))
            Spacer(Modifier.width(10.dp))
            val time = planTimeOf(a, persian)
            Column(Modifier.weight(1f)) {
                VText(planTitle(a, plan, persian), c.onGold, 15.sp, FontWeight.ExtraBold)
                if (time != null) PlanTimeLine(time, persian, c.goldLabel, 12.sp, short = true)
                else VText(
                    when {
                        a.status == VipAccounts.Status.REGISTERING || a.status == VipAccounts.Status.NONE -> stringResource(R.string.vip_account_setting_up)
                        plan.blocked -> stringResource(R.string.vip_account_blocked_short)
                        a.freeMode -> stringResource(R.string.vip_account_free_badge)
                        else -> stringResource(R.string.vip_active_plan)
                    },
                    c.goldLabel, 12.sp, FontWeight.SemiBold
                )
            }
            if (a.status == VipAccounts.Status.READY) {
                // With the plan's time on the strip, the device count drops its pips to leave room.
                DeviceCount(a, persian, c.onGold, pips = time == null)
                Spacer(Modifier.width(10.dp))
            }
            Box(Modifier.size(28.dp).clip(CircleShape).background(c.onGold.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.ExpandLess, null, tint = c.onGold, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** "2 of 3" and three pips (filled = used). */
@Composable
private fun DeviceCount(a: VipAccountUi, persian: Boolean, color: Color, pips: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        VText(stringResource(R.string.vip_x_of_y, VipFormat.num(a.devices, persian), VipFormat.num(a.deviceLimit, persian)), color, 13.sp, FontWeight.Bold)
        if (pips) {
            Spacer(Modifier.width(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                repeat(a.deviceLimit.coerceIn(1, 6)) { i ->
                    Box(Modifier.size(16.dp, 6.dp).clip(RoundedCornerShape(3.dp)).background(if (i < a.devices) color else color.copy(alpha = 0.22f)))
                }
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

/** The full account: gold card, show/copy, devices with removal, activation code, and in-app purchase. */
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

        if (a.status == VipAccounts.Status.READY) {
            PlanSection(c, a, persian)
            Spacer(Modifier.height(16.dp))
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
        DevicesSection(c, a, persian, actions)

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
        TrialSection(c, a, persian, actions)
        PurchaseSection(c, a, persian, actions)
        ShareMaximusSection(c)
    }
}

/**
 * The subscription at a glance: which plan, how long it has left, when it ends (solar Hijri date in Persian) and a
 * bar of the time left. Free mode says nothing expires; an expired plan points at the buy button below.
 */
@Composable
private fun PlanSection(c: VipPalette, a: VipAccountUi, persian: Boolean) {
    val locale = rememberVipLocale()
    val plan = a.planStatus(remember(a) { System.currentTimeMillis() })
    Column(Modifier.fillMaxWidth().clip(VipShapes.card).background(c.surface2).padding(14.dp)) {
        VText(stringResource(R.string.vip_subscription_title), c.text2, 13.sp, FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        Row {
            Column(Modifier.weight(1f)) {
                VText(stringResource(R.string.vip_sub_type), c.text3, 11.sp, FontWeight.SemiBold)
                VText(planTitle(a, plan, persian), c.text1, 15.sp, FontWeight.ExtraBold, maxLines = 2, lineHeight = 21.sp)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                VText(stringResource(R.string.vip_sub_left), c.text3, 11.sp, FontWeight.SemiBold)
                VText(
                    if (plan.hasExpiry) timeLeft(plan, persian) else stringResource(R.string.vip_no_expiry),
                    when { plan.expired -> c.error; plan.hasExpiry && plan.daysLeft <= 3 -> c.warning; plan.hasExpiry -> c.success; else -> c.text1 },
                    15.sp, FontWeight.ExtraBold, maxLines = 2, lineHeight = 21.sp, align = androidx.compose.ui.text.style.TextAlign.End
                )
            }
        }
        if (plan.hasExpiry) {
            plan.remaining?.let { r ->
                Spacer(Modifier.height(10.dp))
                LeftBar(r, if (plan.expired) c.error else c.gold, c.surface3, Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(8.dp))
            VText(
                stringResource(if (plan.expired) R.string.vip_sub_expired_on else R.string.vip_sub_expires, VipPlan.fullDate(plan.expiresAt, locale)),
                c.text2, 12.sp
            )
        }
        if (plan.expired) {
            Spacer(Modifier.height(4.dp))
            VText(stringResource(R.string.vip_expired_hint), c.error, 12.sp, maxLines = 2, lineHeight = 17.sp)
        }
        if (plan.blocked) {
            Spacer(Modifier.height(4.dp))
            VText(stringResource(R.string.vip_account_blocked), c.error, 12.sp, maxLines = 3, lineHeight = 17.sp)
        }
    }
}

/**
 * The one-time 72-hour test ("trial3_days" from GET /vip/store): what it gives and a button that asks the Worker for
 * it (POST /vip/trial). Once granted or used it stays visible, marked used, so the user knows it was had.
 */
@Composable
private fun TrialSection(c: VipPalette, a: VipAccountUi, persian: Boolean, actions: VipActions) {
    val store = a.store ?: return
    if (store.trial3Days <= 0) return
    val hours = VipFormat.num(store.trial3Hours, persian)
    val used = a.trial72hClaimed
    Column(
        Modifier.fillMaxWidth().clip(VipShapes.card)
            .background(Brush.linearGradient(listOf(c.gold.copy(alpha = if (used) 0.06f else 0.16f), c.surface2)))
            .border(1.dp, c.gold.copy(alpha = if (used) 0.25f else 0.6f), VipShapes.card).padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Timer, null, tint = c.goldText, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            VText(stringResource(R.string.vip_trial_title, hours), c.text1, 15.sp, FontWeight.ExtraBold, Modifier.weight(1f))
            if (used) Box(Modifier.height(22.dp).clip(VipShapes.pill).background(c.surface3).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                VText(stringResource(R.string.vip_trial_used_badge), c.text2, 11.sp, FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(6.dp))
        VText(stringResource(R.string.vip_trial_body, VipFormat.num(store.trial3Days, persian)), c.text2, 12.sp, maxLines = 3, lineHeight = 18.sp)
        if (!used) {
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier.fillMaxWidth().height(44.dp).clip(VipShapes.form).background(c.goldCta)
                    .clickable(enabled = !a.trialBusy && a.status == VipAccounts.Status.READY, role = Role.Button) { actions.onClaimTrial() },
                contentAlignment = Alignment.Center
            ) {
                if (a.trialBusy) CircularProgressIndicator(Modifier.size(18.dp), color = c.onGold, strokeWidth = 2.dp)
                else VText(stringResource(R.string.vip_trial_action, hours), c.onGold, 14.sp, FontWeight.ExtraBold)
            }
        }
        a.trialMessage?.let { m ->
            Spacer(Modifier.height(8.dp))
            VText(m, when (a.trialOk) { true -> c.success; false -> c.error; null -> c.text2 }, 12.sp, maxLines = 3, lineHeight = 17.sp)
        }
    }
    Spacer(Modifier.height(8.dp))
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
                // The plan's time is on the card below the plan name, so the badge only marks free (launch) mode.
                if (a.freeMode) Box(
                    Modifier.height(28.dp).clip(VipShapes.pill).background(Color(0xE61B1407)).padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) { VText(stringResource(R.string.vip_account_free_badge), Color(0xFFF5DCA0), 11.sp, FontWeight.Bold) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    VText(stringResource(R.string.vip_active_plan), c.goldLabel, 11.sp, FontWeight.Bold)
                    VText(planTitle(a, a.planStatus(remember(a) { System.currentTimeMillis() }), persian), c.onGold, 26.sp, FontWeight.ExtraBold, lineHeight = 32.sp)
                    planTimeOf(a, persian)?.let { PlanTimeLine(it, persian, c.onGold, 13.sp, short = false) }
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
 * This phone and the account's other devices, listed from GET /vip/devices. Every other device
 * can be removed here (DELETE /vip/devices/<id>, after a confirmation); this phone cannot remove
 * itself, so an extra device left by an old recovery is always removable from the phone in hand.
 */
@Composable
private fun DevicesSection(c: VipPalette, a: VipAccountUi, persian: Boolean, actions: VipActions) {
    var removeTarget by remember { mutableStateOf<String?>(null) }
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
        val others = a.deviceItems.filter { !it.thisDevice }
        others.forEach { device ->
            Box(Modifier.padding(horizontal = 12.dp).fillMaxWidth().height(1.dp).background(c.surface3))
            DeviceRow(c, Icons.Rounded.Devices, stringResource(R.string.vip_other_device, device.id.take(6))) {
                Box(
                    Modifier.height(32.dp).clip(VipShapes.pill).background(c.errorBg)
                        .clickable(enabled = !a.devicesBusy, role = Role.Button) { removeTarget = device.id }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (a.devicesBusy) CircularProgressIndicator(Modifier.size(14.dp), color = c.error, strokeWidth = 2.dp)
                    else VText(stringResource(R.string.vip_remove), c.error, 12.sp, FontWeight.Bold)
                }
            }
        }
        if (others.isEmpty() && a.devices > 1) {
            Box(Modifier.padding(horizontal = 12.dp).fillMaxWidth().height(1.dp).background(c.surface3))
            DeviceRow(c, Icons.Rounded.Devices, stringResource(R.string.vip_other_devices, VipFormat.num(a.devices - 1, persian))) {
                VText(
                    stringResource(if (a.devicesBusy) R.string.vip_devices_loading else R.string.vip_devices_retry),
                    c.goldText, 12.sp, FontWeight.Bold,
                    Modifier.clickable(enabled = !a.devicesBusy, role = Role.Button) { actions.onRefreshAccount() }
                )
            }
        }
    }
    removeTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            containerColor = c.surface1,
            title = { VText(stringResource(R.string.vip_remove_device_title), c.text1, 16.sp, FontWeight.ExtraBold, maxLines = 2) },
            text = { VText(stringResource(R.string.vip_remove_device_text), c.text2, 13.sp, maxLines = 4, lineHeight = 19.sp) },
            confirmButton = {
                VText(
                    stringResource(R.string.vip_remove), c.error, 14.sp, FontWeight.ExtraBold,
                    Modifier.clickable(role = Role.Button) { removeTarget = null; actions.onRemoveDevice(target) }.padding(8.dp)
                )
            },
            dismissButton = {
                VText(
                    stringResource(R.string.vip_cancel), c.text2, 14.sp, FontWeight.Bold,
                    Modifier.clickable(role = Role.Button) { removeTarget = null }.padding(8.dp)
                )
            }
        )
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

/** "2", "2.8", "5": a live price without trailing zeros. */
private fun priceText(value: Double): String =
    if (value == value.toLong().toDouble()) value.toLong().toString()
    else value.toString().trimEnd('0').trimEnd('.')

/**
 * "Buy a subscription": a gold button wrapped in a pulsing neon glow. It opens the live store
 * (plans and prices from GET /vip/store) inside the sheet: pick a plan and a payment method,
 * create the order, pay the exact amount, paste the transaction hash, and the server verifies
 * it on-chain and applies the plan to this account. Card-to-card stays "coming soon".
 */
@Composable
private fun PurchaseSection(c: VipPalette, a: VipAccountUi, persian: Boolean, actions: VipActions) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    var plan by rememberSaveable { mutableStateOf("vip_1m") }
    var method by rememberSaveable { mutableStateOf("usdt_bep20") }
    var tx by rememberSaveable { mutableStateOf("") }
    var giftRecipient by rememberSaveable { mutableStateOf("") }
    var giftCopied by rememberSaveable { mutableStateOf(false) }
    var addressCopied by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(addressCopied) { if (addressCopied) { delay(2_000); addressCopied = false } }

    // The neon halo: a soft gold glow breathing around the button.
    val pulse = rememberInfiniteTransition(label = "vip-buy-neon")
    val glow by pulse.animateFloat(
        initialValue = 0.45f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_400), RepeatMode.Reverse), label = "vip-buy-glow"
    )
    val description = stringResource(R.string.vip_buy_description)
    Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp)) {
        Box(
            Modifier.fillMaxWidth().height(54.dp)
                .shadow(22.dp, VipShapes.form, ambientColor = c.gold.copy(alpha = glow), spotColor = c.gold.copy(alpha = glow))
                .clip(VipShapes.form).background(c.goldCta)
                .border(1.5.dp, Brush.linearGradient(listOf(c.goldShine, c.gold, c.goldShine)), VipShapes.form)
                .clickable(role = Role.Button, onClickLabel = description) {
                    open = !open
                    if (open) actions.onRefreshAccount()
                },
            contentAlignment = Alignment.Center
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.ShoppingBag, null, tint = c.onGold, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                VText(stringResource(R.string.vip_buy), c.onGold, 15.sp, FontWeight.ExtraBold)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.height(22.dp).clip(VipShapes.pill).background(c.onGold.copy(alpha = 0.16f)).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                    VText(stringResource(R.string.vip_buy_unlimited), c.onGold, 11.sp, FontWeight.Bold)
                }
            }
        }
    }

    if (!open) return
    Spacer(Modifier.height(8.dp))
    Column(
        Modifier.fillMaxWidth().clip(VipShapes.card).background(c.surface2)
            .border(1.dp, c.gold.copy(alpha = 0.45f), VipShapes.card).padding(14.dp)
    ) {
        val store = a.store
        when {
            store == null -> {
                VText(stringResource(R.string.vip_buy_loading), c.text2, 13.sp, maxLines = 2, lineHeight = 19.sp)
                Spacer(Modifier.height(10.dp))
                Chip(c, Icons.Rounded.Sync, stringResource(R.string.vip_devices_retry), enabled = true) { actions.onRefreshAccount() }
            }
            !store.buyAvailable -> VText(stringResource(R.string.vip_buy_unavailable), c.text2, 13.sp, maxLines = 3, lineHeight = 19.sp)
            else -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    store.plans.forEach { p ->
                        val selected = plan == p.id
                        Column(
                            Modifier.weight(1f).clip(VipShapes.card)
                                .background(if (selected) c.gold.copy(alpha = 0.16f) else c.surface1)
                                .border(if (selected) 1.5.dp else 1.dp, if (selected) c.gold else c.surface3, VipShapes.card)
                                .clickable(role = Role.Button) { plan = p.id }.padding(12.dp)
                        ) {
                            VText(
                                stringResource(if (p.id == "vip_3m") R.string.vip_buy_plan_3m else R.string.vip_buy_plan_1m),
                                c.text1, 14.sp, FontWeight.ExtraBold, maxLines = 2
                            )
                            Spacer(Modifier.height(4.dp))
                            Ltr {
                                VText(
                                    (p.priceUsd?.let { "$" + priceText(it) } ?: "") +
                                        (p.priceTon?.let { " · " + priceText(it) + " TON" } ?: ""),
                                    c.goldText, 13.sp, FontWeight.Bold
                                )
                            }
                            VText(
                                stringResource(R.string.vip_buy_days_unlimited, VipFormat.num(p.days, persian)),
                                c.text2, 11.sp, maxLines = 2, lineHeight = 15.sp
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                val chosen = store.plans.firstOrNull { it.id == plan } ?: store.plans.firstOrNull()
                listOf(
                    Triple("usdt_bep20", R.string.vip_buy_method_bep20, chosen?.priceUsd?.let { priceText(it) + " USDT" }),
                    Triple("usdt", R.string.vip_buy_method_trc20, chosen?.priceUsd?.let { priceText(it) + " USDT" }),
                    Triple("ton", R.string.vip_buy_method_ton, chosen?.priceTon?.let { priceText(it) + " TON" })
                ).filter { it.first in store.methods }.forEach { (id, label, price) ->
                    val selected = method == id
                    Row(
                        Modifier.fillMaxWidth().height(44.dp).clip(VipShapes.form)
                            .background(if (selected) c.gold.copy(alpha = 0.14f) else c.surface1)
                            .border(if (selected) 1.5.dp else 1.dp, if (selected) c.gold else c.surface3, VipShapes.form)
                            .clickable(role = Role.Button) { method = id }.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        VText(stringResource(label), c.text1, 13.sp, FontWeight.Bold, Modifier.weight(1f))
                        if (price != null) Ltr { VText(price, c.goldText, 13.sp, FontWeight.Bold) }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Row(
                    Modifier.fillMaxWidth().height(44.dp).clip(VipShapes.form).background(c.surface1)
                        .border(1.dp, c.surface3, VipShapes.form).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    VText(stringResource(R.string.vip_buy_method_card), c.text3, 13.sp, FontWeight.Bold, Modifier.weight(1f))
                    Box(Modifier.height(22.dp).clip(VipShapes.pill).background(c.surface2).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                        VText(stringResource(R.string.vip_soon), c.text2, 11.sp, FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(12.dp))
                val order = a.order
                if (order == null) {
                    Box(
                        Modifier.fillMaxWidth().height(48.dp)
                            .shadow(14.dp, VipShapes.form, ambientColor = c.gold.copy(alpha = glow), spotColor = c.gold.copy(alpha = glow))
                            .clip(VipShapes.form).background(c.goldCta)
                            .clickable(enabled = !a.buyBusy, role = Role.Button) { actions.onBuy(plan, method) },
                        contentAlignment = Alignment.Center
                    ) {
                        if (a.buyBusy) CircularProgressIndicator(Modifier.size(18.dp), color = c.onGold, strokeWidth = 2.dp)
                        else VText(stringResource(R.string.vip_buy_create_order), c.onGold, 14.sp, FontWeight.ExtraBold)
                    }
                    if (store.giftAvailable) {
                        Spacer(Modifier.height(12.dp))
                        Row(
                            Modifier.fillMaxWidth().height(48.dp).clip(VipShapes.form).background(c.bg)
                                .border(1.dp, c.surface3, VipShapes.form).padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Key, null, tint = c.text3, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (giftRecipient.isEmpty()) VText(stringResource(R.string.vip_gift_recipient_hint), c.text3, 13.sp)
                                BasicTextField(
                                    giftRecipient, { giftRecipient = it.take(80) }, singleLine = true,
                                    cursorBrush = SolidColor(c.gold),
                                    textStyle = TextStyle(color = c.text1, fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        VText(stringResource(R.string.vip_gift_recipient_note), c.text2, 11.sp, maxLines = 3, lineHeight = 15.sp)
                        Spacer(Modifier.height(8.dp))
                        Box(
                            Modifier.fillMaxWidth().height(44.dp).clip(VipShapes.form).background(c.bg)
                                .border(1.dp, c.gold, VipShapes.form)
                                .clickable(enabled = !a.buyBusy, role = Role.Button) { actions.onBuyGift(plan, method, giftRecipient.trim()) },
                            contentAlignment = Alignment.Center
                        ) {
                            VText(stringResource(R.string.vip_gift_buy), c.goldText, 13.sp, FontWeight.Bold)
                        }
                    }
                } else {
                    VText(
                        stringResource(
                            R.string.vip_buy_pay_exact,
                            order.exactAmountText + " " + order.currency, order.network
                        ),
                        c.text1, 13.sp, FontWeight.Bold, maxLines = 3, lineHeight = 19.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            Ltr {
                                VText(order.address, c.goldText, 12.sp, FontWeight.Medium,
                                    maxLines = 3, lineHeight = 17.sp, family = FontFamily.Monospace)
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Chip(c, Icons.Rounded.ContentCopy,
                            stringResource(if (addressCopied) R.string.vip_copied_short else R.string.vip_account_copy), enabled = true) {
                            copySensitive(context, order.address); addressCopied = true
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth().height(48.dp).clip(VipShapes.form).background(c.bg)
                            .border(1.dp, c.surface3, VipShapes.form).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Key, null, tint = c.text3, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (tx.isEmpty()) VText(stringResource(R.string.vip_buy_tx_hint), c.text3, 13.sp)
                            BasicTextField(
                                tx, { tx = it.take(80) }, singleLine = true, cursorBrush = SolidColor(c.gold),
                                textStyle = TextStyle(color = c.text1, fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { actions.onClaimOrder(tx) }),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier.fillMaxWidth().height(48.dp).clip(VipShapes.form).background(c.goldCta)
                            .clickable(enabled = !a.buyBusy && tx.isNotBlank(), role = Role.Button) { actions.onClaimOrder(tx) },
                        contentAlignment = Alignment.Center
                    ) {
                        if (a.buyBusy) CircularProgressIndicator(Modifier.size(18.dp), color = c.onGold, strokeWidth = 2.dp)
                        else VText(stringResource(R.string.vip_buy_verify), c.onGold, 14.sp, FontWeight.ExtraBold)
                    }
                }
            }
        }
        a.giftCode?.let { code ->
            Spacer(Modifier.height(10.dp))
            VText(stringResource(R.string.vip_gift_code_title), c.goldText, 12.sp, FontWeight.Bold, maxLines = 2, lineHeight = 17.sp)
            Spacer(Modifier.height(6.dp))
            Ltr { VText(code, c.text1, 15.sp, FontWeight.ExtraBold, family = FontFamily.Monospace) }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(c, Icons.Rounded.ContentCopy,
                    stringResource(if (giftCopied) R.string.vip_copied_short else R.string.vip_gift_copy), enabled = true) {
                    copySensitive(context, code); giftCopied = true
                }
                Chip(c, Icons.Rounded.ShoppingBag, stringResource(R.string.vip_gift_share), enabled = true) {
                    val shareText = context.getString(R.string.vip_gift_share_text, code)
                    context.startActivity(Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText), null))
                }
            }
        }
        a.buyMessage?.let { message ->
            Spacer(Modifier.height(8.dp))
            VText(
                message,
                when (a.buyOk) { true -> c.success; false -> c.error; null -> c.text2 },
                12.sp, maxLines = 3, lineHeight = 17.sp
            )
        }
    }
}


/** Share MAXIMUS: invite link + QR + offline signed-APK share. Both sides get +30 days VIP per new friend. */
@Composable
private fun ShareMaximusSection(c: VipPalette) {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var invite by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showQr by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { invite = runCatching { VipAccounts.get(context).referral() }.getOrNull() }
    val link = invite?.second?.takeIf { it.isNotBlank() } ?: "https://get.drfxai.top/app"
    val text = "MAXIMUS VPN - install with my invite and we both get 30 days VIP free:\n$link" +
        (invite?.first?.takeIf { it.isNotBlank() }?.let { "\nInvite code: $it" } ?: "")
    Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp)) {
        VText("Share MAXIMUS · both get 30 days VIP", c.goldText, 13.sp, FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f).height(44.dp).clip(VipShapes.form).background(c.bg).border(1.dp, c.gold, VipShapes.form)
                .clickable(role = Role.Button) {
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(android.content.Intent.EXTRA_TEXT, text)
                    context.startActivity(android.content.Intent.createChooser(send, "Share MAXIMUS").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }, contentAlignment = Alignment.Center) { VText("Share link", c.goldText, 13.sp, FontWeight.Bold) }
            Box(Modifier.weight(1f).height(44.dp).clip(VipShapes.form).background(c.bg).border(1.dp, c.gold, VipShapes.form)
                .clickable(role = Role.Button) { showQr = true }, contentAlignment = Alignment.Center) { VText("QR code", c.goldText, 13.sp, FontWeight.Bold) }
            Box(Modifier.weight(1f).height(44.dp).clip(VipShapes.form).background(c.bg).border(1.dp, c.gold, VipShapes.form)
                .clickable(role = Role.Button) {
                    scope.launch {
                        runCatching {
                            val info = com.example.vpn.share.ApkSelfShare.info(context)
                            val hash = com.example.vpn.share.ApkSelfShare.sha256(context, info)
                            val uri = com.example.vpn.share.ApkSelfShare.prepare(context, info)
                            context.startActivity(com.example.vpn.share.ApkSelfShare.chooser(uri, "Share MAXIMUS",
                                com.example.vpn.share.ApkShareModel.shareText(info.versionName, hash) + "\n" + text)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }, contentAlignment = Alignment.Center) { VText("Offline APK", c.goldText, 13.sp, FontWeight.Bold) }
        }
    }
    if (showQr) {
        AlertDialog(onDismissRequest = { showQr = false }, confirmButton = {
            Box(Modifier.clickable(role = Role.Button) { showQr = false }.padding(8.dp)) { VText("Close", c.goldText, 14.sp, FontWeight.Bold) }
        }, title = { VText("Scan to install MAXIMUS", c.text1, 16.sp, FontWeight.ExtraBold) }, text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                com.example.ui.share.QrCodeImage(link, Modifier.size(220.dp))
                Spacer(Modifier.height(8.dp))
                VText("Both get 30 days VIP free", c.text2, 13.sp)
                invite?.first?.let { Ltr { VText(it, c.goldText, 13.sp, FontWeight.Bold, family = FontFamily.Monospace) } }
            }
        })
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
