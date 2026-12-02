package com.deptheos.app.camera

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.SystemClock
import android.os.storage.StorageManager
import android.util.Size
import android.view.Surface
import com.deptheos.app.engine.Blocking
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.abs
import uniffi.deptheos_ffi.captureSpaceReserve

/**
 * Where a burst is.
 *
 * Lifecycle: idle, metering, sweeping, bracketing (at a step) or draining
 * (with its `Ending`), each holding its `Burst`. Changed only by
 * `CameraController.setBurst`, from the functions in this file; still
 * captures' callbacks match the burst's `id`. It ends as a `BurstOutcome`.
 *
 * idle → metering (`beginBurst`): auto exposure gets up to `METER_MS` to
 * settle before it locks. A sweep let go meanwhile ends after its first
 * photo. metering → sweeping, or bracketing at step 0, once settled.
 *
 * sweeping → draining (`endBurst`, or `MAX_FRAMES`). Let go before its
 * first photo was asked for, it stays sweeping until then: a tap takes
 * one photo, never none.
 *
 * bracketing: at each step the lens moves and settles, then the photo is
 * asked for; once it is written or dropped the bracket steps on, or
 * retakes a drop up to `MAX_RETAKES` times. The lens moves only after the
 * step's photo settles, so files are numbered near to far. After the
 * last step it drains.
 *
 * Any running burst → draining early (`end`): cut short or canceled
 * (`cancelBurst`, `stop`); a weightier later reason replaces the one
 * there.
 *
 * draining → idle once nothing is in flight or being written, or at its
 * deadline; the completion then runs once.
 */
internal sealed interface BurstState {
    data object Idle : BurstState
    /** Waiting for auto exposure to settle; `letGo` once a sweep is let go meanwhile. */
    data class Metering(override val burst: Burst, val letGo: Boolean) : BurstState
    /** `letGo` once let go before the first photo was asked for. */
    data class Sweeping(override val burst: Burst, val letGo: Boolean) : BurstState
    data class Bracketing(override val burst: Burst, val at: BracketAt) : BurstState
    /** Ends once the photos in flight land, or at `until` (uptime ms) without them. */
    data class Draining(override val burst: Burst, val ending: Ending, val until: Long) : BurstState

    val burst: Burst? get() = null

    val label: String
        get() = when (this) {
            Idle -> "idle"
            is Metering -> if (letGo) "metering, shutter let go" else "metering"
            is Sweeping -> if (letGo) "sweeping, shutter let go" else "sweeping"
            is Bracketing -> "bracket step ${at.step + 1}, try ${at.tries + 1}, lens ${at.lens.label}"
            is Draining -> "draining (${ending.label})"
        }
}

/** A bracket's place: the step, which try at it, and its lens. */
internal data class BracketAt(val step: Int = 0, val tries: Int = 0, val lens: LensAt = LensAt.Moving(0))

/** A bracket's lens at its step. */
internal sealed interface LensAt {
    /** Toward the step's focus, as asked by repeating requests tagged `serial`. */
    data class Moving(val serial: Int) : LensAt
    /** At this sensor time (ns), its photo not yet asked for. */
    data class Settled(val at: Long?) : LensAt
    /** Its photo (request id) in flight, with when the lens settled, for the log's check that it was exposed after. */
    data class Exposing(val id: Long, val settled: Long?) : LensAt

    val label: String
        get() = when (this) {
            is Moving -> "moving"
            is Settled -> if (at == null) "settled (no report)" else "settled"
            is Exposing -> "exposing"
        }
}

/** Why a draining burst ends, so what it completes with. */
internal sealed interface Ending {
    /** Its last photo asked for: let go, `MAX_FRAMES`, or a bracket's last step. Kept. */
    data object Done : Ending
    /** Kept with two frames or more for the photographer to decide; else discarded and said. */
    data class CutShort(val why: BurstError) : Ending
    /** Discarded. */
    data object Canceled : Ending

