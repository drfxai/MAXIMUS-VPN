package com.example.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.example.data.model.OperationalMode
import com.example.ui.theme.AppTheme
import com.example.ui.theme.MyApplicationTheme
import com.example.vpn.safety.MaximusVpnSupervisor.Lockdown
import com.example.vpn.verify.RouteVerification
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Home's active connection card (design G), drawn from fixed values. Images go to build/reports/tests/home-connection
 * (kept with the CI test reports) so a reviewer can see EN, FA (RTL) and RU.
 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = RobolectricDeviceQualifiers.Pixel8, sdk = [34])
class ActiveConnectionHeroTest {
    @get:Rule val compose = createComposeRule()

    private val record = RoborazziOptions(taskType = RoborazziTaskType.Record)
    private var analytics = 0
    private var tried = 0

    private fun show(ui: ActiveHeroUi) {
        compose.setContent {
            MyApplicationTheme {
                Box(Modifier.background(AppTheme.colors.background).padding(horizontal = 20.dp, vertical = 12.dp)) {
                    ActiveConnectionHero(ui, onOpenAnalytics = { analytics++ }) { Text("Lantern · Germany") }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun capture(name: String) =
        compose.onRoot().captureRoboImage("build/reports/tests/home-connection/$name.png", roborazziOptions = record)

    private fun en() = ActiveHeroUi(
        uptime = "04:12", pq = true, flag = ActiveCardModel.flag("DE"), exitTitle = "Germany",
        subtitle = "Smart Connect · Lantern", ping = "142", down = "7.6", up = "2.1",
        chips = listOf(
            HeroChip(HeroChipKind.VERIFIED, "Traffic verified", "Traffic verified", "home_chip_verified"),
            HeroChip(HeroChipKind.LEAK_ON, "Leak protection on", "On", "home_chip_leak_on"),
            HeroChip(HeroChipKind.WARNING, "Some sites partial", "Some filtered sites are still blocked through this connection", "filtered_sites_partial"),
            HeroChip(HeroChipKind.WARNING, "Large downloads stalling", "Connected, but large downloads are stalling",
                "connection_limited_bulk", "Try another server") { tried++ }
        )
    )

    @Test fun policy() {
        assertEquals("04:12", ActiveHeroPolicy.uptime(252))
        assertEquals("1:00:05", ActiveHeroPolicy.uptime(3605))
        assertEquals("7.6", ActiveHeroPolicy.mbps(950_000))
        assertEquals("0.24", ActiveHeroPolicy.mbps(30_000))
        assertEquals("80", ActiveHeroPolicy.mbps(10_000_000))
        assertEquals("0", ActiveHeroPolicy.mbps(0))
        assertEquals(null, ActiveHeroPolicy.ping(null))
        assertEquals(null, ActiveHeroPolicy.ping(0))
        assertEquals("142", ActiveHeroPolicy.ping(142))
        assertEquals(ActiveHeroPolicy.Verify.VERIFIED, ActiveHeroPolicy.verify(RouteVerification.TUNNEL_TRAFFIC_VERIFIED))
        assertEquals(ActiveHeroPolicy.Verify.CHECKING, ActiveHeroPolicy.verify(RouteVerification.ENGINE_PROXY_VERIFIED))
        // 2027-01-01 CHECKING chip fix: device traffic through the engine's SOCKS hop verifies an engine-proxy check.
        assertEquals(ActiveHeroPolicy.Verify.VERIFIED, ActiveHeroPolicy.verify(RouteVerification.ENGINE_PROXY_VERIFIED, deviceTrafficSeen = true))
        assertEquals(ActiveHeroPolicy.Verify.VERIFIED, ActiveHeroPolicy.verify(RouteVerification.LOCAL_PROXY_READY, deviceTrafficSeen = true))
        assertEquals(ActiveHeroPolicy.Verify.CHECKING, ActiveHeroPolicy.verify(RouteVerification.LOCAL_PROXY_READY, deviceTrafficSeen = false))
        // Device traffic never turns an unverified route green.
        for (v in RouteVerification.values().filter { ActiveHeroPolicy.verify(it) == ActiveHeroPolicy.Verify.NONE })
            assertEquals(v.name, ActiveHeroPolicy.Verify.NONE, ActiveHeroPolicy.verify(v, deviceTrafficSeen = true))
        assertEquals(ActiveHeroPolicy.Leak.ON, ActiveHeroPolicy.leak(Lockdown.ON))
        assertEquals(ActiveHeroPolicy.Leak.OFF, ActiveHeroPolicy.leak(Lockdown.ALWAYS_ON_ONLY))
        assertEquals(ActiveHeroPolicy.Leak.UNKNOWN, ActiveHeroPolicy.leak(Lockdown.UNKNOWN))
        assertEquals(ActiveHeroPolicy.Mode.SMART, ActiveHeroPolicy.mode(true, OperationalMode.TRADE))
        assertEquals(ActiveHeroPolicy.Mode.PICK, ActiveHeroPolicy.mode(false, OperationalMode.DAILY))
        assertEquals(ActiveHeroPolicy.Exit.Countries(listOf("DE")), ActiveHeroPolicy.exit("Lantern", "de"))
        assertEquals(ActiveHeroPolicy.Exit.Countries(listOf("DE", "NL")), ActiveHeroPolicy.exit("Lantern", "DE", listOf("NL")))
        assertEquals(ActiveHeroPolicy.Exit.WarpIran, ActiveHeroPolicy.exit("Aether WARP", "IR"))
        assertEquals(ActiveHeroPolicy.Exit.Checking, ActiveHeroPolicy.exit("Lantern", null, pending = true))
        assertEquals(ActiveHeroPolicy.Exit.Unknown, ActiveHeroPolicy.exit("Lantern", null))
        assertEquals(ActiveHeroPolicy.Exit.Tor, ActiveHeroPolicy.exit("Tor", "T1"))
        // The headline over the Earth drops uptime and ping while the hero card (which shows both) is on screen.
        assertEquals(true, ActiveHeroPolicy.shown(connected = true, unlockMode = false))
        assertEquals(false, ActiveHeroPolicy.headlineShowsStats(connected = true, unlockMode = false))
        assertEquals(false, ActiveHeroPolicy.shown(connected = true, unlockMode = true))
        assertEquals(false, ActiveHeroPolicy.shown(connected = false, unlockMode = false))
        assertEquals(false, ActiveHeroPolicy.headlineShowsStats(connected = false, unlockMode = false))
    }

    @Test fun englishShowsEveryPartAndOpensWarnings() {
        show(en())
        capture("home-connection-en")
        compose.onNodeWithText("CONNECTED · 04:12").assertIsDisplayed()
        compose.onNodeWithTag("home_post_quantum_badge").assertIsDisplayed()
        compose.onNodeWithText("Germany").assertIsDisplayed()
        compose.onNodeWithText("Smart Connect · Lantern").assertIsDisplayed()
        compose.onNodeWithText("PING").assertIsDisplayed()
        compose.onNodeWithText("Traffic verified").assertIsDisplayed()
        compose.onNodeWithTag("connection_limited_bulk").performClick()
        compose.onNodeWithTag("home_conn_chip_detail").assertIsDisplayed()
        compose.onNodeWithText("Try another server").performClick()
        assertEquals(1, tried)
        compose.onNodeWithTag("home_conn_analytics").performClick()
        assertEquals(1, analytics)
        compose.onNodeWithTag("home_conn_hero").performClick()
        compose.onNodeWithTag("home_conn_details").assertIsDisplayed()
        capture("home-connection-en-expanded")
    }

    @Test fun unmeasuredValuesAreDashes() {
        show(en().copy(pq = false, ping = null, down = null, up = null, chips = emptyList()))
        capture("home-connection-en-unmeasured")
        assertEquals(3, compose.onAllNodesWithText("—").fetchSemanticsNodes().size)
        compose.onNodeWithTag("home_post_quantum_badge").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun persianRightToLeft() {
        show(en().copy(exitTitle = "آلمان", subtitle = "اتصال هوشمند · Lantern", chips = listOf(
            HeroChip(HeroChipKind.VERIFIED, "ترافیک تأیید شد", "", "home_chip_verified"),
            HeroChip(HeroChipKind.LEAK_ON, "محافظت از نشت روشن", "", "home_chip_leak_on"),
            HeroChip(HeroChipKind.WARNING, "برخی سایت‌ها ناقص", "", "filtered_sites_partial"))))
        capture("home-connection-fa")
        compose.onNodeWithText("پینگ").assertIsDisplayed()
        compose.onNodeWithText("آلمان").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+ru")
    fun russian() {
        show(en().copy(exitTitle = "Германия", subtitle = "Умное подключение · Lantern", down = "125", up = "48.3", chips = listOf(
            HeroChip(HeroChipKind.VERIFIED, "Трафик проверен", "", "home_chip_verified"),
            HeroChip(HeroChipKind.WARNING, "Защита от утечек выкл.", "", "home_chip_leak_off"),
            HeroChip(HeroChipKind.WARNING, "Часть сайтов недоступна", "", "filtered_sites_partial"),
            HeroChip(HeroChipKind.WARNING, "Крупные загрузки зависают", "", "connection_limited_bulk"))))
        capture("home-connection-ru")
        compose.onNodeWithText("ОТДАЧА").assertIsDisplayed()
        compose.onNodeWithText("ПОДКЛЮЧЕНО · 04:12").assertIsDisplayed()
    }
}
