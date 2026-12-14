package com.deptheos.app.model

import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.deptheos_ffi.ListRow
import uniffi.deptheos_ffi.RawBackend

/** What Stack's check asks of the engine: the included frames, those that can't be found counted. */
class StackCheckKeyTest {
    private fun row(file: String, included: Boolean = true) = ListRow(file, file, listOf(file), included, false)

    @Test
    fun includedFramesThatCantBeFoundAreCounted() {
        val rows = listOf(row("a"), row("b"), row("c", included = false), row("d"))
        val key = StackCheckKey.of(rows, setOf("b", "c"), RawBackend.entries.first())
        assertEquals(4, key.listed)
        assertEquals(listOf("a", "b", "d"), key.included)
        // "c" can't be found either, but it isn't stacked.
        assertEquals(1, key.missing)
    }

    @Test
    fun noneMissingWhenEveryFrameIsThere() {
        val key = StackCheckKey.of(listOf(row("a"), row("b")), emptySet(), RawBackend.entries.first())
        assertEquals(0, key.missing)
    }
}
