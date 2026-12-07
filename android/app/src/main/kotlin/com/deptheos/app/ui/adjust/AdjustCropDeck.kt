package com.deptheos.app.ui.adjust

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AdjustControl
import com.deptheos.app.model.AppModel
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitChip
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.KitPill
import com.deptheos.app.ui.kit.ParamStyle
import com.deptheos.app.ui.kit.kitScrollFade
import uniffi.deptheos_ffi.CropAspect
import uniffi.deptheos_ffi.CropFrame
import uniffi.deptheos_ffi.Flip
import uniffi.deptheos_ffi.Reframe
import uniffi.deptheos_ffi.Turn
import uniffi.deptheos_ffi.cropAspectParse
import uniffi.deptheos_ffi.cropAspectSides
import uniffi.deptheos_ffi.cropAspectSwaps
import uniffi.deptheos_ffi.cropAspectTurned
import uniffi.deptheos_ffi.cropAspects
import uniffi.deptheos_ffi.cropGuides
import uniffi.deptheos_ffi.reframeFlipped
import uniffi.deptheos_ffi.reframeTurned

/**
 * Adjust's Crop tool, as iOS's `Views/AdjustCropDeck.swift`: the crop's
 * shape, angle, turn, flip and Reset Crop; the crop itself is dragged on
 * the photo, and a drag outside it turns the photo too. Each change is one
 * undoable step, the engine's (`reframeTurned`, `reframeFlipped`,
 * `CropFrame`). The angle is on `style`: the ruler over the photo, the
 * track in a column beside it.
 */
@Composable
internal fun AdjustCropDeck(model: AppModel, enabled: Boolean, style: ParamStyle) {
    val adjust = model.adjust
    val whole = Reframe(0.0, null, Flip.NONE, Turn.NONE)
    val reframe = adjust.value?.reframe() ?: whole
    val aspect = adjust.aspect
    var typing by rememberSaveable { mutableStateOf(false) }
    fun change(to: Reframe) {
        if (to == reframe) return
        adjust.setReframe(to)
        adjust.commit()
    }
    // The largest crop of `choice`'s shape inside the one now.
    fun pick(choice: CropAspect) {
        adjust.aspect = choice
        val result = adjust.open?.result ?: return
        val frame = CropFrame(result.width(), result.height(), reframe)
        frame.use { change(it.reframed(it.shaped(it.area(), choice))) }
    }
    // A quarter turn as shown, the shape turned with the picture.
    fun turn(right: Boolean) {
        adjust.aspect = cropAspectTurned(aspect)
        change(reframeTurned(reframe, right))
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val chips = rememberScrollState()
        Row(
            Modifier.fillMaxWidth().kitScrollFade(chips.canScrollForward).horizontalScroll(chips),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (choice in cropAspects()) {
                // A ratio shows the way it is turned now.
                val turned = aspect == cropAspectTurned(choice)
                KitChip(
                    title = name(if (turned) aspect else choice),
                    on = aspect == choice || turned,
                    enabled = enabled,
                    role = Role.RadioButton,
                ) { pick(choice) }
            }
            // Takes a typed ratio; shows it while it is the crop's.
            val custom = aspect is CropAspect.Custom
            KitChip(
                title = if (custom) name(aspect) else stringResource(R.string.adjust_crop_custom),
                on = custom,
                enabled = enabled,
                role = Role.RadioButton,
            ) { typing = true }
            if (cropAspectSwaps(aspect)) {
                ToolButton(R.drawable.ic_swap_horiz, R.string.adjust_crop_swap, enabled) { pick(cropAspectTurned(aspect)) }
            }
            Spacer(Modifier.size(Kit.fadeWidth))
        }
        val angle = adjust.open?.panel?.angle
        val value = adjust.value
        if (angle != null && value != null) ControlSlider(model, AdjustControl.OfAngle(angle), value, enabled, style)
        Row(horizontalArrangement = Arrangement.spacedBy(Kit.gap), verticalAlignment = Alignment.CenterVertically) {
            // The tools scroll before Reset Crop is squeezed.
            val tools = rememberScrollState()
            Row(
                Modifier.weight(1f).kitScrollFade(tools.canScrollForward).horizontalScroll(tools),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ToolButton(R.drawable.ic_rotate_left, R.string.adjust_turn_left, enabled) { turn(right = false) }
                ToolButton(R.drawable.ic_rotate_right, R.string.adjust_turn_right, enabled) { turn(right = true) }
                ToolButton(R.drawable.ic_flip_horizontal, R.string.adjust_flip_horizontal, enabled) {
                    change(reframeFlipped(reframe, vertical = false))
                }
                ToolButton(R.drawable.ic_flip_vertical, R.string.adjust_flip_vertical, enabled) {
                    change(reframeFlipped(reframe, vertical = true))
                }
                GuideMenu(model, enabled)
            }
            KitPill(
                stringResource(R.string.adjust_reset_crop),
                onClick = {
                    adjust.aspect = CropAspect.Original
                    change(whole)
                },
                enabled = enabled && reframe != whole,
            )
        }
    }
    if (typing) {
        RatioDialog(
            initial = cropAspectSides(aspect)?.let { "${it.width}:${it.height}" }.orEmpty(),
            onDismiss = { typing = false },
            onSet = {
                typing = false
                pick(it)
            },
        )
    }
}

/** Custom Ratio: a typed shape for the crop, set only when the engine reads it. */
@Composable
private fun RatioDialog(initial: String, onDismiss: () -> Unit, onSet: (CropAspect) -> Unit) {
    var typed by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length)))
    }
    val read = cropAspectParse(typed.text)
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.adjust_crop_custom_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.adjust_crop_custom_text))
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    label = { Text(stringResource(R.string.adjust_crop_custom_field)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { read?.let(onSet) }),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { read?.let(onSet) }, enabled = read != null) {
                Text(stringResource(R.string.adjust_crop_custom_set))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** The lines drawn over the crop, remembered. */
@Composable
private fun GuideMenu(model: AppModel, enabled: Boolean) {
    val words = model.words ?: return
    var open by remember { mutableStateOf(false) }
    val now = model.preferences.crop.guide
    Box {
        ToolButton(R.drawable.ic_grid, R.string.adjust_crop_guide, enabled) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (guide in cropGuides()) {
                DropdownMenuItem(
                    text = { Text(words.cropGuideLabel(guide)) },
                    modifier = Modifier.semantics { selected = guide == now },
                    trailingIcon = if (guide == now) ({ Icon(painterResource(R.drawable.ic_check), null) }) else null,
                    onClick = {
                        open = false
                        model.preferences.setCrop(model.preferences.crop.copy(guide = guide))
                    },
                )
            }
        }
    }
}

/** "Original", "Free", "4:5", "2.39:1". */
@Composable
private fun name(aspect: CropAspect): String {
    val sides = cropAspectSides(aspect)
    return when {
        sides != null -> stringResource(R.string.adjust_crop_ratio, sides.width, sides.height)
        aspect == CropAspect.Free -> stringResource(R.string.adjust_crop_free)
        else -> stringResource(R.string.adjust_crop_original)
    }
}

@Composable
private fun ToolButton(@DrawableRes icon: Int, @StringRes label: Int, enabled: Boolean, onClick: () -> Unit) {
    KitIconButton(icon, stringResource(label), onClick, enabled = enabled)
}
