package com.deptheos.app.ui.viewer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.deptheos.app.R
import com.deptheos.app.engine.AppLog
import com.deptheos.app.model.RailFrame
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import uniffi.deptheos_ffi.LegendColor

private val stateLog = AppLog("state")

/**
 * The focus rail, as iOS's `Views/FocusRail.swift` (ADR-149): a tick per
 * frame in stack order, as tall as its share, the selection marked,
 * frames left out in an amber lane underneath; over the depth map, the
 * map's legend. No frame is hidden or fainter than its neighbors.
 *
 * A touch scrubs from where it lands, a haptic per frame and a loupe
 * naming it; on lift the frame rested on a moment before is kept. Held
 * still where frames are narrow, it magnifies about the frame under the
 * finger, and near either end then pans. With `homeBeforeFirst` a drag
 * before the first frame selects `null`, and with `reselectClears` so
 * does a tap on the selection. What a selection does is `onSelect`'s.
 * With `label`, the name and the readout head the rail, as the panels
 * over the photo show it; `onTouch` hears a finger land and lift.
 */
@Composable
fun FocusRail(
    frames: List<RailFrame>,
    selection: Int?,
    onSelect: (Int?) -> Unit,
    modifier: Modifier = Modifier,
    homeBeforeFirst: Boolean = false,
    reselectClears: Boolean = false,
    label: String? = null,
    onTouch: (Boolean) -> Unit = {},
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    var touch by remember { mutableStateOf<RailTouch>(RailTouch.Idle) }
    fun setTouch(to: RailTouch) {
        if (to.logName != touch.logName) stateLog.debug { "focus rail: ${touch.logName} → ${to.logName}" }
        touch = to
    }
    var width by remember { mutableFloatStateOf(0f) }
    val framesNow by rememberUpdatedState(frames)
    val selectionNow by rememberUpdatedState(selection)
    val select by rememberUpdatedState(onSelect)
    val home by rememberUpdatedState(homeBeforeFirst)
    val clears by rememberUpdatedState(reselectClears)
    val zoomSlot = with(density) { ZOOM_SLOT.dp.toPx() }
    val count = frames.size
    val lens = when (val t = touch) {
        is RailTouch.Zoomed -> RailLens(t.offset, zoomSlot)
        RailTouch.Idle, is RailTouch.Scrubbing -> RailLens(0f, if (count > 0) width / count else 0f)
    }
    val offset by animateFloatAsState(lens.offset, tween(LENS_MS), label = "rail offset")
    val slot by animateFloatAsState(lens.slot, tween(LENS_MS), label = "rail slot")
    val accent = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onSurface
    val railLabel = stringResource(R.string.rail_label)
    val spoken = spokenValue(frames, selection)
    val forward = stringResource(R.string.rail_forward_ten)
    val back = stringResource(R.string.rail_back_ten)

    val touching = touch !is RailTouch.Idle
    val touchNow by rememberUpdatedState(onTouch)
    LaunchedEffect(touching) { touchNow(touching) }
    val readout = if (selection == null) {
        stringResource(R.string.rail_readout_none, frames.size)
    } else {
        stringResource(R.string.rail_readout, selection + 1, frames.size)
    }

    fun step(by: Int) {
        if (framesNow.isEmpty()) return
        val next = selectionNow?.let { it + by } ?: if (by > 0) by - 1 else framesNow.size + by
        select(next.coerceIn(0, framesNow.size - 1))
    }

    Column(
        modifier
            .heightIn(min = 44.dp)
            .padding(horizontal = if (label == null) 12.dp else 0.dp)
            .clearAndSetSemantics {
                contentDescription = railLabel
                stateDescription = spoken
                if (frames.isNotEmpty()) {
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        (selection ?: 0).toFloat(),
                        0f..(frames.size - 1).toFloat().coerceAtLeast(0f),
                        steps = (frames.size - 2).coerceAtLeast(0),
                    )
                    setProgress { value ->
                        select(value.roundToInt().coerceIn(0, framesNow.size - 1))
                        true
                    }
                    customActions = listOf(
                        CustomAccessibilityAction(forward) { step(10); true },
                        CustomAccessibilityAction(back) { step(-10); true },
                    )
                }
            },
        verticalArrangement = if (label == null) Arrangement.Center else Arrangement.spacedBy(2.dp),
    ) {
        if (label != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = ink,
                    maxLines = 1,
                )
                Text(
                    readout,
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    color = ink.copy(alpha = 0.7f),
                    maxLines = 1,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).height(DRAWN_HEIGHT.dp)) {
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(DRAWN_HEIGHT.dp)
                        .onSizeChanged { width = it.width.toFloat() }
                        .pointerInput(Unit) {
                            val slop = HOLD_SLOP.dp.toPx()
                            val panEdge = PAN_EDGE.dp.toPx()
                            val homeSlack = HOME_SLACK.dp.toPx()
                            awaitEachGestureOnRail(
                                frames = { framesNow.size },
                                width = { size.width.toFloat() },
                                selection = { selectionNow },
                                homeBeforeFirst = { home },
                                reselectClears = { clears },
                                zoomSlot = zoomSlot,
                                slop = slop,
                                panEdge = panEdge,
                                homeSlack = homeSlack,
                                select = { select(it) },
                                setTouch = ::setTouch,
                                crossed = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) },
                                magnified = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                            )
                        },
                ) {
                    drawRail(frames, selection, offset, slot, accent, ink)
                }
                val shown = when (val t = touch) {
                    is RailTouch.Scrubbing -> t.frame
                    is RailTouch.Zoomed -> t.frame
                    RailTouch.Idle -> null
                }
                if (shown != null && shown in frames.indices) {
                    val center = lens.center(shown)
                    val loupeWidth = with(density) { LOUPE_HALF.dp.toPx() }
                    val x = center.coerceIn(loupeWidth, max(width - loupeWidth, loupeWidth)) - loupeWidth
                    Popup(
                        offset = IntOffset(x.roundToInt(), with(density) { -40.dp.roundToPx() }),
                        properties = PopupProperties(focusable = false, clippingEnabled = false),
                    ) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Text(
                                loupeText(frames[shown], shown + 1),
                                Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            if (label == null) {
                Text(
                    readout,
                    Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * The rail while a stack runs: the live map's key, read-only. A flat tick
 * per frame, in its legend color once taken in (the engine's
 * `runningLegend`), so nothing changes as the result lands.
 */
@Composable
fun RunningRail(colors: List<LegendColor?>, taken: Int, modifier: Modifier = Modifier) {
    val frames = remember(colors) { colors.map { RailFrame("", null, false, it) } }
    val label = pluralStringResource(R.plurals.rail_running, colors.size, taken, colors.size)
    val accent = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onSurface
    Row(
        modifier
            .heightIn(min = 44.dp)
            .padding(horizontal = 12.dp)
            .clearAndSetSemantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.weight(1f).height(DRAWN_HEIGHT.dp)) {
            drawRail(frames, null, 0f, if (frames.isEmpty()) 0f else size.width / frames.size, accent, ink)
        }
        Text(
            stringResource(R.string.rail_readout, taken, colors.size),
            Modifier.padding(start = 8.dp),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/**
 * A finger on the rail, the rail's own state.
 *
 * Lifecycle: idle, scrubbing (the frame under the finger, `null` before
 * the first) or zoomed (magnified about a resting finger, its lens
 * offset). Changed only by `FocusRail`'s `setTouch`, from its gesture.
 *
 *     idle ──a finger lands──▶ scrubbing(the frame under it)
 *     scrubbing ──rests 350 ms where frames are narrow──▶ zoomed(the frame, 10 dp a frame about it)
 *     zoomed ──held near an end──▶ zoomed(panned a frame each 90 ms)
 *     scrubbing, zoomed ──lifted──▶ idle, the frame rested on kept
 */
sealed interface RailTouch {
    data object Idle : RailTouch
    data class Scrubbing(val frame: Int?) : RailTouch
    data class Zoomed(val frame: Int, val offset: Float) : RailTouch

    val logName: String
        get() = when (this) {
            Idle -> "idle"
            is Scrubbing -> "scrubbing"
            is Zoomed -> "zoomed on frame ${frame + 1}"
        }
}

/** Frame i's room starts at `offset + slot · i` pixels. */
private data class RailLens(val offset: Float, val slot: Float) {
    fun center(index: Int) = offset + slot * (index + 0.5f)

    /** The first or last past either end. */
    fun frame(at: Float, count: Int): Int {
        if (slot <= 0f || count <= 0) return 0
        return floor((at - offset) / slot).toInt().coerceIn(0, count - 1)
    }
}

/** The frames under the finger lately, with when (ms). */
private class Trail(frame: Int?, at: Long) {
    private val runs = ArrayDeque<Pair<Int?, Long>>().apply { add(frame to at) }

    fun enter(frame: Int?, at: Long) {
        runs.addLast(frame to at)
        while (runs.size > 16) runs.removeFirst()
    }

    /**
     * The frame to keep at a lift: the one under the finger `window`
     * before if it stayed at least `window` and was left since (a finger
     * rolling as it lifts); else the last, so a flick ends where it ends.
     */
    fun rested(at: Long, window: Long): Int? {
        val last = runs.last().first
        val then = at - window
        val index = runs.indexOfLast { it.second <= then }
        if (index < 0 || index >= runs.size - 1) return last
        val held = runs[index + 1].second - runs[index].second
        return if (held >= window) runs[index].first else last
    }
}

/** The rail's gesture: scrub, rest to magnify, pan near the ends, keep on lift. */
private suspend fun PointerInputScope.awaitEachGestureOnRail(
    frames: () -> Int,
    width: () -> Float,
    selection: () -> Int?,
    homeBeforeFirst: () -> Boolean,
    reselectClears: () -> Boolean,
    zoomSlot: Float,
    slop: Float,
    panEdge: Float,
    homeSlack: Float,
    select: (Int?) -> Unit,
    setTouch: (RailTouch) -> Unit,
    crossed: () -> Unit,
    magnified: () -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown()
    val count = frames()
    val w = width()
    if (count == 0 || w <= 0f) return@awaitEachGesture
    down.consume()
    fun overview(x: Float): Int? =
        if (homeBeforeFirst() && x < -homeSlack) null else RailLens(0f, w / count).frame(x, count)
    var lastHaptic = 0L
    fun choose(frame: Int?, now: Long) {
        if (frame != selection()) select(frame)
        if (frame != null && now - lastHaptic >= HAPTIC_GAP_MS) {
            lastHaptic = now
            crossed()
        }
    }
    var x = down.position.x
    var now = down.uptimeMillis
    var frame = overview(x)
    val landedOnSelected = frame != null && frame == selection()
    var moved = false
    var restX = x
    var restSince = now
    val trail = Trail(frame, now)
    var zoom: RailTouch.Zoomed? = null
    var anchorX = x
    choose(frame, now)
    setTouch(RailTouch.Scrubbing(frame))
    fun panDirection(): Int {
        if (zoom == null) return 0
        if (abs(x - anchorX) < slop) return 0
        if (x < panEdge && x < anchorX) return -1
        if (x > w - panEdge && x > anchorX) return 1
        return 0
    }
    while (true) {
        val wait = when {
            zoom == null -> max(HOLD_MS - (now - restSince), 1L)
            panDirection() != 0 -> PAN_MS
            else -> null
        }
        val event = if (wait == null) awaitPointerEvent() else withTimeoutOrNull(wait) { awaitPointerEvent() }
        if (event == null) {
            now += wait ?: 0L
            val z = zoom
            if (z == null) {
                val f = frame
                if (f != null && count > 1 && w / count < zoomSlot) {
                    anchorX = x
                    zoom = RailTouch.Zoomed(f, x - zoomSlot * (f + 0.5f))
                    magnified()
                    setTouch(zoom!!)
                } else {
                    restSince = now
                }
            } else {
                val direction = panDirection()
                val next = (z.frame + direction).coerceIn(0, count - 1)
                if (next != z.frame) {
                    zoom = RailTouch.Zoomed(next, z.offset - direction * zoomSlot)
                    frame = next
                    trail.enter(next, now)
                    choose(next, now)
                    setTouch(zoom!!)
                }
            }
            continue
        }
        val change = event.changes.firstOrNull { it.id == down.id } ?: break
        now = change.uptimeMillis
        x = change.position.x
        if (!change.pressed) break
        change.consume()
        val z = zoom
        if (z == null) {
            if (abs(x - restX) >= slop) {
                restX = x
                restSince = now
            }
            val f = overview(x)
            if (f != frame) {
                moved = true
                frame = f
                trail.enter(f, now)
                choose(f, now)
                setTouch(RailTouch.Scrubbing(f))
            }
        } else {
            val f = RailLens(z.offset, zoomSlot).frame(x, count)
            if (f != z.frame) {
                frame = f
                trail.enter(f, now)
                choose(f, now)
                zoom = z.copy(frame = f)
                setTouch(zoom!!)
            }
        }
    }
    // Lifted: the frame rested on is kept, a tap on the selection clears it where asked.
    if (zoom == null && reselectClears() && landedOnSelected && !moved) {
        select(null)
    } else {
        val kept = trail.rested(now, REST_WINDOW_MS)
        if (kept != null) {
            if (kept != selection()) select(kept)
        } else if (homeBeforeFirst() && selection() != null) {
            select(null)
        }
    }
    setTouch(RailTouch.Idle)
}

/**
 * The ticks on the screen's pixels, by the pixels per frame p: p ≥ 6 a
 * tick half the room (3 dp at most), centered; 3 ≤ p < 6 the room less a
 * pixel; p < 3 a column per pixel, as tall as its tallest frame (never a
 * mean). Frames left out are an amber run in a lane underneath; the
 * selection is marked over all.
 */
private fun DrawScope.drawRail(
    frames: List<RailFrame>,
    selection: Int?,
    offset: Float,
    slot: Float,
    accent: Color,
    ink: Color,
) {
    val count = frames.size
    if (count == 0 || slot <= 0f) return
    val s = density
    val p = slot
    val laneHeight = (LANE_HEIGHT * s).roundToInt().toFloat()
    val laneGap = (LANE_GAP * s).roundToInt().coerceAtLeast(1).toFloat()
    val base = (size.height - laneHeight - laneGap).roundToInt().toFloat()
    fun edge(i: Int) = (offset + slot * i).roundToInt()
    val top = frames.mapNotNull { it.share }.maxOrNull() ?: 0f
    fun tickHeight(frame: RailFrame) = max((heightOf(frame.share, top) * s).roundToInt(), 1).toFloat()
    val first = max(floor(-offset / slot).toInt() - 1, 0)
    val last = min(ceil((size.width - offset) / slot).toInt() + 1, count - 1)
    if (first > last) return
    val plain = ink.copy(alpha = 0.55f)
    val tickWidth: Float
    if (p < 3f) {
        tickWidth = 1f
        val columns = ceil(size.width).toInt() + 1
        val tallest = FloatArray(columns)
        val owner = IntArray(columns) { -1 }
        for (i in first..last) {
            if (frames[i].leftOut) continue
            val a = edge(i)
            val b = max(edge(i + 1), a + 1)
            val h = tickHeight(frames[i])
            for (k in max(a, 0) until min(max(b, 0), columns)) {
                if (h > tallest[k]) {
                    tallest[k] = h
                    owner[k] = i
                }
            }
        }
        for (k in 0 until columns) {
            if (tallest[k] <= 0f) continue
            val legend = frames[owner[k]].legend
            drawRect(legend?.color?.copy(alpha = 0.9f) ?: ink.copy(alpha = 0.5f), Offset(k.toFloat(), base - tallest[k]), Size(1f, tallest[k]))
        }
    } else {
        val wide = p >= 6f
        val least = min((0.5f * p).roundToInt(), floor(3 * s).toInt())
        tickWidth = if (wide) least.toFloat() else max(p - 1, 1f)
        for (i in first..last) {
            if (i == selection || frames[i].leftOut) continue
            val a = edge(i)
            val span = edge(i + 1) - a
            val (k, w) = if (wide) (a + (span - least) / 2) to least else a to max(span - 1, 1)
            val h = tickHeight(frames[i])
            val color = frames[i].legend?.color ?: plain
            if (wide) {
                drawRoundRect(color, Offset(k.toFloat(), base - h), Size(w.toFloat(), h), CornerRadius(min(w / 2f, 1.5f * s)))
            } else {
                drawRect(color, Offset(k.toFloat(), base - h), Size(w.toFloat(), h))
            }
        }
    }
    // The frames left out: their pixels in the lane, a pixel at least.
    for (i in first..last) {
        if (!frames[i].leftOut) continue
        val a = edge(i)
        val b = max(edge(i + 1), a + 1)
        drawRect(LEFT_OUT, Offset(a.toFloat(), base + laneGap), Size((b - a).toFloat(), laneHeight))
    }
    // The frame selected, at its own center, over everything.
    if (selection != null && selection in frames.indices) {
        val center = offset + slot * (selection + 0.5f)
        val frame = frames[selection]
        val h = min(SELECTED_HEIGHT * s, base - 1f)
        val legend = frame.legend
        if (!frame.leftOut && legend != null) {
            // Its own color, ringed: the accent among the legend's would read as one more frame's.
            val w = max(tickWidth, 3 * s) + 4 * s
            drawRoundRect(ink, Offset(center - w / 2, base - h), Size(w, h), CornerRadius(w / 2))
            val inner = w - 4 * s
            drawRoundRect(legend.color, Offset(center - inner / 2, base - h + 2 * s), Size(inner, h - 4 * s), CornerRadius(inner / 2))
        } else {
            val w = max(tickWidth + 1, 2 * s)
            drawRoundRect(accent, Offset(center - w / 2, base - h), Size(w, h), CornerRadius(w / 2))
        }
    }
}

/** Its share against the largest in dp, or mid-range without shares. */
private fun heightOf(share: Float?, top: Float): Float {
    share ?: return (TICK_MIN + TICK_MAX) / 2
    if (top <= 0f) return TICK_MIN
    return TICK_MIN + (TICK_MAX - TICK_MIN) * (share / top).coerceIn(0f, 1f)
}

/** As the rail and the map draw it. */
val LegendColor.color: Color get() = Color(red.toInt(), green.toInt(), blue.toInt())

/** "Frame 18 · IMG_0418.DNG · 14%", without a share "Frame 18 · IMG_0418.DNG", or "… · left out". */
@Composable
private fun loupeText(frame: RailFrame, number: Int): String {
    val name = File(frame.path).name
    if (frame.leftOut) return stringResource(R.string.rail_loupe_left_out, number, name)
    val share = frame.share ?: return stringResource(R.string.rail_loupe, number, name)
    return stringResource(R.string.rail_loupe_share, number, name, percentText(share))
}

/** "14%", "<1%". */
private fun percentText(share: Float): String {
    val format = java.text.NumberFormat.getPercentInstance()
    return if (share > 0f && share < 0.005f) "<" + format.format(0.01) else format.format(share.toDouble())
}

/** "Frame 18 of 46, IMG_0418.DNG, 14%", or "No frame shown". */
@Composable
private fun spokenValue(frames: List<RailFrame>, selection: Int?): String {
    if (selection == null || selection !in frames.indices) return stringResource(R.string.rail_spoken_none)
    val frame = frames[selection]
    val name = File(frame.path).name
    val number = selection + 1
    if (frame.leftOut) return stringResource(R.string.rail_spoken_left_out, number, frames.size, name)
    val share = frame.share ?: return stringResource(R.string.rail_spoken, number, frames.size, name)
    return stringResource(R.string.rail_spoken_share, number, frames.size, name, percentText(share))
}

private val LEFT_OUT = Color(0xFFFF9F0A)

/** The ticks' room, the lane under them included, in dp. */
private const val DRAWN_HEIGHT = 32
private const val TICK_MIN = 4f
private const val TICK_MAX = 18f
private const val SELECTED_HEIGHT = 24f
private const val LANE_HEIGHT = 2f
private const val LANE_GAP = 1f
/** Magnified, a frame's room in dp. */
private const val ZOOM_SLOT = 10
private const val HOLD_SLOP = 3
private const val PAN_EDGE = 20
/** A drag this far before the first tick goes home, in dp. */
private const val HOME_SLACK = 12
private const val HOLD_MS = 350L
private const val PAN_MS = 90L
private const val HAPTIC_GAP_MS = 30L
private const val REST_WINDOW_MS = 90L
private const val LENS_MS = 250
/** Half the loupe's width it is kept in by, in dp. */
private const val LOUPE_HALF = 70
