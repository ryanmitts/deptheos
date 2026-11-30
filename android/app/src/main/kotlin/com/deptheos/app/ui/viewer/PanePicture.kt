package com.deptheos.app.ui.viewer

import android.graphics.Bitmap
import androidx.annotation.MainThread
import androidx.compose.ui.unit.IntSize
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.toBitmap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import uniffi.deptheos_ffi.Picture
import uniffi.deptheos_ffi.PictureLevel
import uniffi.deptheos_ffi.Pictured
import uniffi.deptheos_ffi.paintTileCore

private val stateLog = AppLog("state")
private val log = AppLog("viewer")

/**
 * What a pane shows (ADR-164): the engine's `Picture` for its tiles, its
 * flat base at most the screen's side, and the picture's full size and
 * levels, read once. The tiles already drawn are the app's own bitmaps
 * and outlive it.
 *
 * Lifecycle: held (by the photo, `panes` drawing it), let go (the photo
 * let go, `panes` still drawing it) or destroyed. Changed only by
 * `drawn`, `undrawn` and `release`, on the main thread: the `Picture` is
 * destroyed once, when it is let go and no pane draws it.
 *
 *     held(n) ──a pane draws it──▶ held(n + 1) ──a pane leaves──▶ held(n)
 *     held(0) ──release──▶ destroyed
 *     held(n > 0) ──release──▶ letGo(n) ──the last pane leaves──▶ destroyed
 */
class PanePicture private constructor(
    val picture: Picture,
    /** Stretched over the full size at fit and down to its own 1:1. */
    val base: Bitmap,
    /** Full size, in pixels: every level is drawn over it. */
    val size: IntSize,
    /** The angle it was drawn at, whatever the value's is now. */
    val angle: Double,
    /** Finest first, as `Picture.tiles` indexes them. */
    val levels: List<PictureLevel>,
    /** A tile's side without its gutter, in its level's pixels. */
    val core: Int,
) {
    private sealed interface Hold {
        data class Held(val panes: Int) : Hold
        data class LetGo(val panes: Int) : Hold
        data object Destroyed : Hold
    }

    /** For the log: no file names. */
    private val number = count.incrementAndGet()
    private var hold: Hold = Hold.Held(0)

    /** A pane draws it from now. */
    @MainThread
    fun drawn() {
        when (val now = hold) {
            is Hold.Held -> setHold(Hold.Held(now.panes + 1))
            is Hold.LetGo -> setHold(Hold.LetGo(now.panes + 1))
            Hold.Destroyed -> Unit
        }
    }

    /** A pane drawing it left. */
    @MainThread
    fun undrawn() {
        when (val now = hold) {
            is Hold.Held -> setHold(Hold.Held(maxOf(now.panes - 1, 0)))
            is Hold.LetGo -> setHold(if (now.panes <= 1) Hold.Destroyed else Hold.LetGo(now.panes - 1))
            Hold.Destroyed -> Unit
        }
    }

    /** Its holder lets go: destroyed now, or once the last pane drawing it leaves. */
    @MainThread
    fun release() {
        when (val now = hold) {
            is Hold.Held -> setHold(if (now.panes == 0) Hold.Destroyed else Hold.LetGo(now.panes))
            is Hold.LetGo, Hold.Destroyed -> Unit
        }
    }

    private fun setHold(to: Hold) {
        stateLog.debug { "picture $number: $hold → $to" }
        hold = to
        if (to == Hold.Destroyed) {
            picture.destroy()
            log.debug { "picture $number let go of" }
        }
    }

    companion object {
        private val count = AtomicInteger()

        /**
         * `pictured` ready to draw, made off the main thread; `null` (the
         * picture let go of) when it has no base.
         */
        suspend fun of(pictured: Pictured): PanePicture? {
            val made = try {
                Blocking.run {
                    val base = pictured.base?.toBitmap()?.apply { setHasMipMap(true) } ?: return@run null
                    val size = pictured.picture.size()
                    PanePicture(
                        pictured.picture,
                        base,
                        IntSize(size.width.toInt(), size.height.toInt()),
                        pictured.picture.angle(),
                        pictured.picture.levels(),
                        paintTileCore().toInt(),
                    )
                }
            } catch (e: CancellationException) {
                pictured.picture.destroy()
                throw e
            }
            if (made == null) pictured.picture.destroy()
            return made
        }
    }
}
