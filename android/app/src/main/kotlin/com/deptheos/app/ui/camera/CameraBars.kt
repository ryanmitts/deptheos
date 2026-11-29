package com.deptheos.app.ui.camera

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.camera.CameraChoices
import com.deptheos.app.camera.CaptureMode
import com.deptheos.app.camera.Exposure
import com.deptheos.app.camera.LiveStackShown
import com.deptheos.app.camera.PhotoFormat
import com.deptheos.app.camera.PhotoResolution
import com.deptheos.app.camera.SessionState
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.BracketEnd
import com.deptheos.app.model.CameraModel
import com.deptheos.app.model.CameraPhase
import com.deptheos.app.model.LiveStack
import com.deptheos.app.model.Metering
import com.deptheos.app.model.Method
import com.deptheos.app.model.closeCamera
import com.deptheos.app.ui.TouchTarget
import kotlin.math.roundToInt

// The camera screen's bars: the top bar, the bottom bar and the bracket's controls, as iOS's.

private val glass = Color.Black.copy(alpha = 0.45f)
private val red = Color(0xFFE53935)
private val yellow = Color(0xFFFFC400)

/** A dark round button over the picture, tinted while what it switches is on. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GlassButton(
    icon: Int,
    label: String,
    state: String? = null,
    tint: Color? = null,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val press = remember { MutableInteractionSource() }
    TouchTarget(
        Modifier
            .combinedClickable(press, indication = null, enabled = enabled, onClick = onClick, onLongClick = onLongClick)
            .semantics {
                contentDescription = label
                role = Role.Button
                state?.let { stateDescription = it }
            },
    ) {
        Box(
            Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(tint?.copy(alpha = 0.55f) ?: glass)
                .alpha(if (enabled) 1f else 0.4f)
                .indication(press, LocalIndication.current),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), contentDescription = null, tint = if (tint != null) Color.White else Color.White.copy(alpha = 0.8f))
        }
    }
}

/** A capsule over the picture. */
@Composable
private fun Pill(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(50)).background(glass).padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** A menu item with its check where chosen. */
@Composable
private fun Choice(text: String, chosen: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text) },
        trailingIcon = if (chosen) {
            { Icon(painterResource(R.drawable.ic_check), contentDescription = null) }
        } else {
            null
        },
        onClick = onClick,
    )
}

/** A menu's heading. */
@Composable
private fun Heading(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun CloseButton(model: AppModel, camera: CameraModel) {
    GlassButton(R.drawable.ic_close, stringResource(R.string.camera_close), enabled = !camera.phase.isBusy) { model.closeCamera() }
}

/**
 * Close, exposure, focus peaking and the light; the status has the line
 * under them to itself. `status`: false where `StatusLines` shows over
 * the picture instead.
 */
@Composable
internal fun TopBar(model: AppModel, camera: CameraModel, status: Boolean = true) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            CloseButton(model, camera)
            Spacer(Modifier.weight(1f))
            ExposureMenu(camera)
            val on = camera.choices.peaking
            GlassButton(
                R.drawable.ic_peaking, stringResource(R.string.camera_peaking),
                state = stringResource(if (on) R.string.camera_on else R.string.camera_off),
                tint = if (on) red else null,
            ) { camera.setPeaking(!on) }
            if (camera.controller.unit?.hasTorch == true) TorchButton(camera)
        }
        if (status) StatusLines(camera)
    }
}

/** The status, and under it the exposure while the camera is ready. */
@Composable
internal fun StatusLines(camera: CameraModel, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StatusPill(camera)
        val exposure = camera.controller.exposure
        if (camera.phase == CameraPhase.Ready && camera.controller.session is SessionState.Running && exposure != null) {
            ExposureReadout(camera, exposure)
        }
    }
}

