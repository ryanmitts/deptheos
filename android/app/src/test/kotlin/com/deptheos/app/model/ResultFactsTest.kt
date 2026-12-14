package com.deptheos.app.model

import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.deptheos_ffi.FrameContribution
import uniffi.deptheos_ffi.LegendColor

/** The rail and the depth map's legend of a result with a frame left out. */
class ResultFactsTest {
    private val red = LegendColor(255u, 0u, 0u)
    private val blue = LegendColor(0u, 0u, 255u)

    /** `b` was left out: the stack's frames are `a` and `c`. */
    private val stacked = listOf("a", "c")
    private val colors = listOf(red, null, blue)
    private val contributions = listOf(
        FrameContribution("a", 0.7f, false),
        FrameContribution("b", 0f, true),
        FrameContribution("c", 0.3f, false),
    )

    @Test
    fun theLegendNamesEachStackedFrame() {
        assertEquals(mapOf("a" to red, "c" to blue), legendOf(colors, stacked))
    }

    @Test
    fun theLegendIsEmptyWhenTheColorsDontMatch() {
        assertEquals(emptyMap<String, LegendColor>(), legendOf(listOf(red), stacked))
    }

    @Test
    fun theRailHoldsEveryFrameWithItsOwnShare() {
        val legend = legendOf(colors, stacked)
        val rail = railOf(contributions, stacked, setOf("b"), legend)
        assertEquals(
            listOf(
                RailFrame("a", 0.7f, false, red),
                RailFrame("b", 0f, true, null),
                RailFrame("c", 0.3f, false, blue),
            ),
            rail,
        )
    }

    @Test
    fun withoutAFrameMapTheRailMarksTheFrameLeftOut() {
        val rail = railOf(null, listOf("a", "b", "c"), setOf("b"), emptyMap())
        assertEquals(
            listOf(RailFrame("a", null, false), RailFrame("b", null, true), RailFrame("c", null, false)),
            rail,
        )
    }
}
