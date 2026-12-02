package com.deptheos.app.model

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.PointF
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.OrientationEventListener
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.deptheos.app.R
import com.deptheos.app.camera.BurstError
import com.deptheos.app.camera.BurstOutcome
import com.deptheos.app.camera.CameraChoices
import com.deptheos.app.camera.CameraController
import com.deptheos.app.camera.CameraPreferences
import com.deptheos.app.camera.CaptureMode
import com.deptheos.app.camera.LiveStackShown
import com.deptheos.app.camera.PhotoFormat
import com.deptheos.app.camera.PhotoResolution
import com.deptheos.app.camera.SessionState
import com.deptheos.app.camera.MAX_FRAMES
import com.deptheos.app.camera.SPACE_RESERVE
import com.deptheos.app.camera.beginBurst
import com.deptheos.app.camera.cancelBurst
import com.deptheos.app.camera.endBurst
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.ListInfo
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.listAdd
import uniffi.deptheos_ffi.listRows
import uniffi.deptheos_ffi.newStackId

private val captureLog = AppLog("capture")

// Take Burst: the camera over the app (`Presented.Camera`), its screen's
// lifecycle (`CameraPhase`), and a burst made a stack (ADR-162).

/**
 * Where the camera screen is.
 *
 * Lifecycle: starting (the choices read, access asked), denied (camera
 * access off), opening (the camera started), ready, counting (a bracket's
 * delay), capturing, saving, canceling, partial (stack what there is, or
 * discard it), kept (saved but not stacked, the app busy or the burst
 * not read: stack it again, or discard it), declined (why), failed or closed. Changed only
 * by `CameraModel.setPhase`; closed is the last.
 *
 *     starting ──access refused──▶ denied ──access given in the Settings app──▶ starting
 *     starting ──access given──▶ opening ──the session runs──▶ ready
 *     ready ──shutter (a bracket with a delay)──▶ counting ──the delay ran out──▶ capturing
 *     ready ──shutter──▶ capturing ──let go, or it ended──▶ saving
 *     counting ──shutter again, or the camera paused──▶ ready
 *     capturing ──shutter again (a bracket)──▶ canceling ──its photos in flight landed──▶ ready
 *     saving ──stacked──▶ (the camera closes)
 *     saving ──not taken, or a sweep too short to stack──▶ ready
 *     saving ──a bracket without all its steps, or any burst cut short with 2 frames or more──▶ partial ──Stack Them──▶ saving
 *     partial ──Discard──▶ ready
 *     saving ──not stacked (the app busy, or the burst not read)──▶ kept ──Stack It, once the app isn't busy──▶ saving
 *     kept ──Discard──▶ ready
 *     saving ──cut short with fewer than 2 frames──▶ declined ──OK──▶ ready
 *     ready ──no room for the bracket──▶ declined
 *     opening ──the camera couldn't start──▶ failed
 *     any ──the camera closed──▶ closed
 *
 * Declined is an alert over the camera, which stays open; only a camera
 * that can't start is `failed`.
 */
sealed interface CameraPhase {
    data object Starting : CameraPhase
    data object Denied : CameraPhase
    data object Opening : CameraPhase
    data object Ready : CameraPhase
    /** Seconds left before its first frame, counted by `job`. */
    data class Counting(val left: Int, val job: Job) : CameraPhase
    /** `frames` written so far. */
    data class Capturing(val frames: Int) : CameraPhase
    /** The last frames are written, then it is stacked. */
    data class Saving(val frames: Int) : CameraPhase
    /** Its photos in flight are landing. */
    data object Canceling : CameraPhase
    /** Short of its steps, or cut short (`why`) with two frames or more: stack or discard. `planned` for a bracket. */
    data class Partial(val folder: File, val taken: Int, val planned: Int?, val why: String?) : CameraPhase
    /** Saved in Captures but not stacked, the app busy or the burst not read (`text` says which): stack again, or discard. */
    data class Kept(val folder: File, val frames: Int, val text: String) : CameraPhase
    data class Declined(val message: ErrorMessage) : CameraPhase
    data class Failed(val message: String) : CameraPhase
    data object Closed : CameraPhase

