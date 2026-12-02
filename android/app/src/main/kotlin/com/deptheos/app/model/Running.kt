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
 * What is running, as iOS's and the desktop's `Running`. A batch runs its
 * stacks one at a time; the stack's own state is its `StackingState`.
 *
 * Lifecycle: idle, live (a burst's `LiveStack`), stacking (its
 * `StackingState`) or batch (its run, with its stack, if any). Changed
 * only by `AppModel.setRunning`, `setStack`, `setLive` and `setLiveEnded`,
 * from `AppModel.stack`, the batch's driver (`AppModelBatch.kt`) and the
 * camera (`AppModelCamera.kt`).
 *
 *     idle ──a burst begins with Live Stack on──▶ live(l)
 *     live(l) ──its burst ended, made or not, or was discarded──▶ idle
 *     idle ──Stack──▶ stacking(s)
 *     stacking(s) ──kept, canceled or failed──▶ idle
 *     idle ──Start in New Batch──▶ batch(run, none)
 *     batch(run, none) ──its queue says stack──▶ batch(run, s)
 *     batch(run, s) ──that stack kept, canceled or failed──▶ batch(run, none)
 *     batch(run, none) ──its summary──▶ idle
 */
sealed interface Running {
    data object Idle : Running
    /** A burst stacked as it is shot (ADR-176). */
    data class Live(val live: LiveStack) : Running
    data class Stacking(override val stack: StackingState) : Running
    /** Paused, or between stacks, while `stack` is none. */
    data class Batch(val run: BatchRun, override val stack: StackingState?) : Running

    /** The stack running, alone or as its batch's. */
    val stack: StackingState? get() = null

    val batch: BatchRun? get() = (this as? Batch)?.run

    /** A live stack, stack or batch is under way. */
    val isActive: Boolean get() = this !is Idle

    /** The whole run's progress, 0 to 1: a batch's stacks done and the current one's share. */
    val fraction: Double?
        get() = when (this) {
            Idle, is Live -> null
            is Stacking -> stack.fraction
            is Batch -> run.queue.fraction(stack?.fraction ?: 0.0)
        }

    val name: String
        get() = when (this) {
            Idle -> "idle"
            is Live -> "a live stack"
            is Stacking -> "a stack"
            is Batch -> if (stack == null) "a batch, between stacks" else "a batch, stacking"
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
