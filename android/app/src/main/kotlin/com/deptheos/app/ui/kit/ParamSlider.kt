package com.deptheos.app.ui.kit

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.deptheos.app.R
import com.deptheos.app.ui.Edited
import com.deptheos.app.ui.touchHeight
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * How a slider's value lies along its track, 0 to 1: the engine's bend
 * for Adjust's sliders, a log scale for the brush's size, else a line.
 */
internal interface ParamScale {
    val min: Double
    val max: Double
    /** The value's step: TalkBack's, and the ruler's ticks; 0 for none. */
    val step: Double
    fun position(number: Double): Double
    fun number(position: Double): Double

    companion object {
        fun linear(min: Double, max: Double, step: Double = 0.0): ParamScale = Linear(min, max, step)
    }
}

private data class Linear(override val min: Double, override val max: Double, override val step: Double) : ParamScale {
    override fun position(number: Double) = if (max > min) ((number - min) / (max - min)).coerceIn(0.0, 1.0) else 0.0
    override fun number(position: Double) = min + position.coerceIn(0.0, 1.0) * (max - min)
}

/** A slider's look: Material's track, or Adjust's tick ruler. */
internal enum class ParamStyle { Track, Ruler }

/**
 * One setting: its name, its value as `text` words it, and a track or a
 * ruler in `scale`'s positions. A drag calls `onEditing(true)`, then
 * `onChange` as it moves, then `onEditing(false)`, also when the slider
 * goes mid-drag. A double tap on the name (or the ruler) resets it; a tap
 * on the value types one (`onType` gets the text). TalkBack reads one
 * element: the value, steps of `scale.step`, Reset and Type Value.
 *
 * The ruler's ticks lie evenly along the track, the one nearest
 * `neutral` exactly on it. It moves with the finger, a tick at a time;
 * pulled up, it moves a quarter as fast ("Fine").
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ParamSlider(
    label: String,
    value: Double,
    text: String,
    scale: ParamScale,
    onChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
    style: ParamStyle = ParamStyle.Track,
    /** Where the fill starts and the ruler's neutral tick; null fills from the low end. */
    neutral: Double? = null,
    /** At its start: the value drawn dimmer. */
    isDefault: Boolean = false,
    /** A dot beside the name, for a change since a base. */
    edited: Boolean = false,
    /** Moving it changes nothing now: drawn dimmed. */
    inert: Boolean = false,
    enabled: Boolean = true,
    /** A tick on the track at another value (the render shown's). */
    mark: Double? = null,
    /** Color gradient stops `(fraction 0..1, Color)` drawn across the horizontal track, when set. */
    trackGradient: List<Pair<Float, Color>>? = null,
    /** What each end does, under the track. */
    ends: Pair<String, String>? = null,
    onEditing: (Boolean) -> Unit = {},
    onReset: (() -> Unit)? = null,
    onType: ((String) -> Unit)? = null,
    /** Typing is dropped when this changes (the render it was for). */
    typeKey: Any? = null,
) {
    val view = LocalView.current
    val editing by rememberUpdatedState(onEditing)
    var dragging by remember(label) { mutableStateOf(false) }
    var fine by remember(label) { mutableStateOf(false) }
    DisposableEffect(label) {
        onDispose {
            if (dragging) {
                dragging = false
                editing(false)
            }
        }
    }
    var typing by remember(label, typeKey) { mutableStateOf(false) }
    if (typing && onType != null) {
        TypeValueDialog(
            label,
            text,
            onSet = {
                // Once, and not after Cancel: both can come before the dialog goes.
                if (typing) {
                    typing = false
                    onType(it)
                }
            },
            onCancel = { typing = false },
        )
    }
    val resetNow by rememberUpdatedState(onReset)
    val reset: (() -> Unit)? = if (onReset == null) {
        null
    } else {
        remember(view) {
            {
                resetNow?.invoke()
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            }
        }
    }
    val resetWord = stringResource(R.string.kit_reset)
    val typeWord = stringResource(R.string.kit_type_value)
    val editedWord = stringResource(R.string.kit_edited)
    val steps = if (scale.step > 0) ((scale.max - scale.min) / scale.step).roundToInt() - 1 else 0
    Column(
        modifier.alpha(if (inert) 0.5f else 1f).clearAndSetSemantics {
            contentDescription = label
            stateDescription = if (edited) "$text, $editedWord" else text
            progressBarRangeInfo = ProgressBarRangeInfo(
                value.toFloat().coerceIn(scale.min.toFloat(), scale.max.toFloat()),
                scale.min.toFloat()..scale.max.toFloat(),
                steps.coerceAtLeast(0),
            )
            if (enabled) {
                setProgress { target ->
                    var to = target.toDouble()
                    if (scale.step > 0) to = scale.min + ((to - scale.min) / scale.step).roundToInt() * scale.step
                    editing(true)
                    onChange(to.coerceIn(scale.min, scale.max))
                    editing(false)
                    true
                }
                customActions = listOfNotNull(
                    onType?.let { CustomAccessibilityAction(typeWord) { typing = true; true } },
                    reset?.let { CustomAccessibilityAction(resetWord) { it(); true } },
                )
            } else {
                disabled()
            }
        },
    ) {
        Row(Modifier.zIndex(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                Modifier.pointerInput(reset, enabled) {
                    if (enabled && reset != null) detectTapGestures(onDoubleTap = { reset() })
                },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
            )
            if (edited) Box(Modifier.padding(start = 6.dp).size(6.dp).background(Edited, CircleShape))
            Spacer(Modifier.weight(1f))
            if (fine) {
                Text(
                    stringResource(R.string.kit_fine),
                    Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text,
                Modifier
                    .then(if (onType != null) Modifier.clickable(enabled = enabled) { typing = true } else Modifier)
                    .padding(start = 24.dp),
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = if (isDefault) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
        when (style) {
            ParamStyle.Track -> Track(
                scale, value, neutral, mark, trackGradient, enabled, dragging,
                onDragging = { now ->
                    if (now != dragging) {
                        dragging = now
                        editing(now)
                    }
                },
                onChange = onChange,
            )
            ParamStyle.Ruler -> Ruler(
                scale, value, neutral, enabled,
                onDragging = { now ->
                    if (!now) fine = false
                    if (now != dragging) {
                        dragging = now
                        editing(now)
                    }
                },
                onFine = { fine = it },
                onChange = onChange,
                onReset = reset,
            )
        }
        if (ends != null) {
            Row {
                val small = MaterialTheme.typography.labelSmall
                val color = MaterialTheme.colorScheme.onSurfaceVariant
                Text(ends.first, Modifier.weight(1f), style = small, color = color)
                Text(ends.second, style = small, color = color)
            }
        }
    }
}

/** Material's slider over positions 0 to 1, filled from `neutral`'s or drawn with `trackGradient`. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Track(
    scale: ParamScale,
    value: Double,
    neutral: Double?,
    mark: Double?,
    trackGradient: List<Pair<Float, Color>>?,
    enabled: Boolean,
    dragging: Boolean,
    onDragging: (Boolean) -> Unit,
    onChange: (Double) -> Unit,
) {
    // The thumb follows the finger while dragging, not the caller; else the value.
    val position = scale.position(value).toFloat()
    val zero = neutral?.let { scale.position(it).toFloat() } ?: 0f
    val marked = mark?.let { scale.position(it).toFloat() }?.takeIf { abs(it - position) > 0.0001f }
    val track = remember { SliderState(position) }
    SideEffect { if (!dragging) track.value = position }
    Slider(
        track,
        onValueChange = { p ->
            onDragging(true)
            track.value = p
            onChange(scale.number(p.toDouble()))
        },
        onValueChangeFinished = { onDragging(false) },
        enabled = enabled,
        // Touched 48 dp tall; the name above, drawn over it, keeps its own taps.
        modifier = Modifier.touchHeight(32.dp),
        track = { state ->
            // Laid out between the thumb's ends, so its width is the range's.
            BoxWithConstraints(contentAlignment = Alignment.CenterStart) {
                when {
                    trackGradient != null -> ColoredTrack(state, zero, trackGradient, enabled)
                    zero > 0.001f -> NeutralTrack(state, zero, enabled)
                    else -> SliderDefaults.Track(state, enabled = enabled)
                }
                if (marked != null) {
                    // Not the edited color: it marks the render shown.
                    Box(
                        Modifier
                            .offset(x = maxWidth * marked - 1.dp)
                            .width(2.dp)
                            .height(12.dp)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant),
                    )
                }
            }
        },
    )
}

/**
 * A muted opponent-color track for White Balance (`Temperature` and `Tint`),
 * sharing `NeutralTrack`'s Material 3 segmented pill geometry and thumb gap
 * with a neutral detent dot at `neutral`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ColoredTrack(
    state: SliderState,
    neutral: Float,
    stops: List<Pair<Float, Color>>,
    enabled: Boolean,
) {
    val alpha = if (enabled) 1f else 0.38f
    Canvas(Modifier.fillMaxWidth().height(TRACK_HEIGHT)) {
        val w = size.width
        val h = size.height
        val outer = CornerRadius(h / 2)
        val inner = CornerRadius(TRACK_INSIDE_CORNER.toPx())
        val gap = THUMB_GAP.toPx()
        val thumb = state.coercedValueAsFraction * w
        val brush = Brush.horizontalGradient(
            colorStops = stops.map { (pos, color) -> pos to color.copy(alpha = color.alpha * alpha) }.toTypedArray(),
            startX = 0f,
            endX = w,
        )
        fun segment(from: Float, to: Float, left: CornerRadius, right: CornerRadius) {
            if (to - from <= 0f) return
            val path = Path().apply {
                addRoundRect(
                    RoundRect(
                        from, 0f, to, h,
                        topLeftCornerRadius = left, topRightCornerRadius = right,
                        bottomRightCornerRadius = right, bottomLeftCornerRadius = left,
                    ),
                )
            }
            drawPath(path, brush)
            drawPath(path, Color.White.copy(alpha = 0.14f * alpha), style = Stroke(width = 1.dp.toPx()))
        }
        segment(0f, thumb - gap, outer, inner)
        segment(thumb + gap, w, inner, outer)
        if (neutral in 0.001f..0.999f) {
            val zeroX = neutral * w
            val dot = TICK_SIZE.toPx() / 2
            if (abs(zeroX - thumb) > gap + dot) {
                drawCircle(Color.White.copy(alpha = 0.72f * alpha), dot, Offset(zeroX, h / 2))
            }
        }
    }
}

/**
 * A track filled from `neutral` (a 0..1 position) to the thumb, with a
 * tick at neutral, so an untouched slider shows no fill and an edit shows
 * its direction and size. Drawn as Material's track is: rounded ends, a
 * gap either side of the thumb.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NeutralTrack(state: SliderState, neutral: Float, enabled: Boolean) {
    val colors = SliderDefaults.colors()
    val active = if (enabled) colors.activeTrackColor else colors.disabledActiveTrackColor
    val inactive = if (enabled) colors.inactiveTrackColor else colors.disabledInactiveTrackColor
    val tick = if (enabled) colors.activeTickColor else colors.disabledActiveTickColor
    Canvas(Modifier.fillMaxWidth().height(TRACK_HEIGHT)) {
        val w = size.width
        val h = size.height
        val outer = CornerRadius(h / 2)
        val inner = CornerRadius(TRACK_INSIDE_CORNER.toPx())
        val gap = THUMB_GAP.toPx()
        val thumb = state.coercedValueAsFraction * w
        val zero = neutral * w
        fun segment(from: Float, to: Float, color: Color, left: CornerRadius, right: CornerRadius) {
            if (to - from <= 0f) return
            val path = Path().apply {
                addRoundRect(RoundRect(from, 0f, to, h, topLeftCornerRadius = left, topRightCornerRadius = right, bottomRightCornerRadius = right, bottomLeftCornerRadius = left))
            }
            drawPath(path, color)
        }
        segment(0f, thumb - gap, inactive, outer, inner)
        segment(thumb + gap, w, inactive, inner, outer)
        if (thumb > zero) segment(zero, thumb - gap, active, inner, inner) else segment(thumb + gap, zero, active, inner, inner)
        // The tick, where the fill starts, unless the thumb's gap covers it.
        val dot = TICK_SIZE.toPx() / 2
        if (abs(zero - thumb) > gap + dot) drawCircle(tick, dot, Offset(zero, h / 2))
    }
}

private val TRACK_HEIGHT = 16.dp
private val TRACK_INSIDE_CORNER = 2.dp
/** Material's gap of 6 dp beside the thumb, plus half its 4 dp width. */
private val THUMB_GAP = 8.dp
private val TICK_SIZE = 4.dp

/**
 * The tick ruler: a needle in the middle, the ticks moving under it 1:1
 * with the finger, a tick at a time. A detent per tick, a firmer one at
 * neutral, a crisp one at either end.
 */
@Composable
private fun Ruler(
    scale: ParamScale,
    value: Double,
    neutral: Double?,
    enabled: Boolean,
    onDragging: (Boolean) -> Unit,
    onFine: (Boolean) -> Unit,
    onChange: (Double) -> Unit,
    onReset: (() -> Unit)?,
) {
    val view = LocalView.current
    val ticks = rulerTicks(scale)
    val neutralAt = neutral?.let { scale.position(it) }
    val origin = neutralAt?.let { (it * ticks).roundToInt() }
    val valueAt by rememberUpdatedState { tick: Int ->
        if (tick == origin && neutral != null) neutral else scale.number(tick.toDouble() / ticks)
    }
    // Where the needle is, in ticks: the tick a drag is on, else the value's place.
    var held by remember(ticks) { mutableStateOf<Int?>(null) }
    val at = held?.toDouble()
        ?: if (origin != null && value == neutral) origin.toDouble() else scale.position(value) * ticks
    val now by rememberUpdatedState(at)
    val change by rememberUpdatedState(onChange)
    val dragging by rememberUpdatedState(onDragging)
    val fineNow by rememberUpdatedState(onFine)
    val accent = MaterialTheme.colorScheme.primary
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(RULER_HEIGHT)
            .pointerInput(onReset, enabled) {
                if (enabled && onReset != null) detectTapGestures(onDoubleTap = { onReset() })
            }
            .pointerInput(enabled, ticks, origin) {
                if (!enabled) return@pointerInput
                val gap = TICK_GAP.toPx()
                val fineOn = FINE_ON.toPx()
                val fineOff = FINE_OFF.toPx()
                var raw = 0.0
                var last = 0
                var edge = false
                var up = 0f
                var fine = false
                var active = false
                fun end() {
                    active = false
                    held = null
                    fine = false
                    dragging(false)
                }
                // A restart mid-drag (the slider turned off) ends the drag too, so its change is committed.
                try {
                    detectDragGestures(
                        onDragStart = {
                            active = true
                            raw = now
                            last = raw.roundToInt()
                            edge = last == 0 || last == ticks
                            up = 0f
                            fine = false
                            dragging(true)
                        },
                        onDragEnd = { end() },
                        onDragCancel = { end() },
                    ) { pointer, amount ->
                        pointer.consume()
                        up -= amount.y
                        val was = fine
                        if (!fine && up > fineOn) fine = true else if (fine && up < fineOff) fine = false
                        if (fine != was) {
                            fineNow(fine)
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        raw = (raw - amount.x / gap * (if (fine) FINE_RATE else 1.0)).coerceIn(0.0, ticks.toDouble())
                        val next = raw.roundToInt()
                        if (next != last) {
                            val atEdge = next == 0 || next == ticks
                            view.performHapticFeedback(
                                when {
                                    next == origin -> HapticFeedbackConstants.CONFIRM
                                    atEdge && !edge -> EDGE_FEEDBACK
                                    else -> HapticFeedbackConstants.CLOCK_TICK
                                },
                            )
                            held = next
                            change(valueAt(next))
                            edge = atEdge
                            last = next
                        }
                    }
                } finally {
                    if (active) end()
                }
            },
    ) {
        val gap = TICK_GAP.toPx()
        val middle = size.width / 2
        val reach = ceil(middle / gap).toInt() + 1
        val low = maxOf(0, floor(at).toInt() - reach)
        val high = minOf(ticks, ceil(at).toInt() + reach)
        val line = 1.5.dp.toPx()
        for (tick in low..high) {
            val x = middle + ((tick - at) * gap).toFloat()
            val isOrigin = tick == origin
            val isMajor = (tick - (origin ?: 0)) % 10 == 0
            val tall = (if (isOrigin) 20 else if (isMajor) 14 else 8).dp.toPx()
            val fade = 1 - minOf(abs(x - middle) / middle, 1f)
            val color = if (isOrigin) accent else Color.White.copy(alpha = (if (isMajor) 0.28f else 0.16f) + 0.55f * fade)
            drawRoundRect(color, Offset(x - line / 2, (size.height - tall) / 2), Size(line, tall), CornerRadius(line / 2))
        }
        val needle = 2.dp.toPx()
        drawRoundRect(Color.White, Offset(middle - needle / 2, 0f), Size(needle, size.height), CornerRadius(needle / 2))
    }
}

/** The ruler's ticks across the range: one a step, at most 200. */
private fun rulerTicks(scale: ParamScale): Int {
    val steps = if (scale.step > 0) ((scale.max - scale.min) / scale.step).roundToInt() else MAX_TICKS
    return steps.coerceIn(1, MAX_TICKS)
}

private const val MAX_TICKS = 200
private val RULER_HEIGHT = 40.dp
/** Between a tick and the next. */
private val TICK_GAP = 7.dp
/** Pulled up this far, the ruler moves slowly; back under the lower, at speed again. */
private val FINE_ON = 56.dp
private val FINE_OFF = 42.dp
private const val FINE_RATE = 0.25

/** Either end of the ruler: a crisp bump. */
private val EDGE_FEEDBACK =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
    } else {
        HapticFeedbackConstants.CONTEXT_CLICK
    }

/** Types a slider's value: the one it has, all selected. Left as it was, it sets nothing. */
@Composable
internal fun TypeValueDialog(label: String, shown: String, onSet: (String) -> Unit, onCancel: () -> Unit) {
    var typed by remember { mutableStateOf(TextFieldValue(shown, TextRange(0, shown.length))) }
    // As it opened: the value may move behind the dialog.
    val opened = remember { shown }
    val focus = remember { FocusRequester() }
    val set = { if (typed.text == opened) onCancel() else onSet(typed.text) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(label) },
        text = {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = label },
                singleLine = true,
                // Number keyboards may have no minus, or only one decimal separator.
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { set() }),
            )
        },
        confirmButton = { TextButton(onClick = set) { Text(stringResource(R.string.kit_type_value_set)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}
