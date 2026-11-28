package com.example.vpn.diagnostics

import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import com.example.vpn.engine.registry.NetworkResults
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Build 183 (Build 182 device test): Serverless + Lantern was filed as "Serverless Direct"; Unlock's stage was "none". */
class V105DiagnosticsLabelTest {
    @After fun tearDown() { EngineStages.noProfileEngine = "none" }

    @Test fun serverlessLanternHasItsOwnPath() {
        assertEquals("serverless→radiance", EngineStages.engineOf(ConfigFreeMethod.SERVERLESS_LANTERN.profile()))
        assertEquals("serverless", EngineStages.engineOf(ConfigFreeMethod.SERVERLESS.profile()))
        assertEquals("Serverless + Lantern", NetworkResults.title("serverless→radiance"))
        assertEquals("Serverless Direct", NetworkResults.title("serverless"))
    }

    @Test fun unlockIsNamed() {
        assertEquals("none", EngineStages.engineOf(null))
        EngineStages.noProfileEngine = "unlock"
        assertEquals("unlock", EngineStages.engineOf(null))
    }
}