    /** A cancel outweighs a cut short, which outweighs an ordinary end. */
    private val weight: Int
        get() = when (this) {
            Done -> 0
            is CutShort -> 1
            Canceled -> 2
        }

    fun merged(with: Ending): Ending = if (with.weight > weight) with else this

    /** How long what is in flight gets to land. */
    val drainMs: Long get() = if (this == Done) DONE_DRAIN_MS else DRAIN_MS

    val label: String
        get() = when (this) {
            Done -> "done"
            is CutShort -> "cut short: ${why::class.simpleName}"
            Canceled -> "canceled"
        }
}

/** One burst's settings and counts, inside its `BurstState`; on the main thread only. */
internal class Burst(
    /** Of `burstsBegun`: what a late callback checks against. */
    val id: Int,
    val kind: Kind,
    val folder: File,
    /** `JPEG_ORIENTATION`: every frame keeps the first's. */
    val orientation: Int,
    val format: PhotoFormat,
    val size: Size,
    val zeroShutterLag: Boolean,
    /** Given each frame's file once written, in the order shot. */
    val onFrame: ((File) -> Unit)?,
    val completion: (Result<BurstOutcome>) -> Unit,
) {
    sealed interface Kind {
        /** At most one photo every `intervalMs` while held; 0 as fast as the camera can. */
        data class Sweep(val intervalMs: Long) : Kind
        /** One photo per lens position, near to far. */
        data class Bracket(val positions: List<Float>) : Kind
    }

    var firstExposure: Long? = null
    var lastExposure: Long? = null
    /** A sweep's last request (uptime ms), for its rate cap, and whether one waits. */
    var lastRequest: Long? = null
    var waiting = false
    var requested = 0
    /** In flight, by request id; a photo not in it (past a drain's deadline) is ignored. */
    val pending = mutableSetOf<Long>()
    /** Numbered and being written: the burst doesn't finish, nor a step go on, until they are on disk or failed. */
    val writing = mutableSetOf<Long>()
    /** A bracket's photos on disk its step hasn't seen. */
    val saved = mutableSetOf<Long>()
    /** Written or being written. */
    var numbered = 0
    /** Frames on disk. */
    var written = 0
    /** Frames written, or not (`null`), that `onFrame` hasn't been given: by number, as writes end in any order. */
    val unfed = mutableMapOf<Int, File?>()
    /** The last number `onFrame` was given, or passed over. */
    var fed = 0
    var failedInRow = 0
    var retakes = 0
    var missed = 0

    /** Each still's parts as they land: its start's sensor time, its result, its image. */
    val startedAt = mutableMapOf<Long, Long>()
    val results = mutableMapOf<Long, TotalCaptureResult>()
    val images = mutableMapOf<Long, Image>()
    /** Requests whose image the camera lost. */
    val lost = mutableSetOf<Long>()

    /** Asked for and not landed, and DNGs being written, which hold the reader's images until on disk. */
    val inFlight: Int get() = pending.size + if (format == PhotoFormat.RAW) writing.size else 0

    val planned: Int? get() = (kind as? Kind.Bracket)?.positions?.size

    /** A dropped frame: after a few in a row the burst ends as `ending`, which this returns. */
    fun dropFrame(reason: String, ending: () -> Ending): Ending? {
        failedInRow += 1
        cameraLog.error { "dropped a frame ($failedInRow in a row): $reason" }
        return if (failedInRow >= MAX_FAILED_IN_ROW) ending() else null
    }

    /** Images not written: given back to the reader. */
    fun closeImages() {
        images.values.forEach { it.close() }
        images.clear()
    }
}

/** Marks a burst's still request. */
internal data class StillTag(val burst: Int, val id: Long)

