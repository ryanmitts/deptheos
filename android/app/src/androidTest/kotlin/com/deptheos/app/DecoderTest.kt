package com.deptheos.app

import android.graphics.ColorSpace
import android.util.Half
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deptheos.app.engine.AndroidFrameDecoder
import com.deptheos.app.engine.IccProfile
import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FrameColor
import uniffi.deptheos_ffi.FrameHeader
import uniffi.deptheos_ffi.FrameLayout
import uniffi.deptheos_ffi.SampleDepth

/**
 * The frame decoder on the phone's own codecs, over small frames in the
 * test's assets (`decode/`): 64 × 48, four flat quadrants (top left,
 * top right, bottom left, bottom right), written by ImageIO.
 */
@RunWith(AndroidJUnit4::class)
class DecoderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun fixture(name: String): File {
        val file = File(instrumentation.targetContext.cacheDir, "decode/$name")
        file.parentFile!!.mkdirs()
        instrumentation.context.assets.open("decode/$name").use { from ->
            file.outputStream().use { from.copyTo(it) }
        }
        return file
    }

    /** A frame's header and its pixels as the engine receives them. */
    private class Decoded(val header: FrameHeader, val pixels: Memory) {
        private val bytes = if (header.depth == SampleDepth.HALF) 2 else 1

        /** The four samples at `x`, `y`, 0–1. */
        fun at(x: Int, y: Int): FloatArray {
            val at = (y * header.width.toInt() + x) * 4L * bytes
            return FloatArray(4) {
                when (header.depth) {
                    SampleDepth.HALF -> Half.toFloat(pixels.getShort(at + it * 2))
                    else -> (pixels.getByte(at + it).toInt() and 0xFF) / 255f
                }
            }
        }
    }

    private fun decode(name: String): Decoded {
        val opened = AndroidFrameDecoder().openFrame(fixture(name).path)
        val header = opened.header()
        val perSample = if (header.depth == SampleDepth.HALF) 2 else 1
        val length = header.width.toLong() * header.height.toLong() * 4 * perSample
        val pixels = Memory(length)
        opened.decodeInto(Pointer.nativeValue(pixels).toULong(), length.toULong())
        return Decoded(header, pixels)
    }

    private fun assertNear(expected: FloatArray, actual: FloatArray, tolerance: Float) {
        val near = expected.indices.all { abs(expected[it] - actual[it]) <= tolerance }
        assertTrue("expected ${expected.toList()}, got ${actual.toList()}", near)
    }

    /** The frame's own space, from the profile it hands over. */
    private fun spaceOf(header: FrameHeader): ColorSpace.Rgb {
        val color = header.color
        if (color !is FrameColor.Icc) return ColorSpace.get(ColorSpace.Named.SRGB) as ColorSpace.Rgb
        return IccProfile.of(color.profile)!!.toColorSpace()!!
    }

    /** The RGB at `x`, `y` in `into`. */
    private fun Decoded.inSpace(x: Int, y: Int, into: ColorSpace.Named): FloatArray {
        val rgb = at(x, y).copyOf(3)
        return ColorSpace.connect(spaceOf(header), ColorSpace.get(into)).transform(rgb)
    }

    private val red = floatArrayOf(1f, 0f, 0f)
    private val green = floatArrayOf(0f, 1f, 0f)
    private val blue = floatArrayOf(0f, 0f, 1f)
    private val gray = floatArrayOf(0.5f, 0.5f, 0.5f)

    @Test
    fun anUntaggedJpegIsEightBitSrgbAsStored() {
        val frame = decode("srgb.jpg")
        with(frame.header) {
            assertEquals(64u, width)
            assertEquals(48u, height)
            assertEquals(SampleDepth.EIGHT, depth)
            assertEquals(FrameLayout.RGBX, layout)
            assertEquals(FrameColor.Untagged, color)
            assertEquals(1.toUByte(), orientation)
        }
        assertNear(red, frame.at(8, 8).copyOf(3), 0.02f)
        assertNear(green, frame.at(56, 8).copyOf(3), 0.02f)
        assertNear(blue, frame.at(8, 40).copyOf(3), 0.02f)
        assertNear(gray, frame.at(56, 40).copyOf(3), 0.02f)
    }

    @Test
    fun aTurnedJpegIsHandedOverAsStoredWithItsOrientation() {
        val frame = decode("turned.jpg")
        assertEquals(64u, frame.header.width)
        assertEquals(48u, frame.header.height)
        assertEquals(6.toUByte(), frame.header.orientation)
        assertNear(red, frame.at(8, 8).copyOf(3), 0.02f)
    }

    @Test
    fun aJpegWithATrailerIsWhole() {
        assertEquals(FrameLayout.RGBX, decode("trailer.jpg").header.layout)
    }

    @Test
    fun aTruncatedJpegIsNotRead() {
        try {
            decode("truncated.jpg")
            fail("a truncated JPEG opened")
        } catch (e: EngineException.Failed) {
            assertTrue(e.reason, e.reason.startsWith("truncated.jpg: "))
        }
    }

    @Test
    fun aDisplayP3JpegHandsOverItsOwnProfile() {
        val frame = decode("p3.jpg")
        val color = frame.header.color
        assertTrue("$color", color is FrameColor.Icc)
        val profile = IccProfile.of((color as FrameColor.Icc).profile)!!
        assertTrue(profile.describes(ColorSpace.get(ColorSpace.Named.DISPLAY_P3) as ColorSpace.Rgb))
        assertEquals(SampleDepth.EIGHT, frame.header.depth)
        // P3's red, which sRGB can't hold, stays as stored.
        assertNear(red, frame.at(8, 8).copyOf(3), 0.02f)
        assertNear(gray, frame.at(56, 40).copyOf(3), 0.02f)
    }

    @Test
    fun aSixteenBitPngIsHalfFloatsInATaggedSpace() {
        val frame = decode("sixteen.png")
        assertEquals(SampleDepth.HALF, frame.header.depth)
        assertEquals(FrameLayout.RGBX, frame.header.layout)
        // Half floats are always tagged: untagged floats would be taken as linear.
        assertTrue(frame.header.color is FrameColor.Icc)
        assertNear(floatArrayOf(0.25f, 0.5f, 0.75f), frame.inSpace(8, 8, ColorSpace.Named.SRGB), 2e-3f)
        assertNear(floatArrayOf(0.1f, 0.2f, 0.3f), frame.inSpace(56, 8, ColorSpace.Named.SRGB), 2e-3f)
        assertNear(floatArrayOf(0.9f, 0.8f, 0.7f), frame.inSpace(8, 40, ColorSpace.Named.SRGB), 2e-3f)
    }

    @Test
    fun alphaIsPremultiplied() {
        val frame = decode("alpha.png")
        assertEquals(FrameLayout.RGBA, frame.header.layout)
        assertEquals(SampleDepth.EIGHT, frame.header.depth)
        val step = 1.5f / 255
        assertNear(floatArrayOf(1f, 0f, 0f, 1f), frame.at(8, 8), step)
        assertNear(floatArrayOf(0f, 0.5f, 0f, 0.5f), frame.at(56, 8), step)
        assertNear(floatArrayOf(0f, 0f, 0f, 0f), frame.at(8, 40), step)
    }

    @Test
    fun aTenBitHeicIsHalfFloatsInDisplayP3() {
        // 512 × 384, the phone's HEVC decoder taking no smaller 10-bit
        // image, and branded `heix`, which its HEIF reader refuses.
        val frame = decode("ten.heic")
        assertEquals(512u, frame.header.width)
        assertEquals(SampleDepth.HALF, frame.header.depth)
        assertEquals(FrameLayout.RGBX, frame.header.layout)
        assertNear(red, frame.inSpace(8, 8, ColorSpace.Named.DISPLAY_P3), 0.03f)
        assertNear(gray, frame.inSpace(448, 320, ColorSpace.Named.DISPLAY_P3), 0.03f)
    }

    @Test
    fun aTurnedHeicTakesItsContainersOrientation() {
        val frame = decode("turned.heic")
        assertEquals(64u, frame.header.width)
        assertEquals(48u, frame.header.height)
        assertEquals(6.toUByte(), frame.header.orientation)
        assertNear(red, frame.inSpace(8, 8, ColorSpace.Named.DISPLAY_P3), 0.03f)
    }

    @Test
    fun aWrittenProfileDescribesItsSpace() {
        for (named in listOf(ColorSpace.Named.SRGB, ColorSpace.Named.DISPLAY_P3, ColorSpace.Named.ADOBE_RGB,
            ColorSpace.Named.LINEAR_EXTENDED_SRGB, ColorSpace.Named.BT2020)) {
            val space = ColorSpace.get(named) as ColorSpace.Rgb
            val profile = IccProfile.of(IccProfile.write(space)!!)!!
            assertTrue("$named", profile.describes(space))
            val back = profile.toColorSpace()!!
            val adapted = ColorSpace.adapt(space, ColorSpace.ILLUMINANT_D50) as ColorSpace.Rgb
            assertArrayEquals("$named", adapted.transform, back.transform, 1e-4f)
        }
    }
}
