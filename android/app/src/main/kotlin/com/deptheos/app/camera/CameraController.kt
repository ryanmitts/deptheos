package com.deptheos.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.PointF
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.R
import com.deptheos.app.engine.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlin.math.roundToInt

internal val cameraLog = AppLog("camera")

/**
 * Where the camera session is.
 *
 * Lifecycle: stopped, opening, configuring (the camera open, its capture
 * session being made for `reader`), running, interrupted (why, as said on
 * screen) or failed. Changed only by `CameraController.become`. `start`
 * opens it, the camera opened configures it and the session's
 * configuration runs it; a new format configures it again; `stop` stops
 * it; another app taking the camera or the app sent away interrupts it,
 * and the camera free again or the app back reopens it; an error the
 * camera doesn't recover from, or `MAX_RESTARTS` within
 * `RESTART_WINDOW_MS`, fails it; after those restarts it opens again once
 * `RESTART_WINDOW_MS` has passed.
 */
sealed interface SessionState {
    data object Stopped : SessionState
    data object Opening : SessionState
    data class Configuring(override val device: CameraDevice, override val reader: ImageReader) : SessionState
    /** Shoots into `reader` through `capture`. */
    data class Running(
        override val device: CameraDevice,
        val capture: CameraCaptureSession,
        override val reader: ImageReader,
    ) : SessionState
    data class Interrupted(@StringRes val message: Int) : SessionState
    data object Failed : SessionState

    /** The camera open, while configuring or running. */
    val device: CameraDevice? get() = null
    /** The photos' reader, while configuring or running. */
    val reader: ImageReader? get() = null

    /** Why the camera can't shoot; `null` while it can or is starting or stopped on purpose. */
    @get:StringRes val hint: Int?
        get() = when (this) {
            Stopped, Opening, is Configuring, is Running -> null
            is Interrupted -> message
            Failed -> R.string.camera_stopped_hint
        }

    val label: String
        get() = when (this) {
            Stopped -> "stopped"
            Opening -> "opening"
            is Configuring -> "configuring"
            is Running -> "running"
            is Interrupted -> "interrupted"
            Failed -> "failed"
        }
}

/**
 * One back camera over Camera2 (the macro lens where the phone has one,
 * else the main; `setLens` picks another), bound alone so the system never
 * switches lenses mid-burst, focus set by hand where the lens rests
 * (`setRestLens`), taking bursts into a new folder (`CameraBurst.kt`).
 * Exposure and white balance lock for a burst (ADR-162).
 *
 * Camera2 with its own requests rather than CameraX: a bracket sets
 * `LENS_FOCUS_DISTANCE` per step and waits for the lens to report it
 * settled, holds AE and AWB across stills, and binds a physical camera
 * behind a logical one, which CameraX's use cases hide.
 *
 * Everything here runs on the main thread, the camera's callbacks too;
 * frames are written through `Blocking` and the picture is drawn on
 * `FocusPeaking`'s thread. The model owns the controller, so a burst
 * outlives the screen's views.
 */
@MainThread
class CameraController(internal val context: Context, internal val scope: CoroutineScope) {
    internal val manager: CameraManager = context.getSystemService(CameraManager::class.java)
    internal val main = Handler(Looper.getMainLooper())

    var session by mutableStateOf<SessionState>(SessionState.Stopped)
        private set
    /** In order of magnification; empty until started. */
    var lenses by mutableStateOf<List<CameraUnit>>(emptyList())
        private set
    /** The camera in use; `null` until started. */
    var unit by mutableStateOf<CameraUnit?>(null)
        private set
    /** As auto exposure has it, at most four times a second and only for a change worth showing. */
    var exposure by mutableStateOf<Exposure?>(null)
        private set
    /** The picture, and its peaking; made with the first camera. */
    var picture by mutableStateOf<FocusPeaking?>(null)
        private set
    /** The feed's size, as the picture's shape before it is turned. */
    var feed by mutableStateOf(Size(4, 3))
        private set

    /** With the frames written so far. */
    var onFrameCount: ((Int) -> Unit)? = null
    /** As each exposure starts: the shutter blink. */
    var onShutter: (() -> Unit)? = null
    /** With each session state change; the camera shoots only while running. */
    var onSessionChange: ((SessionState) -> Unit)? = null

    private var previewSurface: Surface? = null

    /** The format and size the reader is for. */
    internal var stillFormat = PhotoFormat.JPEG
    internal var stillSize = Size(0, 0)

