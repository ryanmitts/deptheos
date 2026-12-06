package com.deptheos.app.model

import com.deptheos.app.engine.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LatestLoadTest {
    private var state: Latest<Ask, Made> = Latest.None

    @Before
    fun quiet() {
        AppLog.toFile = { _, _, _ -> }
    }

    /** A `LatestLoad` on the test's clock, under a supervisor as the app's `MainScope` is. */
    private fun TestScope.loads() = LatestLoad("test", CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()))

    private fun LatestLoad.ask(
        landed: (Made?) -> Unit = {},
        ended: () -> Unit = {},
        make: suspend (Ask) -> Made?,
    ): Ask {
        val ask = Ask(ticket())
        state = state.asking(ask)
        load(ask, { state }, { state = it }, landed = landed, ended = ended) { make(ask) }
        return ask
    }

    @Test
    fun anErrorFromMakeFailsTheLoadAndTheNextStillRuns() = runTest {
        val loads = loads()
        val first = loads.ask { throw OutOfMemoryError("no room for the picture") }
        advanceUntilIdle()
        assertEquals(Latest.Failed(first), state)

        val second = loads.ask { Made(it.ticket) }
        advanceUntilIdle()
        assertEquals(Latest.Loaded(Made(second.ticket)), state)
    }

    @Test
    fun aThrowAsItLandsFailsTheLoadAndTheNextStillRuns() = runTest {
        val loads = loads()
        var ends = 0
        loads.ask(landed = { error("landed broke") }, ended = { ends++ }) { Made(it.ticket) }
        advanceUntilIdle()
        assertEquals(1, ends)

        val second = loads.ask { Made(it.ticket) }
        advanceUntilIdle()
        assertEquals(Latest.Loaded(Made(second.ticket)), state)
    }

    @Test
    fun aThrowFromEndedLeavesTheNextLoadToRun() = runTest {
        val loads = loads()
        loads.ask(ended = { error("ended broke") }) { Made(it.ticket) }
        advanceUntilIdle()

        val second = loads.ask { Made(it.ticket) }
        advanceUntilIdle()
        assertEquals(Latest.Loaded(Made(second.ticket)), state)
    }

    @Test
    fun aFailedMakeIsAFailedLoad() = runTest {
        val loads = loads()
        val ask = loads.ask { throw IllegalStateException("no picture") }
        advanceUntilIdle()
        assertEquals(Latest.Failed(ask), state)
    }
}