/** A tap turns it on or off; held, how bright, where the camera can say. */
@Composable
private fun TorchButton(camera: CameraModel) {
    var open by remember { mutableStateOf(false) }
    val levels = (camera.controller.unit?.torchLevels ?: 1) > 1
    Box {
        GlassButton(
            if (camera.torchOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off,
            stringResource(R.string.camera_light),
            state = stringResource(if (camera.torchOn) R.string.camera_on else R.string.camera_off),
            tint = if (camera.torchOn) yellow else null,
            enabled = !camera.phase.isBusy,
            onLongClick = if (levels) ({ open = true }) else null,
        ) { camera.setTorch(!camera.torchOn) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Heading(stringResource(R.string.camera_brightness))
            for (level in CameraChoices.TORCH_LEVELS) {
                Choice(stringResource(R.string.camera_percent, (level * 100).roundToInt()), camera.choices.torchLevel == level) {
                    open = false
                    camera.setTorchLevel(level)
                }
            }
        }
    }
}

/** Exposure compensation, and back to metering the whole picture. */
@Composable
private fun ExposureMenu(camera: CameraModel) {
    var open by remember { mutableStateOf(false) }
    val active = camera.bias != 0.0 || camera.metering != Metering.Whole
    val range = camera.controller.unit?.biasRange ?: 0.0..0.0
    Box {
        GlassButton(
            R.drawable.ic_exposure, stringResource(R.string.camera_exposure),
            state = biasLabel(camera.bias),
            tint = if (active) yellow else null,
            enabled = !camera.phase.isBusy,
        ) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Heading(stringResource(R.string.camera_exposure))
            for (bias in CameraChoices.BIASES.filter { it in range }) {
                Choice(biasLabel(bias), camera.bias == bias) {
                    open = false
                    camera.setBias(bias)
                }
            }
            if (camera.metering != Metering.Whole) {
                HorizontalDivider()
                DropdownMenuItem(text = { Text(stringResource(R.string.camera_meter_whole)) }, onClick = {
                    open = false
                    camera.meter(Metering.Whole, null)
                })
            }
        }
    }
}

@Composable
private fun biasLabel(bias: Double): String {
    val amount = when {
        bias == 0.0 -> "0"
        bias == bias.roundToInt().toDouble() -> (if (bias > 0) "+" else "−") + kotlin.math.abs(bias.roundToInt())
        else -> (if (bias > 0) "+" else "−") + "%.1f".format(kotlin.math.abs(bias))
    }
    return stringResource(R.string.camera_bias, amount)
}

/** A sweep, taken by hand, warns of a shutter slow enough to blur. */
@Composable
private fun ExposureReadout(camera: CameraModel, exposure: Exposure) {
    val slow = camera.choices.mode == CaptureMode.SWEEP && exposure.duration > 1.0 / 30
    val label = stringResource(if (slow) R.string.camera_slow_shutter else R.string.camera_exposure)
    Pill(Modifier.semantics { contentDescription = label }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (slow) Icon(painterResource(R.drawable.ic_warning), contentDescription = null, Modifier.size(14.dp), tint = yellow)
            Text(
                stringResource(R.string.camera_exposure_readout, shutterLabel(exposure.duration), exposure.iso),
                style = MaterialTheme.typography.labelMedium,
                color = if (slow) yellow else Color.White,
            )
        }
    }
}

/** As photographers write it: a fraction under a second. */
private fun shutterLabel(seconds: Double): String =
    if (seconds > 0 && seconds < 1) "1/${(1 / seconds).roundToInt()}" else "%.1f".format(seconds).removeSuffix(".0")

