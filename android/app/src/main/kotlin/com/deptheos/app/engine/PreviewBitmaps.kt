package com.deptheos.app.engine

import android.graphics.Bitmap
import android.view.Choreographer
import androidx.annotation.MainThread
import androidx.core.graphics.createBitmap
import com.sun.jna.Pointer
import uniffi.deptheos_ffi.AdjustPreview
import uniffi.deptheos_ffi.ScreenSpace

/**
 * Adjust's drag previews and clipping marks as bitmaps (ADR-139): each preview's pixels are
 * copied once, from where the engine holds them, into a bitmap of this
 * pool, and the preview is let go of at once, so its buffer is back in the
 * session's slot before the next tick. A bitmap replaced on screen comes
 * back to the pool two frames later, once nothing draws it. Main thread
 * only; the copy runs on `Blocking`.
 */
@MainThread
class PreviewBitmaps {
    private val free = ArrayList<Bitmap>()
    private var open = true

    /**
     * `preview`'s pixels in a bitmap of the pool, the preview let go of;
     * `null` if it has none. `clear`: its alpha counts, as the clipping
     * marks' does (premultiplied).
     */
    suspend fun copy(preview: AdjustPreview, clear: Boolean): Bitmap? {
        val (width, height) = preview.width().toInt() to preview.height().toInt()
        val address = preview.pixelsAddress()
        val bytes = preview.byteCount().toLong()
        if (width == 0 || height == 0 || address == 0uL || bytes != width.toLong() * height * 4) {
            preview.destroy()
            return null
        }
        val bitmap = take(width, height, preview.space())
        bitmap.setHasAlpha(clear)
        try {
            // The engine's 8-bit RGBA is a bitmap's own order: one copy, read in place.
            Blocking.run { bitmap.copyPixelsFromBuffer(Pointer(address.toLong()).getByteBuffer(0, bytes)) }
        } catch (e: Throwable) {
            retire(bitmap)
            throw e
        } finally {
            preview.destroy()
        }
        return bitmap
    }

    private fun take(width: Int, height: Int, space: ScreenSpace): Bitmap {
        val colors = space.colorSpace
        val fits = free.indexOfFirst { it.width == width && it.height == height && it.colorSpace == colors }
        if (fits >= 0) return free.removeAt(fits)
        // A size no longer drawn isn't kept.
        free.clear()
        return createBitmap(width, height, Bitmap.Config.ARGB_8888, false, colors)
    }

    /** `bitmap` is off screen: free again once the frames drawing it are done. */
    fun retire(bitmap: Bitmap) {
        val frames = Choreographer.getInstance()
        frames.postFrameCallback {
            frames.postFrameCallback { if (open && free.size < KEPT) free.add(bitmap) }
        }
    }

    /** Adjust left: nothing more is kept. */
    fun close() {
        open = false
        free.clear()
    }

    /** Adjust opened again. */
    fun reopen() {
        open = true
    }

    private companion object {
        /** The one drawn into while another shows. */
        const val KEPT = 2
    }
}
