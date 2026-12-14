package com.deptheos.app.model

import com.deptheos.app.engine.AppLog
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import uniffi.deptheos_ffi.EngineException

/** Stack's check: a check that fails says why, as a problem does; a canceled one is asked again. */
class StackCheckTest {
    private val message = { e: Exception -> (e as? EngineException.Failed)?.reason ?: "unexpected" }

    @Before
    fun quiet() {
        AppLog.toFile = { _, _, _ -> }
    }

    @Test
    fun aProblemIsTheEngines() = runTest {
        assertEquals(StackCheck("Too few frames."), checkStack(message) { "Too few frames." })
        assertEquals(StackCheck(null), checkStack(message) { null })
    }

    @Test
    fun aFailedCheckSaysWhy() = runTest {
        val check = checkStack(message) { throw EngineException.Failed("The GPU stopped.") }
        assertEquals(StackCheck("The GPU stopped."), check)
    }

    @Test
    fun aCanceledCheckHasNoAnswer() = runTest {
        assertNull(checkStack(message) { throw EngineException.Canceled() })
    }
}