    val written: Int?
        get() = when (this) {
            is Capturing -> frames
            is Saving -> frames
            else -> null
        }

    /** A burst is under way; the settings can't change under it. */
    val isBusy: Boolean
        get() = this is Counting || this is Capturing || this is Saving || this == Canceling || this is Partial || this is Kept

    val name: String
        get() = when (this) {
            Starting -> "starting"
            Denied -> "denied"
            Opening -> "opening"
            Ready -> "ready"
            is Counting -> "counting"
            is Capturing -> "capturing"
            is Saving -> "saving"
            Canceling -> "canceling"
            is Partial -> "partial"
            is Kept -> "kept"
            is Declined -> "declined"
            is Failed -> "failed"
            Closed -> "closed"
        }
}

/** Where exposure is metered: the whole picture, or a point tapped (in the view's pixels; `tap` tells one tap from the next). */
sealed interface Metering {
    data object Whole : Metering
    data class At(val x: Float, val y: Float, val tap: Int) : Metering
}

/** The bracket end a dragged slider shows through the lens. */
enum class BracketEnd { FIRST, LAST }

/**
 * The camera while it is presented: its controller, the screen's phase
 * and the photographer's choices. Owned by the model, so a burst outlives
 * the activity being made again; the views only draw it.
 */
@MainThread
class CameraModel internal constructor(private val model: AppModel) {
    val controller = CameraController(model.context, model.scope)

    private val phaseState = mutableStateOf<CameraPhase>(CameraPhase.Starting)
    val phase: CameraPhase get() = phaseState.value
    var choices by mutableStateOf(CameraChoices())
        private set
    /** In EV; 0 each time the camera opens. */
    private val biasState = mutableDoubleStateOf(0.0)
    val bias: Double get() = biasState.doubleValue
    var metering by mutableStateOf<Metering>(Metering.Whole)
        private set
    /** The controller's light: off each time the camera opens, and once its session stops, pauses or fails. */
    val torchOn: Boolean get() = controller.torchLevel > 0f
    var previewing by mutableStateOf<BracketEnd?>(null)
        private set
    /** Counts a bracket's exposures, each a blink of the picture. A sweep's would flash many times a second, so its count says it instead. */
    var blinks by mutableIntStateOf(0)
        private set
    /**
     * The burst being stacked as it is shot, if one is (ADR-176). Changed
     * only by `beginLive`, `finishLive` and `cancelLive`.
     */
    private val liveState = mutableStateOf<LiveStack?>(null)
    val live: LiveStack? get() = liveState.value
    /** The stack so far has the viewfinder's place and the camera's picture the inset's; as chosen when the burst began, then swapped by a tap. */
    var stackLarge by mutableStateOf(false)
        private set

    /** The device's tilt as last sensed, clockwise from its natural way up to a quarter turn; `null` until sensed (the phone flat since the camera opened). */
    private var tilt: Int? = null

    /** What a burst's photos are turned by: the tilt, else the way the display is turned. */
    val deviceDegrees: Int
        get() = tilt ?: (360 - (model.context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0) * 90) % 360