    // What the repeating request holds.
    internal var restLens = 0f
    /** A bracket end shown while its slider is dragged; `null` rests the lens. */
    private var previewLens: Float? = null
    /** A bracket step's lens, while it runs. */
    internal var burstLens: Float? = null
    /** Counts each lens target, so a report of an older one isn't taken for settled. */
    internal var lensSerial = 0
    internal var locked = false
    private var bias = 0.0
    private var meterRegion: MeteringRectangle? = null
    /** 0 (off) to 1; off once the session stops, pauses or fails, as the light goes out with it. */
    var torchLevel by mutableFloatStateOf(0f)
        private set
    private var hot = false
    internal var zeroShutterLagWanted = true

    // Asked for before the camera started, or between bursts.
    private var wantedFormat = PhotoFormat.RAW
    private var wantedResolution = PhotoResolution.TWELVE
    private var preferredLens: String? = null

    /** The last repeating result: the lens's and auto exposure's state. */
    internal var lastResult: CaptureResult? = null
    private var exposureSentAt = 0L
    private var restarts = mutableListOf<Long>()
    private var availability: CameraManager.AvailabilityCallback? = null
    private var thermal: PowerManager.OnThermalStatusChangedListener? = null

    /** Changed only through `setBurst` (`CameraBurst.kt`). */
    internal var burstState: BurstState = BurstState.Idle
    internal var burstsBegun = 0
    internal var requestsMade = 0L

    /** Readers of a closed session whose images are still being written; closed by `closeRetired`. */
    internal val retired = mutableListOf<ImageReader>()

    /** Images that came before their capture's start, by sensor time; few and brief. */
    internal val orphans = mutableMapOf<Long, android.media.Image>()

    /** Bytes free where the frames go, as last read. */
    internal var freeBytes: Long? = null

    val canBracket: Boolean get() = unit?.canBracket == true
    val burstIdle: Boolean get() = burstState is BurstState.Idle

    // ------------------------------------------------------------ the session

    /**
     * Open the camera chosen (`preferred`, else the automatic choice) with
     * photos in `format` at `resolution`; the session runs once
     * configured. Fails to `Failed` with no back camera.
     */
    @SuppressLint("MissingPermission")
    fun start(preferred: String?, format: PhotoFormat, resolution: PhotoResolution, rest: Float, zeroShutterLag: Boolean) {
        if (session != SessionState.Stopped && session != SessionState.Failed) return
        preferredLens = preferred
        wantedFormat = format
        wantedResolution = resolution
        restLens = rest
        zeroShutterLagWanted = zeroShutterLag
        restarts.clear()
        if (lenses.isEmpty()) {
            lenses = CameraLenses.discover(manager)
            cameraLog.info { "back cameras: ${lenses.joinToString { "${it.lens.label} ${it.lens.id}${if (it.macro) " macro" else ""}" }}" }
            lenses.forEach { u -> cameraLog.info { u.summary() } }
        }
        val chosen = CameraLenses.choose(lenses, preferred)
        if (chosen == null) {
            cameraLog.error { "no back camera" }
            become(SessionState.Failed)
            return
        }
        watch()
        open(chosen)
    }

    /** A running burst ends first, canceled, so its completion still runs. */
    fun stop() {
        main.removeCallbacks(reopen)
        end(Ending.Canceled)
        unwatch()
        closeDevice()
        become(SessionState.Stopped)
    }

    /** Stopped, and the picture's thread goes. */
    fun release() {
        stop()
        picture?.release()
        picture = null
    }

    /** The app is away: the camera goes, a running burst is cut short. */
    fun pause() {
        if (session == SessionState.Stopped) return
        end(Ending.CutShort(BurstError.Interrupted()))
        closeDevice()
        become(SessionState.Interrupted(R.string.camera_paused))
    }

    /** The app is back: the camera opens again if it was paused or taken. */
    fun resume() {
        if (session !is SessionState.Interrupted) return
        unit?.let { open(it) }
    }

