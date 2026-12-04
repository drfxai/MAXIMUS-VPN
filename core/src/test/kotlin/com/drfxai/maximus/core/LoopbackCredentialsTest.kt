package com.drfxai.maximus.core

import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.Upstream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Phase A (docs/LOOPBACK_CREDENTIALS.md): every local inbound is loopback-only and authenticated where it can be. */
class LoopbackCredentialsTest {
    private val node = buildJsonObject { put("type", "vless"); put("server", "203.0.113.7"); put("server_port", 443); put("uuid", "00000000-0000-4000-8000-000000000000") }

    private fun inbounds(c: JsonObject) = c["inbounds"]!!.jsonArray.map { it.jsonObject }
    private fun outbound(c: JsonObject, tag: String) = c["outbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]!!.jsonPrimitive.content == tag }

    @Test fun `node proxy inbound is loopback and carries the session's user`() {
        val c = SingBoxConfig.proxy(Upstream.Node(node), 23456, "u-rand", "p-rand")
        val inbound = inbounds(c).single()
        assertEquals("127.0.0.1", inbound["listen"]!!.jsonPrimitive.content)
        val user = inbound["users"]!!.jsonArray.single().jsonObject
        assertEquals("u-rand", user["username"]!!.jsonPrimitive.content)
        assertEquals("p-rand", user["password"]!!.jsonPrimitive.content)
    }

    @Test fun `system proxy inbound is loopback only, the documented WinINet exception`() {
        val c = SingBoxConfig.systemProxy(Upstream.Node(node), 34567)
        val inbound = inbounds(c).single()
        assertEquals("127.0.0.1", inbound["listen"]!!.jsonPrimitive.content)
        assertNull(inbound["users"])
    }

    @Test fun `a SOCKS upstream's credentials are passed on to sing-box`() {
        val c = SingBoxConfig.systemProxy(Upstream.Socks(45678, "lu", "lp"), 34567)
        val out = outbound(c, "proxy")
        assertEquals("127.0.0.1", out["server"]!!.jsonPrimitive.content)
        assertEquals("lu", out["username"]!!.jsonPrimitive.content)
        assertEquals("lp", out["password"]!!.jsonPrimitive.content)
    }
}
