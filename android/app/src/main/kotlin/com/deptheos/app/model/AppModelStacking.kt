package com.deptheos.app.model

import com.deptheos.app.R
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.ListInfo
import uniffi.deptheos_ffi.RenderMade
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.listAdd
import uniffi.deptheos_ffi.newStackId
import uniffi.deptheos_ffi.sampleFolder
import uniffi.deptheos_ffi.stackProblem

// Stack, and Try a Sample Stack, which opens a sample ready to stack.

/** Copy `sample` in once and open it as a new stack, ready to stack. */
fun AppModel.trySample(sample: SampleStack) {
    if (engine == null || busy) return
    setSampleCopy(SampleCopy.Copying(sample))
    launch {
        val started = System.nanoTime()
        val (bundled, free) = try {
            files.unpacked(sampleFolder(sample.bridged)) to files.free().coerceAtLeast(0).toULong()
        } catch (e: Exception) {
            appLog.error { "the sample ${sample.name} couldn't be unpacked or its room measured: ${e.message}" }
            setSampleCopy(SampleCopy.Idle)
            error = ErrorMessage(null, string(R.string.sample_not_copied))
            return@launch
        }
        val copied = ask { engine, request ->
            engine.copySample(request, sample.bridged, bundled.path, files.imports.path, free)
        }
        if (copied == null) {
            setSampleCopy(SampleCopy.Idle)
            return@launch
        }
        val took = (System.nanoTime() - started) / 1e9
        appLog.info {
            "sample ${sample.name} ${if (copied.reused) "found in Imports" else "copied into Imports"} in ${"%.2f".format(took)} s"
        }
        // The unpacked assets were only the copy's source.
        launch { Blocking.run(urgent = false) { bundled.deleteRecursively() } }
        val empty = ListInfo(emptyList(), emptyList(), working.list.source, FrameOrder.NAME)
        val listed = ask { _, request -> listAdd(request, empty, listOf(copied.folder)) }
        // Nothing else could start meanwhile (`busy`); the copy is ours.
        setSampleCopy(SampleCopy.Idle)
        listed ?: return@launch
        val fresh = WorkingInfo(newStackId(), null, listed, working.settings)
        switchStack(fresh.stack, Opening.Target.Sample(fresh.stack), fresh) {
            slideIn(Panel.Open)
            showFirstFrame()
        }
    }
}

/** Stack the working version's included frames and keep the render. */
fun AppModel.stack() {
    val engine = engine ?: return
    val words = words ?: return
    if (busy || frames.sorting.isRunning) return
    val considered = rows
    val order = working.list.order
    val settings = settings
    val check = StackCheckKey.of(considered, frames.unavailable.keys, settings.rawDecoder)
    val stacked = check.included
    // Both files of a pair, so the render's list brings the pair back.
    val listed = considered.flatMap { it.files }
    val stack = working.stack
    val base = working.base
    val request = Request.lasting()
    val news = StackNews()
    runStarted()
    setRunning(Running.Stacking(StackingState(request, StackingState.Stage.Stacking(StackingState.starting(stacked.size)))))
    notice = null
    // Kept as it is stacked, so the render and the working version agree.
    keepWorking()
    launch {
        val problem = try {
            stackProblem(request, check.listed.toUInt(), stacked, check.missing.toUInt(), check.decoder, words)
        } catch (e: EngineException.Canceled) {
            // Cancel during the check: nothing to say.
            stateLog.debug { "stack: canceled before it started" }
            setRunning(Running.Idle)
            return@launch
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            message(e)
        }
        if (problem != null) {
            setRunning(Running.Idle)
            error = ErrorMessage(string(R.string.stack_cant_start), problem)
            return@launch
        }
        val listening = launch {
            for (n in news.news) {
                val now = (running as? Running.Stacking)?.stack ?: continue
                if (now.request !== request || now.isSaving) continue
                setStack(
                    now.copy(
                        stage = n.progress?.let { StackingState.Stage.Stacking(it) } ?: now.stage,
                        liveMap = n.liveMap ?: now.liveMap,
                    ),
                )
            }
        }
        val (alignment, stacking) = preferences.alignment to preferences.stacking
        val made = try {
            request.ask { engine.stack(stacked, order, settings, alignment, stacking, AppModel.LIVE_SIDE, it, news) }
        } catch (e: EngineException.Canceled) {
            stateLog.debug { "stack: canceled" }
            null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = ErrorMessage(string(R.string.stack_didnt_finish), message(e))
            // The error is over the photo: its controls come back.
            showControls()
            null
        } finally {
            news.finish()
            listening.join()
        }
        if (made == null) {
            setRunning(Running.Idle)
            return@launch
        }
        (running as? Running.Stacking)?.stack?.let { setStack(it.copy(stage = StackingState.Stage.Saving(made))) }
        keep(made, listed, stack, base)
    }
}

/**
 * Keep `made`, shown as saving, as stack `stack`'s next render after
 * `base`, `listed` as its list, and show it; said if it couldn't be kept.
 */
internal suspend fun AppModel.keep(made: StackResult, listed: List<String>, stack: String, base: String?): Boolean {
    val engine = engine ?: return false
    // A Library write is never canceled (ADR-143).
    val render = withContext(NonCancellable) {
        try {
            engine.saveRender(listed, made, stack, RenderMade.Stacked(base))
        } catch (e: Exception) {
            error = ErrorMessage(string(R.string.stack_didnt_finish), message(e))
            null
        }
    }
    if (render == null) {
        made.destroy()
        setRunning(Running.Idle)
        return false
    }
    val left = made.notice()
    history.saved(render)
    if (render.stack == working.stack) {
        setWorking(working.copy(base = render.id))
        keepWorking()
        // Landing here, the new render replaces any load on its way.
        val picture = picture(made)
        if (picture != null) {
            setPhoto(Latest.Loaded(Photo(photoLoads.ticket(), render.id, made, picture)))
            // The run lands on View.
            setViewingStack(false)
        } else {
            made.destroy()
        }
    } else {
        made.destroy()
    }
    stateLog.debug { "stack: ended, kept" }
    setRunning(Running.Idle)
    // Frames left out, said over the photo, its controls shown.
    notice = left
    if (left != null) showControls()
    return true
}

/**
 * Keep a burst's live stack (ADR-176) as the first render of the stack
 * `openCapture` just opened on it.
 */
internal suspend fun AppModel.keepLiveStack(made: StackResult) {
    chooseMethod(Method.PYRAMID)
    runStarted()
    notice = null
    keepWorking()
    setRunning(Running.Stacking(StackingState(Request.lasting(), StackingState.Stage.Saving(made))))
    keep(made, rows.flatMap { it.files }, working.stack, working.base)
}

/** Stop the stack running, and its batch; what it made before it stops is kept. */
fun AppModel.cancelStack() {
    if (running is Running.Batch) return cancelBatch()
    (running as? Running.Stacking)?.stack?.request?.cancel()
}
