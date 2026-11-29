package com.deptheos.app.ui.adjust

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import uniffi.deptheos_ffi.CropAspect
import uniffi.deptheos_ffi.CropFrame
import uniffi.deptheos_ffi.Flip
import uniffi.deptheos_ffi.Reframe
import uniffi.deptheos_ffi.Turn
import uniffi.deptheos_ffi.cropAspectSwaps
import uniffi.deptheos_ffi.cropAspectTurned
import uniffi.deptheos_ffi.cropAspects
import uniffi.deptheos_ffi.reframeFlipped
import uniffi.deptheos_ffi.reframeTurned

/**
 * Adjust's Crop tool, as iOS's `Views/AdjustCropDeck.swift`: the crop's
 * shape, turn, flip and Reset Crop; the crop itself is dragged on the
 * photo. Each change is one undoable step, the engine's
 * (`reframeTurned`, `reframeFlipped`, `CropFrame`).
 */
@Composable
internal fun AdjustCropDeck(model: AppModel, enabled: Boolean) {
    val adjust = model.adjust
    val reframe = adjust.value?.reframe() ?: Reframe(null, Flip.NONE, Turn.NONE)
    val aspect = adjust.aspect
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (choice in cropAspects()) {
                // A ratio shows the way it is turned now.
                val turned = aspect == cropAspectTurned(choice)
                FilterChip(
                    selected = aspect == choice || turned,
                    onClick = { pick(choice) },
                    label = { Text(name(if (turned) aspect else choice)) },
                    enabled = enabled,
                )
            }
            if (cropAspectSwaps(aspect)) {
                ToolButton(R.drawable.ic_swap_horiz, R.string.adjust_crop_swap, enabled) { pick(cropAspectTurned(aspect)) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ToolButton(R.drawable.ic_rotate_left, R.string.adjust_turn_left, enabled) { turn(right = false) }
            ToolButton(R.drawable.ic_rotate_right, R.string.adjust_turn_right, enabled) { turn(right = true) }
            ToolButton(R.drawable.ic_flip_horizontal, R.string.adjust_flip_horizontal, enabled) {
                change(reframeFlipped(reframe, vertical = false))
            }
            ToolButton(R.drawable.ic_flip_vertical, R.string.adjust_flip_vertical, enabled) {
                change(reframeFlipped(reframe, vertical = true))
            }
            Spacer(Modifier.weight(1f))
            val whole = reframe.crop == null && reframe.flip == Flip.NONE && reframe.turn == Turn.NONE
            OutlinedButton(
                onClick = {
                    adjust.aspect = CropAspect.Original
                    change(Reframe(null, Flip.NONE, Turn.NONE))
                },
                enabled = enabled && !whole,
            ) { Text(stringResource(R.string.adjust_reset_crop)) }
        }
    }
}

/** "Original", "Free", "4:5". */
@Composable
private fun name(aspect: CropAspect): String = when (aspect) {
    CropAspect.Original -> stringResource(R.string.adjust_crop_original)
    CropAspect.Free -> stringResource(R.string.adjust_crop_free)
    is CropAspect.Ratio -> stringResource(R.string.adjust_crop_ratio, aspect.width.toInt(), aspect.height.toInt())
}

@Composable
private fun ToolButton(@DrawableRes icon: Int, @StringRes label: Int, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(icon), stringResource(label))
    }
}
