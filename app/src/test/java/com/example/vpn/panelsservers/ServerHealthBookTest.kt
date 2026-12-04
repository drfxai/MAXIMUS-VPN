package com.example.vpn.panelsservers

import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.vpn.health.ServerDedupe
import com.example.vpn.health.ServerHealthBook
import com.example.vpn.health.ServerHealthBook.Entry
import com.example.vpn.health.ServerHealthBook.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Per-network server health, "Best here" ordering and duplicate detection. */
class ServerHealthBookTest {
    private fun p(id: String, address: String = "203.0.113.$id", latency: Long? = null, fav: Boolean = false) =
        VlessProfile(id = id, name = "s$id", address = address, port = 443, uuid = "11111111-2222-3333-4444-555555555555",
            transport = "ws", security = "tls", sni = "cdn.example.com", lastLatencyMs = latency, isFavorite = fav)

    @Test fun resultsAreKeptPerNetworkAndSurviveAReload() {
        var stored: String? = null
        val book = ServerHealthBook({ stored }, { stored = it })
        book.record("cell:1", mapOf("a" to Entry(Status.WORKING, 120, 1_000), "b" to Entry(Status.UNRESOLVED, null, 1_000, "x")))
        book.record("wifi:2", mapOf("a" to Entry(Status.DEAD, null, 2_000)))
        val again = ServerHealthBook({ stored }, { stored = it })
        assertEquals(Status.WORKING, again.forNetwork("cell:1")["a"]?.status)
        assertEquals(Status.UNRESOLVED, again.forNetwork("cell:1")["b"]?.status)
        assertEquals(Status.DEAD, again.forNetwork("wifi:2")["a"]?.status)
        again.forget(listOf("a"))
        assertNull(again.forNetwork("cell:1")["a"])
    }

    @Test fun testResultsMapToStatuses() {
        assertEquals(Status.WORKING, ServerHealthBook.entryOf(ServerTestStatus.Available(90), 1)?.status)
        assertEquals(Status.SLOW, ServerHealthBook.entryOf(ServerTestStatus.Slow(900), 1)?.status)
        assertEquals(Status.DEAD, ServerHealthBook.entryOf(ServerTestStatus.Unavailable("No traffic"), 1)?.status)
        assertEquals(Status.UNRESOLVED, ServerHealthBook.entryOf(ServerTestStatus.Unavailable(ServerHealthBook.UNRESOLVED_PREFIX + " (x)"), 1)?.status)
        assertNull("VPN on: nothing measured", ServerHealthBook.entryOf(ServerTestStatus.Idle, 1))
    }

    @Test fun bestHereOrdersWorkingThenSlowThenUntestedThenDead() {
        val now = 10_000L
        val list = listOf(p("1"), p("2"), p("3", latency = 50), p("4"), p("5"), p("6"))
        val health = mapOf(
            "1" to Entry(Status.DEAD, null, now), "2" to Entry(Status.WORKING, 300, now), "4" to Entry(Status.SLOW, 1500, now),
            "5" to Entry(Status.WORKING, 80, now), "6" to Entry(Status.UNRESOLVED, null, now))
        assertEquals(listOf("5", "2", "4", "3", "1", "6"), ServerHealthBook.bestHere(list, health, now).map { it.id })
        // Results older than a day count as untested.
        val stale = mapOf("1" to Entry(Status.WORKING, 10, now - ServerHealthBook.FRESH_MS - 1))
        assertEquals(listOf("3", "1"), ServerHealthBook.bestHere(listOf(p("1"), p("3", latency = 50)), stale, now).map { it.id })
    }

    @Test fun duplicatesKeepTheFavouriteOrTheFastest() {
        val a = p("1", address = "203.0.113.9", latency = 300)
        val b = p("2", address = "203.0.113.9", latency = 100)
        val c = p("3", address = "203.0.113.9", fav = true)
        val other = p("4", address = "203.0.113.9").copy(path = "/other")
        assertEquals(listOf("1"), ServerDedupe.duplicates(listOf(a, b, other), selectedId = null))
        assertEquals(setOf("1", "2"), ServerDedupe.duplicates(listOf(a, b, c), selectedId = null).toSet())
        assertTrue("the selected one is never removed", "1" !in ServerDedupe.duplicates(listOf(a, b), selectedId = "1"))
    }
}
