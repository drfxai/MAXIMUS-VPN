package com.example.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.example.data.model.AppSettings
import com.example.data.model.OperationalMode
import com.example.data.model.RoutingMode
import com.example.ui.theme.AppTheme
import com.example.vpn.antisanction.AiTrace
import com.example.vpn.antisanction.AntiSanctionChain
import com.example.ui.theme.MyApplicationTheme
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Home's combined panel (routing + "رفع تحریم سریع"), drawn from fixed values. The images are always written to
 * build/reports/tests/home-panel (kept with the CI test reports) so a reviewer can see EN, FA (RTL) and RU.
 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = RobolectricDeviceQualifiers.Pixel8, sdk = [34])
class HomeControlPanelTest {
    @get:Rule val compose = createComposeRule()

    private val record = RoborazziOptions(taskType = RoborazziTaskType.Record)

    private class Recorder : HomePanelActions {
        val routes = mutableListOf<HomeRouting>()
        val switches = mutableListOf<Boolean>()
        val setups = mutableListOf<Int?>()
        override fun chooseRouting(choice: HomeRouting) { routes += choice }
        override fun setAntiSanction(on: Boolean) { switches += on }
        override fun openSetup(step: Int?) { setups += step }
    }

    private fun show(routing: RoutingUi, asc: AscUi, actions: HomePanelActions = Recorder()) {
        compose.setContent {
            MyApplicationTheme {
                Box(Modifier.background(AppTheme.colors.background).padding(horizontal = 20.dp, vertical = 12.dp)) {
                    HomeControlPanelContent(routing, asc, actions)
                }
            }
        }
        compose.waitForIdle()
    }

    private fun capture(name: String) =
        compose.onRoot().captureRoboImage("build/reports/tests/home-panel/$name.png", roborazziOptions = record)

    private val setup = AscUi(AscStage.SETUP, "", failed = false)
    private val on = AscUi(AscStage.ON, "● Connected · MASQUE → FreeSocks · Germany", failed = false,
        services = listOf(ServiceMark.OK, ServiceMark.OK, ServiceMark.UNKNOWN))

    @Test fun stageFollowsTheExistingState() {
        assertEquals(AscStage.SETUP, HomePanelPolicy.stage(configured = false, active = false, connected = false))
        assertEquals(AscStage.READY, HomePanelPolicy.stage(configured = true, active = false, connected = true))
        assertEquals(AscStage.CONNECTING, HomePanelPolicy.stage(configured = true, active = true, connected = false))
        assertEquals(AscStage.ON, HomePanelPolicy.stage(configured = true, active = true, connected = true))
        val iran = AppSettings().copy(routingMode = RoutingMode.IRAN_DIRECT)
        assertEquals(RoutingUi(HomeRouting.IRAN, false), HomePanelPolicy.routing(iran))
        val god = HomePanelPolicy.routing(iran.copy(operationalMode = OperationalMode.GOD_MODE))
        assertEquals(HomeRouting.GLOBAL, god.current)
        assertTrue(god.forced)
    }

    @Test fun setupProgressFollowsTheWizardState() {
        assertEquals(0, HomePanelPolicy.stepsDone(configured = false, keyStepReached = false, verified = false))
        assertEquals(1, HomePanelPolicy.stepsDone(configured = false, keyStepReached = true, verified = false))
        assertEquals(2, HomePanelPolicy.stepsDone(configured = true, keyStepReached = true, verified = false))
        assertEquals(3, HomePanelPolicy.stepsDone(configured = true, keyStepReached = false, verified = true))
        assertEquals(listOf(0, 1, 2, 2), (0..3).map { HomePanelPolicy.wizardStep(it) })
    }

    @Test fun serviceMarksMatchTheStatusLineRules() {
        val ok = AntiSanctionChain.Status(phase = AntiSanctionChain.Phase.CONNECTED, chatgpt = AiTrace.Verdict.OK,
            claude = AiTrace.Verdict.IRAN)
        assertEquals(listOf(ServiceMark.OK, ServiceMark.FAIL, ServiceMark.UNKNOWN), HomePanelPolicy.services(ok))
        assertEquals(List(3) { ServiceMark.NO_DATA }, HomePanelPolicy.services(ok.copy(dataOk = false)))
        assertEquals("ChatGPT ✓ · Claude ✗ · Gemini ?", AntiSanctionChain.marks(ok))
    }

