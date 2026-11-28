package com.deptheos.app.model

import android.graphics.Bitmap
import com.deptheos.app.engine.toBitmap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
import uniffi.deptheos_ffi.DisplayImage
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.StackObserver
import uniffi.deptheos_ffi.StackPhase
import uniffi.deptheos_ffi.StackProgress
import uniffi.deptheos_ffi.StackResult

/**
 * What is running, as iOS's and the desktop's `Running`.
 *
 * Lifecycle: idle, or stacking (its `StackingState`). Changed only by
 * `AppModel.setRunning`, from `AppModel.stack` and its run.
 *
 *     idle ──Stack──▶ stacking(s)
 *     stacking(s) ──kept, canceled or failed──▶ idle
 */
sealed interface Running {
    data object Idle : Running
    data class Stacking(val stack: StackingState) : Running

    val name: String
        get() = when (this) {
            Idle -> "idle"
            is Stacking -> "a stack"
        }
}

/** A stack in progress, inside `Running`. */
data class StackingState(
    /** The engine's run, canceled to stop it. */
    val request: Request,
    val stage: Stage,
    /** The live map, newest first, while the engine sends one. */
    val liveMap: Bitmap? = null,
) {
    /**
     * Where a stack in progress is.
     *
     * Lifecycle: running (the engine's progress) or saving (the result
     * made). Changed only by the run in `AppModel.stack`.
     *
     *     running ──the engine made it──▶ saving ──kept──▶ (no stack)
     *        └──canceled or failed──▶ (no stack)
     */
    sealed interface Stage {
        data class Stacking(val progress: StackProgress) : Stage
        /** Being written to the Library: nothing is left to cancel. */
        data class Saving(val made: StackResult) : Stage
    }

    /** 0 to 1. */
    val fraction: Double
        get() = when (stage) {
            is Stage.Stacking -> stage.progress.fraction
            is Stage.Saving -> 1.0
        }

    val isSaving: Boolean get() = stage is Stage.Saving

    companion object {
        /** Before the engine has said anything, for a stack of `frames`. */
        fun starting(frames: Int) = StackProgress(
            phase = StackPhase.STARTED, current = 0u, total = frames.toUInt(), taken = 0u,
            reversed = false, fraction = 0.0,
        )
    }
}

/**
 * A running stack's progress and live map as one channel, read on the main
 * thread. Only the newest waits (conflated), so a lagging main thread skips
 * to it; a run's end is its call's return.
 */
class StackNews : StackObserver {
    data class News(val progress: StackProgress? = null, val liveMap: Bitmap? = null)

    val news = Channel<News>(Channel.CONFLATED)
    private val newest = AtomicReference(News())

    override fun progress(progress: StackProgress) = send { it.copy(progress = progress) }

    override fun liveMap(image: DisplayImage) {
        val bitmap = image.toBitmap() ?: return
        send { it.copy(liveMap = bitmap) }
    }

    /** The run returned: nothing more comes. */
    fun finish() {
        news.close()
    }

    private fun send(change: (News) -> News) {
        news.trySend(newest.updateAndGet(change))
    }
}