/** Past it the burst ends as if the shutter was let go. */
internal const val MAX_FRAMES = 120
/** Dropped frames in a row that cut a burst short. */
internal const val MAX_FAILED_IN_ROW = 5
/** Once a written frame leaves less, the burst is cut short, with room to stack it. */
internal val SPACE_RESERVE: Long = captureSpaceReserve().toLong()
/** Asking faster than the pipeline finishes backs it up; under the RAW reader's 5 images. */
internal const val MAX_IN_FLIGHT = 3
/** Retakes of a dropped bracket step before it goes on without it. */
internal const val MAX_RETAKES = 2
/** Longest wait for auto exposure to settle before locking. */
internal const val METER_MS = 500L
/** Longest wait for a bracket step's lens to report it settled. */
internal const val SETTLE_MS = 500L
internal const val DRAIN_MS = 2_000L
internal const val DONE_DRAIN_MS = 10_000L

// ------------------------------------------------------------ the burst's transitions

/** The one place `burstState` changes, each change logged; a drain gets its deadline. */
internal fun CameraController.setBurst(to: BurstState) {
    val before = burstState
    burstState = to
    if (before.label != to.label) cameraLog.debug { "burst: ${before.label} → ${to.label}" }
    if (before !is BurstState.Draining && to is BurstState.Draining) drain(to.burst.id, to.until)
}

/**
 * Start a burst into `folder`, until `endBurst` (or `MAX_FRAMES`); with
 * `bracket` (lens positions, near to far) one photo per position, ending
 * itself. `completion` runs once every frame is on disk. `onFrame` gets
 * each frame's file once written, in the order shot. Fails with `Busy`
 * during another and `Interrupted` while not running.
 */
fun CameraController.beginBurst(
    folder: File,
    deviceDegrees: Int,
    framesPerSecond: Int?,
    bracket: List<Float>?,
    onFrame: ((File) -> Unit)? = null,
    completion: (Result<BurstOutcome>) -> Unit,
) {
    val chosen = unit
    if (session !is SessionState.Running || chosen == null) {
        cameraLog.info { "burst not started: the session is ${session.label}" }
        main.post { completion(Result.failure(BurstError.Interrupted())) }
        return
    }
    if (!burstIdle) {
        cameraLog.error { "burst asked for while one runs" }
        main.post { completion(Result.failure(BurstError.Busy())) }
        return
    }
    val kind = bracket?.let { Burst.Kind.Bracket(it) } ?: Burst.Kind.Sweep(framesPerSecond?.let { 1000L / it } ?: 0L)
    burstsBegun += 1
    val burst = Burst(
        burstsBegun, kind, folder, (chosen.sensorOrientation + deviceDegrees) % 360, stillFormat, stillSize,
        zeroShutterLag = bracket == null && zeroShutterLagWanted && chosen.zeroShutterLag, onFrame, completion,
    )
    setBurst(BurstState.Metering(burst, letGo = false))
    cameraLog.info {
        "burst started: ${bracket?.let { "bracket of ${it.size}" } ?: "sweep"}, ${stillFormat.stored} ${stillSize.width}×${stillSize.height}, " +
            "zero shutter lag ${if (burst.zeroShutterLag) "on" else "off"}"
    }
    meterThenShoot(burst.id, SystemClock.uptimeMillis() + METER_MS)
}

/** Lock exposure for burst `id` once auto exposure settles (or at `deadline`), then take its first photo. */
private fun CameraController.meterThenShoot(id: Int, deadline: Long) {
    val now = burstState as? BurstState.Metering ?: return
    if (now.burst.id != id) return
    val adjusting = lastResult?.get(CaptureResult.CONTROL_AE_STATE) == CameraMetadata.CONTROL_AE_STATE_SEARCHING
    if (adjusting && SystemClock.uptimeMillis() < deadline) {
        main.postDelayed({ meterThenShoot(id, deadline) }, 50)
        return
    }
    if (adjusting) cameraLog.info { "exposure still adjusting after $METER_MS ms; locked as it was" }
    val burst = now.burst
    locked = true
    if (burst.kind is Burst.Kind.Bracket) {
        setBurst(BurstState.Bracketing(burst, BracketAt()))
        moveLens(burst, BracketAt())
    } else {
        setBurst(BurstState.Sweeping(burst, now.letGo))
        applyRepeating()
        captureNext()
    }
}

