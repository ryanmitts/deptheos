package com.deptheos.app.ui.viewer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomToFitTest {
    private val view = Size(1000f, 2000f)
    private val portraitImage = Size(3000f, 4000f)

    @Test
    fun fittedPhotoFitsIntoClearRegionAboveSheet() {
        val zoom = ViewerZoom()
        assertTrue(zoom.isFitted)

        val viewing = ZoomToFit(view, portraitImage, Edges(top = 120f, bottom = 200f), Edges(top = 120f, bottom = 200f))
        val adjust = ZoomToFit(view, portraitImage, Edges(top = 120f, bottom = 840f), Edges(top = 120f, bottom = 840f))

        val atViewing = zoom.place(viewing)
        val atAdjust = zoom.place(adjust)

        // With an 840 px sheet (leaving 1040 px height >= 35%), the fitted photo shrinks and centers above the sheet.
        assertTrue(atAdjust.scale < atViewing.scale)
        val adjustBottom = atAdjust.top + portraitImage.height * atAdjust.scale
        assertTrue(adjustBottom <= view.height - 840f + 0.5f)
        assertTrue(atAdjust.top >= 120f - 0.5f)
    }

    @Test
    fun zoomedPhotoNeverRescalesOrShiftsWhenSheetOpens() {
        val zoom = ViewerZoom()
        val viewing = ZoomToFit(view, portraitImage, Edges(top = 120f, bottom = 200f), Edges(top = 120f, bottom = 200f))
        val adjust = ZoomToFit(view, portraitImage, Edges(top = 120f, bottom = 840f), Edges(top = 120f, bottom = 840f))

        // Zoom in to 3x viewFit centered on the middle of the image.
        val (relative, center) = viewing.zoomedIn(viewing.placeFitted(), Offset(500f, 1000f))
        zoom.set(relative, center)
        assertFalse(zoom.isFitted)

        val beforeSheet = zoom.place(viewing)
        val withSheet = zoom.place(adjust)

        assertEquals(beforeSheet.scale, withSheet.scale, 0.0001f)
        assertEquals(beforeSheet.left, withSheet.left, 0.01f)
        assertEquals(beforeSheet.top, withSheet.top, 0.01f)
    }

    @Test
    fun pinchFromFittedHasZeroDiscontinuity() {
        val fitter = ZoomToFit(view, portraitImage, Edges(top = 120f, bottom = 840f), Edges(top = 120f, bottom = 840f))
        val fitted = fitter.placeFitted()
        val (relative, center) = fitter.transformed(fitted, Offset(500f, 600f), Offset(500f, 600f), 1.0f)
        val after = fitter.place(relative, center, fitted = false)

        assertEquals(fitted.scale, after.scale, 0.0001f)
    }

    @Test
    fun keptInsetsFitAboveATallSheet() {
        // A 1400 px sheet leaves 480 px (24%): ignored unless kept.
        val tall = Edges(top = 120f, bottom = 1400f)
        val ignored = ZoomToFit(view, portraitImage, tall, tall).placeFitted()
        val kept = ZoomToFit(view, portraitImage, tall.copy(kept = true), tall).placeFitted()

        assertTrue(ignored.top + portraitImage.height * ignored.scale > view.height - 1400f)
        assertTrue(kept.top >= 120f - 0.5f)
        assertTrue(kept.top + portraitImage.height * kept.scale <= view.height - 1400f + 0.5f)
    }
}
