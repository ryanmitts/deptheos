package com.deptheos.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import com.deptheos.app.ui.kit.KitPill
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.BatchRun
import com.deptheos.app.model.StackingState
import com.deptheos.app.model.cancelStack
import com.deptheos.app.model.openStack
import uniffi.deptheos_ffi.StackPhase

/**
 * The Library's bar while a batch runs: which stack of how many, and the
 * whole run's progress. A tap shows it in Stacking's viewer.
 */
@Composable
fun LibraryBatchBar(model: AppModel) {
    val running = model.running
    val run = running.batch ?: return
    val show = stringResource(R.string.batch_show)
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
        modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
    ) {
        Column(
            Modifier
                .clickable(onClickLabel = show) { model.openStack(model.working.stack) }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            // The engine's words.
            Text(
                run.progress,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            LinearProgressIndicator(
                progress = { (running.fraction ?: 0.0).toFloat() },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
        }
    }
}

/**
 * The Stack panel while a batch runs: the batch's progress over its
 * stack's stage and bar, and Cancel; paused, its progress and Cancel.
 * Cancel stops the batch; what it made is kept.
 */
@Composable
internal fun BatchProgressRow(model: AppModel, run: BatchRun, stacking: StackingState?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            // The engine's words.
            Text(run.progress, color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (stacking != null) {
                Text(progressLabel(stacking), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                LinearProgressIndicator(
                    progress = { stacking.fraction.toFloat() },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
        }
        KitPill(stringResource(R.string.cancel), onClick = { model.cancelStack() })
    }
}

/** "Aligning and stacking 12 of 66", or "Saving". */
@Composable
internal fun progressLabel(stacking: StackingState): String {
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
