package com.deptheos.app.engine

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** After a critical shed in front: Adjust comes back once memory is no longer low, not if the app left first. */
class MemoryNormalTest {
    @Test
    fun normalOnceMemoryIsNoLongerLow() = runTest {
        val readings = ArrayDeque(listOf(true, true, false))
        var waits = 0
        val normal = memoryNormalInFront({ readings.removeFirst() }, { true }) { waits++ }
        assertEquals(true, normal)
        assertEquals(3, waits)
    }

    @Test
    fun notOnceTheAppHasLeft() = runTest {
        var inFront = true
        val normal = memoryNormalInFront({ inFront = false; true }, { inFront }) {}
        assertEquals(false, normal)
    }
}
