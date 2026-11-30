package com.deptheos.app.model

import com.deptheos.app.engine.ask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.ListInfo
import uniffi.deptheos_ffi.OrderWarningInfo
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.Source
import uniffi.deptheos_ffi.listSort
import uniffi.deptheos_ffi.listSortsFromDisk
import uniffi.deptheos_ffi.orderWarning

/**
 * Putting the list in an order, off the main thread: capture time reads
 * every frame's. Stack waits for it.
 *
 * Lifecycle: idle or running (the order, its job). Changed only by
 * `FramesModel.setSorting`; leaving running cancels its job.
 *
 *     any ──an order chosen; frames added or relinked in capture-time order──▶ running
 *     running ──the list changed while it read──▶ running (sorted again)
 *     running ──shown, it failed, or another working version on screen──▶ idle
 */
sealed interface Sorting {
    data object Idle : Sorting

    /** The list takes `order` when it lands. */
    data class Running(val order: FrameOrder, val job: Job) : Sorting

    val isRunning: Boolean get() = this is Running

    val name: String
        get() = when (this) {
            Idle -> "idle"
            is Running -> "running, $order"
        }
}

/** The order the list is in, or is being sorted into. */
val AppModel.frameOrder: FrameOrder
    get() = (frames.sorting as? Sorting.Running)?.order ?: working.list.order

/** Sort by Name, Sort by Capture Time. */
fun AppModel.sortFrames(by: FrameOrder) {
    if (held || by == frameOrder) return
    sortList(by)
}

/** Frames were added or relinked: sort again if sorting, or if the order reads their times. */
internal fun AppModel.sortAgain() {
    if (frames.sorting.isRunning || listSortsFromDisk(working.list)) sortList(frameOrder)
}

/**
 * The result lands even while `held`, so frames just added never stay out
 * of their order; only another working version drops it.
 */
private fun AppModel.sortList(into: FrameOrder) {
    val from = working.list
    val job = scope.launch(start = CoroutineStart.LAZY) {
        val me = coroutineContext.job
        val lease = accessInFull(from.files)
        val sorted = try {
            Request().ask { listSort(it, from, into) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if ((frames.sorting as? Sorting.Running)?.job === me) {
                frames.setSorting(Sorting.Idle)
                report(e)
            }
            return@launch
        } finally {
            lease.close()
        }
        if ((frames.sorting as? Sorting.Running)?.job !== me) return@launch
        if (working.list != from) return@launch sortList(into)
        frames.setSorting(Sorting.Idle)
        setList(sorted)
        (presented as? Presented.Batch)?.sheet?.listSorted()
    }
    frames.setSorting(Sorting.Running(into, job))
    job.start()
}

/**
 * `access`, never canceled: a folder it finds moved changes the list,
 * which cancels the caller but mustn't cut the relink short.
 */
private suspend fun AppModel.accessInFull(files: List<String>): Lease = withContext(NonCancellable) { access(files) }

/** What the frame order check reads. Excluding frames doesn't change it. */
data class OrderKey(
    val files: List<String>,
    val source: Source,
    val order: FrameOrder,
    /** A frame found again is checked again. */
    val unavailable: Set<String>,
)

/** `warning`: the engine's, if any. */
data class OrderCheck(val warning: OrderWarningInfo?)

/** The engine's frame order warning for the list, over it. Not while it is sorted. */
val AppModel.orderWarning: OrderWarningInfo?
    get() {
        val words = words ?: return null
        val list = working.list
        if (list.files.isEmpty() || frames.sorting.isRunning) return null
        val key = OrderKey(list.files, list.source, list.order, frames.unavailable.keys.toSet())
        return memos.orderCheck.answer(key) { asked ->
            val lease = accessInFull(asked.files)
            try {
                val considered = ListInfo(asked.files, emptyList(), asked.source, asked.order)
                OrderCheck(Request().ask { orderWarning(it, considered, words) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                unanswered("frame order", e)
                null
            } finally {
                lease.close()
            }
        }?.warning
    }
