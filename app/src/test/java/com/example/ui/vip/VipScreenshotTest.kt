package com.example.ui.vip

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The redesigned VIP tab in its four designed states (Persian, right to left) plus the light theme and English.
 * Images are recorded into build/reports/tests/vip-screenshots, which CI keeps in the "reports" artifact; there are
 * no golden files to compare against.
 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = RobolectricDeviceQualifiers.Pixel8, sdk = [34])
class VipScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val record = RoborazziOptions(taskType = RoborazziTaskType.Record)

    private fun shoot(name: String, palette: VipPalette = VipPalette.Dark, content: @Composable () -> Unit) {
        compose.setContent { Box(Modifier.fillMaxSize().background(palette.bg)) { content() } }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(filePath = "build/reports/tests/vip-screenshots/$name.png", roborazziOptions = record)
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun home_fa() {
        var connected: String? = null
        var tested = false
        shoot("vip-1-home-fa") {
            VipContent(VipSamples.home, VipPalette.Dark, VipActions(onConnect = { connected = it.profile.id }, onTestAll = { tested = true }))
        }
        compose.onNodeWithText("لوکیشن‌ها").assertIsDisplayed()
        compose.onNodeWithText("۸ سرور، ۵ کشور").assertIsDisplayed()
        // The map's region chips and the plan with its days left on the gold strip.
        compose.onNodeWithText("جهان").assertIsDisplayed()
        compose.onNodeWithText("آمریکا").assertIsDisplayed()
        compose.onNodeWithText("آزمایشی – تست ۷۲ ساعته").assertIsDisplayed()
        compose.onNodeWithText("۲ روز مانده").assertIsDisplayed()
        compose.onNodeWithText("سریع‌ترین").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("ams", connected) }
        compose.onNodeWithText("تست همه").performClick()
        compose.runOnIdle { assertTrue(tested) }
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun connected_fa() {
        var disconnected = false
        shoot("vip-2-connected-fa") { VipContent(VipSamples.connected, VipPalette.Dark, VipActions(onDisconnect = { disconnected = true })) }
        compose.onNodeWithText("محافظت فعال").assertIsDisplayed()
        compose.onNodeWithText("۰۰:۰۴:۱۲").assertIsDisplayed()
        compose.onNodeWithText("قطع").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(disconnected) }
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun account_fa() {
        var submitted: String? = null
        shoot("vip-3-account-fa", palette = VipPalette.Dark) {
            Box(Modifier.fillMaxSize().background(VipPalette.Dark.surface1)) {
                AccountSheetContent(VipPalette.Dark, VipSamples.account, persian = true, actions = VipActions(onSubmitCode = { submitted = it }), onClose = {})
            }
        }
        compose.onNodeWithText("حساب VIP").assertIsDisplayed()
        // Plan type, time left and the end date (solar Hijri) are on the card and in the subscription box.
        compose.onNodeWithText("نوع اشتراک").assertExists()
        compose.onAllNodesWithText("آزمایشی – تست ۷۲ ساعته").onFirst().assertExists()
        compose.onAllNodesWithText("۲ روز").onFirst().assertExists()
        compose.onNodeWithText("استفاده شده").assertExists()
        // The plan's time: days left and the end date (Solar Hijri) under the plan name.
        compose.onNodeWithText("۲ روز مانده").assertIsDisplayed()
        compose.onNodeWithText("همین دستگاه").assertIsDisplayed()
        // The extra device can be removed, and the neon buy button opens the live store.
        compose.onNodeWithText("حذف").assertIsDisplayed()
        compose.onNodeWithText("خرید اشتراک").assertExists().performClick()
        compose.onNodeWithText("یک ماهه").assertExists()
        compose.onNodeWithText("کارت‌به‌کارت").assertExists()
        // Record the opened store too, so the plans and payment methods can be reviewed in the reports artifact.
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(filePath = "build/reports/tests/vip-screenshots/vip-3b-account-buy-fa.png", roborazziOptions = record)
        // An empty code is refused on the spot and never reaches the server.
        compose.onNodeWithText("فعال‌سازی").performClick()
        compose.runOnIdle { assertEquals(null, submitted) }
        compose.onNodeWithText("اول کد را وارد کنید.").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun testing_fa() {
        var stopped = false
        shoot("vip-4-testing-fa") { VipContent(VipSamples.testing, VipPalette.Dark, VipActions(onStopTest = { stopped = true })) }
        compose.onNodeWithText("تست همه سرورها").assertIsDisplayed()
        compose.onNodeWithText("۶ از ۸").assertIsDisplayed()
        compose.onNodeWithText("توقف").performClick()
        compose.runOnIdle { assertTrue(stopped) }
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun home_light_fa() {
        shoot("vip-1-home-light-fa", palette = VipPalette.Light) { VipContent(VipSamples.home, VipPalette.Light, VipActions()) }
        compose.onNodeWithText("لوکیشن‌ها").assertIsDisplayed()
    }

    @Test
    fun home_en() {
        shoot("vip-1-home-en") { VipContent(VipSamples.home, VipPalette.Dark, VipActions()) }
        compose.onNodeWithText("Locations").assertIsDisplayed()
        compose.onNodeWithText("8 servers · 5 countries").assertIsDisplayed()
        compose.onNodeWithText("Trial · 72h test").assertIsDisplayed()
        compose.onNodeWithText("2 days left").assertIsDisplayed()
    }

    /** The world map framing the United States, Europe and the Gulf together (the field bug: no US pin). */
    @Test
    fun map_world_en() {
        var picked: VipMapRegion? = null
        shoot("vip-5-map-world-en") { VipContent(VipSamples.home, VipPalette.Dark, VipActions(onMapRegion = { picked = it })) }
        compose.onNodeWithText("World").assertIsDisplayed()
        compose.onNodeWithText("Europe").performClick()
        compose.runOnIdle { assertEquals(VipMapRegion.EUROPE, picked) }
    }

    @Test
    fun map_america_en() {
        shoot("vip-6-map-america-en") { VipContent(VipSamples.homeAmerica, VipPalette.Dark, VipActions()) }
        compose.onNodeWithText("America").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun map_europe_fa() {
        shoot("vip-7-map-europe-fa") { VipContent(VipSamples.homeEurope, VipPalette.Dark, VipActions()) }
        compose.onNodeWithText("اروپا").assertIsDisplayed()
    }

    /** Before the one-time test: a banner on the list, and the sheet's card with its button. */
    @Test @Config(qualifiers = "+fa-ldrtl")
    fun trial_banner_fa() {
        shoot("vip-8-trial-banner-fa") { VipContent(VipSamples.homeTrialOffer, VipPalette.Dark, VipActions()) }
        compose.onNodeWithText("VIP را ۷۲ ساعت رایگان امتحان کن").assertExists()
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun trial_card_fa() {
        var claimed = false
        compose.setContent {
            Box(Modifier.fillMaxSize().background(VipPalette.Dark.surface1)) {
                AccountSheetContent(VipPalette.Dark, VipSamples.accountTrialOffer, persian = true,
                    actions = VipActions(onClaimTrial = { claimed = true }), onClose = {})
            }
        }
        compose.onNodeWithText("تست ۷۲ ساعته رایگان").performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(filePath = "build/reports/tests/vip-screenshots/vip-9-trial-card-fa.png", roborazziOptions = record)
        compose.onNodeWithText("فعال‌سازی تست ۷۲ ساعته").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(claimed) }
    }

    /** Every copy of the text (strip and card) is on screen in full: not ellipsized. */
    private fun assertFits(text: String) {
        val nodes = compose.onAllNodesWithText(text).fetchSemanticsNodes()
        assertTrue("\"$text\" is shown", nodes.isNotEmpty())
        nodes.forEach { node ->
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val l = layouts.firstOrNull()
            assertTrue("no text layout for \"$text\"", l != null)
            // The field bug was an ellipsis ("until 25 Jan 20…"). didOverflowWidth is not used: Compose reports it for
            // single-line text in a weighted Row even when every glyph is drawn.
            assertTrue("\"$text\" is ellipsized", (0 until l!!.lineCount).none { l.isLineEllipsized(it) })
        }
    }

    /** The account card and the collapsed strip with a month's plan; both parts of the time line fit. */
    private fun planCard(name: String, persian: Boolean, daysLeft: String, until: String, untilShort: String) {
        val a = VipSamples.account30
        val t = VipFormat.planTime(a.planExpires, a.expired, System.currentTimeMillis(), persian)
        shoot(name) {
            Box(Modifier.fillMaxSize().background(VipPalette.Dark.surface1)) {
                androidx.compose.foundation.layout.Column {
                    AccountPeek(VipPalette.Dark, a, persian, Modifier, onOpen = {})
                    AccountSheetContent(VipPalette.Dark, a, persian = persian, actions = VipActions(), onClose = {})
                }
            }
        }
        assertFits(daysLeft)
        assertFits(until.format(t.date))
        assertFits(untilShort.format(t.shortDate))
    }

    @Test
    fun plan_month_en() = planCard("vip-5-plan-month-en", false, "30 days left", "until %s", "until %s")

    @Test @Config(qualifiers = "+ru")
    fun plan_month_ru() = planCard("vip-5-plan-month-ru", false, "Осталось дней: 30", "до %s", "до %s")

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun plan_month_fa() = planCard("vip-5-plan-month-fa", true, "۳۰ روز مانده", "تا %s", "تا %s")

    @Test
    fun map_us_en() {
        shoot("vip-6-map-us-en") { VipContent(VipSamples.homeUs, VipPalette.Dark, VipActions()) }
        compose.onNodeWithText("Locations").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun map_us_europe_fa() {
        shoot("vip-6-map-us-europe-fa") { VipContent(VipSamples.homeUsAndEurope, VipPalette.Dark, VipActions()) }
        compose.onNodeWithText("لوکیشن‌ها").assertIsDisplayed()
    }
}
