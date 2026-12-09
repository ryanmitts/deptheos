package com.deptheos.app.ui.workspace

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceChromeTest {

    @Test
    fun toolBarPicksWidestLayoutThatFits() {
        assertEquals(
            ToolBarLayout.HORIZONTAL,
            pickToolBarLayout(availablePx = 276f, horizontalNeededPx = 248f, stackedNeededPx = 187f),
        )
        assertEquals(
            ToolBarLayout.HORIZONTAL,
            pickToolBarLayout(availablePx = 248f, horizontalNeededPx = 248f, stackedNeededPx = 187f),
        )
        assertEquals(
            ToolBarLayout.STACKED,
            pickToolBarLayout(availablePx = 224f, horizontalNeededPx = 248f, stackedNeededPx = 187f),
        )
        assertEquals(
            ToolBarLayout.STACKED,
            pickToolBarLayout(availablePx = 187f, horizontalNeededPx = 248f, stackedNeededPx = 187f),
        )
        assertEquals(
            ToolBarLayout.ICONS_ONLY,
            pickToolBarLayout(availablePx = 180f, horizontalNeededPx = 248f, stackedNeededPx = 187f),
        )
    }

    @Test
    fun topBarKeepsExportInlineWhileViewingAndOverflowsOnNarrowEditingBars() {
        assertTrue(showExportInline(viewing = true, innerWidth = 336.dp))
        assertFalse(showExportInline(viewing = false, innerWidth = 336.dp))
        assertTrue(showExportInline(viewing = false, innerWidth = 388.dp))
    }
}
