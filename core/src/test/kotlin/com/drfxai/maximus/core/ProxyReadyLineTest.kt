package com.drfxai.maximus.core

import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.Upstream
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The desktop app knows a test or chain sing-box is up from its "sing-box started" line, which sing-box 1.14 prints at
 * INFO ("+0000 2026-01-01 00:00:00 INFO sing-box started (0.00s)"). At level warn it printed nothing, so every node
 * test and chain start waited out its whole timeout and failed with "sing-box did not start".
 */
class ProxyReadyLineTest {
    private val node = buildJsonObject { put("type", "socks"); put("tag", "proxy"); put("server", "127.0.0.1"); put("server_port", 9) }

    @Test fun testProxyLogsTheStartedLine() {
        for (u in listOf(Upstream.Node(node), Upstream.Chain(node, Upstream.Socks(41002)))) {
            val log = SingBoxConfig.proxy(u, 18080, "a", "b")["log"]!!.jsonObject
            assertEquals("info", log["level"]!!.jsonPrimitive.content)
        }
    }
}
