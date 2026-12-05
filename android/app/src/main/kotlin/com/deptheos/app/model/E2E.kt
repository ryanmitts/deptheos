package com.deptheos.app.model

import com.deptheos.app.BuildConfig
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import java.io.File
import java.io.IOException
import org.json.JSONObject
import uniffi.deptheos_ffi.AdjustPhase
import uniffi.deptheos_ffi.Algorithm
import uniffi.deptheos_ffi.ExportFormat
import uniffi.deptheos_ffi.Flip
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.ListInfo
import uniffi.deptheos_ffi.Rect
import uniffi.deptheos_ffi.Reframe
import uniffi.deptheos_ffi.Turn
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.algorithmRanges
import uniffi.deptheos_ffi.listAdd
import uniffi.deptheos_ffi.newStackId

private val log = AppLog("files")

/**
 * The end-to-end test's hooks (`androidTest/…/EndToEndTest.kt`,
 * `script/e2e-android.sh`), as iOS's `Model/E2E.swift`: debug builds
 * only, when the test's runner hands a run over before the app starts
 * (`E2ERunner`). Everything else is the app as a user drives it.
 *
 * - The run keeps its own Library and preferences (`AppFiles`), emptied
 *   as it starts, so the phone's Library is never touched.
 * - `frames`: a folder on the phone, copied into Imports at launch and
 *   opened as a new stack with the case's method and settings, standing
 *   in for Add Frames.
 * - `exports`: the Export sheet gains Save to Test Folder, writing the
 *   export there with a note of what was asked (`e2e-check notes` reads
 *   them).
 * - The case's adjustments and reframe are set once Adjust is first
 *   ready (`adjust`), standing in for setting each slider by hand.
 */
object E2E {
    /** A run: the case as `e2e-check case NAME --android` gives it (JSON). */
    class Run(val frames: File, case: String, val exports: File) {
        val case = JSONObject(case)
    }

    /** Set by the test's runner, before the app starts. */
    @Volatile
    var handedOver: Run? = null

    /** The run, in a debug build. */
    val run: Run? get() = if (BuildConfig.DEBUG) handedOver else null

    /** The case's method and settings, each the engine's default when unset. */
    fun algorithm(case: JSONObject): Algorithm {
        val ranges = algorithmRanges()
        fun value(key: String, default: Float) = if (case.isNull(key)) default else case.getDouble(key).toFloat()
        return when (case.optString("method")) {
            "depth" -> Algorithm.Depth(
                value("radius", ranges.radius.defaultValue),
                value("smoothing", ranges.smoothing.defaultValue),
                value("blend_range", ranges.blendRange.defaultValue),
                ranges.confidenceEdges,
            )
            "wavelet" -> Algorithm.Wavelet(value("denoise", ranges.denoise.defaultValue), 0u)
            else -> Algorithm.Pyramid(value("smoothness", ranges.smoothness.defaultValue))
        }
    }

    /** Whether the case's adjustments were set: once a run. */
    private var adjusted = false

    /** The case has adjustments or a reframe to set. */
    val adjusts: Boolean get() = run?.case?.let { !it.isNull("adjust") || !it.isNull("reframe") } == true

    /**
     * Each of the case's sliders set and committed, then its reframe, the
     * first time Adjust is ready: as `e2e.toml` writes them, each slider
     * by its key, the crop in the pixels of the angle's canvas, the angle
     * and turn in degrees (`CaseReframe::reframe` in
     * `crates/deptheos_e2e/src/cases.rs`).
     */
    fun adjust(model: AdjustModel) {
        val case = run?.case ?: return
        if (adjusted || model.status?.phase !is AdjustPhase.Ready) return
        val sliders = model.open?.panel?.groups?.flatMap { it.sliders } ?: return
        adjusted = true
        log.info { "e2e: adjusting as the case says" }
        case.optJSONObject("adjust")?.let { values ->
            for (key in values.keys()) {
                if (values.isNull(key)) continue
                val name = if (key == "kelvin") "temperature" else key.replace("_", "")
                val info = sliders.firstOrNull { it.slider.name.replace("_", "").lowercase() == name }
                if (info == null) {
                    log.error { "e2e: no slider $key" }
                    continue
                }
                model.set(info.slider, values.getDouble(key))
                model.commit()
            }
        }
        case.optJSONObject("reframe")?.let { reframe ->
            val crop = reframe.optJSONArray("crop")?.takeIf { it.length() == 4 }?.let { c ->
                Rect(c.getLong(0).toUInt(), c.getLong(1).toUInt(), c.getLong(2).toUInt(), c.getLong(3).toUInt())
            }
            var quarter = reframe.optInt("turn") / 90 % 4
            var flip = Flip.NONE
            when (reframe.optString("flip")) {
                "horizontal" -> flip = Flip.HORIZONTAL
                "vertical" -> {
                    flip = Flip.HORIZONTAL
                    quarter = (quarter + 2) % 4
                }
            }
            model.setReframe(Reframe(reframe.optDouble("angle", 0.0), crop, flip, Turn.entries[quarter]))
            model.commit()
        }
    }

    /**
     * Copy `file` into the exports folder as the next, numbered export,
     * with its note: `{"file": "1 Spider.tif", "format": "tiff", "bits": 16,
     * "paintedFrom": "spider-46.jpg"}` (`null` when not retouched). Blocking.
     */
    fun keep(file: File, format: ExportFormat, bits: Int, paintedFrom: String?) {
        val exports = run?.exports ?: return
        if (!exports.isDirectory && !exports.mkdirs()) throw IOException("the test's exports folder couldn't be made")
        val notes = exports.listFiles { f -> f.name.endsWith(".json") }?.size ?: 0
        val name = "${notes + 1} ${file.name}"
        file.copyTo(File(exports, name), overwrite = true)
        val note = JSONObject()
            .put("file", name)
            .put("format", format.name.lowercase())
            .put("bits", bits)
            .put("paintedFrom", paintedFrom ?: JSONObject.NULL)
        File(exports, "$name.json").writeText(note.toString())
        log.info { "e2e: kept export $name" }
    }
}

/** The run's frames copied into Imports and opened as a new, unstacked stack: Stack is the test's to tap. */
internal suspend fun AppModel.openTestFrames() {
    val run = E2E.run ?: return
    if (engine == null) return
    val copied = try {
        Blocking.run { copyTestFrames(run.frames) }
    } catch (e: IOException) {
        log.error { "e2e: the frames weren't copied: ${e.message}" }
        return
    }
    val empty = ListInfo(emptyList(), emptyList(), working.list.source, FrameOrder.NAME)
    val listed = ask { _, request -> listAdd(request, empty, listOf(copied.path)) } ?: return
    val algorithm = E2E.algorithm(run.case)
    log.info { "e2e: stacking with ${run.case.optString("method")}" }
    val fresh = WorkingInfo(newStackId(), null, listed, settings.copy(algorithm = algorithm))
    switchStack(fresh.stack, Opening.Target.Sample(fresh.stack), fresh) {
        slideIn(Panel.Closed)
        showFirstFrame()
    }
}

/** Blocking. */
private fun AppModel.copyTestFrames(source: File): File {
    val frames = source.listFiles { f -> f.isFile && !f.name.startsWith(".") }
        ?: throw IOException("${source.path} can't be listed")
    val import = files.newImport(named = source.name)
    for (frame in frames) frame.copyTo(File(import.part, frame.name))
    if (!import.commit()) throw IOException("the copy couldn't be put in place")
    return import.folder
}