/** The shutter let go; a bracket runs its course. */
fun CameraController.endBurst() {
    when (val now = burstState) {
        is BurstState.Sweeping -> if (!now.letGo) {
            // Its first photo not asked for yet: it is, then it ends.
            setBurst(
                if (now.burst.requested > 0) {
                    BurstState.Draining(now.burst, Ending.Done, SystemClock.uptimeMillis() + DONE_DRAIN_MS)
                } else {
                    now.copy(letGo = true)
                },
            )
        }
        is BurstState.Metering -> if (!now.letGo && now.burst.kind is Burst.Kind.Sweep) setBurst(now.copy(letGo = true))
        else -> Unit
    }
    finishIfDone()
}

/** End a running burst now and discard it: in-flight photos get a moment, then it completes with `Canceled`. */
fun CameraController.cancelBurst() = end(Ending.Canceled)

/**
 * End the running burst (only `id`, if given) for `ending`. In-flight
 * photos get `ending.drainMs` (the earliest deadline stands), then it goes
 * on without them.
 */
internal fun CameraController.end(ending: Ending, id: Int? = null) {
    val running = burstState.burst ?: return
    if (id != null && id != running.id) return
    val deadline = SystemClock.uptimeMillis() + ending.drainMs
    when (val now = burstState) {
        BurstState.Idle -> return
        is BurstState.Metering, is BurstState.Sweeping, is BurstState.Bracketing ->
            setBurst(BurstState.Draining(running, ending, deadline))
        is BurstState.Draining -> setBurst(BurstState.Draining(running, now.ending.merged(ending), minOf(now.until, deadline)))
    }
    finishIfDone()
    drain(running.id, deadline)
}

/** At `deadline`, if burst `id` still drains with photos in flight, it goes on without them. */
private fun CameraController.drain(id: Int, deadline: Long) {
    main.postAtTime({
        val now = burstState as? BurstState.Draining ?: return@postAtTime
        if (now.burst.id != id || now.until > SystemClock.uptimeMillis() || now.burst.pending.isEmpty()) return@postAtTime
        now.burst.pending.clear()
        now.burst.closeImages()
        cameraLog.error { "burst's last photos never came; finishing without them" }
        finishIfDone()
    }, deadline)
}

/** Once nothing is in flight or being written: idle, then its completion, once. */
private fun CameraController.finishIfDone() {
    val now = burstState as? BurstState.Draining ?: return
    val burst = now.burst
    if (burst.pending.isNotEmpty() || burst.writing.isNotEmpty()) return
    setBurst(BurstState.Idle)
    burst.closeImages()
    val planned = burst.planned
    val result: Result<BurstOutcome> = when (val ending = now.ending) {
        Ending.Done -> if (planned != null && burst.written < planned) {
            Result.success(BurstOutcome.Partial(burst.written, planned, null))
        } else {
            Result.success(BurstOutcome.Complete)
        }
        // Every early end, sweeps too: two frames or more are kept for the photographer to decide.
        is Ending.CutShort -> if (burst.written >= 2) {
            Result.success(BurstOutcome.Partial(burst.written, planned, ending.why.text(context)))
        } else {
            Result.failure(BurstError.CutShort(ending.why))
        }
        Ending.Canceled -> Result.failure(BurstError.Canceled())
    }
    val first = burst.firstExposure
    val last = burst.lastExposure
    val span = if (first != null && last != null) (last - first) / 1e9 else 0.0
    val rate = if (burst.written > 1 && span > 0) (burst.written - 1) / span else 0.0
    var summary = "${burst.written} frames of ${burst.requested} asked for, ${"%.1f".format(rate)} fps"
    if (planned != null) summary += ", $planned steps, ${burst.retakes} retaken, ${burst.missed} left out"
    cameraLog.info { "burst: $summary, ${now.ending.label}" }
    locked = false
    burstLens = null
    lensSerial += 1
    applyRepeating()
    burst.completion(result)
}

