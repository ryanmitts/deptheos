package com.deptheos.app.engine

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import com.sun.jna.Pointer
import java.io.File
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FrameColor
import uniffi.deptheos_ffi.FrameDecoder
import uniffi.deptheos_ffi.FrameHeader
import uniffi.deptheos_ffi.FrameLayout
import uniffi.deptheos_ffi.OpenedFrame
import uniffi.deptheos_ffi.SampleDepth

/**
 * The engine's decoder for standard images (JPEG, PNG, HEIC, WebP), on
 * ImageDecoder. A frame is decoded whole when opened, upright (ImageDecoder
 * applies its EXIF orientation) and converted to sRGB, at 8 bits.
 */
class AndroidFrameDecoder : FrameDecoder {
    override fun openFrame(path: String): OpenedFrame {
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
        } catch (e: Exception) {
            throw EngineException.Failed(e.message ?: "unreadable")
        }
        if (bitmap.config != Bitmap.Config.ARGB_8888) {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            bitmap.recycle()
            return DecodedFrame(copy)
        }
        return DecodedFrame(bitmap)
    }
}

/** An opened frame: its bitmap, RGBA in memory, premultiplied. */
private class DecodedFrame(private val bitmap: Bitmap) : OpenedFrame {
    override fun header() = FrameHeader(
        width = bitmap.width.toUInt(),
        height = bitmap.height.toUInt(),
        depth = SampleDepth.EIGHT,
        layout = if (bitmap.hasAlpha()) FrameLayout.RGBA else FrameLayout.RGBX,
        color = FrameColor.Untagged,
        orientation = 1u,
    )

    override fun decodeInto(destination: ULong, length: ULong) {
        if (length.toLong() != bitmap.byteCount.toLong()) {
            throw EngineException.Failed("asked for $length bytes of ${bitmap.byteCount}")
        }
        val buffer = Pointer(destination.toLong()).getByteBuffer(0, length.toLong())
        bitmap.copyPixelsToBuffer(buffer)
        bitmap.recycle()
    }
}