    @Test fun notSetUpShowsRingAndOpensTheWizard() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.IRAN, false), setup, actions)
        capture("home-panel-setup-en")
        compose.onNodeWithText("Fast anti-sanction").assertIsDisplayed()
        compose.onNodeWithContentDescription("Setup: 0 of 3 steps done").assertIsDisplayed()
        compose.onNodeWithText("tap to switch").assertIsDisplayed()
        compose.onNodeWithText("Everything via VPN").assertIsDisplayed()
        compose.onNodeWithText("Other apps untouched").assertIsDisplayed()
        compose.onNodeWithText("Set up in 3 steps →").assertIsDisplayed()
        compose.onNodeWithTag("home_routing_iran").assertIsSelected()
        compose.onNodeWithTag("home_anti_sanction_switch").assertIsOff().assertIsNotEnabled()
        compose.onNodeWithTag("home_anti_sanction_setup").performClick()
        compose.onNodeWithTag("home_routing_global").performClick()
        assertEquals(listOf<Int?>(0), actions.setups)
        assertEquals(listOf(HomeRouting.GLOBAL), actions.routes)
    }

    @Test fun partlySetUpContinuesAtTheNextStep() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.GLOBAL, false), setup.copy(stepsDone = 1), actions)
        capture("home-panel-setup-step2-en")
        compose.onNodeWithContentDescription("Setup: 1 of 3 steps done").assertIsDisplayed()
        compose.onNodeWithText("Continue setup (step 2 of 3) →").assertIsDisplayed().performClick()
        assertEquals(listOf<Int?>(1), actions.setups)
    }

    @Test fun activeSwitchStopsAndHidesSetup() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.IRAN, false), on, actions)
        capture("home-panel-on-iran-en")
        compose.onNodeWithText("ChatGPT ✓").assertIsDisplayed()
        compose.onNodeWithText("Gemini ?").assertIsDisplayed()
        compose.onNodeWithText("direct · rest VPN").assertIsDisplayed()
        compose.onNodeWithTag("home_anti_sanction_setup").assertDoesNotExist()
        compose.onNodeWithTag("home_anti_sanction_switch").assertIsOn().performClick()
        assertEquals(listOf(false), actions.switches)
    }

    @Test fun noDataWarnsOnEveryService() {
        show(RoutingUi(HomeRouting.IRAN, false), on.copy(services = List(3) { ServiceMark.NO_DATA }))
        capture("home-panel-on-nodata-en")
        compose.onNodeWithText("Claude ⚠").assertIsDisplayed()
    }

    @Test fun readySwitchConnectsAndKeepsChangeKey() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.GLOBAL, false), AscUi(AscStage.READY, "Ready · one tap connects AI apps", false), actions)
        capture("home-panel-ready-en")
        compose.onNodeWithTag("home_anti_sanction_setup").assertDoesNotExist()
        compose.onNodeWithTag("home_anti_sanction_change").performClick()
        compose.onNodeWithTag("home_anti_sanction_switch").assertIsOff().performClick()
        assertEquals(listOf(true), actions.switches)
        assertEquals(listOf<Int?>(1), actions.setups)
    }

    @Test fun keySavedButNeverConnectedOffersTheLastStep() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.GLOBAL, false), AscUi(AscStage.READY, "Ready", false, stepsDone = 2), actions)
        compose.onNodeWithText("Continue setup (step 3 of 3) →").performClick()
        compose.onNodeWithTag("home_anti_sanction_switch").assertIsEnabled()
        assertEquals(listOf<Int?>(2), actions.setups)
    }

    @Test fun forcedGlobalLocksTheRoutingChoice() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.GLOBAL, true), setup, actions)
        compose.onNodeWithTag("home_routing_iran").assertIsNotEnabled()
        compose.onNodeWithTag("home_routing_iran").performClick()
        assertFalse(actions.routes.isNotEmpty())
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun persianRightToLeft() {
        show(RoutingUi(HomeRouting.IRAN, false), setup)
        capture("home-panel-setup-fa")
        compose.onNodeWithText("رفع تحریم سریع").assertIsDisplayed()
        compose.onNodeWithText("راه‌اندازی در ۳ مرحله ←").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun persianOnIran() {
        show(RoutingUi(HomeRouting.IRAN, false), on.copy(info = "● وصل · MASQUE ← FreeSocks · آلمان"))
        capture("home-panel-on-iran-fa")
        compose.onNodeWithText("بقیه اپ‌ها دست‌نخورده").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+ru")
    fun russian() {
        show(RoutingUi(HomeRouting.IRAN, false), setup.copy(stepsDone = 1))
        capture("home-panel-setup-ru")
        compose.onNodeWithText("Продолжить (шаг 2 из 3) →").assertIsDisplayed()
    }
}
