package com.example.ui.home

import com.example.R
import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Build 197 Iran test: "Advanced options" opens while connected (a pick switches) and explains itself while busy. */
class ConfigFreeAdvancedTest {
    private fun state(status: ConnectionStatus) = ConnectionState(status = status, attemptId = "a")

    @Test fun opensWhenIdleOrFailed() {
        assertEquals(ConfigFreeAdvanced.Access.OPEN, ConfigFreeAdvanced.access(state(ConnectionStatus.DISCONNECTED)))
        assertEquals(ConfigFreeAdvanced.Access.OPEN, ConfigFreeAdvanced.access(state(ConnectionStatus.FAILED)))
        assertNull(ConfigFreeAdvanced.hint(ConfigFreeAdvanced.Access.OPEN))
    }

    @Test fun aSettledConnectionSwitches() {
        assertEquals(ConfigFreeAdvanced.Access.SWITCH, ConfigFreeAdvanced.access(state(ConnectionStatus.CONNECTED)))
        assertEquals(ConfigFreeAdvanced.Access.SWITCH, ConfigFreeAdvanced.access(state(ConnectionStatus.DEGRADED)))
        assertEquals(ConfigFreeAdvanced.Access.SWITCH,
            ConfigFreeAdvanced.access(state(ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED)))
        assertEquals(R.string.config_free_advanced_switch_hint, ConfigFreeAdvanced.hint(ConfigFreeAdvanced.Access.SWITCH))
    }

    @Test fun workInProgressWaitsAndSaysWhy() {
        listOf(ConnectionStatus.PREPARING, ConnectionStatus.CONNECTING, ConnectionStatus.VERIFYING, ConnectionStatus.SWITCHING,
            ConnectionStatus.RECONNECTING, ConnectionStatus.DISCONNECTING, ConnectionStatus.NETWORK_CHANGED).forEach {
            assertEquals(it.name, ConfigFreeAdvanced.Access.WAIT, ConfigFreeAdvanced.access(state(it)))
        }
        assertEquals(R.string.config_free_advanced_wait_hint, ConfigFreeAdvanced.hint(ConfigFreeAdvanced.Access.WAIT))
    }
}