    @SuppressLint("MissingPermission")
    private fun open(chosen: CameraUnit) {
        become(SessionState.Opening)
        unit = chosen
        val format = chosen.offered(wantedFormat)
        val sizes = chosen.resolutions(format)
        val size = sizes[wantedResolution] ?: sizes[PhotoResolution.TWELVE] ?: Size(0, 0)
        val previewSize = chosen.previewSize(if (size.width > 0) size else Size(4, 3))
        feed = previewSize
        stillFormat = format
        stillSize = size
        val now = picture
        val begin = { surface: Surface? ->
            if (surface == null) {
                become(SessionState.Failed)
            } else {
                previewSurface = surface
                try {
                    manager.openCamera(chosen.open, deviceCallback, main)
                } catch (e: Exception) {
                    cameraLog.error { "camera not opened: ${e.message}" }
                    become(SessionState.Failed)
                }
            }
        }
        if (now == null) {
            val made = FocusPeaking(previewSize)
            picture = made
            made.prepare(begin)
        } else {
            now.resize(previewSize) { begin(now.surface) }
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (session != SessionState.Opening) {
                camera.close()
                return
            }
            configure(camera)
        }

        override fun onDisconnected(camera: CameraDevice) {
            cameraLog.info { "camera disconnected: another app or the system took it" }
            val current = session.device
            if (camera === current || current == null) taken(R.string.camera_in_use)
            camera.close()
        }

        override fun onError(camera: CameraDevice, error: Int) {
            cameraLog.error { "camera error $error" }
            camera.close()
            val current = session.device
            if (camera !== current && current != null) return
            when (error) {
                ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> taken(R.string.camera_in_use)
                ERROR_CAMERA_DISABLED -> taken(R.string.camera_disabled)
                else -> failed()
            }
        }
    }

    /** Another app or the system has the camera: interrupted until it is free. */
    private fun taken(@StringRes why: Int) {
        end(Ending.CutShort(BurstError.Interrupted()))
        closeDevice()
        if (session == SessionState.Stopped) return
        become(SessionState.Interrupted(why))
    }

    /** A camera or service error: opened again a few times close together, then failed. */
    private fun failed() {
        end(Ending.CutShort(BurstError.Interrupted()))
        closeDevice()
        if (session == SessionState.Stopped) return
        val now = System.currentTimeMillis()
        restarts.removeAll { now - it > RESTART_WINDOW_MS }
        val chosen = unit
        if (restarts.size < MAX_RESTARTS && chosen != null) {
            restarts += now
            cameraLog.info { "opening the camera again (${restarts.size} of $MAX_RESTARTS within ${RESTART_WINDOW_MS / 1000} s)" }
            open(chosen)
        } else {
            cameraLog.error { "camera not opened again: $MAX_RESTARTS errors within ${RESTART_WINDOW_MS / 1000} s; trying again in ${RESTART_WINDOW_MS / 1000} s" }
            become(SessionState.Failed)
            main.removeCallbacks(reopen)
            main.postDelayed(reopen, RESTART_WINDOW_MS)
        }
    }

    /** A session failed after its restarts opens again once their window has passed, if still failed. */
    private val reopen = Runnable {
        if (session != SessionState.Failed) return@Runnable
        val chosen = unit ?: return@Runnable
        cameraLog.info { "opening the failed camera again" }
        open(chosen)
    }

