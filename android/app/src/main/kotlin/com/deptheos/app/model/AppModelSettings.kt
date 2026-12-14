package com.deptheos.app.model

import androidx.annotation.MainThread
import com.deptheos.app.engine.ask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.ListRow
import uniffi.deptheos_ffi.RawBackend
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.RevertInfo
import uniffi.deptheos_ffi.SetupSectionInfo
import uniffi.deptheos_ffi.ShowingInfo
import uniffi.deptheos_ffi.ShowingKind
import uniffi.deptheos_ffi.ShowingsInfo
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.StackSettings
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.stackProblem

// Stack Settings: the working version's settings, changed here and kept
// with it; how it stands against the render shown, Revert, and why Stack
// is off, each in the engine's words (ADR-142).

/** The key of `StackingMemos.showings`: the working version, the render shown and the history's revision. */
data class ShowingsKey(val working: WorkingInfo, val shown: String?, val history: Int)

/** The key of `StackingMemos.stackCheck`: what Stack would stack, and how many of those can't be found. */
data class StackCheckKey(val listed: Int, val included: List<String>, val missing: Int, val decoder: RawBackend) {
    companion object {
        /** `rows`' included frames, those in `unavailable` counted as missing. */
        fun of(rows: List<ListRow>, unavailable: Set<String>, decoder: RawBackend): StackCheckKey {
            val included = rows.filter { it.included }.map { it.file }
            return StackCheckKey(rows.size, included, included.count { it in unavailable }, decoder)
        }
    }
}

/** The engine's check of the list for Stack: why it can't start, or why the check failed; `null` if it can. */
data class StackCheck(val problem: String?)

/** The key of `StackingMemos.renderSetup`: render `id` against the working version. */
data class RenderSetupKey(val id: String, val working: WorkingInfo, val history: Int)

/** The engine's answers Stack Settings and the renders read as they draw, each asked once per key. */
@MainThread
class StackingMemos(scope: CoroutineScope) {
    val showings = EngineMemo<ShowingsKey, ShowingsInfo>("showings", scope)
    val stackCheck = EngineMemo<StackCheckKey, StackCheck>("stack check", scope)
    /** Another list's warning never stands in. */
    val orderCheck = EngineMemo<OrderKey, OrderCheck>("frame order", scope) { _, _ -> false }
    /** Another render's rows never stand in. */
    val renderSetup = EngineMemo<RenderSetupKey, List<SetupSectionInfo>>("render setup", scope) { a, b -> a.id == b.id }

    /** The result shown's frames left out, by file, read once a result. */
    internal var leftOut: Pair<StackResult, Map<String, String>>? = null
}

/** An answer not had: logged unless canceled. */
internal fun unanswered(what: String, error: Exception) {
    if (error is EngineException.Canceled) return
    appLog.error { "$what: ${error.message}" }
}

// ------------------------------------------------------------ changing them

/** Change the working version's settings, kept for the next launch; never while held. */
fun AppModel.changeSettings(change: (StackSettings) -> StackSettings) {
    if (held) return
    val now = settings
    val to = change(now)
    if (to == now) return
    setWorking(working.copy(settings = to))
    keepWorking()
}

/** The method, with the values it had when last chosen. */
fun AppModel.chooseMethod(method: Method) {
    if (Method.of(settings.algorithm) == method) return
    changeSettings { it.copy(algorithm = methodValues.of(method)) }
}

/** Reset Settings: every method's values, alignment and crop to the defaults, Pyramid chosen. */
fun AppModel.resetSettings() {
    if (held) return
    methodValues.reset()
    changeSettings { AppModel.defaultSettings() }
}

// ------------------------------------------------------------ how it stands

/**
 * How the working version stands against the render shown and each
 * render of its stack, in the engine's words: derived, never state; the
 * last answer stands in while a new one is asked. `null` before any.
 */
