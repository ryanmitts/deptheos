package com.deptheos.app.model

import android.graphics.Bitmap
import kotlinx.coroutines.delay
import uniffi.deptheos_ffi.FailureInfo
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.failureWorking

/**
 * What is being opened, from the tap until its picture lands (ADR-163).
 * The engine switches stacks meanwhile, so the app is `busy`, and `held`
 * but for a render of the stack on screen (`Target.Result`).
 *
 * Lifecycle: none, or opening a `Target` for request `generation`.
 * Changed only by `beginOpening`, `expectLanding` and `endOpening`,
 * through `AppModel.setOpening`. Every stack switch goes through
 * `switchStack`.
 *
 *     none ──beginOpening──▶ of(target) ──endOpening──▶ none
 *                              ├──beginOpening──▶ of(another)
 *                              └──expectLanding──▶ of(target), its landing known
 *
 * A stack's open learns its base once its stack is on screen
 * (`expectLanding`); from then that render's Library thumbnail stands in
 * for its picture (`Landing`). An open that ends with a picture shown
 * loads it under its own request, so it is one request from tap to
 * picture.
 */
sealed interface Opening {
    data object None : Opening
    data class Of(val target: Target, val generation: Int) : Opening

    sealed interface Target {
        /** A stack's working version, by id; with its landing once known. */
        data class Stack(val stack: String, val landing: Landing?) : Target
        data class NewStack(val stack: String) : Target
        /** Try a Sample Stack: the sample's copy, as a stack of its own. */
        data class Sample(val stack: String) : Target
        /** A failed batch stack's frames and settings, to try again. */
        data class Failure(val id: String) : Target
        /** A render of the stack on screen, its picture alone: the list stays. */
        data class Result(val id: String) : Target
        /** Revert to a render of the stack on screen: its frames and settings, then its picture. */
        data class Revert(val id: String) : Target

        /** The switch makes the stack, so it is the switch's fallback. */
        val makesStack: Boolean
            get() = this is NewStack || this is Sample
    }

    /** A stack open's base and its stand-in until its own picture lands: its Library thumbnail, if in memory. */
    data class Landing(val render: String, val standIn: Bitmap?) {
        override fun toString() = if (standIn == null) "landing a render" else "landing a render on its thumbnail"
    }

    /** For the log: no names. */
    val logName: String
        get() = when (this) {
            None -> "none"
            is Of -> when (target) {
                is Target.Stack -> target.landing?.let { "a stack, $it" } ?: "a stack"
                is Target.NewStack -> "a new stack"
                is Target.Sample -> "a sample"
                is Target.Failure -> "a failed stack"
                is Target.Result -> "a render of this stack"
                is Target.Revert -> "a revert"
            } + " ($generation)"
        }
}

/** A new open, `busy` until `endOpening`. */
internal fun AppModel.beginOpening(target: Opening.Target): Int {
    generation += 1
    setOpening(Opening.Of(target, generation))
    return generation
}

/** Open `generation` lands on `landing`: from now its stand-in shows. */
internal fun AppModel.expectLanding(landing: Opening.Landing, generation: Int) {
    val opening = opening as? Opening.Of ?: return
    val target = opening.target as? Opening.Target.Stack ?: return
    if (opening.generation != generation || target.landing != null) return
    setOpening(Opening.Of(target.copy(landing = landing), generation))
}

/** Open `generation` is over, landed or not. */
internal fun AppModel.endOpening(generation: Int) {
    if ((opening as? Opening.Of)?.generation == generation) setOpening(Opening.None)
}

/**
 * Open `stack` from the Library at its working version, its base shown;
 * the stack left keeps its own. The switch happens before Stacking comes
 * in, so it never shows the stack it replaces, and the open is one
 * request until the base's picture lands. Stacking comes in at once on
 * the base's thumbnail (`Opening.Landing`); a never-stacked stack's sheet
 * opens after (`slideIn`). The stack running can be gone back to.
 */
fun AppModel.openStack(stack: String) {
    if (stack == working.stack && running !is Running.Idle) return slideIn(Panel.Open)
    if (busy) return
    launch { openStackNow(stack) }
}

