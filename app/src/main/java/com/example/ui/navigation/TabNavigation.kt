package com.example.ui.navigation

import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination

/**
 * The bottom bar's tab switch.
 *
 * Build 197 Iran test: after Home's "Change server" (which opens Nodes on top of Home), the Tunnel tab kept opening Nodes
 * until Back was pressed. The tab switch popped to Home with `saveState` and then navigated to Home with `restoreState`;
 * a non-inclusive pop also files the popped screens under Home itself, so restoring Home brought Nodes straight back.
 * The Tunnel tab (the start destination) now only pops back to Home and never restores a saved stack for it; other tabs
 * keep saving and restoring their own state as before.
 */
internal object TabNavigation {
    enum class Plan { STAY, POP_TO_START, SWITCH }

    /** What a tap on the tab for [target] does while [current] is shown. Pure. */
    fun plan(target: String, current: String?, start: String?): Plan = when {
        target == current -> Plan.STAY
        target == start -> Plan.POP_TO_START
        else -> Plan.SWITCH
    }

    fun go(nav: NavController, target: String) {
        val start = nav.graph.findStartDestination()
        when (plan(target, nav.currentDestination?.route, start.route)) {
            Plan.STAY -> Unit
            Plan.POP_TO_START -> {
                if (!nav.popBackStack(start.id, inclusive = false, saveState = true)) {
                    nav.navigate(target) { launchSingleTop = true }
                }
            }
            Plan.SWITCH -> nav.navigate(target) {
                popUpTo(start.id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }
}
