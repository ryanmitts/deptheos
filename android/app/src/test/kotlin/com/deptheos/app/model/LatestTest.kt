package com.deptheos.app.model

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

/** A request and what it makes, for the tests of `Latest` and `LatestLoad`. */
data class Ask(override val ticket: Ticket) : LoadRequest

data class Made(override val request: Ticket) : LoadMade

class LatestTest {
    private val tickets = Tickets()
    private val never = { _: Made, _: Ask -> false }
    private val neverHolds = { _: Made, _: Ask, _: Ask -> false }

    @Test
    fun onlyTheNewestTicketIsCurrent() {
        val first = tickets.next()
        val second = tickets.next()
        assertEquals(false, tickets.isCurrent(first))
        assertEquals(true, tickets.isCurrent(second))
    }

    @Test
    fun anOlderReadAnsweringLastIsNotApplied() = runTest {
        val reads = Tickets()
        val slow = CompletableDeferred<String>()
        val older = async { reads.newest { slow.await() } }
        yield()
        val newer = async { reads.newest { "newer" } }
        assertEquals("newer", newer.await())
        slow.complete("older")
        assertEquals(null, older.await())
    }

    @Test
    fun theAwaitedLoadLands() {
        val ask = Ask(tickets.next())
        val loading = Latest.None.asking<Ask, Made>(ask)
        assertEquals(Landing.Landed(Latest.Loaded(Made(ask.ticket))), loading.landing(ask, Made(ask.ticket), never, neverHolds))
    }

    @Test
    fun theAwaitedLoadWithNothingFails() {
        val ask = Ask(tickets.next())
        val loading = Latest.None.asking<Ask, Made>(ask)
        assertEquals(Landing.Landed(Latest.Failed(ask)), loading.landing(ask, null, never, neverHolds))
    }

    @Test
    fun anOvertakenLoadIsDroppedOrHeld() {
        val old = Ask(tickets.next())
        val new = Ask(tickets.next())
        val loading = Latest.None.asking<Ask, Made>(new)
        assertEquals(Landing.Dropped, loading.landing(old, Made(old.ticket), never, neverHolds))
        assertEquals(
            Landing.Held(Latest.Loading(new, Made(old.ticket))),
            loading.landing(old, Made(old.ticket), never) { _, _, _ -> true },
        )
    }

    @Test
    fun nothingLandsWhenNothingIsAwaited() {
        val ask = Ask(tickets.next())
        assertEquals(Landing.Dropped, Latest.Loaded(Made(ask.ticket)).landing(ask, Made(ask.ticket), never, neverHolds))
    }
}
