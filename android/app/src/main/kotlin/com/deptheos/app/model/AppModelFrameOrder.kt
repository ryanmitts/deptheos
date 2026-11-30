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
import uniffi.deptheos_ffi.orderWarning

/**
 * Putting the list in an order, off the main thread: capture time reads
 * every frame's. Stack waits for it.
 *
 * Lifecycle: idle or running (the order, its job). Changed only by
 * `FramesModel.setSorting`; leaving running cancels its job.
 *
 *     any ──an order chosen; a change to the list put it in name order──▶ running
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

/**
 * Show `list`, its frames added, removed, relinked or of another pair
 * source. The engine may have put it in name order rather than read the
 * disk; it is then sorted back.
 */
internal fun AppModel.setChangedList(list: ListInfo) {
    // Before the change, which may take it.
    val order = frameOrder
    setList(list)
    sortBack(order)
}

/** Sort the list into `into`, unless it is in it and not being sorted. */
internal fun AppModel.sortBack(into: FrameOrder) {
    if (frames.sorting.isRunning || working.list.order != into) sortList(into)
}

/**
 * The list keeps the order it is in until the result lands, even while
 * `held`; only another working version drops it. Lasting: it reads no
 * GPU, and leaving the app mustn't lose the order.
 */
private fun AppModel.sortList(into: FrameOrder) {
    val words = words ?: return
    val from = working.list
    val job = scope.launch(start = CoroutineStart.LAZY) {
        val me = coroutineContext.job
        val lease = accessInFull(from.files)
        val sorted = try {
            Request.lasting().ask { listSort(it, from, into, words) }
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
