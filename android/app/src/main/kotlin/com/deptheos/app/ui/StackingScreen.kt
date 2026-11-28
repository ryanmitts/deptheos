package com.deptheos.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import com.deptheos.app.model.Photo
import com.deptheos.app.model.PhotoLoad
import com.deptheos.app.model.Running
import com.deptheos.app.model.StackingState
import java.io.File
import uniffi.deptheos_ffi.StackPhase

/**
 * Stacking: the photo full bleed on dark, the stack's name over it, and
 * Stack, or the run's progress and Cancel, under it (ADR-163).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StackingScreen(model: AppModel) {
    BackHandler { model.showLibrary() }
    val stacking = (model.running as? Running.Stacking)?.stack
    // Stacking is dark in its own views, not the window's.
    MaterialTheme(colorScheme = darkColorScheme(primary = MaterialTheme.colorScheme.primary)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            val live = stacking?.takeIf { !it.isSaving }?.liveMap
            val bitmap = live ?: when (val photo = model.photo) {
                Photo.None -> null
                is Photo.Frame -> photo.bitmap
                is Photo.Result -> photo.bitmap
            }
            if (bitmap != null) {
                Image(
                    bitmap.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
            } else if (model.photoLoad is PhotoLoad.Loading) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else if (model.rows.isEmpty()) {
                Text(stringResource(R.string.no_frames), Modifier.align(Alignment.Center), color = Color.White)
            }
            TopAppBar(
                title = { Text(stackName(model), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = { model.showLibrary() }) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back_to_library))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.4f)),
            )
            Surface(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                color = Color.Black.copy(alpha = 0.6f),
            ) {
                Box(Modifier.navigationBarsPadding().padding(16.dp)) {
                    if (stacking != null) StackProgressRow(model, stacking) else StackRow(model)
                }
            }
        }
    }
}

/** Stack, with how many frames it stacks. */
@Composable
private fun StackRow(model: AppModel) {
    val included = model.rows.count { it.included }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(pluralStringResource(R.plurals.frames_count, included, included), color = Color.White)
        Button(onClick = { model.stack() }, enabled = included > 0 && !model.busy) {
            Text(stringResource(R.string.stack))
        }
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

/** The user's name for the stack, else its first frame's folder (docs/terms-and-usage.md). */
@Composable
private fun stackName(model: AppModel): String {
    val named = model.renders.firstOrNull { it.stack == model.working.stack }?.stackName
    val folder = model.rows.firstOrNull()?.file?.let { File(it).parentFile?.name }
    return named ?: folder ?: stringResource(R.string.untitled_stack)
}