// ------------------------------------------------------------ asking for photos

/** If the burst still wants one: a sweep held, or a bracket whose lens settled. */
private fun CameraController.captureNext() {
    when (val now = burstState) {
        is BurstState.Sweeping -> {
            val burst = now.burst
            if (burst.inFlight >= MAX_IN_FLIGHT) return
            val kind = burst.kind as Burst.Kind.Sweep
            val last = burst.lastRequest
            if (last != null) {
                val wait = kind.intervalMs - (SystemClock.uptimeMillis() - last)
                if (wait > 0) {
                    // Asked again when it is time, once; other triggers find `waiting` set.
                    if (burst.waiting) return
                    burst.waiting = true
                    main.postDelayed({
                        if (burstState.burst === burst) {
                            burst.waiting = false
                            captureNext()
                        }
                    }, wait)
                    return
                }
            }
            burst.lastRequest = SystemClock.uptimeMillis()
            val id = capture(burst) ?: return
            burst.pending += id
            // The last frame: let go before the first, or `MAX_FRAMES`.
            if (now.letGo || burst.requested >= MAX_FRAMES) {
                setBurst(BurstState.Draining(burst, Ending.Done, SystemClock.uptimeMillis() + DONE_DRAIN_MS))
            }
        }
        is BurstState.Bracketing -> {
            val settled = now.at.lens as? LensAt.Settled ?: return
            if (now.burst.inFlight > 0) return
            val id = capture(now.burst) ?: return
            now.burst.pending += id
            setBurst(now.copy(at = now.at.copy(lens = LensAt.Exposing(id, settled.at))))
        }
        else -> Unit
    }
}

/** Ask for one still of `burst`: its request id, or `null` when the session can't take it (the burst is cut short). */
private fun CameraController.capture(burst: Burst): Long? {
    val running = session as? SessionState.Running
    val chosen = unit
    if (running == null || chosen == null) {
        end(Ending.CutShort(BurstError.Interrupted()), burst.id)
        return null
    }
    val camera = running.device
    val made = running.capture
    val target = running.reader.surface
    requestsMade += 1
    val id = requestsMade
    return try {
        val builder = request(camera, chosen, CameraDevice.TEMPLATE_STILL_CAPTURE)
        builder.addTarget(target)
        common(builder, chosen)
        builder.set(CaptureRequest.JPEG_ORIENTATION, burst.orientation)
        builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
        if (chosen.zeroShutterLag) builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, burst.zeroShutterLag)
        if (burst.format == PhotoFormat.RAW) {
            builder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        builder.setTag(StillTag(burst.id, id))
        made.capture(builder.build(), stillCallback, main)
        burst.requested += 1
        id
    } catch (e: Exception) {
        cameraLog.error { "still not asked for: ${e.message}" }
        end(Ending.CutShort(BurstError.Interrupted()), burst.id)
        null
    }
}

/** Each still's callbacks, matched to the running burst by its tag. */
private val CameraController.stillCallback: CameraCaptureSession.CaptureCallback
    get() = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
            val tag = request.tag as? StillTag ?: return
            val burst = burstState.burst?.takeIf { it.id == tag.burst } ?: return
            burst.startedAt[timestamp] = tag.id
            onShutter?.invoke()
            // An image that came first waits under its time.
            orphans.remove(timestamp)?.let {
                burst.images[tag.id] = it
                tryLand(tag.id)
            }
        }

        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val tag = request.tag as? StillTag ?: return
            val burst = burstState.burst?.takeIf { it.id == tag.burst } ?: return
            if (tag.id !in burst.pending) return
            burst.results[tag.id] = result
            tryLand(tag.id)
            // The sensor has the frame: a sweep can ask for the next now.
            captureNext()
        }

        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            val tag = request.tag as? StillTag ?: return
            dropped(tag, "capture failed (reason ${failure.reason})")
        }

        override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            val tag = request.tag as? StillTag ?: return
            val burst = burstState.burst?.takeIf { it.id == tag.burst } ?: return
            burst.lost += tag.id
            tryLand(tag.id)
        }
    }