private suspend fun AppModel.openStackNow(stack: String) {
    if (stack == working.stack) {
        val base = baseRender
        when {
            base == null -> {
                slideIn(landingPanel)
                if (photo.shown == null && photo !is Latest.Loading) showFirstFrame()
            }
            shownRender == base -> slideIn(landingPanel)
            photo.shown != null -> {
                // Another picture stays on screen until the base lands.
                slideIn(landingPanel)
                showRender(base)
            }
            else -> {
                // Nothing shown yet (the first open after launch).
                val request = beginOpening(Opening.Target.Stack(stack, landing(base)))
                try {
                    land(base, request)
                } finally {
                    endOpening(request)
                }
            }
        }
        return
    }
    switchStack(stack, Opening.Target.Stack(stack, null), fallback = null) { request ->
        val base = baseRender
        if (base != null) {
            expectLanding(landing(base), request)
            land(base, request)
        } else {
            // Never stacked: its frames are what to look at.
            slideIn(landingPanel)
            showFirstFrame()
        }
    }
}

/** The working version's base, if the history still has it. */
internal val AppModel.baseRender: String?
    get() = working.base?.takeIf { base -> history.renders.any { it.id == base } }

private fun AppModel.landing(id: String) = Opening.Landing(id, history.thumbnails[id])

/** Stacking comes in for open `request` on `base`; a base that fails to load leaves its first frame. */
private suspend fun AppModel.land(base: String, request: Int) {
    slideIn(landingPanel)
    showPhoto(base)
    if (generation == request && photo.shown == null) showFirstFrame()
}

/**
 * The workspace comes in over the Library on its landing tab, and `panel`
 * opens once it is in: only if the stack is still on screen and nothing
 * else was opened nor the controls hidden meanwhile.
 */
internal fun AppModel.slideIn(panel: Panel) {
    setPanel(Panel.Open)
    setViewingTab(landingTab)
    val stack = working.stack
    setScreen(Screen.Stacking)
    if (panel == Panel.Open) return
    launch {
        delay(SLIDE_MS)
        if (screen == Screen.Stacking && working.stack == stack && this@slideIn.panel == Panel.Open) setPanel(panel)
    }
}

/** How long Stacking takes to come in (`AppRoot`'s fade). */
internal const val SLIDE_MS = 300L

/**
 * Put `stack` on screen as opening `target`: the engine keeps the working
 * version of the stack left and gives back `stack`'s (kept, else its
 * newest render's, else `fallback`), with nothing shown. Then, while the
 * request is current, `landed` is given it to land under. `false` when
 * nothing went on screen: the switch failed (shown) or `stack` has
 * nothing to open. A stack the switch makes (`target.makesStack`) goes on
 * screen even when the one it leaves could not be kept.
 */
internal suspend fun AppModel.switchStack(
    stack: String,
    target: Opening.Target,
    fallback: WorkingInfo?,
    landed: suspend (Int) -> Unit = {},
): Boolean {
    val request = beginOpening(target)
    try {
        val outgoing = working
        // A Library write, never canceled (ADR-143).
        val switched = write { engine -> engine.switchStack(outgoing, stack, fallback) }
        val incoming = switched ?: fallback?.takeIf { target.makesStack } ?: return false
        // The engine has switched, and nothing else could while opening.
        setPhoto(Latest.None)
        setWorking(incoming)
        showControls()
        launch { history.refreshUnstacked() }
        if (generation == request) landed(request)
        return true
    } finally {
        endOpening(request)
    }
}

/**
 * Show render `id` of the stack on screen once its picture lands; the
 * list stays, as does the picture shown meanwhile.
 */
suspend fun AppModel.showRender(id: String) {
    if (held || shownRender == id) return
    val request = beginOpening(Opening.Target.Result(id))
    try {
        showPhoto(id)
    } finally {
        endOpening(request)
    }
}

/**
 * New Stack: an empty stack goes on screen, with the settings as they
 * are; the one left keeps its working version.
 */
fun AppModel.newStack() {
    if (busy || engine == null) return
    launch {
        val stacked = history.renders.any { it.stack == working.stack }
        if (working.list.files.isNotEmpty() || stacked) {
            val fresh = newWorking()
            switchStack(fresh.stack, Opening.Target.NewStack(fresh.stack), fresh)
        }
        slideIn(landingPanel)
    }
}

/** Load a failed batch stack's frames and settings, with no result, to fix and stack again. */
fun AppModel.retry(failure: FailureInfo) {
    if (busy) return
    launch {
        switchStack(failure.stack, Opening.Target.Failure(failure.id), failureWorking(failure)) {
            slideIn(Panel.Sources(SourcesTab.FRAMES, Panel.Height.LOW))
            showFirstFrame()
        }
    }
}

/** Back to the Library; a stack running goes on. */
fun AppModel.showLibrary() {
    setScreen(Screen.Library)
    launch { history.refreshUnstacked() }
}