    /**
     * A capture session for the preview and a new still reader, every
     * stream bound to the physical camera if any; it shoots once configured.
     */
    private fun configure(camera: CameraDevice) {
        val chosen = unit ?: return
        val preview = previewSurface ?: return
        session.reader?.let { retire(it) }
        val format = chosen.imageFormat(stillFormat)
        if (stillSize.width == 0) {
            cameraLog.error { "no size for ${stillFormat.stored}" }
            camera.close()
            become(SessionState.Failed)
            return
        }
        val made = ImageReader.newInstance(stillSize.width, stillSize.height, format, if (format == ImageFormat.RAW_SENSOR) 5 else 6)
        made.setOnImageAvailableListener({ r -> imageArrived(r) }, main)
        become(SessionState.Configuring(camera, made))
        val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(made.surface)).onEach { output ->
            chosen.physical?.let { output.setPhysicalCameraId(it) }
        }
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, context.mainExecutor, sessionCallback(made))
        try {
            camera.createCaptureSession(config)
        } catch (e: Exception) {
            cameraLog.error { "capture session not made: ${e.message}" }
            failed()
        }
        cameraLog.info { "photos ${stillFormat.stored} ${stillSize.width}×${stillSize.height}, picture ${feed.width}×${feed.height}" }
    }

    /** Runs the session made for `reader` while it is still the one configuring. */
    private fun sessionCallback(reader: ImageReader) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(made: CameraCaptureSession) {
            val now = session as? SessionState.Configuring
            if (now == null || now.reader !== reader || made.device !== now.device) {
                made.close()
                return
            }
            become(SessionState.Running(now.device, made, reader))
            applyRepeating()
        }

        override fun onConfigureFailed(made: CameraCaptureSession) {
            cameraLog.error { "capture session not configured" }
            if ((session as? SessionState.Configuring)?.reader === reader) failed()
        }
    }

    /** The camera, its capture session and its reader go; the caller says what the session becomes. */
    private fun closeDevice() {
        val now = session
        try {
            (now as? SessionState.Running)?.capture?.close()
        } catch (e: Exception) {
            cameraLog.debug { "session close: ${e.message}" }
        }
        orphans.values.forEach { it.close() }
        orphans.clear()
        now.reader?.let { retire(it) }
        lastResult = null
        now.device?.close()
    }

    /** The one place `session` changes. */
    internal fun become(state: SessionState) {
        if (state == session) return
        cameraLog.debug { "session: ${session.label} → ${state.label}" }
        session = state
        if (state !is SessionState.Running) exposure = null
        // A new format configures the session again with the light still on.
        if (state !is SessionState.Running && state !is SessionState.Configuring) torchLevel = 0f
        onSessionChange?.invoke(state)
    }

    /** The camera coming free again, and the device's heat. */
    private fun watch() {
        if (availability == null) {
            val callback = object : CameraManager.AvailabilityCallback() {
                override fun onCameraAvailable(id: String) {
                    val now = session
                    if (now is SessionState.Interrupted && now.message != R.string.camera_paused && id == unit?.open) {
                        cameraLog.info { "camera free again" }
                        unit?.let { open(it) }
                    }
                }
            }
            manager.registerAvailabilityCallback(context.mainExecutor, callback)
            availability = callback
        }
        if (thermal == null) {
            val power = context.getSystemService(PowerManager::class.java)
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                val isHot = status >= PowerManager.THERMAL_STATUS_SEVERE
                if (isHot == hot) return@OnThermalStatusChangedListener
                hot = isHot
                cameraLog.info { "thermal status $status: picture ${if (isHot) "held to $HOT_FPS fps" else "back to its full rate"}" }
                applyRepeating()
            }
            power.addThermalStatusListener(context.mainExecutor, listener)
            thermal = listener
        }
    }

    private fun unwatch() {
        availability?.let { manager.unregisterAvailabilityCallback(it) }
        availability = null
        thermal?.let { context.getSystemService(PowerManager::class.java).removeThermalStatusListener(it) }
        thermal = null
        hot = false
    }

    // ------------------------------------------------------------ requests

    /** The lens position the picture shows: a bracket step's, a slider's preview, or rest. */
    private val lensNow: Float get() = burstLens ?: previewLens ?: restLens

    /** Settings every request shares: focus by hand, exposure and white balance as locked, the bias, metering and torch. */
    internal fun common(builder: CaptureRequest.Builder, chosen: CameraUnit) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (chosen.canBracket) {
            val diopters = chosen.diopters(lensNow)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
            chosen.physical?.let {
                builder.setPhysicalCameraKey(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF, it)
                builder.setPhysicalCameraKey(CaptureRequest.LENS_FOCUS_DISTANCE, diopters, it)
            }
        }
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AE_LOCK, locked)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, locked)
        val step = chosen.compensationStep.toDouble()
        if (step > 0) {
            val steps = (bias / step).roundToInt().coerceIn(chosen.compensationRange.lower, chosen.compensationRange.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
        }
        val regions = chosen.characteristics[android.hardware.camera2.CameraCharacteristics.CONTROL_MAX_REGIONS_AE] ?: 0
        meterRegion?.takeIf { regions > 0 }?.let { builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it)) }
        if (torchLevel > 0 && chosen.hasTorch) {
            builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
            if (Build.VERSION.SDK_INT >= 35 && chosen.torchLevels > 1) {
                builder.set(CaptureRequest.FLASH_STRENGTH_LEVEL, (torchLevel * chosen.torchLevels).roundToInt().coerceIn(1, chosen.torchLevels))
            }
        } else {
            builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
        }
    }

    /** The picture's repeating request, again with whatever changed. */
    internal fun applyRepeating() {
        val running = session as? SessionState.Running ?: return
        val camera = running.device
        val made = running.capture
        val chosen = unit ?: return
        val preview = previewSurface ?: return
        try {
            val builder = request(camera, chosen, CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            common(builder, chosen)
            if (hot) {
                val ranges = chosen.characteristics[android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                ranges?.filter { it.upper <= HOT_FPS }?.maxByOrNull { it.upper }?.let {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.lower, it.upper))
                }
            }
            builder.setTag(RepeatingTag(lensSerial))
            made.setRepeatingRequest(builder.build(), repeating, main)
        } catch (e: CameraAccessException) {
            cameraLog.error { "picture's request not set: ${e.message}" }
        } catch (e: IllegalStateException) {
            cameraLog.debug { "picture's request not set: the session closed" }
        }
    }

    /** A builder for the physical camera too, where one is bound. */
    internal fun request(camera: CameraDevice, chosen: CameraUnit, template: Int): CaptureRequest.Builder =
        chosen.physical?.let { camera.createCaptureRequest(template, setOf(it)) } ?: camera.createCaptureRequest(template)

    /** Marks the repeating requests made for a lens target. */
    internal data class RepeatingTag(val lens: Int)

    private val repeating = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastResult = result
            reportExposure(result)
            lensReported(request, result)
        }
    }

    /** At most every `EXPOSURE_REPORT_MS`, and only past a 3% change. */
    private fun reportExposure(result: CaptureResult) {
        val now = System.currentTimeMillis()
        if (now - exposureSentAt < EXPOSURE_REPORT_MS) return
        val duration = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: return
        val iso = result[CaptureResult.SENSOR_SENSITIVITY] ?: return
        if (duration <= 0) return
        val reading = Exposure(duration / 1e9, iso)
        if (exposure?.let { reading.differs(it) } == false) return
        exposure = reading
        exposureSentAt = now
    }

    // ------------------------------------------------------------ between bursts

    /** 0 (closest) to 1: where the lens rests between bursts; a sweep is taken there. Moved now unless a burst runs. */
    fun setRestLens(position: Float) {
        restLens = position.coerceIn(0f, 1f)
        if (!burstIdle) return
        lensSerial += 1
        applyRepeating()
    }

    /** Show a bracket end through the lens between bursts; `null` puts it back at rest. */
    fun previewLens(position: Float?) {
        if (!burstIdle) return
        previewLens = position?.coerceIn(0f, 1f)
        lensSerial += 1
        applyRepeating()
    }

    /** In EV, held through a burst; ignored during one. */
    fun setExposureBias(ev: Double) {
        if (!burstIdle) return
        bias = ev
        applyRepeating()
    }

    /**
     * Meter at `point` (the sensor's picture, 0 to 1 across and down);
     * `null` meters the whole picture. Ignored during a burst.
     */
    fun meter(point: PointF?) {
        if (!burstIdle) return
        val chosen = unit ?: return
        meterRegion = point?.let {
            val a = chosen.activeArray
            val w = a.width() / 8
            val h = a.height() / 8
            val left = (a.left + it.x * a.width() - w / 2f).roundToInt().coerceIn(a.left, a.right - w)
            val top = (a.top + it.y * a.height() - h / 2f).roundToInt().coerceIn(a.top, a.bottom - h)
            MeteringRectangle(left, top, w, h, MeteringRectangle.METERING_WEIGHT_MAX)
        }
        applyRepeating()
    }

    /** 0 (off) to 1 (the most it gives). Ignored during a burst, whose exposure is locked for its light. */
    fun setTorch(level: Float) {
        if (!burstIdle) return
        torchLevel = level
        applyRepeating()
    }

    /** Applied between bursts: the session is made again for the new reader, and shoots once configured. */
    fun setFormat(format: PhotoFormat, resolution: PhotoResolution) {
        wantedFormat = format
        wantedResolution = resolution
        val chosen = unit ?: return
        if (!burstIdle) return
        val offered = chosen.offered(format)
        val sizes = chosen.resolutions(offered)
        val size = sizes[resolution] ?: sizes[PhotoResolution.TWELVE] ?: return
        if (offered == stillFormat && size == stillSize) return
        stillFormat = offered
        stillSize = size
        session.device?.let { configure(it) }
    }

    /** A frame may come from just before its request in a sweep, never in a bracket. */
    fun setBracketMode(bracket: Boolean) {
        zeroShutterLagWanted = !bracket
    }

    /** Shoot with another back camera between bursts; the camera is opened again. */
    fun setLens(id: String) {
        if (!burstIdle) return
        val chosen = lenses.firstOrNull { it.lens.id == id } ?: return
        if (chosen === unit) return
        cameraLog.info { "lens changed: ${unit?.lens?.id} → $id" }
        torchLevel = 0f
        meterRegion = null
        closeDevice()
        open(chosen)
    }

    internal companion object {
        /** Past these within `RESTART_WINDOW_MS` the session stays failed. */
        const val MAX_RESTARTS = 3
        const val RESTART_WINDOW_MS = 10_000L
        const val EXPOSURE_REPORT_MS = 250L
        /** The picture's rate while the device is hot. */
        const val HOT_FPS = 20
    }
}