    private val orientation = object : OrientationEventListener(model.context) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN) return
            val quarter = ((degrees + 45) / 90 * 90) % 360
            // A little past halfway before it turns, so it doesn't flicker on the diagonal.
            val off = Math.floorMod(degrees - deviceDegrees + 180, 360) - 180
            if (tilt == null || (quarter != deviceDegrees && kotlin.math.abs(off) > 55)) tilt = quarter
        }
    }
    private val away = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            cancelCountdown()
            // Its burst is cut short with the camera, and stacked after.
            live?.cancel()
            controller.pause()
        }

        override fun onStart(owner: LifecycleOwner) {
            if (phase == CameraPhase.Denied && granted) {
                setPhase(CameraPhase.Starting)
                begin()
            } else {
                controller.resume()
            }
        }
    }

    init {
        controller.onShutter = { if (choices.mode == CaptureMode.BRACKET) blinks += 1 }
        controller.onFrameCount = { count ->
            when (val now = phase) {
                is CameraPhase.Capturing -> setPhase(now.copy(frames = count))
                is CameraPhase.Saving -> setPhase(now.copy(frames = count))
                else -> Unit
            }
        }
        controller.onSessionChange = { state ->
            // A new format configures the session again, the camera still on.
            if (state !is SessionState.Running && state !is SessionState.Configuring) cancelCountdown()
            if (state is SessionState.Running && phase == CameraPhase.Opening) setPhase(CameraPhase.Ready)
            if (state == SessionState.Failed && phase == CameraPhase.Opening) {
                setPhase(CameraPhase.Failed(model.string(R.string.camera_cannot_configure)))
            }
        }
    }

    val granted: Boolean
        get() = model.context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** The one place `phase` changes, logged; nothing after closed. A failed camera's light goes out. */
    private fun setPhase(to: CameraPhase) {
        val was = phase
        if (was == CameraPhase.Closed) return
        phaseState.value = to
        if (was.name != to.name) stateLog.debug { "camera screen: ${was.name} → ${to.name}" }
        if (to is CameraPhase.Failed) controller.stop()
    }

    // ------------------------------------------------------------ opening and closing

    /** The choices read, then the camera started if access is given; the screen asks for it otherwise. */
    internal fun open() {
        orientation.enable()
        ProcessLifecycleOwner.get().lifecycle.addObserver(away)
        model.launch {
            choices = model.cameraPreferences.load()
            if (phase == CameraPhase.Closed) return@launch
            refreshFree()
            if (granted) begin() else stateLog.debug { "camera screen: waiting for camera access" }
        }
    }

    /** The system's answer to the camera access asked for as the camera opened. */
    fun accessAnswered(given: Boolean) {
        if (phase != CameraPhase.Starting) return
        if (given) begin() else setPhase(CameraPhase.Denied)
    }

    private fun begin() {
        if (phase != CameraPhase.Starting) return
        setPhase(CameraPhase.Opening)
        val c = choices
        controller.start(c.lens.ifEmpty { null }, c.format, c.resolution, c.restLens, zeroShutterLag = c.mode == CaptureMode.SWEEP)
        controller.picture?.peaking = c.peaking
        if (controller.session == SessionState.Failed) setPhase(CameraPhase.Failed(model.string(R.string.camera_no_camera)))
    }

    /** The camera goes; a burst running ends canceled and its frames go with it. */
    internal fun close() {
        if (phase == CameraPhase.Closed) return
        (phase as? CameraPhase.Counting)?.job?.cancel()
        setPhase(CameraPhase.Closed)
        cancelLive()
        orientation.disable()
        ProcessLifecycleOwner.get().lifecycle.removeObserver(away)
        controller.onSessionChange = null
        controller.release()
    }

    // ------------------------------------------------------------ the shutter

    /** The camera is ready and not paused or stopped. */
    val canShoot: Boolean get() = phase == CameraPhase.Ready && controller.session is SessionState.Running

    /** By a touch or a volume key: starts a burst, or cancels the bracket counting down or under way. */
    fun press() {
        when (phase) {
            is CameraPhase.Counting -> return cancelCountdown()
            is CameraPhase.Capturing -> if (choices.mode == CaptureMode.BRACKET) {
                setPhase(CameraPhase.Canceling)
                controller.cancelBurst()
                return
            }
            else -> Unit
        }
        if (!canShoot || (choices.mode == CaptureMode.BRACKET && !controller.canBracket)) return
        shortOfSpace()?.let { return setPhase(CameraPhase.Declined(it)) }
        if (choices.mode == CaptureMode.BRACKET && choices.bracketDelay > 0) {
            val job = model.launch {
                while (true) {
                    delay(1000)
                    val now = phase as? CameraPhase.Counting ?: return@launch
                    if (now.left > 1) {
                        setPhase(now.copy(left = now.left - 1))
                    } else {
                        shoot()
                        return@launch
                    }
                }
            }
            setPhase(CameraPhase.Counting(choices.bracketDelay, job))
        } else {
            shoot()
        }
    }

    /** A sweep ends when the shutter is let go; a bracket runs its course. */
    fun release() {
        val now = phase as? CameraPhase.Capturing ?: return
        if (choices.mode != CaptureMode.SWEEP) return
        setPhase(CameraPhase.Saving(now.frames))
        controller.endBurst()
    }

    private fun cancelCountdown() {
        val now = phase as? CameraPhase.Counting ?: return
        now.job.cancel()
        setPhase(CameraPhase.Ready)
    }

    /** Into a new folder in Captures; none while the camera isn't running. */
    private fun shoot() {
        if (controller.session !is SessionState.Running) return setPhase(CameraPhase.Ready)
        setPhase(CameraPhase.Capturing(0))
        val c = choices
        model.launch {
            val folder = try {
                Blocking.run { newCaptureFolder(model.files.captures) }
            } catch (e: IOException) {
                setPhase(CameraPhase.Declined(notSaved(e.message ?: "")))
                return@launch
            }
            // Let go or closed while the folder was made.
            if (phase == CameraPhase.Closed) {
                discard(folder)
                return@launch
            }
            val letGo = phase is CameraPhase.Saving
            if (!letGo && phase !is CameraPhase.Capturing) {
                discard(folder)
                return@launch
            }
            val bracket = if (c.mode == CaptureMode.BRACKET) c.bracketPositions else null
            // Stacked as it is shot: each frame goes to the stack once written.
            val stacking = if (c.stacksLive) beginLive(bracket?.size ?: MAX_FRAMES) else null
            controller.beginBurst(folder, deviceDegrees, sweepRate, bracket, stacking?.let { { file -> it.push(file) } }) { result ->
                model.launch { finished(result, folder, c) }
            }
            if (letGo) controller.endBurst()
        }
    }

    /** The room a bracket needs against what is free; `null` when it fits or is unknown. A sweep stops by itself below the reserve. */
    private fun shortOfSpace(): ErrorMessage? {
        if (choices.mode != CaptureMode.BRACKET) return null
        val free = controller.freeBytes ?: return null
        val megabytes = when (shownFormat) {
            PhotoFormat.RAW -> 26L
            PhotoFormat.HEIC, PhotoFormat.JPEG -> if (shownResolution == PhotoResolution.TWELVE) 6L else 16L
        }
        val need = choices.bracketPositions.size * megabytes * 1_000_000 + SPACE_RESERVE
        if (free >= need) return null
        return ErrorMessage(
            model.string(R.string.camera_no_space_title),
            model.string(R.string.camera_no_space_text, model.sizeText(need), model.sizeText(free)),
        )
    }

    private suspend fun finished(result: Result<BurstOutcome>, folder: File, taken: CameraChoices) {
        refreshFree()
        if (phase == CameraPhase.Closed) return discard(folder)
        val canceled = phase == CameraPhase.Canceling
        val frames = phase.written ?: 0
        val outcome = result.getOrNull()
        val error = result.exceptionOrNull()
        when {
            outcome != null && canceled -> {
                cancelLive()
                discard(folder)
                setPhase(CameraPhase.Ready)
            }
            outcome is BurstOutcome.Partial -> setPhase(CameraPhase.Partial(folder, outcome.taken, outcome.planned, outcome.why))
            outcome == BurstOutcome.Complete && taken.mode == CaptureMode.SWEEP && Blocking.run { folder.list()?.size ?: 0 } < 2 -> {
                // A tap where a hold was meant: nothing to stack; the hint says how.
                cancelLive()
                discard(folder)
                setPhase(CameraPhase.Ready)
            }
            outcome == BurstOutcome.Complete -> {
                setPhase(CameraPhase.Saving(frames))
                openCapture(folder, frames, taken)
            }
            error is BurstError.Interrupted || error is BurstError.Busy || error is BurstError.Canceled -> {
                cancelLive()
                discard(folder)
                setPhase(CameraPhase.Ready)
            }
            else -> {
                cancelLive()
                discard(folder)
                setPhase(CameraPhase.Declined(notSaved((error as? BurstError)?.text(model.context) ?: error?.message ?: "")))
            }
        }
    }

    /** Partial's Stack Them. */
    fun stackPartial() {
        val now = phase as? CameraPhase.Partial ?: return
        setPhase(CameraPhase.Saving(now.taken))
        model.launch { openCapture(now.folder, now.taken, choices) }
    }

    /** Partial's Discard. */
    fun discardPartial() {
        val now = phase as? CameraPhase.Partial ?: return
        cancelLive()
        discard(now.folder)
        setPhase(CameraPhase.Ready)
    }

    /** Kept's Stack It is offered: the app is no longer busy. */
    val canStackKept: Boolean get() = !model.busy

    /** Kept's Stack It. */
    fun stackKept() {
        val now = phase as? CameraPhase.Kept ?: return
        if (!canStackKept) return
        setPhase(CameraPhase.Saving(now.frames))
        model.launch { openCapture(now.folder, now.frames, choices) }
    }

    /** Kept's Discard. */
    fun discardKept() {
        val now = phase as? CameraPhase.Kept ?: return
        discard(now.folder)
        setPhase(CameraPhase.Ready)
    }

    /** The Declined alert's OK. */
    fun acknowledge() {
        if (phase is CameraPhase.Declined) setPhase(CameraPhase.Ready)
    }

    /**
     * The burst of `frames` as a new stack; the camera closes on it: on
     * its render if the burst was stacked as it was shot, once its last
     * frames are in, else stacked now with the method chosen.
     */
    private suspend fun openCapture(folder: File, frames: Int, taken: CameraChoices) {
        val made = finishLive()
        if (phase == CameraPhase.Closed) {
            made?.destroy()
            return discard(folder)
        }
        val opened = model.openCapture(folder)
        if (opened != CaptureOpen.Opened) made?.destroy()
        when (opened) {
            CaptureOpen.Opened -> {
                model.closeCamera()
                if (made != null) model.keepLiveStack(made) else model.stackCapture(Method.valueOf(taken.method))
            }
            is CaptureOpen.Kept -> setPhase(CameraPhase.Kept(folder, frames, opened.text))
            is CaptureOpen.Declined -> setPhase(CameraPhase.Declined(opened.message))
            CaptureOpen.Failed -> setPhase(CameraPhase.Ready)
        }
    }

    // ------------------------------------------------------------ the live stack

    /** Start stacking the burst about to be shot, of at most `most` frames; none while the engine is down or the app busy, and the burst is stacked after. */
    private fun beginLive(most: Int): LiveStack? {
        val engine = model.engine ?: return null
        if (model.busy || live != null) return null
        val settings = model.settings.copy(algorithm = model.methodValues.of(Method.PYRAMID))
        captureLog.info { "live stack: begun for at most $most frames" }
        stackLarge = choices.liveStackShown == LiveStackShown.LARGE
        // Not shown, the stack so far isn't made.
        val side = AppModel.LIVE_SIDE.takeIf { choices.liveStackShown != LiveStackShown.HIDDEN }
        return LiveStack(model, engine, most, settings, model.preferences.alignment, model.preferences.stacking, side).also { setLive(it) }
    }

    private fun setLive(to: LiveStack?) {
        if ((live == null) != (to == null)) stateLog.debug { "live stack: ${if (to == null) "let go" else "begun"}" }
        liveState.value = to
    }

    /** Stop the live stack and let it go: its burst was discarded, or is stacked after. */
    private fun cancelLive() {
        live?.cancel()
        setLive(null)
    }

    /** The burst has ended: its live stack once its last frame is in; `null` when there was none or it wasn't made. */
    private suspend fun finishLive(): StackResult? {
        val now = live ?: return null
        val made = now.finish()
        if (live === now) setLive(null)
        val took = (System.nanoTime() - now.started) / 1e9
        return made.fold(
            { stack ->
                captureLog.info { "live stack: made of ${stack.frames().size} frames, ${"%.1f".format(took)} s after it began" }
                stack
            },
            { e ->
                captureLog.info { "live stack: not made (${model.message(e)}); the burst is stacked after" }
                null
            },
        )
    }

    /** The stack so far, where it shows while a burst is stacked as it is shot; none once the live stack has ended. */
    val livePicture: android.graphics.Bitmap?
        get() = live?.takeIf { it.state != LiveStack.State.Ended && choices.liveStackShown != LiveStackShown.HIDDEN }?.preview

    /** A tap on the small picture swaps it with the large one. */
    fun swapLive() {
        if (livePicture != null) stackLarge = !stackLarge
    }

    /** The most frames a second a sweep takes as it is set now, while it would be stacked as it is shot; `null` otherwise. */
    val liveSweepRate: Int?
        get() = if (choices.stacksLive) CameraChoices.liveRate(shownFormat, shownResolution) else null

    /** Frames a second a sweep takes as it is set now: the rate chosen, within `liveSweepRate`; `null` is as fast as the camera can. */
    val sweepRate: Int?
        get() {
            val chosen = choices.framesPerSecond.takeIf { it > 0 }
            val most = liveSweepRate ?: return chosen
            return minOf(chosen ?: most, most)
        }

    /** The Burst Rate menu's rates: those a sweep can take as it is set now. */
    val offeredRates: List<Int>
        get() {
            val most = liveSweepRate ?: return CameraChoices.RATES
            return CameraChoices.RATES.filter { it in 1..most }.ifEmpty { listOf(most) }
        }

    private fun discard(folder: File) {
        model.launch { Blocking.run(urgent = false) { folder.deleteRecursively() } }
    }

    private suspend fun refreshFree() {
        controller.freeBytes = try {
            model.files.free()
        } catch (e: IOException) {
            null
        }
    }

    private fun notSaved(text: String) = ErrorMessage(model.string(R.string.camera_not_saved_title), text)

    // ------------------------------------------------------------ choices

    /** RAW and HEIC only if this camera has them. */
    val shownFormat: PhotoFormat get() = controller.unit?.offered(choices.format) ?: choices.format

    /** The chosen size if this camera offers it. */
    val shownResolution: PhotoResolution
        get() = if (controller.unit?.resolutions(shownFormat)?.containsKey(choices.resolution) == true) {
            choices.resolution
        } else {
            PhotoResolution.TWELVE
        }

    private fun change(to: CameraChoices) {
        if (to == choices || phase.isBusy) return
        val was = choices
        choices = to
        model.cameraPreferences.save(to)
        if (to.mode != was.mode) controller.setBracketMode(to.mode == CaptureMode.BRACKET)
        if (to.restLens != was.restLens) controller.setRestLens(to.restLens)
        if (to.format != was.format || to.resolution != was.resolution) controller.setFormat(to.format, to.resolution)
        if (to.peaking != was.peaking) controller.picture?.peaking = to.peaking
        if (to.torchLevel != was.torchLevel && torchOn) controller.setTorch(to.torchLevel)
        if (to.lens != was.lens && to.lens.isNotEmpty()) {
            metering = Metering.Whole
            controller.setLens(to.lens)
        }
    }

    fun setMode(mode: CaptureMode) = change(choices.copy(mode = mode))
    fun setFramesPerSecond(rate: Int) = change(choices.copy(framesPerSecond = rate))
    fun setBracketFrames(frames: Int) = change(choices.copy(bracketFrames = frames))
    fun setBracketDelay(seconds: Int) = change(choices.copy(bracketDelay = seconds))
    fun setFormat(format: PhotoFormat) = change(choices.copy(format = format))
    fun setResolution(resolution: PhotoResolution) = change(choices.copy(resolution = resolution))
    fun setMethod(method: Method) = change(choices.copy(method = method.name))
    fun setLiveStack(on: Boolean) = change(choices.copy(liveStack = on))
    fun setLiveStackShown(shown: LiveStackShown) = change(choices.copy(liveStackShown = shown))
    fun setLens(id: String) = change(choices.copy(lens = id))
    fun setPeaking(on: Boolean) = change(choices.copy(peaking = on))

    /** The first frame's focus; the lens rests there, so it follows by itself. */
    fun setBracketNear(near: Float) = change(choices.copy(bracketNear = near.coerceIn(0f, CameraChoices.NEAR_MAX)))

    /** The step; while its slider is dragged the lens shows the last frame's focus. */
    fun setBracketStep(step: Float) {
        change(choices.copy(bracketStep = step.coerceIn(CameraChoices.STEP_MIN, CameraChoices.STEP_MAX)))
        if (previewing == BracketEnd.LAST) controller.previewLens(choices.bracketPositions.last())
    }

    /** A bracket slider dragged (`end`) or let go (`null`). */
    fun preview(end: BracketEnd?) {
        previewing = end
        controller.previewLens(if (end == BracketEnd.LAST) choices.bracketPositions.last() else null)
    }

    fun setBias(ev: Double) {
        if (phase.isBusy) return
        biasState.doubleValue = ev
        controller.setExposureBias(ev)
    }

    /** A tap on the picture meters there (`sensor`, the sensor's picture 0 to 1); `null` meters the whole picture. */
    fun meter(at: Metering, sensor: PointF?) {
        if (phase != CameraPhase.Ready) return
        metering = at
        controller.meter(sensor)
    }

    fun setTorch(on: Boolean) {
        if (phase.isBusy) return
        controller.setTorch(if (on) choices.torchLevel else 0f)
    }

    fun setTorchLevel(level: Float) {
        change(choices.copy(torchLevel = level))
        setTorch(true)
    }
}

