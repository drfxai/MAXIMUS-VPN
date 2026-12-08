package com.example.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

/** Build 197 Iran test: the Tunnel tab must return to Home after "Change server" opened Nodes on top of it. */
class TabNavigationTest {
    @Test fun tunnelTabPopsBackToHomeInsteadOfRestoringNodes() {
        assertEquals(TabNavigation.Plan.POP_TO_START, TabNavigation.plan(target = "home", current = "servers", start = "home"))
        assertEquals(TabNavigation.Plan.POP_TO_START, TabNavigation.plan(target = "home", current = "lab", start = "home"))
    }

    @Test fun otherTabsSwitchAndTheShownTabStays() {
        assertEquals(TabNavigation.Plan.SWITCH, TabNavigation.plan(target = "servers", current = "home", start = "home"))
        assertEquals(TabNavigation.Plan.STAY, TabNavigation.plan(target = "servers", current = "servers", start = "home"))
        assertEquals(TabNavigation.Plan.STAY, TabNavigation.plan(target = "home", current = "home", start = "home"))
    }
}
