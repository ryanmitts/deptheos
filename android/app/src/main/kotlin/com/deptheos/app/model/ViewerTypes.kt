package com.deptheos.app.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.ui.viewer.PanePicture
import kotlinx.coroutines.CoroutineScope
import uniffi.deptheos_ffi.FrameContribution
import uniffi.deptheos_ffi.LegendColor
import uniffi.deptheos_ffi.StackResult

// What the viewer's modes load beside the result (ADR-149, ADR-164), as
// iOS's `Model/ViewTypes.swift`: the frame alone, what is lined up with
// the result, a straightened result unstraightened beside it, the depth
// map and the map lit for one frame. Each is a `Latest` loaded through its
// own `LatestLoad`, held in a `PaneLoad`.

/** Something a viewer pane draws, let go of with the state that holds it. */
interface PaneMade : LoadMade {
    val picture: PanePicture
}

/**
 * One of the viewer's loads and what it shows, each picture let go of
 * once no longer held (`PanePicture.release`).
 *
 * Lifecycle: a `Latest` (none, loading, loaded or failed), driven by its
 * `loads`; changed only by `set`, which logs each change at debug.
 */
class PaneLoad<A : LoadRequest, M : PaneMade>(
    /** In the log. */
    val name: String,
    scope: CoroutineScope,
) {
    var latest: Latest<A, M> by mutableStateOf(Latest.None)
        private set

    val loads = LatestLoad(name, scope)

    fun set(to: Latest<A, M>) {
        val was = latest
        if (was.logName != to.logName) stateLog.debug { "$name: ${was.logName} → ${to.logName}" }
        latest = to
        for (left in was.held) {
            if (to.held.none { it === left }) left.picture.release()
        }
    }

    /** Nothing loaded or loading: what it held goes. */
    fun clear() {
        if (latest != Latest.None) set(Latest.None)
    }
}

/** The frame alone, as asked. */
data class FrameAsk(override val ticket: Ticket, val path: String) : LoadRequest

/** A frame as the engine decodes it (`Engine.framePicture`), not lined up. */
data class FrameShown(override val request: Ticket, val path: String, override val picture: PanePicture) : PaneMade {
    override val loadName get() = "a frame"
}

/** What the result is lined up with: a frame, with Contribution or not, or another render. */
sealed interface CompareSource {
    data class Frame(val path: String, val contribution: Boolean) : CompareSource
    data class Render(val id: String) : CompareSource

    /** Same kind: one may stand in while the other loads, so Contribution toggled mid-drag never shows the frame the other way. */
    fun isKind(of: CompareSource): Boolean = when (this) {
        is Frame -> of is Frame && of.contribution == contribution
        is Render -> of is Render
    }

    val framePath: String? get() = (this as? Frame)?.path
}

/** A line-up asked, against `result` (by identity). */
data class AlignedAsk(override val ticket: Ticket, val source: CompareSource, val result: StackResult) : LoadRequest {
    fun asks(source: CompareSource, result: StackResult) = this.source == source && this.result === result
}

/**
 * `source` in `result`'s geometry; a frame that couldn't be lined up is
 * shown as it decodes (`aligned` false), fitted.
 */
data class Aligned(
    override val request: Ticket,
    val source: CompareSource,
    val result: StackResult,
    override val picture: PanePicture,
    val aligned: Boolean,
) : PaneMade {
    override val loadName get() = if (aligned) "lined up" else "not aligned"
}

/** The result neither straightened nor cropped, asked for a compare of `display`, which is straightened. */
data class LevelAsk(override val ticket: Ticket, val display: PanePicture) : LoadRequest

/** The result neither straightened nor cropped, with the paint and adjustments of `display`. */
data class LevelShown(
    override val request: Ticket,
    val display: PanePicture,
    override val picture: PanePicture,
) : PaneMade {
    override val loadName get() = "unstraightened"
}

/** The depth map of `result`. */
data class MapAsk(override val ticket: Ticket, val result: StackResult) : LoadRequest

data class MapShown(override val request: Ticket, val result: StackResult, override val picture: PanePicture) : PaneMade {
    override val loadName get() = "the map"
}

/** The map lit for `frame`, as the view asked with `token`. */
data class LitAsk(override val ticket: Ticket, val frame: String, val token: ULong, val result: StackResult) : LoadRequest

data class LitShown(
    override val request: Ticket,
    val frame: String,
    val token: ULong,
    val result: StackResult,
    override val picture: PanePicture,
) : PaneMade {
    override val loadName get() = "a frame lit"
}

/**
 * What the viewer reads of the result shown, asked once as it lands:
 * whether it kept a frame map (so it has a depth map and Contribution),
 * its frames, each one's share and legend color, and why any was left
 * out.
 */
class ResultFacts(val result: StackResult) {
    val hasFrameMap: Boolean = result.hasContribution()
    /** The stacked frames, in stack order: none left out. */
    val frames: List<String> = result.frames()
    /** By path, each with why. */
    val leftOut: Map<String, String> = result.leftOut().associate { it.path to it.reason }
    /** Every frame given, in stack order, with its share (0 for one left out); `null` without a frame map. */
    val contributions: List<FrameContribution>? = result.frameContributions()
    /** By path; none for one left out. */
    val legend: Map<String, LegendColor> = legendOf(result.frameColors(), frames)

    /** `file` supplied part of the result: it takes Contribution and lights the map. */
    fun supplied(file: String?): Boolean = hasFrameMap && file != null && file in frames && file !in leftOut
}

/**
 * Each stacked frame's legend color, by path: `colors` names every frame
 * given (`null` for one left out), `frames` the stacked ones, in the same
 * order. Empty if they don't match.
 */
internal fun legendOf(colors: List<LegendColor?>, frames: List<String>): Map<String, LegendColor> {
    val stacked = colors.filterNotNull()
    return if (stacked.size != frames.size) emptyMap() else frames.zip(stacked).toMap()
}

/**
 * A result's rail: every frame given with its share, with a frame map;
 * else `given`, each marked if left out. Each with its color in `legend`.
 */
internal fun railOf(
    contributions: List<FrameContribution>?,
    given: List<String>,
    leftOut: Set<String>,
    legend: Map<String, LegendColor>,
): List<RailFrame> =
    contributions?.map { RailFrame(it.path, it.share, it.leftOut, legend[it.path]) }
        ?: given.map { RailFrame(it, null, it in leftOut, legend[it]) }

/** One frame on the rail: its share (0–1, `null` without a frame map), whether left out, and its map color while the map shows. */
data class RailFrame(val path: String, val share: Float?, val leftOut: Boolean, val legend: LegendColor? = null)
