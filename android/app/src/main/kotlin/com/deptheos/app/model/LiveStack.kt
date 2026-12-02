package com.deptheos.app.model

import android.graphics.Bitmap
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.engine.ask
import com.deptheos.app.engine.toBitmap
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import uniffi.deptheos_ffi.AlignmentPreferences
import uniffi.deptheos_ffi.DisplayImage
import uniffi.deptheos_ffi.Engine
import uniffi.deptheos_ffi.LiveFeed
import uniffi.deptheos_ffi.LiveStackObserver
import uniffi.deptheos_ffi.LiveStep
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.StackSettings
import uniffi.deptheos_ffi.StackingPreferences

/**
 * A burst stacked as it is shot (ADR-176): the camera pushes each frame's
 * file once it is written, and the engine stacks them with Pyramid in the
 * order shot. The frames stay on disk, so a live stack that fails or is
 * canceled leaves the burst to be stacked as any other.
 *
 * Starts at once, waiting for the burst's first frame; `most` is the most
 * frames the burst can bring, and `side` the stack so far's longest side
 * (`null`: not made).
 */
@MainThread
class LiveStack internal constructor(
    model: AppModel,
    engine: Engine,
    most: Int,
    settings: StackSettings,
    alignment: AlignmentPreferences,
    stacking: StackingPreferences,
    side: UInt?,
) {
    /**
     * Where a live stack is.
     *
     * Lifecycle: stacking (the frames taken in, and those shot and
     * waiting), finishing or ended. Changed only by `set`, from the
     * engine's steps and the run's return.
     *
     *     stacking ──the burst ended and every frame is in──▶ finishing ──made──▶ ended
     *     stacking or finishing ──failed or canceled──▶ ended
     */
    sealed interface State {
        data class Stacking(val taken: Int, val waiting: Int) : State
        data object Finishing : State
        data object Ended : State

        val name: String
            get() = when (this) {
                is Stacking -> "stacking"
                Finishing -> "finishing"
                Ended -> "ended"
            }
    }

    var state by mutableStateOf<State>(State.Stacking(0, 0))
        private set
    /** The stack so far. */
    var preview by mutableStateOf<Bitmap?>(null)
        private set
    val started = System.nanoTime()
    private val feed = LiveFeed()
    private val request = Request.lasting()
    private val news = LiveNews()

    /** The engine's run, which returns once `finish` has ended the feed. */
    private val run: Deferred<Result<StackResult>> = model.scope.async {
        val listening = model.launch {
            for (n in news.news) {
                n.step?.let(::heard)
                n.preview?.let { preview = it }
            }
        }
        val made = try {
            Result.success(
                request.ask { engine.liveStack(feed, most.toUInt(), settings, alignment, stacking, side, it, news) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            // What it sent before it returned lands first.
            news.finish()
            listening.join()
            feed.destroy()
        }
        set(State.Ended)
        made
    }

    private fun set(to: State) {
        if (state.name != to.name) stateLog.debug { "live stack: ${state.name} → ${to.name}" }
        state = to
    }

    private fun heard(step: LiveStep) {
        if (state == State.Ended) return
        when (step) {
            LiveStep.Waiting -> Unit
            is LiveStep.Taking -> set(State.Stacking(step.taken.toInt(), step.waiting.toInt()))
            is LiveStep.Finishing, LiveStep.Completed -> set(State.Finishing)
        }
    }

    /** A frame written whole to `file`, in the order shot. */
    fun push(file: File) {
        if (state != State.Ended) feed.push(file.path)
    }

    /** The burst has ended: the stack once its last frame is in, or why there is none. */
    suspend fun finish(): Result<StackResult> {
        if (state != State.Ended) feed.finish()
        return run.await()
    }

    /** Stop it; `finish` then says it was canceled. */
    fun cancel() {
        request.cancel()
    }
}

/** A live stack's steps and its picture so far as one channel, as `StackNews`. */
private class LiveNews : LiveStackObserver {
    data class News(val step: LiveStep? = null, val preview: Bitmap? = null)

    val news = Channel<News>(Channel.CONFLATED)
    private val newest = AtomicReference(News())

    override fun step(step: LiveStep) = send { it.copy(step = step) }

    override fun preview(image: DisplayImage) {
        val bitmap = image.toBitmap() ?: return
        send { it.copy(preview = bitmap) }
    }

    /** The run returned: nothing more comes. */
    fun finish() {
        news.close()
    }

    private fun send(change: (News) -> News) {
        news.trySend(newest.updateAndGet(change))
    }
}