/** The reader has an image: matched to its request by its sensor time. */
internal fun CameraController.imageArrived(from: ImageReader) {
    val image = try {
        from.acquireNextImage()
    } catch (e: IllegalStateException) {
        cameraLog.error { "image not read: ${e.message}" }
        null
    } ?: return
    val burst = burstState.burst
    val id = burst?.startedAt?.get(image.timestamp)
    if (burst == null) {
        image.close()
        return
    }
    if (id == null) {
        // Before its capture's start: held under its time, the oldest given back past a few.
        if (orphans.size >= MAX_IN_FLIGHT) orphans.remove(orphans.keys.min())?.close()
        orphans[image.timestamp] = image
        return
    }
    burst.images[id] = image
    tryLand(id)
}

/** Its image and, for a DNG, its result are both here: it lands. A lost image is a drop. */
private fun CameraController.tryLand(id: Long) {
    val burst = burstState.burst ?: return
    if (id !in burst.pending) return
    val result = burst.results[id]
    if (id in burst.lost) {
        if (result == null) return
        burst.lost -= id
        dropped(StillTag(burst.id, id), "its image was lost")
        return
    }
    val image = burst.images[id] ?: return
    if (burst.format == PhotoFormat.RAW && result == null) return
    burst.images.remove(id)
    burst.results.remove(id)
    landed(burst, id, image, result)
}

/** A still dropped: a sweep skips it, a bracket retakes it; too many in a row end the burst. */
private fun CameraController.dropped(tag: StillTag, reason: String) {
    val burst = burstState.burst?.takeIf { it.id == tag.burst } ?: return
    if (tag.id !in burst.pending) return
    burst.images.remove(tag.id)?.close()
    burst.results.remove(tag.id)
    val ending = burst.dropFrame(reason) { Ending.CutShort(BurstError.FramesDropped()) }
    captureFinished(burst, tag.id)
    if (ending != null) end(ending, burst.id)
}