val AppModel.showings: ShowingsInfo?
    get() {
        val engine = engine ?: return null
        val key = ShowingsKey(working, shownRender, history.revision)
        return memos.showings.answer(key) { asked ->
            val renders = history.renders.filter { it.stack == asked.working.stack }.map { it.id }
            try {
                Request().ask { engine.showings(it, asked.working, asked.shown, renders) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                unanswered("showings", e)
                null
            }
        }
    }

/** Against the render shown. */
val AppModel.showing: ShowingInfo? get() = showings?.shown

/** Against render `id`: what Revert to it would do; with the base, whether the working version is edited. */
fun AppModel.showing(of: String?): ShowingInfo? = of?.let { showings?.renders?.get(it) }

/** The edited base: its count ("2 changes"), else `null`. */
val AppModel.editedBaseLine: String?
    get() {
        val base = showing(working.base) ?: return null
        return if (base.edited) base.baseTileLine ?: "" else null
    }

/** The change line is about the base, so it carries the edited dot. */
val ShowingInfo.aboutBase: Boolean get() = kind == ShowingKind.BASE

// ------------------------------------------------------------ Stack

/** The engine's check of the list for Stack: `null` until it answers. */
val AppModel.stackCheck: StackCheck?
    get() {
        val words = words ?: return null
        val key = StackCheckKey.of(rows, frames.unavailable.keys, settings.rawDecoder)
        return memos.stackCheck.answer(key) { asked ->
            checkStack({ message(it) }) {
                Request().ask {
                    stackProblem(it, asked.listed.toUInt(), asked.included, asked.missing.toUInt(), asked.decoder, words)
                }
            }
        }
    }

/**
 * The check's answer: the engine's problem, or why it couldn't check,
 * kept until the key changes; `null` if canceled, asked again at the next
 * read.
 */
internal suspend fun checkStack(message: (Exception) -> String, ask: suspend () -> String?): StackCheck? =
    try {
        StackCheck(ask())
    } catch (e: CancellationException) {
        throw e
    } catch (e: EngineException.Canceled) {
        null
    } catch (e: Exception) {
        unanswered("stack check", e)
        StackCheck(message(e))
    }

/** Not before the engine's first check of the list has answered, nor while it finds a problem or couldn't check, nor while the list is sorted. */
val AppModel.canStack: Boolean
    get() = !busy && !frames.sorting.isRunning && engine != null && stackCheck?.let { it.problem == null } == true

/** Why Stack is off, in the engine's words, or why the engine couldn't check. */
val AppModel.stackHint: String? get() = stackCheck?.problem

// ------------------------------------------------------------ Revert

/**
 * Revert to render `id`: its frames and settings become the working
 * version, based on it, and it is shown. Asked first where the engine's
 * `RevertInfo.alert` says (`askRevert`). Only while the engine still
 * offers it (a question can outlast its answer) and the request is
 * current.
 */
fun AppModel.revert(id: String) {
    if (busy || mode !is RenderMode.Viewing || !canRevert(id)) return
    val request = beginOpening(Opening.Target.Revert(id))
    launch {
        try {
            val reverted = ask { engine, r -> engine.workingOfRender(r, id) } ?: return@launch
            if (generation != request || !canRevert(id)) return@launch
            stateLog.debug { "revert: to a render of this stack" }
            frames.setSorting(Sorting.Idle)
            setWorking(reverted)
            keepWorking()
            if (shownRender != id) showPhoto(id)
        } finally {
            endOpening(request)
        }
    }
}

/** Revert, at once where nothing would be lost; else the engine's question first. */
fun AppModel.askRevert(revert: RevertInfo) {
    if (revert.alert == null) revert(revert.render) else present(Presented.ConfirmRevert(revert))
}

private fun AppModel.canRevert(id: String): Boolean = showing(id)?.revert?.render == id

// ------------------------------------------------------------ left out

/** The result shown's frames left out and why, by file. */
val AppModel.leftOut: Map<String, String>
    get() {
        val result = photo.shown?.result ?: return emptyMap()
        memos.leftOut?.let { (of, kept) -> if (of === result) return kept }
        val read = result.leftOut().associate { it.path to it.reason }
        memos.leftOut = result to read
        return read
    }

/** Why `row` was left out of the result shown, if it was. */
fun AppModel.leftOutReason(row: ListRow): String? {
    val leftOut = leftOut
    if (leftOut.isEmpty()) return null
    return leftOut[row.file] ?: row.files.firstNotNullOfOrNull { leftOut[it] }
}

val AppModel.leftOutRows: List<ListRow> get() = rows.filter { leftOutReason(it) != null }

/** Show: the frames, and the first the result shown left out. */
fun AppModel.showLeftOut() {
    if (held) return
    val first = leftOutRows.firstOrNull() ?: return
    openSources(SourcesTab.FRAMES)
    viewer.select(first.file)
}

// ------------------------------------------------------------ Render Info

/**
 * Render `id`'s record against the working version, the engine's rows;
 * none, logged, when unreadable; `null` until it answers.
 */
fun AppModel.renderSetup(id: String): List<SetupSectionInfo>? {
    val engine = engine ?: return null
    val key = RenderSetupKey(id, working, history.revision)
    return memos.renderSetup.answer(key) { asked ->
        try {
            Request().ask { engine.renderSetup(it, asked.id, asked.working) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EngineException.Canceled) {
            null
        } catch (e: Exception) {
            appLog.error { "render info: ${e.message}" }
            emptyList()
        }
    }
}
