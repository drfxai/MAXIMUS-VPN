package com.example.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.example.data.model.AppSettings
import com.example.data.model.OperationalMode
import com.example.data.model.RoutingMode
import com.example.ui.theme.AppTheme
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
        var setups = 0
        override fun chooseRouting(choice: HomeRouting) { routes += choice }
        override fun setAntiSanction(on: Boolean) { switches += on }
        override fun openSetup() { setups++ }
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
    private val on = AscUi(AscStage.ON, "● Connected · MASQUE → FreeSocks · Germany · ChatGPT ✓ · Claude ✓", failed = false)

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

    @Test fun notSetUpShowsStepsAndOpensTheWizard() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.GLOBAL, false), setup, actions)
        capture("home-panel-setup-en")
        compose.onNodeWithText("Fast anti-sanction").assertIsDisplayed()
        compose.onNodeWithText("SETUP").assertIsDisplayed()
        compose.onNodeWithText("100% of traffic").assertIsDisplayed()
        compose.onNodeWithTag("home_anti_sanction_step_1").assertIsDisplayed()
        compose.onNodeWithTag("home_routing_global").assertIsSelected()
        compose.onNodeWithTag("home_anti_sanction_switch").assertIsOff().assertIsNotEnabled()
        compose.onNodeWithTag("home_anti_sanction_setup").performClick()
        compose.onNodeWithTag("home_routing_iran").performClick()
        assertEquals(1, actions.setups)
        assertEquals(listOf(HomeRouting.IRAN), actions.routes)
    }

    @Test fun activeSwitchStopsAndHidesSteps() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.IRAN, false), on, actions)
        capture("home-panel-on-iran-en")
        compose.onNodeWithText("ON").assertIsDisplayed()
        compose.onNodeWithText("Iranian sites direct · rest via VPN").assertIsDisplayed()
        compose.onNodeWithTag("home_anti_sanction_step_1").assertDoesNotExist()
        compose.onNodeWithTag("home_anti_sanction_switch").assertIsOn().performClick()
        assertEquals(listOf(false), actions.switches)
    }

    @Test fun readySwitchConnectsAndKeepsChangeKey() {
        val actions = Recorder()
        show(RoutingUi(HomeRouting.GLOBAL, false), AscUi(AscStage.READY, "Ready · one tap connects AI apps", false), actions)
        capture("home-panel-ready-en")
        compose.onNodeWithTag("home_anti_sanction_change").performClick()
        compose.onNodeWithTag("home_anti_sanction_switch").assertIsOff().performClick()
        assertEquals(listOf(true), actions.switches)
        assertEquals(1, actions.setups)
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
        show(RoutingUi(HomeRouting.GLOBAL, false), setup)
        capture("home-panel-setup-fa")
        compose.onNodeWithText("رفع تحریم سریع").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+fa-ldrtl")
    fun persianOnIran() {
        show(RoutingUi(HomeRouting.IRAN, false), on.copy(info = "● وصل · MASQUE ← FreeSocks · آلمان · ChatGPT ✓ · Claude ✓"))
        capture("home-panel-on-iran-fa")
        compose.onNodeWithText("روشن").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+ru")
    fun russian() {
        show(RoutingUi(HomeRouting.GLOBAL, false), setup)
        capture("home-panel-setup-ru")
        compose.onNodeWithText("Начать настройку").assertIsDisplayed()
    }
}