// ------------------------------------------------------------ the model's side

/** Take Burst: the camera over the app, Stacking's sheet closed. */
/** Take Burst is offered: the device has a camera. It is grayed out while `held`. */
val AppModel.canTakeBurst: Boolean
    get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

fun AppModel.openCamera() {
    if (presented != Presented.None || engine == null || held || !canTakeBurst) return
    setPanel(Panel.Closed)
    val camera = CameraModel(this)
    present(Presented.Camera(camera))
    camera.open()
}

/** The camera goes, and with it a burst running. */
fun AppModel.closeCamera() {
    val shown = presented as? Presented.Camera ?: return
    dismiss(shown)
    shown.camera.close()
}

/** "Capture" and the time, in Captures; made now. Blocking. */
private fun newCaptureFolder(root: File): File {
    val name = SimpleDateFormat("'Capture' yyyy-MM-dd HH.mm.ss", Locale.US).format(Date())
    var n = 1
    while (true) {
        val folder = File(root, if (n == 1) name else "$name $n")
        if (!folder.exists()) {
            if (folder.mkdirs()) return folder
            throw IOException("a folder couldn't be made in Captures")
        }
        n += 1
    }
}

internal sealed interface CaptureOpen {
    data object Opened : CaptureOpen
    /** Not stacked, as the app is busy or the burst wasn't read (`text`, why); kept in Captures. */
    data class Kept(val text: String) : CaptureOpen
    /** Not stacked, and why: the camera, still open, says so itself. */
    data class Declined(val message: ErrorMessage) : CaptureOpen
    /** Already reported. */
    data object Failed : CaptureOpen
}