/** Ready, on a camera with more than one lens, it is the lens menu. */
@Composable
private fun StatusPill(camera: CameraModel) {
    val text = status(camera)
    val lenses = camera.controller.lenses
    if (camera.phase == CameraPhase.Ready && lenses.size > 1) {
        var open by remember { mutableStateOf(false) }
        Box {
            val press = remember { MutableInteractionSource() }
            TouchTarget(Modifier.clickable(press, indication = null) { open = true }.semantics { contentDescription = text }) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(glass)
                        .indication(press, LocalIndication.current)
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                        .clearAndSetSemantics {},
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(text, color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(painterResource(R.drawable.ic_unfold_more), contentDescription = null, Modifier.size(14.dp), tint = Color.White.copy(alpha = 0.6f))
                    }
                }
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                Heading(stringResource(R.string.camera_lens))
                for (lens in lenses) {
                    Choice(lens.lens.label, lens === camera.controller.unit) {
                        open = false
                        camera.setLens(lens.lens.id)
                    }
                }
            }
        }
    } else {
        // A live region: TalkBack says a burst's progress and a cancel as they come.
        Pill(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(text, color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableSimple(onClick: () -> Unit): Modifier = this.combinedClickable(onClick = onClick)

/** For the status pill: the lens's magnification, "macro" after it for the macro lens. */
@Composable
private fun lensLabel(camera: CameraModel): String {
    val unit = camera.controller.unit ?: return "1×"
    return if (unit.macro) stringResource(R.string.camera_lens_macro, unit.lens.label) else unit.lens.label
}

@Composable
private fun status(camera: CameraModel): String {
    val session = camera.controller.session
    val bracket = camera.choices.mode == CaptureMode.BRACKET
    return when (val phase = camera.phase) {
        CameraPhase.Starting, CameraPhase.Opening, CameraPhase.Closed -> stringResource(R.string.camera_status_starting)
        CameraPhase.Ready, is CameraPhase.Declined -> when {
            session == SessionState.Failed -> stringResource(R.string.camera_status_stopped)
            session.hint != null -> stringResource(R.string.camera_status_paused)
            else -> {
                val mm = camera.controller.unit?.minimumFocusMillimeters
                if (mm != null) stringResource(R.string.camera_status_focus, lensLabel(camera), mm) else lensLabel(camera)
            }
        }
        is CameraPhase.Counting -> stringResource(R.string.camera_status_hold)
        CameraPhase.Canceling -> stringResource(R.string.camera_status_canceling)
        is CameraPhase.Partial -> if (phase.planned != null) {
            stringResource(R.string.camera_status_of, phase.taken, phase.planned)
        } else {
            pluralStringResource(R.plurals.camera_frames_count, phase.taken, phase.taken)
        }
        is CameraPhase.Kept -> pluralStringResource(R.plurals.camera_frames_count, phase.frames, phase.frames)
        is CameraPhase.Capturing -> when {
            bracket -> stringResource(R.string.camera_status_of, phase.frames, camera.choices.bracketPositions.size)
            phase.frames == 0 -> stringResource(R.string.camera_status_no_frames)
            else -> pluralStringResource(R.plurals.camera_frames_count, phase.frames, phase.frames)
        }
        is CameraPhase.Saving -> when (val live = camera.live?.state) {
            is LiveStack.State.Stacking -> stringResource(R.string.camera_status_stacking, live.taken, phase.frames)
            LiveStack.State.Finishing, LiveStack.State.Ended -> stringResource(R.string.camera_status_finishing)
            null -> pluralStringResource(R.plurals.camera_status_saving, phase.frames, phase.frames)
        }
        CameraPhase.Denied, is CameraPhase.Failed -> stringResource(R.string.camera_status_unavailable)
    }
}

/** The step, the hint, the mode and stack menu, then the shutter. */
@Composable
internal fun BottomBar(camera: CameraModel, shutter: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StepAndHint(camera)
        Row(
            Modifier.alpha(if (camera.phase.isBusy) 0.4f else 1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModePicker(camera)
            StackMenu(camera)
        }
        shutter()
    }
}

/** The same for a narrow column: mode and stack menu stacked beside the shutter. */
@Composable
internal fun ColumnControls(camera: CameraModel, shutter: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StepAndHint(camera)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier.weight(1f).alpha(if (camera.phase.isBusy) 0.4f else 1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ModePicker(camera)
                StackMenu(camera)
            }
            shutter()
        }
    }
}

@Composable
private fun StepAndHint(camera: CameraModel) {
    if (camera.choices.mode == CaptureMode.BRACKET && camera.controller.canBracket) BracketControls(camera)
    val shows = when (camera.phase) {
        CameraPhase.Ready, is CameraPhase.Counting -> true
        is CameraPhase.Capturing -> camera.choices.mode == CaptureMode.BRACKET
        else -> false
    }
    Pill(Modifier.alpha(if (shows) 1f else 0f)) {
        Text(hint(camera), color = Color.White, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
}

@Composable
private fun hint(camera: CameraModel): String {
    camera.controller.session.hint?.let { return stringResource(it) }
    if (camera.phase is CameraPhase.Counting || camera.phase is CameraPhase.Capturing) return stringResource(R.string.camera_hint_cancel)
    when (camera.previewing) {
        BracketEnd.FIRST -> return stringResource(R.string.camera_hint_first)
        BracketEnd.LAST -> return stringResource(R.string.camera_hint_last)
        null -> Unit
    }
    return when {
        camera.choices.mode == CaptureMode.SWEEP -> stringResource(R.string.camera_hint_sweep)
        !camera.controller.canBracket -> stringResource(R.string.camera_hint_no_bracket)
        else -> stringResource(R.string.camera_hint_bracket)
    }
}

@Composable
private fun ModePicker(camera: CameraModel) {
    val label = stringResource(R.string.camera_mode)
    SingleChoiceSegmentedButtonRow(Modifier.widthIn(max = 240.dp).semantics { contentDescription = label }) {
        CaptureMode.entries.forEachIndexed { i, mode ->
            SegmentedButton(
                selected = camera.choices.mode == mode,
                onClick = { camera.setMode(mode) },
                enabled = !camera.phase.isBusy,
                shape = SegmentedButtonDefaults.itemShape(i, CaptureMode.entries.size),
                icon = {},
            ) { Text(stringResource(mode.label), maxLines = 1) }
        }
    }
}

/** A sweep's rate, the photo format and size, and the method. */
@Composable
private fun StackMenu(camera: CameraModel) {
    var open by remember { mutableStateOf(false) }
    val unit = camera.controller.unit
    val format = camera.shownFormat
    val shownMp = unit?.resolutions(format)?.get(camera.shownResolution)?.let { megapixels(it) } ?: 12
    val size = if (format == PhotoFormat.JPEG) {
        stringResource(R.string.camera_size_mp, shownMp)
    } else {
        stringResource(R.string.camera_size_format, shownMp, stringResource(format.label))
    }
    val method = Method.valueOf(camera.choices.method)
    Box {
        Box(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(glass)
                .combinedClickableSimple { if (!camera.phase.isBusy) open = true }
                .heightIn(min = 40.dp)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(
                    R.string.camera_stack_label,
                    size,
                    stringResource(methodLabel(method)).let { if (camera.choices.stacksLive) stringResource(R.string.camera_stack_live, it) else it },
                ),
                color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (camera.choices.mode == CaptureMode.SWEEP) {
                Heading(stringResource(R.string.camera_burst_rate))
                // Only the rates a sweep can take as it is set now.
                for (rate in camera.offeredRates) {
                    Choice(if (rate == 0) stringResource(R.string.camera_rate_max) else stringResource(R.string.camera_rate, rate), (camera.sweepRate ?: 0) == rate) {
                        open = false
                        camera.setFramesPerSecond(rate)
                    }
                }
                HorizontalDivider()
            }
            val formats = unit?.formats.orEmpty()
            if (formats.size > 1) {
                Heading(stringResource(R.string.camera_format))
                for (f in formats) {
                    Choice(stringResource(f.label), format == f) {
                        open = false
                        camera.setFormat(f)
                    }
                }
                HorizontalDivider()
            }
            val sizes = unit?.resolutions(format).orEmpty()
            if (sizes.size > 1) {
                Heading(stringResource(R.string.camera_photo_size))
                for ((resolution, s) in sizes.toSortedMap(compareBy<PhotoResolution> { it.stored })) {
                    val mp = megapixels(s)
                    Choice(stringResource(R.string.camera_size_mp, mp), camera.shownResolution == resolution) {
                        open = false
                        camera.setResolution(resolution)
                    }
                }
                HorizontalDivider()
            }
            Heading(stringResource(R.string.camera_stack_with))
            for (m in Method.entries) {
                Choice(stringResource(methodLabel(m)), method == m) {
                    open = false
                    camera.setMethod(m)
                }
            }
            if (method == Method.PYRAMID) {
                HorizontalDivider()
                Choice(stringResource(R.string.camera_live_stack), camera.choices.liveStack) {
                    open = false
                    camera.setLiveStack(!camera.choices.liveStack)
                }
                if (camera.choices.liveStack) {
                    Heading(stringResource(R.string.camera_live_shown))
                    for (shown in LiveStackShown.entries) {
                        Choice(stringResource(shown.label), camera.choices.liveStackShown == shown) {
                            open = false
                            camera.setLiveStackShown(shown)
                        }
                    }
                }
            }
        }
    }
}

/** Whole megapixels, rounded down as cameras are named: 4096×3072 is 12 MP. */
private fun megapixels(size: android.util.Size): Int = (size.width.toLong() * size.height / 1_000_000).toInt()

private fun methodLabel(method: Method): Int = when (method) {
    Method.PYRAMID -> R.string.method_pyramid
    Method.DEPTH -> R.string.method_depth
    Method.WAVELET -> R.string.method_wavelet
}

private fun percent(value: Float): String {
    val p = value * 100
    return if (p == p.roundToInt().toFloat()) "${p.roundToInt()}%" else "%.2f".format(p).trimEnd('0').trimEnd('.') + "%"
}

/** Frames and delay, then first and step, each slider showing its bracket end through the lens (and the peaking) while dragged. */
@Composable
private fun BracketControls(camera: CameraModel) {
    val busy = camera.phase.isBusy
    val c = camera.choices
    val positions = c.bracketPositions
    Column(
        Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(glass)
            .alpha(if (busy) 0.4f else 1f)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var frames by remember { mutableStateOf(false) }
            Box {
                val press = remember { MutableInteractionSource() }
                val framesText = pluralStringResource(R.plurals.camera_bracket_frames, positions.size, positions.size)
                TouchTarget(Modifier.clickable(press, indication = null) { if (!busy) frames = true }.semantics { contentDescription = framesText }) {
                    Box(
                        Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f))
                            .indication(press, LocalIndication.current)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .clearAndSetSemantics {},
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(framesText, color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            Icon(painterResource(R.drawable.ic_unfold_more), contentDescription = null, Modifier.size(12.dp), tint = Color.White.copy(alpha = 0.6f))
                        }
                    }
                }
                DropdownMenu(expanded = frames, onDismissRequest = { frames = false }) {
                    Heading(stringResource(R.string.camera_frames_menu))
                    for (count in CameraChoices.BRACKET_COUNTS) {
                        Choice(pluralStringResource(R.plurals.camera_bracket_frames, count, count), c.bracketFrames == count) {
                            frames = false
                            camera.setBracketFrames(count)
                        }
                    }
                }
            }
            var delay by remember { mutableStateOf(false) }
            val delayText = if (c.bracketDelay == 0) {
                stringResource(R.string.camera_no_delay)
            } else {
                pluralStringResource(R.plurals.camera_delay_seconds, c.bracketDelay, c.bracketDelay)
            }
            val delayLabel = stringResource(R.string.camera_delay)
            Box {
                val press = remember { MutableInteractionSource() }
                TouchTarget(
                    Modifier.clickable(press, indication = null) { if (!busy) delay = true }.semantics {
                        contentDescription = delayLabel
                        stateDescription = delayText
                    },
                ) {
                    Box(
                        Modifier
                            .height(28.dp)
                            .widthIn(min = 30.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (c.bracketDelay > 0) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.12f))
                            .indication(press, LocalIndication.current)
                            .padding(horizontal = 6.dp)
                            .clearAndSetSemantics {},
                        contentAlignment = Alignment.Center,
                    ) {
                        if (c.bracketDelay == 0) {
                            Icon(painterResource(R.drawable.ic_timer), contentDescription = null, Modifier.size(16.dp), tint = Color.White.copy(alpha = 0.75f))
                        } else {
                            Text("${c.bracketDelay}", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                DropdownMenu(expanded = delay, onDismissRequest = { delay = false }) {
                    Heading(delayLabel)
                    for (seconds in CameraChoices.DELAYS) {
                        val text = if (seconds == 0) {
                            stringResource(R.string.camera_no_delay)
                        } else {
                            pluralStringResource(R.plurals.camera_delay_seconds, seconds, seconds)
                        }
                        Choice(text, c.bracketDelay == seconds) {
                            delay = false
                            camera.setBracketDelay(seconds)
                        }
                    }
                }
            }
            Text(
                stringResource(R.string.camera_focus_range, percent(positions.first()), percent(positions.last())),
                Modifier.weight(1f),
                color = Color.White, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End,
            )
        }
        BracketSlider(
            stringResource(R.string.camera_first), stringResource(R.string.camera_first_a11y), percent(c.bracketNear),
            c.bracketNear, 0f..CameraChoices.NEAR_MAX, steps = 89, enabled = !busy,
            onChange = {
                if (camera.previewing == null) camera.preview(BracketEnd.FIRST)
                camera.setBracketNear((it * 100).roundToInt() / 100f)
            },
            onDone = { camera.preview(null) },
        )
        BracketSlider(
            stringResource(R.string.camera_step), stringResource(R.string.camera_step_a11y), percent(c.bracketStep),
            c.bracketStep, CameraChoices.STEP_MIN..CameraChoices.STEP_MAX, steps = 18, enabled = !busy,
            onChange = {
                if (camera.previewing == null) camera.preview(BracketEnd.LAST)
                camera.setBracketStep((it / CameraChoices.STEP_MIN).roundToInt() * CameraChoices.STEP_MIN)
            },
            onDone = { camera.preview(null) },
        )
    }
}

@Composable
private fun BracketSlider(
    name: String,
    label: String,
    value: String,
    at: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, Modifier.width(40.dp), color = Color.White, style = MaterialTheme.typography.bodySmall, maxLines = 1)
        Slider(
            value = at,
            onValueChange = onChange,
            onValueChangeFinished = onDone,
            valueRange = range,
            steps = steps,
            enabled = enabled,
            // Snaps to its steps without drawing them.
            colors = SliderDefaults.colors(activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
            modifier = Modifier.weight(1f).height(32.dp).semantics {
                contentDescription = label
                stateDescription = value
            },
        )
        Text(value, Modifier.width(52.dp), color = Color.White, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End, maxLines = 1)
    }
}

/** The shutter as one button for TalkBack, which can't hold it. */
internal fun Modifier.shutterSemantics(label: String, hint: String, value: String, activate: () -> Unit): Modifier = semantics {
    role = Role.Button
    contentDescription = "$label. $hint"
    stateDescription = value
    onClick(label) {
        activate()
        true
    }
}
