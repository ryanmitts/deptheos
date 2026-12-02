package com.deptheos.app.model

import com.deptheos.app.R
import com.deptheos.app.engine.ask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.Batch
import uniffi.deptheos_ffi.BatchAction
import uniffi.deptheos_ffi.BatchPlan
import uniffi.deptheos_ffi.BatchQueue
import uniffi.deptheos_ffi.BatchStatus
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.RenderMade
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.StackSettings
import uniffi.deptheos_ffi.newBatch
import uniffi.deptheos_ffi.newStackId

// New Batch: many stacks from folders, run one after another by the
// engine's batch machine (ADR-144), which says what to do; the app does it
// and reports back.

/**
 * A batch run: the stacks still to make, in turn, with the settings as at
 * Start, each kept under the run's header. Inside `Running.Batch`.
 */
data class BatchRun(
    val batch: Batch,
    /** The engine's name for the run ("Auto sort · 9 skipped"), for the system's progress. */
    val title: String,
    val settings: StackSettings,
    /** The order each job's frames are in. */
    val order: FrameOrder,
    /** Each job's stack, by place in the run, as its unstacked record names it (`BatchAction.RecordUnstacked`). */
    val stacks: List<String>,
    /** The engine's machine: it says what to do. */
    val queue: BatchQueue,
    /** As of its last change, for the views. */
    val status: BatchStatus,
) {
    /** "Batch 2 of 14 · P1010217–219", "Batch 2 of 14 · paused": the engine's words. */
    val progress: String get() = status.progress
}

/** New Batch… in the Library: its sheet, with no folders yet. */
fun AppModel.openNewBatch() {
    if (engine == null || libraryHeld) return
    present(Presented.Batch(BatchSheetModel(this)))
}

/** Start `plan`, with the settings as they are now. */
internal fun AppModel.startBatch(plan: BatchPlan) {
    val words = words ?: return
    if (busy || engine == null) return
    if (plan.jobs.isEmpty()) {
        notice = string(R.string.batch_nothing_to_stack, plan.summary)
        return
    }
    notice = null
    val queue = BatchQueue(plan.jobs, words)
    val batch = newBatch(plan)
    val stacks = plan.jobs.map { newStackId() }
    val run = BatchRun(batch, words.batchLabel(batch), settings, plan.order, stacks, queue, queue.status())
    appLog.info { "batch: started, ${plan.jobs.size} stacks" }
    setRunning(Running.Batch(run, null))
    launch { driveBatch(queue.start()) }
}

/** Cancel: what runs stops; what is made is kept. */
internal fun AppModel.cancelBatch() {
    running.batch?.let { perform(it.queue.cancel()) }
}

/**
 * The GPU can't be used for now: nothing more starts, and the stack
 * running is stopped and run again on `resumeBatch`. For what holds the
 * app in the background, as iOS pauses a batch it is given no time for.
 */
fun AppModel.pauseBatch() {
    running.batch?.let { perform(it.queue.pause()) }
}

/** The GPU is the app's again: a paused batch goes on. */
fun AppModel.resumeBatch() {
    running.batch?.let { perform(it.queue.resume()) }
}

/**
 * Do what the queue said, from outside its driver (Cancel, a pause). The
 * queue starts a stack only when none runs, so this never makes a second
 * driver.
 */
private fun AppModel.perform(actions: List<BatchAction>) {
    refreshBatchStatus()
    if (actions.isEmpty()) return
    launch { driveBatch(actions) }
}

/** Do each thing the queue says and report back, until it says nothing more. */
private suspend fun AppModel.driveBatch(actions: List<BatchAction>) {
    val pending = ArrayDeque(actions)
    while (true) {
        val action = pending.removeFirstOrNull() ?: return
        val run = running.batch ?: return
        when (action) {
            is BatchAction.Stack -> pending += if (run.queue.status().canceled) {
                // Canceled while the last render saved: not started.
                run.queue.stopped()
            } else {
                refreshBatchStatus()
                when (val ran = runBatchStack(run, action.frames)) {
                    is BatchStackRun.Made -> keepBatchRender(run, ran.result)
                    BatchStackRun.Canceled -> run.queue.stopped()
                    is BatchStackRun.Failed -> run.queue.failed(ran.message)
                }
            }
            BatchAction.CancelStack -> running.stack?.request?.cancel()
            // Every job kept as unstacked until it fails or the run ends, so a run
            // the system ends leaves what is left to try again.
            is BatchAction.RecordUnstacked -> write { engine ->
                engine.recordUnstacked(action.jobs, run.stacks, run.order, run.settings, run.batch, action.why)
            }
            // Kept under the run, to find and try again.
            is BatchAction.RecordFailure -> write { engine ->
                val job = action.job
                val stack = run.stacks[action.no.toInt()]
                engine.saveFailure(job.label, job.frames, run.order, run.settings, stack, run.batch, action.error)
            }?.let { history.failureSaved(it) }
            is BatchAction.Finish -> return finishBatch(action.summary)
        }
        refreshBatchStatus()
    }
}

