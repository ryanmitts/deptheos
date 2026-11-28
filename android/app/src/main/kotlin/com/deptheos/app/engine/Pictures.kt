package com.deptheos.app.engine

import android.graphics.Bitmap
import android.graphics.ColorSpace
import androidx.core.graphics.createBitmap
import java.nio.ByteBuffer
import uniffi.deptheos_ffi.DisplayImage
import uniffi.deptheos_ffi.ScreenSpace

/** The color space a picture in these colors is tagged with (ADR-172). */
val ScreenSpace.colorSpace: ColorSpace
    get() = ColorSpace.get(
        when (this) {
            ScreenSpace.SRGB -> ColorSpace.Named.SRGB
            ScreenSpace.DISPLAY_P3 -> ColorSpace.Named.DISPLAY_P3
        },
    )

/**
 * The engine's 8-bit RGBA as a bitmap tagged with its space: the engine
 * hands Android pixels in a bitmap's own order (`DISPLAY_FORMAT`), so this
 * is one copy, no reordering. `null` for an empty image.
 */
fun DisplayImage.toBitmap(): Bitmap? {
    if (width == 0u || height == 0u || pixels.size != width.toInt() * height.toInt() * 4) return null
    val bitmap = createBitmap(width.toInt(), height.toInt(), Bitmap.Config.ARGB_8888, false, space.colorSpace)
    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
    return bitmap
}