/** Numbered and written through `Blocking` (`frameWritten` follows). */
private fun CameraController.landed(burst: Burst, id: Long, image: Image, result: TotalCaptureResult?) {
    val timestamp = image.timestamp
    val at = burstState as? BurstState.Bracketing
    val exposing = at?.at?.lens as? LensAt.Exposing
    if (exposing?.id == id && exposing.settled != null) {
        cameraLog.debug { "bracket frame ${burst.numbered + 1}: exposed ${(timestamp - exposing.settled) / 1_000_000} ms after the lens settled" }
    }
    burst.failedInRow = 0
    burst.numbered += 1
    burst.writing += id
    if (burst.numbered == 1) cameraLog.info { "first photo ${image.width}×${image.height} (asked for ${burst.size.width}×${burst.size.height})" }
    if (burst.firstExposure == null) burst.firstExposure = timestamp
    burst.lastExposure = timestamp
    val number = burst.numbered
    val file = File(burst.folder, "IMG_%04d.%s".format(number, burst.format.extension))
    val raw = burst.format == PhotoFormat.RAW
    // A processed photo's bytes are copied out at once, so the reader has its image back.
    val bytes = if (raw) {
        null
    } else {
        val plane = image.planes[0].buffer
        ByteArray(plane.remaining()).also { plane.get(it) }.also { image.close() }
    }
    val chosen = unit
    val physical = chosen?.physical
    val dngResult = result?.let { r -> physical?.let { r.physicalCameraTotalResults[it] } ?: r }
    val orientation = exifOrientation(burst.orientation)
    val storage = context.getSystemService(StorageManager::class.java)
    val filesDir = context.filesDir
    scope.launch {
        val written: Result<Long?> = try {
            Result.success(
                Blocking.run {
                    val part = File(file.parentFile, ".${file.name}.part")
                    try {
                        try {
                            part.outputStream().use { out ->
                                if (bytes != null) {
                                    out.write(bytes)
                                } else {
                                    val characteristics = chosen?.characteristics ?: throw IOException("no camera")
                                    DngCreator(characteristics, dngResult ?: throw IOException("no result")).use {
                                        it.setOrientation(orientation)
                                        it.writeImage(out, image)
                                    }
                                }
                            }
                        } finally {
                            if (raw) image.close()
                        }
                        if (!part.renameTo(file)) throw IOException("the frame couldn't be named")
                    } catch (e: Exception) {
                        part.delete()
                        throw e
                    }
                    try {
                        storage.getAllocatableBytes(storage.getUuidForPath(filesDir))
                    } catch (e: IOException) {
                        null
                    }
                },
            )
        } catch (e: CancellationException) {
            // The app's scope ended: not a frame that couldn't be saved.
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        frameWritten(burst, id, number, file, written)
    }
    captureFinished(burst, id)
}

/**
 * Photo `id` is on disk, or couldn't be written, which cuts the burst
 * short, as free space below `SPACE_RESERVE` does. A bracket step goes on
 * once its photo has both landed and been written.
 */
private fun CameraController.frameWritten(burst: Burst, id: Long, number: Int, file: File, written: Result<Long?>) {
    burst.writing -= id
    // Handed on in the order shot, a frame not written passed over.
    burst.unfed[number] = file.takeIf { written.isSuccess }
    while (burst.unfed.containsKey(burst.fed + 1)) {
        burst.fed += 1
        burst.unfed.remove(burst.fed)?.let { burst.onFrame?.invoke(it) }
    }
    if (burst.writing.isEmpty()) closeRetired()
    val running = burstState.burst === burst
    written.onSuccess { free ->
        burst.written += 1
        if (burst.kind is Burst.Kind.Bracket) burst.saved += id
        if (free != null) freeBytes = free
        if (running) onFrameCount?.invoke(burst.written)
        if (running && free != null && free < SPACE_RESERVE) {
            cameraLog.info { "free space below the reserve after frame ${burst.written}: the burst is cut short" }
            end(Ending.CutShort(BurstError.OutOfSpace()), burst.id)
        }
    }
    written.onFailure { e ->
        cameraLog.error { "frame not saved: ${e.message}" }
        val full = (e.message ?: "").contains("ENOSPC") || (e.message ?: "").contains("No space")
        end(Ending.CutShort(BurstError.FrameNotSaved(full, e.message ?: "")), burst.id)
    }
    // Its capture finished while it was written: its step goes on now.
    if (running && id !in burst.pending) stepFinished(id)
    // A DNG written frees room under the in-flight cap.
    if (running) captureNext()
    finishIfDone()
}

/** No longer in flight. A bracket step goes on unless the file is still being written (then `frameWritten` does). */
private fun CameraController.captureFinished(burst: Burst, id: Long) {
    burst.pending -= id
    burst.startedAt.entries.removeAll { it.value == id }
    if (id !in burst.writing) stepFinished(id)
    captureNext()
    finishIfDone()
}

/** A closed session's reader: closed now, or once no frame is being written from its images. */
internal fun CameraController.retire(reader: ImageReader) {
    if (burstState.burst?.writing?.isNotEmpty() == true) retired += reader else reader.close()
}

private fun CameraController.closeRetired() {
    retired.forEach { it.close() }
    retired.clear()
}

// ------------------------------------------------------------ a bracket's lens

/**
 * A bracket step's photo `id` is written or dropped: on to the next step,
 * or a retake after a drop (up to `MAX_RETAKES`, then on without it);
 * after the last, drain. The lens moves only now, so a retake stays in
 * focus order.
 */
private fun CameraController.stepFinished(id: Long) {
    val now = burstState as? BurstState.Bracketing ?: return
    val exposing = now.at.lens as? LensAt.Exposing ?: return
    if (exposing.id != id) return
    val burst = now.burst
    val positions = (burst.kind as Burst.Kind.Bracket).positions
    var at = now.at
    at = if (burst.saved.remove(id)) {
        at.copy(step = at.step + 1, tries = 0)
    } else if (at.tries < MAX_RETAKES) {
        burst.retakes += 1
        at.copy(tries = at.tries + 1)
    } else {
        cameraLog.warning { "bracket step ${at.step + 1} of ${positions.size} left out: its photo failed ${at.tries + 1} times" }
        burst.missed += 1
        at.copy(step = at.step + 1, tries = 0)
    }
    if (at.step >= positions.size) {
        setBurst(BurstState.Draining(burst, Ending.Done, SystemClock.uptimeMillis() + DONE_DRAIN_MS))
        finishIfDone()
        return
    }
    moveLens(burst, at)
}

/** The step's lens asked for; its photo is asked for when the lens reports it settled, or after `SETTLE_MS`. */
private fun CameraController.moveLens(burst: Burst, at: BracketAt) {
    val positions = (burst.kind as Burst.Kind.Bracket).positions
    val position = positions.getOrNull(at.step)
    val chosen = unit
    if (position == null || chosen == null || session !is SessionState.Running) {
        end(Ending.CutShort(BurstError.LensStuck()), burst.id)
        return
    }
    // A lens already there reports no move.
    val there = burstLens?.let { abs(it - position) < 0.0005f } == true && at.tries > 0
    burstLens = position
    lensSerial += 1
    val serial = lensSerial
    setBurst(BurstState.Bracketing(burst, at.copy(lens = if (there) LensAt.Settled(null) else LensAt.Moving(serial))))
    cameraLog.debug { "lens to ${"%.4f".format(position)} (${"%.3f".format(chosen.diopters(position))} D) for step ${at.step + 1}" }
    applyRepeating()
    if (there) {
        captureNext()
        return
    }
    // Should the report never come, go on without it.
    main.postDelayed({ settle(burst.id, serial, null) }, SETTLE_MS)
}

/**
 * A repeating result: a bracket's lens settled at its step's focus, once
 * the request for it reports the lens still, the bound physical camera's
 * where there is one.
 */
internal fun CameraController.lensReported(request: CaptureRequest, result: TotalCaptureResult) {
    val now = burstState as? BurstState.Bracketing ?: return
    val moving = now.at.lens as? LensAt.Moving ?: return
    val tag = request.tag as? CameraController.RepeatingTag ?: return
    if (tag.lens != moving.serial) return
    val lens = unit?.physical?.let { result.physicalCameraTotalResults[it] } ?: result
    if (lens[CaptureResult.LENS_STATE] != CameraMetadata.LENS_STATE_STATIONARY) return
    settle(now.burst.id, moving.serial, lens[CaptureResult.SENSOR_TIMESTAMP])
}

private fun CameraController.settle(burst: Int, serial: Int, at: Long?) {
    val now = burstState as? BurstState.Bracketing ?: return
    val moving = now.at.lens as? LensAt.Moving ?: return
    if (now.burst.id != burst || moving.serial != serial) return
    if (at == null) cameraLog.info { "bracket step ${now.at.step + 1}: no lens report within $SETTLE_MS ms; going on" }
    setBurst(now.copy(at = now.at.copy(lens = LensAt.Settled(at))))
    captureNext()
}

/** `JPEG_ORIENTATION`'s degrees as the DNG's orientation tag, TIFF's values. */
private fun exifOrientation(degrees: Int): Int = when (degrees) {
    90 -> 6
    180 -> 3
    270 -> 8
    else -> 1
}
