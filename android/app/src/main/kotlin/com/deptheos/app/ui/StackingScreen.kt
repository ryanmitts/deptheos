package com.deptheos.app.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Latest
import com.deptheos.app.model.Panel
import com.deptheos.app.model.Running
import com.deptheos.app.model.StackingState
import com.deptheos.app.model.cancelStack
import com.deptheos.app.model.named
import com.deptheos.app.model.showLibrary
import com.deptheos.app.model.stack
import com.deptheos.app.model.stackName
import com.deptheos.app.model.standIn
import uniffi.deptheos_ffi.StackPhase

/**
 * Stacking: the photo full bleed on dark, the stack's name over it, and
 * the bar under it with Frames, Stack Settings and Stack, or the run's
 * progress and Cancel (ADR-163). A tap on the photo hides the controls;
 * the sheet over it is `StackingSheet`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StackingScreen(model: AppModel) {
    BackHandler { model.showLibrary() }
    val stacking = (model.running as? Running.Stacking)?.stack
    val controls = model.panel != Panel.PhotoOnly
    // Stacking is dark in its own views, not the window's.
    MaterialTheme(colorScheme = darkColorScheme(primary = MaterialTheme.colorScheme.primary)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            val live = stacking?.takeIf { !it.isSaving }?.liveMap
            val bitmap = live ?: model.photo.shown?.bitmap ?: model.standIn
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(remember { MutableInteractionSource() }, indication = null) { model.toggleControls() },
            ) {
                if (bitmap != null) {
                    StackingPhoto(bitmap)
                } else if (model.photo is Latest.Loading) {
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                } else if (model.rows.isEmpty()) {
                    Text(stringResource(R.string.no_frames), Modifier.align(Alignment.Center), color = Color.White)
                }
            }
            AnimatedVisibility(controls, enter = fadeIn(), exit = fadeOut()) {
                TopAppBar(
                    title = { Text(model.named(model.stackName), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = { model.showLibrary() }) {
                            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back_to_library))
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.4f)),
                )
            }
            AnimatedVisibility(
                controls,
                Modifier.align(Alignment.BottomCenter),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Surface(Modifier.fillMaxWidth(), color = Color.Black.copy(alpha = 0.6f)) {
                    Box(Modifier.navigationBarsPadding().padding(16.dp)) {
                        if (stacking != null) StackProgressRow(model, stacking) else StackRow(model)
                    }
                }
            }
        }
        StackingSheet(model)
    }
}

/** The photo at fit: what the tiled, zoomable viewer draws in its place. */
@Composable
private fun StackingPhoto(bitmap: Bitmap) {
    Image(
        bitmap.asImageBitmap(),
        contentDescription = null,
        modifier = Modifier.fillMaxSize(),
        contentScale = ContentScale.Fit,
    )
}

/** Frames and Stack Settings, each opening its sheet, then Stack with how many frames it stacks. */
@Composable
private fun StackRow(model: AppModel) {
    val included = model.rows.count { it.included }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalIconToggleButton(
            checked = model.panel.side == Panel.Side.SOURCES,
            onCheckedChange = { model.togglePanel(Panel.Side.SOURCES) },
        ) {
            Icon(painterResource(R.drawable.ic_photo_library), stringResource(R.string.sheet_frames))
        }
        FilledTonalIconToggleButton(
            checked = model.panel.side == Panel.Side.SETTINGS,
            onCheckedChange = { model.togglePanel(Panel.Side.SETTINGS) },
        ) {
            Icon(painterResource(R.drawable.ic_tune), stringResource(R.string.sheet_stack_settings))
        }
        Text(
            pluralStringResource(R.plurals.frames_count, included, included),
            Modifier.weight(1f).padding(start = 8.dp),
            color = Color.White,
            maxLines = 1,
        )
        StackButton(model)
    }
}

/** Stack the working version's included frames. */
@Composable
internal fun StackButton(model: AppModel) {
    val included = model.rows.count { it.included }
    Button(onClick = { model.stack() }, enabled = included > 0 && !model.busy) {
        Text(stringResource(R.string.stack))
    }
}

/** "Aligning and stacking 12 of 66", its bar, and Cancel. */
@Composable
private fun StackProgressRow(model: AppModel, stacking: StackingState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(progressLabel(stacking), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LinearProgressIndicator(
                progress = { stacking.fraction.toFloat() },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
        FilledTonalButton(onClick = { model.cancelStack() }, enabled = !stacking.isSaving) {
            Text(stringResource(R.string.cancel))
        }
    }
}

@Composable
private fun progressLabel(stacking: StackingState): String {
    val stage = stacking.stage
    if (stage is StackingState.Stage.Saving) return stringResource(R.string.progress_saving)
    val progress = (stage as StackingState.Stage.Stacking).progress
    val step = stringResource(
        when (progress.phase) {
            StackPhase.STARTED -> R.string.progress_started
            StackPhase.ALIGNING -> R.string.progress_aligning
            StackPhase.FINALIZING -> R.string.progress_finalizing
            StackPhase.REVERSED -> R.string.progress_reversed
            StackPhase.BLENDING -> R.string.progress_blending
            StackPhase.COMPLETED -> R.string.progress_completed
        },
    )
    val (current, total) = progress.current.toInt() to progress.total.toInt()
    return if (current > 0 && total > 0) stringResource(R.string.progress_count, step, current, total) else step
}
