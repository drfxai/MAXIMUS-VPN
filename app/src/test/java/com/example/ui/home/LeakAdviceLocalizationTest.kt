package com.example.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import com.example.R
import com.example.ui.theme.AppTheme
import com.example.ui.theme.MyApplicationTheme
import com.example.vpn.safety.MaximusVpnSupervisor.Lockdown
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The leak-protection advice (the "Leak protection off" chip's detail and the leak-protection card's text) reads in the
 * app's language. Images go to build/reports/tests/home-connection next to the hero card's.
 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = RobolectricDeviceQualifiers.Pixel8, sdk = [34])
class LeakAdviceLocalizationTest {
    @get:Rule val compose = createComposeRule()

    private val record = RoborazziOptions(taskType = RoborazziTaskType.Record)

    private fun text(lockdown: Lockdown): String =
        ApplicationProvider.getApplicationContext<android.content.Context>().getString(LeakProtectionAdvice.messageRes(lockdown))

    /** The hero card with its amber "Leak protection off" chip, and both advice texts as the card shows them. */
    private fun showAndCapture(name: String) {
        compose.setContent {
            MyApplicationTheme {
                Column(Modifier.background(AppTheme.colors.background).padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val off = stringResource(LeakProtectionAdvice.messageRes(Lockdown.OFF))
                    ActiveConnectionHero(ActiveHeroUi(
                        uptime = "04:12", pq = true, flag = ActiveCardModel.flag("DE"), exitTitle = "Germany",
                        subtitle = "Lantern", ping = "142", down = "7.6", up = "2.1",
                        chips = listOf(HeroChip(HeroChipKind.WARNING, stringResource(R.string.home_conn_chip_leak_off), off,
                            "home_chip_leak_off", stringResource(R.string.ui_open_vpn_settings)) {})
                    ), onOpenAnalytics = {}) {}
                    Text(stringResource(R.string.ui_close_the_last_leak), color = AppTheme.colors.textPrimary, fontSize = 14.sp)
                    Text(off, color = AppTheme.colors.textSecondary, fontSize = 12.sp, lineHeight = 17.sp,
                        modifier = Modifier.testTag("leak_advice_off"))
                    Text(stringResource(LeakProtectionAdvice.messageRes(Lockdown.ALWAYS_ON_ONLY)), color = AppTheme.colors.textSecondary,
                        fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.testTag("leak_advice_always_on_only"))
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("home_chip_leak_off").assertIsDisplayed()
        compose.onNodeWithTag("leak_advice_off").assertIsDisplayed()
        compose.onRoot().captureRoboImage("build/reports/tests/home-connection/$name.png", roborazziOptions = record)
    }

    @Test fun english() {
        assertTrue(text(Lockdown.ALWAYS_ON_ONLY).contains("Block connections without VPN"))
        assertTrue(text(Lockdown.OFF).startsWith("If Android stops Maximus"))
        showAndCapture("fix-leak-advice-en")
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun persian() {
        assertTrue(text(Lockdown.OFF).contains("مسدود کردن اتصال‌های بدون VPN"))
        assertTrue(text(Lockdown.ALWAYS_ON_ONLY).contains("VPN همیشه روشن"))
        assertFalse(text(Lockdown.OFF).contains("If Android"))
        showAndCapture("fix-leak-advice-fa")
    }

    @Test @Config(qualifiers = "+ru")
    fun russian() {
        assertTrue(text(Lockdown.OFF).contains("Блокировать подключения без VPN"))
        assertNotEquals(text(Lockdown.OFF), text(Lockdown.ALWAYS_ON_ONLY))
        showAndCapture("fix-leak-advice-ru")
    }
}