/** A burst too short to stack is thrown away; one that finished while the app was busy, or wasn't read, is kept (ADR-162). */
internal suspend fun AppModel.openCapture(folder: File): CaptureOpen {
    val busyNow = CaptureOpen.Kept(string(R.string.camera_kept))
    if (busy) return busyNow
    val empty = ListInfo(emptyList(), emptyList(), working.list.source, FrameOrder.NAME)
    val captured = try {
        Request().ask { listAdd(it, empty, listOf(folder.path)) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return CaptureOpen.Kept(string(R.string.camera_unreadable, message(e)))
    }
    // A stack, a batch or an open may have started while it listed.
    if (busy) return busyNow
    if (listRows(captured).size < 2) {
        Blocking.run(urgent = false) { folder.deleteRecursively() }
        return CaptureOpen.Declined(ErrorMessage(null, string(R.string.camera_too_few)))
    }
    val fresh = WorkingInfo(newStackId(), null, captured, working.settings)
    val switched = switchStack(fresh.stack, Opening.Target.NewStack(fresh.stack), fresh) {
        setScreen(Screen.Stacking)
        setPanel(Panel.Closed)
        showFirstFrame()
    }
    captureLog.info { "burst of ${listRows(captured).size} frames ${if (switched) "opened as a new stack" else "not opened"}" }
    return if (switched) CaptureOpen.Opened else CaptureOpen.Failed
}

/** Stack the burst just opened with the method the camera chose. */
internal fun AppModel.stackCapture(method: Method) {
    chooseMethod(method)
    stack()
}