/** How a batch's stack ended. */
private sealed interface BatchStackRun {
    /** Shown as saving until `keepBatchRender` keeps it. */
    data class Made(val result: StackResult) : BatchStackRun
    data object Canceled : BatchStackRun
    data class Failed(val message: String) : BatchStackRun
}

/** Stack `frames` as `run`'s next, its progress and live map on screen. */
private suspend fun AppModel.runBatchStack(run: BatchRun, frames: List<String>): BatchStackRun {
    val engine = engine ?: return BatchStackRun.Failed(string(R.string.unexpected_problem))
    val now = running as? Running.Batch ?: return BatchStackRun.Canceled
    // Lasting: canceled only by the machine's CancelStack.
    val request = Request.lasting()
    val news = StackNews()
    setRunning(now.copy(stack = StackingState(request, StackingState.Stage.Stacking(StackingState.starting(frames.size)))))
    // Their roots' mirrors, held while the stack reads them.
    val lease = access(frames, request)
    val listening = launch {
        for (n in news.news) {
            val stack = running.stack ?: continue
            if (stack.request !== request || stack.isSaving) continue
            setStack(
                stack.copy(
                    stage = n.progress?.let { StackingState.Stage.Stacking(it) } ?: stack.stage,
                    liveMap = n.liveMap ?: stack.liveMap,
                ),
            )
        }
    }
    val (alignment, stacking) = preferences.alignment to preferences.stacking
    val ran = try {
        val made = request.ask { engine.stack(frames, run.order, run.settings, alignment, stacking, AppModel.LIVE_SIDE, it, news) }
        BatchStackRun.Made(made)
    } catch (e: EngineException.Canceled) {
        BatchStackRun.Canceled
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        BatchStackRun.Failed(message(e))
    } finally {
        news.finish()
        listening.join()
        lease.close()
    }
    if (ran is BatchStackRun.Made) {
        running.stack?.takeIf { it.request === request }?.let { setStack(it.copy(stage = StackingState.Stage.Saving(ran.result))) }
        stateLog.debug { "batch: stack saving" }
    } else {
        stateLog.debug { "batch: stack ${if (ran is BatchStackRun.Canceled) "stopped" else "failed"}" }
        endBatchStack()
    }
    return ran
}

/**
 * Keep the render just made as the machine says, into its job's stack,
 * which the save takes out of the unstacked records; then what else it
 * says to do. Not shown: the stack on screen keeps its own.
 */
private suspend fun AppModel.keepBatchRender(run: BatchRun, made: StackResult): List<BatchAction> {
    val stacked = run.queue.stacked()
    val save = stacked.save
    val saved = if (save == null) {
        emptyList()
    } else {
        var why = string(R.string.unexpected_problem)
        // A Library write is never canceled (ADR-143).
        val render = withContext(NonCancellable) {
            try {
                engine?.saveRender(save.listed, made, run.stacks[save.job.toInt()], RenderMade.Batch(run.batch))
            } catch (e: Exception) {
                why = message(e)
                null
            }
        }
        if (render != null) {
            history.saved(render)
            run.queue.saved(save.stack)
        } else {
            appLog.error { "a batch's render couldn't be kept: ${private(why)}" }
            run.queue.saveFailed(save.stack, why)
        }
    }
    made.destroy()
    stateLog.debug { "batch: stack kept" }
    endBatchStack()
    return stacked.then + saved
}

/** The batch's stack ended; the batch goes on. */
private fun AppModel.endBatchStack() {
    val now = running as? Running.Batch ?: return
    if (now.stack != null) setRunning(now.copy(stack = null))
}

/** The status as the queue has it now, for the views and the system's progress. */
private fun AppModel.refreshBatchStatus() {
    val now = running as? Running.Batch ?: return
    val status = now.run.queue.status()
    if (status != now.run.status) setRunning(now.copy(run = now.run.copy(status = status)))
}

/**
 * The run is over: its summary is said over the photo, the stacks it
 * didn't make join the failures to try again, and Stacking goes back to
 * the Library, which shows what it made.
 */
private suspend fun AppModel.finishBatch(summary: String) {
    appLog.info { "batch: ended" }
    notice = summary
    setRunning(Running.Idle)
    write { it.batchEnded() }?.let { history.batchEnded(it) }
    if (screen == Screen.Stacking) setScreen(Screen.Library)
}
